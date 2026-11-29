# DSHA Android 插件适配诊断（只读分析，2026-11-29）

> 任务来源：用户「似乎其他插件的适配情况不是很好耶？参考 adb」+ 补充「当前的内置插件似乎有点问题？例如：语音识别那个插件」。
>
> **边界**：未改任何源码、未构建、未安装 APK。全部结论来自 `adb logcat`、CDP 只读 DOM/RPC 查询、从设备 HTTP 取回归档的 overlay、以及源码静态阅读。
>
> **设备**：仅 `20042969`（平板）在线；`ZY32MZXR7D` 未连接，未测。包 `ai.deepseek.dsh.android`，`lastUpdateTime=2026-11-29 13:55:07`，当前 Worker bundle `worker-DKq6lPLl.js`。
>
> **重要时效声明**：分析期间源码被其他 agent 并发修改（例如 `PluginManager.kt` 在本次读取中新增了 `uiStates()/setUiState()`，`PluginManager.kt:73-108`）。本文所有 `文件:行号` 以 **2026-11-29 14:50 左右的工作区快照**为准；设备上的 APK 是 13:55 安装的旧快照，运行时行为以 CDP/logcat 实测为准，不要把两者混为一谈。

---

## 0. 结论速览

1. **当前 4 个已安装 overlay 中，2 个真失败**：`dsh-whale-widget` 编译失败；`dsh-mnemon` 因 6 个兄弟包未落地 + bundle 配置被丢弃，8 个 entry 未激活。这不是"看起来不好"，而是 adb 里有明确 `8 entries did not activate`。
2. **根因是通用适配器的三个具体缺口，不是玄学**：
   - `export default {`（多行对象）被降级成 `exports.default = {;` → 语法错误（**可修 bug**）。
   - 安装器只把当前包的文件写进 `node_modules/<包名>/`，**不做依赖闭包**，兄弟包（dsh-mnemon-source-*、语音包族）永远不在镜像里（**可修缺口**）。
   - `buildHomePatch()` 只保留 `- id` / `name`，丢掉 `group: true` 与嵌套 `config`（**可修缺口**，与旧报告里 ouroboros `reading 'transport'` 同一类）。
3. **语音识别插件没有真正装进运行时**：`assets/plugins` 无 speech/voice/asr/whisper 文件；运行时 80 个 entry 无语音；logcat 无语音加载日志；已安装 overlay 也只有 4 个非语音包。但 UI 上确实出现过一张"语音输入"卡片（文案逐字匹配上游 `voice-input-bundle/locale/zh.json:3-4`），说明**前端插件目录里有条目、运行时却没有对应 fiber**——这正是用户"内置插件有问题"的观感来源。若按现有适配器安装，会同时踩中上面第 2、3 条；且 SenseVoice 本地识别依赖 `sherpa-onnx-node` 原生 addon + 子进程 + 1~2GB 模型，**Android Worker 上不可用属于已知限制/必须降级**，不是可修 bug。
4. **"内置插件"面板存在状态语义问题**：面板可见 29 个会话插件 + "该部署没有全局插件"；`plugin.inventory` 桥返回 `unsupported`，`pluginManager/listPlugins` 返回 `UNSUPPORTED`；`setUiState()` 与 `setEnabled()` 的返回值都明确写着 `ui-state-only` / `local-state-only`——**用户开关不会真的停掉 VFS 里的 fiber**。

---

## 1. 插件适配现状表

### 1.1 运行时已激活（CDP 实测 `__DSH_BOOT__.entries`，共 80 条）

| 类别 | 数量 | 状态 | 证据 |
|---|---|---|---|
| APK 内置 `@deepseek-ai/*` 前端/API 模块 | 76 | ✓ 全部出现在 entries | `_tools/_diag_speech_out.json` 的 `entryCount=80`、`speechEntries=[]`；逐项未单独功能测试（**未测**） |
| `dsh-connect-workbuddy` | 1 | ✓ 激活 | console: `[dsh-connect-workbuddy] registered 7 slots` |
| `dsh-pet` | 1 | ✓ 激活（降级） | entries 含 `dsh-pet`；console 持续输出 `[dsh-pet] … pet=main …` 动画日志；`/dsh-pet-7340/config` 每 5s 轮询 200 |
| `@deepseek-ai/dsh-client-ui-directory-picker-browse` | 1 | ✓ 激活 | entries 末条；与当前源码 assets 里的 `...-native` 命名不同，说明 APK 与工作区源码版本不完全一致 |

### 1.2 已安装 overlay（`/api/plugin-overlays` 实测 4 个）

| overlay id | 激活 | 结论 | 关键证据 |
|---|---|---|---|
| `local-dsh-connect-workbuddy-5.34.0` | ✓ | 可用 | entries 含 `dsh-connect-workbuddy`，7 slots |
| `auto-dsh-pet-0.4.9` | ✓ | 可用（降级） | entries 含 `dsh-pet`；Electron/API key 相关降级见 §2.3 |
| `auto-dsh-whale-widget-0.4.2` | ✗ | **语法错误，整个模块没起来** | `14:40:06.577 failed to compile: Unexpected token ';'`；overlay 内 `lib/index.js:735` 为 `exports.default = {;` |
| `auto-dsh-mnemon-0.5.56` | ✗ | **8 个 entry 未激活** | 6 个兄弟包 `package.json is not in the image`；`mnemon-bundle` `reading 'map'` |

### 1.3 设置面板（CDP 只读打开 设置 → 内置插件）

面板原文要点（`_tools/_diag_speech_out.json` → `panelText`）：
- `内置插件 / 查看内置部署的插件列表`
- `会话插件 / 标准模式（默认） / ☐ 29 个会话插件` —— 列出 persona、tool-bash、tool-pwsh（已停用）、tool-plugin-manager（已停用）、workflow-ptc 等 **预设条目**
- `全局插件 / 该部署没有全局插件。`
- `hasSpeechWord: false`、`panelCards: []`（面板没有 `data-dsh-plugin-card` 之类卡片）
- `pluginManager/listPlugins` RPC → `{"ok":false,"error":{"code":"UNSUPPORTED","message":"no local host for pluginManager/listPlugins"}}`
- `window.__DSH_POST__('plugin.inventory',{})` → `{"unsupported":true,"type":"plugin.inventory"}`

**结论**：面板展示的是「会话插件预设快照」，不是 `PluginManager.inventory()` 发现的 `assets/plugins/<module>/client.js` 43 个模块；且开关只改 UI 状态（`PluginManager.kt:95-107` `effect=ui-state-only`）。这两件事叠加，就会让用户产生"内置插件有问题"的观感。

---

## 2. adb 日志证据

原始 dump：`_tools/_diag_big_logcat.txt`（60000 行）；过滤后：`_tools/_diag_plugin_errors.txt`、`_tools/_diag_boot_block.txt`、`_tools/_diag_8entries.txt`、`_tools/_diag_speech_log.txt`。

### 2.1 8 entries 未激活（核心证据）

```
11-29 14:40:06.577 16662 16662 I chromium: [INFO:CONSOLE(1)] "dsh: warning: 8 entries did not activate
11-29 14:40:06.577 16662 16662 I chromium: dsh-whale-widget (dsh-whale-widget): failed to import:
    Error: webworker modules: /dsh/node_modules/dsh-whale-widget/lib/index.js failed to compile: Unexpected token ';'
    (importer chain: /dsh/node_modules/dsh-whale-widget/lib/index.js)
11-29 14:40:06.577 16662 16662 I chromium: mnemon-bundle (dsh-mnemon/bundle):
    TypeError: Cannot read properties of undefined (reading 'map')
    at Group.update (vendor/loader/lib/index.js:251:44)
11-29 14:40:06.577 16662 16662 I chromium: mnemon (dsh-mnemon): failed to import:
    cannot resolve "dsh-mnemon-source-memory-spaces": .../package.json is not in the image
11-29 14:40:06.577 16662 16662 I chromium: mnemon-source-runtime / mnemon-source-documents /
    mnemon-source-memory-spaces / mnemon-source-skills /
    mnemon-strategy-default-three-tier: failed to import: ...package.json is not in the image
```
`14:40:02.955`（include 阶段）与 `14:40:07.005`（hmr 阶段）重复同样错误，说明不是偶发。

### 2.2 语音相关日志：无插件加载错误

`_tools/_diag_speech_log.txt` 共 36 行，全部是系统层：`AHAL: AudioVoice: VoiceSetParameters`、`Voice-Turbonet`、`Cir_MiPlayAudioRecordSettings`，以及 dsh-pet 的 `whisper` 文案输出。**没有任何 speech/voice plugin 的 import/activate/transcribe 日志**——与该插件未安装、未进入 boot 一致。

### 2.3 dsh-pet 的已知降级（不是新故障）

```
14:40:05.361 pet: [dsh-pet] 未找到 Electron 可执行文件：DSH_HOME=/dsh/home ... electron.exe
14:40:05.380 pet: [dsh-pet] ensure failed: webworker modules: cannot resolve "@electron/get": ... not in the image
14:40:05.380 pet: [dsh-pet] desktop pet unavailable
14:40:05.384 pet: [dsh-pet] 余额刷新失败 … credential-missing DEEPSEEK_API_KEY
14:40:05.594 pet: [dsh-pet] 碎碎念生成失败 … no API key for provider route "deepseek-official"
```
与 `MULTI_PLUGIN_TEST_RESULT.md` §5、「A（降级可用）」完全一致：**不是退化**。

### 2.4 日志采集注意

SurfaceFlinger/MIUIInput 每帧刷屏，`-t 1500` 只能覆盖约 1 秒。实际用了 `-t 60000` 才覆盖 boot 时段。后续若再抓，建议直接按 tag 过滤 `chromium`、`LocalDshHost`，否则关键行会被冲掉。

---

## 3. 失败模式分类（含代码证据）

### M1 — `export default` 多行对象降级错误（**bug，可修**）

- 现象：`dsh-whale-widget/lib/index.js failed to compile: Unexpected token ';'`。
- 取回归档：`/api/plugin-overlay?name=auto-dsh-whale-widget-0.4.2` → `_tools/_diag_whale_overlay.tar.gz`，解包 `_tools/_diag_whale_x/`。
- 直接证据：
  ```
  node --check .../dsh-whale-widget/lib/index.js
  lib/index.js:735
  exports.default = {;
                     ^
  SyntaxError: Unexpected token ';'
  ```
  该文件 735 行开始是对象字面量，3275 行以 `}` 结尾（无分号）。
- 代码：`PluginAutoAdapter.kt:51` 的 `exportDefault = ^\s*export\s+default\s+(.+?)\s*;?\s*$` 只匹配一行；`:703-712` 的 `def` 分支无条件 `out.append("exports.default = $value;\n")`。原行 `export default {` 的 `value="{"` 被拼成 `exports.default = {;`。
- 同类历史：`UNIVERSAL_ADAPTER.md` §5.2 第 2、6、7 条修过 `export {…}`、跨行 import、`export const` 等形态，**但没覆盖 `export default <多行对象>`**。因此是现有 19 改写器的覆盖缺口，不是用户环境问题。

### M2 — 多包/sibling 依赖未落地（**可修缺口**）

- 现象：6 条 `cannot resolve "dsh-mnemon-source-*": package.json is not in the image`。
- 归档证据：`/api/plugin-overlay?name=auto-dsh-mnemon-0.5.56` 解包后 `node_modules/` **只有 `dsh-mnemon` 一个目录**；而它自带的 `cordis.patch.yml` 明确插入 6 个兄弟 entry，还有 `dsh-mnemon-provider-*` 等配置引用。
- 代码：
  - `PluginAutoAdapter.kt:822-883` `adaptSources()` 把所有文件统一写到 `node_modules/$packageName/...`，没有依赖闭包/兄弟包解析。
  - `PluginAutoAdapter.kt:445-475` `readWorkspaceFiles()` 在 `:453` 显式跳过任何路径段等于 `node_modules` 的文件，本地目录安装也无法携带依赖。
  - `PluginAutoAdapter.kt:563-601` `checkMetadata()` 只检查 Electron / 原生 / 构建脚本 / 平台 / engines；`:635-652` `collectCompatWarnings()` 只提示 `native/`、`@deepseek-ai/dsh-host-webserver`。**普通 npm 兄弟依赖缺失既不安装也不警告**。
  - `PluginAutoAdapter.kt:1151-1157` `stubbedModules` 白名单不含 `dsh-mnemon-source-*`，因此不会 stub 成 throwing Proxy，loader 直接报 resolve 失败。
- 影响面：所有"bundle/父子包"式插件都会中招（mnemon、语音 voice-input-bundle 等）。

### M3 — patch 的 `group` / 嵌套 `config` 被丢弃（**可修缺口，旧报告同类**）

- 现象：`mnemon-bundle (dsh-mnemon/bundle): TypeError: Cannot read properties of undefined (reading 'map') at Group.update`。
- 归档证据：原 `node_modules/dsh-mnemon/cordis.patch.yml` 里 `mnemon-bundle` 行有 `group: true` 和一大段嵌套 `config:`（含 `mnemon` 的 `routingGuidance/lifecycleEnabled/…`、memory-spaces 的 `providers` 列表等）；生成的 `home/cordis.patch.yml` 把它拍平成 7 条独立 `- insert:`，**全部丢失 group/config**。
- 代码：`PluginAutoAdapter.kt:1764-1868` `buildHomePatch()`；`:1774-1780` `flush()` 只保留 `id` 和 `name`；`:1825` 只输出 `- insert: - id/name`。`:1826-1847` 只对 `dsh-mcp-client` 注入最小 config，属于特例而非通用规则。
- 历史对照：`MULTI_PLUGIN_TEST_RESULT.md` §4 的 ouroboros `reading 'transport'` 正是"config 被 adapter 丢弃"；当时只给 mcp-client 打了特例，未通用化。

### M4 — 已知平台限制（**不是 bug，不可"修"，只能降级/如实标注**）

| 项 | 证据 | 归类 |
|---|---|---|
| dsh-pet Electron 桌宠 / TTS | `cannot resolve "@electron/get"`、`desktop pet unavailable`；`UNIVERSAL_ADAPTER.md` §1.2 #6 | Electron 原生宿主不存在 |
| dsh-pet 凭证 | `credential-missing DEEPSEEK_API_KEY` | 需用户配置 |
| cost-meter 运行时账本 | `UNIVERSAL_ADAPTER.md` §6：`TextDecoder.decode` 类型错误、写入落盘不可靠 | 已标注降级 |
| ouroboros 36 工具 / surfcore QQ·B站·MCP | `MULTI_PLUGIN_TEST_RESULT.md` §4/§6 | 无真实 stdio 子进程/外部服务 |
| SenseVoice 本地识别 | `speech-to-text-sensevoice/src/index.ts:19-26` 明确 `isWorkerRuntime()`；`:30-34` 走 `installDeviceSpeech()`；`device-compat.ts:24-45` 抛 `DEVICE_REMOTE_API_REQUIRED` | 原生 addon + 子进程 + 大模型，Android Worker 不适用 |

### M5 — 面板状态与实际激活脱节（**可修 UI/桥接问题**）

- 面板 `renderList()`（`PluginUiScript.kt:91-127`）只显示 overlay 的 `id/name/size/installedAt`，**没有 activation 状态**；用户看到"已加载 4 个插件"，实际只有 2 个活的。
- `AndroidSettingsScript.kt:281-322` 同理。
- `PluginManager.kt:95-107` `setUiState()` → `effect=ui-state-only`；`:132-145` `setEnabled()` → `effect=local-state-only`；两者都只写 SharedPreferences，注释直言"不会停止 VFS 内的插件"。
- CDP 实测 `plugin.inventory` → `unsupported`；`pluginManager/listPlugins` → `UNSUPPORTED no local host`。`LocalDshHost.kt:1685-1688` 只桥了 `plugin.overlay.*` / `plugin.recover` 等，没有把 `PluginManager` 的 inventory 桥到页面。
- 结论：**开关可用性≠运行时生效**，这是"内置插件似乎有问题"的直接来源之一。

---

## 4. 语音识别插件专项

### 4.1 在当前 APK 中：运行时不存在 / 未安装（但 UI 曾出现目录卡片）

| 检查 | 方法 | 结果 |
|---|---|---|
| `app/src/main/assets/plugins` 文件名 | `Get-ChildItem -Recurse -File` 匹配 `speech\|asr\|voice\|whisper\|transcri\|stt\|audio\|语音\|识别` | **0 命中**（43 个 `client.js` 全是 `@deepseek-ai/dsh-*` 其他模块） |
| 全部 assets JS 内容 | 同上匹配 `语音识别\|speech-to-text\|voice-input\|speechToText` | **0 命中** |
| 运行时 entries | CDP `__DSH_BOOT__.entries`（80 条）filter | `speechEntries: []` |
| 设置 → 内置插件面板（14:5x 快照） | CDP DOM `innerText` | `hasSpeechWord: false`；只有 29 个会话插件 + "全局插件：该部署没有全局插件" |
| 另一时刻的页面（CDP `_diag_flags_out.json`） | DOM `aria-label` / `innerText` | 出现按钮 `查看 语音输入`、`启用 语音输入`，正文含 **"在本机使用 SenseVoice 转写录音，首次使用需安装依赖。"**；该文案逐字来自上游 `voice-input-bundle/locale/zh.json:3-4`（title=语音输入 / description=同上） |
| 再晚一次快照（15:03，`_diag_voice_btn_out.json`） | 同一探针 | `count:0`、`bodyContext:none`、`entriesVoice:[]` —— UI 已被并发改动/切页，卡片消失；该 UI 证据属**瞬时、低置信度**，不作为"稳定复现"结论 |
| adb logcat | `_tools/_diag_speech_log.txt` | 无任何 speech plugin import/activate 日志 |
| 已安装 overlay | `/api/plugin-overlays` | 4 个：workbuddy / dsh-pet / whale-widget / mnemon，**没有语音** |
| APK assets 全量搜索 | `voice-input-bundle|dsh-experimental-voice|SenseVoice|speech-to-text` | **0 命中**（上游 locale 文案不在 APK 静态资源里；可能来自前端 bundle 的预设/远端目录或并发改动） |

**症状判定（如实）**：
- **确定的部分**：语音插件**没有进入运行时**（无 entry、无 overlay、无日志），所以即便在 UI 上点了"启用"，也不会真的启动识别 fiber —— 这是 **UI 目录条目与运行时不一致**（M5），可修。
- **低置信度部分**：界面曾出现"语音输入"卡片及 SenseVoice 安装引导文案，但后续快照未能稳定复现，也**未点击验证**"启用"后的具体反馈；因此不声称"点击后报某某错"。
- **可静态判定的部分**：即使按现有适配器装上，会踩 M2（多包依赖不落地）+ M3（config 丢弃）；本地 SenseVoice 则必然走 `DEVICE_REMOTE_API_REQUIRED` 降级。
- 用户若指某个具体第三方语音包（npm 上的 speech/whisper 插件），当前设备没有其实例，本轮**未测其安装与识别链路**（按要求没有安装 APK / 没有改设备状态）。

### 4.2 上游声明与安卓可适配性

上游存在但**未打进 APK** 的实验包（均在 `D:\dsh plus\deepseek-harness-master\deepseek-harness-master\packages\experimental\`）：

| 包 | 声明 / 依赖 | 证据 |
|---|---|---|
| `voice-input-bundle` | `package.json` `dependencies` 含 4 个 `workspace:*` 兄弟包：`speech-to-text`、`speech-to-text-sensevoice`、`api-speech-to-text`、`client-ui-voice-input`；`cordis.patch.yml` 插入 4 个 entry，其中 `speech-to-text` 带 `config.defaultProvider: sensevoice-local`，`sensevoice` 带 `dataRoot: !!js dshHomePath('speech-to-text','sensevoice')` | `voice-input-bundle/package.json`、`cordis.patch.yml` |
| `speech-to-text-sensevoice` | `dependencies.sh sherpa-onnx-node: 1.13.8`（原生 Node-API addon）；`peerDependencies` 含 `dsh-subprocess`；描述为 "Local SenseVoice ONNX transcription with a managed sherpa-onnx process"，模型首次使用下载、int8 约 1GB / fp32 约 2GB | `speech-to-text-sensevoice/package.json`、`src/index.ts:46-49` |
| 运行时降级路径 | `src/index.ts:19-26` 检测 `process.title==='dsh-webworker'` 或 `__DSH_DEVICE_TOKEN__`；`:30-34` warn 后 `installDeviceSpeech()`；`src/device-compat.ts:24-45` 抛 `DeviceSpeechError('…', 'DEVICE_REMOTE_API_REQUIRED')`，引导用 `media_record`/`media.recordAudio` + remote API | 同上 |
| `api-speech-to-text` | `src/index.ts:28-108` 通过 `TypertRemoteService`（namespace `speech`）暴露 `catalog/follow/configure/prepare/transcribe`；转写走 `ctx.speechToText.transcribe`，需真实 provider + 网络/凭证 | `api-speech-to-text/src/index.ts` |

**归类**：
- **安卓不适用 / 必须降级**：SenseVoice 本地识别（`sherpa-onnx-node` 原生 addon + 子进程 + GB 级模型），这是上游自己已承认并内置降级路径的限制，**不应尝试在 WebView Worker 里"修好"**。
- **可修适配缺口**：若将来要把语音包打进来，会立刻踩中 M2（5 个包只装 1 个 → `cannot resolve`）和 M3（`config.defaultProvider` / `dataRoot` 被 `buildHomePatch` 丢弃 → 默认值失效）。这才是"适配不好"的可修部分。
- **UI 缺口**：当前面板没有语音卡片，也没有任何开关能控制它；若要支持，需要先决定是"内置 + 降级 provider"还是"明确标注不支持"。

**建议的最小降级方案**（不改源码前提下可验证）：录音走宿主 `media.recordAudio`，转写走已激活的 `@deepseek-ai/dsh-typert-registry` + remote API provider；本地 SenseVoice 只在桌面端保留。这与上游 `device-compat.ts` 的设计一致。

---

## 5. 与之前报告的关系：新缺口，不是菜单/workspace 退化

| 对照项 | 结论 |
|---|---|
| `MULTI_PLUGIN_TEST_RESULT.md` 的 6 插件（cost-meter / billion-context / web-ui / ouroboros / pet / surfcore） | 本次失败的 whale-widget 0.4.2、mnemon 0.5.56 **都不在**那份清单里，是用户新安装的插件；不能算旧项的退化。 |
| `UNIVERSAL_ADAPTER.md` 的 19 改写器 | 确实修好了 cost-meter 的 10 层错误链；但 `export default <多行对象>`、依赖闭包、通用 bundle config 三条不在 19 条覆盖内。属于**已知能力的边界**，不是"改坏了"。 |
| Worker bundle 从 `worker-Cm01Uk-m.js` → `worker-DKq6lPLl.js` | 前端多次重建（菜单/workspace/模型下拉改动）的正常产物变化；本轮插件错误均发生在 Kotlin 适配产生的 overlay/VFS 层，与 UI 改动无因果关系。**未直接反编译 APK 内改写器字节码**，因此"APK 内是否 19 条全量"属未直接验证项，但从错误形态看不是改写器回退（回退会复现 cost-meter 那串错误，而本次设备未装 cost-meter）。 |
| dsh-pet 的 Electron / key 降级 | 与旧报告一致，非退化。 |
| ouroboros `reading 'transport'` | 本次 mnemon `reading 'map'` 是**同一根因的新实例**（patch config 丢失），说明当时的 mcp-client 特例应升级为通用规则。 |

---

## 6. 修复建议（按优先级，只读分析，不含实施）

### P0-1 修 `export default` 多行对象
- **文件**：`app/src/main/java/ai/deepseek/dsh/android/host/PluginAutoAdapter.kt:703-712`（`lowerEsm` 的 `def` 分支），配合 `:51` 的 `exportDefault` 正则。
- **做法**：`value` 以 `{`/`[`/`(` 结尾时不要追加 `;`（让原对象闭合行 `}` 自然成为表达式结尾）；或在 lowerEsm 前加一条 `normalizeDefaultExport` 改写器，把 `export default <expr>` 变成 `const __dsh$default = <expr>` + 文末 `export { __dsh$default as default }`。后者更稳，且能覆盖 `export default (async () => …)` 等形态。
- **补测**：在 `_tools/plugin-adapter/universal_pipeline_selftest.js` 增加「`export default {` 多行对象」样本，并为 whale-widget overlay 跑一次 `node --check` 级别的静态断言。
- **风险**：低。只影响 `export default` 分支；需确认 `exports.default` 回写时序不变。

### P0-2 依赖闭包 / 缺失依赖 fail-fast
- **文件**：`PluginAutoAdapter.kt:178-228`（npm 安装）、`:304-371`（workspace 安装）、`:822-883`（`adaptSources`）、`:445-475`（workspace 扫描）、`:563-601`（`checkMetadata`）。
- **做法**：
  1. 从包 manifest 的 `dependencies` 中筛出**非原生、非 Electron、非 Worker builtin** 的 `dsh-*` / 普通 JS 兄弟包；按 registry tarball 逐个下载并写入同一 overlay 的 `node_modules/<dep>/`，复用同一套改写器。
  2. 至少先做**明确告警 + 可诊断结果**：在 `warnings` / 安装结果里列出"缺失依赖：xxx（overlay 未包含，entry 可能不激活）"，并在 `buildHomePatch` 中**不要为没有源码的包生成 `- insert:` 行**（当前 mnemon 的 6 条 insert 就是"有 entry 无代码"）。
  3. workspace 路径：不要无条件跳过 `node_modules`（`:453`），至少允许显式的兄弟包目录随包打包，并保留包边界。
- **风险**：中。需要额外下载/体积上限控制（现 `MAX_TARBALL_BYTES` / 256MB 总量口径），且要避免把原生包误拉进来。

### P1-1 patch 通用保留 `group` / `config`
- **文件**：`PluginAutoAdapter.kt:1764-1868`，尤其 `:1774-1780` `flush()` 与 `:1825`。
- **做法**：对 `- insert:` 行解析并保留 `group: true`、简单标量 `config`、`!!js` 表达式则按安全策略降级为警告（不要静默丢）；把 `:1826-1847` 的 mcp-client 特例泛化为"任意 entry 的最小安全 config 注入"。
- **风险**：中。YAML `!!js` 在 Worker 侧能否求值需实测；错误的 config 可能触发 boot 503，必须保留现有 YAML scalar 自检与恢复中心兜底。

### P1-2 面板显示真实激活状态 + 打通 inventory 桥
- **文件**：`PluginUiScript.kt:91-127`、`AndroidSettingsScript.kt:281-322`、`LocalDshHost.kt:1685-1688`（加桥）、`PluginManager.kt:95-107/132-145`（状态语义文案）。
- **做法**：列表项旁边显示"已激活 / 未激活 / 降级"，数据源用 `__DSH_BOOT__.entries` + `plugin.recovery.status`；把 `plugin.inventory` 暴露成页面可调用 RPC，或在面板里注明"开关仅改 UI 快照，实际停用请到恢复中心"。
- **风险**：低~中。主要是 UI 与文案；不要顺手把 `ui-state-only` 变成"真的停 fiber"，那会引入恢复中心语义冲突。

### P2 语音识别
- 若决定**不支持**：在面板/文档中标注"语音识别（本地 SenseVoice）在 Android 不适用；请用设备录音 + 远端 API"，避免用户反复尝试；不要伪造 provider 能力。
- 若决定**支持**：先把 5 个上游包整体适配成一个多包 overlay（依赖闭包 + patch config 保留），再验证运行路径落在 `device-compat.ts` 的 `DEVICE_REMOTE_API_REQUIRED` 降级上，并确认 remote API 的网络/凭证可用；**不要尝试让 `sherpa-onnx-node` 在 WebView Worker 中运行**。

---

## 7. 未测项（如实标注）

1. 未对 43 个 `assets/plugins/@deepseek-ai/*/client.js` 逐项启停/功能验证——只确认它们出现在 80 条 boot entries 中。
2. 未把语音插件实际安装到设备上验证（按要求不安装 APK、不改状态）；语音结论来自 assets/entries/DOM/logcat 的"运行时不存在"证据 + 上游源码的静态可适配性分析。未点击验证"语音输入"卡片上的"启用"按钮，也未稳定复现该卡片。
3. 未验证修复建议实施后 whale-widget / mnemon 是否真能激活（本任务只读）。
4. 未测手机 `ZY32MZXR7D`（当前未连接）。
5. 未直接反编译已安装 APK 内的 Kotlin 字节码确认改写器版本；"19 条全量"来自源码与 `UNIVERSAL_ADAPTER.md`，属间接证据。
6. 面板里 29 个会话插件中 `tool-bash`、`tool-pwsh`、`tool-plugin-manager`、`plugin-market/tools` 显示"已停用"，本轮未逐一验证是否为预期策略（旧报告 `PLUGIN_COMPAT_AUDIT.md` 有相关背景）。
7. `plugin.recovery.status` 的正确 RPC 路径本轮未穷举（首次探针得到 `not found`），未据此下结论。

---

## 附：本轮生成的可复核产物（均在 `_tools/`）

- `_diag_full_logcat.txt` / `_diag_big_logcat.txt`：原始 adb dump
- `_diag_plugin_errors.txt`、`_diag_boot_block.txt`、`_diag_8entries.txt`、`_diag_install_log.txt`、`_diag_speech_log.txt`：过滤结果
- `_diag_probe_state.js`、`_diag_speech_probe.js`、`_diag_flags_probe.js`、`_diag_voice_btn.js`、`_diag_fetch_overlay.js`：只读 CDP 探针
- `_diag_whale_overlay.tar.gz`、`_diag_whale_x/`、`_diag_mnemon_overlay.tar.gz`、`_diag_mnemon_x/`：从设备 HTTP 取回的 overlay 归档与解包
- `_diag_speech_out.json`、`_diag_flags_out.json`、`_diag_voice_btn_out.json`：面板/RPC/DOM 实测结果
