# DeepSeek Harness Android (DSHA)

[English](README.md) · 简体中文

DSHA 是 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 的**完整、忠实的 Android 移植**——不是演示版，不是精简客户端。完整的 DSH 运行时（Cordis 插件树、真实会话、Agent 循环、工具调用）在设备上的 WebWorker 中原生运行。同时作为**以 Android 为一等公民的宿主**，它对接了平台的真实能力：shell、相机、麦克风、通知、无障碍、文件等。

![DSHA 在 Android 上运行](shots/1_home.png)

## 移植的完全性

- **真实 DSH 运行时，而非重写。** 应用启动随附的 DSH web 客户端（`0.2.2-rc.5`），WebWorker 从打包 VFS 镜像加载真实 Cordis profile——会话、事件日志、Agent 循环、技能、工作流、定时任务、上下文压缩、子 Agent、Python（Pyodide）均与桌面版一致。
- **完整的工具面。** 全部工具目录都在并适配到设备：`bash`、`web_search`、`skill`、`workflow`、`schedule`、`read_image`、`python_run`、`dev_run`、设备工具等。手机上不具备的能力以明确、诚实的错误降级——绝不伪造。
- **第三方插件可真正安装运行。** 应用内 **插件 → 添加插件** 接受任意 npm/GitHub DSH 插件。通用幂等适配管线（17+ 源码改写器）处理常见不兼容点（ESM/CJS、顶层 await、原生模块、`node:` 内建、webServer 路由、请求体、路径）。已用真实社区插件真机验证：`dsh-connect-workbuddy`、`dsh-pet`、`billion-context`、`dsh-cost-meter` 等。
- **为桌面插件提供 Windows 兼容面，但不误导 AI。** 读取 `process.platform`/`os`/`path` 的插件在其模块作用域内获得 Windows 面，使面向 Windows 的 GitHub 插件可加载。面向 AI 的工具目录、系统提示、preset 条件始终看到真实的 Android/Linux 平台——AI 绝不会被误导为拥有 PowerShell 或桌面会话。
- **天生容错。** 坏插件不会让应用变砖：启动失败时显示原生恢复面板，用户可就地停用问题插件恢复。

## 安卓生态兼容性

设备即宿主，因此 DSHA 与 Android 平台深度对接，而非在之上模拟一个桌面。

| 系统能力 | DSHA 的使用方式 |
|---|---|
| **无线 ADB / 无线调试** | 原生 SPAKE2 配对；系统允许时走提权 `shell`（uid 2000），否则如实回退 App UID。配对码经通知栏 RemoteInput 输入。 |
| **相机与麦克风** | 真实拍照与录音，作为设备工具暴露给 AI。 |
| **无障碍** | 屏幕描述/点击/输入，供 computer-use 类工具使用。 |
| **通知** | 带按钮与回复框的气泡通知；配对进度与结果在通知栏呈现。 |
| **SAF 文件工作区** | 应用内"添加工作区"弹出**系统原生文件选择器**，可切换多个真实目录，侧栏/顶栏显示所选目录名，文件工具在其内操作。 |
| **悬浮窗** | 仅在后台显示的悬浮 Logo，可展开为实时进度卡片并向当前会话发送消息。 |
| **权限** | 11 项设备能力集中状态面板与应用内设置入口；审批由应用内策略（仅工作区内修改 / 完全权限）控制。 |

![真机工具结果](shots/5_tools.png)

在 MIUI / Android 15 上，移植针对已知平台特性（安全键盘对密码框的干扰、后台启动限制、前台服务 subtype）做了定点适配，详见 `docs/`。在真机上，工具报告的是真实结果而非占位数据。

![设备权限](shots/3_permissions.png)

## 架构

```
Android WebView（随附 DSH web 客户端，0.2.2-rc.5）
   │  http://127.0.0.1:3080（仅回环）
   ▼
LocalDshHost  —  带 token 门禁的本机 HTTP/WebSocket 宿主，绑定 127.0.0.1:3080
   ├─ 静态资源 / VFS overlay 注册表 / 设备桥 / 事件流
   ▼
WebWorker 运行时  —  完整 Cordis 宿主：profile、会话、Agent 循环、工具、
   │                   插件、Python —— 真实 DSH 代码，而非重写
   ▼
Kotlin 设备层  —  DeviceShell / DeviceTypertBridge / DshHostEngine /
                  无障碍 / SAF / 悬浮窗 / 权限门禁
```

凭证（API Key）仅存于私有 `SharedPreferences`，绝不返回明文。

## 独属于安卓的实现

上游 DSH 是纯 JS/Cordis 项目。让它成为 Android 应用的全部代码都在这里，且没有上游对应物——它们把 Node 的进程/文件系统/网络/子进程模型映射到 Android 的 Activity、Service、SAF、无障碍、WebView 与无线 ADB，并用注入的 JS 补齐 WebView / MIUI 的浏览器差异。

| 层次 | 独属于安卓的代码（`app/src/main/java/...`） |
|---|---|
| **设备能力**（`bridge/`） | `CapabilityManager`（11 项权限）、`DshAccessibilityService`（屏幕描述/点击/输入）、`DshDeviceAdminReceiver`、`DshNotifier`（气泡通知 + 回复）、`DeviceCamera`/`MediaCapture`（真实拍照/录音）、`DirectoryPicker`（SAF 工作区）、`FloatWindowService`/`FloatTheme`（仅后台悬浮窗）、`KeepAliveService`、`WirelessPairActivity`/`WirelessPairReceiver`（通知栏 RemoteInput 配对） |
| **ADB 协议栈**（`host/adb/`） | `AdbProtocol`/`AdbMessage`/`AdbClient`/`AdbKey`/`AdbMdns`/`AdbPairingClient`——源自 Shizuku（Apache 2.0）的最小实现，含原生 SPAKE2 配对以取得提权 `shell`（uid 2000）。归属见 `ATTRIBUTION.txt`。 |
| **宿主与桥接**（`host/`） | `LocalDshHost`（带 token 门禁的回环 HTTP/WS 宿主）、`DeviceTypertBridge`（Typert RPC → 设备）、`DshHostEngine`（会话/Agent 循环/审批）、`JsBridgeHandlers`/`JsBridgeScript`（`JavascriptInterface`）、`JsRuntime`、`AndroidShellCommands`（把 `pm`/`am`/`wm`/`input`/`settings`/`content`/`dumpsys`/`getprop`/`logcat` 映射到 framework API） |
| **注入 JS**（`host/*Script.kt`） | 以 raw string 注入 WebView、绝不修改 DSH 源码：`CredentialInputScript`（MIUI 安全键盘规避）、`PluginFetchBridgeScript`（插件路由 → Worker tunnel、`<img>` blob 重写）、`UiLayoutFix`（CSS `anchor()` 兜底）、`LoadingUiScript`、`BrandingScript`、`PreviewBootstrapScript`/`PreviewAutoStartScript`、`PythonRuntimeScript`（Pyodide）、`AccountUiScript`/`PluginUiScript`/`PluginInstallScript`、`SettingsScrollFix`/`PerfFix` |
| **插件兼容**（`host/`） | `PluginAutoAdapter`（通用 17+ 幂等改写管线）、`PluginOverlayStore`、`PluginPatchGuard`、`PluginBootRecovery`——安装、自愈、从坏插件恢复。配合 Worker 中仅注入插件模块的 Windows 兼容面。 |

[桌宠配置](shots/4_pet_config.png) · [设备权限](shots/3_permissions.png)

## 关于第三方插件的实话

尽管做了上述适配，**大部分社区插件在 Android 上仍可能无法正常使用**。DSH 插件生态面向桌面 Node/Windows：许多插件依赖原生模块、真实子进程与 socket、桌面登录态或 Win32 API——这些是 WebView Worker 根本无法提供的。通用适配管线能消除常见阻碍，但无法凭空造出设备不具备的能力。插件部分可用时，DSHA 会如实指出哪项能力不可用，而不是伪造成功。

应对办法：

- **在设备上自己写插件。** DSHA 允许 AI 把插件写进工作区（在 `/dsh/workspace/plugins/<name>/` 下放 `package.json` + `client.js`/`lib/*.js`），再用 `plugin_install_local` 安装。为设备而写的插件原生使用设备工具，是最可靠的路径。
- **改用内建设备工具。** 桌面插件能做的大多数事——shell、网页搜索/抓取、文件、相机、通知、屏幕操作、Python——都已是内建的一等工具，无需插件。
- **接受诚实的降级。** 能加载但缺某项能力的插件会被标记为"降级可用"，而不是静默失败。
- **反馈插件。** 提交 issue 附上插件名与具体失败信息，需求量大的插件可优先做针对性适配。

## 构建

工具链：JDK 25、Android SDK 35、Gradle 9.5（离线）。

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='<repo>\android\.android-user-home'
cd <repo>\android
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
```

从上游重建 web/worker 产物（需要 Node/pnpm 与 `DSH_CLIENT_COMMIT_HASH`）：

```powershell
$env:DSH_CLIENT_COMMIT_HASH='d520262a'
pnpm run build:artifacts
powershell -NoProfile -ExecutionPolicy Bypass -File .\build-dsha.ps1 -Artifacts
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`。

## 大体积运行时资产

`app/src/main/assets/runtime.tar`（app-UID 回退通道使用的 CPython/Node 运行时）通过 **Git LFS** 存储。克隆后请安装 [Git LFS](https://git-lfs.com/) 并执行 `git lfs pull`；Release 中的 APK 已内置该资产。

## 安装

```bash
adb install -r app-debug.apk
```

授予所需权限、在应用内选择工作区目录，并在 **设置 → 模型** 填入 API Key。

## 设备本机编译 APK

DSHA 可**在设备本机编译 APK**——无需 PC 或远程构建机。AI 把 Java 源码写进工作区，通过 `bash` 工具执行 `sh /data/local/tmp/apkbuild/build.sh <源码目录> <输出.apk> <包名> <Activity> [标签]` 编译出已签名的可运行 APK（工具链由 App 经提权 shell 通道按需从 base.apk 解压部署）。这让 DSHA 成为自包含的移动开发环境，而不只是 DSH 运行时。安装是独立步骤，MIUI/HyperOS 上 `pm install` 可能需要用户在设备上确认。仅支持 Java 8（不支持 Kotlin、`R.*` 资源引用）。详见 `docs/APK_BUILD_TOOLCHAIN.md` 和 `docs/APK_BUILD_WIRING.md`。

## 仓库内容

- `app/src/main/java` — Kotlin 宿主、桥接、设备工具、通用插件适配器、恢复 UI
- `app/src/main/assets` — 内嵌 DSH web 客户端、WebWorker bundle、VFS 镜像
- `app/src/main/res` / `jniLibs` — 启动图标、样式、原生配对库
- `docs/` — 验证与设计报告
- `shots/` — 真机截图

## 许可证

- DeepSeek Harness：**MIT**，Copyright (c) 2026 DeepSeek — 见 `LICENSE`。
- ADB 协议栈源自 [Shizuku](https://github.com/RikkaApps/Shizuku)（**Apache 2.0**）— 见 `THIRD_PARTY_LICENSES.md`。
- 运行时安装的社区插件保留各自许可证，不在本仓库分发。

本项目为独立社区移植作品，与 DeepSeek 官方无关。
