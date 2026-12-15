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
        // 归一化多余斜杠：/dsh/workspace//x 与 /dsh/workspace/x 指向同一文件；
        // 旧实现切出 "/x"（以 / 开头），Kotlin File(root, "/x") 会跳成设备绝对路径 /x，
        // 导致合法路径被误判越界或读错位置。
        val suffix = rest.substringAfter('/', "").trimStart('/')
        return if (suffix.isEmpty()) "." else suffix
    }

    /**
     * 若路径属于镜像自有 VFS，返回一级根名（home/tmp/config/node_modules）；
     * 否则返回 null。用于向 agent 解释「为什么 read 能开而 device.fs 看不到」。
     */
    fun imageRoot(raw: String): String? {
        if (!raw.startsWith("$DSH_ROOT/")) return null
        val first = raw.removePrefix("$DSH_ROOT/").substringBefore('/')
        return first.takeIf { it in IMAGE_ROOTS }
    }

    /** 把工作区越界错误改写成带域说明的可执行提示。 */
    fun outsideWorkspaceMessage(raw: String): String {
        val image = imageRoot(raw)
        return if (image != null) {
            "路径 $raw 属于 DSH 镜像 VFS（/$image），不是 Android 设备路径：" +
                "read 等 VFS 工具可以访问，但 device.fs.* 与设备 shell 看不到。" +
                "请先把文件复制到 /dsh/workspace/（或 /dsh/<工作区别名>/）再使用设备工具。"
        } else {
            "路径越出 SAF 工作区: $raw（可用 device.path.resolve 查询路径所属可见域与真实映射）"
        }
    }
}
