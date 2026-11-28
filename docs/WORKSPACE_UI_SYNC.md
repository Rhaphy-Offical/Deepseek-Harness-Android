# SAF 选目录后 UI 侧栏/顶栏不同步 — 修复报告

真机：`20042969`（Redmi Pad SE），日期 2026-11-28。APK 已重新构建并安装。

## 1. 问题

点“添加工作区”选中真实目录后，Kotlin 侧 SAF 工作区已经切换（`host.workspace.list` 的
`currentWorkspaceId` 指向新目录，`device.fs.write` 也写进新目录），但 DSH 前端侧栏工作区
和顶部工作区标签仍显示 `workspace`（即 `default-workspace` 的本地化名）。

## 2. 根因（已用真机 CDP 证实）

前端回调链（`dsh-client-ui-workspace/lib/client.js`）：

```
NativeDirectoryFlow.onPicked(path)
  → adoptDirectory(path)
  → createWorkspace({path})
  → workspaces.create(input)
  → onPick(workspace.workspaceId)
```

`createWorkspace` 走 typert 端点 **`workspace/create`（斜杠）**，由 **Worker VFS** 的
`dsh-api-workspace-controller` 处理。VFS `WorkspaceRegistry.create()` 对路径执行
`fs.realpath`，真实 Android 路径在 VFS 镜像里不存在：

```
POST api/workspace/create  payload={args:{request:{path:"/storage/emulated/0/Pictures"}}}
→ {"ok":false,"error":{"code":"workspace/invalid-path",
   "message":"cannot create a Workspace at \"/storage/emulated/0/Pictures\":
              ENOENT: realpath failed, realpath '/storage/emulated/0/Pictures'"}}
```

于是 `adoptDirectory` 走 catch，只弹错误框并关闭 flow；前端 workspace 实体没有被更新，
仍是 VFS 默认工作区（`title === 'default-workspace'` → `workspaceDisplayTitle()` 显示
本地化名 `workspace`）。

对照：Kotlin 宿主处理的是**点号**端点 **`workspace.create`**（`DshHostEngine.handle`），
`get payload.path` / `title=File(path).name`，对 SAF 授权根返回正确 workspace，实测：

```
{"ok":true,"value":{"workspace":{"workspaceId":"ws-cf93a63c-...",
 "path":"/storage/emulated/0/Pictures","title":"Pictures"},"created":true}}}
```

即：Kotlin 的 SAF 工作区和前端 VFS 工作区是两套；前端 `workspace/create` 从来不到 Kotlin。

### 补充实测结论（影响方案选型）

- 直接把 `workspace/create` 改道到 Kotlin 后，侧栏能显示新目录名，但 Kotlin 的
  `workspaceId`（`ws-...`）不在 VFS 会话表里，`onPick → startSession(id)` 报
  `workspace/not-found`，顶栏不更新且弹错误框。
- 只把 VFS create 的 path 换成 VFS 可见路径并改响应：VFS `workspace/follow` 流的
  baseline/增量会把改过的 title/path 冲掉，且 VFS `workspace/rename`（斜杠端点）能
  持久化 title，侧栏和顶栏才会稳定显示新目录名。
- VFS 的 `directoryPicker/createDirectory` 只能在已存在的父目录（如 `/dsh`）下建目录；
  建在 `/dsh/workspaces`（不存在）会静默失败，VFS `realpath` 仍 ENOENT。

## 3. 修复

新增 `app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt`，在
`MainActivity` 的 `WebViewCompat.addDocumentStartJavaScript(...)` 链中追加（无
document-start 特性的兜底分支也注入）。

要点：

1. 在 document-start 用 `Object.defineProperty(window,'__DSH_TRANSPORT__', {get,set})`
   包住 transport 的 `fetch`。**必须在赋值瞬间包**：`installConnection` 会捕获
   `transport.fetch`，页面加载后再包无效（实测确认）。
2. 只拦 `workspace/create` 且路径以 `/storage/` 或 `/sdcard/` 开头的请求；其余原样透传。
3. 对真实路径：
   - 经 Worker transport 调 VFS `directoryPicker/createDirectory` 在 `/dsh/<目录名>` 建可见目录；
   - 把 VFS `workspace/create` 的 path 换成该 VFS 路径，使 create 成功并得到一个 VFS
     workspace id（`onPick → startSession` 能正常建会话）；
   - 经 Worker transport 调 VFS `workspace/rename` 把标题持久化为真实目录 basename，
     使 `workspace/follow` 流后续基线/增量不会退回默认名；
   - 把 create 响应的 `title`/`path` 改回真实值，立刻反映到 UI；
   - 同源带本地 token 调 Kotlin `workspace.create`（点号端点）登记/选中真实 SAF 目录，
     保证 `device.fs.*` 等文件工具继续指向真实目录。
4. 不改 Worker bundle / VFS baseline / preset；不动 DirectoryPickerEarlyScript、fetch
   插件桥、多工作区 RPC、OAuth、悬浮窗 tracker。

改动文件：

- `app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt`（新增）
- `app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`（document-start 注入链 + 兜底分支各 1 处）

## 4. 真机验证

构建（成功）：

```
JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
ANDROID_USER_HOME='D:\dsh plus\android\.android-user-home'
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
# BUILD SUCCESSFUL，日志 _tools/_build_workspace_ui_sync.log
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

CDP 验证（脚本助手：`_tools/cdp_quiet.mjs`、`_tools/cdp_run.ps1`、`_tools/cdp_inject_test.mjs`）：

- 真实路径 `/storage/emulated/0/Pictures/mywork` 经前端回调链
  `onPicked(path) → adoptDirectory → createWorkspace` 实测日志：

```
sync /storage/emulated/0/Pictures/mywork -> /dsh/mywork
mkdir true
rename true
kotlin true
done 522dcbed-1ef6-42aa-ac46-71644b76ad02
```

- DOM 结果：侧栏 `_8CYaja_title` = `mywork`，顶部 `M6BHmW_workspaceLabel` = `mywork`，
  无 `[role=alert]` 错误框，目录选择弹窗已关闭。
- 同一会话内 `device.fs.write {path:'mywork/final.txt', content:'OK'}` → `ok:true`，
  `device.fs.list {path:'mywork'}` 显示
  `/storage/emulated/0/Pictures/mywork/final.txt`（真实目录，2 字节）。
- `host.workspace.list` 的 current 仍是 `ws-cf93a63c-...`（Pictures，真实 SAF 工作区）。
- 回归冒烟：`__DSH_DIRECTORY_PICKER_EARLY__=true`、`__DSH_DIRECTORY_PICKER__.pick` 为
  function、`__DSH_PLUGIN_FETCH_BRIDGE__=true`（calls=260, fallback=0, errors=[]）、
  `__DSH_FLOAT_SESSION_TRACKER__=true`、`dshDesktop.openExternal` 为 function、
  Kotlin `workspace.list` 与 `host.workspace.list` 均 ok。

## 5. 如实标注的限制

- ~~**SAF 入口与描述不一致**~~（已在补充修复中解决，见文末「补充修复：侧栏 + 走原生 SAF」）。
- VFS 侧为了兼容会话注册表，用 `/dsh/<目录名>` 作为 stand-in 路径；UI 显示名和
  Kotlin 文件工具路径都是真实目录，但 VFS 内部实体 path 是 stand-in。这是不动 Worker
  bundle/VFS baseline 的前提下，使 `startSession` 可用且 `follow` 流不回退的最小折中。
- 测试过程中在设备 `/sdcard/Pictures/` 下留下了 `mywork`、`mywork3`、`uicheck` 等
  自建目录及少量测试文件；侧栏当前保留演示工作区 `mywork`（显示名）。

---

## 补充修复：侧栏「添加工作区」(+) 改走原生 SAF（同日收尾）

### 问题

侧栏 `+`（aria-label「添加工作区」）点击后弹出的仍是 VFS 目录浏览器
（“选择工作区目录 / 主目录 / attachments, dsh-pet …”），`NativeDirectoryFlow.pick()`
未被调用；`__DSH_DIRECTORY_PICKER__` 全局存在且有 `pick()`，但此入口没走它。

### 最小改动

继续改 `WorkspaceUiSyncScript.kt`，在同一 document-start 脚本尾部追加一个捕获阶段
click 拦截器（只匹配 aria-label/title 含「添加工作区」/「add workspace」的按钮）：

- `preventDefault + stopImmediatePropagation`，不让 React 打开 VFS 浏览器；
- 调 `__DSH_DIRECTORY_PICKER__.pick()`（→ `directory.pick` → 系统 SAF）；
- 原生桥响应在本机实测会先返回 `null`、而 Kotlin 的 SAF 登记稍后才完成，因此
  轮询 `host.workspace.list` 的权威当前路径，变化后取该真实路径；
- 把路径喂给前端已暴露的 `createWorkspace({path}) → startSession(id)`，复用上面
  已验证的同步链路（VFS 建目录 / rename 持久化标题 / Kotlin `workspace.create`）；
- 另加 `selectExact(path)`：`workspace.create` 的 `sameOrUnder` 会命中第一个
  祖先（如 `Pictures`），所以按精确路径再调一次 `host.workspace.select`，
  保证 `device.fs.*` 落在刚选的目录本身，而不是它的父目录。

其它按钮/点击、原生 picker 不可用时一律原样放行。

构建安装：`_tools/_build_native_pick_entry*.log`（均 BUILD SUCCESSFUL），
`adb install -r app-debug.apk` 成功。

### 真机证据

- 点侧栏 `+` 后 `dumpsys activity activities` 的 topResumedActivity 变为
  `com.google.android.documentsui/com.android.documentsui.picker.PickActivity`（系统原生 SAF）。
  截图见 `_tools` 会话临时目录 `saf2.png`（Pictures 列表 + 「使用此文件夹」）、
  `saf7.png`（“要允许 … 访问 uicheck 中的文件吗？”权限弹窗）。
- 实测依次选中 `uicheck`、`mywork3` 后，侧栏工作区标题和顶栏标签随之变为对应名字；
  选中 `mywork` 时的完整日志：

```
click 添加工作区
picked null
poll /storage/emulated/0/Pictures/uicheck   （多次，等待 SAF 登记）
poll /storage/emulated/0/Pictures/mywork3
path /storage/emulated/0/Pictures/mywork3
cw 48ce80bf-e428-4069-8c53-ef8c2dcb04e2
sync /storage/emulated/0/Pictures/mywork3 -> /dsh/mywork3
mkdir true / rename true / kotlin true / select true / done ...
```

- 最终态（精确选中 `mywork`）：
  - 侧栏 `_8CYaja_title` = `mywork`，顶部 `M6BHmW_workspaceLabel` = `mywork`；
  - `device.fs.list {path:'.'}` 返回 `path: /storage/emulated/0/Pictures/mywork`，
    含 `final.txt`、`native-saf-check.txt`；`device.fs.write` 成功；
  - `host.workspace.list` currentWorkspaceId = `ws-7021a897-...`（mywork 的 SAF id）。
- 回归：`__DSH_DIRECTORY_PICKER_EARLY__`、`__DSH_PLUGIN_FETCH_BRIDGE__`
  （fallback=0 / errors=[]）、`__DSH_FLOAT_SESSION_TRACKER__`、`__DSH_POST__`、
  `dshDesktop.openExternal`、Kotlin `workspace.list` / `host.workspace.list` 均正常。

### 补充限制

- 原生 pick 桥响应为空时的轮询间隔 500 ms、最长 100 s；实测 SAF 授权完成后约
  8–17 s 才检测到路径变化（MIUI DocumentsUI 回调较慢），期间 UI 不更新。
- 仍不动 Worker bundle/VFS baseline/preset；VFS 侧 `/dsh/<目录名>` stand-in 的折中不变。
