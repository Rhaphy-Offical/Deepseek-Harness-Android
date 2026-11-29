# DSHA 安卓触摸交互适配实现报告（TOUCH_ADAPT_IMPL）

- 日期：2026-11-29
- 依据：`android/_tools/HOVER_CONTEXTMENU_ADAPT.md` §4 P0、`android/_tools/TOUCH_FEEL_AUDIT.md` §6 P0-1 / P0-2 / P1
- 范围：**仅改源码**。未构建、未安装 APK、未使用 adb、未改设备状态。已对新增 JS 做 `node --check` 静态语法校验（通过），真机行为待主 agent 统一构建后验证。
- 改动树：`android/app/src/main/java/ai/deepseek/dsh/android/host/`（`_public/` 同名镜像已同步，SHA-256 一致）

---

## 1. 改动清单

| 文件 | 类型 | 内容 |
|---|---|---|
| `host/TouchContextMenuScript.kt` | 新增 | 长按 → 合成 `contextmenu` + 一次性抑制随后 click；幂等标记 `window.__DSH_TOUCH_CONTEXT_MENU__` |
| `host/TouchFeelScript.kt` | 新增 | coarse-pointer 专用样式（按下反馈 / 命中区扩框 / 滚动链收敛 / 小字下限）；幂等标记 `window.__DSH_TOUCH_FEEL__` |
| `host/InjectedScripts.kt` | 修改 | `InjectedScripts.ALL` 在 `SwipeSidebarScript.SCRIPT` 之后追加上述两个脚本；头部注释同步 |
| `host/ModelPickerStyleScript.kt` | 修改 | 仅改 `triggerCSS`：`padding:2px 8px` → `padding:6px 8px;min-height:40px;box-sizing:border-box`；定位逻辑 `fixMenus()` 一字未动 |
| `_tools/TOUCH_ADAPT_IMPL.md` | 新增 | 本报告 |

未改：`MainActivity.kt`（`:1101` 的 `-webkit-tap-highlight-color:transparent` 保留，由自定义按压态接管）、`SwipeSidebarScript.kt`、任何通用弹层选择器、模型菜单定位、workspace/悬浮窗/插件面板既有逻辑、上游 `deepseek-harness-master`。

---

## 2. 注入点

沿用既有单次注入链路：

```
MainActivity.onPageStarted (MainActivity.kt:318)
  → view.evaluateJavascript(InjectedScripts.ALL)     // 主世界，包在外层 IIFE
      ├─ ... UiLayoutFix
      ├─ SwipeSidebarScript
      ├─ TouchContextMenuScript   ← 新增
      ├─ TouchFeelScript          ← 新增
      └─ ... SettingsScrollFix / PythonRuntimeScript
```

- 两个脚本都自带 `if (window.__DSH_xxx__) return;` 幂等门闩，兼容多次 `onPageStarted`。
- 样式注入：`TouchFeelScript` 先尝试 `(document.head || document.documentElement).appendChild(<style data-dsh-touch-feel>)`；若 `onPageStarted` 时节点尚未建立，则 `DOMContentLoaded` 重试 + 50ms × 40 次兜底轮询，成功后停表。
- CSS 与 DOM 扫描均限定 `html[data-platform="android"]`；长按脚本在 `touchstart` 再查一次 `data-platform`，OAuth 新窗口/非宿主页保持原生行为。
- 自检入口（CDP 可直接读）：
  - `window.__DSH_TOUCH_CONTEXT_MENU_STATE__()` → `{injected, longPressMs, moveTol, clickSuppressMs, lastLongPressAt, gestureActive, clickSuppressed}`
  - `window.__DSH_TOUCH_FEEL_STATE__()` → `{injected, styleInstalled, tinyMarked}`

---

## 3. 长按 → contextmenu 桥（P0）

### 3.1 阈值

| 项 | 值 | 说明 |
|---|---|---|
| 判定时长 | `500ms` | 与 `HOVER_CONTEXTMENU_ADAPT.md` P0 一致 |
| 位移阈值 | `10px`（x/y 各自判断） | 超过即视为滚动/拖动，取消定时器 |
| 多指 | 跳过 | `touchstart` 只接受 `touches.length === 1`；`touchmove` 多指作废 |
| click 抑制 | 捕获阶段一次性 `preventDefault + stopPropagation + stopImmediatePropagation` | 抬手后 350ms 解除；另有 800ms 兜底超时，防止"没有 click 跟随"时吞掉下一步菜单点击 |
| 监听器 | 全部 `{passive:true}` | 不 `preventDefault` touch，滚动与文本选择不受影响 |

### 3.2 目标判定（通用，不按插件类名 hack）

从触摸目标向上最多 12 层逐层检查：

1. 跳过弹层/菜单内部：`[role=menu|listbox|dialog|alertdialog]`、`[data-modal]`、`[data-popover]`、`[class*="XgL0oq_menu"]`、分栏手柄 `[data-side=sidebar|rightbar]`。
2. 命中 `[data-context-menu-trigger]`（省略号按钮，走上游 external trigger / click 兜底）→ **整条链放弃**，避免双开菜单。
3. 命中 React `onContextMenu` prop → 认定为菜单目标。读法：先找 DOM 节点的 `__reactProps*` 键（React 18 宿主组件 props），找不到再退回 `__reactFiber*` 的 `memoizedProps`（向上 8 层）。这是必须的，因为上游 `onContextMenu` 走 React 根委托，`DOMDebugger.getEventListeners` 看不到原生 listener。
4. 兜底语义特征：`[data-row-key]`、`[data-files-entry]`、`[role=treeitem]`、`a[href]`。
5. 一律跳过 `input / textarea / select / [contenteditable] / [role=textbox] / [data-text-interaction-source]`；触发时若 `getSelection()` 非折叠，也放弃（保留系统选词/复制/引用路径）。

命中后派发：

```js
new MouseEvent('contextmenu', {
  bubbles:true, cancelable:true, composed:true, view:window,
  button:2, buttons:2, clientX:x, clientY:y, screenX:x, screenY:y
})
```

保留真实坐标，避免 `trigger.ts:30` 的 `(0,0)` 兜底导致菜单跑飞。派发前先挂 click 抑制，派发后置 `window.__DSH_TOUCH_GESTURE_LONGPRESS__`（60ms 后清）供 CDP 观察；可选 `navigator.vibrate(10)`。

### 3.3 与 SwipeSidebarScript 共存策略

- 两边都是 document passive 监听，都不 `preventDefault()`，互不阻塞滚动。
- **按起始点分流**：折叠态 `x ≤ 28px`（左边缘）归侧栏呼出；展开态侧栏右边缘 `r.right-30 ≤ x ≤ r.right+2` 与抽屉遮罩范围归侧栏收起。这些区域长按脚本直接 return。其余区域归长按。
- 因此文件树行建议在**左侧大部分区域**长按；紧贴侧栏右边缘 30px 的行归侧栏手势（与现状一致，不削弱已有能力）。
- 多指任一方都作废；两者都有独立冷却/抑制状态，不共享可变全局。

---

## 4. 通用触摸反馈与命中区（P0-1 / P0-2）

全部写在 `@media (pointer:coarse)` + `html[data-platform="android"]` 内（CDP 实测该媒体查询在目标 WebView 为 true）。

- **P0-1 按下反馈**：`button / [role=button|tab|menuitem|switch|combobox] / summary / a[href]` 在 `:active:not(:disabled):not([aria-disabled=true])` 时 `filter:brightness(.9)!important`。用 `filter` 而非 `background`，不改主题色/圆角/布局，亮暗主题通用；补上被 `MainActivity:1101` 全局关掉的 tap-highlight。
- **P0-2A 伪元素扩框**：对字号箭头（`aria-label=增大字号/减小字号`、更多字体）、`[class*=iconButton]`、`[class*=_arrow]`、`[class*=_cardTitle]`、`[class*=_switch]`、`[class*=_close]`、`[class*=_expander]` 用 `::after{content:"";position:absolute;top/bottom:-10px;left/right:-8px}`。
  - 密集行内 24px 图标只扩垂直（`left/right:-2px`），避免左右相邻互吞。
  - 字号 spinner 两箭头垂直相距 14px，各只扩 `top/bottom:-6px`，保证命中区不交叉。
  - 扩框规则用 `:where(...)` **降到零优先级**：作者样式里已有的 `position:absolute/fixed` 或 `::after{content:...}` 不会被覆盖，只给原本 static 的元素补 `position:relative`。这是为了避免破坏开关 thumb、图标字形、弹层关闭按钮的既有渲染。
- **P0-2B 行类最小高度**：`[class*=_panelRow|_navCell|_sessionRow|_projectRow]` → `min-height:40px`（不加全局 `!important`）。会话行 32→40px，一屏少约 2–3 行，可接受。
- **P0-2D 发送按钮**：`[aria-label="发送消息"]` → `min-width/min-height:40px`。
- **P0-2C 模型 trigger（定点）**：`ModelPickerStyleScript.triggerCSS` 补 `min-height:40px` + `box-sizing:border-box`，`width:fit-content` / 贴文字宽度保留。`fixMenus()` 每次从 trigger rect 现算菜单位置，增高后菜单仍右对齐 + 8px 间距，不动 P2 已验证的定位核心。

---

## 5. P1 处理情况

| 项 | 状态 | 说明 |
|---|---|---|
| 内层 `overscroll-behavior:contain` + `-webkit-overflow-scrolling:touch` | ✅ 已做 | 只作用于滚动类 class 子串；根层 `overscroll-behavior:none` 不碰；**未改 `touch-action` 的滚动容器**（横向 swipe 依赖 auto） |
| `touch-action:manipulation` | ✅ 已做 | 仅 `button / [role=button]`；防御性补齐，不干扰 `touchstart/move` 侧栏手势 |
| 小字下限 12px + 灰字对比度 | ✅ 已做 | 轻量 DOM 扫描（带文本节点且 computed `font-size < 12px`）打 `data-dsh-touch-tiny`，CSS 提到 12px、灰字 `#6b7280`（白底约 4.8:1）；复用 `PerfFix` 的共享 observer，跳过 `[role=menu]` 与 `XgL0oq_menu`，不碰 SVG |
| 43 条未保护插件 `:hover` 包进 `@media(hover:hover)` | ❌ **未做（有意）** | 这 43 条来自运行时插件/桌宠 CSS（assets/插件 bundle），不在 Kotlin 注入脚本里；CSSOM 重写或改插件资产会触及插件面板/悬浮窗既有功能，超出本任务"不动插件面板"的边界。静态风险未直接观测到粘住现象，留待主 agent 真机确认后再决定是否单独立项 |

---

## 6. 真机待验证项（主 agent 执行；本 agent 未做）

1. **注入自检**：CDP 读 `__DSH_TOUCH_CONTEXT_MENU_STATE__()` / `__DSH_TOUCH_FEEL_STATE__()`，确认 `injected:true`、`styleInstalled:true`。
2. **文件树长按（主验证）**：进入会话 → 文件面板 → 在行左侧长按 500–700ms → 期望出现「复制路径/下载/另存为」菜单且文件**未**被打开；再单击同一行确认仍能打开文件。
3. **tab 长按**：右侧栏多 tab → 长按 tab → 期望「关闭/关闭其他/关闭右侧」；单击仍切换 tab。
4. **Markdown 链接长按**：聊天正文纯文本链接长按 → 期望右键菜单；单击仍能打开链接。
5. **滚动冲突**：文件树/会话列表上长按后滑动 → 期望只滚动、不弹菜单；`touchmove` 取消阈值 10px 是否足够灵敏。
6. **省略号不双开**：长按/点击工作区与会话行的省略号按钮 → `[role=menu]` 数应恒为 1。
7. **侧栏手势回归**：折叠态左边缘右滑、展开态侧栏右边缘左滑、抽屉遮罩左滑均应正常；长按与 swipe 不互相吞事件。
8. **模型菜单回归**：打开模型选择器 → 确认触发器变成 40px 高但宽度仍贴文字，菜单右对齐 + 8px 间距稳定，无错位/压扁。
9. **按压反馈**：长按/点按发送、账号 trigger、开关、设置关闭按钮、导航 cell → 期望即时压暗；松手后无残留高亮。
10. **命中区与相邻按钮**：设置字号两个箭头分别点按不互点错；开关、卡片标题、行内图标点按成功率提升且未吞相邻按钮。
11. **小字**：11px 灰字提到 12px 且颜色压深；8px 版本号提到 12px 后未撑破版本号行。
12. **悬浮窗/设置面板回归**：菜单、气泡不穿透、无重复 section；43 条未保护 hover 是否有粘住现象（决定 P1 hover 包裹是否另做）。
13. **暗色主题**：`filter:brightness(.9)` 与 `#6b7280` 灰字在暗色下的观感（灰字色为白底口径，暗色可能偏暗）。

---

## 7. 限制与风险（如实标注）

- **未构建/未真机验证**：本次只做源码改动与 JS 静态语法校验；Kotlin 编译、APK 构建、安装与真机行为由主 agent 统一执行。若构建报错，优先检查两个新 `.kt` 的 raw string 是否被引擎正确处理（内容已通过 `node --check`）。
- **React props 读取是隐含契约**：依赖 React 18 在 DOM 节点上暴露 `__reactProps*`/`__reactFiber*`。若上游换 React 版本或关闭该内部属性，`onContextMenu` 检测会退化到语义属性兜底（`[data-row-key]` / `[role=treeitem]` / `a[href]`），文件树行仍可覆盖，但部分自定义菜单目标可能漏掉。
- **合成事件 `isTrusted=false`**：上游 React 委托不区分，理论上可用；不排除个别库主动忽略。需真机确认菜单确实只弹一次。
- **click 抑制窗口**：抬手后 350ms 内若有真实 click 会被吞掉（这是设计意图）；极端慢速点击菜单项可能落在窗口内。若真机出现"长按后第一次点菜单项无效"，把 `setTimeout(disarmClick, 350)` 调小即可，无需改其他逻辑。
- **侧栏右边缘 30px**：与 `SwipeSidebarScript` 共用该区域，文件树行最右侧 30px 不响应长按；这是共存代价，非缺陷。
- **`::after` 扩框的边界**：零优先级尽量避免覆盖作者 `::after`，但若某控件本身依赖 `::after` 且作者未声明 `content`，其装饰可能被透明伪元素叠加；密集排列处已做垂直收窄，仍需真机目测。
- **小字扫描开销**：`querySelectorAll('*')` + `getComputedStyle` 在共享 observer 的 100ms 防抖下执行；首屏节点较多时可能有一次性开销，perf agent 可复核。
- **`_public/` 镜像**：已同步 4 个源码文件，但本报告只写在 `android/_tools/`（镜像无该目录）。
