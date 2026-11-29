# Git 源插件安装仍报 `execa.execa is not available` — 路由修复

> 时间盒内交付：**只改源码，未构建、未安装 APK、未 adb**。构建与真机验证由主 agent 统一执行。

## 1. 决定性根因（与之前修复的区别）

- Client 的「添加插件」入口：`packages/client/ui-plugin-manager/src/client/manager-store.ts:1301` 调用 `ctx.remote.pluginManager.installBundle(spec, ...)`。
- `plugin-manager` 是 Typert Remote 服务（`packages/boot/plugin-manager/src/index.ts:13` 导入 `TypertRemoteService`，`:325` 定义服务类）。preview 模式下它**运行在 WebView Worker 内部**，这个 Remote 调用被 Worker 内处理，**不经过宿主的 HTTP server**。
- 原路径：`installBundle()` → `checkGithubConnection()` / `chooseGitTransport()` → `packages/boot/plugin-manager/src/git-transport.ts:45` 的 `execa('git', ...)` → Worker 的 execa stub 抛 `execa.execa is not available`。
- 因此此前加在 `LocalDshHost.kt:1803` 的 `pluginManager/installBundle` Git 拦截**永远命中不了**：Kotlin 只能看到走 `/api/<method>` 的 HTTP 请求，看不到 Worker 进程内的 Remote 调用。
- 设备桥 `deviceRpc`（`packages/experimental/webworker-runtime/src/android/device-bridge.ts:96`、`packages/boot/plugin-market/src/device-bridge.ts:67`）是 Kotlin 能看到并处理的通道：Worker 以 `POST /api/<method>` + `X-Dsh-Local-Token` 发给宿主。

## 2. 改动点

### 2.1 新增 `packages/boot/plugin-manager/src/device-bridge.ts`

照抄 plugin-market 的自包含 client 模式，**不引入任何新依赖、不 import webworker-runtime / device-tools**（避免依赖方向与实验包隔离问题）。导出：

- `isDeviceWorker(ctx)`：仅当 Worker 拿到设备桥信号才为真——`ctx.get('deviceBridge')` 的 token，或全局 `__DSH_DEVICE_TOKEN__` / `__DSH_LOCAL_TOKEN__` 非空，或 `__DSHA_DIRECT_WRITE__ === true`。这三个全局由 `webworker-runtime/src/worker.ts:58-66` 在 `init` 帧的 `deviceBridge: true` 时设置，**只有 Android 宿主注入**；桌面 Web/Desktop 不设置，行为保持不变。
- `isGitSpec(spec)`：复用包内 `parseInstallSpec(spec).kind === 'git'` 判定，非法 spec 返回 false 并继续原路径。
- `deviceRpc(ctx, method, args, signal)`：`POST /api/<method>`，body 为 `{ type: 'client-request', rpcId, method, payload: { args } }`，带 `content-type: application/json` 与 `X-Dsh-Local-Token`；解析 `server-response` 信封，`result.ok === false` 抛 `DeviceRpcError`，否则返回 `result.value`。
- `deviceInspect(...)` / `deviceInstall(...)`：转发 spec 与 option，用 `isInspection` / `isChangeResult` 类型守卫把 JSON 收窄成 `PluginSpecInspection` / `ChangeResult`；不可读的回复变成显式的 refused / failed，不伪造成功。

### 2.2 `packages/boot/plugin-manager/src/index.ts`

- `:42` 新增 import：`deviceInspect, deviceInstall, isDeviceWorker, isGitSpec`。
- `:632-634` `inspect()` 开头：设备环境 + Git spec → `return deviceInspect(this.ownerContext, spec, options, signal)`。
- `:987-989` `installBundle()` 开头：设备环境 + Git spec → `return deviceInstall(this.ownerContext, spec, options, this.abort.signal)`。

两处均在原逻辑之前短路；非 Git spec、非设备环境完全走原代码。`installBundle` 保持非 `async` 的方法形状，`this.installs` / `change()` / 取消与事件语义在 Worker 原路径上一字未动。

## 3. 为什么这次能命中（完整调用链）

```
Client manager-store.ts:1301
  → ctx.remote.pluginManager.installBundle(spec, { requestId, registry, ... })
  → Worker 内 TypertRemoteService 分发到 PluginManager.installBundle (index.ts:977)
  → 【新】isDeviceWorker(ctx) && isGitSpec(spec)
  → deviceInstall → deviceRpc('pluginManager/installBundle', { spec, registry, ... })
  → fetch POST http://127.0.0.1:3080/api/pluginManager/installBundle
       headers: X-Dsh-Local-Token = __DSH_DEVICE_TOKEN__
  → LocalDshHost.kt:1289 respondRpc → :1698 本机凭证门禁通过
  → LocalDshHost.kt:1803 拦截 → pluginAdapter.gitInspection(spec) != null
  → pluginAdapter.asGitChangeResult(pluginAdapter.install(spec, args))
       （codeload tarball 下载 + Worker overlay 适配）
  → respondOk → { type:'server-response', result:{ ok:true, value:<ChangeResult> } }
  → deviceRpc 解包 → ChangeResult → Remote 回传 → settleInstall
```

`inspect()` 同链走 `pluginManager/inspect`，Kotlin 用同一 `gitInspection(spec)` 返回 `{status:'accepted', kind:'git', name, version, bundle:null, registry:null, host}`，与 `PluginSpecInspection` 的 accepted 分支兼容。

**命中关键**：之前的 Kotlin 拦截只覆盖 HTTP 入口；现在 Worker 自己把 Git spec 的 inspect/install 转成 deviceRpc HTTP 请求，才真正进入 Kotlin 可见、可处理的通道。原 `execa('git', ...)` 分支对这些 spec 不再执行。

## 4. 验证方式（已执行）

| 检查 | 结果 |
|---|---|
| `node_modules/.bin/tsc.cmd --noEmit -p packages/boot/plugin-manager/tsconfig.json` | exit 0，无输出 |
| vitest 对照实验：`packages/boot/plugin-manager/tests/package-reload.spec.ts` 分别**禁用/启用**两个新分支 | 两次均 `19 failed / 8 passed`（完全相同） |
| 全量 `vitest run packages/boot/plugin-manager/tests` | `94 failed / 384 passed / 3 skipped`；失败均为环境既有问题（`FiberState.ACTIVE` 为 undefined 等），与本次改动无关（测试中未设置任何设备全局） |

对照实验做法：备份 `index.ts` → 把两处条件临时改成 `false && ...` → 跑单文件 → 还原 → 再跑同一文件，统计逐字一致。

**未执行**：构建、APK 安装、adb、真机验证（按要求留给主 agent）。

## 5. 限制与已知边界

1. **只在设备桥启用时委托**：桌面 Web/Desktop 无 token、无 `__DSHA_DIRECT_WRITE__`，`isDeviceWorker` 为 false，行为与改动前完全一致。
2. **npm spec 完全不动**：仍走 Worker 原路径（pnpm/execa 降级逻辑）；Kotlin 侧 `LocalDshHost.kt:1803` 的拦截只在 `gitInspection(spec) != null` 时生效，因此不会误截 npm spec。
3. **Git 形式覆盖范围受 Kotlin 限制**：Kotlin `gitInspection` 接受 `git+https`、https 仓库 URL、`git@host:owner/repo`、`github:/gitlab:` shorthand；bitbucket/gist shorthand 等 Kotlin 不识别的形式会落到下游 `unsupported`，不会得到成功结果。
4. **激活需重载**：Kotlin 侧 `activated` 恒为 false，返回的 `ChangeResult` 为 `application: 'restart-required'`、`restartReason: 'host-module'`；新插件需在重载页面后用 `window.__DSH_BOOT__.entries` 验证是否真正激活。
5. **无 Worker 侧进度/取消事件**：设备短路路径不产生 `plugin-manager/install-state` / `install-log` 事件，UI 以最终 `ChangeResult` 结算；`requestId` 不映射到设备侧，下载中无法取消（fetch 仅绑定 manager 的 dispose signal）。
6. **未改任何 Kotlin 逻辑**：`LocalDshHost.kt` / `PluginAutoAdapter.kt` 保持原样；终端、插件开关、语音、悬浮窗、模型菜单、workspace、触摸手势、索引源、插件适配器等均未被触碰。
