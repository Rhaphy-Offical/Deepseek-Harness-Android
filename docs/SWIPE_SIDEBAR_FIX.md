# 滑动展开侧边栏 —— 真机不生效的修复报告

日期：2026-11-29
边界：**仅改 Kotlin 源码 + 本报告。未构建、未安装 APK、未 adb 改状态、未改 GitHub。**
CDP 只做了只读 DOM 观察、隔离世界（isolated world）脚本验证与 `Input.dispatchTouchEvent` 触摸回放；
验证后已 `Emulation.clearDeviceMetricsOverride` 恢复平板原视口/侧栏状态。

---

## 1. 结论：为什么不生效

CDP 自检 `injected:true` 只证明脚本进了页面，**不能证明手势判定通过**。逐层排查后确认三个真实缺陷：

### 1.1 主因：抽屉模式下侧栏自己是 `role="dialog"`，被误判成“模态弹窗”（全部手势被拒）

在平板用 `Emulation.setDeviceMetricsOverride` 模拟手机（412×820，dpr 2.5）后实测：

```
state: collapsed=true, drawer=true
frame attrs: data-rightbar-collapsed=true, data-sidebar-collapsed=true, data-sidebar-drawer=true
[data-sidebar-opener] rect [12,11,28,28] visible
侧栏面板: <div class="pHLXHW_root pHLXHW_quietBars" style="width:280px"
          role="dialog" data-shortcut-modal="sidebar" aria-label="导航" ...>
```

旧 `activeModal()` 把**任何可见的 `[role=dialog]`** 当成有模态弹窗。于是：

- 抽屉**展开**后侧栏 dialog `visibility:visible` → 收起手势被拒；
- 视口切换 / 抽屉动画期间，侧栏 dialog 在滑出过程中 `visibility` 还是 `visible` → 呼出手势被拒
  （第一次抽屉实验：切到手机视口后立即回放， `lastToggleAt` 完全没变；等 1.6s 稳定后再回放才成功 —— 这就是“时灵时不灵”的来源）；
- `blockedTarget()` 里的 `[role="dialog"]` 同样拒绝从侧栏内部起手的收起手势。

对照实验（模拟手机，稳定状态，旧脚本）：

```
T0  collapsed=true   modal=[{vis:false, cv:hidden, rect:[-280,280]}]
    左边缘右滑(10,300 → 150,303) → collapsed=false, lastToggleAt 更新   ✅ 能开
T1  collapsed=false  modal=[{vis:true, cv:visible, rect:[0,280]}]
    侧栏右边缘左滑(274,300 → 124,300) → collapsed 仍 false, lastToggleAt 不变 ❌ 关不掉
```

### 1.2 次因：140ms “补一次 toggle” 会造成净零效果

旧 `fire()` 点击可见按钮后 140ms 再比对折叠态，若上游 React 异步刷新尚未完成就补调 `reactToggle()`，
两次 toggle 互相抵消 → 用户体感“滑了完全没反应”。真机/低端机更容易命中。

### 1.3 可用性：阈值过严 + 监听在冒泡阶段

- `OPEN_EDGE=28` CSS px：Android 左边缘系统返回手势与手指起手误差会吃掉大半条窄带；
- `MIN_DX=56` / `MAX_SLOPE=0.65` / `MAX_MS=900`：快速小幅度斜滑常被判失败；
- 监听注册在 document **冒泡**阶段：上游任何 target/bubble 的 `stopPropagation()` 都能吞掉手势。

### 1.4 排除项（确认不是这些原因）

- 触摸事件确实到达 document：capture 探针记录到完整 `touchstart/6×touchmove/touchend`，`identifier`、`clientX` 正常，无 `preventDefault`。
- `collapsed()`/`drawer()` 检测正确：属性是“折叠/抽屉时才出现”，展开态无 `data-sidebar-collapsed`，自检 `collapsed:false` 与 DOM 一致。
- `activeModal` 里的 `[data-modal-autofocus]` 误用上一轮已规避；设置弹窗是 `data-shortcut-modal="settings"`，与侧栏的 `="sidebar"` 不同，可精确区分。
- 横向滚动排除、长按脚本 `TouchContextMenuScript` 的 `sidebarOwns()` 区域与旧阈值一致，不是拦截源。

---

## 2. 改了什么

### `app/src/main/java/ai/deepseek/dsh/android/host/SwipeSidebarScript.kt`

1. **精确排除侧栏自身 dialog**：新增 `isSidebarPanel(el)`（匹配 `[data-shortcut-modal="sidebar"]` 或 `[class*="sidebarCol"],[data-slot="sidebar"]`）。
   - `activeModal()` 跳过侧栏面板；settings / 图片查看器 / 插件 dialog 仍照常阻挡。
   - `blockedTarget(t, allowSidebarPanel)`：收起手势从侧栏内部起手时放行侧栏自己的 dialog；表单/菜单/真正弹窗/拖拽手柄仍阻挡。
2. **冒泡 → 捕获阶段**：4 个 touch 监听都用 `{passive:true, capture:true}`；仍不 `preventDefault` / `stopPropagation`，不改 DOM/CSS。
3. **删除 140ms 补刀**：点到可见的 opener/toggle/mask 就信任它；只有找不到可点击元素时才走 React fiber 兜底，消除“开完又关”的净零。
4. **放宽真机阈值**：`OPEN_EDGE 28→48`（等于折叠 rail 宽度）、`CLOSE_EDGE 30→36`、`MIN_DX 56→48`、`MAX_SLOPE 0.65→0.8`、`MAX_MS 900→1200`；cooldown 仍 500ms。
5. **只读诊断**：`__DSH_SWIPE_SIDEBAR_STATE__()` 新增 `lastFire`（时间/方向/触发途径）、`lastReject`、最近 16 条 `log`（如 `start:open` / `fired:opener` / `modal` / `short-dx`），便于下次真机一键定位。
6. **共享区域**：`window.__DSH_SIDEBAR_SWIPE_ZONE__ = {openEdge, closeEdge}`，供长按脚本读取。

### `app/src/main/java/ai/deepseek/dsh/android/host/TouchContextMenuScript.kt`

- `sidebarOwns()` 不再硬编码 28/30，改为读 `__DSH_SIDEBAR_SWIPE_ZONE__`（缺省 48/36）；自检状态也暴露该区域。
- 注入顺序中 SwipeSidebarScript 在前，共享值可用；两脚本仍互不 preventDefault，按起手区域分流，不冲突。

`InjectedScripts.ALL` 注入顺序未改动。

---

## 3. CDP 验证证据（本次，未构建新 APK）

方法：把**修复后的 JS**从 Kotlin raw string 抽出（`node --check` 通过，9246 字节），
通过 `Page.createIsolatedWorld` 注入到当前页面隔离世界执行；主世界仍是旧脚本。
为排除旧脚本干扰，起手点选在**旧脚本会拒绝**的位置（x=40 > 旧 28；抽屉展开时旧 activeModal 必拒）。

```
NEW_STATE_INIT {"injected":true,"openEdge":48,"closeEdge":36,"minDx":48,
  "maxSlope":0.8,"maxMs":1200,"collapsed":false,"drawer":false,"lastFire":null}

-- 平板 grid 折叠态（先点 toggle 收起；col 宽 56, aria=打开侧边栏）--
左边缘右滑 (40,300) → +130px：
  new: lastFire={close:false, via:"toggle"}, log=["start:open","fired:toggle"]
  old: lastToggleAt 未变（证实旧脚本在此起手点会拒绝）
  DOM: collapsed=false, col=280, aria=收起侧边栏                         ✅

-- 模拟手机抽屉态（412×820, dpr2.5, dpr 切换后等 1.6s）--
collapsed=true, drawer=true, opener rect [12,11,28,28]
左边缘右滑 (40,300) → +140px：
  new: lastFire={close:false, via:"opener"}, log=["start:open","fired:opener"]
  old: lastToggleAt 未变
  DOM: collapsed=false, drawer=true, col 从 -280 移到 0                  ✅

-- 抽屉展开态收起（从侧栏内部 x=150,y=300 左滑 120px）--
  new: lastFire={close:true, via:"toggle"}, log=["start:close","fired:toggle"]
  old: lastToggleAt 未变（旧脚本被侧栏 role=dialog 拒绝）
  DOM: collapsed=true, drawer=true, col x=-280                           ✅
```

补充：x=274（侧栏最右 4px 滚动条区）回放时 **DOM 完全收不到 touch 事件**（capture 探针为空），
属于 WebView 原生滚动条命中吞事件，脚本层无解；侧栏内往里几像素起手正常。

验证结束后恢复：`Emulation.clearDeviceMetricsOverride` → 平板回到 1098×686、`collapsed:false, drawer:false`。

---

## 4. 真机待验证项（主 agent 构建安装后）

1. **手机横屏 / 竖屏抽屉态**：从屏幕左边缘（约 48 CSS px 内）右滑 → 抽屉滑出；从抽屉内侧往左滑 → 收回。
2. **手机横屏 grid 态**（CSS 宽 768~1024，侧栏为 56px rail）：同一手势能从 rail 展开到 280px。
3. **旋转 / 分屏跨越 768px 断点**：切换后立刻滑动（修复了旧版动画期 `activeModal` 误判）。
4. **快速连续滑动**：cooldown 500ms + 去掉补刀后，不应出现“展开又立刻收起”。
5. **回归**：纵向滚动、代码区/表格横向滚动、模型菜单、设置 dialog、悬浮窗、插件面板、会话列表长按菜单不受影响。
6. CDP 现场若再报问题，直接读 `__DSH_SWIPE_SIDEBAR_STATE__().lastFire / lastReject / log` 定位。

---

## 5. 限制

- 仍是“松手后一次性 toggle”，不是跟手拖拽动画；过渡由上游 CSS 提供。
- 只识别边缘起手；屏幕中间横扫不呼出侧栏（按原需求）。
- 侧栏最右侧约 4px 滚动条区起手，WebView 不派发 touch 事件；请从侧栏内稍靠左处起手（抽屉模式下遮罩覆盖全屏，任意非滚动条位置都可）。
- Android 系统级左边缘返回手势若优先消费触摸，WebView 层无法绕过。
- React fiber 兜底仍依赖 `__reactFiber*` / `memoizedProps.toggleSidebar`；正常点击路径不依赖它。
- 本次未构建/未安装，修复仅在 CDP 隔离世界验证；真机手感需主 agent 统一构建后确认。

---

## 6. 改动文件

- `android/app/src/main/java/ai/deepseek/dsh/android/host/SwipeSidebarScript.kt`（重写手势脚本）
- `android/app/src/main/java/ai/deepseek/dsh/android/host/TouchContextMenuScript.kt`（共享阈值，避免长按抢边缘手势）
- `android/_tools/SWIPE_SIDEBAR_FIX.md`（本报告）
