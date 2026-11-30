package ai.deepseek.dsh.android.host

/**
 * Worker VFS 工作区别名与当前 SAF 工作区之间的统一映射。
 *
 * Worker 的 `resolveDevicePath` 把 `/dsh/workspace` 和任意 `/dsh/<name>`（name
 * 不是镜像保留目录）都视为同一个 SAF 工作区，并只向 `device.fs.*` 发送
 * workspace-relative 路径。Kotlin 侧同时接受这两种拼写：经过 Worker 适配器的
 * 相对路径，以及直连 RPC（设备工具 / CDP / worker-market）传来的 VFS 绝对路径。
 * 镜像自有目录（home/config/node_modules/tmp）不是工作区别名，保持原样并照常
 * 被工作区边界拒绝。
 */
object DeviceWorkspacePaths {
    /** VFS 根目录前缀。 */
    private const val DSH_ROOT = "/dsh"

    /** 镜像自有的一级目录，永远不是 SAF 工作区别名。 */
    private val IMAGE_ROOTS = setOf("home", "config", "node_modules", "tmp")

    /**
     * 把 VFS 工作区绝对路径转换成 workspace-relative POSIX 路径；非别名返回 null。
     * 别名根目录本身返回 "."。转换只做拼写归一，不含边界校验。
     * @param raw 调用方传入的原始路径。
     * @returns 工作区相对路径，或 null。
     */
    fun workspaceRelative(raw: String): String? {
        if (!raw.startsWith("$DSH_ROOT/")) return null
        val rest = raw.substring(DSH_ROOT.length + 1)
        val first = rest.substringBefore('/')
        if (first.isEmpty() || first in IMAGE_ROOTS) return null
        val suffix = rest.substringAfter('/', "")
        return if (suffix.isEmpty()) "." else suffix
    }
}
