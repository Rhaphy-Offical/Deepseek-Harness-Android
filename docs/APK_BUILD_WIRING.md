# DSHA「设备上编译 APK」接入报告

日期：2026-11-29。范围：把已打包在 assets 的 APK 工具链真正接入 AI 可调用路径，并做真机验证。

---

## 0. 结论

**可行且已接入。** 工具链在真机上完整跑通（Java → class → dex → 二进制 manifest → 组装 → v2/v3 签名，`apksigner verify` 通过）。AI 现在通过既有的 `bash` / `device.shell.exec` 工具即可调用，不需要新增 device tool、不需要新 JVM、不改 bundle 运行时。

实现方式为方案 A 的变体：**应用自身无权限写 `/data/local/tmp`，因此由已建立的 uid 2000 无线 ADB 通道，从本应用已安装的 `base.apk` 中解出 `assets/apkbuild` 到 `/data/local/tmp/apkbuild`**。不重复打包资产、不改权限/审批语义。

---

## 1. 运行时可用性验证（决定是否继续做）

设备：`20042969`，`sh` 后端 uid 2000（`adb-wireless`），Android 15。

- assets 全量 push 到 `/data/local/tmp/apkbuild-v2/` 后，写入最小 `MainActivity.java`，执行：
  `sh build.sh <src> <out.apk> com.dsh.gen MainActivity GenApp`
- 产物 `/data/local/tmp/apk-test-out/test.apk`，8595 B；
  - `apksigner verify --verbose`：`Verifies`，v2=true，v3=true，v1=false；
  - `aapt2 dump badging`：`package='com.dsh.gen'`，`launchable-activity='com.dsh.gen.MainActivity'`。
- 从**已安装 APK** 直接解压工具链的命令也实测通过：
  `unzip -o -q "$APK" 'assets/apkbuild/*'`，随后 `build.sh` 全链成功。

发现并修复的问题：原 `build.sh` 不会创建输出目录，第一次调用因 `ENOENT` 失败；已在 assets 的 `build.sh` 中加 `mkdir -p "$(dirname "$OUT")"`。

---

## 2. 改了什么（可回滚）

| 文件 | 改动 |
|---|---|
| `android/app/src/main/assets/apkbuild/build.sh` | 新增一行：自动创建输出目录 |
| `android/app/src/main/java/.../host/ApkBuildToolchain.kt`（新增） | 按需部署器：检查 `/data/local/tmp/apkbuild/build.sh` 与 `.version` 标记；在 `adb-wireless` 后端下由 shell 从本应用 APK 解出工具链；失败如实返回，不伪装成功；60 秒重试节流 |
| `android/app/src/main/java/.../host/LocalDshHost.kt` | 启动提权线程成功后部署一次；3 秒巡检线程发现提权通道后补装（用户稍后开启无线调试也生效） |
| `.../webworker-runtime/src/client/android-context.ts` | `ANDROID_PREVIEW_AGENTS_MD` 新增 `ON-DEVICE APK BUILD (JAVA)` 段：路径、build.sh 用法、验证命令、限制（Java 8 / 无 Kotlin / 无 R 资源 / MIUI 静默安装门禁） |
| `android/app/src/main/java/.../host/AgentGuidance.kt` | 原生 classic host 的系统提示词补同款简短说明 |

没有改：device-tools 上游工具注册（`apk.build` 设计提案仍不实现）、Worker bundle 运行时、审批/权限语义、模型菜单/workspace/悬浮窗/latest_reminder。

回滚方式：删除新增 Kotlin 文件、还原 `LocalDshHost.kt` 两处调用、还原两处提示词文本与 `build.sh`，重新执行 `build-dsha.ps1 -Artifacts` 即可。

---

## 3. 真机验证（2026-11-29，重建安装后）

构建：`build-dsha.ps1 -Artifacts` → `BUILD SUCCESSFUL`，APK 112,158,728 B。
安装：`adb install -r app-debug.apk` → Success；启动应用后启动线程自动部署工具链。

通过 CDP 走**AI 实际工具通道** `device.shell.exec`（即 `bash` 后端）的执行结果：

1. `dshctl status` → `shellBackend=adb-wireless`，`wirelessAdb=true`。
2. `ls -l /data/local/tmp/apkbuild/build.sh /data/local/tmp/apkbuild/.version`：
   `build.sh` 3090 B（含新增的 `mkdir -p "$(dirname "$OUT")"`），`.version` = `1`。
3. 用 heredoc 通过 shell 通道写入最小 Java 源码到 `/data/local/tmp/ai-apk-src/`（7 行）。
4. **AI 通道执行编译**：
   `sh /data/local/tmp/apkbuild/build.sh /data/local/tmp/ai-apk-src /data/local/tmp/ai-apk-out/demo.apk com.dsh.gen MainActivity GenApp`
   → 输出 `BUILT: /data/local/tmp/ai-apk-out/demo.apk`，输出目录自动创建（无需手工 mkdir）。
5. 产物验证：`demo.apk` 8595 B；`apksigner verify --verbose` → `Verifies`，v2=true、v3=true、v1=false；
   `aapt2 dump badging` → `package='com.dsh.gen'`、`launchable-activity='com.dsh.gen.MainActivity'`。
6. **提示词进包验证**：CDP 读取页面已加载的
   `http://127.0.0.1:3080/preview-app/preview/bootstrap-B5IhM_Wy.js`，确认包含
   `ON-DEVICE APK BUILD` 段落；主机侧也确认该段落进入 `app/src/main/assets/preview-app/preview/bootstrap-B5IhM_Wy.js`。
   注意提示词在 bootstrap 里生成 `home/AGENTS.md` VFS overlay，不在 worker bundle 里；
   直接请求 `/api/vfs/file?path=home/AGENTS.md` 返回 404 是正常现象（overlay 由 Worker 内部读取）。

---

## 4. 与 README / 公开文档的一致性

- 能力本身现在是真实的：README 的「无需 PC、在设备本机编译 APK」声明成立，`docs/APK_BUILD_TOOLCHAIN.md` 的组件表与验证结论也与实际一致。
- **两处文档需要主 agent 校正**（我未改公开文档）：
  1. README 写的是「通过 `dev.*` / codegen 工具调用」，实际入口是 `bash` / `device.shell.exec` 里的一条 `sh /data/local/tmp/apkbuild/build.sh ...` 命令；没有 `dev.*` 专用工具。
  2. README 写「compile and install APKs」，但安装是独立步骤，MIUI/HyperOS 上 `pm install` 会被用户确认门禁拦截；建议改成「编译 APK；安装可能需用户确认」。
- `docs/APK_BUILD_TOOLCHAIN.md` 第 7 节的 `apk.build` / `apk.install` RPC 仍是设计提案，未实现；本次选择了风险更低的方案 A，没有走方案 B。

## 5. 剩余限制与风险

1. **依赖无线 ADB 提权**：`app-uid` 后端无法写 `/data/local/tmp`，工具链不可用；部署器如实报错，AI 应引导用户开启「开发者选项 → 无线调试」后复查 `dshctl status`。
2. **MIUI/HyperOS 安装门禁**：`pm install -r` 可能返回 `INSTALL_FAILED_USER_RESTRICTED`；编译产物有效，属于部署策略限制。
3. **Java 8 only**：ECJ 3.18；不支持 Kotlin、不支持 `R.*` / `res/` 编译、不带 native `.so`；UI 必须代码构建。
4. **调试签名**：`debug.p12` 是开发密钥，生产需替换。
5. **共享工作目录**：`build.sh` 默认 `WORK=/data/local/tmp/apkbuild-work`，每次构建会清空，不支持并发构建。
6. **版本标记**：`.version` 为 `1`，后续升级工具链必须递增，否则旧目录不会被刷新。
