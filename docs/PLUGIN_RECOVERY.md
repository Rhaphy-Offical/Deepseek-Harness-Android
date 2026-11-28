# DSHA 插件加载失败恢复机制

## 背景

Worker boot 时若某个 overlay 的 client bundle 加载失败（HTTP 401 / import error），
`connectWorkerHost` 抛错 → `bootReadyGate.reject` → 页面停在 `HARNESS / Failed to load plugins`。
此时 Worker、DSH 客户端 UI 都不可用，原实现没有任何可操作入口，只能重装 App。

本方案把恢复能力放在**宿主进程（WebView Java 层 / 本机回环 RPC）**，完全不依赖
Worker 与客户端 bundle。只改动宿主侧 Kotlin / 注入 JS，未改动 webworker-runtime。

## 机制

1. **失败捕获**
   - `MainActivity.INJECT_BRIDGE_JS` 在注入阶段给 `window.__DSH_BOOT_READY__.promise`
     挂 `then(success, failure)`。失败分支把错误消息写入 `window.__DSH_BOOT_ERROR__`，
     调用 `boot.failed` RPC，然后展示原生恢复层。
   - 成功分支调用 `boot.ok`，重置连续失败计数，并展示最近被恢复机制停用、且当前
     确实仍未重新安装的插件清单（去重后只保留最新一条）。
   - WebView 不支持 `Promise.withResolvers` 时门闩对象稍后才创建，注入脚本会定时轮询
     最多 10 秒挂接，避免漏掉失败事件。

2. **坏插件定位**（`PluginBootRecovery.kt`）
   - 从错误文本里的 `name=` / `id=` / `plugins/??<pkg>/client.js` 提取标记，URL 解码后
     与被安装 overlay 的 id/name 做精确匹配 → `confidence=explicit`；
     部分匹配 → `confidence=likely`；
     都没有 → 按 `installedAt` 取最近安装的一个放入尝试列表首位 → `confidence=inferred`。
   - **不把推断冒充定位**：`confidence` 与 `hint` 随 `boot.failed` / `plugin.recovery.status`
     返回；产品 UI 只显示列表和「可疑」标记，不显示技术分析文字。
   - 诊断入口：`GET /api/plugin-overlays?diagnose=<错误文本>` 返回原 URL 数组外加
     `suspects` / `confidence` / `hint`；默认响应仍是 URL 字符串数组，`preview.ts` 契约不变。

3. **恢复入口**
   - **原生恢复 UI**：boot 失败时自动出现全屏层，列出所有已安装插件 id + `停用` 按钮；
     另有 `自动恢复`、`停用全部`、`重新加载`、`收起`（收起后留一个小入口可再次打开）。
     点击停用后调用 `plugin.disable`，成功后自动 reload。
   - **页面 JS 接口**：`window.__DSH_PLUGIN_RECOVER__` 的 `show/list/disable/recover/status/reload`。
   - **原生桥 RPC**：`plugin.disable`、`plugin.recover`、`plugin.recovery.status`、
     `plugin.overlay.list/remove`，以及 `boot.failed` / `boot.ok`。
   - **本机 HTTP RPC（带 token）**：`POST /api/plugin.disable`、`/api/plugin.recover`、
     `/api/plugin.recovery.status`、`/api/boot.failed`、`/api/boot.ok`。
     全部不在 `PUBLIC_RPCS` 中，无 token 返回 401（真机已验证）。
   - JS 侧优先走 `DshAndroidBridge`，桥不可用时回退同源带 token HTTP RPC。

4. **有界自动降级 + 如实告知**
   - `自动恢复` 按钮按「可疑插件 → 最近安装」顺序逐个停用，每次停用后重载一次，
     上限 3 次（计数存 `sessionStorage`，启动成功后清除）。
   - 每次停用都写入 `dsh_plugin_recovery disabled.log`（id/name/at/reason/source），
     恢复成功后 `boot.ok` 返回仍停用且未重装的记录，页面顶部提示「已停用：…，已恢复」。
     不会静默丢插件；日志通过 `plugin.recovery.status` 可查。

5. **产品 UI 文案（已按补充要求精简）**
   - 面板：`插件加载失败` / `可停用问题插件后恢复。` / 插件列表 / `停用`
   - 按钮：`自动恢复`、`停用全部`、`重新加载`、`收起`
   - 停用中：`正在停用…`；停用成功：`已停用，正在恢复`；恢复后提示：`已停用：X，已恢复`
   - 技术原因、能力边界、免责声明均不进入 UI，只在本报告记录。

## 改动文件

- 新增 `app/src/main/java/ai/deepseek/dsh/android/host/PluginBootRecovery.kt`
- `PluginOverlayStore.kt`：新增 `clear()`（供「停用全部」使用）
- `LocalDshHost.kt`：接入恢复中心、恢复 RPC、`/api/plugin-overlays?diagnose=`
- `DesktopBridge.kt`：`boot.failed` / `boot.ok` 改为走恢复中心；新增 disable/recover/status RPC；事件投递
- `MainActivity.kt`：注入 boot 失败恢复层与文案；`INJECT_BRIDGE_JS` 拆两段运行时拼接
  （单个 const 超过 JVM 64KB UTF-8 常量上限，编译期会报 `UTF8 string too large`）

## 构建

```
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='D:/dsh plus/android/.android-user-home'
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

最终构建：`BUILD SUCCESSFUL in 58s`，`adb install -r` 成功。

## 真机验证

设备：`20042969`（xun / 23073RPBFC），CDP 端口 9222 经 `adb forward` 到
`localabstract:webview_devtools_remote_<pid>`；设备期间多次掉线，重连后重新 forward 继续验证。

### 1. 复现失败 + 恢复入口出现

用 `run-as` 在 `files/plugin-overlays/` 增加一个损坏的 overlay `broken-test-plugin`
（复制正常插件目录，把 `overlay.tar.gz` 写成非 gzip 字节，注册表新增条目），
保留原有正常插件 `local-dsh-connect-workbuddy-5.34.0`，然后 `location.reload()`。

CDP 探针结果：

```json
{
  "body": "HARNESS\nFailed to load plugins\nweb-preview tunnel: boot payload failed with HTTP 503: TypeError: Failed to fetch\n插件加载失败\n可停用问题插件后恢复。\n…\ndsh-connect-workbuddy\nlocal-dsh-connect-workbuddy-5.34.0\n停用\nbroken-test-plugin [可疑]\nbroken-test-plugin\n停用\n自动恢复 停用全部 重新加载 收起",
  "bootError": "web-preview tunnel: boot payload failed with HTTP 503: TypeError: Failed to fetch",
  "recoveryLayer": true,
  "recoveryPanel": true,
  "buttons": ["停用", "停用", "自动恢复", "停用全部", "重新加载", "收起"],
  "boot": false
}
```

`plugin.recovery.status` 当时返回 `suspects:["broken-test-plugin"]`、`confidence:"inferred"`
（未把推断冒充定位）。

### 2. 通过恢复 UI 停用坏插件并恢复

端到端脚本 `_tools/_verify_recovery.mjs` 点击坏插件行的 `停用` 按钮，等待启动门闩 resolve：

```json
{
  "failure": { "title": "插件加载失败可停用问题插件后恢复。", "rows": ["...停用|停用", "..."] },
  "clicked": "clicked",
  "success": {
    "entries": 77,
    "failed": false,
    "notice": true,
    "noticeText": "×已停用：broken-test-plugin，已恢复",
    "panel": false
  }
}
```

随后 `state_probe.js`（等待 UI 完全挂载）：

```json
{ "textboxes": 2, "failedPlugins": false, "boot": true, "entries": 77,
  "overlays": ["http://127.0.0.1:3080/api/plugin-overlay?name=local-dsh-connect-workbuddy-5.34.0"] }
```

坏插件已移除，WorkBuddy 插件仍在，应用正常启动（textboxes ≥ 1）。

### 3. 自动恢复与日志

点击 `自动恢复` 后同样恢复了应用；`plugin.recovery.status` 的 `disabled` 日志新增：

```json
{ "id": "broken-test-plugin", "reason": "自动恢复第 1 次（最多 3 次）", "source": "rpc" }
```

连续失败计数在启动成功后回到 0（`failureCount: 0`）。恢复提示只列当前确实停用、
且未重新安装的插件（WorkBuddy 已重新安装，不会误报为已停用）。

### 4. RPC 门禁

- 页面内 `fetch('/api/plugin.recovery.status', {headers:{'X-Dsh-Local-Token': token}})` → `200 application/json`
- 设备 shell 不带 token 的同一 POST → `HTTP/1.1 401 Unauthorized`

## 验证辅助脚本（均在 `_tools/`）

- `_probe_recovery.js`：恢复面板/按钮/启动状态探针
- `_probe_recovery_status.js`：恢复中心状态（可疑 id、日志）
- `_click_broken_disable.js`：点击坏插件的 `停用`
- `_click_auto_recover.js`：点击 `自动恢复`
- `_verify_recovery.mjs` + `_verify_recovery_retry.ps1`：一次完整失败→点击停用→恢复的端到端验证
- `_cdp_retry.ps1`：设备掉线后重连并重建 CDP forward 的辅助脚本
- `state_probe.js`：既有应用状态探针（textboxes / failedPlugins / overlays）
