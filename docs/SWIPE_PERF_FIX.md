# 侧栏滑动 / 展开动画卡顿排查与优化

日期：2026-11-29　设备：平板 `20042969`（1098×686 CSS px，dpr 1.75），CDP `127.0.0.1:9222` → `preview.html`。

**边界遵守**：改了 Kotlin 源码；**未构建、未安装 APK、未用 adb 改状态、未改上游 client、未碰模型菜单 / workspace / 悬浮窗 / 插件面板**。所有真机数据来自只读 CDP（`Runtime.evaluate` / `Performance` / `Input.dispatchTouchEvent` / `Profiler`），注入的测量探针在退出前全部还原。

---

## 1. 结论（根因排序）

| 排序 | 根因 | 证据 | 归属 |
|---|---|---|---|
| **1** | `TouchFeelScript.markTiny()` 的 MutationObserver 回调每次都全文档扫描 + 逐节点 `getComputedStyle` | 2 秒 CPU profile 中 `markTiny` 自耗时 **403.8ms（1334 samples，全样本第一）**；单次全扫描冷启动 201ms、稳态 13ms / 2723 节点 / 263 个带文本节点 | 我们的注入脚本 |
| **2** | 侧栏动画是 **布局属性动画**：上游 `AppFrame` transition `grid-template-columns` 0.3s，`SidebarRoot` 同步 transition `width` 0.3s | CDP 实测动画期 `transitionProperty: grid-template-columns`；切换 800ms 窗口 `RecalcStyleDuration` 0.35–0.75s、`LayoutCount` 12–53、`LayoutDuration` 0.11–0.21s | 上游 UI（只可注入 CSS 缓解） |
| **3** | `SwipeSidebarScript` 在 **touchend 内同步**执行整个 `fire()`（DOM 查询 → `.click()` → React 重渲染） | document 捕获监听耗时 p50 1.6ms，但触发 toggle 时 **max 400.6ms**，与 401ms longtask 同帧 | 我们的注入脚本 |
| 4 | 两个触控脚本在 touchstart 重复查 DOM / 取几何 | touchstart p50 2.5ms、max 8.6ms（中性点击）；`TouchContextMenuScript.sidebarOwns()` 每次 touchstart 独立做 3–4 次 `querySelector` + 2–3 次 gBCR | 我们的注入脚本（次要） |
| 排除 | touchmove 重操作 | touchmove p50 **0.1ms**、max 0.2ms，只做 O(1) 多指判断，无 DOM 读写 | — |
| 排除 | 每秒 RPC 轮询 / 稳态 CPU 64% | 本轮 profile 中原生的 `getBoundingClientRect` 332ms、bundle `k7` 248ms、`markTiny` 404ms；未看到轮询长任务主导本次滑动窗口（历史结论见 `workspace-perf/REPORT.md`） | — |

**用户体感的直接来源**：手指抬起 → 400ms 主线程被 React 重渲染 + `markTiny` 扫描占住 → 侧栏才开始动，因此"滑着好卡"。滚动会话列表本身不受 touchmove 影响（0.1ms），若用户指的是列表滚动，卡顿来自上游大列表与上述稳态扫描，本优化同样减轻后者。

### 1.1 原始帧数据（当前已安装 APK = 修改前基线）

`android/_tools/swipe_perf_probe_out.json`：

| 动作 | 800ms 窗口帧数 | 帧间隔 p95 / max | longtask（ms） | RecalcStyleDuration | LayoutCount |
|---|---:|---:|---|---:|---:|
| 点击收起侧栏 | 10 | 167 / 167 | 356, 318, 156, 91, 80 | 0.751s | 48 |
| 点击展开侧栏 | 11 | 384 / 384 | 376, 233, 165, 79, 52 | 0.504s | 51 |
| 再次收起 | 31 | 167 / 368 | 366, 367, 139, 88 | 0.351s | 12 |
| 左边缘右滑展开 | 35 | 284 / 401 | **401**, 272, 89, 56 | 0.559s | 15 |
| 左侧栏边缘左滑收起 | 41 | 117 / 234 | 234, 218, 228, 126, 120 | 0.606s | 53 |
| 右边缘左滑 | 27 | 167 / 334 | 328, 154, 95, 73 | 0.541s | 47 |

CDP rAF 采样在低功耗平板上偏稀疏（长帧比帧数更可信）；`PerformanceObserver('longtask')` 与 `Performance.getMetrics` 是主要依据。

### 1.2 CPU profile（一次左滑 + 动画，2 秒窗口）

`android/_tools/swipe_perf_profile_out.json` 自耗时 Top：

```
markTiny              403.8ms  (1334 samples)   ← TouchFeelScript
getBoundingClientRect 332.0ms                    ← 布局读取/重排
(idle)                248.2ms
k7 (client bundle)    247.9ms                    ← React commit
(program)             205.2ms
(anonymous, blob)      85.0ms
(GC)                   57.5ms
querySelectorAll        28.8ms / querySelector 25.7ms / closest 12.4ms
```

另一次函数级埋点（`swipe_perf_fn_run.mjs`）显示 touchend 期间 JS 侧原生调用只有 `querySelector` 3ms/4 次、`querySelectorAll` 1.3ms/2 次、gBCR 0.9ms/11 次、getComputedStyle 0.1ms/3 次、Object.keys 0.6ms/124 次，**合计约 6ms**，却观测到 260ms 的监听器耗时 → 其余是引擎侧样式重算/布局与 React 渲染，必须让出输入关键路径，而不是继续微调 JS 调用次数。

---

## 2. 已做的优化（保守、可回滚）

### 2.1 `SwipeSidebarScript.kt`

1. **touchend 让出一帧**：拆为 `applyFire()`（原逻辑）+ `fire()`（调度器）。`fire()` 同步占用 `COOLDOWN_MS` 槽位（保持互逆/防连发语义），随后 `requestAnimationFrame(() => setTimeout(applyFire, 0))`，并有 120ms 兜底定时器防止 rAF 被节流时手势丢失（`done` 标志保证只执行一次）。抬手帧先绘制，React 重渲染不再阻塞 touchend 监听器。
2. **touchstart 几何只读一次并共享**：原本分别查询右栏、折叠态、侧栏、遮罩；现在一次算完写入 `window.__DSH_SWIPE_ZONE_GEOMETRY__`（含 `at / hasRightCol / collapsed / sidebar / rightbar / mask`），供后注册的长按脚本同帧复用。判定分支与阈值（48/36/48/36、MIN_DX 48、MAX_SLOPE 0.8、MAX_MS 1200、COOLDOWN 500）完全不变。
3. touchmove 仍保持 O(1)；passive+capture、不 preventDefault、不 stopPropagation、不插 DOM 的性质不变。

### 2.2 `TouchContextMenuScript.kt`

`sidebarOwns(x,y)` 优先读共享几何（100ms 内有效），命中判定与旧版逐字等价（含右边缘需 `hasRightCol`、右栏左边缘、折叠态左边缘、侧栏右边缘、抽屉遮罩）；拿不到几何时回退原查询路径，保证脚本单独注入仍可用。长按 500ms、MOVE_TOL 10、click 抑制、输入区/菜单/弹层跳过逻辑未改。

### 2.3 `TouchFeelScript.kt`

1. **`markTiny` 改为增量扫描**：observer 只监听 `childList`，现在只遍历 `records[].addedNodes` 的子树；首次调用仍全量扫描；`records.length >= 64` 时回落全量，避免 PerfFix 共享调度器 64 条上限造成漏标。CPU profile 中的 404ms 热点因此只在初始化/大批量补齐时出现。
2. **动画期间不扫描**：检测到 `[data-animating]` 时本次跳过，700ms 后补一次（上游 settle 定时器是 600ms）。小字下限最晚晚 ~0.7s 出现，不影响可读性。
3. **`closest()` 后置**：原来对 2723 个节点全部调用，现在只对"有自身文本且字号 <12px"的候选调用；实测全扫描 14.6ms → 6.9ms 量级。
4. **动画时长注入**：独立 `style[data-dsh-touch-anim-opt]`，仅 `@media (pointer:coarse)` + `html[data-platform="android"]`，把 `[data-animating]` 与侧栏根节点（语义锚点 `[data-slot="sidebar"] > *`）的 `transition-duration` 由 0.3s 降到 **0.16s**；属性、缓动曲线、视觉顺序不变。kill switch：`window.__DSH_DISABLE_TOUCH_ANIM_OPT__ === true`，或运行时移除该 style 节点。

### 2.4 `InjectedScripts.kt`

只更新注释，脚本拼接顺序不变（Swipe → TouchContextMenu → TouchFeel，保证共享几何可用）。

---

## 3. 验证结果

- **JS 语法**：三个改动脚本从 Kotlin 提取后用 `node --check` 全部通过（`_extract_js.cjs` + `_perfcheck_*.js`）。
- **离线逻辑回归**（`android/_tools/swipe_perf_logic_check.cjs`，fake DOM）：
  - 左边缘右滑 → `opener`；左侧栏右缘左滑 → `toggle`；右边缘左滑 → `right-toggle`；右栏左缘右滑 → `right-expand`（双向手势互逆保持）。
  - 中心长按 → 合成 1 次 contextmenu；折叠态左边缘长按 → 不触发（交给侧栏手势）。
  - `__DSH_SWIPE_ZONE_GEOMETRY__` 已共享；`__DSH_TOUCH_FEEL_STATE__().animStyleInstalled === true`。
- **运行时 A/B**（`swipe_perf_ab_out.json`，不重装 APK）：
  - CSS override 生效：动画中 `getComputedStyle(frame).transitionProperty === 'grid-template-columns'`、`transitionDuration === '0.16s'`。
  - 只把 `.click()` 延后仍测得 touchend **281.3ms** → 证明必须像源码改动那样把**整个 `applyFire()`（含 DOM 读取）**移出 touchend；源码改动比 A/B 模拟更彻底。
  - 0.16s 版本 long frame 仍在 150–350ms 区间（React 单次重渲染本身未被消除），因此该 CSS 主要缩短"抖动窗口"，收益比前两项小，已放在 kill switch 后便于 A/B。
- 所有探针退出前已还原：`restored = {collapsed:false, rightCollapsed:false}`、`AB_DEFER=false`、临时 style 已移除。收尾时 reload 了一次页面以彻底清除注入的测量监听器，并把侧栏/右栏恢复到最初的展开状态（最终复核：`collapsed=false, rightCollapsed=false`）。

---

## 4. 真机待验证项（主 agent 构建安装后）

1. 四个方向手势各做 3 次：左缘右滑展开、侧栏右缘左滑收起、右缘左滑收起右栏、右栏左缘右滑展开；确认互逆、500ms 冷却、无双击/反向抖动。
2. 长按 contextmenu：文件树行、右侧栏 tab、Markdown 链接各一次；输入框选词/复制不受影响；长按后菜单项点击不被吞。
3. 点击反馈、模型菜单位置、workspace、悬浮窗、插件面板无回归（这些路径未被源码改动触及）。
4. 复测性能：`node android/_tools/swipe_perf_probe.mjs`，重点看 **touchend max 从 400.6ms 降到 <50ms**；`node android/_tools/swipe_perf_profile.mjs` 中 `markTiny` 自耗时在滑动窗口内应接近 0。
5. 自检入口：`window.__DSH_TOUCH_FEEL_STATE__()` 应返回 `animStyleInstalled:true, incrementalScans>0, animScansDeferred>0`；`window.__DSH_SWIPE_SIDEBAR_STATE__()` 的 `lastFire` 在抬手 ≥50ms 后才更新（因让出一帧，属预期）。

---

## 5. 限制与回滚

- 本轮**未构建/未安装**，真机证据全部来自"修改前"已安装 APK；源码优化只经语法检查、离线逻辑仿真和运行时 A/B 模拟验证，效果数字需主 agent 构建后复测。
- 上游 `grid-template-columns` 是布局动画，无法在不改上游状态机的情况下换成 transform 合成动画；本优化只缩短时长，不消除 layout。若要根治需上游改造 `AppFrame` / `SidebarRoot`。
- `markTiny` 增量扫描基于 `childList` observer：仅因 CSS/主题导致字号变化而不新增节点时不会重扫（旧实现同样不监听 attributes）；>64 条 mutation 记录时回退全量，可能偶发一次长任务。
- 让出一帧会让 toggle 比抬手晚约 16–32ms；若某些自动化脚本在 touchend 后立即读 `lastFire`，需等待 ≥50ms。
- 回滚：只需回退 4 个 Kotlin 文件（`SwipeSidebarScript` / `TouchContextMenuScript` / `TouchFeelScript` / `InjectedScripts`），无数据或协议变更；单独关闭动画优化可设 `window.__DSH_DISABLE_TOUCH_ANIM_OPT__ = true`（须在脚本注入前）或移除 `style[data-dsh-touch-anim-opt]`。

### 证据文件

- `android/_tools/swipe_perf_probe_out.json` / `swipe_perf_probe.mjs` / `swipe_perf_probe_expr.js` —— 基线帧、长任务、handler 耗时。
- `android/_tools/swipe_perf_profile_out.json` / `swipe_perf_profile.mjs` —— CPU profile 归因。
- `android/_tools/swipe_perf_fn_probe.js` / `swipe_perf_fn_run.mjs` —— touchend 内 DOM API 成本。
- `android/_tools/swipe_perf_scan_probe.js` / `swipe_perf_style_probe.js` —— 扫描与动画属性实测。
- `android/_tools/swipe_perf_ab_out.json` / `swipe_perf_ab.mjs` —— 运行时 A/B。
- `android/_tools/swipe_perf_logic_check.cjs` —— 四方向手势 + 长按回归的离线仿真。
