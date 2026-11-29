# INDEX_SOURCE_UI_FIX — 让「管理索引源/添加/移除」在 Android 上真正可用

> 范围：改源码；未构建、未安装、未 adb。主 agent 统一构建与真机验证。
> 配套诊断：`android/_tools/INDEX_SOURCE_DIAGNOSIS.md`（确认旧行为是 Worker 的有意降级，非 bug）。
> 本方案**不隐藏、不降级入口**，而是实现设备侧持久化 + 宿主 RPC，让入口正常工作。

## 1. 方案总览

把设备端索引源从「固定只读 overlay、保存必然失败」改成「固定只读 overlay + 用户可增删的 HTTP(S) 源」：

| 层 | 改动 |
|---|---|
| Kotlin 存储 | 新增 `host/MarketIndexStore.kt`：应用私有 SharedPreferences 持久化用户索引源，`{id,url,type,enabled}` 数组。不写仓库、不写工作区、不碰 SAF。 |
| Kotlin RPC | `DeviceTypertBridge` 新增 `pluginMarket/getIndexes` / `pluginMarket/setIndexes` 两个方法，加入 `SUPPORTED` 白名单；沿用 `LocalDshHost.respondRpc` 的 `isPrivilegedRpc` 本机 token 门禁（这两个方法不在 `PUBLIC_RPCS`，因此必须带 `X-Dsh-Local-Token`）。 |
| Worker | `worker-market.ts` 的 `WorkerMarketIndex.setIndexes` 不再抛 `settings-unavailable`，改为校验后经 `deviceRpc` 写入宿主；`listIndexes` 同步返回「只读 overlay + 已持久化用户源」并通过 `plugin-market/changed` 事件刷新；`search`/`entry`/`readEntryDetail` 支持用户 HTTP 源经宿主 WebFetch 读取并用 format-1 校验器解析。 |
| Client | 新增 `plugin-market/device-unsupported` 错误码与 `sourceDeviceUnsupported` 文案，Git/本地文件源给明确错误；`MarketIndexSummary.readOnly` 让 overlay 行隐藏「移除」按钮。 |

桌面 Web / Host 路径完全不变：`isWorkerMarket()` 为真才走新逻辑，`PluginMarket`（桌面）仍用 Settings 写入。

## 2. 存储格式与 RPC

### 2.1 持久化格式
- 文件：`SharedPreferences("dsh_market_indexes", MODE_PRIVATE)`，键 `sources`。
- 值：JSON 数组，例如
  `[{"id":"1","url":"https://example.com/index.json","type":"http","enabled":true}]`
- `id` 递增且对已存在的 URL 保持不变；`set()` 采用同步 `commit()`，随后读取立即可见。
- 固定的 `device://plugin-overlays` **不存储**：由 Worker 在 `listIndexes` 时合成并标记 `readOnly: true`，因此天然只读——即使客户端提交不包含它的列表，下一帧仍会重新出现。

### 2.2 RPC 契约（宿主 Typert lane，POST `/api/<method>`）
- `pluginMarket/getIndexes`：入参 `{}`，回 `{ sources: [{id,url,type,enabled},...] }`。
- `pluginMarket/setIndexes`：入参 `{ urls: ["https://...", ...] }`，回 `{ ok:true, sources:[...] }`；URL 必须是 http(s)，否则返回 `{ok:false,error:{code:"UNSUPPORTED_INDEX_SOURCE",message}}`。
- 失败信封 `{ok:false,error}` 由 `respondRpc` 提升为 RPC 级失败，`device-bridge.ts` 的 `deviceRpc` 转成 `DeviceRpcError`。
- 两次调用都未在 `PUBLIC_RPCS`，自动继承本机 token 门禁；无新明文通道、无新凭据。

### 2.3 Worker 分支行为
- `setIndexes(urls)`：
  1. 过滤掉合成的 `device://plugin-overlays`；
  2. `git+` 地址 → `plugin-market/device-unsupported`（reason=`git`），客户端显示「本机仅支持 HTTP(S) 索引源…」；
  3. `normalizeIndexUrl` 校验 http(s)，重复 URL → `plugin-market/invalid-index-url`（reason=`duplicate`，显示「已添加过这个索引源」）；
  4. `deviceRpc(pluginMarket/setIndexes)` 写入；成功则更新内存缓存、清掉被移除源的文档缓存、发 `plugin-market/changed`。
- `listIndexes()`：保持同步签名（与桌面 Host 一致，避免破坏既有同步调用与测试）。首次调用触发一次异步 `getIndexes`，完成后 emit `plugin-market/changed` 让已打开的客户端重读；列表顺序为 `[overlay(readOnly), ...用户源]`。
- `search`/`entry`：用户源走 `fetchSourceText`（同源 `/api/webfetch`，带 token，256KB 上限）→ `parseIndexBody` format-1 校验 → `MarketSearch` 分页。用户源条目标记为 `not-installed`、版本 `compatible: true`、`install` 用 `marketInstallTarget`。
- `readEntryDetail`：设备无法读 npm CDN / clone Git，如实返回 `{status:'none'}`，不伪造内容。

## 3. 支持 / 不支持的源类型

| 类型 | 设备支持 | 说明 |
|---|---|---|
| `http://` / `https://` JSON 索引 | ✅ | 经宿主 WebFetch（本机 token、http(s) 白名单、256KB 上限）读取；format-1 校验；可添加/移除/持久化。 |
| npm registry 包（索引内 `source.type=npm`） | ✅（浏览与安装参数） | 详情文档不读取（返回 `none`），安装仍走 `plugin.install.local` 本地适配，`activated:false` 且需重载。 |
| `git+https` / `git+ssh` / GitHub 仓库地址 | ❌ | 设备无本地 clone 能力；明确报 `plugin-market/device-unsupported`，显示设备专属文案。 |
| `file://` / 本地路径 / 其它协议 | ❌ | `normalizeIndexUrl` 直接拒绝（invalid），显示「请使用 http 或 https 地址…」。 |
| `device://plugin-overlays` | 只读 | 合成的已装 overlay 目录，永远显示在列表首位，隐藏「移除」按钮，不可删除。 |

## 4. 改动文件清单

**Android 工程**
- 新增 `app/src/main/java/ai/deepseek/dsh/android/host/MarketIndexStore.kt`
- 改 `app/src/main/java/ai/deepseek/dsh/android/host/DeviceTypertBridge.kt`（字段、dispatch、`SUPPORTED`、`marketIndexSet`、常量）

**上游（源码，未构建）**
- `packages/boot/plugin-market/src/worker-market.ts`（核心）
- `packages/boot/plugin-market/src/index.ts`（无签名改动，保留同步 `listIndexes`）
- `packages/boot/plugin-market/src/types.ts`（新错误码 + `MarketIndexSummary.readOnly`）
- `packages/boot/plugin-market/tests/worker-market.spec.ts`（更新旧断言 + 新增持久化/Git 拒绝用例）
- `packages/client/ui-plugin-market/src/client/market-store.ts`（`SourceFailure` 新 kind + 映射）
- `packages/client/ui-plugin-market/src/client/DiscoverSection.tsx`（新文案分支 + 只读源隐藏移除按钮）
- `packages/client/ui-plugin-market/src/client/locales.ts`（`sourceDeviceUnsupported`，zh/en + 5 个其它语种）
- `packages/client/ui-plugin-market/tests/discover.client.spec.tsx`（新增文案断言）

## 5. 验证方式

### 5.1 本地静态/单测（主 agent 执行）
- `pnpm --filter @deepseek-ai/dsh-plugin-market exec vitest run tests/worker-market.spec.ts`
- `pnpm --filter @deepseek-ai/dsh-client-ui-plugin-market exec vitest run tests/discover.client.spec.tsx`
- `pnpm run typecheck` / 构建时重点看：`MarketIndexSummary.readOnly` 是否贯通 `@deepseek-ai/dsh-api-remotes/client`，`plugin-market/device-unsupported` 是否进入 `RemoteErrorCode` 联合。

### 5.2 真机待验证项（主 agent 执行）
1. 插件 → 发现 → 管理索引源：首行显示「设备插件 overlay」且**没有**移除按钮。
2. 添加一个可达的 `https://.../index.json`：无报错，保存后列表出现该源（可先选中它看到插件列表）。
3. **杀进程/重启 App** 后重新打开面板：用户源仍在（SharedPreferences 生效）。
4. 移除该源：列表中消失；重启后仍消失。
5. 添加 Git 仓库地址：显示「本机仅支持 HTTP(S) 索引源；Git 仓库与本地文件源暂不可用」，不写入。
6. 添加不可达/非法 JSON 的 HTTP 源：保存成功但浏览时给出明确读取错误，不影响其它源。
7. 桌面 Web 行为回归：仍用 Settings 保存、无 `readOnly` 差异、无新文案。

## 6. 限制与诚实边界
- 设备端**仍无 profile 目录 / Host Git / pnpm / HMR**：只能持久化索引源 URL 并浏览其 JSON 索引，不能真正安装 npm 包或 clone Git 仓库；安装继续走 `plugin.install.local` 本地适配（需重载才激活）。
- WebFetch 有 256KB 响应上限，超大索引会读取失败（明确报错）。
- 详情文档（README/图片）在设备上统一报告 `none`，不伪造。
- `listIndexes` 保持同步：持久化源在首次读取后通过 `plugin-market/changed` 事件补齐；若客户端在事件到达前关闭，则下次进入面板时已能读到缓存。
- 本次未构建、未安装、未做真机验证；所有运行时结论需按第 5.2 节复验。
