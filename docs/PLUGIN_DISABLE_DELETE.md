# DSHA 插件「停用 / 删除」功能补全报告

范围：只改源码，未构建、未安装 APK、未做 adb 操作；构建与真机验证由主 agent 统一执行。

## 1. 现状盘点（改前）

| 对象 | 改前能力 | 入口 / 实现 | 结论 |
| --- | --- | --- | --- |
| 设置 → 内置插件（29 张会话插件卡片） | 只有静态快照：`SESSION_PLUGINS` 29 项，其中 `tool-bash`、`tool-plugin-manager`、`plugin-market/tools` 三项 chip 写死「已停用」 | `MainActivity.kt` 的 `INJECT_BRIDGE_JS` 内 `dshMakePluginPanel` / `pluginPanelCard` | **没有开关、没有删除**，用户看到「已停用」却无法切换——这正是用户反馈的问题 |
| APK assets 打包插件（`assets/plugins/<module>/client.js`，实际扫描到 43 个 `@deepseek-ai/*`） | `PluginManager.inventory()` / `setEnabled()` 可读写 `SharedPreferences`，但只通过模型工具 `plugin_inventory` / `plugin_toggle` 暴露；`effect=local-state-only`，不启停 fiber | `PluginManager.kt` | 有持久化状态但**没有 UI** |
| 用户安装的 VFS overlay / 本地工作区插件 | 有真正的删除：`plugin.overlay.remove` → `PluginOverlayStore.remove()`，注册表与磁盘同时移除；另有 GitHub 安装面板的「移除」按钮 | `PluginUiScript.kt`、`AndroidSettingsScript.kt`、`DesktopBridge.kt`、`LocalDshHost.kt` | 能真删，但**内置插件设置面板里看不到这个入口** |
| 插件加载失败恢复面板（`PLUGIN_RECOVERY.md`） | 已有「停用」：`plugin.disable` → `PluginBootRecovery.disable()`，把坏 overlay 从注册表移除并写 `dsh_plugin_recovery disabled.log`；页面 JS `__DSH_PLUGIN_RECOVER__.disable`、`plugin.recover`、`plugin.overlay.list/removeAll` 齐备 | `PluginBootRecovery.kt` + 注入层 | 应急停用已存在，且是真停用（overlay 不再进入启动列表）；但它是「故障恢复」入口，不是设置面板里的日常开关 |

结论：**删除能力在 overlay 侧已经存在但面板不可见；内置插件卡片缺开关；assets 插件的状态持久化缺 UI**。三者此前没有收口到同一个「内置插件」面板。

## 2. 本次实现

### 2.1 Kotlin / 桥接（新增，均为只读写本地状态）

- `PluginManager.kt`
  - 新增 `uiStateKey(id) = "ui-builtin-enabled:$id"`，与 asset 的 `enabled:$id` 分开存放。
  - 新增 `uiStates(ids: JSONArray)`：批量读卡片状态，未持久化的 id 不返回（由 UI 用自己的默认值）。
  - 新增 `setUiState(id, enabled)`：写 `SharedPreferences`，返回 `effect=ui-state-only`，明确不启停 fiber。
- `DshHostEngine.kt`：把 `pluginManager` 包成 4 个只读/写入口（`pluginInventory` / `pluginSetEnabled` / `pluginUiStates` / `pluginSetUiState`），内部实例保持 private。
- `LocalDshHost.kt`：新增 `pluginBuiltinInventory()`、`pluginBuiltinSetEnabled()`、`pluginCardStates()`、`pluginCardSetEnabled()` 委托方法，不碰工具执行路径。
- `DesktopBridge.kt`：新增两个 bridge type：
  - `plugin.panel.data` → `{ok, uiStates, assets, installed}`，一次拉取卡片状态、APK assets 清单、已安装 overlay 列表；
  - `plugin.panel.toggle` → `{scope:"ui"|"asset", id, enabled}`；`scope=ui` 写卡片快照状态，`scope=asset` 复用 `PluginManager.setEnabled`。两者都 `commit()` 到 SharedPreferences，重启保留。
  - 删除沿用已有 `plugin.overlay.remove`，没有重复造轮子。
  - 两个新 type 只走 `DshAndroidBridge`，未加入 `RECOVERY_RPCS`，因此**不开放带 token 的本机 HTTP RPC**（保守起见，面板用不到）。

### 2.2 设置面板 UI（`MainActivity.kt` 的注入 JS）

保持原来的 dialog 内嵌面板、原生样式采样和卡片网格不变，在「内置插件」面板里做增量：

1. 29 张会话插件卡片：每张 chip 行新增 `停用 / 启用` 按钮（`data-dsh-plugin-toggle`，`data-scope=ui`）。
   - 默认值仍按原快照：`tool-bash` / `tool-plugin-manager` / `plugin-market/tools` 为「已停用」（审计脚本的 `disabledChips: 3` 不受影响）。
   - 点过开关后以 `uiStates` 为准；状态 chip 和展开区「状态：已停用」同步更新。
2. 新增分组「APK 内置插件」（`data-dsh-plugin-group="assets"`）：列出 `PluginManager.inventory()` 的 43 个 assets 插件，每行有 `停用 / 启用`（`data-scope=asset`）和明确文案「停用仅保存本地状态；APK 内置文件不可删除」。
3. 新增分组「已安装的插件」（`data-dsh-plugin-group="installed"`）：列出 overlay 条目，每行有真正的 `删除`（调用 `plugin.overlay.remove`），文案「删除后需重载；不可恢复」。
4. 面板顶部新增状态行 `data-dsh-plugin-status`，如实显示「正在保存 / 已停用 / 删除成功 / 保存失败」，不静默吞错。
5. 渲染签名加入 `PLUGIN_STATE.dataVersion`，数据到位后才重绘新增两组；开关只就地更新 DOM，不 `innerHTML` 重建，避免触发设置页 MutationObserver 的 ~90ms 重绘死循环（与原有防环策略一致）。
6. 所有样式仍复用同一 dialog 的原生元素采样：`data-dsh-plugin-row/card-title/card-desc/chip/action`，没有写死主题色/字号；新按钮用 `data-dsh-plugin-action` 跟随原生 expander 字体。
7. 兼容既有审计脚本：新增行用 `data-dsh-plugin-panel-row`（不是 `data-dsh-plugin-row`），新增状态 chip 文案用「启用中/已禁用」（不是「已停用」），因此 `02_settings.js` 的 29 卡片与 3 个「已停用」chip 计数不受影响。

严格只作用于插件面板；未改模型菜单、workspace、悬浮窗、latest_reminder 的路径。

## 3. 哪些能删、哪些只能停用

| 插件来源 | 停用 | 删除 | 生效范围 |
| --- | --- | --- | --- |
| 用户安装的 VFS overlay（`plugin.overlay.install` / `plugin.install.local` / 工作区安装） | 故障恢复层的 `plugin.disable`：从注册表移除 + 写恢复日志，启动不再加载 | **真删除**：设置面板新分组的「删除」/ 原 GitHub 面板「移除」→ `PluginOverlayStore.remove()`，注册表与 overlay 目录一起移除；删后重载页面验证 | 真实生效（Worker 启动时读取 `/api/plugin-overlays`） |
| APK assets 打包插件（`assets/plugins/@deepseek-ai/*`，43 个） | 面板 `停用` → `PluginManager.setEnabled` 写 `enabled:<entryId>`，`plugin_inventory` / `describe` 反映 | **不可删除**：APK 内置文件运行时不能改；UI 文案已明确 | 仅本地状态，不启停 fiber，不阻止 VFS 内 bundle 装载 |
| 会话插件快照（29 项，来自 Agent 预设层） | 面板 `停用` → `ui-builtin-enabled:<id>` 写 SharedPreferences，重启后 chip 保留 | **不可删除**：不是独立可移除文件，只是快照条目 | 仅 UI 快照状态；不声称停掉运行时插件 |

重要边界：历史要求「插件失败不能锁死 app，用户必须能禁用坏插件」由**已有的恢复面板 + overlay 删除**满足；本次给内置卡片加的开关是**状态开关**，不能替代坏插件的强制停用。UI 状态行与本报告都按这个口径表述，不误导用户。

## 4. 待主 agent 真机验证（未做）

构建命令沿用 `PLUGIN_RECOVERY.md`；构建后建议按以下顺序：

1. 打开 设置 → 内置插件：确认面板仍在同一 dialog 内、29 张会话卡片 + 3 个「已停用」chip + 双搜索框未退化；顶部状态行存在；新增「APK 内置插件」「已安装的插件」两组能看到且可滚动。
2. 点任意会话卡片的 `停用`：状态行显示「已停用：…（本地状态…）」；chip 变「已停用」，按钮变「启用」；重开设置/切 tab 回来仍保持；重启 app 后仍保持。再点「启用」恢复。
3. 点 APK 内置插件的 `停用`：状态行提示本地状态；`plugin_inventory` 里对应 entryId 的 `enabled` 变为 false；确认文案明确「不可删除」，没有删除按钮。
4. 在「已安装的插件」分组点 `删除`：确认对应 overlay 消失、`plugin.overlay.list` / `/api/plugin-overlays` 不再返回其 URL；重载后应用仍能启动（坏 overlay 场景可顺带复验恢复面板）。
5. 回归边界：通用设置、模型、Agent 预设、设备权限、关于各 tab 切换正常；workspace、悬浮窗、latest_reminder 不受影响；DevTools console 无未捕获 Promise / JS 异常。
6. 若 `plugin.panel.data` 桥不可用，状态行应显示「插件桥接未就绪，开关暂不可用」，卡片本身不应报错或消失。

## 5. 限制

- 没有构建/安装/adb 验证；Kotlin 仅静态核对。注入 JS 已用 `node --check` 对 `INJECT_BRIDGE_JS_A + INJECT_BRIDGE_JS_B` 拼接结果做语法校验（通过），但这不等于真机运行验证，仍需主 agent 统一构建。
- 内置插件（assets 与 29 项快照）的开关是本地持久化状态，**不会真正停止已经打进 VFS 镜像的插件**；这是当前 Android 运行时架构的限制，不是 UI 能绕过的。
- 两个新 bridge type 没有本机 HTTP RPC 镜像；如需脚本化验证请走 `DshAndroidBridge` 或现有 `plugin.overlay.*` / `plugin.disable` RPC。
- overlay 删除不可撤销，只能重新安装；面板文案已提示需重载验证。
- `_public/` 是 `android/` 的镜像副本，本次同步了相同改动，避免后续发布时漂移。
