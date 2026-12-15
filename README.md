# DeepSeek Harness Android (DSHA)

[简体中文](README_zh.md) · English

DSHA is a **complete, faithful port** of [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) to Android — not a demo, not a stripped-down client. The full DSH runtime (Cordis plugin tree, real sessions, agent loop, tool calling) runs natively on the device inside a WebWorker. Because it is built as an **Android-first host**, it also speaks the platform's real capabilities: shell, camera, microphone, notifications, accessibility, files, and more.

![DSHA on Android](shots/1_home.png)

## Why this port is complete

- **The real DSH runtime, not a reimplementation.** The app boots the shipped DSH web client (`0.2.2-rc.5`) and a WebWorker that loads a real Cordis profile from a packed VFS image — sessions, event logs, agent loop, skills, workflow, schedule, compaction, subagents and Python (Pyodide) all run as in the desktop product.
- **A complete tool surface.** The full tool catalog is present and adapted to the device: `bash`, `web_search`, `skill`, `workflow`, `schedule`, `read_image`, `python_run`, `dev_run`, device tools and more. Capabilities that cannot exist on a phone are degraded with clear, honest errors — never faked.
- **Third-party plugins really install and run.** The in-app **Plugins → Add plugin** accepts any npm/GitHub DSH plugin. A universal, idempotent adapter pipeline (17+ source rewrites) handles the common incompatibilities (ESM/CJS, top-level await, native imports, `node:` builtins, webServer routes, request bodies, path handling). Verified with real community plugins including `dsh-connect-workbuddy`, `dsh-pet`, `billion-context`, `dsh-cost-meter` and more.
- **A Windows compatibility face for desktop plugins, without confusing the AI.** Plugins that read `process.platform`/`os`/`path` get a Windows face injected into their own module scope, so Windows-oriented GitHub plugins load. The AI-facing tool catalog, system prompt and preset conditions always see the real Android/Linux platform — the AI is never misled into thinking it has PowerShell or a desktop session.
- **Resilient by design.** A broken plugin cannot brick the app: boot failures surface a native recovery panel that lets the user disable the offending plugin and recover in place.

## Android ecosystem compatibility

The device is the host, so DSHA integrates with the Android platform rather than emulating a desktop around it.

| Android capability | How DSHA uses it |
|---|---|
| **Wireless ADB / debugging** | SPAKE2 native pairing; privileged `shell` (uid 2000) where the system allows it, with an honest App-UID fallback. Pairing codes are entered via a notification RemoteInput. |
| **Camera & microphone** | Real photo capture and audio recording exposed as device tools to the AI. |
| **Accessibility** | Screen describe / click / input, used by computer-use style tools. |
| **Notifications** | Bubble notifications with actions and reply input; pairing progress and results are delivered in the notification shade. |
| **SAF file workspace** | The in-app "Add workspace" opens the **native system file picker**; selected real folders are registered as multiple persistent SAF grants, and the sidebar top bar shows the chosen folder name. File tools operate on it with path containment. / 应用内"添加工作区"弹出**系统原生文件选择器**，可切换多个真实目录，侧栏/顶栏显示所选目录名，文件工具在其内操作。 |
| **Floating window** | A background-only floating logo that expands into a live progress card and can send messages back to the running session. |
| **Permissions** | 11 device capabilities with a single status panel and in-app entry points to system settings; approvals are gated by the in-app policy (workspace-only / full access). |

![Tool results on device](shots/5_tools.png)

On MIUI / Android 15 the port handles known platform quirks (secure-keyboard interference with password fields, background-start restrictions, foreground-service subtypes) with targeted adaptations documented in `docs/`. On a real device, tools report their genuine results rather than placeholders.

![Device permissions](shots/3_permissions.png)

## Architecture

```
Android WebView (shipped DSH web client, 0.2.2-rc.5)
   │  http://127.0.0.1:3080  (loopback only)
   ▼
LocalDshHost  —  token-gated local HTTP/WebSocket host on 127.0.0.1:3080
   ├─ static assets / VFS overlay registry / device bridges / event streams
   ▼
WebWorker runtime  —  full Cordis host: profile, sessions, agent loop, tools,
   │                   plugins, Python — real DSH code, not a reimplementation
   ▼
Kotlin device layer  —  DeviceShell / DeviceTypertBridge / DshHostEngine /
                        Accessibility / SAF / floating window / permission gate
```

Credentials (API key) live only in private `SharedPreferences` and are never returned in plaintext.

## Android-specific implementation

Upstream DSH is a pure JS/Cordis project. Everything that makes it an Android app lives here and has no upstream counterpart — it maps Node's process/filesystem/network/child-process model onto Android's Activity, Service, SAF, accessibility, WebView and wireless ADB, and uses injected JS to bridge WebView/MIUI browser differences.

| Layer | Android-specific code (`app/src/main/java/...`) |
|---|---|
| **Device capabilities** (`bridge/`) | `CapabilityManager` (11 permissions), `DshAccessibilityService` (screen describe/click/input), `DshDeviceAdminReceiver`, `DshNotifier` (bubble notifications + reply), `DeviceCamera`/`MediaCapture` (real photo/audio), `DirectoryPicker` (SAF workspace), `FloatWindowService`/`FloatTheme` (background-only floating window), `KeepAliveService`, `WirelessPairActivity`/`WirelessPairReceiver` (notification RemoteInput pairing) |
| **ADB stack** (`host/adb/`) | `AdbProtocol`/`AdbMessage`/`AdbClient`/`AdbKey`/`AdbMdns`/`AdbPairingClient` — a minimal Shizuku-derived (Apache 2.0) implementation with native SPAKE2 pairing for privileged `shell` (uid 2000). Attribution in `ATTRIBUTION.txt`. |
| **Host & bridges** (`host/`) | `LocalDshHost` (loopback HTTP/WS host with token gate), `DeviceTypertBridge` (Typert RPC → device), `DshHostEngine` (sessions/agent loop/approval), `JsBridgeHandlers`/`JsBridgeScript` (`JavascriptInterface`), `JsRuntime`, `AndroidShellCommands` (`pm`/`am`/`wm`/`input`/`settings`/`content`/`dumpsys`/`getprop`/`logcat` mapped to framework APIs) |
| **Injected JS** (`host/*Script.kt`) | Raw-string scripts injected into the WebView, never touching DSH source: `CredentialInputScript` (MIUI secure-keyboard workaround), `PluginFetchBridgeScript` (plugin routes → Worker tunnel, blob `<img>` rewrite), `UiLayoutFix` (CSS `anchor()` fallback), `LoadingUiScript`, `BrandingScript`, `PreviewBootstrapScript`/`PreviewAutoStartScript`, `PythonRuntimeScript` (Pyodide), `AccountUiScript`/`PluginUiScript`/`PluginInstallScript`, `SettingsScrollFix`/`PerfFix` |
| **Plugin compatibility** (`host/`) | `PluginAutoAdapter` (universal 17+ idempotent rewrite pipeline), `PluginOverlayStore`, `PluginPatchGuard`, `PluginBootRecovery` — install, self-heal, and recover from broken community plugins. Paired with the Worker's per-plugin Windows face, injected only into plugin modules. |

[Plugin config screen](shots/4_pet_config.png) · [Device permissions](shots/3_permissions.png)

## A note on third-party plugins

Despite the compatibility work above, **most community plugins will still not run correctly on Android**. The DSH plugin ecosystem targets desktop Node/Windows: many plugins rely on native modules, real child processes and sockets, desktop sign-in state, or Win32 APIs that a WebView Worker simply cannot provide. The universal adapter removes the common blockers, but it cannot manufacture capabilities the device does not have. Where a plugin partially works, DSHA reports exactly which capability is unavailable rather than faking success.

What you can do:

- **Author plugins on the device.** DSHA lets the AI write a plugin into the workspace (`package.json` + `client.js`/`lib/*.js` under `/dsh/workspace/plugins/<name>/`) and install it with `plugin_install_local`. A plugin written for the device uses the device tools natively and is by far the most reliable path.
- **Use the built-in device tools instead.** Most things a desktop plugin does — shell, web search/fetch, files, camera, notifications, screen operations, Python — are already first-class tools. No plugin needed.
- **Accept honest degradation.** A plugin that loads but loses one capability is reported as degraded, not as a silent failure.
- **Report the plugin.** Open an issue with the plugin name and the exact failure; high-demand plugins can be prioritized for a targeted adapter.

## Build

Toolchain: JDK 25, Android SDK 35, Gradle 9.5 (offline).

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='<repo>\android\.android-user-home'
cd <repo>\android
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
```

To rebuild the web/worker artifacts from upstream (Node/pnpm + `DSH_CLIENT_COMMIT_HASH`):

```powershell
$env:DSH_CLIENT_COMMIT_HASH='d520262a'
pnpm run build:artifacts
powershell -NoProfile -ExecutionPolicy Bypass -File .\build-dsha.ps1 -Artifacts
```

Output: `android/app/build/outputs/apk/debug/app-debug.apk`.

## On-device APK compilation

DSHA can **compile APKs on the device itself** — no PC, no remote builder. The AI writes Java sources into the workspace and builds a signed, runnable APK with the on-device toolchain (aapt2 from Termux plus ECJ/D8/apksigner, ~33 MB), invoked through the `bash` tool as `sh /data/local/tmp/apkbuild/build.sh <src_dir> <out.apk> <package> <activity> [label]` (deployed on demand from the app's base.apk via the privileged shell channel). This makes DSHA a self-contained mobile development environment, not just a DSH runtime. Installing the APK is a separate step; on MIUI/HyperOS `pm install` may require on-device user confirmation. Java 8 only (no Kotlin, no `R.*` resources). See `docs/APK_BUILD_TOOLCHAIN.md` and `docs/APK_BUILD_WIRING.md`.

中文：DSHA 可**在设备本机编译 APK**——无需 PC 或远程构建机。AI 把 Java 源码写进工作区，通过 `bash` 工具执行 `sh /data/local/tmp/apkbuild/build.sh <源码目录> <输出.apk> <包名> <Activity> [标签]` 编译出已签名的可运行 APK（工具链由 App 经提权 shell 通道按需从 base.apk 解压部署）。这让 DSHA 成为自包含的移动开发环境，而不只是 DSH 运行时。安装是独立步骤，MIUI/HyperOS 上 `pm install` 可能需要用户在设备上确认。仅支持 Java 8（不支持 Kotlin、`R.*` 资源引用）。详见 `docs/APK_BUILD_TOOLCHAIN.md` 和 `docs/APK_BUILD_WIRING.md`。

## Large runtime asset

`app/src/main/assets/runtime.tar` (CPython/Node runtime for the app-UID fallback) is stored with **Git LFS**. Install [Git LFS](https://git-lfs.com/) and run `git lfs pull` after cloning; the Release APK already bundles this asset.

## Install

```bash
adb install -r app-debug.apk
```

Grant the requested permissions, pick a workspace folder in-app, and enter your API key under **Settings → Model**.

## Repository contents

- `app/src/main/java` — Kotlin host, bridges, device tools, universal plugin adapter, recovery UI
- `app/src/main/assets` — bundled DSH web client, WebWorker bundle, VFS image
- `app/src/main/res` / `jniLibs` — launcher icon, styles, native pairing libs
- `docs/` — verification and design reports
- `shots/` — device screenshots

## Licenses

- DeepSeek Harness: **MIT**, Copyright (c) 2026 DeepSeek — see `LICENSE`.
- ADB protocol stack derived from [Shizuku](https://github.com/RikkaApps/Shizuku) (**Apache 2.0**) — see `THIRD_PARTY_LICENSES.md`.
- Community plugins installed at runtime keep their own licenses and are not redistributed here.

This is an independent community port and is not affiliated with DeepSeek.
