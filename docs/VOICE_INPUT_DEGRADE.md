# 语音识别 Android 远程 ASR 降级修复（源码改动，未构建/未安装）

> 时间盒内交付。边界遵守：未构建、未安装 APK、未 adb 改状态、未改 GitHub、未碰触摸/侧栏/终端/模型菜单/workspace 功能代码。凭据只走既有通道，未写入任何仓库文件、源码或日志。
>
> 本轮只改源码：Kotlin 宿主新增 `dsha.asr.transcribe`，上游 SenseVoice 设备降级分支改为真实调用 DeepSeek 官方 ASR，**没有**让 `sherpa-onnx-node` 在 WebView Worker 中"跑起来"，也没有伪造本地识别能力。

---

## 1. 错误从哪来（触发链）

1. `packages/experimental/speech-to-text-sensevoice/src/index.ts:22-30` 的 `isWorkerRuntime()` 在 `process.title === 'dsh-webworker'` 或存在 `__DSH_DEVICE_TOKEN__` / `__DSHA_DIRECT_WRITE__` 时返回 true。Android Worker 满足该条件，所以进入 `:38-41` 的 `installDeviceSpeech()` 分支，不注册本地 recognizer。
2. 原 `src/device-compat.ts:48-54` 注册 `location:'cloud'` 的占位 provider，`transcribe()` 直接 `throw new DeviceSpeechError('No local speech model can run on the Android device…', 'DEVICE_REMOTE_API_REQUIRED')`。
3. `packages/experimental/api-speech-to-text/src/index.ts:88-109` 的 `SpeechController.transcribe` 捕获任何错误，原样包装成 `RemoteError('speech/transcription-failed', reason)`，`reason` 就是上面那句英文。
4. `packages/experimental/client-ui-voice-input/src/client/failure-text.ts:12-15` 用 `t('failed', {message})` 展示；`locales.ts:101` 的中文是 `语音识别失败：{message}` —— 用户看到的就是 `语音识别失败：No local speech model can run on the Android device…`。

同样的字符串在 `lib/types/device-compat.js:45` 与打包产物 `lib/index.js:926`（另有 `DEVICE_REMOTE_API_REQUIRED` 定义处），三处都已同步替换。

## 2. 为什么"远程降级"没走到（证据）

不是 `DEVICE_REMOTE_API_REQUIRED` 判断条件不成立，也不是 adapter 把降级分支删了。真实原因是**降级分支从来只是一个错误码/一句提示，没有任何代码接住它**：

- 全仓搜索 `DEVICE_REMOTE_API_REQUIRED`，命中只有 `device-compat.ts` / `lib/types/device-compat.js` / `lib/index.js` 三处**抛出点**，没有任何 `catch` / `switch` / handler 消费该 code（见 `grep -R DEVICE_REMOTE_API_REQUIRED packages/`）。
- `packages/experimental/speech-to-text/src/index.ts:186-192` 的 `transcribe()` JSDoc 明确写着 "Execute exactly the resolved provider; **no fallback sends audio elsewhere**"。注册表设计上就不做自动故障转移。
- `api-speech-to-text` 的 catch 只做 `RemoteError` 包装，没有按 code 改写或改派 provider。
- 宿主侧原本也没有 ASR 桥：`LocalDshHost.respondRpc()` 只有 `media.*` → `MediaCapture.call()`，而 `MediaCapture.recordAudio()` 只产出 m4a(AAC)/3gp(AMR-NB)（`MediaCapture.kt:33,84-100`），DeepSeek ASR 只收 WAV/Ogg Opus，因此"用 media_record + 远程 API"在设备上实际无路可走。
- 旁证：`android/_tools/mp_packages/_npmpack/dsh-pet-extract/package/src/host/voice/builtin-deepseek-asr.ts:14-47` 早就写好了同一端点的 multipart 调用，但那是 dsh-pet 自己的 provider 注册表，与 `ctx.speechToText` 不互通，voice-input-bundle 用不到。

结论：**缺的是"把音频送到远程 API"的宿主实现与插件接线**，不是配置 key 的问题（当然没 key 时也应给清晰提示，见 §5）。

---

## 3. 修法与改动清单

### 3.1 宿主侧（新增真实能力）

| 文件 | 改动 |
|---|---|
| `android/app/src/main/java/ai/deepseek/dsh/android/host/DeepSeekAsr.kt`（新增） | `dsha.asr.transcribe` 的完整实现：入参 `path`（工作区音频文件，canonical 边界校验）或 `audioBase64`；本地校验 8 MiB / WAV 头 / 120 秒；HTTPS multipart POST；解析响应；错误信封。 |
| `.../host/LocalDshHost.kt:91-93,1707-1718` | 注入 `private val asr by lazy { DeepSeekAsr(context) }`；在 `respondRpc()` 的 `media.*` 分支后路由 `dsha.asr.transcribe`。该方法不在 `PUBLIC_RPCS`，自动继承"必须带本机 token"的白名单默认拒绝门禁。失败提升为 RPC 级 `{ok:false,error}` 信封。 |

要点：
- 文件读取限定在 `DirectoryPicker.selectedPath()` 的文件型工作区内；`content://` SAF 工作区明确报 `WORKSPACE_NOT_FILE_BACKED`，不静默失败。
- `audioBase64` 输入写到 `context.cacheDir/dsh-asr/`，调用结束 `finally` 删除，不落仓库、不长期留文件。
- WAV 校验从 RIFF chunk 实际解析 `fmt `/`data`：PCM(1)、8000/16000/22050/24000/32000/44100/48000 Hz、1~2 声道、16-bit；时长 = dataBytes / (rate × channels × 2)。Ogg Opus 只认 `OggS` 魔数，时长交给服务端返回（见限制）。
- 网络用 `HttpURLConnection`，HTTPS，无新增依赖、无明文 HTTP、无 CORS 问题。

### 3.2 插件侧（把占位错误改成真实转写）

| 文件 | 改动 |
|---|---|
| `packages/experimental/speech-to-text-sensevoice/src/device-compat.ts` | 新增 `deviceRpc()`（同源 `/api/<method>` + `X-Dsh-Local-Token`，token 从 `deviceBridge` 服务或 `__DSH_DEVICE_TOKEN__` / `__DSH_LOCAL_TOKEN__` 读，与 `device-tools` / CUA device-compat 同款）；`transcribe()` 把 WAV 字节 base64 交给 `dsha.asr.transcribe`，返回 `{text, audioSeconds, inferenceSeconds}`；provider 名改为 `device remote ASR`。 |
| 同包 `lib/types/device-compat.js`、`lib/index.js`（tsdown 打包产物） | 同步手工补丁，**保持运行时产物与源码一致**（本轮按要求不跑构建）。 |
| 同包 `src/index.ts`、`lib/index.js`、`lib/types/index.js` | warn 文案改为指向 `dsha.asr.transcribe`，不再说"directs callers to media_record"。 |
| 同包 `README.md` / `README.zh.md` 的 Known Limitations | 记录 Worker 走远程 ASR、限制与无凭据时的行为。 |

没有动 adapter 的 native 剥离逻辑：`PluginAutoAdapter.kt` 继续剥离原生依赖是对的；缺的桥是通用 RPC，不是给某一个插件硬编码的分支。后续任何 native-dependent 插件都可以复用 `dsha.asr.*` 这条宿主通道，而不用各自想办法在 Worker 里跑原生模块。

---

## 4. API 调用链

```
用户点麦克风（client-ui-voice-input）
  → navigator.mediaDevices.getUserMedia + MediaRecorder
  → Web Audio 重采样为 16 kHz 单声道 PCM16 WAV（audio.ts:13-27 encodeWave）
  → ctx.remote.speech.transcribe({audioBase64, providerId:'sensevoice-local', language})
  → api-speech-to-text SpeechController.transcribe（校验 WAV/base64、8 MiB、120s）
  → SpeechToText.resolve() → sensevoice-local（device-compat provider）
  → deviceRpc('dsha.asr.transcribe', {audioBase64, filename:'voice.wav'})
  → LocalDshHost.respondRpc（本机 token 门禁）→ DeepSeekAsr.transcribe()
      ├─ 读 credential.DEEPSEEK_API_KEY（应用私有 SharedPreferences）
      ├─ WAV 头校验：≤8 MiB、≤120s、16-bit PCM、支持的采样率/声道
      ├─ 写临时文件到 cacheDir（base64 路径）或直接读工作区 path
      └─ POST https://api.deepseek.com/v1/tools/asr
           Authorization: Bearer <key>
           Content-Type: multipart/form-data; boundary=...
           form field: file; filename="voice.wav"; Content-Type: audio/wav
  ← {"request_id":"…","text":"…","duration_ms":3200}
  ← {ok:true, text, duration_ms, request_id, provider:'deepseek-asr'}
  → Transcript{text, audioSeconds, inferenceSeconds} → 插入会话草稿
```

工作区文件调用方（不是浏览器录音）可直接传 `{path:"dsh-media/xxx.wav"}`，宿主从工作区读取字节后走同一条 POST。

## 5. 凭据处理

- 唯一来源：`context.getSharedPreferences("dsh_android", MODE_PRIVATE).getString("credential.DEEPSEEK_API_KEY", "")`，与 `DshHostEngine.kt:184` / `AccountBridge.kt:244` 同一通道；OAuth token 也由 `LocalDshHost.kt:164-174` 写入同一 ref。
- 只放进 `Authorization: Bearer …` 请求头；**不打印、不写日志、不进 RPC 返回值、不写文件**。异常分支只回异常类型名与状态码映射文案，不回原始异常文本（可能含 URL/头）。
- 未配置时返回 `CREDENTIAL_MISSING` → 中文提示"尚未配置 DeepSeek 凭据，请在 设置 → 模型接入 填写 DEEPSEEK_API_KEY"。

## 6. 错误映射（宿主 → UI）

| 场景 | code | 用户看到的中文 |
|---|---|---|
| 无 key | `CREDENTIAL_MISSING` | 尚未配置 DeepSeek 凭据，请在 设置 → 模型接入 填写 DEEPSEEK_API_KEY |
| key 无效 | `CREDENTIAL_INVALID` | DeepSeek 凭据无效，请在 设置 → 模型接入 检查 DEEPSEEK_API_KEY |
| HTTP 400 | `ASR_BAD_AUDIO` | 音频格式错误或缺少文件，请使用 16-bit PCM WAV 或 Ogg Opus |
| HTTP 408 | `ASR_UPLOAD_TIMEOUT` | 上传超时，请检查网络后重试 |
| HTTP 413 | `AUDIO_TOO_LARGE` | 音频超过 8 MiB，请缩短录音 |
| HTTP 429 | `ASR_RATE_LIMITED` | 请求过于频繁，请稍后再试 |
| HTTP 503 | `ASR_BUSY` | 识别服务繁忙，请稍后再试 |
| HTTP 504 | `ASR_TIMEOUT` | 识别超时，请重试或缩短录音 |
| 本地预检超限 | `AUDIO_TOO_LARGE` / `AUDIO_TOO_LONG` | 音频超过 8 MiB / 约 N 秒超过 120 秒，请缩短录音 |
| 格式不对 | `UNSUPPORTED_FORMAT` | 仅支持 16-bit PCM WAV 或 Ogg Opus 录音，当前格式不被接受 |
| 桥不可达 | `DEVICE_TRANSPORT` / `UNAUTHORIZED` | 无法连接本机语音桥 / 缺少设备凭证 |

UI 最终显示为 `语音识别失败：<上述文案>`（`locales.ts:101`），不再是英文的 "No local speech model…"。

## 7. 验证方式（本轮未执行）

按主 agent 统一构建后建议按此顺序验证：

1. **静态**：`node --check` 两个改动后的 JS（本轮已跑，通过）；构建后确认 `lib/index.js` 里不再有旧英文文案，且 `dsha.asr.transcribe` 字符串出现。
2. **RPC 层**：在页面/Worker 用同源带 token 的 POST 调 `/api/dsha.asr.transcribe`，分别传：
   - 无 key → 应得 `CREDENTIAL_MISSING`；
   - 合法 WAV + 有效 key → 应得 `{ok:true,text,duration_ms,request_id}`；
   - 伪造 Ogg 头 / 9 MiB 文件 / 超长 WAV → 应得对应本地预检 code；
   - 用 401 key → 应得 `CREDENTIAL_INVALID`。
   日志里不应出现任何 key 片段。
3. **端到端**：安装含修复的 overlay → 启用 `voice-input-bundle` → 录制一句话 → 停止 → 草稿里出现实际转写文字；断网时应显示 `ASR_TRANSPORT`，无 key 时显示配置引导。
4. **回归**：桌面端（非 Worker）仍走原 SenseVoice 本地 provider，不受本改动影响；`media.recordAudio` / `media.stop` 未改动。

## 8. 限制与风险（如实）

- **未构建、未安装、未实机验证**：Kotlin 编译与端点连通性由主 agent 统一构建/实测。手改的 `lib/index.js` 与 `lib/types/device-compat.js` 是构建产物的同步补丁，下次正规 `pnpm run build:artifacts` 会以 `src/` 重新生成，应保持一致；本轮已核对两处逻辑等价。
- **录音来源**：现有浏览器录音链路本身产出合规 WAV，所以直接复用；`MediaCapture.recordAudio()` 产出的 m4a/3gp **不被 DeepSeek ASR 接受**，本桥不做转码，传这类 `path` 会返回 `UNSUPPORTED_FORMAT`。若将来要支持原生录音文件，需要新增 WAV/Ogg 录制或转码，不在本轮范围。
- **Ogg 时长**：仅识别魔数，本地不能算时长，120 秒限制对 Ogg 由服务端/API 负责。
- **麦克风权限**：浏览器 `getUserMedia` 需要 HTTPS/环回地址与系统权限；被拒时仍是 `client-ui-voice-input` 原有的 `permission` 文案，需用户授权。
- **凭证语义**：`/v1/tools/asr` 以 `Bearer <DEEPSEEK_API_KEY>` 鉴权；若用户只有 OAuth 登录态而私有偏好里没有 `credential.DEEPSEEK_API_KEY`，会走 `CREDENTIAL_MISSING`——这是诚实提示，不是静默改用别的 token。
- **计费/隐私**：音频会离开设备发往 `api.deepseek.com`，按官方计费（0.78 元/小时，限时 5 折 0.39）；provider 标为 `location:'cloud'`，UI 已有"音频将发送至所选云端服务"提示。
- **依赖闭包未解决**：把 voice-input-bundle 整体装进 overlay 仍会踩 `PLUGIN_ADAPTATION_DIAGNOSIS.md` 的 M2（兄弟包不落地）与 M3（patch config 丢失）；本修复只解决"识别能力"这一环，不替代那两项适配器修复。
