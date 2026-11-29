# PERF P1 — 消除 route-lane 401 往返 + tracker 降频

- 日期：2026-11-29
- 范围：**只改源码**；未构建、未安装 APK、未 adb、未改设备状态；未改 GitHub。
- 依据：`_tools/PERFORMANCE_AUDIT.md` ROI ①。
- 改动文件：
  1. `deepseek-harness-master/deepseek-harness-master/packages/experimental/webworker-runtime/src/transport/tunnel.ts`
  2. `android/app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`（tracker 区块）
  3. `_public/app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`（同上，两份改动前字节相同，改动后仍保持相同）

---

## 1. 根因（读码确认，未重复排查）

调用链：注入脚本 `pushSnapshot()` → `rpc()` → `WorkerTunnel.fetch()`（`client.ts:235`）→ `TunnelServer.serveApi()`（`tunnel.ts:536`）。

1. **方法归类缺口（直接原因）**：`TunnelServerOptions.privilegedMethods` 是专门用来让方法跳过 route lane 的开关，但唯一调用点 `worker.ts:68` 构造 `createWorkerHost({...})` 时**从未传 `privilegedMethods`，也从未传 `unaryApiLane`**。因此 `tunnel.ts:265` 把 `unaryApiLane` 取默认值 `'route'`，`privilegedMethods` 为 `undefined`，`serveApi` 的短路条件（原 `tunnel.ts:521`）对所有 unary `/api` 都不成立 → **每一个** RPC 都先走 route lane。
2. **token 路由缺口（401 来源）**：`apps/web/src/preview.ts:46` 调 `connectWorkerHost(worker, { image, overlays, vfsSaveUrl })`，**没有传 `token`**。于是 `client.ts:228` 的 init 帧不带 `localToken` → `worker.ts:76` 不给 `createWorkerHost` 传 `localToken` → `TunnelServer.localToken === undefined` → `pathFrame()`（`tunnel.ts:450-467`）不会给 route-lane 请求补 `x-dsh-local-token`。route lane 走的是被 fake `node:http` 捕获的真实 webserver 路由表，其网络准入层对没有凭证的请求回 401/403；`serveApi` 随后按原设计打 `console.debug("route lane refused … 401")`，再用 `serveDirect()` 经 `connection.createSharedFetchHandler('/api')` + `browserPeer` 在进程内完成 RPC。
3. **为什么 direct lane 能成功**：direct lane 是页 owning worker 的可信进程内通道，不经过网络准入；`LocalDshHost.kt:1851-1854` 的 `PUBLIC_RPCS` 只有 5 个方法，`session.list` / `session.history` / `floatwindow.pendingPrompt` 全是"特权 RPC"，但它们由 Worker 内的 harness 服务处理，direct lane 本就是设计的正规入口。

结论：**不是这 3 个方法被错误点名，而是分类钩子没人喂 + 页面没把 localToken 交给 Worker，导致所有 client RPC 都先吃一次 401**。`MainActivity.kt:758` 的 `signature` 门控只挡 `floatwindow.session` 推送，不挡这 3 个 RPC，所以稳态每秒固定 3 次失败往返。

---

## 2. 改动（保守、可回滚）

### 2.1 Worker tunnel：通用方法分类（不逐方法硬编码）

`tunnel.ts`：

- 新增 `isClientRpcEnvelope(frame)`：仅当 body 是内存中的 `ArrayBuffer` 时，取前 1024 字节解码，用锚定开头的正则判断 `type` 是否为 `client-request` / `client-response`。Blob / ReadableStream 一律不检查（不消耗字节），保持原 route lane 行为。
- `serveApi` 的直连条件从 2 项扩为 3 项：`unaryApiLane === 'direct' || privilegedMethods.has(method) || isClientRpcEnvelope(original)`。
- 同步更新模块头、`TunnelServerOptions` 与 `serveApi` 的 JSDoc。

要点：

- 分类依据是**RPC 信封类型**而非方法名，因此 `session.list`、`session.history`、`floatwindow.pendingPrompt` 以及页面所有其它 `client-request` RPC 首包就走 direct lane；普通 HTTP 路由（platform / workbuddy / webfetch / vfs / plugin-market 等无此信封）仍走 route lane，保留信任栅栏、字节上限与状态语义。
- 正则锚定 body 开头，避免普通路由正文误判；false negative 只会退回原来的 "route → 401 → direct"，不会造成功能回退。
- 审批语义不变：原来的 401 回退本来就把 `client-response` 送进同一个 direct handler，门禁由 harness 的 `respondToClient` 执行，不依赖 route lane 的网络准入；本次只是删掉那次无谓的 401。

### 2.2 tracker 降频（`MainActivity.kt` tracker 区块）

- 保留 1000 ms 定时器用于 `wrapTransport()` 启动探测，不改 boot 就绪检测时机。
- 加 `floatPollTick`，**每 2 个 tick 才调用一次 `pushSnapshot()`**：稳态 RPC 从 3 次/秒降到约 1.5 次/秒。
- `window.__DSH_FLOAT_PULSE__`、`signature`、`lastPushAt`、`contentParts()` / `readDomThinking()` / `foldMessages()` / `tailThinking` / `submitPending()` 全部原样保留；悬浮窗思维链 agent 刚加的逻辑未被覆盖。
- 未改 `FloatWindowService.kt` 的原生 pulse（面板展开时最多每 3 s `wakePage()`），待审批提示与进度仍可由原生主动唤醒即时刷新；最坏轮询延迟约 2 s。

### 2.3 未改

`LocalDshHost.kt`、`ModelPickerStyleScript.kt`、插件/悬浮窗思维链逻辑、`apps/web/src/preview.ts`、`client.ts`、`worker.ts`、`worker-host.ts`、任何测试文件与构建产物。

---

## 3. 预期收益

| 项 | 改前 | 改后 |
|---|---|---|
| route-lane 401 日志 | 约 3 条/秒（13 分钟 2446 条） | client RPC 为 0；仅普通 HTTP 路由异常时仍保留回退 |
| tracker 全量 RPC | 3 次/秒（每次 3 个 RPC） | 约 1.5 次/秒；原生 pulse 额外按需触发 |
| 每次 RPC 的失败 HTTP + console.debug | 1 次 | 0 次 |
| 首屏时间 | — | 不变（稳态优化） |

主要收益在"运行起来之后"的 CPU / 日志 I/O / 功耗，不改善 20–30 秒首屏。

---

## 4. 风险与回滚

**风险**

1. 信封识别误判：若某普通 HTTP 路由的正文以 `{"type":"client-request"}` 开头，会被提前送 direct lane。正则锚定开头且这类路由实际使用 query/其它信封，风险低；即便发生，direct handler 也会按路径返回明确错误，不会静默丢数据。
2. false negative（信封 `type` 不在开头或 body 非 ArrayBuffer）：行为与改动前完全一致（route → 401 → direct），只是没拿到这项优化。标准 Client RPC（`client/connection/src/client/rpc.ts:37`）与 tracker 注入脚本都是 `type` 优先的 `JSON.stringify`，可覆盖。
3. 待审批/进度延迟：轮询最坏 2 s；面板展开时原生 pulse ≤3 s 兜底。若实测觉得偏慢，把 `% 2` 改回不用取模即可秒级回滚。
4. 更广的影响面：本次分类对所有 client RPC 生效，不止 3 个方法；若某个插件 RPC 实际依赖 route-lane 的字节上限/栅栏语义，需要在真机回归中确认（见下）。direct handler 本身仍做 endpoint 级校验，且原 401 回退本就走同一 handler。

**回滚**：还原上述 3 个文件即可；tunnel.ts 只需删掉 `|| isClientRpcEnvelope(original)` 一行，tracker 只需删掉 `floatPollTick` 与取模判断。无状态迁移、无持久化格式变化。

---

## 5. 真机待验证项（由主 agent 统一构建/安装/adb 后执行）

1. `adb logcat -d | grep "route lane refused"`：稳态 10 分钟应不再出现约 3 条/秒的 `route lane refused ... 401`；若仍有，确认剩余的是否为普通 HTTP 路由（预期可接受）。
2. 悬浮窗：标题、消息列表、思维链（折叠/展开）、运行态、样式 token；折叠与展开两种面板状态都看。
3. `floatwindow.pendingPrompt` 投递与 `floatwindow.promptAck` ACK：从悬浮窗输入并发送，确认消息进入 DSHA 当前会话、不重复、不丢。
4. 后台：展开面板时原生 pulse 仍能即时刷新（等待 ≤3 s 内可见更新）；后台切回前台首帧正常。
5. 回归其它 RPC 路径：模型菜单/切换、workspace、插件安装与重载、审批门禁、设置、`session.prompt` 流式输出。
6. 稳态 CPU 采样（6 s `/proc/<pid>/stat`）：对比基线的 64% 单核，预期主线程/Worker 唤醒下降；同时观察 logcat 增长速率。
7. 若验证发现某项 RPC 因直连导致语义异常，优先用 `privilegedMethods` / 收窄 `isClientRpcEnvelope` 条件，而不是整体回退 tracker 降频。

---

## 6. 备注

两份 `MainActivity.kt` 在改动前 SHA256 均为 `072AA44C…`，改动后均为 `D85DF91A…`，保持同步；若主 agent 的构建只使用 `android/app/...`，`_public/...` 的同步改动不会影响构建产物。未运行 `pnpm` 任何命令（按任务约束）。
