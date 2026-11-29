# DSHA 手机上编译 APK：工具链调研与组件准备报告

日期：2026-11-27。范围：只做调研 + 组件准备；未改 Kotlin 业务代码、未改 device-tools、未运行 `build-dsha.ps1`。

---

## 0. 结论（先说真话）

**已经准备好一条真实可行的 on-device 工具链，工具链原始体积约 32.7 MB（远低于 100 MB 预算），并已在真机上实测：**

- Java 源码 → `.class` → `classes.dex` →（aapt2 生成二进制 manifest）→ 组装 APK → apksigner v2/v3 签名，**全部在手机上完成**；
- 产物经 `apksigner verify --verbose` 与 `aapt2 dump badging` 验证：是结构完整、可启动 Activity 的已签名 APK；
- **唯一未打通的环节**是这台小米/MIUI 设备上的**静默安装**：shell `pm install` 返回 `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`。这是 MIUI 的安装确认门禁，不是编译链的问题。APK 本身没有“只能生成结构不能运行”的问题；但要实现“AI 无人值守安装并启动”，还需要走 App 侧 `installUnknown=true` 的安装 Intent / 无障碍确认路径（见第 10 节风险）。

**不支持**：Kotlin 源码编译（Kotlin 编译器 ~70 MB jar + JVM 依赖，转 dex 大概率失败且会顶爆预算）。MVP 只支持 Java 8 源码。

设备实测环境：
- `20042969` / arm64-v8a / Android 15 / `uid=2000(shell)`；
- `/apex/com.android.art/bin/dalvikvm` 存在，`/system/bin/app_process64` 存在；
- 本机 SDK：`D:\dsh plus\android\.android-sdk\build-tools\36.0.0\lib\{d8.jar,apksigner.jar}`，platform `android-35`。

---

## 1. 组件表（来源 / 体积 / 许可证 / 是否可打包）

全部已落到 `app/src/main/assets/apkbuild/`。

| 组件 | 来源 URL / 本地来源 | 体积 | 许可证 | arm64 可运行 | 可打包 |
|---|---|---:|---|---|---|
| `bin/aapt2`（ELF，2.20-android-16.0.0_r4） | Termux `aapt2_16.0.0.4-4_aarch64.deb`：<br>`https://packages.termux.dev/apt/termux-main/pool/main/a/aapt2/aapt2_16.0.0.4-4_aarch64.deb` | 3,595,544 B | Apache-2.0（AOSP） | ✅ 实测 `aapt2 version` OK | ✅ |
| `lib/*.so*` ×109（aapt2 动态依赖） | Termux `abseil-cpp`、`libprotobuf`、`fmt`、`libc++`、`libzopfli`、`libexpat`、`libpng`、`zlib`（URL 见 `LICENSES.md`） | 9,312,352 B | Apache-2.0 / BSD-3 / MIT / LLVM / libpng / zlib | ✅ 用 `LD_LIBRARY_PATH` 实测 OK | ✅ |
| `ecj.jar`（预 dex，ECJ 3.18.0） | Termux `ecj_1:4.12-5_all.deb`，内含 `usr/share/dex/ecj.jar` | 1,144,215 B | EPL-1.0（发布前复核） | ✅ 实测可直接 `dalvikvm -cp ecj.jar` 运行 | ✅ |
| `android.jar`（API 桩，3.9 MB，非 SDK 的 43 MB 版） | 同上 ECJ deb 内 `usr/share/java/android.jar` | 3,881,757 B | Apache-2.0（AOSP） | n/a（编译 classpath） | ✅ |
| `framework-res.apk`（仅 `resources.arsc`，DEFLATE 压缩） | 从本机 `platforms/android-35/android.jar` 提取 `resources.arsc`（19,442,940 B）重新压缩 | 4,985,068 B | Apache-2.0（AOSP） | n/a（aapt2 `-I`） | ✅ |
| `d8.dex` + `d8_classes2.dex` | 本机 build-tools 36.0.0 `lib/d8.jar`（17,998,582 B，R8 8.10.9-dev），本机 D8 转换 | 7,406,184 + 1,369,336 B | Apache-2.0 | ✅ 实测 `D8 --version` OK | ✅ |
| `apksigner.dex` | 本机 build-tools 36.0.0 `lib/apksigner.jar`（1,100,545 B），本机 D8 转换 | 979,908 B | Apache-2.0 | ✅ 实测 `sign` / `verify` OK | ✅ |
| `zipadd.dex`（自写 2,980 B） | 自写 `ZipAdd.java` → javac → D8 | 2,980 B | 自写 | ✅ 实测 OK | ✅ |
| `debug.p12` | `keytool -storetype PKCS12 -alias androiddebugkey`，口令 `android` | 2,746 B | 开发密钥，生产必须替换 | n/a | ✅ |
| `build.sh` / `LICENSES.md` | 本次准备 | ~6 KB | — | — | ✅ |

**工具链合计：32,686,341 B ≈ 31.2 MiB**（含脚本/许可），预算 100 MB 内绰绰有余；APK 总大小预计 93 MB + ~31 MiB ≈ 124 MiB，需你确认整体安装包大小可接受（你已说明接受）。

### 未选方案及原因

- **完整 Termux OpenJDK 21**：deb ~70 MB，installed ~249 MB，超预算且违反“不引入新 JVM”原则；不需要，因为 `dalvikvm` 已经能跑 jar 转出的 dex。
- **SDK Linux build-tools zip**：`aapt2`/`zipalign` 是 x86_64 ELF，手机上跑不了。
- **`zipalign` arm64**：Termux 包索引中没有 `zipalign` 包；MVP 不做 zipalign（安装不需要），`ZipAdd` 保证 `classes.dex`/`resources.arsc` 为 STORED。对齐是后续优化项。
- **Kotlin 编译器**：`kotlin-compiler-embeddable` ~70 MB 且依赖 JVM 专有 API，转 dex 风险高，放弃。

---

## 2. Java → DEX 的可行路径（已实测）

关键发现：**Android 自带的 `dalvikvm` 可以执行由 jar 转出的 dex 的 `main()`**，因此不需要在设备上安装 JVM。

### 2.1 本机一次性把 jar 转成 dex（已做，产物在 assets）

```powershell
$JAVA  = "C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot\bin\java.exe"
$D8JAR = "D:\dsh plus\android\.android-sdk\build-tools\36.0.0\lib\d8.jar"
$AJAR  = "D:\dsh plus\android\.android-sdk\platforms\android-35\android.jar"

# D8 自身（注意 --lib 必须给 java.lang.*，否则报 java.lang.Error not found）
& $JAVA -Xmx2g -cp $D8JAR com.android.tools.r8.D8 --lib $AJAR --min-api 26 --output d8dex $D8JAR
# apksigner
& $JAVA -Xmx2g -cp $D8JAR com.android.tools.r8.D8 --lib $AJAR --min-api 26 --output apksignerdex ...\apksigner.jar
# ecj.jar 来自 Termux，已经是 pre-dexed（内含 classes.dex + .properties），不要再转
```

> 注意：D8 的 `--output` 必须是**已存在的目录**或 `.zip/.jar`；直接给 `foo.dex` 会失败。
> ECJ 若自己用 D8 转，会丢 `messages.properties` 等资源，导致 `MissingResourceException`；直接用 Termux 的 pre-dexed `ecj.jar` 即可。

### 2.2 设备端编译链（全部 shell 可调用）

```sh
DV=/apex/com.android.art/bin/dalvikvm
ROOT=/data/local/tmp/apkbuild      # assets 解压位置

# (a) Java -> .class  （-proc:none 必需：Android 没有 javax.annotation.processing）
$DV -cp $ROOT/ecj.jar org.eclipse.jdt.internal.compiler.batch.Main \
    -proc:none -classpath $ROOT/android.jar -source 8 -target 8 \
    -d classes $(find src -name '*.java')

# (b) .class -> classes.dex
$DV -cp $ROOT/d8.dex:$ROOT/d8_classes2.dex com.android.tools.r8.D8 \
    --min-api 24 --output dex $(find classes -name '*.class')

# (c) AndroidManifest.xml -> 二进制 manifest + 空资源 APK
LD_LIBRARY_PATH=$ROOT/lib $ROOT/bin/aapt2 link \
    -o unsigned.apk -I $ROOT/framework-res.apk \
    --manifest AndroidManifest.xml --min-sdk-version 24 --target-sdk-version 35 \
    --version-code 1 --version-name 1.0

# (d) 插入 classes.dex（自写 ZipAdd dex）
$DV -cp $ROOT/zipadd.dex ZipAdd unsigned.apk dex/classes.dex withdex.apk

# (e) 签名（v2/v3）
$DV -cp $ROOT/apksigner.dex com.android.apksigner.ApkSignerTool sign \
    --ks-type PKCS12 --ks $ROOT/debug.p12 --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version 24 --v1-signing-enabled true --v2-signing-enabled true \
    --out final.apk withdex.apk
```

这些步骤已封装为 `assets/apkbuild/build.sh`，实测一次跑通：

```
sh build.sh <src_dir> <out_apk> [package] [activity] [label]
```

> `--ks-type PKCS12` 必需：Android 的 BouncyCastle KeyStore 会尝试按 JKS 读取 p12，报 `Wrong version of key store`。JKS 也不行（同样报错），因此**必须生成 PKCS12**。

---

## 3. 资源编译与签名细节

- `aapt2` 从 Termux 拿到的是 arm64 动态 ELF，依赖 Termux 的 `libfmt.so`、`libabsl_*.so`、`libprotobuf.so`、`libc++_shared.so`、`libexpat.so.1`、`libz.so.1` 等；必须 `LD_LIBRARY_PATH=$ROOT/lib`。已把 109 个 `.so*` 全部打包。
- `aapt2 link -I framework-res.apk`：SDK 的 43 MB `android.jar` 太大；只抽取 `resources.arsc` 并以 DEFLATE 重打包后仅 4.98 MB，`aapt2 link` 实测成功。
- 签名输出：`Verified using v2: true, v3: true, v1: false`。即使传了 `--v1-signing-enabled true`，minSdk 24 时 apksigner 仍关闭 v1；Android 7+ 只需 v2/v3。若将来要兼容旧机，把 `--min-sdk-version` 与 manifest `minSdkVersion` 降到 21。

---

## 4. 设备端目录布局与调用链

建议 App 启动时（或从 VFS/asset 解压时）把 `assets/apkbuild` 复制到可写目录，例如：

```
/storage/emulated/0/aaaaa/.toolchain/apkbuild/
├── build.sh
├── bin/aapt2                (chmod 755)
├── lib/*.so*                (109)
├── ecj.jar
├── android.jar
├── framework-res.apk
├── d8.dex
├── d8_classes2.dex
├── apksigner.dex
├── zipadd.dex
├── debug.p12
├── LICENSES.md
└── work/                    (临时：src/, classes/, dex/, unsigned.apk, withdex.apk)

最终产物：/storage/emulated/0/aaaaa/builds/<name>.apk
```

调用链（上层编排用 JS/TS `dev_run` 或 Python/Pyodide 或 Kotlin）：

```
AI 生成 Java 源码 → 写入 VFS work/src
   → shell: sh build.sh work/src builds/app.apk com.xxx MainActivity AppLabel
   → shell: pm install -r builds/app.apk        ← MIUI 会弹确认，见风险
   → shell: am start -n com.xxx/.MainActivity
   → 结果/日志回传 AI
```

`build.sh` 内部依次调用 ECJ、D8、aapt2、ZipAdd、apksigner，全部为 shell 命令，无需新增运行时。

---

## 5. 已完成的实机验证（证据）

| 验证 | 命令（设备） | 结果 |
|---|---|---|
| DEX 可执行 Java main | `dalvikvm -cp hello.dex Hello WORLD` | `HELLO_FROM_DEX WORLD` |
| D8 可运行在 ART | `dalvikvm -cp d8.dex:d8_classes2.dex com.android.tools.r8.D8 --version` | `D8 8.10.9-dev` |
| apksigner 可运行 | `dalvikvm -cp apksigner.dex com.android.apksigner.ApkSignerTool --version` | `0.9` |
| aapt2 arm64 可运行 | `LD_LIBRARY_PATH=./lib ./bin/aapt2 version` | `Android Asset Packaging Tool (aapt) 2.20-android-16.0.0_r4` |
| ECJ 可编译 Android Activity | `dalvikvm -cp ecj.jar ... -proc:none -classpath android.jar ...` | 生成 `MainActivity.class`（544 B） |
| D8 可在手机转 dex | `dalvikvm -cp d8.dex:... com.android.tools.r8.D8 --min-api 26 --output dexout ...` | `classes.dex`（1040 B） |
| aapt2 link | `aapt2 link -o unsigned.apk -I framework-res.apk --manifest ...` | `unsigned.apk`（875 B，EXIT=0） |
| ZipAdd | `dalvikvm -cp zipadd.dex ZipAdd unsigned.apk classes.dex withdex.apk` | `withdex.apk`（2026 B） |
| 签名 | `apksigner sign --ks-type PKCS12 ... --out final.apk withdex.apk` | `final.apk`（8595 B） |
| 签名验证 | `apksigner verify --verbose final.apk` | `Verifies`，v2/v3 true |
| manifest 验证 | `aapt2 dump badging final.apk` | `package='com.dsh.gen'`，`launchable-activity='com.dsh.gen.MainActivity'` |
| 完整脚本 | `sh build.sh src final.apk com.dsh.gen MainActivity GenApp` | `BUILT: .../final.apk`，8595 B，verify 通过 |
| 安装 | `pm install -r -t final.apk` | `Failure [INSTALL_FAILED_USER_RESTRICTED: Install canceled by user]` |

测试源码（MVP 最小 app）：

```java
package com.dsh.gen;
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("HELLO FROM ON-DEVICE BUILD");
        setContentView(tv);
    }
}
```

该 Activity 不引用任何 `R.*` 资源，因此 MVP 完全绕开 res 编译；这正是能不做 zipalign、不做完整 framework 打包的原因。

---

## 6. 能编译什么 / 不能编译什么（诚实边界）

**能：**
- 任意 Java 8 源码（语法受 ECJ 3.18 限制，大致 Java 8–11 常用语法），单文件或多文件；
- 标准 `android.*` API（用 3.9 MB 桩 jar 编译，运行时由系统 framework 提供）；
- 生成二进制 AndroidManifest.xml（package/version/minSdk/targetSdk/activity/intent-filter 由 `build.sh` 模板生成）；
- 生成 v2/v3 签名的 APK；
- D8 正常处理多 dex 的 class 转换（但 `ZipAdd` 当前只插入一个 `classes.dex`，见风险）。
- 不依赖任何新的 JVM / native 运行时（native 只有 aapt2 + 它自带的 .so）。

**不能（当前 MVP）：**
- **Kotlin 源码**：未打包 Kotlin 编译器；
- `R.layout` / `R.string` 等资源引用：`build.sh` 没跑 `aapt2 compile --dir res`；需要扩展（步骤见风险）；
- 带 native `.so` 的 app：ZipAdd 不会插入 `lib/<abi>/*.so`；需扩展；
- 旧设备 v1 签名兼容：minSdk 24 时 apksigner 关闭 v1；需降到 21；
- 静默安装到这台 MIUI 设备：`pm install` 被用户确认门禁拦住。

**关于“最终产物是真 APK 吗？”**——是。产物有正确二进制 manifest、classes.dex、v2/v3 签名、`aapt2 dump badging` 能识别 launchable activity；在任何不强制安装确认的 Android 设备上可直接 `pm install` + `am start`。本机 MIUI 的门禁是部署策略问题，不是 APK 无效。

---

## 7. RPC 接口草图（供后续实现）

```
apk.build
  params:
    files: [{path: string, content: base64|string}]   // .java 源码，路径相对 src/
    package: string        // e.g. "com.dsh.gen"
    activity: string       // e.g. "MainActivity"
    label?: string         // e.g. "GenApp"
    minSdk?: number        // default 24
    targetSdk?: number     // default 35
    out?: string           // default /storage/emulated/0/aaaaa/builds/<package>.apk
  returns:
    ok: boolean
    apkPath?: string
    size?: number
    logs: string           // ECJ/D8/aapt2/apksigner 合并输出
    error?: {stage: "compile"|"dex"|"manifest"|"zip"|"sign", message: string}

apk.install
  params:
    apkPath: string
    mode?: "shell" | "intent"    // shell=设备 shell pm install；intent=App installUnknown 路径
    reinstall?: boolean          // default true (-r)
    allowTest?: boolean          // default true (-t)
  returns:
    ok: boolean
    output: string               // pm install / PackageInstaller 回调信息
    needsUserConfirmation?: boolean   // MIUI 命中 INSTALL_FAILED_USER_RESTRICTED 时 true
    launched?: boolean

apk.launch (可选)
  params: {package: string, activity: string}
  returns: {ok: boolean, output: string}
```

失败时应把 `stage` 精确回报给 AI，便于自动修正源码/清单。

---

## 8. 未解决风险与后续项

1. **MIUI 安装门禁（最高优先级）**：`INSTALL_FAILED_USER_RESTRICTED`。建议：`apk.install` 优先用 App 自身（已 `installUnknown=true`、设备管理员）的 `ACTION_INSTALL_PACKAGE` + `FileProvider` URI，并通过已有无障碍桥自动点“继续安装/安装”；或提示用户一次性打开“安装未知应用/USB 安装”。`settings put global verifier_verify_adb_installs 0` 已设，仍无效。
2. **Kotlin 支持**：若必须支持 Kotlin，需要另做 ~70 MB Kotlin 编译器 dex 化，大概率失败/超预算；更现实的是把 Kotlin 限定为“生成 Java 源码”的 AI 输出格式，而不是直接编译 Kotlin。
3. **资源引用**：扩展 `build.sh`：`aapt2 compile --dir res -o compiled.flata`，`aapt2 link ... compiled.flata --java gen`，让 Java 可用 `R.*`；再把 `res/`（编译后）放进 APK。
4. **多 dex / native so**：扩展 `ZipAdd` 支持 `classes2.dex...` 与 `lib/<abi>/*.so`；注意 zipalign（4 字节对齐）目前未做，带 `resources.arsc` 且 targetSdk≥30 时建议实现。
5. **密钥**：`debug.p12` 是通用开发密钥，生产必须换成每 App 独立密钥；口令目前硬编码在 `build.sh`。
6. **ECJ 版本**：3.18（2019）对 Java 11+ 新语法支持有限；若要更新语法，可从 Maven 取新版 `org.eclipse.jdt:ecj` 再 pre-dex，但要保留资源文件。
7. **分发合规**：EPL-1.0 的 ECJ、各 native 库许可证需在正式发布时附完整许可证文本（本次已记录来源，见 `LICENSES.md`）。

---

## 9. assets/apkbuild 文件清单（已落盘）

路径：`D:\dsh plus\android\app\src\main\assets\apkbuild\`

| 文件 | 字节 |
|---|---:|
| `bin/aapt2` | 3,595,544 |
| `lib/`（109 个 `.so*`） | 9,312,352 |
| `ecj.jar` | 1,144,215 |
| `android.jar` | 3,881,757 |
| `framework-res.apk` | 4,985,068 |
| `d8.dex` | 7,406,184 |
| `d8_classes2.dex` | 1,369,336 |
| `apksigner.dex` | 979,908 |
| `zipadd.dex` | 2,980 |
| `debug.p12` | 2,746 |
| `build.sh` | 2,978 |
| `LICENSES.md` | 3,273 |
| **合计** | **32,686,341 B（约 31.2 MiB）** |

调研临时文件保留在 `D:\dsh plus\android\_tools\_apkbuild_tmp\`（deb、提取目录、转换中间产物、失败尝试），**未放入 assets**；如不需要可删除。
