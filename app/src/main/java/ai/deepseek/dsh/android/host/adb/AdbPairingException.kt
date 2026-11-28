package ai.deepseek.dsh.android.host.adb

/** 无线调试配对流程的异常类型，便于 DeviceShell 给出可操作的失败原因。 */
open class AdbPairingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** adbd 解密 PeerInfo 失败，几乎总是因为 6 位配对码输入错误或已过期。 */
class AdbInvalidPairingCodeException :
    AdbPairingException("配对码错误或已过期，请重新打开「使用配对码配对设备」并输入新的 6 位码")

/** 本机没有可用的 SPAKE2 实现（缺少 libadb.so / 纯 Kotlin 实现尚未落地）。 */
class AdbSpake2UnavailableException :
    AdbPairingException(
        "缺少 SPAKE2 实现：本项目未打包 libadb.so，BouncyCastle 1.77 也不含 SPAKE2，" +
            "无法完成 adbd 配对握手（配对码流程无法替代系统 UI 为「本应用密钥」授权）",
    )

/** TLS exporter（RFC 5705）不可用，无法取得 adb-label 的 64 字节 keyMaterial。 */
class AdbTlsExportException(cause: Throwable? = null) :
    AdbPairingException("无法从 TLS 会话导出 adb-label keyMaterial", cause)
