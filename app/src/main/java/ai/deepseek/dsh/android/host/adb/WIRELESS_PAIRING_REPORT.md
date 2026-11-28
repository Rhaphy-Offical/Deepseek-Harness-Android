# 无线调试六位配对码流程：可行性报告与实现说明

## 1. 结论（SPAKE2 纯 Kotlin 可行性）

**结论：以当前依赖和离线环境，无法可靠地用纯 Kotlin/Java 实现与 adbd 互操作的 SPAKE2。**

证据：

1. 已在线下检查 `org.bouncycastle:bcprov-jdk18on:1.77` 的全部类目：
   - 无任何 `SPAKE*`/`spake*` 类；
   - 只有 Ed25519 签名实现（`org.bouncycastle.math.ec.rfc8032.Ed25519`、`crypto/signers/Ed25519Signer`），
     这些是签名算法，不提供 SPAKE2 所需的任意点标量乘/点加与专用 transcript/KDF 组合。
2. Shizuku 的配对实现 `AdbPairingClient.kt` 通过 `PairingContext` 的 6 个 native 方法
   （`nativeConstructor/nativeMsg/nativeInitCipher/nativeEncrypt/nativeDecrypt/nativeDestroy`）
   调用 `libadb.so`；其 JNI 源码 `manager/src/main/jni/adb_pairing.cpp` 使用
   BoringSSL 的 `SPAKE2_CTX_new / SPAKE2_generate_msg / SPAKE2_process_msg`、
   `HKDF(EVP_sha256, info="adb pairing_auth aes-128-gcm key", 16)` 和
   `EVP_aead_aes_128_gcm`（nonce 为 8 字节小端序号 + 4 字节零）。
3. BoringSSL 的 SPAKE2 常量（Ed25519 的 M/N 点、password→scalar 的哈希与约简、transcript 哈希）
   只存在于 `spake2.c`；该源码不在工作区，当前环境外网不可达（`webfetch`/浏览器/`Invoke-WebRequest` 均失败），
   无法获取并逐字节移植。凭记忆重写这些常量不可能保证与 adbd 一致，故不提供伪实现。
4. 本项目未启用 CMake/prefab，没有 NDK 构建链；`build.gradle.kts` 不在本次可修改文件范围内，
   因此也无法直接加入 Shizuku 的 `libadb.so` 方案。

**TLS exporter 部分是可以纯 Kotlin 解决的**（见下），真正缺的只有 SPAKE2 原语。

## 2. 已交付代码（本次修改范围）

| 文件 | 内容 |
| --- | --- |
| `adb/AdbPairingException.kt` | 配对失败原因（错误码、SPAKE2 缺失、TLS exporter 失败） |
| `adb/AdbPairingClient.kt` | 与 Shizuku 逐行对齐的配对包结构、TLS、exporter、SPAKE2 JNI 镜像、PeerInfo 收发 |
| `adb/AdbKey.kt` | 新增 `exportPrivateKeyPem()` / `exportPublicKey()`（一次性替代方案用） |
| `host/DeviceShell.kt` | `pairWireless(pairCode, timeoutMs)`、mDNS 公共发现函数、导出密钥辅助函数 |
| `bridge/CapabilityManager.kt` | `openWirelessPairing(context)`，`requestPermission("wirelessPairing")`，更新诊断文案 |

`pairWireless` 流程：校验 6 位码 → mDNS 发现 `_adb-tls-pairing._tcp` → 检查 SPAKE2 可用性 →
TLS 握手 → RFC 5705 导出 `adb-label\0` 64 字节 keyMaterial → 与配对码拼成 password →
SPAKE2 消息交换 → 加密发送 524 字节 ADB RSA 公钥（PeerInfo）→ 成功后发现
`_adb-tls-connect._tcp` 并立即走 `AdbClient.connect()` 建立 shell 通道。

TLS exporter 的实现细节（这部分已验证编译、可在真机验证）：
- API 31+：公开 API `android.net.ssl.SSLSockets.exportKeyingMaterial(socket, label, null, 64)`；
  `javap android.jar` 确认该方法存在（API 29 引入类、31 引入方法）。
- API 29/30：依次反射 `com.android.org.conscrypt.Conscrypt`、`android.net.ssl.SSLSockets`、
  `javax.net.ssl.SSLSocket` 的隐藏 `exportKeyingMaterial`。隐藏 API 策略可能拦截，需真机验证。

`AdbClient.connect()` 的 A_CNXN 成功判定与 `AdbMdns.stop()` 的监听泄漏修复均已保留，未改动。

## 3. 补齐原生 SPAKE2 的构建路径（如需真正的应用内配对）

参照 Shizuku `manager/build.gradle`：
1. `build.gradle.kts` 打开 `buildFeatures { prefab = true }` 与 `externalNativeBuild { cmake { path = "src/main/jni/CMakeLists.txt" } }`；
2. 引入 `io.github.vvb2060.ndk:boringssl:20250114`（提供 `SPAKE2_*` 与 `EVP_AEAD_*`），
   CMake 中 `find_package(boringssl REQUIRED CONFIG)`，编译 `adb_pairing.cpp` 输出 `libadb.so`；
3. `JNI_OnLoad` 的 `RegisterNatives` 类名改为
   `ai/deepseek/dsh/android/host/adb/PairingContext`（本工程的镜像类，方法名/签名与 Shizuku 完全一致）；
4. API 30 的 Conscrypt 隐藏 API 需配合 `org.lsposed.hiddenapibypass:hiddenapibypass:6.1` 或在
   `Application` 中调用 `HiddenApiBypass.addHiddenApiExemptions("")`。
5. 依赖需联网下载（当前离线缓存没有这些 artifact），且需改动 build.gradle.kts —— 超出本次文件所有权。

## 4. 最小可行替代（无需 native，已实现辅助函数）

系统设置里的「使用配对码配对设备」配对的是**电脑 adb 的 key**，不能授权本应用 key，
这是它在本次场景下的致命局限。下面的做法绕过了这一局限：

1. `DeviceShell.exportAdbKeyForPcPairing()` 导出应用**正在使用**的 ADB 私钥（PKCS#8 PEM）与公钥；
2. 用户在电脑保存为 `~/.android/adbkey`（chmod 600）和 `~/.android/adbkey.pub`；
3. 手机开启无线调试并进入「使用配对码配对设备」；
4. 电脑执行 `adb pair <手机IP>:<pairing端口> <6位码>`（端口可用 `DeviceShell.lastPairingPort()`）；
5. 因为电脑用的就是应用的密钥，adbd 写入信任列表的是**应用公钥**，应用随后直接调用
   `DeviceShell.enableWirelessPrivileges()` 即可完成 connect 握手（一次配对，后续免电脑）。

`pairWireless` 在检测到 SPAKE2 缺失时，返回的原因字符串已包含上述步骤提示。

## 5. 未验证项（必须真机端到端）

- 真机需：开发者选项开启、无线调试开关开启、界面显示 6 位配对码、同网段 mDNS 可发现。
- 未验证 `_adb-tls-pairing._tcp` 在本工程 mDNS 实现下的发现时序与端口可用性判定。
- 未验证 API 30 反射调用 Conscrypt `exportKeyingMaterial` 是否会被隐藏 API 策略拦截。
- 未验证 PC `adb pair` 替代方案在目标机型上的效果（不同 OEM 对 adb_keys 的写入策略可能有差异）。
- 未验证配对成功后 adbd 发布 `_adb-tls-connect._tcp` 的延迟；若 `pairWireless` 返回"配对成功但连接未就绪"，稍后重试 `enableWirelessPrivileges()`。
- 本次只做了编译验证：`assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata` **BUILD SUCCESSFUL**。
