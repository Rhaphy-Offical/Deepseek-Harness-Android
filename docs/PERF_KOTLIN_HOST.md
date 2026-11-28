# DSHA Kotlin 宿主/设备层 性能优化报告（第二轮）

范围：仅 `app/src/main/java/ai/deepseek/dsh/android/host/` 与 `bridge/` 下本 agent 独占的
Kotlin 文件；未触碰任何含 `const val SCRIPT` / `INJECT_BRIDGE_JS` 的注入脚本、MainActivity
（仅在编译告警中出现，未修改）、`deepseek-harness-master` 源码、assets 或任何构建/安装脚本。

本轮是 `_tools/PERF_KOTLIN.md`（keep-alive、静态资源缓存、状态标脏写、schema 缓存、
AdbMdns 状态机）之后的**增量**优化，不重复已做项。

---

## 0. 取证方式（先查后改）

- 对独占文件 grep：`Regex(` / `toRegex(` / `Pattern.compile` / `setOf(` / `walkTopDown` /
  `readBytes` / `canonicalPath` / `Thread.sleep` / `Thread(` / `JSONObject(` 等热点模式；
- 逐个 read 命中处的上下文，确认**调用频率**（每个请求 / 每个文件 / 每个工具结果 / 每次命令）
  与**不变量**（锁范围、canonical 边界、超时语义、错误文案、schema 内容）；
- 只改动“同一不变量下的重复工作”，不做阈值调参、不做行为差异的缓存。

没有在本轮做新真机基准：主 agent 统一构建安装，且本轮改动均为 O(1) 常量提升 / 消除重复
系统调用，无法诚实给出新的墙钟数字；未编造指标。

---

## 1. 热点清单

| # | 位置（改前） | 问题 | 频率 | 处理 |
|---|---|---|---|---|
| 1 | `LocalDshHost.loadStaticAsset()` | 先 `assets.open(candidate).use{true}` 探测、再 `open()` 一次读 bytes，同一资源打开两次 | 每个未命中缓存的静态请求（大归档还永不进缓存，每次请求都双开） | ✅ 复用探测成功的 stream |
| 2 | `LocalDshHost.safeVfsFile()` | 每次校验都 `vfsOverlayRoot().canonicalPath`（realpath） | `/api/vfs/manifest` 每个文件、`/api/vfs/save` 每个条目 | ✅ 请求内复用根 canonical 路径 |
| 3 | `LocalDshHost.proxyTarget()` | `Regex("[A-Za-z0-9_-]{1,64}")` 每次请求新建 | 每个 harness 通知代理请求 | ✅ 提到 companion |
| 4 | `PersistentShell.send()` | `Thread.sleep(50)` 忙轮询 output，写入端无通知 | 每条终端命令最多 400 次唤醒，且最坏多等 50ms | ✅ 显式锁 + Condition 唤醒 |
| 5 | `WorkspaceVcs.status()` / `init()` | `computeDiff` 与 `status` 各 `loadCommits()` 一遍；`headId()` 与计数各一遍 | 每次 vcs.status / init（最多解析 500 个提交 JSON 两遍） | ✅ 同一把锁内只读一次并传参 |
| 6 | `WorkspaceIndex.readText()` | `readBytes()` 读满上限 2MB，再 `copyOf(maxBytes)` 丢弃尾部 | index.build 每个候选文件 | ✅ 有界读取，最多读 maxBytes |
| 7 | `DshHostEngine.looksLikeError()` | 每次调用新建 3 个 List + 1 个 Regex | 每个工具结果（agent 循环内高频） | ✅ 提到 companion |
| 8 | `DshHostEngine.searchFiles()` | 每个 walkTopDown 文件都 `workspacePath()`（SharedPreferences）+ `insideWorkspace()`（canonicalize 根目录） | 每次 glob/grep 最多 4000 次 | ✅ 单次调用取一次快照，复用 canonical 根 |
| 9 | `DshHostEngine.dshctlParts()` | `Regex("\\s+")` 每次分词新建 | 每条 dshctl 命令（含 bash 直通） | ✅ 提到 companion |
| 10 | `AndroidShellCommands` | pm 包名 / dumpsys 服务名 / getprop 属性名每次 `Regex(...)`；settings 每次 `setOf(...)` | 每条 shell 兼容层命令 | ✅ 提到 companion |
| 11 | `DshCtl.run()` / `confirmPresetChange()` | `Regex("\\s+")` 与两个 `setOf(...)` 每次命令新建 | 每条 dshctl 命令 | ✅ 提到 companion |
| 12 | `ApprovalPolicy.withinWorkspace()` | apply_patch 路径提取正则每次审批新建 | 每次 apply_patch 判定 | ✅ 提到 companion |
| 13 | `MediaTools.stripTags()` 9 个正则、`SessionExporter` / `NpmProvider` / `MediaCapture` 的正则 | 每次调用新建 | HTML 取文 / 导出 / npm 安装 / 录音（低频） | ❌ 不值得动（见 §5） |
| 14 | `LocalDshHost.serveVfsManifest()` | 每次请求全量 `walkTopDown()` | 前端 manifest 轮询 | ❌ 不缓存：无法可靠失效，会返回陈旧文件列表（见 §5） |
| 15 | `DeviceShell.appUidCommand()` / `AndroidShellCommands.runProcess()` | 每条命令新建 2 个读线程 | 每条 app-uid / dumpsys / getprop 命令 | ❌ 不改：线程池会改变 stdout/stderr 收集与超时 join 语义（见 §5） |
| 16 | `KeepAliveService` 看门狗、`LocalDshHost` 3s 配对 reaper | 定时器/轮询 | 60s / 3s | ❌ 不改：用户可见延迟与保活可靠性语义（见 §5） |
| 17 | `WorkspaceVcs.storeBlob()` | 扫描时 `sha256(file)` + 写 blob 前 `sha256(readBytes())` | 每次 commit 每个文件 | ❌ 不改：这是刻意的 TOCTOU 校验（见 §5） |
| 18 | `MuxSocket.writeFrame()` | payload 复制进 ByteArrayOutputStream 再 `toByteArray()` | 每个 WebSocket 帧 | ❌ 不改：合并写是为规避 Nagle（见 §5） |

---

## 2. 改动与等价性论证

### 2.1 `LocalDshHost.kt`

1. **`loadStaticAsset()`（现 :544–568）**：原来“探测成功 → close → 再 open 读 bytes”，
   现在保留第一次 `open()` 的 `InputStream` 直接 `readBytes()`。
   *安全等价*：候选顺序（`path` → `.bin` → 去 `.gz`）未变，读到的字节与 `mimeOf(actual)`
   完全来自同一个成功候选；缓存大小上限、`Cache-Control: no-store`、大归档不常驻内存的策略
   均未改。只是少一次 asset open/close。
2. **`safeVfsFile()` 增加重载（现 :826–840）**，在 `serveVfsSave()`（:853）与
   `serveVfsManifest()`（:922）内用 `lazy { root.canonicalPath }` 复用根路径。
   *安全等价*：校验仍是“canonical 后必须等于根或以 `root + File.separator` 开头”，
   `path == null` / canonical 失败仍返回 null；`lazy` 保证没有文件时不会新增一次
   canonicalize 调用。根目录是 app 私有 `filesDir/preview-vfs-overlay`，VFS 写入路径只能是
   `home/…`、`workspace/…`，请求内不可能改写根目录本身；因此“根 canonical 在一次请求内不变”
   成立，**没有放宽路径白名单**。`validatedVfsPath()` 与 `home/.credentials.yaml` / 会话元数据
   的保护分支逐字未动。
3. **`HARNESS_TAIL_PATTERN`（:1702）**：同一正则从每次请求新建改为 companion 常量。

### 2.2 `PersistentShell.kt`（:19–41、:88–104）

`send()` 原来每 50ms 轮询 `output`，写线程只 append；改为每 Session 一把
`ReentrantLock` + `Condition`，写线程 append 后 `signalAll()`，等待端在同一把锁内
“先找标记 → 再按 deadline `await`”。

*安全等价*：
- 检查顺序与原来的 `while (now < deadline) { check; sleep(50) }` 完全一致；
- `deadline` 计算、`marker` 生成、截取 `substring(0, idx)` 后 `setLength(0)`、超时错误文案
  “错误：terminal 命令超时（…ms）：…”与所有 `错误：` 失败分支逐字未变；
- 锁范围与原来 `synchronized(output)` 相同（读写互斥），没有丢失唤醒（检查与 await 在
  同一把锁内）；无输出时仍在原 deadline 超时，**不会把失败伪装成成功**；
- 未捕获异常/中断的传播方式不变（`await` 与 `Thread.sleep` 一样抛 `InterruptedException`）。

> Kotlin 不允许在 `Any` 上直接调用 `wait/notify`（首次编译因此失败），故用
> `ReentrantLock.newCondition()` 表达同一语义；逻辑与错误文案不变。

### 2.3 `WorkspaceVcs.kt`（:52–61、:96–101、:255–260）

`status()` 与 `init()` 原本分别调用两次 `loadCommits()`（其中一次藏在 `computeDiff` /
`headId` 内）；改为在 `synchronized(lock)` 内解析一次并把 `List<JSONObject>` 传给
`computeDiff(root, maxItems, commits)`。`diff()` 仍走默认参数 `loadCommits(root)`，
行为不变。

*安全等价*：同一把 `lock` 内 commits 目录不会被本类写入（`commit()` 才写），两次读到的
本来就是同一份快照；`head = commits.lastOrNull()?.optString("id") ?: JSONObject.NULL`
与 `headId()` 逐字等价，`commitCount = commits.size` 与原 `loadCommits(root).size` 等价；
排序、损坏检测（`VCS_CORRUPT`）、返回字段全部未动。

### 2.4 `WorkspaceIndex.kt`（:302–325）

`readText()` 改为最多读 `maxBytes` 字节的有界读取（16KiB 缓冲循环），不再
`readBytes()` 全文件 + `copyOf(maxBytes)`。

*安全等价*：参与 NUL 检测与 `String(slice, UTF_8)` 的字节与原来截断后的 `slice` 完全相同；
`readText` 返回 null 的条件（IO 失败 / 含 NUL）与索引文本、指纹、统计字段均未改。
不使用 JDK 9+ 的 `readNBytes`（minSdk 28 不保证可用）。

### 2.5 `DshHostEngine.kt`（:1688–1701、:1723、:2113–2125、:2500–2517）

- `looksLikeError()` 的三个判定词表与不可用句式正则提到 companion：元素与顺序逐字拷贝，
  `isError` 判定（保守补判失败）完全不变。
- `dshctlParts()` 复用 `WHITESPACE_PATTERN`，分词仍是 `split` + `isNotBlank` 过滤。
- `searchFiles()` 把 `workspacePath()` 提到方法入口，并在入口算一次
  `rootCanonical`；每个文件改用 `insideWorkspaceCanonical(file.path, rootCanonical)`。
  *安全等价*：新增的内部函数（见 2.6）与原 `insideWorkspace(file.path, workspacePath())`
  逐字同逻辑，`rootCanonical == null`（根目录无法规范化）时 fail-closed 返回 false，
  与原实现 catch 后返回 false 一致；顶层路径判定仍走原 `insideWorkspace`，
  `take(4000)`、200 命中上限、glob/grep 语义与输出未动。

### 2.6 `ExtraTools.kt`（:23–40）

`insideWorkspace(path, root)` 改为调用新增的 `insideWorkspaceCanonical(path, rootCanonical)`。
*安全等价*：原实现先 canonicalize `path` 再 canonicalize `root`，任一失败返回 false；
新实现先在 try 内 canonicalize root，再在内部函数内 canonicalize path，失败同样返回 false。
分段比较 `p == r || p.startsWith(r + File.separator)` 与 fail-closed 语义逐字保留
（禁止裸 `startsWith` 的 `/dsh-workspace-backup` 穿越问题不变）。

### 2.7 `AndroidShellCommands.kt` / `DshCtl.kt` / `ApprovalPolicy.kt`

把每次调用新建的 `Regex("[A-Za-z0-9_.$]+")`、`Regex("[A-Za-z0-9_.-]+")`、`setOf(system,secure,global)`、
`Regex("\\s+")`、`setOf(camera,admin,wireless)`、`setOf(strict,standard,permissive)`、
apply_patch 文件头正则提到各自 companion。

*安全等价*：全部是**不可变常量**，表达式逐字相同；`pm path/dump/clear` 包名校验、
`dumpsys` 服务名与允许列表、`getprop` 属性名、settings 命名空间、dshctl 命令白名单、
预设值白名单、apply_patch 越界路径提取的语义与错误文案均未改变，**审批/权限门禁未放宽**。

---

## 3. 验证

```
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='D:\dsh plus\android\.android-user-home'
cd 'D:/dsh plus/android'
gradle :app:compileDebugKotlin --offline --no-configuration-cache --no-daemon `
       -x :app:checkDebugAarMetadata
```

- 第一次编译暴露 `PersistentShell` 中 Kotlin 不允许 `wait/notify` 的问题（仅语法层），
  改为 `ReentrantLock + Condition` 后重编；
- **最终：BUILD SUCCESSFUL in 26s**（16 actionable tasks: 1 executed, 15 up-to-date）。
  原始输出：`_tools/perf_kotlin_host_compile.log`。
- 唯一告警是 `MainActivity.kt:272 databaseEnabled is deprecated`，属其他 agent 文件，未修改。
- 按要求**未** assembleDebug / 未运行 build-dsha.ps1 / 未 adb install；功能回归由主 agent
  统一构建安装后验证。

静态复核（编译后 grep）：无遗留 `linePrefixes` / `headId` 悬空引用；所有新增常量只在
原表达式位置使用；token 校验、审批门禁、VFS 路径校验调用点数量未减少。

---

## 4. 改动文件

- `host/LocalDshHost.kt`
- `host/PersistentShell.kt`
- `host/WorkspaceVcs.kt`
- `host/WorkspaceIndex.kt`
- `host/DshHostEngine.kt`
- `host/ExtraTools.kt`
- `host/AndroidShellCommands.kt`
- `host/DshCtl.kt`
- `host/ApprovalPolicy.kt`
- 报告：`_tools/PERF_KOTLIN_HOST.md`、编译日志：`_tools/perf_kotlin_host_compile.log`

---

## 5. 未做项与原因

1. **manifest 全量 `walkTopDown` 不缓存**：目录 mtime 不覆盖文件内容修改与 mtime 回退，
   任何 TTL/键缓存都可能向前端返回陈旧清单；宁可每次真实扫描（安全性优先）。已做的只是
   消除扫描中重复的根节点 realpath。
2. **KeepAliveService 看门狗（60s）与 3s 配对 reaper 不改**：
   看门狗间隔直接决定进程被杀后的恢复延迟；reaper 负责在提权通道建立后撤销配对通知，
   改事件驱动必须覆盖所有建通道路径，漏一条就是“通知不消失”的用户可见回归。
   两者单次成本只是字符串比较 / PendingIntent 注册，不是热点。未加 WakeLock（会把电耗从 0
   变持续唤醒）。
3. **DeviceShell / AndroidShellCommands 的每命令两线程不改**：改成共享池会改变
   stdout/stderr 收集的 join 顺序与超时后的残留线程语义；当前命令本身是网络/进程 IO 主导。
4. **VFS save 的逐文件原子写不改**：tmp → delete → rename 与错误码（`replace failed` /
   `rename failed` / `write failed`）是契约，批量化会改变失败原子性。
5. **`WorkspaceVcs.storeBlob` 的二次哈希不改**：扫描时哈希与写 blob 前哈希的比较是
   `VCS_RACE` 检测，删掉即放宽一致性校验。
6. **`MuxSocket.writeFrame` 的双缓冲不改**：合并头体为一次 `write()` 是为规避 Nagle；
   改成两次写可能增加每帧 ~40ms 延迟，属于反向优化。
7. **低频正则（MediaTools.stripTags 等）与 `ExtraTools.storeRoot()` 的重复 canonicalize 不动**：
   前者只在 HTML/docx 取文时调用；后者强依赖“工作区可随时切换”，进程内缓存根目录会返回
   旧工作区路径，属行为改变。
8. **DshHostEngine 中其余 `setOf`（`authorize` / `isHighRiskDshctl` 等）不动**：它们是安全门禁
   的一部分；本轮只搬了与判定结果无关的词表和分词正则，尽量缩小对安全代码的触碰面。
9. **未做“调参式优化”**：`MAX_AGENT_STEPS`、`COMPACT_AFTER_EVENTS`、socket 30s 空闲超时、
   各类输出上限均保持原值。

---

## 6. 后续建议（不在本轮）

- 若 manifest 轮询被证实是瓶颈，应由协议层加显式 version/etag（由写方递增），而不是在
  Kotlin 侧猜测文件是否变化；这需要改前端，超出本 agent 独占范围。
- 如需真机指标，可沿用 `_tools/PERF_KOTLIN.md` 的 HTTP 探针与设备内微基准，在
  manifest / index.build / vcs.status 三个 RPC 上各取 40 次样本；本轮未执行，故不列数字。
