# 交接文件：在文件夹中显示 / 默认应用打开 / 另存为（Android）

本轮只改源码与已落盘的 assets 脚本；**未构建、未安装 APK、未 adb、未真机验证**（由主 agent 统一构建验证）。

## 需求与结论

DSHA 交接的文件此前存在三个断点：

1. `host.openPath` 在 Kotlin 侧是空实现（`JSONObject().put("opened", true)`），UI 点击后什么也不发生。
2. `host.describe.canOpenPath = false`，交付物面板的“在文件夹中显示”按钮和文件 chip 的打开入口被前端判定为不可用/仅在 `hidden > 0` 时才出现。
3. 右侧栏 files tab 只是列表，没有任何系统级动作入口。

已补齐：Kotlin 原生桥三个动作 + 交付物面板每个文件的三个按钮 + 右侧栏文件行/头部的三个按钮 + FileProvider/SAF 配置。全部只走 `content://` Uri，适配 Android 10+ scoped storage。

## 改动文件

| 文件 | 改动 |
| --- | --- |
| `app/src/main/java/ai/deepseek/dsh/android/host/FileActions.kt`（新增） | 路径解析（绝对/工作区相对/VFS `/dsh/...` 回映射）、三个系统动作的 Intent 实现、另存为字节复制与结果回调 |
| `app/src/main/java/ai/deepseek/dsh/android/bridge/DesktopBridge.kt` | `postMessage` 新增 `file.reveal` / `file.openWith` / `file.saveAs` 三个桥类型 |
| `app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt` | `host.openPath` 从空实现改为调用 `FileActions.openPath`（目录→定位，文件→默认应用打开） |
| `app/src/main/java/ai/deepseek/dsh/android/host/DeviceTypertBridge.kt` | `hostDescribe().canOpenPath` 改为 `true` |
| `app/src/main/assets/dsh-rpc.json` | golden `host.describe.value.canOpenPath` 改为 `true` |
| `app/src/main/java/ai/deepseek/dsh/android/DshApplication.kt` | `FileActions.init(context)` |
| `app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt` | 注册 `ActivityResultContracts.CreateDocument("*/*")` launcher，注入 `FileActions.saveLauncher` |
| `app/src/main/AndroidManifest.xml` | `<queries>` 增加 content / `*/*` / `resource/folder` 的 VIEW、OPEN_DOCUMENT、CREATE_DOCUMENT 查询意图 |
| `app/src/main/res/xml/file_paths.xml` | 增加 `<external-path name="external_files" path="." />` 与 `<root-path name="root" path="." />` |
| `app/src/main/java/ai/deepseek/dsh/android/host/FileActionsScript.kt`（新增） | 注入文件：暴露 `window.__DSH_FILE_ACTIONS__`、Android 标记，给右侧栏文件行/头部补三个按钮 |
| `app/src/main/java/ai/deepseek/dsh/android/host/InjectedScripts.kt` | `ALL` 拼接 `FileActionsScript.SCRIPT` |
| `app/src/main/assets/plugins/@deepseek-ai/dsh-client-ui-deliverables/client.js` | 交付物每个文件 chip 增加三个系统动作按钮；“在文件夹中显示”始终可见并接上原生；新增中英文案与 DSH token 样式 |

## Intent 细节

### 在文件夹中显示（`file.reveal`）

1. 文件位于主存储（`/storage/emulated/0/...`）时：
   - `folderUri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:<父目录相对路径>")`
   - `fileUri  = DocumentsContract.buildDocumentUri(..., "primary:<文件相对路径>")`
   - `Intent(Intent.ACTION_VIEW).data = folderUri`，`putExtra(DocumentsContract.EXTRA_INITIAL_URI, fileUri)`，`FLAG_GRANT_READ_URI_PERMISSION`
   - 若没有应用响应，再试 `ACTION_OPEN_DOCUMENT` + `EXTRA_INITIAL_URI = fileUri` + `CATEGORY_OPENABLE`。
2. 非主存储或无匹配活动时回退：`FileProvider.getUriForFile()` 得到父目录与文件的 content Uri，`ACTION_VIEW` + `resource/folder` + `EXTRA_INITIAL_URI`。
3. 返回 `{ok, revealed, exact, path}`；`exact=true` 表示带了文件级 INITIAL_URI，支持的文件管理器会高亮目标文件。

### 用默认应用打开（`file.openWith`）

`ACTION_VIEW` + `FileProvider` Uri + MIME（按扩展名，未知用 `application/octet-stream`）+ `FLAG_GRANT_READ_URI_PERMISSION`，外层 `Intent.createChooser()`，避免隐式解析失败并让用户选择默认应用。返回 `{ok, opened, path}`。

### 另存为（`file.saveAs`）

`ActivityResultContracts.CreateDocument("*/*")` 由 MainActivity 注册，Kotlin 只传建议文件名；系统返回目标 Uri 后，`contentResolver.openOutputStream(uri, "w")` 把源文件字节流复制过去。成功/取消均通过 `file.saveAs.result` 事件通知页面，并 resolve 同一桥 Promise。返回 `{ok, pending|message}`。

### 旧 RPC 兼容（`host.openPath`）

交付物 chip 的点击与旧“在文件夹中显示”按钮都走 `host.openPath`。Kotlin 现在按目标类型分流：目录 → `revealInFolder`，文件 → `openWithDefaultApp`，并保证成功时 `opened === true`（满足连接插件的 `hostOpenPathValueSchema`）。

## 页面接入

- **交付物面板**：`ProducedFiles` 的每个 chip 后面渲染三个紧凑按钮（⌖ / ↗ / ⇩），只在 `host.canOpenPath && window.__DSH_FILE_ACTIONS_ANDROID__` 时显示；样式全部使用 `--dsw-alias-*` token。
- **右侧栏文件 tab**：`FileActionsScript` 扫描 `li[data-files-entry="file"][data-files-path]`（上游 ui-sidebar-files 的稳定数据属性），把三个按钮追加进该行；页头当前工作区路径旁追加“在文件夹中显示”。路径来自上游的绝对路径；若会话 cwd 是 Worker VFS 的 `/dsh/<工作区名>/...`，Kotlin 会去掉第一段后拼回真实 SAF 工作区。
- 脚本只在主世界注入一次，用定时器扫描而非 MutationObserver，避免自身插入触发循环。

## 验证方式（主 agent 构建后）

1. 构建一个 debug APK 并安装；在设置中选择真实 SAF 工作区，让 agent 写文件到工作区。
2. 对话结束后的“产物”行：点击每个文件后的 ↗ 应弹出系统 chooser 并能用文本/图片应用打开；⌖ 应拉起文件管理器并定位（Files by Google / AOSP Files 支持高亮）；⇩ 应打开系统保存对话框，选目标后文件字节一致。
3. 右侧栏 files tab：任意文件行的三个按钮行为与上面一致；页头 ⌖ 打开当前工作区目录。
4. 取消另存为时 Promise 正常 resolve，不留挂起。
5. `adb logcat -s FileActions`：失败会打印 `startActivity failed` / `saveAs failed` 原因。

## 限制与已知问题

- **高亮不保证**：`EXTRA_INITIAL_URI` 是“建议”字段，部分 OEM 文件管理器只打开父目录或完全忽略它；此时 `exact=false`，仍至少定位到所在目录。AOSP Files / Material Files 支持较好。
- **不支持裸 file://**：所有跨应用 Uri 都经 FileProvider 或 DocumentsProvider，避免 `FileUriExposedException` 与 scoped storage 拒绝。
- **`<root-path>` 权限较宽**：为了让任意 SAF 工作区卷也能共享文件而声明；Authority 不 exported 且只通过 chooser 临时授权读，外部应用无法长期访问。
- **VFS 路径映射是尽力而为**：`/dsh/<name>/...` 统一映射到当前选中的真实工作区；若会话来自另一个工作区，可能指错文件（右侧栏 files tab 通常只在当前会话 cwd 上工作）。
- **一次另存为一个回调**：`FileActions.onSaveResult` 是单槽，快速连点两次可能只回传最后一次结果；常规单次点击不受影响。
- **MIME 固定 `*/*`**：`CreateDocument` 的 MIME 在 launcher 注册时固定，无法按文件动态设置；系统保存对话框仍会用建议文件名与用户选择的位置。
- **仅 Android 生效**：按钮由 `window.__DSH_FILE_ACTIONS_ANDROID__` 标记与 `canOpenPath` 联合门控；桌面/Web 端沿用原有页面内打开行为。
