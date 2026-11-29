package ai.deepseek.dsh.android.host

import android.content.Context
import android.util.Log

/**
 * 设备上 APK 编译工具链的部署器。
 *
 * `assets/apkbuild` 随 APK 分发，但应用自身 UID 无权写 `/data/local/tmp`（只有 uid 2000
 * 的 shell 能写）。无线 ADB 提权通道就绪后，让 shell 直接从本应用已安装的 `base.apk`
 * 中解出工具链，避免重复打包一份资产、也不引入新的运行时。
 *
 * 部署失败不伪装成功：调用方必须复查 [isInstalled] 后再告诉 AI 可以用哪条路径。
 */
object ApkBuildToolchain {

    const val ROOT = "/data/local/tmp/apkbuild"
    const val BUILD_SH = "$ROOT/build.sh"
    private const val VERSION_MARKER = "$ROOT/.version"
    private const val VERSION = "1"

    @Volatile
    private var installing = false

    @Volatile
    private var lastAttemptMs = 0L

    /** 工具链是否已经落到可执行位置且版本匹配；只读检查，任何 UID 都能做。 */
    fun isInstalled(): Boolean = try {
        java.io.File(BUILD_SH).isFile &&
            java.io.File(VERSION_MARKER).readText().trim() == VERSION
    } catch (_: Exception) {
        false
    }

    /**
     * 按需部署工具链。返回 (是否可用, 面向日志/AI 的简短原因)。
     *
     * 只在 `adb-wireless` 后端下安装；`app-uid` 后端如实返回失败，不改权限语义。
     */
    fun ensureInstalled(context: Context, shell: DeviceShell): Pair<Boolean, String> {
        if (isInstalled()) return true to "ready"
        val backend = shell.backend()
        if (backend != "adb-wireless") {
            return false to "需要 adb-wireless 提权通道（当前 $backend）"
        }
        val now = System.currentTimeMillis()
        if (now - lastAttemptMs < 60_000) return false to "上次解压失败，60 秒后重试"
        synchronized(this) {
            if (isInstalled()) return true to "ready"
            if (installing) return false to "installing"
            installing = true
            lastAttemptMs = System.currentTimeMillis()
            try {
                val located = shell.exec("pm path ${context.packageName}")
                val apkPath = located.stdout.lineSequence()
                    .map { it.removePrefix("package:").trim() }
                    .firstOrNull { it.startsWith("/") && it.endsWith(".apk") }
                    ?: return false to "无法定位本应用 APK 路径"
                val unpack = listOf(
                    "rm -rf $ROOT /data/local/tmp/.apkbuild-unpack",
                    "mkdir -p /data/local/tmp/.apkbuild-unpack",
                    "cd /data/local/tmp/.apkbuild-unpack",
                    "unzip -o -q '$apkPath' 'assets/apkbuild/*'",
                    "mv assets/apkbuild $ROOT",
                    "rm -rf /data/local/tmp/.apkbuild-unpack",
                    "printf '%s' '$VERSION' > $VERSION_MARKER",
                    "chmod 755 $ROOT/bin/aapt2",
                ).joinToString(" && ")
                val result = shell.exec(unpack, timeoutMs = 120_000)
                if (isInstalled()) {
                    Log.i(TAG, "apkbuild toolchain installed at $ROOT")
                    return true to "installed"
                }
                val detail = result.stderr.ifBlank { result.stdout }.take(200)
                return false to "解压失败：$detail"
            } catch (e: Exception) {
                Log.w(TAG, "apkbuild install failed", e)
                return false to "安装异常：${e.message ?: e.javaClass.simpleName}"
            } finally {
                installing = false
            }
        }
    }

    private const val TAG = "ApkBuildToolchain"
}
