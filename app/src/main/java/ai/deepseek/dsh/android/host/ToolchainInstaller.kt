package ai.deepseek.dsh.android.host

import android.util.Log
import org.json.JSONObject
import java.util.Base64

/**
 * 设备端 C/C++ 工具链安装器（Termux 官方仓库的 clang/lld/binutils/make + NDK sysroot）。
 *
 * 通道约束：工具链 ELF 只能从 /data/local/tmp 执行，而 app-uid 对该目录无
 * exec 权限 —— 因此工具链仅在 **adb-wireless（uid 2000）通道**下可用；编译产物
 * （可执行文件、python C 扩展 .so）同样落在 /data/local/tmp，也只有提权通道
 * 能运行/加载（app-uid 受 W^X 限制无法 dlopen 可写目录里的 .so）。
 *
 * deb 下载与解包全部交给设备端已装好的 python3（urllib + tarfile + ar 解析），
 * 避免依赖 adb shell 里没有的 ar/xz 工具。URL 版本与 SHA256 钉死在
 * 2026-12-05 的 termux-main stable 索引；换版本需同步更新。
 */
class ToolchainInstaller(
    private val shellExec: (String, Int) -> DeviceShell.Result,
    private val ensurePrivileged: () -> Boolean,
) {

    companion object {
        private const val TAG = "ToolchainInstaller"
        const val ROOT = "/data/local/tmp/dsh-toolchain"
        private const val STAGING = "/data/local/tmp/dsh-toolchain-debs"
        private const val MARKER = "$ROOT/.dsh-toolchain"

        private val MIRRORS = listOf(
            "https://packages.termux.dev/apt/termux-main/",
            "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/",
        )

        /** name / deb 相对路径 / sha256 / keep 前缀(null=全部) / 解包目标(默认 ROOT)。 */
        private data class Deb(
            val name: String,
            val file: String,
            val sha256: String,
            val keep: String? = null,
            val outdir: String = ROOT,
        )

        private val PACKAGES = listOf(
            Deb("libllvm", "pool/main/libl/libllvm/libllvm_21.1.8-3_aarch64.deb",
                "5056a73f2645fc9c0759e6f94a1bd6edcf36305acaef58dc685211ced9cc2a02"),
            Deb("clang", "pool/main/c/clang/clang_21.1.8-3_aarch64.deb",
                "9fb565013b96ce10abd8f8f217aaebb48f72873f53acbf8886329bcea841a21c"),
            Deb("lld", "pool/main/l/lld/lld_21.1.8-3_aarch64.deb",
                "6299c8fdff59dcff972f6b444805bcdb211c2bd797a64d2ddb3875e699f30630"),
            Deb("llvm", "pool/main/l/llvm/llvm_21.1.8-3_aarch64.deb",
                "2d17e4dde485cae71e6872d19ce1d44555789208708b4e0fd15ebf6818a146d3"),
            Deb("ndk-sysroot", "pool/main/n/ndk-sysroot/ndk-sysroot_30_aarch64.deb",
                "73502f9b04fce210c430c83bf9ae2b8e332ba5c319f3eb94a61ba5cef090f787"),
            Deb("libcompiler-rt", "pool/main/libc/libcompiler-rt/libcompiler-rt_21.1.8-3_aarch64.deb",
                "89de02f642e34fa6494ad16105bd08510bd1dbdbe4fdb2b297aaa4f4e8e534b6"),
            Deb("binutils", "pool/main/b/binutils/binutils_2.47_aarch64.deb",
                "332175eb2621c591f4ef80e335ddd42af8fef0d34cccd28123fc19ace8be8f74"),
            Deb("make", "pool/main/m/make/make_4.4.1-1_aarch64.deb",
                "beb7ac00ee4f9958ec8e584ac1b2e1612c549425674ab2aa197d343594bcc5a3"),
            Deb("libxml2", "pool/main/libx/libxml2/libxml2_2.15.4-1_aarch64.deb",
                "d315861bbcf716cfb088f53cddab9fb6a96430cc66769f79774cc69c2f53bcff"),
            Deb("libiconv", "pool/main/libi/libiconv/libiconv_1.19.1_aarch64.deb",
                "a1c6323eff4f660e16ae6f5832356444b3269c19a4f61146355a49e7c4be5ed1"),
            Deb("libandroid-glob", "pool/main/liba/libandroid-glob/libandroid-glob_0.6-3_aarch64.deb",
                "2276ae8adedf0db76c2f4ffc94cc4cceb2f4f5d78e021b54e2e046d1233e7826"),
            // CPython 头文件（编译 C 扩展必需）：只取 usr/include，装进运行时前缀。
            Deb("python-headers", "pool/main/p/python/python_3.14.10-2_aarch64.deb",
                "3564566fe6a74a2c3ddfb4787884f31ec3788fbb7d42b54fa6364be80a3a7b61",
                keep = "usr/include", outdir = NativeRuntime.PREFIX_PATH),
        )

        /** 设备端跑：下载 deb → sha256 校验 → 解 ar/data.tar.xz → 按前缀落盘。 */
        private val DEBEX = """
            import sys, io, os, tarfile, hashlib, urllib.request
            def dl(urls, out, sha):
                last = None
                for u in urls:
                    try:
                        req = urllib.request.Request(u, headers={'User-Agent': 'dsh-toolchain'})
                        with urllib.request.urlopen(req, timeout=180) as r, open(out, 'wb') as f:
                            h = hashlib.sha256()
                            while True:
                                b = r.read(1048576)
                                if not b: break
                                h.update(b); f.write(b)
                        if h.hexdigest() != sha:
                            raise Exception('sha256 mismatch ' + os.path.basename(out))
                        return
                    except Exception as e:
                        last = e
                        try: os.remove(out)
                        except OSError: pass
                raise Exception('download failed %r' % (last,))
            def payload(path):
                d = open(path, 'rb').read()
                if d[:8] != b'!<arch>\n': raise Exception('not an ar deb')
                pos = 8
                while pos + 60 <= len(d):
                    name = d[pos:pos+16].decode('ascii', 'replace').rstrip('/').strip()
                    size = int(d[pos+48:pos+58].decode().strip())
                    if name.startswith('data.tar'):
                        return d[pos+60:pos+60+size]
                    pos += 60 + (size + 1 & -2)
                raise Exception('no data.tar member')
            def extract(buf, outdir, strip, keep):
                tf = tarfile.open(fileobj=io.BytesIO(buf))
                n = 0
                for m in tf:
                    parts = [p for p in m.name.split('/') if p not in ('', '.')]
                    if len(parts) <= strip: continue
                    rel = '/'.join(parts[strip:])
                    if keep and not (rel == keep or rel.startswith(keep + '/')): continue
                    dest = os.path.join(outdir, rel)
                    if m.isdir():
                        os.makedirs(dest, exist_ok=True); continue
                    if not rel: continue
                    os.makedirs(os.path.dirname(dest), exist_ok=True)
                    try: os.unlink(dest)
                    except OSError: pass
                    if m.issym():
                        os.symlink(m.linkname, dest)
                    elif m.isfile():
                        src = tf.extractfile(m)
                        with open(dest, 'wb') as o:
                            o.write(src.read())
                        os.chmod(dest, (m.mode & 0o777) or 0o644)
                    n += 1
                print('EXTRACTED %d' % n)
            deb, sha, outdir, strip, keep = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), sys.argv[5]
            dl(sys.argv[6:], deb, sha)
            extract(payload(deb), outdir, strip, keep if keep else None)
            print('DONE ' + os.path.basename(deb))
        """.trimIndent()

        private val DEBEX_B64: String = Base64.getEncoder().encodeToString(DEBEX.toByteArray())
    }

    @Volatile
    private var state = "idle" // idle | running | ready | failed

    @Volatile
    private var current = ""

    @Volatile
    private var error: String? = null

    @Volatile
    private var installedCache: Boolean? = null

    @Volatile
    private var probedAt = 0L

    @Volatile
    private var worker: Thread? = null

    /** 幂等触发；已在跑/已就绪直接返回当前状态。 */
    @Synchronized
    fun start(): JSONObject {
        if (state == "running") return statusJson()
        if (probeInstalled(refresh = true)) { state = "ready"; return statusJson() }
        if (!ensurePrivileged()) {
            state = "failed"
            error = "需要 adb-wireless 提权通道（uid 2000）才能安装/使用工具链；请先开启无线调试。"
            return statusJson()
        }
        state = "running"
        error = null
        current = "prepare"
        worker = Thread({ run() }, "toolchain-install").apply { isDaemon = true; start() }
        return statusJson()
    }

    private fun run() {
        try {
            val pre = shellExec("mkdir -p $STAGING $ROOT/usr/bin && echo $DEBEX_B64 | base64 -d > $STAGING/debex.py && echo PREPARED", 15_000)
            if (!pre.stdout.contains("PREPARED")) error("准备 debex.py 失败: ${pre.stderr.take(200)}")
            for ((index, pkg) in PACKAGES.withIndex()) {
                // 安装中途无线调试被关闭时立即中止：否则后续命令会以 app-uid 执行，
                // 报出「python3 not found」之类误导性错误。
                if (!ensurePrivileged()) {
                    error("提权通道在 ${pkg.name} 前中断（无线调试已关闭？）；重新开启后重试，已完成 $index/${PACKAGES.size} 个包。")
                }
                current = "${pkg.name} (${index + 1}/${PACKAGES.size})"
                val file = pkg.file.substringAfterLast('/')
                val urls = MIRRORS.joinToString(" ") { it + pkg.file }
                val cmd = "python3 $STAGING/debex.py $STAGING/$file ${pkg.sha256} ${pkg.outdir} 4 " +
                    "'${pkg.keep ?: ""}' $urls"
                val r = shellExec(cmd, 600_000)
                if (!r.stdout.contains("DONE")) {
                    error("${pkg.name} 安装失败: ${(r.stderr.ifBlank { r.stdout }).take(900)}")
                }
            }
            current = "verify"
            // 教训：deb 自带的 usr/bin/cc、c++ 是指向 clang-21 的 symlink，绝不能用
            // `printf > cc` 覆盖——重定向跟随 symlink 会把真实 clang-21 ELF 写成脚本
            // （曾造成无限 exec 递归卡死）。--sysroot 与 LD_LIBRARY_PATH 经 envPrefix 注入。
            val smoke = shellExec(
                "chmod -R 755 $ROOT/usr/bin && " +
                    "printf 'int main(void){return 7;}' > $STAGING/t.c && " +
                    "LD_LIBRARY_PATH=$ROOT/usr/lib $ROOT/usr/bin/cc --sysroot=$ROOT " +
                    "-I${NativeRuntime.PREFIX_PATH}/usr/include/python3.14 -o $STAGING/t.bin $STAGING/t.c && $STAGING/t.bin; E=\$?; " +
                    "rm -f $STAGING/t.c $STAGING/t.bin; " +
                    "if [ \$E -eq 7 ]; then echo tc-1 > $MARKER; echo COMPILE_OK; fi",
                180_000,
            )
            if (!smoke.stdout.contains("COMPILE_OK")) {
                error("编译自检失败(exit=${smoke.exitCode}): ${(smoke.stderr.ifBlank { smoke.stdout }).take(900)}")
            }
            // 预装纯 Python 构建后端：pip 源码包默认走 build isolation，每次都要
            // 从 sdist 现编 setuptools（实测多花 5 分钟+）；装进 site-packages 后
            // --no-build-isolation 即可跳过。
            shellExec("pip install --no-input setuptools wheel >/dev/null 2>&1; echo PKGS_DONE", 300_000)
            installedCache = true
            probedAt = System.currentTimeMillis()
            state = "ready"
            current = ""
            runCatching { shellExec("rm -rf $STAGING", 15_000) }
            Log.i(TAG, "toolchain ready at $ROOT")
        } catch (e: Exception) {
            state = "failed"
            error = e.message ?: e.javaClass.simpleName
        }
    }

    private fun error(message: String): Nothing {
        state = "failed"
        error = message
        runCatching { shellExec("rm -rf $STAGING", 15_000) }
        throw IllegalStateException(message)
    }

    /**
     * 30s 缓存的落盘探测（走 shell 按当前通道实测）。机制说明：MIUI 下
     * untrusted_app 可 READ /data/local/tmp 但 SELinux 禁 EXEC，`test -x`
     * 恰好只在提权通道为真——通道关闭时 installed=false 表示「当前不可用」，
     * 不代表磁盘上没有装（重跑 start() 会幂等秒过）。
     */
    fun probeInstalled(refresh: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!refresh && installedCache != null && now - probedAt < 30_000) return installedCache == true
        val r = shellExec("test -x $ROOT/usr/bin/cc && test -f $MARKER && echo TCOK", 10_000)
        val ok = r.stdout.contains("TCOK")
        installedCache = ok
        probedAt = now
        return ok
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("state", state)
        .put("current", current)
        .put("installed", probeInstalled())
        .apply { error?.let { put("error", it) } }
        .put("root", ROOT)

    /**
     * 编译环境注入（仅提权通道有意义）：pip/setup.py 走 deb 自带的 cc/c++ symlink，
     * --sysroot 与 CPython 头文件路径进 CFLAGS；LD_LIBRARY_PATH 必须带上
     * $ROOT/usr/lib（clang-21 依赖 libclang-cpp.so）；PATH 带上 binutils/make/lld。
     */
    fun envPrefix(): String {
        val pyInc = "${NativeRuntime.PREFIX_PATH}/usr/include/python3.14"
        // 注意 LDFLAGS 里的 -L/-lpython3.14：Android linker 在全局组不导出主程序
        // 依赖符号（真机实测 dlopen 报 cannot locate PyModule_Create2），C 扩展
        // 必须显式链接 libpython3.14.so 才能加载。
        return "export CC=$ROOT/usr/bin/cc CXX=$ROOT/usr/bin/c++ " +
            "CFLAGS=\"--sysroot=$ROOT -I$pyInc\" CXXFLAGS=\"--sysroot=$ROOT -I$pyInc\" " +
            "CPPFLAGS=\"-I$pyInc\" " +
            "LDFLAGS=\"--sysroot=$ROOT -L${NativeRuntime.PREFIX_PATH}/lib -lpython3.14\" " +
            // 这里必须是 Kotlin 插值（无反斜杠）：写成 \${...} 会把常量名字面量
            // 交给 mksh，mksh 报 "bad substitution" 并中止整条 export —— 后果是
            // 工具链装好后每一次 device_runtime_exec 全部 exit 1、stdout 空
            // （真机自检报告 D1 的真因）。\$LD_LIBRARY_PATH/\$PATH 才是留给 shell 展开。
            "LD_LIBRARY_PATH=$ROOT/usr/lib:${NativeRuntime.PREFIX_PATH}/lib:\$LD_LIBRARY_PATH " +
            // Termux 版 make/node-gyp 会去找 termux 自己的 sh；用系统 sh 兜底。
            "SHELL=/system/bin/sh " +
            // libc++_shared.so 在 dsh-runtime/lib 里（node 原生模块链接需要）。
            "LIBRARY_PATH=${NativeRuntime.PREFIX_PATH}/lib:\$LIBRARY_PATH " +
            "PATH=$ROOT/usr/bin:\$PATH; "
    }
}
