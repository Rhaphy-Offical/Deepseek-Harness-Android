package ai.deepseek.dsh.android.host

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 真正的音视频采集（MediaRecorder + Camera2）。
 *
 * 与 [DeviceCamera] 的静默拍照不同，这里产出可播放的音频/视频文件：
 * - `media.recordAudio`：MIC → m4a(AAC) 或 3gp(AMR-NB)，落到工作区 `dsh-media/`；
 * - `media.recordVideo`：Camera2 持续送帧给 MediaRecorder → mp4(H264, 可选 AAC)；
 * - `media.stop`：优雅停止并校验输出文件，失败返回明确 envelope，绝不伪造成功。
 *
 * 所有方法同步、返回 `{ok:true,...}` / `{ok:false,error:{code,message}}` 信封，
 * 可被 `LocalDshHost` 直接用 `media.*` 桥 type 包装。
 *
 * 同时只允许一路采集；权限检查、录制启动、停止失败都返回可读原因。
 */
object MediaCapture {

    private const val TAG = "MediaCapture"
    private const val CAMERA_OPEN_TIMEOUT_MS = 15_000L

    /** 工作区根；默认值与 MediaTools / ExtraTools 一致，宿主可注入同一个 provider。 */
    @Volatile
    var workspacePath: () -> String = { DirectoryPicker.selectedPath() ?: "/storage/emulated/0" }

    @Volatile private var appContext: Context? = null
    private val lock = Any()
    @Volatile private var active: Session? = null

    private data class Session(
        val recorder: MediaRecorder,
        val file: File,
        val kind: String,
        val mime: String,
        val startedAtMs: Long,
        val camera: CameraDevice? = null,
        val cameraSession: CameraCaptureSession? = null,
        val handlerThread: HandlerThread? = null,
        val width: Int? = null,
        val height: Int? = null,
    )

    private data class AudioProfile(
        val outputFormat: Int,
        val encoder: Int,
        val ext: String,
        val mime: String,
    )

    /** Application/MainActivity/宿主启动时调用一次；重复调用安全。 */
    fun bind(context: Context) {
        appContext = context.applicationContext
    }

    // ------------------------------------------------------------------
    // 同步 API：映射到 media.recordAudio / media.recordVideo / media.stop
    // ------------------------------------------------------------------

    /** payload: {format:"m4a"|"3gp", name?:string}。成功返回 path/mime/state=recording。 */
    fun recordAudio(payload: JSONObject): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        permissionError(ctx, needCamera = false, needMic = true)?.let { return fail("PERMISSION_DENIED", it) }
        if (current() != null) return fail("ALREADY_RECORDING", "已有录音/录像在进行中，请先 media.stop")

        val profile = when (payload.optString("format", "m4a").trim().lowercase(Locale.US)) {
            "3gp", "3gpp" -> AudioProfile(
                MediaRecorder.OutputFormat.THREE_GPP, MediaRecorder.AudioEncoder.AMR_NB,
                "3gp", "audio/3gpp",
            )
            else -> AudioProfile(
                MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.AudioEncoder.AAC,
                "m4a", "audio/mp4",
            )
        }
        val file = outputFile(ctx, "audio", profile.ext, payload.optString("name"))
        val recorder = MediaRecorder(ctx)
        try {
            @SuppressLint("MissingPermission")
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(profile.outputFormat)
            recorder.setAudioEncoder(profile.encoder)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
        } catch (e: Exception) {
            releaseRecorder(recorder)
            return fail("AUDIO_START_FAILED", "启动录音失败：${e.message ?: e.javaClass.simpleName}")
        }
        if (!file.isFile) {
            releaseRecorder(recorder)
            return fail("AUDIO_START_FAILED", "录音已启动但没有生成输出文件：${file.absolutePath}")
        }
        val session = Session(recorder, file, "audio", profile.mime, System.currentTimeMillis())
        synchronized(lock) { active = session }
        ok(
            "kind" to "audio", "path" to file.absolutePath, "mime" to profile.mime,
            "format" to profile.ext, "state" to "recording", "startedAtMs" to session.startedAtMs,
        )
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "录音调用失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * payload: {camera:"back"|"front", width:int, height:int, audio:boolean, name?:string}。
     * 音频默认开启（需要 RECORD_AUDIO）；传 audio:false 可只录画面。
     * 成功返回 path/mime=video/mp4/width/height/state=recording。
     */
    @SuppressLint("MissingPermission")
    fun recordVideo(payload: JSONObject): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        val withAudio = payload.optBoolean("audio", true)
        permissionError(ctx, needCamera = true, needMic = withAudio)?.let { return fail("PERMISSION_DENIED", it) }
        if (current() != null) return fail("ALREADY_RECORDING", "已有录音/录像在进行中，请先 media.stop")

        val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return fail("CAMERA_UNAVAILABLE", "相机服务不可用")
        val cameraId = chooseCamera(manager, payload.optString("camera", "back"))
            ?: return fail("NO_CAMERA", "设备没有可用摄像头")
        val characteristics = try { manager.getCameraCharacteristics(cameraId) }
        catch (e: Exception) { return fail("CAMERA_UNAVAILABLE", "读取摄像头参数失败：${e.message}") }
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return fail("CAMERA_UNAVAILABLE", "摄像头不支持 MediaRecorder 输出配置")
        val size = chooseSize(
            map,
            payload.optInt("width", 1280).coerceAtLeast(1),
            payload.optInt("height", 720).coerceAtLeast(1),
        ) ?: return fail("NO_VIDEO_SIZE", "摄像头没有可用的录像分辨率")

        val file = outputFile(ctx, "video", "mp4", payload.optString("name"))
        val recorder = MediaRecorder(ctx)
        var thread: HandlerThread? = null
        var camera: CameraDevice? = null
        var cameraSession: CameraCaptureSession? = null
        var startFailure: String? = null

        // 1) 先配置并 prepare MediaRecorder，拿到 surface 才能建 Camera2 会话。
        try {
            if (withAudio) recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setVideoSource(MediaRecorder.VideoSource.CAMERA)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (withAudio) recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(size.first, size.second)
            recorder.setVideoFrameRate(30)
            recorder.setVideoEncodingBitRate(payload.optInt("bitRate", 4_000_000).coerceIn(200_000, 20_000_000))
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
        } catch (e: Exception) {
            releaseRecorder(recorder)
            return fail("RECORDER_PREPARE_FAILED", "配置录像器失败：${e.message ?: e.javaClass.simpleName}")
        }

        // 2) Camera2 持续送帧到 recorder.surface。回调在独立 HandlerThread 上，不能阻塞调用线程。
        val surface = try { recorder.surface }
        catch (e: Exception) {
            releaseRecorder(recorder)
            return fail("RECORDER_SURFACE_FAILED", "无法获取录像 Surface：${e.message ?: e.javaClass.simpleName}")
        }
        thread = HandlerThread("dsh-media-record").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    try {
                        device.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(configured: CameraCaptureSession) {
                                    cameraSession = configured
                                    try {
                                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                            .apply {
                                                addTarget(surface)
                                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                            }
                                        configured.setRepeatingRequest(request.build(), null, handler)
                                        latch.countDown()
                                    } catch (e: Exception) {
                                        startFailure = "建立录像预览失败：${e.message ?: e.javaClass.simpleName}"
                                        latch.countDown()
                                    }
                                }

                                override fun onConfigureFailed(configured: CameraCaptureSession) {
                                    startFailure = "录像会话配置失败（该分辨率或格式可能不受支持）"
                                    latch.countDown()
                                }
                            },
                            handler,
                        )
                    } catch (e: Exception) {
                        startFailure = "创建录像会话失败：${e.message ?: e.javaClass.simpleName}"
                        latch.countDown()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    startFailure = "录制前相机断开连接"
                    latch.countDown()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    startFailure = "录制前相机错误：$error"
                    latch.countDown()
                }
            }, handler)
        } catch (e: Exception) {
            cleanup(recorder, camera, cameraSession, thread)
            return fail("CAMERA_OPEN_FAILED", "打开相机失败：${e.message ?: e.javaClass.simpleName}")
        }

        val configured = try { latch.await(CAMERA_OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        catch (e: InterruptedException) { false }
        if (!configured || startFailure != null) {
            val reason = startFailure ?: "等待相机就绪超时（${CAMERA_OPEN_TIMEOUT_MS / 1000} 秒）"
            cleanup(recorder, camera, cameraSession, thread)
            return fail("CAMERA_START_FAILED", reason)
        }

        try {
            recorder.start()
        } catch (e: Exception) {
            cleanup(recorder, camera, cameraSession, thread)
            return fail("RECORDER_START_FAILED", "开始录像失败：${e.message ?: e.javaClass.simpleName}")
        }
        val session = Session(
            recorder = recorder, file = file, kind = "video", mime = "video/mp4",
            startedAtMs = System.currentTimeMillis(), camera = camera,
            cameraSession = cameraSession, handlerThread = thread,
            width = size.first, height = size.second,
        )
        synchronized(lock) { active = session }
        return ok(
            "kind" to "video", "path" to file.absolutePath, "mime" to "video/mp4",
            "state" to "recording", "cameraId" to cameraId,
            "width" to size.first, "height" to size.second, "withAudio" to withAudio,
            "startedAtMs" to session.startedAtMs,
        )
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "录像调用失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 停止当前录音/录像。没有活跃会话时返回 NO_ACTIVE_RECORDING，不伪造成功。 */
    fun stop(payload: JSONObject = JSONObject()): JSONObject {
        val session = synchronized(lock) {
            val current = active
            active = null
            current
        } ?: return fail("NO_ACTIVE_RECORDING", "当前没有正在进行的录音/录像")

        var stopError: String? = null
        try { session.cameraSession?.stopRepeating() }
        catch (e: Exception) { Log.w(TAG, "stopRepeating failed: ${e.message}") }
        try { session.recorder.stop() }
        catch (e: Exception) { stopError = "停止录制失败：${e.message ?: e.javaClass.simpleName}" }
        cleanup(session.recorder, session.camera, session.cameraSession, session.handlerThread)

        if (stopError != null) {
            return fail("STOP_FAILED", "$stopError（文件可能不完整：${session.file.absolutePath}）")
        }
        val bytes = session.file.length()
        if (bytes <= 0L) {
            return fail("EMPTY_OUTPUT", "录制已停止但没有生成有效文件：${session.file.absolutePath}")
        }
        return ok(
            "kind" to session.kind,
            "path" to session.file.absolutePath,
            "mime" to session.mime,
            "bytes" to bytes,
            "durationMs" to durationMs(session.file),
            "width" to (session.width ?: JSONObject.NULL),
            "height" to (session.height ?: JSONObject.NULL),
            "state" to "stopped",
        )
    }

    fun status(payload: JSONObject = JSONObject()): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        val activeSnapshot = current()?.let { s ->
            JSONObject()
                .put("kind", s.kind)
                .put("path", s.file.absolutePath)
                .put("mime", s.mime)
                .put("state", "recording")
                .put("startedAtMs", s.startedAtMs)
        }
        ok(
            "initialized" to true,
            "active" to activeSnapshot,
            "workspace" to workspacePath(),
            "microphoneGranted" to granted(ctx, Manifest.permission.RECORD_AUDIO),
            "cameraGranted" to granted(ctx, Manifest.permission.CAMERA),
        )
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "查询录制状态失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 桥层可直接把 `media.xxx` 去掉前缀后转到这里。 */
    fun call(op: String, payload: JSONObject = JSONObject()): JSONObject = when (op.lowercase(Locale.US)) {
        "recordaudio", "audio" -> recordAudio(payload)
        "recordvideo", "video" -> recordVideo(payload)
        "stop" -> stop(payload)
        "status" -> status(payload)
        else -> fail(
            "UNSUPPORTED_OPERATION",
            "不支持的媒体操作：$op（支持 recordAudio/recordVideo/stop/status）",
        )
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private fun requireContext(): Context? = appContext

    private fun requireError(): JSONObject =
        fail("NOT_INITIALIZED", "媒体采集组件未初始化：请先调用 MediaCapture.bind(context)")

    private fun current(): Session? = synchronized(lock) { active }

    private fun granted(ctx: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    /** 权限被拒时返回可读原因（包含怎么开启），成功返回 null。 */
    private fun permissionError(ctx: Context, needCamera: Boolean, needMic: Boolean): String? {
        val missing = mutableListOf<String>()
        if (needMic && !granted(ctx, Manifest.permission.RECORD_AUDIO)) {
            missing += "麦克风（device.permissions.request(permission=microphone)）"
        }
        if (needCamera && !granted(ctx, Manifest.permission.CAMERA)) {
            missing += "相机（device.permissions.request(permission=camera)）"
        }
        if (missing.isEmpty()) return null
        return "缺少运行时权限：${missing.joinToString("、")}；请到 设置 → 应用 → 权限 开启后重试。" +
            "权限被拒时不会伪造录制成功。"
    }

    private fun chooseCamera(manager: CameraManager, facing: String): String? = try {
        val ids = manager.cameraIdList
        val wantBack = !facing.equals("front", true)
        val target = if (wantBack) CameraCharacteristics.LENS_FACING_BACK
        else CameraCharacteristics.LENS_FACING_FRONT
        ids.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == target
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    } catch (e: Exception) {
        Log.w(TAG, "chooseCamera failed: ${e.message}")
        null
    }

    /** getOutputSizes(Class) 的泛型参数只是查询条件，实际返回 android.util.Size；这里显式收窄类型。 */
    @Suppress("UNCHECKED_CAST")
    private fun outputSizes(map: StreamConfigurationMap, klass: Class<*>): Array<android.util.Size> =
        (map.getOutputSizes(klass) as? Array<android.util.Size>) ?: emptyArray()

    /** 选最接近目标分辨率的可用尺寸；MediaRecorder 尺寸优先，必要时回退到 SurfaceHolder/SurfaceTexture。 */
    private fun chooseSize(map: StreamConfigurationMap, wantW: Int, wantH: Int): Pair<Int, Int>? {
        val candidates = sequenceOf(
            outputSizes(map, MediaRecorder::class.java),
            outputSizes(map, SurfaceHolder::class.java),
            outputSizes(map, SurfaceTexture::class.java),
        ).firstOrNull { it.isNotEmpty() } ?: return null
        val chosen = candidates
            .filter { it.width > 0 && it.height > 0 }
            .minByOrNull { abs(it.width - wantW).toLong() + abs(it.height - wantH).toLong() }
        return chosen?.let { it.width to it.height }
    }

    /** 文件名由代码生成/白名单清洗，输出目录固定在 workspace/dsh-media，并复用工作区边界校验。 */
    private fun outputFile(ctx: Context, prefix: String, ext: String, nameHint: String): File {
        val root = workspacePath()
        val dir = File(root, "dsh-media").also { it.mkdirs() }
        val safe = nameHint.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_.-]"), "_")
            .take(48)
        val unique = UUID.randomUUID().toString().take(8)
        val base = if (safe.isBlank()) "dsh-$prefix-${System.currentTimeMillis()}-$unique"
        else "$safe-$unique"
        val file = File(dir, "$base.$ext")
        if (!insideWorkspace(file.path, root)) {
            throw IllegalArgumentException("输出路径超出工作区：$root")
        }
        return file
    }

    private fun durationMs(file: File): Long? = try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(file.absolutePath)
        val value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        retriever.release()
        value?.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }

    private fun releaseRecorder(recorder: MediaRecorder) {
        try { recorder.reset() } catch (_: Exception) {}
        try { recorder.release() } catch (_: Exception) {}
    }

    /** 先停预览再关相机，最后释放 recorder；任一步失败都不影响其余清理。 */
    private fun cleanup(
        recorder: MediaRecorder,
        camera: CameraDevice?,
        cameraSession: CameraCaptureSession?,
        thread: HandlerThread?,
    ) {
        try { cameraSession?.stopRepeating() } catch (_: Exception) {}
        try { cameraSession?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        releaseRecorder(recorder)
        try { thread?.quitSafely() } catch (_: Exception) {}
    }

    private fun ok(vararg fields: Pair<String, Any?>): JSONObject {
        val out = JSONObject().put("ok", true)
        for ((key, value) in fields) out.put(key, value ?: JSONObject.NULL)
        return out
    }

    private fun fail(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
}
