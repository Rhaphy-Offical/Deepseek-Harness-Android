package ai.deepseek.dsh.android.host

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 设备静默拍照：不拉起系统相机、不要求用户按快门。
 * 用 Camera2 直接抓一帧 JPEG 并写入工作区；任何失败都返回可读原因，不伪造成功。
 */
object DeviceCamera {

    fun capture(context: Context, target: File, timeoutMs: Long = 20_000): String {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.CAMERA,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return "相机权限未开启：请到 设置 → 设备权限 → 相机 开启"
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "相机服务不可用"
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: manager.cameraIdList.firstOrNull() ?: return "设备没有可用摄像头"

        val thread = HandlerThread("dsh-camera").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var failure: String? = null
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val reader = ImageReader.newInstance(1920, 1080, ImageFormat.JPEG, 2)

        reader.setOnImageAvailableListener({ imageReader ->
            val image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val bytes = ByteArray(plane.buffer.remaining())
                plane.buffer.get(bytes)
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { it.write(bytes) }
            } catch (e: Exception) {
                failure = "保存照片失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                image.close()
                latch.countDown()
            }
        }, handler)

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    try {
                        device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(configured: CameraCaptureSession) {
                                session = configured
                                try {
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                                    request.addTarget(reader.surface)
                                    configured.capture(request.build(), null, handler)
                                } catch (e: Exception) {
                                    failure = "抓拍失败：${e.message ?: e.javaClass.simpleName}"
                                    latch.countDown()
                                }
                            }

                            override fun onConfigureFailed(configured: CameraCaptureSession) {
                                failure = "相机会话配置失败"
                                latch.countDown()
                            }
                        }, handler)
                    } catch (e: Exception) {
                        failure = "相机会话创建失败：${e.message ?: e.javaClass.simpleName}"
                        latch.countDown()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    failure = "相机断开连接"
                    latch.countDown()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    failure = "相机错误：$error"
                    latch.countDown()
                }
            }, handler)
        } catch (e: Exception) {
            failure = "打开相机失败：${e.message ?: e.javaClass.simpleName}"
            latch.countDown()
        }

        val ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader.close() } catch (_: Exception) {}
        thread.quitSafely()
        return when {
            failure != null -> failure!!
            !ok -> "拍照超时（${timeoutMs / 1000} 秒未返回）"
            !target.isFile -> "拍照失败：未生成图片文件"
            else -> "已静默拍照并保存到工作区：${target.absolutePath}（${target.length()} 字节）"
        }
    }
}
