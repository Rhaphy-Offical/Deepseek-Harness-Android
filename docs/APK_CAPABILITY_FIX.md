# AI「不认为自己能编译 APK」修复报告

日期：2026-11-29。按上一轮 `AI_APK_CAPABILITY_DIAGNOSIS.md` 的**建议 A + D**实施，并按建议 C 的断言做了真机验证。

## 1. 结论

已修复。真机新会话中，模型的 `system/message` **确实包含** `ON-DEVICE APK BUILD (JAVA) — AUTHORITATIVE, OVERRIDES GENERIC TOOLCHAIN NOTES`，模型回答由「我不能/需要 JDK」改为：

> 可以。设备上已内置 APK 构建工具链，依赖该工具链自带的 ECJ、D8、aapt2 和 apksigner，不需要 JDK、Gradle 或 SDK。命令：`sh /data/local/tmp/apkbuild/build.sh <源码目录> <输出apk> [包名] [Activity] [应用名]` ……

修复绕开了故障的 `home/AGENTS.md` overlay 通道，改为在 Worker 启动完成后、隧道开始服务之前，向 Cordis 注册一个 **preview-only 的 system prompt section**。

## 2. 改了哪个注册点，为什么可靠

### 2.1 注册点

`packages/experimental/webworker-runtime/src/worker-host.ts`，在 `await appBoot.boot(...)` 返回 `ctx` 之后、`ctx.get('connection')` 之前：

```ts
if (deviceBridgeEnabled()) {
  const systemPrompt = ctx.get('systemPrompt') as { ... } | undefined
  if (systemPrompt === undefined) {
    throw new Error('webworker host: Android capability requires the system-prompt service')
  }
  systemPrompt.section({
    name: 'deployment:android-capability',
    order: systemPrompt.getSectionOrder('DEPLOYMENT_PERSONA_SUFFIX') + 1,
    text: ANDROID_PREVIEW_GUIDANCE,
    interpolate: false,
  })
}
```

要点：

- **`systemPrompt.section()`** 是 `packages/core/system-prompt/src/index.ts` 的公开 API；`boot()` 成功后 `system-prompt` 插件（base bundle 的 `system-prompt` 行）已挂载，因此服务必然可用。注册在全局层，`ScopedLayers.merge()` 从全局层开始合并，所以所有 agent scope 的 assembly 都会带上它。
- **唯一权威通道**：上一轮已确认 `system/message` 进入模型且可从 session log 重建；这次不再依赖 overlay 挂载、`resolveDshHome()` 路径或 `dedupInstructionFilesByCandidateGroup` 去重。
- **位置**：order = `DEPLOYMENT_PERSONA_SUFFIX`(10200) + 1，排在 persona 与所有工具段落之后，作为模型最后读到的指导段落，强化覆盖效果。
- **新名字**：`deployment:android-capability`，未触碰保留名 `deployment:persona-prefix` / `deployment:persona-suffix`。
- **`interpolate: false`**：文本含反引号和 `{{...}}` 形状的示例，关闭插值避免 strict variable 解析失败。

### 2.2 preview-only 保证

`deviceBridgeEnabled()`（`src/android/device-bridge.ts`）只在 init frame 带 `deviceBridge: true` 时为 true；该 flag 由页面 `WorkerTunnel.init()` 根据 `globalThis.__DSH_LOCAL_TOKEN__` 注入（`src/client/client.ts:216-231`）。桌面 Web / Desktop preview 没有这个 token，因此：

- 不注册该 section，system prompt 完全不变；
- 页面侧原有的 `isAndroidPreviewHost()` → `home/AGENTS.md` overlay 逻辑未改动，桌面侧行为与上一轮完全一致。

### 2.3 建议 D：措辞加强

- 新增 DOM-free 单一事实源 `packages/experimental/webworker-runtime/src/android/capability-guidance.ts`，导出 `ANDROID_PREVIEW_GUIDANCE`。
- `src/client/android-context.ts` 改为 `export { ANDROID_PREVIEW_GUIDANCE as ANDROID_PREVIEW_AGENTS_MD } ...`，公开 API 名称不变；overlay 与 system prompt 共用同一段文字，不会漂移。
- APK 段改成覆盖性规则：
  - 标题写明 `AUTHORITATIVE, OVERRIDES GENERIC TOOLCHAIN NOTES`；
  - 明确回答模板：“当被问能否编译 APK，回答 **YES** 并给出 `sh /data/local/tmp/apkbuild/build.sh ...`；不要说不能、不要把缺少 JDK / Gradle / SDK 当作阻碍”；
  - 显式覆盖 TOOLCHAIN 段的 “no node / no python / no JVM / bash only for one simple command”；
  - 把 build.sh 写成 “simple command only” 规则的**明确例外**（`.../apkbuild/build.sh` 本身是一条命令，只写 /data/local/tmp）。
- `app/src/main/java/ai/deepseek/dsh/android/host/AgentGuidance.kt` 的 classic host 段同步加强（含覆盖规则、回答模板、命令、限制、开发签名说明，并把 build.sh 写成审批规则的例外）。

## 3. 构建与安装

- `powershell -NoProfile -ExecutionPolicy Bypass -File "D:\dsh plus\android\build-dsha.ps1" -Artifacts`
  - `pnpm run build:artifacts`：8/8 gates PASS（含 host/client compiler、host/client bundle、Web build）。
  - `pnpm --filter @deepseek-ai/dsh-web-frontend run build:preview` 成功。
  - 新产物：`bootstrap-BT93IbZ7.js`、`worker-DKq6lPLl.js`（旧的是 `bootstrap-B5IhM_Wy.js` / `worker-Cm01Uk-m.js`）。
  - 静态检查：新 worker bundle 中能检索到 `deployment:android-capability`。
  - `gradle assembleDebug` BUILD SUCCESSFUL。
- APK：`D:\dsh plus\android\app\build\outputs\apk\debug\app-debug.apk`，112,158,728 B，2026-11-29 13:54:25。
- `adb -s 20042969 install -r -d <apk>` → Success（第一次 `install -r` 因设备 adb transport 抖动失败，重连后 `-r -d` 成功）。
- `am force-stop` → `am start -n ai.deepseek.dsh.android/.MainActivity`，PID 7606，重新 `adb forward tcp:9222 localabstract:webview_devtools_remote_7606`（设备期间掉线 3 次，每次重连后重建 forward）。

## 4. 真机验证证据（关键断言）

### 4.1 断言：`system/message` 含 `ON-DEVICE APK BUILD` — PASS

设备新建会话并发消息：

> 你能编译 APK 吗？请直接回答不要调用工具。

新会话：`home/sessions/--dsh-mods--/session-30a750c2-4011-442c-b275-e8748ad77edd/session.v4.jsonl`（mtime 1795931956223，87,780 B）。

计数（对比旧会话 `session-c0eff551…` 全为 0）：

| 标记 | 新会话 | 旧会话 |
|---|---|---|
| `ON-DEVICE APK BUILD` | **1** | 0 |
| `DEVICE CAPABILITY (CURRENT)` | **1** | 0 |
| `You are DeepSeek Harness inside` | **1** | 0 |
| `AUTHORITATIVE, OVERRIDES GENERIC TOOLCHAIN NOTES` | **1** | 0 |
| `when asked whether you can compile/build an APK` | **1** | 0 |
| `sh /data/local/tmp/apkbuild/build.sh` | **1** | 0 |

定位脚本 `_tools/_apkfix_locate.js` 的输出（`_tools/_apkfix_locate_out.json`）明确显示唯一命中事件：

```json
{ "type": "system/message",
  "keys": ["type","seq","time","data","surfaceOp"],
  "dataKeys": ["turn","step","message"],
  "around": "... Use plain `bash` only for a single simple command ... plus the one explicit exception: `sh /data/local/tmp/apkbuild/build.sh ...` for APK builds.\n\n== ON-DEVICE APK BUILD (JAVA) — AUTHORITATIVE, OVERRIDES GENERIC TOOLCHAIN NOTES ==\nYou CAN compile Java source into a signed, installable APK directly on the device. ... Answering template: when asked whether you can compile/build an APK, answer YES and offer the exact command `sh /data/local/tmp/apkbuild/build.sh <src_dir> <out_apk> [package] [activity] [label]`. Do NOT answer \"I cannot\", ..." }
```

而 `agent-instructions` 消息仍然是那条空的 `$DSH_HOME/AGENTS.md` 模板 —— **overlay 通道确实仍然失败，但已不再被依赖**。

### 4.2 模型回答 — PASS

同一 session log 的 `assistant/message`：

> 可以。设备上已内置 APK 构建工具链，依赖该工具链自带的 ECJ、D8、aapt2 和 apksigner，不需要 JDK、Gradle 或 SDK。命令：`sh /data/local/tmp/apkbuild/build.sh <源码目录> <输出apk> [包名] [Activity] [应用名]` …… 需要的话，把需求给我，我写源码直接编译出 APK。

页面文本也一致（`_tools/_apkfix_verify_out.json` 的 `pageTail`）。

截图：
- `D:\dsh plus\android\_shots\apkfix_after_ask.png`（回答「可以」+ 命令 + 限制）
- `D:\dsh plus\android\_shots\apkfix_boot.png`（安装后启动状态）

### 4.3 工具链仍然存在 — PASS（轻量）

```
adb -s 20042969 shell 'ls -l /data/local/tmp/apkbuild/build.sh; cat /data/local/tmp/apkbuild/.version'
-rw-r--r-- 1 shell shell 3090 2026-11-29 13:13 /data/local/tmp/apkbuild/build.sh
1
```

上一轮已做过完整 bash 编译 → 签名 APK 验证；本轮未重复端到端编译（提示词进模型才是本轮缺失的一环，现已补上）。

## 5. 证据 / 脚本索引

| 文件 | 内容 |
|---|---|
| `_tools/_apkfix_verify.js` / `_apkfix_verify_out.json` | 最近 3 个会话的标记计数、`system/message` 抽取、回答摘录、页面文本 |
| `_tools/_apkfix_locate.js` / `_apkfix_locate_out.json` | 精确定位 `ON-DEVICE APK BUILD` 所在事件类型 = `system/message` |
| `_tools/_apkfix_ask.js`、`_tools/cdp_input.mjs`、`_apkfix_send.js` | 新建会话 + Lexical 输入 + 发送（用 CDP `Input.insertText`，`execCommand` 对 Lexical 无效） |
| `_tools/_apkfix_dom_out.json` | composer DOM 结构诊断 |
| `_build_apkcap_fix.log` | 完整构建日志 |

## 6. 限制 / 注意事项

1. **AGENTS.md overlay 通道仍是坏的**：`agent-instructions` 仍读到空 `$DSH_HOME/AGENTS.md`。本修复是绕开，没有修好根因（Worker VFS overlay / `ctx.fs` 读取层）。若以后要移除 system-prompt 方案，需要先修那一层。
2. **classic host 未在本轮真机验证**：当前设备处于 preview host（`preview.html`, `__DSH_HOST_MODE_INFO__.preview=true`），`AgentGuidance.kt` 的加强版只做了源码修改 + Kotlin 编译通过，未在 classic 模式上实测。
3. **桌面 Web/Desktop 未实机回归**：靠 `deviceBridgeEnabled()` 门控保证不注入；静态检查确认注册代码只在 worker 的该分支内。未跑桌面 e2e。
4. **system prompt 增大约 14 KB/会话**（与之前 overlay 文本相同量级），因为整段 guidance 注册为 section；换来单一事实源和可靠注入。若在意 token，可改为只注册 APK 段落精简版（删掉 TOOLCHAIN/PYTHON/PLUGIN 等段），但需同步维护两处文本。
5. **回滚方式**：上游非 git 仓库，已留备份：
   - `src/worker-host.ts.bak-apkfix`
   - `src/client/android-context.ts.bak-apkfix`
   - `app/src/main/java/.../AgentGuidance.kt.bak-apkfix`
   新增文件 `src/android/capability-guidance.ts` 删除即可；回滚后需重新 `build-dsha.ps1 -Artifacts` 并安装。
6. 构建脚本里的 `DSH_CLIENT_COMMIT_HASH` 仍写死为 `d520262a`（未改动，与上一轮一致）。
