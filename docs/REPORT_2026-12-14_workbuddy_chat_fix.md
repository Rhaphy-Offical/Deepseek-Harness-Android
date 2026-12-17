# 2026-12-14 WorkBuddy 对话链路修复（真机 PASS）

> 症状：`dsh-connect-workbuddy` 在 DSHA 内能装、能激活、设置页正常、账号 signed-in，
> 但选 WB 模型发起对话必失败。用户截图显示两类失败原因：
> ① `500 {"error":{"message":"TypeError: timingSafeEqual is not a function","type":"internal","code":"internal"}}`；
> ② 重试 5 次后 `model "hy4flash-free" returned a completed response with no content`（EMPTY_RESPONSE）。

---

## 根因（机制级，已修复）

**Worker 的 `node:stream` shim 里 `Readable.fromWeb()` 是坏的。**

完整证据链（全部真机取证）：

1. 插件 provider 链路：pi-ai（`@earendil-works/pi-ai` openai-completions）→
   `fetch(http://127.0.0.1:<shim端口>/v1/chat/completions)` → 适配器注入的**进程内传输**
   （`__dshWbCreateServer` FakeServer，overlay `lib/index.js` 顶部）→ 插件 loopback shim
   `handle()` → `bearerOk()` → `chatCompletions()` → `client.chatStream()` →
   `fetch('https://www.workbuddy.ai/v2/chat/completions')`（国际版/CN 按模型区域）→
   改道 Kotlin 同源代理 `/api/wb-upstream/<host>/…`。
2. 每一跳都实测通过：`handle: POST /v1/chat/completions auth=yes`、upstream `200 + text/event-stream`。
3. 死点在 shim 收到 200 后的 `RecoveryStream.consume(result.response.body)`：
   `Readable.fromWeb(body)` 在 try 块**外**执行，而 readable-stream 浏览器版只导出
   `fromWeb` 静态、不导出它内部派发的 `newStreamReadableFromReadableStream` 助手 →
   Worker 实测抛 `Ar(...).newStreamReadableFromReadableStream is not a function`。
4. 抛错后进入 `handle()` 的 catch：此时 SSE 头已写出（`headersSent=true`），只能
   `res.end()` → provider 收到 200 + **零帧 SSE** → pi-ai 判定
   `completed response with no content`（EMPTY_RESPONSE），重试 5 次全同。

（第 ① 类 `timingSafeEqual is not a function` 只在修复前的旧会话出现过一次；
remount 后不复现、三轮复测为 0，bearerOk 实测正常，未再追。）

## 修复（一处，DSH 源码）

`packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/stream.ts`：
新增 `fromWebOverride` 覆盖 `nodeStream.Readable.fromWeb`——只用公开面
（`getReader()` + `push`/`destroy`）实现 web→node 流适配，保留背压，支持
Node 的 `{ signal }` options 与 duplex-pair `{ readable }` 形态。
未动插件包、未动 worker 其余部分。

构建管线：
```
DSH_CLIENT_COMMIT_HASH=d520262a pnpm --filter @deepseek-ai/dsh-web-frontend run build:preview
#   （构建日志 _tools/_build_fromweb_fix.log，✓ built in 32.27s）
# 同步 dist/preview → android/app/src/main/assets/preview-app/preview/
#   worker-BOZGdrfj.js / bootstrap-YSd31gqD.js / vfs-image.tar.gz→.bin / lazy / fixtures
#   preview.html 内 bootstrap 引用同步改 hash
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
#   BUILD SUCCESSFUL in 1m 39s（_tools/_build_fromweb_apk.log）
adb install -r   # Success；同时把 overlay 恢复为无探针的原版 5.38.13（_wb_overlay.tar.gz）
```

Gradle 注意：本机无 `gradle.bat` 在 PATH，实际用的是
`C:\Users\MECHREVO\.gradle\wrapper\dists\gradle-9.5.0-bin\bvnork1r7n8i6kp5cnkibsc9q\gradle-9.5.0\bin\gradle.bat`。

## 真机验证（PASS）

| 项 | 结果 |
| --- | --- |
| `Readable.fromWeb` 往返（TransformStream→for-await） | 修复前 `newStreamReadableFromReadableStream is not a function` → 修复后回读 `data: hello\n\n` ✅ |
| 端到端对话（原版插件 + 新 Worker，冷启动） | 新会话问 "reply with the single word OK" → **已完成，回复 "OK"**（22:35 一轮 111 tok/s、22:48 一轮 101 tok/s）✅ |
| `/usage?region=cn` | 200，`status:"signed-in"`，账号在位 ✅ |
| `/cli-live`、`/api/plugin-overlays` | 200 ✅ |
| Worker boot | modules=982、data overlays=4、`[dsh-connect-workbuddy] registered 7 slots`、无 Failed to load plugins ✅ |
| console | 0 × timingSafeEqual、0 × exception ✅ |

## 遗留 / 注意

- ** catalogue 警告**：冷启动时 `dynamic cn/global model catalog unavailable; serving the static fallback list`——目录刷新依赖账号就绪时序，回退静态目录，与本次修复无关，模型仍可用。
- 修复惠及所有在 Worker 里用 `Readable.fromWeb` 读 web 流的代码（不止本插件：探针/TPS/媒体模型等同一 consume 路径）。
- 取证产物在 `_tools/`：`_wb_overlay_probe*.tar.gz`（探针 overlay）、`_patch_wb_*.js`（补丁脚本）、
  `_wb_chat*.json`（各轮对话取证）、`_probe_fromweb.js`（fromWeb 往返探针）、`_wb_tap*.json`（上游 wire tap）。
  `_wb_overlay.tar.gz` 是恢复用的原版 overlay（同设备 12-10 安装版）。
- Worker 全局 `import('node:crypto'|'node:stream')` 在 console 动态导入不可用（属 Worker 全局而非模块系统路径），探针一律走 `process.getBuiltinModule`。
- 修复前的 ① 类报错如再复现，优先怀疑「旧会话/旧 VFS 残留」，remount 即消；若冷启动复现再另立专项。
