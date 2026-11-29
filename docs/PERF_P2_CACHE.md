# P2 性能优化交付：大资产单条专用缓存 + 模型菜单轮询事件化

- 日期：2026-11-29
- 范围：仅改源码，未构建、未安装 APK、未执行 adb（构建/真机验证由主 agent 统一进行）。
- 依据：`_tools/PERFORMANCE_AUDIT.md` 的 ROI ③（大资产缓存）、ROI ④（模型菜单轮询事件化）。
- 文件边界：只改
  - `app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt`
  - `app/src/main/java/ai/deepseek/dsh/android/host/ModelPickerStyleScript.kt`
  - 未改 `MainActivity.kt`、Worker `tunnel.ts`、插件/悬浮窗/workspace 文件；无需改其他文件。

---

## 1. 改动

### 1.1 LocalDshHost.kt — 大资产单条专用缓存

1. **普通小资源单文件上限 1 MiB → 1.5 MiB**
   - `MAX_CACHED_ASSET_BYTES = 1536 * 1024`。
   - 目的：覆盖 `index-*.js`（实测 1,210,519 B ≈ 1.15 MiB），使其进入既有 `staticAssetCache`，重载时不再重读。
   - 总量上限 `MAX_CACHED_ASSET_TOTAL_BYTES = 8 MiB` **保持不变**，小缓存仍是有界 LRU-ish（putIfAbsent + 容量门槛）。

2. **新增大资源“单槽”专用缓存**
   - 新增 `LargeAssetEntry(stamp, path, asset)`、`@Volatile largeAssetCache`、`largeAssetLock`、`apkStamp`（`longVersionCode@lastUpdateTime`，绑定 APK 版本，升级后失效）。
   - 新增 `MAX_LARGE_ASSET_BYTES = 16 MiB`。
   - `isLargeAssetPath(path)` 只识别 `vfs-image.tar.gz` 路径（审计中 13.66 MB 的 `vfs-image.tar.gz.bin`），避免把任意大文件常驻。
   - `loadStaticAsset()` 拆成“查缓存快路径 + `readStaticAsset(path, large)`”：
     - 小资源：原逻辑完全不变（候选优先级、一次 open 读取、`putIfAbsent`、字节记账）。
     - 大资源：走**双检锁** `synchronized(largeAssetLock)`，命中直接返回；未命中才读 assets，读到后写入单槽。页面与 Worker 在 125 ms 内几乎同时请求镜像时，只读一次 assets（原实现会各读一次 13 MB）。
     - 单槽只保留最近一条大资源（LRU=1），内存有界；缓存键含完整 `path` 与 APK stamp，保证语义一致与失效正确。
   - HTTP 响应仍由 `send()` 统一带 `Cache-Control: no-store`，浏览器侧缓存语义未变。

### 1.2 ModelPickerStyleScript.kt — 轮询事件化

1. `fixMenus()` 增加 `menusPresent` 状态：每次执行先置 false，`querySelectorAll('[class*=XgL0oq_menu]')` 后按命中数置 true/ false。**菜单定位/锚点修复/groups static 归位/暗色触发器样式的原有代码一行未动**。
2. `schedule()` 中永久的 `setInterval(fixMenus, 600)` 改为自管理 ticker：
   - `MutationObserver` 回调改为 `onMutation()` = `fixMenus()` + `syncTicker()`，仍是主驱动（菜单 childList / style / class 变化立即修复）。
   - `syncTicker()`：仅当 `menusPresent` 为 true 时启动 600 ms 兜底 tick；为 false 时 `clearInterval` 停表。
   - tick 内再次 `fixMenus()` 并在菜单消失后兜底停表。
   - 兜底保留的原因：WebView 无 CSS anchor positioning，上游可能用 rAF/transform 挪菜单而不产生可观察属性变化，审计明确要求 observer + tick 双保险，不能删 observer。

---

## 2. 预期收益

| 项 | 改前 | 改后 | 依据 |
|---|---|---|---|
| `vfs-image.tar.gz.bin`（13.66 MB） | 每次页面装载各从 assets 读一次（审计见 14:37:33.991 与 14:39:59.673 两次） | 进程内只读一次，后续命中内存单槽 | 单槽缓存 + APK stamp |
| 近乎并发的两次镜像请求（14:37:33.866 / 33.991，间隔 125 ms） | 双读 ~27 MB assets | 双检锁收敛为单次读 | synchronized 双检 |
| `index-*.js`（1.21 MB） | 超 1 MiB 上限 → 每次重读 | 进入小缓存，重载命中 | 上限提至 1.5 MiB |
| 模型菜单空闲轮询（menu=0） | 永久 600 ms tick，约 1.2 ms/次、~2 ms/s | 菜单关闭时 0 tick；菜单打开期间才 600 ms | ticker 自管理 |

- 对“切换会话 / 后台被杀后重载 / 二次装载”场景收益最明显；对首次冷启动的首屏时间无改善（首次仍要读一次 assets）。
- 菜单项 CPU 收益量级很小（<1% 单核），主要是降低空转 DOM 查询与样式比对；改动小、易回归。

---

## 3. 内存风险（重点）

- **常驻堆增量**：`vfs-image` 13.66 MB + `index-*.js` 1.21 MB ≈ **+14~15 MB**（相对改前：这两者此前是请求时临时分配、用完即 GC，不常驻）。
- 当前设备 VmRSS ≈ 373 MB（审计快照），改后稳态约 **~388 MB**；进程总堆受 Android 低内存阈值约束，需在低内存设备（离线手机 `ZY32MZXR7D`）复核。
- 单槽缓存无时间淘汰，只在 APK 版本变化或进程重启时失效；这是**有界固定成本**（1 条大资源 ≤16 MiB），不会无限增长。小缓存总量仍 ≤8 MiB。
- 读取期瞬时：`readBytes()` 分配一个大 ByteArray 并直接作为缓存条目持有，无额外拷贝；双重请求经锁收敛后不存在两份 13 MB 并存。
- 若低内存设备出现压力，回滚/降级路径：把单槽上限调小、改为磁盘缓存或构建期拆出 mmap 资源（不在本次范围内）。
- **APK 版本失效**：`apkStamp = longVersionCode@lastUpdateTime`；升级/覆盖安装会重启进程并重建 stamp，避免使用旧 VFS 镜像。异常取不到版本时用 `"unknown"` 兜底（仍按 path 命中，不影响 correctness，仅跨版本语义退化到进程重启才失效）。

---

## 4. 回滚

仓库非 git 目录，按以下精确回退（或主 agent 用版本控制恢复）：

- **LocalDshHost.kt**：
  1. `MAX_CACHED_ASSET_BYTES` 改回 `1 * 1024 * 1024`；删除 `MAX_LARGE_ASSET_BYTES`。
  2. 删除 `LargeAssetEntry`、`largeAssetCache`、`largeAssetLock`、`apkStamp`、`isLargeAssetPath`。
  3. `loadStaticAsset(path)` 恢复为单函数（原 630–660 行内容）；删除 `readStaticAsset`。
  4. 参考基线 `_tools/perf-kotlin/baseline/LocalDshHost.kt`（注意该基线可能含 P1 之前的其他改动，仅取缓存段作为对照）。
- **ModelPickerStyleScript.kt**：
  1. 删除 `menusPresent` 及 `fixMenus()` 内的两处赋值，恢复 `Array.prototype.forEach.call(document.querySelectorAll('[class*="XgL0oq_menu"]'), ...)` 单行形式。
  2. `schedule()` 恢复为 `new MutationObserver(fixMenus)` + `setInterval(fixMenus, 600)` + `fixMenus()`；删除 `stopTicker` / `syncTicker` / `onMutation` / `ticker` / `TICK_MS`。

---

## 5. 真机待验证项（主 agent 统一构建/安装/adb）

1. **缓存命中日志/计时**：两次页面装载 `vfs-image.tar.gz` 与 `index-*.js`，确认第二次不再产生 assets 读取；可临时在 `readStaticAsset` 加一次性计数日志验证后移除。
2. **双检锁效果**：确认 logcat 中近乎并发的两条镜像请求只触发一次读（无 13 MB 重复读）。
3. **APK 升级失效**：覆盖安装新版本后确认用的是新 assets（stamp 变化生效），无旧 VFS 镜像残留。
4. **低内存设备**：在手机 `ZY32MZXR7D` 上看 VmRSS / 低内存杀进程阈值，确认 +14~15 MB 常驻可接受。
5. **模型菜单回归（必须全过）**：
   - 两级菜单定位（trigger 上方、宽度贴合、不被压成 9px）；
   - 锚点修复（left/top 计算与屏幕边界 `max(12, ...)`）；
   - groups 归位 `position:static`（文字落在白底卡片内，不漂浮）；
   - 暗色主题下触发器 remain 中性半透明、`color:inherit`；
   - 多 trigger（审计实测 4 个 trigger）逐一展开/收起；
   - 菜单打开期间 600 ms 兜底 tick 生效（rAF/transform 挪动后能复位）；菜单关闭后 ticker 停止（可临时埋 `setInterval` 计数验证）。
6. **回归语义**：`Cache-Control: no-store` 仍在；HEAD 请求、候选 `.bin/.gz` 回退、MIME 判定未变。

---

## 6. 交付状态

- 源码改动已完成且仅落在上述两个文件；未构建、未安装、未 adb。
- 未发现“必须改其他文件”的情况，无越界改动。
- 需主 agent 统一构建后按第 5 节做真机验证与 A/B 对比。
