# INDEX_SOURCE_SEARCH_FIX — 索引源保存成功但搜不到插件

> 范围：只读诊断 + 改源码；**未构建、未安装、未 adb 改状态**。设备 `20042969` 在线，CDP 经 `run_cdp.ps1` 临时转发（只建立本地端口，不改设备）。
> 结论：不是 RPC 路由错误，也不是 `parseIndexBody` 的格式校验错误，而是**设备 WebFetch 代理把索引正文截断在 256 KiB**，被截断的 JSON 交给 format-1 校验器后报 `invalid-index`，UI 显示“此索引的格式无效 / 索引源无效”。

## 1. 调用链（已追通，排除路由问题）

| 环节 | 证据 |
|---|---|
| Client 读源/搜索 | `packages/client/ui-plugin-market/src/client/market-store.ts:309` `remote.pluginMarket.listIndexes()`；`:395` `remote.pluginMarket.search(url, query)`；`:439` `remote.pluginMarket.setIndexes(urls)` |
| 传输 | 页面 `window.__DSH_TRANSPORT__.fetch('/api/<method>', {type:'client-request', ...})` → WebView Worker tunnel（`packages/experimental/webworker-runtime/src/transport/tunnel.ts:536-567`）→ Worker 内 Cordis 的 `TypertRemoteService`（`packages/boot/plugin-market/src/index.ts:111,193-269`）→ `PluginMarket.search()` `:246` → `WorkerMarketIndex.search()` |
| Worker 读用户源 | `worker-market.ts:189-209` → `:480-489` `userDocument()` → `fetchUserDocument()` → `device-bridge.ts:113` `fetchSourceText()` → 同源 `GET /api/webfetch?url=...` → Kotlin `LocalDshHost.serveWebFetch()` |
| 用户源持久化 | `worker-market.ts:250-289` → `deviceRpc('pluginMarket/setIndexes')` → Kotlin `DeviceTypertBridge.kt:140` → `MarketIndexStore`（SharedPreferences） |
| 用户直接调 `/api/pluginMarket/search` 报 `no local host` | 来自 Kotlin `DshHostEngine.kt:601`，**这是调用方式错误**：Kotlin 本地 RPC lane 没有这个 method。真实 UI 调用经 tunnel 到 Worker；CDP 实测 `payload.args={url,query}` 的调用返回的是 Worker 的 `plugin-market/unknown-index`（见下），证明路由正确。 |

CDP 只读实测（`_idx_probe_chain.js` / `_idx_probe_store.js`）：
- Kotlin 侧 `pluginMarket/getIndexes` → `{sources:[{id:'1',url:'https://cdn.dsh.so/market/top-rank.json',type:'http',enabled:true}]}`，**保存确实成功**。
- Worker 侧 `pluginMarket/listIndexes` → 只有 `device://plugin-overlays`，用户源没同步进 Worker（见第 3 节第二个根因）。
- 页面 transport 调 `pluginMarket/search`（args 为 `{url, query}`）→ `plugin-market/unknown-index`，说明请求确实到达 Worker 的 `WorkerMarketIndex.requireIndex`，不是 Kotlin 的 `no local host`。

## 2. 主根因：WebFetch 256 KiB 硬截断

`LocalDshHost.kt`（修复前 `:923-928`）读上游响应时 `while (total < 256 * 1024)`，只回前 256 KiB，且 `ok:true`，不告知截断。

设备实测（`_idx_probe_webfetch.js` / `_idx_probe_trunc.js`）：
```
/api/webfetch?url=https://cdn.dsh.so/market/top-rank.json
status 200, bodyChars 240386（UTF-8 字节 = 262144）
body 尾部: ..."title":{"en":"@copylee711/
JSON.parse(body) → "Unterminated string in JSON at position 240386"
```
源文档实际 `963800` 字节（本地 `Invoke-WebRequest` 只读下载核对）。用上游 `parseMarketIndex` 校验**完整**文档：`{ok:true, format:1, plugins:1200}`（`packages/util/plugin-market-index/lib/index.js`），证明格式本身合法。

链路后果：`WorkerMarketIndex.fetchUserDocument()` 把截断文本交给 `parseIndexBody()` → `ok:false, reason:'must be JSON: Unterminated string...'` → 抛 `plugin-market/invalid-index` → `market-store.ts:167-169 listingFailure()` 映射为 `'invalid'` → `locales.ts:38` `readInvalid:'此索引的格式无效'`。即用户看到的“索引源无效”。

## 3. 次根因：Worker 的持久化源列表会长期过期

`worker-market.ts` 修复前：`listIndexes()` 只在 `!sourcesLoaded` 时触发一次 `loadPersisted()`；成功后 `sourcesLoaded=true` 永久不再重读。用户若经**其他 lane**（例如直接 CDP 调 Kotlin `pluginMarket/setIndexes`）写入，Worker 不会收到 `plugin-market/changed`，`userUrls` 一直为空，`requireIndex()` 直接报 `unknown-index`。CDP 实测正好复现：Kotlin 有源、Worker `listIndexes` 没有源。

## 4. 修复（通用，不硬编码 cdn.dsh.so）

### 4.1 Kotlin：`app/src/main/java/ai/.../host/LocalDshHost.kt`
- `:1989-1990` 新增 `WEBFETCH_DEFAULT_MAX_BYTES = 256 KiB`、`WEBFETCH_MAX_BYTES = 8 MiB`。
- `:898-963` `serveWebFetch` 接受可选 `maxBytes` 查询参数，按 `1..8 MiB` 钳制，默认仍 256 KiB（其它 web_fetch 调用行为不变）；超出上限时返回 `{ok:false,error:'too-large',bytes,maxBytes}`，**不再返回半截 JSON**。
- `:1382` 路由把 `q["maxBytes"]` 传下去。http(s) 白名单 / 本机 token 门禁不变。

### 4.2 Worker RPC：`packages/boot/plugin-market/src/device-bridge.ts`
- `:113-120` `fetchSourceText(ctx,url,signal?,maxBytes?)` 透传 `maxBytes`。
- `:141` 把 `error:'too-large'` 转成 `DeviceRpcError('WEBFETCH_TOO_LARGE')`，避免上层误判为格式错误。

### 4.3 Worker 市场：`packages/boot/plugin-market/src/worker-market.ts`
- `:486-498` `fetchUserDocument()` 以 `config.maxBytes` 读取用户索引；按字节数再校验一次；`too-large` 报 `plugin-market/fetch-failed` 且 `details.reason='too-large'`，不再报 `invalid-index`。
- `:341` 安装路径仍用 256 KiB 上限（显式传参），行为不变。
- `:127-161` `listIndexes()` 每次都触发（带 in-flight 去重的）持久化源重读，仅在 URL 列表真正变化时才 `plugin-market/changed`，避免事件风暴与 UI 死循环。
- `:198,227,242` `search/entry/readEntryDetail` 先 `await ensureSource(url)`，兼容 lane 外写入的源。

### 4.4 测试：`packages/boot/plugin-market/tests/worker-market.spec.ts`
新增两条：用户源按 `maxBytes` 读取并成功搜索（含 lane 外写入后可见）；超限报 `fetch-failed/too-large` 而不是 `invalid-index`。

## 5. 验证方式

已执行（本机，只读/单测）：

1. `pnpm exec tsc --noEmit -p packages/boot/plugin-market/tsconfig.json` → 通过。
2. `pnpm exec vitest run packages/boot/plugin-market/tests/worker-market.spec.ts` → **7 passed**（含 2 条新增）。
3. 完整索引用 `parseMarketIndex` 校验 → `{format:1, plugins:1200}`。
4. CDP 只读探针 `_idx_probe_webfetch.js` / `_idx_probe_trunc.js` / `_idx_probe_chain.js` / `_idx_probe_store.js`：确认截断、路由到 Worker、Kotlin 有源而 Worker 无源。

主 agent 构建并刷入后请复验（**本次未做**）：

1. 插件 → 发现 → 管理索引源，确认 `https://cdn.dsh.so/market/top-rank.json` 出现在列表（首行 `设备插件 overlay` 仍只读）。
2. 选中该源，搜索任意插件名（如 `dsh-our-free-model`），应出现条目；首次读取约 1 MB，稍慢属正常。
3. 直接 CDP：`POST /api/webfetch?url=...&maxBytes=8388608`（带 `X-Dsh-Local-Token`）→ 返回 `body` 可 `JSON.parse` 且 `plugins.length=1200`。
4. 重启 App 后源仍在，且能再次搜索（SharedPreferences 持久化）。
5. 超限源（>8 MiB）应显示读取失败而非“格式无效”。

## 6. 限制与边界

- **未构建、未安装 APK**；设备上的现行 APK 仍是旧 Kotlin 代码，此时 `/api/webfetch` 仍会截断，必须等主 agent 统一构建后才能真机复验。
- 服务端硬上限 8 MiB 是新的有界默认；更大的索引仍会被拒绝（明确 `too-large`），不会静默截断。
- 用户索引按字节上限受 `config.maxBytes` 约束，但服务端钳制在 8 MiB；两者取较小值。
- 设备端仍无 profile / npm / Git 安装链路；搜索结果只是浏览与安装参数，安装继续走 `plugin.install.local` 本地适配，且需重载页面激活。
- `pluginMarket/search` 经 Kotlin HTTP 直调仍返回 `no local host`，这是 lane 分离的设计，不是本次修复目标；UI 调用走 Worker tunnel。
- 新建的只读 CDP 探针脚本位于 `_tools/_idx_probe_*.js`，仅用于取证，可保留供主 agent 复验。
