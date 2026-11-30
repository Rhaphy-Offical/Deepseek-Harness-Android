# 只读排查：渲染时提示「文件不存在，可能已被移动或删除」但文件实际存在

> 排查方式：静态源码 + 已落盘资产（含解包 `preview-app/preview/vfs-image.tar.gz.bin` 到系统临时目录做字符串核对）。
> **未改源码、未构建、未 adb、未连真机。** 设备侧具体复现路径见文末「未测项」。

---

## 0. 结论（TL;DR）

**报错来自右侧栏「文档预览」tab（`ui-sidebar-documentpreview`），不是交付物卡片、也不是 `read_image`。**

根因不是 `FileActions.kt` 的回归，而是 **Android 移植里存在两套路径命名空间，只有一套被接通**：

1. UI / 会话 cwd 用的是 Worker 内存 VFS 路径：
   - 默认 `/dsh/workspace/...`；
   - 走原生 SAF「添加工作区」后，`WorkspaceUiSyncScript` 把它改成 `/dsh/<工作区名>/...`（中文名会编码成 `_uXXXX_hXXXXXX`）。
2. 真正的文件在 SAF 选中的真实目录 `/storage/emulated/0/...`，只有 Worker 的 **device bridge** 能把 VFS 路径翻译成真实文件；而它**硬编码只认 `/dsh/workspace` 一个前缀**（`/dsh/<工作区名>/...`、真实 `/storage/...`、相对路径形式都不认）。

于是右侧栏 files tab 点开 `/dsh/<工作区名>/xxx` 时：

```
dsh-resource://file/session/<id>/<path>
  → hostFileOf() 取出 path
  → workspaceFiles.read(sessionId, path)
  → locateFile() → ctx.fs.lstat(path, {cwd: workspaceRoot})
  → fs-local 用 node:fs/promises.lstat
  → Worker 的 promises.lstat 先试 deviceStat()
  → resolveDevicePath() 发现不是 /dsh/workspace/* → 返回 undefined
  → 退回 MemoryVfs.lstatSync() → ENOENT
  → RemoteError('workspace-file/not-found')
  → failureLine() → t('error.notFound') = "文件不存在，可能已被移动或删除"
```

文件在真实工作区里好好的，但**渲染链路根本没有走到真实文件系统**。这是「可修 bug」，不是平台限制。

---

## 1. 报错文案定位（证据）

| 证据 | 内容 |
|---|---|
| `deepseek-harness-master/.../packages/client/ui-sidebar-documentpreview/src/client/locales.ts:27` | `'error.notFound': '文件不存在，可能已被移动或删除'` —— 与用户反馈逐字一致 |
| 同上 `src/client/failure-line.ts:24-26` | `case 'workspace-file/not-found': return t('error.notFound')` —— 只有这个错误码会显示该文案 |
| 同上 `src/client/rpc.ts:67-72` | `hostFileOf(address)`：从 `dsh-resource://file/session/<id>/<encoded path>` 解出 `{sessionId, path}`，path 原样交给 Host |
| 解包核对：`app/src/main/assets/preview-app/preview/vfs-image.tar.gz.bin` | gzip 解包后同时含中文原文、`workspace-file/not-found`、`dsh-client-ui-sidebar-documentpreview`，确认** shipped 运行时**就是这个组件报的 |
| 对照 | 右侧栏 **files tab** 的 notFound 文案是「这个目录不在了。可能已被移动或删除。」（`ui-sidebar-files/src/client/locales.ts:41`），与用户文案不同；交付物 / `read_image` 也不产生这句文案 |

**排除项：**
- `read_image` 报的是 `read_image: 文件不存在：$target`（`app/src/main/java/.../ExtraTools.kt:190`）；
- Kotlin `FileActions` 报的是 `文件不存在：<raw>`（`FileActions.kt:92/141/171`）；
- `/api/vfs/file` 404 返回裸 `not found`（`LocalDshHost.kt:1157`）。

三者文案都与用户反馈不符，故报错组件确定为**文档预览 tab**。

---

## 2. 路径解析链与失败点（证据）

### 2.1 Host 侧：`workspaceFiles.read` 怎么找文件

`deepseek-harness-master/.../packages/api/workspace-files/src/index.ts`：

- `workspaceFileScopeOf()`（81-90）：`workspaceRoot = ctx.sandboxPolicy.resolve({session}).workspaceRoot`，即会话的 working-directory（VFS 路径）。
- `inspect()`（471-485）：`ctx.fs.lstat(path, {cwd: workspaceRoot})`，`undefined` → `RemoteError('workspace-file/not-found', ...)`（482）。
- `locateFile()`（501-519）：再 `resolve` + `stat`，仍 `undefined` → 同样 not-found（513）。

### 2.2 Worker 侧：`node:fs` 被 device bridge 接管，但只认一个前缀

`deepseek-harness-master/.../packages/experimental/webworker-runtime/src/android/device-bridge.ts:164-179`：

```ts
export async function resolveDevicePath(path, cwd = DSH_WORKSPACE) {
  if (!config.enabled) return undefined
  const absolute = resolve(cwd, path)
  if (absolute !== DSH_WORKSPACE && !absolute.startsWith(`${DSH_WORKSPACE}/`)) return undefined
  ...
  return { relative: suffix === '' ? '.' : suffix, root: facts.workspace }
}
```

`DSH_WORKSPACE = '/dsh/workspace'`（`.../src/storage/paths.ts:20`）。

**关键：不是 `/dsh/workspace/*` 就 `return undefined`，即「这个路径不归设备管」，随后退回内存 VFS。**

`.../webworker-runtime/src/node/builtin_modules/implemented/fs.ts:882-895`：`promises.stat/lstat` 先 `androidFs.deviceStat()`，`deviceStat` 内部（`android/device-fs.ts:88-116`）走 `device.fs.stat/list/read`；`deviceFor()`（172-174）就是上面的 `resolveDevicePath`。

**shipped 资产核对**：`app/src/main/assets/preview-app/preview/worker-pnrBAz0s.js` 中存在压缩后的同一逻辑：
```
if(!dr.enabled)return; const r=Qe(t,e);
if(r!==At && !r.startsWith(`${At}/`))return; ...
```
`At = "/dsh/workspace"`（约 16250 字节处），并含 `device.fs.stat` / `device.fs.list` / `device.fs.read`。所以这不是源码与产物版本差，**真机跑的就是这套硬编码**。

### 2.3 UI 侧：会话 cwd 偏偏经常不是 `/dsh/workspace`

`app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt`：

- `:57-77` `safeName()`：中文/非法字符编码成 `_uXXXX` 并加 `_hXXXXXX` 哈希；
- `:161-163` `var name = safeName(basename(path), path); var vfsPath = '/dsh/' + name`；
- `:167` 只 `mkdir` 一个空的 VFS 目录；
- `:169-185` 把 `workspace/create` 的请求路径改成 `vfsPath`，再 `workspace/rename` 把标题改回真实目录名（显示上一切正常）；
- `:235-255` 重启恢复也按 `/dsh/<safeName>` 再 mkdir。

于是「添加工作区 → 新建会话」得到的 cwd 是 `/dsh/<工作区名>`，**不是** `/dsh/workspace`。files tab 列出的是这个空 VFS 目录的条目；点开预览时 path 落在 `/dsh/<工作区名>/...`，device bridge 不接管 → 内存 VFS 里没有这个文件 → not-found。

**ASCII 目录名恰好叫 `workspace` 时会碰巧正常**，这解释了「有时能预览有时不能」的表象。

### 2.4 另一类同样失败的输入

- 真实绝对路径 `/storage/emulated/0/...`（例如工具结果、交付物 chip title 里带的真实路径）：`resolveDevicePath` 同样返回 `undefined` → 内存 VFS ENOENT。
- 相对路径：以会话 cwd 解析后若 cwd 是 `/dsh/<工作区名>`，结果仍不认。
- `content://` 树 URI：`device-bridge.ts:169-174` 抛 `WORKSPACE_NOT_FILE_BACKED`；这是**平台限制**（见 §5）。

### 2.5 `/api/vfs/file` 的角色（回答任务里的疑问）

`app/src/main/java/.../LocalDshHost.kt`：

- `:1018` `vfsOverlayRoot() = filesDir/preview-vfs-overlay`；
- `:1148-1165` `serveVfsFile()` 只在这个应用私有目录里按相对路径读文件，越界即 404；
- `:1129-1146` `serveVfsManifest()` 列同一目录；
- `bootstrap-flJbC9N9.js` 用这两条路由把 overlay 同步进内存 VFS。

**结论：它确实是「只读 VFS 镜像、不读真实工作区」，但它是 Worker overlay/状态同步通道，不是文档预览的读取通道。** 预览失败不是这条路由造成的，也不要把它改成读任意真实路径（会把应用私有状态桥变成任意文件读取面）。

### 2.6 是不是 `FileActions` 回归？

**不是。** `FileActions.resolvePath()`（`FileActions.kt:39-62`）只被 `revealInFolder/openWithDefaultApp/requestSaveAs/openPath` 调用，全程不参与 `workspaceFiles.read`。它是目前**唯一**做了 `/dsh/... → 真实工作区` 回映射的地方（`FileActions.kt:48-51`，去掉第一段拼到 `DirectoryPicker.selectedPath()`），恰好反证了通用映射的缺失。它自身有两个局限（非当前工作区的历史会话会指错、`content://` 无能为力），见 `_tools/FILE_REVEAL_OPEN_SAVE.md:75`，但都不产生本报错文案。

### 2.7 缓存/刷新因素（次要，可修）

- 预览 store 按 tab id 缓存页（`ui-sidebar-documentpreview/src/client/store.ts:32-64`），失败也缓存在 `state.failure`（200-204）；只有新读取才清掉。
- 变更订阅走 `workspaceFiles.changes` → `WorkspaceChangeFeed` → `ctx.fs.watch`；Worker 的 `watch` 实现是 VFS 内的（`webworker-runtime/src/node/builtin_modules/implemented/fs.ts:767-774` 的读流有 device 分支，`watch` 没有），**观察不到 Kotlin 侧 `device.fs.write/rename/remove` 或 AI 移动文件**。
- 所以文件被移动后旧 tab 仍显示旧路径，预览报 not-found。这与主因叠加，但不是「文件实际存在却打不开」的充分原因（新开的 tab 也会失败）。

---

## 3. 根因归类

| 候选 | 判定 | 依据 |
|---|---|---|
| VFS `/dsh/<工作区名>/...` 回映射失败 | ✅ **主因** | `WorkspaceUiSyncScript.kt:161-167` 生成该路径；`device-bridge.ts:167` 与 shipped worker bundle 只认 `/dsh/workspace` |
| `/api/vfs/file` 只读镜像 | ⚠️ 同构问题，非直接原因 | `LocalDshHost.kt:1018,1148-1165` 只服务 overlay 同步；预览走 `workspaceFiles.read` |
| 渲染组件缓存旧路径 / AI 移动后没刷新 | ⚠️ **次因** | `store.ts:200-204`；Worker `watch` 无 device 分支 |
| `FileActions` 路径解析回归 | ❌ 否 | 不在预览读取链上；`FileActions.kt:39-62` |
| 工作区名编码 / 中文名 | ⚠️ 放大因素 | `safeName()` 产生 `_uXXXX_hXXXXXX`，使 `/dsh/workspace` 命中概率更低；但即使 ASCII 名也只在恰为 `workspace` 时侥幸可用 |
| SAF `content://` 工作区 | 🚫 平台限制 | `DeviceTypertBridge.kt:882-884`、`device-bridge.ts:169-174` 明确拒绝 |

---

## 4. 修复建议（机制级，不逐文件 hack）

### 4.1 首选：统一 VFS 工作区路径为 `/dsh/workspace`（改动最小、风险最低）

在 `app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt`：

- `:161-167` 不再用 `'/dsh/' + safeName(...)`，改为固定 `/dsh/workspace`（即 `webworker-runtime` 的 `DSH_WORKSPACE`）；
- 保留 `workspace/rename` 把标题设为真实目录名、以及 `:180-186` 把响应里的 `path` 改回真实值 —— 用户看到的仍是真实目录名；
- `:235-255` 重启恢复逻辑同步改为确保 `/dsh/workspace` 存在（幂等），可保留旧 `/dsh/<safeName>` 的 mkdir 作为历史会话兼容；
- `safeName()` 可保留给兼容/诊断日志用，不再作为主路径。

效果：会话 cwd、files tab 的 `data-files-path`、交付物路径全部落在 `/dsh/workspace/...`，device bridge 原生接管，预览/编辑器/文件工具一致。也顺带让 `FileActions.resolvePath` 的「去掉第一段」规则对所有文件都正确。

> 注意：当前产品同时只支持一个 SAF 工作区（`DirectoryPicker.selectedPath()` 单值），所以统一路径不会造成多工作区混淆；若以后支持多工作区，走 4.2 的方案。

### 4.2 通用方案：让 device bridge 认识所有 VFS 工作区别名

改 `deepseek-harness-master/.../packages/experimental/webworker-runtime/src/android/device-bridge.ts:164-179`：

- 通过 init frame / `host.describe` 下发**别名列表** `vfsWorkspaces`（如 `['/dsh/workspace', '/dsh/<safeName>', ...]`），`resolveDevicePath` 对列表中任一前缀都剥离首段得到 `relative`；
- 或更保守：接受 `/dsh/workspace` **和**当前 `WorkspaceUiSyncScript` 算出的唯一别名（由 Kotlin 注入），**不要**无条件接受任意 `/dsh/*`（否则 `/dsh/home`、`/dsh/tmp`、`/dsh/config` 会被误导向真实工作区）。
- 同步更新 `packages/experimental/webworker-runtime/src/android/device-fs.ts` 的注释与 `shell` 路径改写 `Dp()`（worker bundle 约 16830 处也有同一硬编码 `/dsh/workspace`），避免 shell cwd 仍指向错误前缀。

这条需要重新生成 `assets/preview-app/preview/worker-pnrBAz0s.js`（本次不改、不构建，交给主 agent 决策）。

### 4.3 收敛路径解析（消除同类 bug 再发）

把 `FileActions.resolvePath` 里的规则抽成共享解析器（例如 `DevicePaths.resolve(raw): Result`），统一用于：

| 位置 | 现状 | 改法 |
|---|---|---|
| `FileActions.kt:39-62` | 唯一有 VFS 回映射 | 调用共享解析器 |
| `DeviceTypertBridge.kt:891-905` `resolveWithin` | `/dsh/...` 被当真实绝对路径 → `PATH_OUTSIDE_WORKSPACE` | 先识别 VFS 前缀再落到真实 root |
| `DeviceTypertBridge.kt:294-324` `fsRead` / `fsList` / `fsStat` 等 | 同样受影响 | 随 `resolveWithin` 一起修 |
| `LocalDshHost.kt:1496-1508` `writeSidebarFile` / `:1533-1539` `resolveInside` | `/dsh/...` 绝对路径被判越界 → 预览里的编辑器保存失败 | 同一解析器；保留 canonical + 分段边界校验 |

规则（通用）：
1. `content://` → 结构化失败 `WORKSPACE_NOT_FILE_BACKED`，不猜路径；
2. `/dsh/workspace/...` 及已知别名 → 相对当前 SAF 根目录；
3. 真实绝对 `/storage/...` → 原样，但仍做 canonical + 分段 containment；
4. 相对路径 → 相对当前 SAF 根目录；
5. 禁止裸 `startsWith` 判断越界（现有代码已有分段比较，保留）。

### 4.4 变更失效（次因）

在 Kotlin 侧 `device.fs.write/rename/remove`、`device.screen.capture` 等会改变真实工作区的操作成功后，广播一个轻量 workspace 版本/事件；页面侧收到后：

- 让 files tab 的 `DirectoryNode.refresh()` 重读（`ui-sidebar-files/src/client/directory-node.ts:99-103`）；
- 让预览 `TextStore.reset(tabId)`（`ui-sidebar-documentpreview/src/client/store.ts:210-221`）或走 `actions.reload`；

不要依赖 VFS 的 `watch` 去感知设备侧变化（它只覆盖内存 VFS）。

---

## 5. 平台限制（不要当 bug 硬修）

1. **`content://` 树 URI 工作区**：`DirectoryPicker.selectedPath()` 返回 `content://` 时没有可直接 `File` 化的路径（`DeviceTypertBridge.kt:882-884`），device bridge 也明确抛 `WORKSPACE_NOT_FILE_BACKED`（`device-bridge.ts:169-174`）。预览、`device.fs.*`、FileActions 的裸文件读取都无法工作。可行路径只有：ContentResolver/DocumentsContract 读字节，或把文件复制进 file-backed 目录后再预览。
2. **非主存储卷 / 仅 SAF 可见的卷**：同样只有 URI，无裸路径；Android scoped storage 下不能靠拼 `/storage/...` 解决。
3. **`/api/vfs/file` 不能作为任意真实文件读取通道**：它服务的是应用私有 overlay 状态同步；开放路径读取会引入本地任意文件读取面。
4. **`EXTRA_INITIAL_URI` 高亮不保证**（与本次报错无关，已知限制，见 `_tools/FILE_REVEAL_OPEN_SAVE.md:72`）。

---

## 6. 快速验证建议（供主 agent 真机时做，本次未做）

只读地确认失败路径形式即可定位属于 §2.3 的哪一种：

- 在 CDP/WebView console 取 `window.__DSH_WORKSPACE_UI_SYNC_LOG__`、`window.__DSH_WS_RESTORE_LOG__`；
- 取前几个 `li[data-files-entry="file"][data-files-path]` 的 `data-files-path`；
- 对照会话的 working-directory（files tab 页头路径）与 `host.describe.workspace`。

判定：
- `data-files-path` 以 `/dsh/workspace/` 开头却仍报错 → 检查 device bridge 是否启用、SAF 是否 file-backed；
- 以 `/dsh/<非 workspace>/` 开头 → §2.3 主因实锤；
- 以 `/storage/...` 开头 → 同属 bridge 前缀限制（§2.4）。

---

## 7. 未测项（如实标注）

- 未在真机/平板（ZY32MZXR7D / 20042969）上复现，未抓 logcat / CDP console / `data-files-path` 实际值。
- 未构建 APK、未重新生成 VFS 镜像或 worker bundle。
- 未验证 `workspaceFiles.read` 在真机上发出的完整 RPC 载荷（根据源码与 shipped bundle 的静态链路推断）。
- 未验证 `FileActions` 改动后三个系统动作在真机上的表现（本报告只论证它不参与预览读取）。
- 未验证用户所说「文件被 AI 移动」的具体时间点与路径变更形式；§2.7 是基于代码的推断。
- 解包 `vfs-image.tar.gz.bin` 只写入系统临时目录 `C:\Users\MECHREVO\AppData\Local\Temp\opencode\`，未改动仓库任何文件。
