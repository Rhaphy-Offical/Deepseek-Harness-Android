# latest_reminder（用户元信息标记）实现报告

> 范围：仅源码改动 + 静态检查。未构建、未 adb install、未真机测试。
> 构建与端侧验证留给主 agent 统一执行（另一 agent 正在改悬浮窗）。

## 1. 功能与开关

DeepSeek `latest_reminder` 以消息形式传递：

```json
{"role":"latest_reminder","content":"2026-11-09,星期一,新加坡,App,中文"}
```

- 格式：`date,weekday,location,platform,language`
- `date`：本地时区当天 `YYYY-MM-DD`
- `weekday`：按应用 locale 书写（中文 / English / 日本語 …）
- `location`：留空（DSHA 不申请定位权限，可为空是官方允许的）
- `platform`：固定 `App`
- `language`：用语言自身书写，至少覆盖 `中文` / `English`，另含 `中文繁體` / `中文香港` / `日本語` / `한국어` / `Français` / `Deutsch` / `Español` / `Português` / `Русский` 等；未收录回退 `English`

**默认关闭**（可选项）。开关位置：

- SharedPreferences 文件 `dsh_android`，键 `latest_reminder_enabled`，默认 `false`
- UI：设置 → **设备权限** 面板底部新增一行「发送用户元信息（日期/地区/平台/语言）」复选框

## 2. 改动文件

### Android（Kotlin）

| 文件 | 改动 |
| --- | --- |
| `app/src/main/java/ai/deepseek/dsh/android/host/LatestReminderPrefs.kt` | **新增**。统一持有开关状态（`isEnabled` / `setEnabled`）与内容格式化（`content`）；语言映射 `languageName`。读取 `locale.changed` 写入的偏好，未设置时回退 `Locale.getDefault()`。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/LatestReminderUiScript.kt` | **新增**。独立 UI 注入脚本：`MutationObserver` 等待 `[data-dsh-permissions-panel]`，把开关行追加为 `[data-dsh-perm-list]` 的**兄弟节点**（权限面板刷新会 `innerHTML=''` 清空列表，放列表内会被反复清掉）。经 `window.__DSH_POST__('latestReminder.get' / 'latestReminder.set')` 读写，带幂等标记与写入失败回滚。**未改 MainActivity.kt / INJECT_BRIDGE_JS 主体**。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/InjectedScripts.kt` | 把 `LatestReminderUiScript.SCRIPT` 拼进 `ALL`（位于 `SettingsScrollFix` 之后、`PythonRuntimeScript` 之前），并更新文档注释。 |
| `app/src/main/java/ai/deepseek/dsh/android/bridge/DesktopBridge.kt` | `postMessage` 的 `when(type)` 新增 `latestReminder.get` / `latestReminder.set` 两个分支，未改其它分支。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt` | 新增 `syncLatestReminderSetting(enabled)` 转发到引擎。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt` | ① 新增 `syncLatestReminderSetting()`：把开关写入 `llm-deepseek` settings 命名空间并推进 revision；② `sessionPrompt` 与 `appendEvent("user/message", …)` 在新建 user 事件上调用 `attachLatestReminder()`，持久化本轮元信息；③ `buildMessages()` 遇到带 `latestReminder` 的 user 事件时，先输出 `role=latest_reminder` 消息再输出 user 消息。 |

### 上游 Worker（`D:\dsh plus\deepseek-harness-master\deepseek-harness-master`）

| 文件 | 改动 |
| --- | --- |
| `packages/llm/llm-deepseek/src/latest-reminder.ts` | **新增**。`latestReminderContent()` 生成字符串（Worker `navigator.language` → locale）；`withLatestReminder()` 只在**最新一条真实 user 消息**前插入 `latest_reminder`，跳过 tool_result 消息，历史消息逐字不变。 |
| `packages/llm/llm-deepseek/src/serialize.ts` | Messages 序列化末尾按 `connection.latestReminderEnabled` 决定是否插入元信息消息。 |
| `packages/llm/llm-deepseek/src/wire-types.ts` | 新增 `WireLatestReminder` / `WireRequestBodyMessage`；`WireRequest.messages` 使用新联合类型（原 `WireMessage[]` 保持不变，避免影响序列化循环的类型收窄）。 |
| `packages/llm/llm-deepseek/src/types.ts` | `DeepSeekConnectionOptions` 新增 `latestReminderEnabled: boolean`。 |
| `packages/llm/llm-deepseek/src/config.ts` | `Config` / `deepSeekConfigFields` 新增易变布尔字段 `latestReminderEnabled`（默认 `false`），`resolveAdapterOptions` 透传。 |
| `packages/llm/llm-deepseek/src/adapter.ts` | `betas` 探测处对 `latest_reminder` 的字符串 content 做判别收窄（否则 tsc 报错）。这是类型联 widening 的必要配套改动。 |

## 3. 开关如何传到两条栈

- **经典宿主（Kotlin）**：`DshHostEngine.callLlm()` → `buildMessages()` 直接读 SharedPreferences（通过事件上持久化的值）。开关关闭时完全不注入。
- **预览 Worker（VFS）**：采用**既有 DSH settings / volatile config 通道**，最小改动方案：
  - `latestReminder.set` 写 SharedPreferences 后，同时把 `latestReminderEnabled` 写入 `settings` 的 `llm-deepseek` 命名空间（`DshHostEngine.syncLatestReminderSetting()`）；
  - `llm-deepseek` 插件的 `Config` 新增同名易变字段（默认 `false`），经 `plainOptions → resolveAdapterOptions → DeepSeekConnectionOptions.latestReminderEnabled → serialize()` 生效；
  - 该字段随 DSH 原生 settings 一起同步，与 `baseURL` / `thinking` 等既有字段同一条路径，无需新增 RPC 或 worker 启动参数。

**为什么只插最新一轮**：Worker 的请求消息由会话历史重建，Message 类型没有时间戳；给每条历史 user 消息都按“当天”生成会让内容随日期变化、破坏缓存且改写历史。因此 Worker 只在最新一条真实 user 消息前插入一条，历史消息保持逐字不变（官方说明“不回传历史最新提醒也可以，只是降低缓存命中”）。经典宿主则把内容持久化进事件，历史轮次保持原样、缓存友好。

**工具调用安全**：两条栈都只在 `user` 消息前插入，绝不插在 `assistant(tool_calls)` 与 `tool(结果)` 之间；Worker 侧还显式跳过只含 tool_result 的 user 消息。

## 4. 静态检查（已执行）

- `pnpm exec tsc -p packages/llm/llm-deepseek/tsconfig.json --noEmit` → 通过
- `pnpm exec tsc -p packages/llm/llm-deepseek-api-key/tsconfig.json --noEmit` → 通过
- `pnpm exec tsc -p packages/llm/llm-deepseek-account/tsconfig.json --noEmit` → 通过
- `pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit` → 通过
- Kotlin：逐文件人工语法/引用审阅（未运行 Gradle 编译，遵守“不构建”约束）。已确认 `context`、`goldenNamespace`、`settingRevisions`、`llmRegistry.configureProvider`、`LlmProviderRegistry.NS_DEEPSEEK` 等引用在宿主类中存在。
- 备注：仓库级 `tsc -p tsconfig.host.json --noEmit` 在本机因 Node 堆上限 OOM 失败（与本改动无关）；包级检查均通过。

## 5. 留给主 agent 的验证步骤

1. 跑 `build-dsha.ps1` 重建 assets（Worker 侧改动需进入 VFS 镜像），再正常构建 APK。
2. adb install 后打开 App → 设置 → 设备权限，确认底部出现「发送用户元信息（日期/地区/平台/语言）」开关，默认**关闭**。
3. 关闭状态发一条消息：抓 `callLlm()` 请求体，确认 messages 中**没有** `role=latest_reminder`。
4. 打开开关后再发消息：
   - 经典宿主：确认 user 消息前紧跟 `{"role":"latest_reminder","content":"YYYY-MM-DD,星期X,,App,中文"}`，日期/星期与设备当天一致；
   - 确认 `assistant.tool_calls` → `tool` 结果配对未被打断；
   - 多轮对话：历史轮次的 latest_reminder 内容保持不变，只有新一轮新增。
5. 预览 Worker 模式：确认 `/anthropic/v1/messages` 请求体在最新 user 消息前含 `latest_reminder`（content 为字符串）；Responses API 路径不走该包，不受影响。
6. 切到英文系统 locale（或 `locale.changed` 写 en-US）：确认 weekday=Monday、language=English。
7. 回归：设置面板其它权限行、悬浮窗、审批门禁、插件管线无变化。

## 6. 限制与已知取舍

- **Worker 生效时机**：开关写入的是宿主侧 settings 值；若 Worker 已运行且未重新读取该命名空间，可能需要重启 preview Worker / 重新进入页面后才在 Worker 请求中生效。经典宿主立即生效。
- **location 恒为空**：未申请定位权限；官方允许为空，因此不引入权限申请与隐私风险。若后续要填地区，需在 UI 增加输入并走同一格式。
- **语言取值**：按 locale 做静态映射，未收录语言回退 `English`；未使用服务端返回的完整官方语言枚举（当前规格只要求至少覆盖 `中文` / `English`）。
- **Responses API 不支持**：本实现只注入 Chat Completions（经典宿主）与 Anthropic Messages（Worker）两条路径，符合官方限制。
- **未加自动化测试**：本次按“只改源码 + 静态检查”交付；建议后续为 `latestReminderContent()` / `withLatestReminder()` 与 Kotlin `buildMessages()` 增加单测（上游 AGENTS.md 对 model-visible 改动有测试要求）。
- **未触碰**：`FloatWindowService.kt`、`res/layout/float_window.xml`、`INJECT_BRIDGE_JS` 主体、`WorkspaceUiSyncScript` / `DirectoryPicker` / `DirectoryPickerEarlyScript`。
