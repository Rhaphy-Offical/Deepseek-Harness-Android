# DSH Android 移植缺陷修复报告（2026-12-15）

对应 `DSH_环境完整缺陷报告.md` 与「dsh-connect-workbuddy 无法保存」。

## 一、修复的严重移植缺陷

### 1. Overlay 插件经 home patch 挂载导致所有插件配置无法保存（WorkBuddy「无法保存」根因）

- **根因**：Android 用 VFS overlay 的 `home/cordis.patch.yml` 插入插件行，而 DSH 的
  `readProfilePatches()` 按 `bundles → profile → home → overlayPaths` 合成。`configEditor.edit()`
  把改动写进可编辑的 profile patch，但 home patch 在它之后执行 `insert`，把配置重置为 `{}`；
  守卫 `effective.config !== next` 直接抛
  `Configuration for "<id>" is overridden by a home patch or command-line overlay`，HTTP 500。
- **修复**：`deepseek-harness-master/.../packages/boot/app-boot/src/profile-context.ts` 与
  `lib/index.js` 把 home 层放到 profile 层之前：`bundles → home → profile → overlayPaths`。
  平台必需行仍由镜像 home patch 提供；用户/插件配置可覆盖 overlay 插入的条目。
- **真机验证**：设置 → WorkBuddy → 勾选账号池 → 保存：
  - 修复前：出现「保存失败：… is overridden by a home patch…」，隧道 `POST /plugins/dsh-connect-workbuddy/__save → HTTP 500`。
  - 修复后：无报错、按钮回到禁用态；设备上
    `files/preview-vfs-overlay/home/profiles/web/cordis.patch.yml` 持久化写入
    `- id: dsh-connect-workbuddy … config.regions.cn.pool.memberAccountIds`；
    重启应用后再次保存同样成功。

### 2. 全局导出 `LD_LIBRARY_PATH` 污染 `/system/bin/*`（F5 / F10 根因）

- **根因**：`NativeRuntime.shellEnvPrefix()` 与 `AppNativeRuntime.applyEnv()` 对所有 shell
  命令导出运行时 `lib` / `shimlib`，`curl`、`screencap` 等系统二进制加载运行时旧
  `libcrypto` / `libunwindstack`，报 `EVP_MD_CTX_create` / `Xzs_Construct`。
- **修复**：
  - `NativeRuntime.commandUsesRuntime()` + `runtimeLibraryEnv()`：只有命令确实调用
    `node/npm/npx/python/pip` 或 runtime 路径时才注入 `LD_LIBRARY_PATH/PYTHONHOME`。
  - `DeviceShell.execSingleShell()/appUidCommand()` 按该判定决定是否注入运行时环境；
    `probeIdentity` 的身份探测不再带运行时库路径。
  - privileged 运行时：真实 ELF 改名 `bin/*.real`，`bin/node|python3.14|python|python3|pip*|npm|npx`
    改为只在自己进程内导出库路径的 sh 包装器（安装脚本写文件执行，避免超过 ADB A_OPEN 单帧
    载荷；原单条命令超长会卡住 240s 并占住 `adbLock` 阻塞全部命令）。
  - 修复现有 `val d = '$'` 拼出的 `"$ C"` 证书软链错误。
- **真机验证**：`/system/bin/curl --version`（uid 2000 与 app-uid 两条通道）成功；
  `device_screen_capture` / `screencap` 成功产出 280–379 KB PNG。

### 3. app 私有目录 sh 脚本不可执行（修复过程中的回归与最终形态）

- Android W^X/SELinux 下 `untrusted_app` 不能执行 `filesDir` 上的 shell 脚本（实测
  `Permission denied`）。app-native 仍用指向 `nativeLibraryDir` 的符号链接；
  `AppNativeRuntime.applyEnv()` 只在运行时命令路径注入库目录，`RUNTIME_FORMAT` 升到
  `symlink-env-v3` 强制旧安装一次性重建。

## 二、逐项修复与验证

| 项 | 修复内容 | 真机验证 |
|---|---|---|
| F1 提权状态与超时 | `identityStatus` 改为报告最近一次**实际执行**的 backend/uid，新增 `measuredAtMs / lastExecBackend / lastExecUid / lastExecAtMs`；`AdbClient.shellCommand` 支持按命令超时设置读超时；`SocketTimeoutException` 返回 `COMMAND_TIMEOUT`，不重试、不降级 app-uid（不再误报 `PRIVILEGE_DEGRADED`） | `device_permission_status` 返回 `shellBackend=adb-wireless, shellUid=2000, measuredAtMs=…, lastExecBackend=adb-wireless`；`curl`/`err` 通道正常 |
| F2 pip/运行时 | 补齐 `pip3.14` 包装器；`device.runtime.exec` 的 `pip/pip3/pip3.14` 统一走 `python3.14 -m pip`；app-native 分支同样支持 `pip3.14`；统一包装器环境 | `device.runtime.exec("pip3.14 --version; python3 -V; node -v")` → pip 26.3 / Python 3.14.10 / v26.14.0，exit 0；`runtime.status execOk=true` |
| F3 glob 超时 | Worker `device-ripgrep.ts` 增加 8s 内部预算，超时提前结束并返回部分结果 + `partial` stderr 提示（grep/glob 均生效），不再撞宿主 30s 硬超时 | 已随 `build:preview` 打进 `worker-*.js`（未在模型工具链路复测） |
| F4 dev_test | `DevRuntime.test()` 沿信封 `value` 逐层查找 `results`（页面 `__DSH_RUN_CODE__` + MainActivity evaluator 多层包装）；`TEST_TAIL` 改为 await 完成后才取结果快照，异步用例不再丢失 | `dev.test` 3 用例：同步通过、异步通过、失败用例正确报 `expected 2 got 1`（passed=2 failed=1） |
| F5 截图 | 同 F10 环境隔离 | `device.screen.capture` 成功 |
| F6 path_resolve | `DeviceTypertBridge.pathResolve` 对相对路径按 workspace 根归一化；落在工作区内的绝对路径识别为 `workspace` 且 `visibleToFileTools=true` | `"_chem/配位化学.txt"` → `kind=workspace, visibleToFileTools=true` |
| F7 wrapper 抖动 | `runtimeFilesPresent()` 校验 `*.real + 入口 + pip3.14 + pip`；仅真实损坏（126/127 且涉及 runtime 或链接 runtime 库失败）才重装；正常命令自己的 `Permission denied` 不再触发 repair；`verifyElfMagic` 校验 `*.real` | 安装前旧格式触发一次迁移后，后续 `runtime.status/exec` 不再重写 |
| F8 client 半身 | 排查结论：真实页面 reload 后本地 overlay client **会加载**（`dsh-ui-selftest` 已执行并报错），失败原因是其注册了未声明的槽位 `conversation.composer.dock`，不是 boot graph 缺项；WorkBuddy/pet 客户端也正常渲染 | 当前页面 console 证据 |
| F9 our-free-model | 未自动启用：其 client 全局 patch fetch 导致 Worker boot 失败（既有结论），磁盘目录仍在，保持未注册；建议用户决定清理或待插件修复 | 报告如实保留 |
| F10 系统 curl | 同 F2/F5 环境隔离 | `curl 8.8.0-DEV` 正常 |
| F11 overlay 名称/版本 | `PluginAutoAdapter` 新 id 统一 `name@version`（作用域 `@` 保留、`/`→`_`）；`worker-market.ts` 与 `lib/index.js` 新增 `parseOverlayId`，兼容旧 `local-/auto-name-x.y.z` 并还原真实 name/version | 纯函数验证：`local-dsh-connect-workbuddy-5.38.13 → {dsh-connect-workbuddy, 5.38.13}`，`auto-dsh-pet-0.4.9 → {dsh-pet, 0.4.9}`；已重打 VFS |
| F12 office | 未改（libreoffice-kit 不在 Worker 宿主） | 遗留 |
| F13 bundle 状态 | 未改（missing / unsupported-platform 属清单语义） | 遗留 |
| F14 残留 | 未改（设备上旧暂存目录仍在；本次测试文件已清理） | 遗留 |

## 三、构建与产物

- 预览资产：`DSH_CLIENT_COMMIT_HASH=d520262a pnpm --filter @deepseek-ai/dsh-web-frontend run build:preview`
  → `worker-CKVXo7IZ.js` / `bootstrap-Btws4A3a.js` / `vfs-image.tar.gz.bin`，已同步到
  `android/app/src/main/assets/preview-app/preview/` 并更新 `preview.html`。
- APK：`android/app/build/outputs/apk/debug/app-debug.apk`，`assembleDebug` 成功；
  已 `adb install -r` 到设备 `20042969`（保留应用数据），并经由本机 token RPC / CDP 实测。
- 相关日志：`android/_tools/_build_preview_fix1.log`、`_build_preview_fix2.log`、
  `_build_fix_final.log`、`_build_fix_final2.log`、`_build_fix_final3.log`。

## 四、注意

- 真机验证时通过 `settings put global adb_wifi_enabled 1` 打开了无线调试（验证提权通道用）；
  当前设备无线调试处于开启状态。
- 复现用的临时测试文件已从 `/storage/emulated/0/mods` 删除。

---

## 五、第二轮全面检查补充修复（14:15–14:35）

| 问题 | 位置 | 修复与验证 |
|---|---|---|
| 交互终端 / 持久 shell 仍把运行时 `LD_LIBRARY_PATH` 注入 shell 进程，终端里 `curl`、`screencap` 等系统命令重新被旧库污染 | `AppNativeRuntime.kt`、`PersistentShell.kt`、`TerminalStreamService.kt` | `applyEnv(..., includeLibraryPath=false)` 只给 PATH；open 时向 shell stdin 注入 `node()/python3.14()/pip*()/npm()/npx()` 函数，每个函数用 `env LD_LIBRARY_PATH=...` 只包自身进程。真机 `/api/terminal.ws` 实测：`node -v`、`python3 -V`、`pip3.14 --version` 均成功，同时 `/system/bin/curl --version` 正常且 `LD_LIBRARY_PATH` 为空 `LD=[]`。 |
| `dev_run` / `dev_test` 的 `logs` 永远为空数组 | `DevRuntime.kt` | 沿信封 `value` 深层查找 `logs`（与 F4 results 同源的多层包装）。真机 `dev.run` 执行 `console.log("HELLO_LOG",1+1); return 7` → `logs=[{level:"log",text:"HELLO_LOG 2"}]`。 |
| `PersistentShell.send()` 等待结束标记时，会话关闭/进程退出不会唤醒等待者，一直阻塞到超时，且不报已关闭 | `PersistentShell.kt` | `Session.wake()` 在 reader 结束、`close()` 时 `signalAll`；send 循环检测 `closed` 立即返回明确关闭错误。 |
| `TerminalStreamService` 会话自然结束与 `close()` 会各触发一次 `onEnd`（重复回调） | `TerminalStreamService.kt` | 增加 `ended: AtomicBoolean` CAS，`finish()` 保证 `onEnd` 恰好一次。 |
| app-native 的 `bin` 只有 `pip`/`pip3`，bash 里 `pip3.14` 不可用 | `AppNativeRuntime.kt` | doEnsure 建 `pip3.14 -> libpip3.so` 别名，`RUNTIME_FORMAT=symlink-env-v4` 触发存量一次性迁移；真机已生成 `pip3.14` 软链。 |
| `device_path_resolve` 对越界相对路径仍返回 `visibleToDeviceShell=true` | `DeviceTypertBridge.kt` | 与 `visibleToFileTools` 同取 `inside`；`../etc/passwd` → `kind=outside-workspace, visibleToDeviceShell=false`。 |
| 运行时安装脚本残留在 staging；身份探测超时会误清 `wirelessPort`（丢弃仍存活的通道） | `NativeRuntime.kt`、`DeviceShell.kt` | 安装后 `finally` 删除 `install-runtime.sh`；`probeIdentity` 仅在非 TIMEOUT 的 app-uid 实测时清端口。 |
| 本地插件新 id 方案（F11）回归 | `PluginAutoAdapter.kt` | 真机临时安装 `dsh-audit-probe@1.2.3`：返回 `id=dsh-audit-probe@1.2.3`、overlay 目录/注册表一致；`plugin.overlay.remove` 后注册表无残留，临时目录已清理。 |

### 回归测试
- `vitest run packages/boot/app-boot/tests/profile.spec.ts user-patches.spec.ts packages/boot/plugin-market/tests/market.spec.ts`：
  `profile` + `market` 通过（137 passed）；`user-patches` 5 个失败均为模拟 Loader 缺 `FiberState.ACTIVE` 的既有测试环境问题（`vendor/loader/src/config/entry.ts:161`），与本次 home/profile 顺序调整无关。
- 最终 APK：`_build_audit_fix2.log` BUILD SUCCESSFUL，已覆盖安装到设备；页面 boot 正常（entries=84，无新增 ERROR，仅既有的 dsh-ui-selftest 无效槽位日志）。

---

## 六、路径问题专项检查与修复（14:40–14:55）

| # | 位置 | 问题 | 修复与验证 |
|---|---|---|---|
| 1 | `DeviceWorkspacePaths.kt` | `/dsh/workspace//x` 切出 `/x`（以 `/` 开头），`File(root,"/x")` 会跳到绝对路径 `/x`，导致双斜杠合法路径误判越界或读错文件 | 首段后 `trimStart('/')` 归一化；真机 `device.fs.stat("/dsh/workspace//_chem/配位化学.txt")` 成功，`device.path.resolve` 返回 `kind=workspace` |
| 2 | `PluginAutoAdapter.resolveWorkspacePluginDir` | `startsWith("/dsh/workspace")` 前缀误匹配 `/dsh/workspacefoo`，且不支持 `/dsh/<工作区别名>`（如 `/dsh/mods`） | 改用 `DeviceWorkspacePaths.workspaceRelative` 统一解析；与 Worker 别名映射一致 |
| 3 | `FileActions.resolvePath` | 按第一段剥除 `/dsh/` 导致 `/dsh/home/...` 被错误拼进工作区；且 `..` 可 canonical 穿越出工作区 | 改用统一别名解析 + `inside(root, ...)` canonical 校验；保留绝对路径行为，其余相对/VFS 路径必须仍在工作区内 |
| 4 | `LocalDshHost.readStaticAsset` | 静态资源路径未拒绝 `..` / 反斜杠 / NUL，存在路径段穿越风险 | 增加段校验；真机 `curl --path-as-is /../AndroidManifest.xml` → 204，正常资源 → 200 |
| 5 | `DeviceTypertBridge.fsList` | content://（SAF URI）工作区收到相对路径 `"."` 时误报 `PATH_OUTSIDE_WORKSPACE` | 将 `null` / `"."` / rootUri 均视为列根目录；子路径仍明确 `UNSUPPORTED` / 越界 |
| 6 | Worker `device-bridge.ts resolveDevicePath` | 先 `resolve()` 归一化再找别名根：`/dsh/mods/../x` 被规范成 `/dsh/x`（另一个别名根）而静默落到工作区根，未像 Kotlin 那样拒绝穿越；`suffix.includes('..')` 检查在归一化后成死代码 | 改用原始路径识别别名根，再用段栈归一化 suffix，越出工作区根即抛 `PATH_OUTSIDE_WORKSPACE`；单测验证 10 组路径（含 `/dsh/workspace//x/y`、`/dsh/workspace/sub/../file`、`/dsh/mods/../x`、`../x`、`/dsh/home/x`）全部符合预期 |
| 7 | Worker `device-fs.ts DeviceFileHandle.read` | 设备读已从 `position` 起返回，代码又按 `position` 二次切片，非 dirty 句柄带 position 读取恒为 0/错位 | 仅在 dirty 内存缓冲时按 position 切片；设备区间读从 0 开始 |
| 8 | Worker `device-fs.ts deviceOpen` | `r+` 缺文件被当成可创建；`w+` 未截断已有文件 | 按 Node 语义：仅 `w*`/`a*` 创建；`w*`（含 `w+`）截断 |
| 9 | Worker `device-fs.ts deviceTruncate` | 截断到更大长度时未按 ftruncate 语义补零 | 超过原长度时零填充到目标长度 |
| 10 | `DshHostEngine.resolvePath` | 经典宿主工具把 `/dsh/...` 当不存在的设备绝对路径，与设备桥口径不一致 | 同样先走 `DeviceWorkspacePaths.workspaceRelative` 归一化；NUL 输入回落到工作区根（无害失败） |

- 构建：`build:preview` 重新产出 `bootstrap-BnLroJvl.js` / `worker-BWd6f5Xx.js` / `vfs-image.tar.gz.bin`，已同步 assets；`_build_pathfix2.log` BUILD SUCCESSFUL，已覆盖安装真机；页面 boot 正常（entries=84）。
