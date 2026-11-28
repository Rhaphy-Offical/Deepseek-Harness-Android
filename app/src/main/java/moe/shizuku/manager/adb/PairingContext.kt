package moe.shizuku.manager.adb

/**
 * Shizuku libadb.so 的 JNI 镜像。
 *
 * libadb.so 通过 RegisterNatives 绑定到类名 `moe/shizuku/manager/adb/PairingContext`，
 * 因此本类必须保持这个包名/类名与方法签名，JNI 才能找到 native 实现。
 * 该文件仅是本项目的适配层，不包含 Shizuku 代码，native 库来自其官方发布 APK。
 */
class PairingContext private constructor(private val nativePtr: Long) {

    val msg: ByteArray = nativeMsg(nativePtr)

    fun initCipher(theirMsg: ByteArray): Boolean = nativeInitCipher(nativePtr, theirMsg)
    fun encrypt(input: ByteArray): ByteArray? = nativeEncrypt(nativePtr, input)
    fun decrypt(input: ByteArray): ByteArray? = nativeDecrypt(nativePtr, input)
    fun destroy() = nativeDestroy(nativePtr)

    private external fun nativeMsg(nativePtr: Long): ByteArray
    private external fun nativeInitCipher(nativePtr: Long, theirMsg: ByteArray): Boolean
    private external fun nativeEncrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDecrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDestroy(nativePtr: Long)

    companion object {
        fun create(password: ByteArray): PairingContext? {
            val ptr = nativeConstructor(true, password)
            return if (ptr != 0L) PairingContext(ptr) else null
        }

        @JvmStatic
        private external fun nativeConstructor(isClient: Boolean, password: ByteArray): Long
    }
}
