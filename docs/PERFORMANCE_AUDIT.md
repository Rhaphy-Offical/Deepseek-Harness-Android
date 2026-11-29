# DSHA 运行性能只读审查（PERFORMANCE_AUDIT）

- 日期：2026-11-29
- 范围：**只读**调研；未改源码、未构建、未安装 APK、未改设备设置。
- 设备：`20042969`（平板，Android 15 / HyperOS，MiuiPad 1920×1200）在线；`ZY32MZXR7D`（手机）离线，未测。
- 数据源：`adb -s 20042969 logcat -d -v threadtime`（约 52 MB / 19.3 万行，覆盖 12:11–14:50）、`/proc/16662/*`（两次 6 秒间隔采样）、CDP `http://127.0.0.1:9222`（页面 `http://127.0.0.1:3080/preview-app/preview.html`）、`app/src/main/assets` 文件大小、**静态源码**。
- 注意：本次没有 force-stop / 重启 App，启动时间线来自 logcat 中自然发生的一次 launcher 冷启动（14:37:23）。因此是**观察值**，不是受控 A/B 基准。

---

## 1. 启动耗时分解（实测时间线）

| 时刻 | 距进程启动 | 事件 | 证据 |
|---|---:|---|---|
| 14:37:23.493 | -52 ms | Launcher `START` MainActivity | `ActivityTaskManager` |
| 14:37:23.545 | 0 | `Start proc 16662` | `ActivityManager` |
| 14:37:24.135 | +590 ms | WebViewFactory 加载 Chrome 131 WebView（含 Trichrome native lib） | `I WebViewFactory` / `nativeloader` |
| 14:37:25.089 | +1.54 s | `local dsh host listening on 127.0.0.1:3080` | `I LocalDshHost` |
| 14:37:25.500 | +1.96 s | 首个 `GET /preview-app/preview.html` | `D LocalDshHost` |
| 14:37:25.694–25.706 | +2.15 s | `index-*.js` / `vendor-*.js` / 2 个 CSS / `bootstrap-*.js` 并发读取 | `D LocalDshHost` |
| 14:37:25.845 | +2.30 s | `GET /api/vfs/manifest`；CDP 记录耗时 **511 ms**、146 KB | logcat + CDP |
| 14:37:26.938 | +3.39 s | favicon | logcat |
| **14:37:27.319–14:37:32.410** | **+3.8–8.9 s** | **约 1079 次 `GET /api/vfs/file`**，峰值约 **210–218 次/秒**，路径集中在 `home/storages/session_projcache/sessions/*.tmp` | logcat 计数：27s 145、28s 213、29s 212、30s 218、31s 213、32s 78 |
| 14:37:33.866 / 33.991 | +10.3 s | `GET /preview-app/preview/vfs-image.tar.gz`（13.66 MB 资产） | logcat |
| 14:37:37.248 | +13.7 s | 一批 4 条 Worker/页面日志 | logcat |
| 14:37:39.597 起 | +16.1 s | 进入稳态：**每秒 3 次 RPC + 3 次 401 route-lane 回退** | `chromium: route lane refused ... 401`，第二次出现于 14:37:40.117、41.118… |

**结论（按实测贡献排序）**

1. **最慢环节是启动后 3.8–8.9 s 的 VFS 会话文件风暴**（约 1000 次单文件 HTTP 读取），约 5 秒；这是"20–30 秒才可用"的最大单一贡献项。
2. 其次是 WebView 初始化 + 页面/JS 首次装载（进程启动 → 首屏 HTML 约 2 秒，属于平台/框架固有成本）。
3. `vfs-image.tar.gz`（13.66 MB）首次读取发生在 +10.3 s；从 assets 读 + Worker gzip 解码的耗时未被单独打点（见"未测项"）。
4. 16 s 后进入每秒 3 RPC 的稳态轮询，不再阻塞首屏，但持续耗 CPU。

> 说明：`/api/vfs/file` 风暴发生在 Worker→宿主的 HTTP 通道上，**不出现在页面 CDP 的 `performance.getEntriesByType('resource')` 里**（见下），必须用 logcat 才能看到。

---

## 2. CDP 实测：资源、内存、DOM

页面 `performance.now() ≈ 591602 ms`（约 9.9 分钟）时采样；导航类型 `reload`。

| 指标 | 实测值 |
|---|---|
| `domInteractive` / `domComplete` / `loadEventEnd` | 113 / 943 / 943 ms |
| 资源条目数 | **250**（fetch 244、script 2、link 2、other 2） |
| 资源总量 | transfer **3,721,933 B** ≈ 3.55 MiB；encoded/decoded 各 3,646,933 B |
| 扩展名分布 | `.tmp` **196**、`.json` 43、`.js` 3、`.css` 2、`.yml` 2、`.yaml` 1、`.log` 1、`.svg` 1 |
| JS heap（`performance.memory`） | used 116 MB / total 116 MB / limit 1.13 GB（Chrome 上报为取整值；仅页面，不含 Worker） |
| DOM 节点 | 3931 |
| buffered longtask | 空（无法据此断言无卡顿） |
| 模型选择器状态 | trigger 4、menu 0、groups 0（采样时菜单关闭） |

**最大 / 最慢资源（页面侧）**

| 资源 | 大小 | 耗时 |
|---|---:|---:|
| `preview-app/assets/index-SXtlRrTo.js` | 1,210,519 B | 42 ms |
| `preview-app/assets/vendor-BbxlSmxu.js` | 742,681 B | 25 ms |
| `/api/vfs/manifest` | 146,490 B | **511 ms**（页面侧最慢） |
| `preview-app/preview/bootstrap-BT93IbZ7.js` | 42,103 B | 13 ms |
| `vendor-DV2921Zo.css` | 27,612 B | 21 ms |
| `sessions/*.tmp`（约 196 个） | 单个约 5–13.5 KB | 单个 10–23 ms |

**资产实存大小**：`vfs-image.tar.gz.bin` = 14,324,849 B（13.66 MB）；`pyodide.asm.wasm` = 9,597,892 B（9.15 MB，未确认启动路径是否加载）。

**缓存判定（静态 + 实测交叉）**：`LocalDshHost.kt:1845-1847` 的 `MAX_CACHED_ASSET_BYTES = 1 MB`、`MAX_CACHED_ASSET_TOTAL_BYTES = 8 MB`。
- `index-*.js`（1.21 MB）超过单文件上限 → **每次都重新读 assets**；
- `vendor-*.js`（742 KB）可命中缓存；
- `vfs-image.tar.gz.bin`（13.66 MB）被排除 → logcat 中 14:37:33.991 与 14:39:59.673 两次页面装载各读了一次。
- `loadStaticAsset` 已把"探测 open + 再 open 读取"合并为一次 open（`LocalDshHost.kt:637-650`），这处已是优化后状态。

---

## 3. 稳态 CPU 与轮询热点

### 3.1 CPU 采样（6 秒，pid 16662）

`/proc/16662/stat` 的 utime+stime 差值 = **384 jiffies / 6 s ≈ 64% 单核**。线程级 delta：

| 线程 | 6s jiffies | ≈ 单核占比 |
|---|---:|---:|
| `eek.dsh.android`（主线程） | 92 | 15.3% |
| `RenderThread` | 79 | 13.2% |
| `SensorsHandlerT` | 45 | 7.5% |
| `Chrome_InProcGp` | 38 | 6.3% |
| `Chrome_IOThread` | 34 | 5.7% |
| `VizWebView` | 26 | 4.3% |
| 其他（binder / JavaBridge / 池线程） | <15 合计 | <2.5% |

进程共 **68 线程**，VmRSS ≈ 373 MB。主线程 + 渲染/合成线程合计约 40% 单核；logcat 中伴随每秒一条 `[dsh-pet] … 小动作`，说明持续动画也在贡献渲染线程开销。**这是 6 秒快照，不代表最坏工况**（聊天流式输出、插件安装时可能更高）。

### 3.2 每秒 3 RPC（最大稳态热点）

- 注入脚本 `MainActivity.kt:777-782`：`setInterval(..., 1000)` → `wrapTransport()` + `pushSnapshot()`。
- `pushSnapshot()`（`MainActivity.kt:730-734`）并发发 3 个 RPC：`session.list`、`session.history`、`floatwindow.pendingPrompt`。
- Worker 侧 `transport/tunnel.ts:521-539`：`unaryApiLane` 默认 `route`，先走 route lane，收到 **401/403** 后打 `console.debug("route lane refused ... 401; answering on the direct lane")` 再走 direct lane。
- logcat 缓冲区跨 2.5 小时，但 `route lane refused` 集中在 14:37 启动后的约 13 分钟内，共 **2446 条 ≈ 3 条/秒**。即每个 RPC 多付一次失败请求 + 一次 console 输出。
- 虽然 `MainActivity.kt:758` 有 `signature` 门控（只在内容变化或 6 秒超时才 `post('floatwindow.session')`），**RPC 本身每秒照发**。
- 相关：`FloatWindowService.kt:135` 的原生 pulse 是为规避后台 WebView 定时器节流而设，不能简单删除，只能减频。

### 3.3 JS 周期任务（实测/静态）

| 位置 | 周期 | 实测/评价 |
|---|---|---|
| `ModelPickerStyleScript.kt:98` `setInterval(fixMenus, 600)` | 600 ms | 本次实测 `querySelectorAll('[class*=XgL0oq_menu]')` 平均 **0.68 ms**，一次等价 fixMenus 通过 **1.2 ms**（menu=0 时提前退出）。约 2 ms/s，空闲时开销低；另有 `MutationObserver` 监听 `style`/`class`，DOM 频繁变动时成本会上升。**不是首要瓶颈**。 |
| `UiLayoutFix.kt:508` `setInterval(sweep, 500)` | 500 ms | 永久运行；未单独测量。启动阶段 `UiLayoutFix.kt:520-525` 的 100 ms 启动轮询最多 100 次后清除，属短期。 |
| `WorkspaceUiSyncScript.kt:257-262` `poll(150)` @200 ms | 有界 30 s | 页面装载早期等待 transport/token；实测日志只有 `ensure/mkdir/legacy-mkdir` 三条，稳态不再轮询，可接受。 |
| `LoginScript.kt:24/89/113` | 多档 interval | 未测；仅在登录态激活，默认不是启动热点。 |
| `MainActivity.kt:1077` `dshAttachTimer` @50 ms | 有界 10 s（200 次） | 启动早期探测 boot recovery；短期。 |

### 3.4 Kotlin 线程 / 重复解压（静态）

- `LocalDshHost.kt:265-273`：启动线程，仅在无线调试已开时 `enableWirelessPrivileges(15s)` + `ensureInstalled`。
- `LocalDshHost.kt:275-290`：`dsh-wireless-pair-reaper` **每 3 秒**检查 `hasPrivilegedChannel()`，已提权时撤销配对通知并调 `ApkBuildToolchain.isInstalled()`；`isInstalled()` 只是文件检查（`ApkBuildToolchain.kt:29`），成本很低，但会持续唤醒。`ensureInstalled()` 有 60 秒重试节流和 `installing` 互斥（41-84 行），不会每 3 秒重解压。
- `LocalDshHost.kt:662-684`：5 秒调度器 tick（有事件才发 prompt），`DshHostEngine.kt:411-431` 的 state writer 是 `wait/notify` 事件驱动，**不是空转**。
- `LocalDshHost.kt:664-698`：ServerSocket accept 循环用 `newCachedThreadPool` 每请求一线程；1000 次/秒的 VFS 风暴会瞬时放大线程/日志开销（本次 `LocalDshHost` 对每个请求都打 `D` 级日志，5 秒内约 1079 行）。
- `PluginAutoAdapter.kt:801-891` 的 17+ 条改写规则（`adaptSources`）**只在插件安装路径调用**（210、352 行），`baseHomePatch()`（1810、1911-1922 行）也只在安装时读取 13.66 MB 镜像。**不在启动/首屏热路径**，不需要为启动性能改写它。
- 用户提到的"每次启动 packTar+gzip 14KB 能力段 + 7MB 持久化"：静态审查**未在启动路径确认**，见"未测项"。

---

## 4. 优化建议（按 ROI 排序）

> 以下均为**建议**，本次未实施。每条给出文件、改法、预期收益、风险。

### ROI 1 — 消除每秒 3 RPC 的 route-lane 401 往返（收益大 / 风险中低）

- 文件：
  - `MainActivity.kt:730-782`（注入的 float session tracker）
  - `deepseek-harness-master/.../packages/experimental/webworker-runtime/src/transport/tunnel.ts:521-539`
  - 关联 `bridge/FloatWindowService.kt:135`（原生 pulse 保留）
- 改法（任选组合，建议先 a 再 b）：
  - a. 在 Worker tunnel 配置里把 `session.list` / `session.history` / `floatwindow.pendingPrompt` 加入 `privilegedMethods`（或 `unaryApiLane: 'direct'`），让这三类方法首包就走 direct lane，不再先吃 401；同时给 route-lane 401 加**按方法缓存的短期直连标记**（token 到位后失效），避免每次都重试和打日志。
  - b. tracker 空闲时把 1000 ms 降到 2000–3000 ms；仅在 `signature` 变化、收到原生 pulse 或有 pending prompt 时全量取 3 个 RPC。保留 `window.__DSH_FLOAT_PULSE__` 以兼容后台节流。
- 预期收益：去掉约 3 次失败 HTTP + 3 次 console/秒（启动后 13 分钟内 2446 条），降低主线程与 Worker 开销、日志量和功耗；不改善首屏时间，但改善"运行起来后"的流畅度。
- 风险：`route` lane 有权限栅栏语义；必须确认这 3 个方法走 direct 仍带 `x-dsh-local-token`，且不绕过审批门禁。回归点：悬浮窗消息/标题/运行态、pending prompt 投递与 ACK、后台 pulse。

### ROI 2 — 抑制启动时约 1000 次 `/api/vfs/file` 单文件风暴（收益最大 / 风险高，需先定位）

- 现象：`14:37:27.319–32.410` 约 1079 次请求，路径集中在 `home/storages/session_projcache/sessions/*.tmp`。
- 改法方向（需先确认 Worker 侧具体读取者，本次未定位到 TS 源文件）：
  - 增加**批量读取**端点（一次返回 N 个 session 条目的内容/摘要），或让 `session.list` 只返回索引、会话正文按需取；
  - 对 `.tmp` 会话缓存做去重/合并（同一会话多个临时文件只取最新）；
  - 至少把这批读取从"每文件一次 HTTP"改成一次 RPC 携带多条。
- 预期收益：理论上可砍掉启动 5 秒左右的 1000 次请求和相应线程/日志开销；这是启动分解里唯一 5 秒级可压缩项。
- 风险：直接影响会话恢复、`session.history`、前端侧栏列表；必须先补测试再动。建议先用 CDP attach Worker 或加临时计时点定位读取者，不要盲改。

### ROI 3 — 大资产缓存策略（`LocalDshHost.kt:1845-1847`, `630-659`）（收益中 / 风险中）

- 改法：为 `vfs-image.tar.gz.bin`（13.66 MB）做**单条专用缓存**（进程内 LRU=1，APK 版本变化时失效），或在构建期把它从 assets 拆成可直接 mmap 的资源；同时把 `MAX_CACHED_ASSET_BYTES` 提到 ≥1.3 MB 以覆盖 `index-*.js`（1.21 MB）。不要简单把总上限提到 20 MB 常驻。
- 预期收益：页面/Worker 重新装载时省掉 13.66 MB assets 读取（本次两次装载间隔 2.5 分钟各读一次）和 1.21 MB JS 重读；对"切换会话/后台被杀后重载"的场景更有用。
- 风险：常驻堆增加约 14 MB（当前 VmRSS 373 MB，需评估低内存设备）；缓存失效逻辑必须绑定 APK 版本，否则用到旧 VFS 镜像。

### ROI 4 — 模型菜单轮询改为事件驱动（`ModelPickerStyleScript.kt:94-100`）（收益小 / 风险低）

- 改法：保留 `MutationObserver`；`setInterval` 改为"仅在检测到 menu 存在时启动、menu 消失后停止"，或降到 2 s 的兜底 tick。当前实测 menu=0 时单次 1.2 ms、约 2 ms/s。
- 预期收益：减少空转 DOM query + 样式比对，降低布局抖动；CPU 收益有限（<1% 单核量级），但改动小、易回归。
- 风险：WebView 不支持 anchor positioning，菜单定位依赖 observer + tick 双保险；不能移除 observer，且需验证菜单展开/收起/暗色主题/多 trigger（实测 4 个 trigger）。

### ROI 5 — 降低日志与巡检频率（收益小 / 风险低）

- `LocalDshHost.kt` 每请求 `D` 级日志：启动 5 秒产出约 1079 行，2.5 小时 logcat 达 52 MB。建议加 debug 开关或采样（如 1/16）日志；保留错误日志。
- `LocalDshHost.kt:275-290` 3 秒巡检改为 10–15 秒（配对通知撤销延迟几百毫秒到几秒可接受），或在确认无无线调试时直接停掉该线程。
- 预期收益：减少 logcat I/O 与日志缓冲压力，间接降低抖动；对启动时间影响较小。
- 风险：调试可观测性下降；需保留开关。

### 不建议优先做

- **改写 `PluginAutoAdapter` 的 17+ 规则**：静态确认只在插件安装路径执行，不在启动/Chat 热路径。
- **删掉 `FloatWindowService` 的原生 pulse**：它用于规避后台 WebView 定时器节流，删除会破坏悬浮窗刷新。
- **动 `DshHostEngine.stateWriterLoop` / `LocalDshHost` 的 5 秒调度器**：已分别是 wait/notify 与有事件才执行，不是空转。

---

## 5. 未测项 / 置信度说明

1. **无受控冷启动 A/B**：未 force-stop、未改设备设置；时间线来自自然 launcher 重启。首屏"用户可用"的精确时刻没有自动打点，16 s 后的稳态轮询只能作为下界参考。
2. **Worker 侧未 attach CDP**：页面 `performance.getEntriesByType('resource')` 不含 Worker 的 `/api/vfs/file` 与 `vfs-image.tar.gz` 请求；这两者只有 logcat 时间戳与 assets 文件大小，**解码/解压耗时未直接测量**。
3. **JS heap 仅页面**：`performance.memory` 为 Chrome 取整值（total 恰等于 used），Worker heap 未测；Native/渲染内存只看到 VmRSS ≈ 373 MB 快照。
4. **longtask 观察器返回空**：不能据此断言无 jank；需要更长的 PerformanceObserver 采样。
5. **CPU 为 6 秒快照**：64% 单核包含 pet 动画、悬浮窗轮询、WebView 合成；未覆盖流式回答、插件安装、模型切换等重负载。
6. **手机 `ZY32MZXR7D` 离线**：平板数据不能代表手机（不同芯片/OEM 节流策略）。
7. **"14KB 能力段 + 7MB 持久化 packTar+gzip"**：本次静态审查未在启动路径定位到；`PluginAutoAdapter.baseHomePatch()` 只是安装时读完整镜像。是否每次启动重打包**未验证**，需单独专项。
8. **pyodide 9.15 MB WASM**：确认资产存在，但本次页面资源清单中未出现；未测 Python 运行时触发路径。
9. **用户感知的 20–30 秒**：可能还包含网络/LLM 首 token、模型菜单与设置加载；本次只覆盖"进程启动 → 页面装载 → 稳态轮询"，未测网络与模型响应。

---

## 附：本次使用的只读命令/工具

- `adb -s 20042969 devices -l` / `logcat -d -v threadtime` / `shell cat /proc/16662/stat`、`cat /proc/16662/status`、`cat /proc/16662/task/*/stat`
- CDP：`http://127.0.0.1:9222/json/list` + `Runtime.evaluate`（临时脚本置于系统 temp，未落库到项目）
- 静态：`_tools/AUDIT_MASTER.md`、`LocalDshHost.kt`、`MainActivity.kt`、`ModelPickerStyleScript.kt`、`WorkspaceUiSyncScript.kt`、`UiLayoutFix.kt`、`ApkBuildToolchain.kt`、`PluginAutoAdapter.kt`、`DshHostEngine.kt`、`transport/tunnel.ts`
