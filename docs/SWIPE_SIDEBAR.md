# 主界面滑动呼出侧边栏 —— 源码实现报告

日期：2026-11-29
边界：仅改 Kotlin 源码 + 本报告；**未构建、未安装 APK、未用 adb、未改 GitHub**。
CDP 仅用于只读 DOM / React fiber 观察（`_tools/touch_run.mjs`，端口 9222 已转发）。

---

## 1. 侧边栏现状（先查清再动手）

### 1.1 上游 client UI 已有完整状态机，**没有滑动手势**

通过 CDP 只读检查实时页面 `http://127.0.0.1:3080/preview-app/preview.html`，并从 React fiber 反编译 `AppFrame` / `SidebarRoot` 函数体：

| 能力 | 证据 |
|---|---|
| 侧栏折叠按钮 | `<button data-sidebar-toggle="true" ... aria-label="打开侧边栏｜收起侧边栏">`，class `pHLXHW_toggle`（哈希随构建变化） |
| 语义钩子 | `data-sidebar-toggle`、`data-sidebar-opener`（抽屉态的外部开门器）、`data-sidebar-mask`（抽屉遮罩） |
| 帧状态属性 | `data-sidebar-collapsed`、`data-sidebar-drawer`、`data-sidebar-instant`、`data-dragging` |
| 抽屉模式 | `AppFrame` 源码：`const drawer = viewport < 768 && !windowsTitlebar;`；CSS 中 `[data-sidebar-drawer] .…sidebarCol{position:absolute;transform:translate(-100%)}` + `…drawerMask` |
| 窄屏自动折叠 | `const narrow = viewport < SIDEBAR_AUTO_COLLAPSE`（1024）；`sidebarCollapsed = narrow ? !narrowExpanded : sidebar === 0` |
| 抽屉遮罩可点击关闭 | `…drawerMask[data-sidebar-mask] onClick: drawerOpen ? () => actions.toggleSidebar() : void 0` |
| 拖拽改宽度 | 上游 `DragHandle` 有 `touch-action:none` + pointer capture（`.handle[data-side]`，8px） |
| **手势** | `AppFrame`(7011 字符) / `SidebarRoot`(10666 字符) 函数体内 **无** touchstart/touchmove/touchend/swipe 监听；全局插件 bundle 也只找到轨迹插件的滚动探测 touch 监听，与侧栏无关 |

本地 `assets/plugins/@deepseek-ai/dsh-client-ui-layout/client.js` 是旧版（class `pI_x6G_*`），实时 bundle 是新哈希（`WVjXPq_*` / `pHLXHW_*`）。
**因此实现不依赖任何哈希 class，只用语义属性 `data-sidebar-*`**，避免上游重建后失效。

### 1.2 设备形态推断

- 平板横屏实测 CDP viewport `1098×686`，dpr 1.75 → `viewport >= 768`，走**常驻三列 grid**，侧栏 280px。
- 手机横屏物理 2400×1080、dpr 约 1.75~2.7 → CSS 宽度通常 `<768`，走**抽屉模式**：默认收起，只留开门器/左上角入口。这正是用户"手机上不便触发折叠按钮"的场景。
- 不排除设备/旋转/字体缩放导致临界值抖动；实现同时覆盖 grid 与 drawer 两种形态。

### 1.3 结论

> 不另起一套状态机，**复用上游 toggle**，只补一层边缘滑动识别。

---

## 2. 实现方案

新增 `SwipeSidebarScript.kt`，注入一段 IIFE：

1. 在 `document` 上注册 4 个 **passive** 监听器：`touchstart` / `touchmove` / `touchend` / `touchcancel`。
2. `touchstart` 判断起点：
   - 当前折叠 → 只认 **屏幕左边缘 28px** 内起步（呼出，`close=false`）。
   - 当前展开 → 只认 **侧栏右边缘 30px** 内或 **抽屉遮罩**上起步（收起，`close=true`）。
   - 同时做目标/模态/横向滚动排除（见 §4）。
3. `touchend` 用 `changedTouches` 按 `identifier` 取终点，校验水平位移与时长后触发 toggle。
4. toggle 执行顺序（优先走上游 UI，最后才走 React action 兜底）：
   - 收起：可见的 `[data-sidebar-toggle]` → 否则可见的 `[data-sidebar-mask]`；
   - 呼出：可见的 `[data-sidebar-opener]` → 否则可见的 `[data-sidebar-toggle]`；
   - 以上都不可用（抽屉收起时 toggle 在 `visibility:hidden` + `inert` 列内）：从折叠按钮的 React fiber 上溯找到上游 `SidebarRoot` 的 `memoizedProps.toggleSidebar` 直接调用；
   - 若点击了按钮但 140ms 后折叠态未变化，补一次 React action（仅一次）。
5. 幂等：`window.__DSH_SWIPE_SIDEBAR__`，重复注入直接 return；并暴露只读自检 `window.__DSH_SWIPE_SIDEBAR_STATE__()`。

### 2.1 注入点

`app/src/main/java/ai/deepseek/dsh/android/host/InjectedScripts.kt`：

```
InjectedScripts.ALL（MainActivity.onPageStarted 的 evaluateJavascript）里，
UiLayoutFix.SCRIPT 之后、SettingsScrollFix.SCRIPT 之前
```

此处在上游 client bundle 之前进入主世界；脚本只挂 document 监听、不查 DOM 实体，因此 document-start/onPageStarted 阶段注入安全。

### 2.2 阈值（CSS px，随 WebView density 自动缩放）

| 参数 | 值 | 说明 |
|---|---|---|
| `OPEN_EDGE` | 28 | 左边缘起手势带宽 |
| `CLOSE_EDGE` | 30 | 侧栏右边缘起手势带宽 |
| `MIN_DX` | 56 | 水平位移阈值（左右各一方向） |
| `MAX_SLOPE` | 0.65 | `abs(dy) <= 0.65*abs(dx)`，保证水平主导 |
| `MAX_MS` | 900 | 手势最长持续时间 |
| `COOLDOWN_MS` | 500 | 两次 toggle 最小间隔，防止抖动/双击 |
| 多指 | 拒绝 | `touches.length !== 1` 直接作废 |

### 2.3 冲突规避

- **passive 监听**：全程不调用 `preventDefault()`，不影响纵向/横向原生滚动；`html[data-platform=android]` 已有 `overscroll-behavior:none`，避免边缘回弹。
- **不插 DOM、不写 CSS**：无覆盖层、无 z-index、不改 `touch-action`，布局与视觉零改动。
- **横向滚动内容**：沿 target 向上最多 10 层检查 `overflow-x:auto|scroll|overlay && scrollWidth > clientWidth+4`，命中则放弃手势。
- **表单/菜单/弹窗**：起点在 `input/textarea/select/[contenteditable]/[role=textbox]`、`[role=menu]/[role=listbox]/[role=dialog]/[role=alertdialog]/[data-modal]/[data-popover]`、模型菜单 `[class*="XgL0oq_menu"]` 内时放弃。
  - 特意**不用** `[data-modal-autofocus]` 做弹窗判定：抽屉模式下上游会给折叠按钮加该属性，误判会挡掉收起手势。
- **宽度拖拽手柄**：起点在 `[data-side="sidebar"|"rightbar"]` 时放弃，交给上游 pointer capture。
- **点击不拦截**：位移不足阈值时脚本完全不动作，原生 click（开门器/按钮/遮罩）照常生效。
- **多指缩放 / touchcancel**：立即作废当前手势。
- 不碰模型菜单、工作区、悬浮窗、插件面板的任何既有逻辑与 DOM。

---

## 3. 已做的校验（未构建/未安装/未 adb）

1. `node --check` 从 Kotlin 原始字符串抽出的 JS：语法通过。
2. 纯源码逻辑测试（Node `vm` + mock DOM，10 项）全部 PASS：

```
PASS open/edge-swipe clicks toggle
PASS close/edge-swipe clicks toggle
PASS close/mask-swipe clicks mask
PASS open/falls back to opener
PASS vertical swipe ignored
PASS non-edge start ignored
PASS multi-touch ignored
PASS modal blocks gesture
PASS horizontal scroller blocks gesture
PASS short swipe ignored
ALL_PASS 10
```

3. CDP 只读核对：语义属性、drawer CSS、`data-sidebar-collapsed`、React fiber 中 `toggleSidebar` 均存在且可用。

**未做**：Kotlin 编译、Gradle 构建、APK 安装、adb 操作、真机触摸回放。这些留给主 agent 统一验证。

---

## 4. 真机待验证项（主 agent 构建后）

1. **手机横屏 drawer 模式**（viewport<768）：
   - 从屏幕左边缘右滑 → 抽屉滑出；左滑抽屉右边缘 → 收回。
   - 抽屉收起时 `[data-sidebar-opener]` 是否存在：若不存在，确认 React-fiber 兜底路径生效（可在 CDP 查 `window.__DSH_SWIPE_SIDEBAR_STATE__().lastToggleAt` 是否更新 + 看侧栏 DOM）。
2. **手机竖屏 / 平板横屏 grid 模式**：左边缘右滑能从 56px rail 展开 280px；展开后从侧栏右边缘左滑能收起；不要误触宽度拖拽。
3. **横向滚动内容**（代码区、表格、会话列表横滑）从边缘起步时不应呼出侧栏；纵向滚动不应受影响。
4. **模型菜单 / 设置 dialog / 插件面板 / 悬浮窗**打开时，边缘滑动不应toggle侧栏。
5. **旋转屏幕**、折叠屏展开/折叠跨越 768px 断点时，手势仍能工作（drawer↔grid 切换后语义属性变化）。
6. 连续快速滑动不应出现"打开又立刻收起"（COOLDOWN 500ms + 状态校验兜底）。
7. WebView 下拉刷新/系统返回手势与左边缘手势是否冲突（被动监听下一般无冲突）。

---

## 5. 限制

- 只识别**边缘起手**；从屏幕中间直接横扫不会呼出侧栏（按任务要求）。
- 手势是"松手后触发"的一次性 toggle，不是跟手拖拽动画；视觉过渡仍由上游 CSS transition 提供。
- `reactToggle()` 依赖 React 内部 fiber key（`__reactFiber…` / `memoizedProps.toggleSidebar`）；上游若重构组件树/属性名，需同步更新；正常按钮点击路径不依赖它。
- 140ms 兜底基于"React 离散事件同步刷新"假设；若上游改为异步批量刷新，理论上可能重复 toggle，真机需重点验证第 6 项。
- 不处理系统级手势导航（Android `gesture navigation` 的左边缘返回）；若系统优先消费该区域，手势可能收不到 touch 事件——这是 WebView 层无法绕过的平台限制。
- 本地 assets 中的旧版 client bundle 哈希与实时 bundle 不同；本脚本用语义属性规避了这个问题，但如果上游连 `data-sidebar-*` 属性一并改名，需要重新适配。

---

## 6. 改动文件

- `android/app/src/main/java/ai/deepseek/dsh/android/host/SwipeSidebarScript.kt`（新增）
- `android/app/src/main/java/ai/deepseek/dsh/android/host/InjectedScripts.kt`（文档注释 + `ALL` 注入链各 1 处）
- `android/_tools/SWIPE_SIDEBAR.md`（本报告）
