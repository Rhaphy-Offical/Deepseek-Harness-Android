# DSHA「选择工作区 / 添加工作区」只读诊断报告

日期：2026-11-29　构建：commit `e9f3431`（当日修复版 APK）
诊断方式：CDP（WebViews）+ adb + 源码静态分析；**未修改任何源码**（仅在 `_tools` 下新增只读探针与本报告）。

## 0. 结论摘要

**根因在「页面侧 fetch 拦截器」，不在 SAF、不在桥接、不在路径归一化、不在 UI 同步、也不是模型菜单 CSS 误伤。**

`WorkspaceUiSyncScript.kt` 的 `wrap()` 只用 `input.url` 取 URL 字符串；而当前前端 `dsh-client-connection` 实际用 **`new URL(...)` 对象**作为 `fetch` 的第一个参数，`URL` 对象没有 `.url` 属性（实测 `('url' in new URL(...)) === false`）。于是 `u` 变成空串，`workspace/create` 判定失效，请求原样透传到 Worker VFS，VFS 对真实 Android 路径执行 `fs.realpath` 报 `ENOENT`，`createWorkspace` 抛 `WorkspaceCreateError`，导致：SAF 明明选完目录、Kotlin 侧也登记成功，但前端工作区实体没建出来、会话没跟着打开、侧栏不显示新目录。

另有一处同类缺陷：归一化分支对相对 `api/workspace/create` 会提前 `return orig.call(...)`，同样绕过拦截（已实测）。

状态判定：**部分可用**。
- 可用：原生 SAF 弹窗/选目录、`host.workspace.list/add/select`、中文目录 URI 换算与持久化、重启恢复建目录。
- 完全不可用（必现）：「选完目录 → 前端 createWorkspace → startSession → 侧栏出现新工作区」这条闭环，主界面菜单入口与侧栏 `+` 入口共用该链路，均受影响。

## 1. 设备与复现

### 1.1 设备

- 平板 `20042969`（23073RPBFC，density 280，浅色主题，Android 16）：在线，全程在此机复现。
- 手机 `ZY32MZXR7D`（density 390，暗色主题）：`adb devices` **只有平板**，手机离线，未做对照。DPI/主题相关性未测。

### 1.2 复现步骤与现象

1. **侧栏「添加工作区」** — CDP 点击 `button[aria-label="添加工作区"]`：
   - `__DSH_NATIVE_PICK_ENTRY_LOG__` 新增 `click 添加工作区…`（点击被正确拦截）。
   - `adb shell dumpsys activity activities` 显示 `topResumedActivity=com.google.android.documentsui/com.android.documentsui.picker.PickActivity` → **SAF 正常弹出**。
   - 截图：`D:\dsh plus\android\_shots\ws_sidebar_add_saf.png`。
2. **在 SAF 中选定目录（此前已选 `/storage/emulated/0/mods`）** — 页面日志：
   ```
   picked /storage/emulated/0/mods
   path /storage/emulated/0/mods
   err WorkspaceCreateError: workspace create failed: workspace/invalid-path:
       cannot create a Workspace at "/storage/emulated/0/mods":
       ENOENT: realpath failed, realpath '/storage/emulated/0/mods'
   ```
   侧栏工作区标题列表点击前后完全一致，**没有新增 `mods`**。
   - 证据：`_tools/ws_probe1_out.json`、`_tools/ws_probe2_value.txt`、`_tools/ws_probe_click_out.json`。
3. **主界面「选择工作区」锚点 / 菜单项** — 当前页面停在会话中，DOM 里 `button[aria-label="选择工作区"]`、`[class*="M6BHmW_workspace"]`、`role=menuitem` 的「添加工作区…」均不存在，**本轮未能实点**。历史文档 `_tools/WORKSPACE_MAIN_ENTRY_FIX.md:13-19` 记录该入口最终也汇入同一 `createWorkspace/startSession` 链路，因此必然受同一根因影响。
4. **输入框上方工作区按钮**：未在本次 DOM 中找到对应入口，未实测；同上链路推断同样受影响。
5. **切到已有工作区**（点侧栏列表项）：未实测。但 `host.workspace.select` RPC 本身实测正常（见 1.3）。

### 1.3 桥接层实测（`__DSH_POST__` 的误解需澄清）

- `window.__DSH_POST__('host.workspace.list' / 'workspace.list' / 'host.pickDirectory')` 一律返回
  `{"unsupported":true,"type":"..."}`。`__DSH_POST__` 确实是 `MainActivity.kt:495-503` 注入的原生桥，但 `DesktopBridge.kt:323` 的 `else` 分支只对白名单 type 放行，**`host.*` / `workspace.*` 不在白名单**。
- 正确通道是同源 HTTP（带 `X-Dsh-Local-Token`）：`fetch('/api/host.workspace.list')` → HTTP 200，返回 8 个已授权 SAF 工作区，含中文目录 `/storage/emulated/0/酷盒`（`uri` 为 `primary%3A%E9%85%B7%E7%9B%92`），当前 path=`/storage/emulated/0/mods`。
- `host.workspace.select` 实测：path 从 `/storage/emulated/0/mods` → `/storage/emulated/0/Pictures/mywork3` → 恢复 `mods`，`result.ok=true`。
- 结论：**桥接方法名/payload 在走 HTTP 时全部正确**，不是故障层。
- 证据：`_tools/ws_probe2_value.txt`（apis/posts 段）、`_tools/ws_probe5_out.json`。

## 2. 精确根因（含代码位置）

### 2.1 主因：`URL` 对象入参被拦截器漏判

`app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt:120-141`

```kotlin
120:    t.fetch = function (input, init) {
121:      var u = typeof input === 'string' ? input : (input && input.url);   // ← URL 对象没有 .url
...
139:      if (u.indexOf('workspace/create') < 0 || !init || typeof init.body !== 'string') {
140:        return orig.apply(this, arguments);                              // ← 实际走到这里，原样透传
141:      }
```

前端实际调用形态（`app/src/main/assets/plugins/@deepseek-ai/dsh-client-connection/client.js:10206-10222, 10265-10267`）：

```js
10206: function createWebConnectionRpc(doFetch) {
10207:   const send = doFetch ?? ((input, init) => globalThis.fetch(input, init));
10217:   const response = await send(new URL(`${channel}/${endpoint}`, resolveBase()), { ... });
10265: const transport = globalThis.__DSH_TRANSPORT__;
10266: const api = fixtureClient ?? transport?.createApiClient() ?? new WebApiClient();
10267: const rpc = fixtureClient?.rpc ?? createWebConnectionRpc(transport?.fetch);
```

CDP 实测：`new URL('http://127.0.0.1:3080/api/workspace/create').url === undefined`，`.href` 才是完整 URL。
所以 `u === ''` → line 139 为真 → Worker VFS 收到未经改写的 `/storage/emulated/0/mods`。

`dsh-client-runtime/client.js:9945-9949` 里 `create()` 把失败包装成 `WorkspaceCreateError` 抛出，
`WorkspaceUiSyncScript.kt:330-333` 的 `fns.cw({path}).then(ws => fns.ss(...))` 因此不执行：既没有新工作区实体，也没有 `startSession`。

### 2.2 次因：归一化分支提前返回（相对字符串也漏）

`WorkspaceUiSyncScript.kt:125-138`：对形如 `api/workspace/create` 的相对字符串，normalized 后直接
`return orig.call(this, next, init)`，同样不经 line 139 的 `workspace/create` 判定。

对照实验（`_tools/ws_probe5_out.json`，同一 transport、同一 body）：

| 入参形式 | 拦截器 LOG 增量 | 结果 |
|---|---|---|
| `api/workspace/create`（相对字符串） | **0** | 绕过（命中 2.2 提前返回） |
| `URL` 对象（前端真实形态） | **0** | 绕过（命中 2.1） |
| `/api/workspace/create`（绝对字符串） | 6 | `sync → mkdir true → rename true → kotlin false → select null → done` |
| 完整 `http://127.0.0.1:3080/api/workspace/create` 字符串 | 6 | 同上 |

### 2.3 反证：拦截链本身、VFS、UI 刷新都是好的

用绝对字符串手动触发拦截后（`_tools/ws_probe5_out.json`、`_tools/ws_probe_ui_after_out.json`）：

- `__DSH_WORKSPACE_UI_SYNC_LOG__`：`sync /storage/emulated/0/probe-21 -> /dsh/probe-21`、`mkdir true`、`rename true`、`done <id>`。
- 侧栏标题立刻出现 `probe-21`、`probe-42` → **UI 同步正常**。
- `host.workspace.list` 中文目录 `/storage/emulated/0/酷盒` 路径正确 → **SAF URI→路径换算、中文编码、归一化（safeName → `/dsh/_u9177_u76d2_hd92fa5`）都正常**，`__DSH_WS_RESTORE_LOG__` 的 `mkdir true / legacy-mkdir true` 也正常。
- `kotlin false / select null` 是探针路径未获 SAF 授权所致（符合 `DshHostEngine.kt:947-952` 的授权门禁），不是缺陷。

### 2.4 已排除项

- **SAF**：`MainActivity.kt:75-77` 的 `workspacePicker` → `DirectoryPicker.complete()`；`DirectoryPicker.kt:195-242, 316-329, 332-346` 的持久化授权、`uriToPath`、中文目录名均实测正常；`host.workspace.list` 能看到全部条目。
- **桥接**：见 1.3；RPC 名与 payload 正确。
- **路径归一化**：`WorkspaceUiSyncScript.kt:57-77` 的 `safeName` 对中文/ASCII 表现符合设计；重启恢复日志正常。
- **UI 同步**：见 2.3，拦截成功时侧栏即时刷新。
- **CSS 回归**：`ModelPickerStyleScript.kt:24-40, 63` 的选择器全部限定 `[class*="XgL0oq_*"]`，不命中任何工作区按钮；无 `document.body.click()` 全局关闭菜单逻辑。排除。
- **设备掉线**：诊断末尾平板一度短暂掉线，`adb devices` 重连后恢复；已 force-stop 遗留的 DocumentsUI，设备当前前台回到 `ai.deepseek.dsh.android/.MainActivity`。

## 3. 修复建议（按优先级）

### 3.1 主修：`WorkspaceUiSyncScript.kt:121`（最小改动，风险低）

把取 URL 的逻辑改为同时兼容 `URL` / `Request` / 字符串：

```js
var u = typeof input === 'string' ? input
      : (input && (input.url || input.href || String(input)));
```

- 保持 `input` 原样传给 `orig`（line 162 / 140），只让 `u` 用于判定。
- `URL.href` 是绝对地址，经 line 126-138 归一化时 `abs.pathname` 为 `/api/workspace/create`，不会被当成页面目录下的相对 `api/*` 提前返回，随后 line 139 能正确命中。
- 风险：`Request` 仍优先用 `.url`，行为不变；`URL` 带查询串时 `indexOf('workspace/create')` 仍稳定；需回归所有非 `workspace/create` 请求，确认 `u` 从 `''` 变为完整 URL 后，line 126-135 的归一化不会误伤（该分支只在 `abs.pathname` 以页面目录开头且 remainder 以 `api/` 开头时触发，实测绝对 `/api/*` 与完整 URL 均可正常透传）。

### 3.2 次修：`WorkspaceUiSyncScript.kt:125-138`（防止相对字符串漏网）

把 `workspace/create` 判定提到归一化之前，或归一化后**不要提前 return**，而是把 `next` 作为新 `input` 继续往下走 line 139 的判定：

```js
// 归一化后：input = next; init = init; 继续下面的 workspace/create 分支
```

- 风险：这是全局 fetch 包装，改动会影响所有同前缀 `api/*` 请求；建议只把「提前返回」改为「继续判定」，不要改变 `orig.call(this, next, init)` 的调用形式（已实测该形式对 `/api/*` 有效）。

### 3.3 可选加固（本次不需要，但建议评估）

若后续上游又把 `createApiClient` 改成自行缓存 native fetch，可在 document-start 直接包装 `globalThis.fetch`，或同时包装 `t.createApiClient` 返回对象。本次证据显示插件 apply 时拿到的就是已包装的 `t.fetch`，因此**先做 3.1 + 3.2 即可**，避免扩大改动面。

### 3.4 修复后回归清单

1. 主界面空白会话页：点锚点「选择工作区」→「添加工作区…」，选一个**中文名**目录；
2. 侧栏 `+`：同样选一个英文目录；
3. 检查 `__DSH_WORKSPACE_UI_SYNC_LOG__` 出现 `sync / mkdir true / rename true / kotlin true / select ok / done`；
4. 检查 `__DSH_NATIVE_PICK_ENTRY_LOG__` 无 `err WorkspaceCreateError`；
5. 侧栏出现新目录名，当前会话切到新工作区；
6. `fetch('/api/host.workspace.list')` 的 `path` 等于所选目录。

### 3.5 诊断残留（需如实标注）

为验证拦截链，本次用绝对 URL 调用创建了两个 **仅 VFS 存在、未获 SAF 授权** 的工作区 `probe-21`、`probe-42`（日志 `kotlin false`）。它们现在显示在侧栏。如需清理，可用 `workspace.delete` RPC 或在 UI 中删除；不影响故障结论。

## 4. 未测项（如实标注）

- 主界面「选择工作区」锚点及其「添加工作区…」菜单项的实际点击（当前页面不在空白会话页，DOM 无此元素）。
- 输入框上方的工作区按钮（本轮未在 DOM 定位到独立入口）。
- 侧栏已有工作区列表项的点击切换、会话是否跟随切换（仅 RPC `host.workspace.select` 实测通过）。
- 手机 `ZY32MZXR7D` 对照（离线）；因此 DPI/主题相关性未验证。
- 修复后长时间重启、SAF 权限续期后的完整闭环（只从 `__DSH_WS_RESTORE_LOG__` 间接确认恢复建目录正常）。

## 5. 证据文件索引

- `android/_tools/ws_probe1_out.json` — 页面状态、RPC 返回、按钮 DOM
- `android/_tools/ws_probe2_value.txt` — `__DSH_POST__` unsupported、HTTP RPC 成功、工作区列表、entry/restore 日志
- `android/_tools/ws_probe3_value.txt` — 复现 `WorkspaceCreateError` 且**页面侧 fetch 零命中**
- `android/_tools/ws_probe4_out.json` — `URL` 对象无 `.url` 属性、URL 对象调用不写 sync 日志
- `android/_tools/ws_probe5_out.json` — 三种入参形式的拦截对照、`host.workspace.select` 往返
- `android/_tools/ws_probe_ui_value.txt` — 侧栏工作区 DOM 快照
- `android/_tools/ws_probe_ui_after_out.json` — 拦截成功时侧栏即时新增 `probe-21`/`probe-42`
- `android/_tools/ws_probe_click_out.json` — 点击侧栏 `+` 前后 DOM/日志
- `android/_shots/ws_sidebar_add_saf.png`、`android/_shots/ws_probe2_saf.png` — SAF 弹出截图
