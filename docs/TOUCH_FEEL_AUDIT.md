# DSHA 安卓触摸手感只读审查（TOUCH_FEEL_AUDIT）

- 日期：2026-11-29
- 范围：**只读调研**。未改 App 源码、未构建、未装 APK、未改设备设置；仅在 `_tools/` 新增探针脚本、在 `_shots/` 存截图。
- 设备：
  - **在线**：平板 `20042969`（Android 15 / 23073RPBFC，WebViews Chrome 131）— 物理 1920×1200，CSS 视口 **1098×686**，`devicePixelRatio=1.75`（density 280），`landscape-primary`。本次全部实测来自此机。
  - **离线**：手机 `ZY32MZXR7D`（390dpi / dpr 2.4375 / CSS 984×443）— 本次未重测；其参数引用既有 `DPI_COMPAT_TEST.md`，并如实标注。
- 方法：CDP `http://127.0.0.1:9222`（页面 `preview-app/preview.html`）`Runtime.evaluate` + `CSS.forcePseudoState` + `Page.captureScreenshot`。`adb` 不在 PATH，本次未用 adb 截图；改用 CDP 截图。
- 注意：审查中途页面发生过一次自然重载（"Loading plugins…"），等待恢复后补采；键盘/横屏数据以重载后的实测为准。

---

## 0. 结论速览

| 维度 | 判定 | 一句话 |
|---|---|---|
| 命中区 | **差** | 关键按钮普遍 20–36 CSS px，字号 spinner **17×12**、卡片标题 **20px 高**、发送 **32×32**、模型 trigger **28 高**；远低于 40/48 CSS px。 |
| 滚动 | 中等 | 根 `overscroll-behavior:none` 已生效；但所有内层滚动容器仍是 `auto` → 滚动链/边界回弹可能串到父层；惯性未做真机 fling 实测。 |
| 点击反馈 | **差** | 全局禁用了 `-webkit-tap-highlight-color`，而全部核心控件在强制 `:active` 下**零视觉变化**。 |
| 横屏/键盘 | 良好（平板） | 视口缩放/偏移均为 1/0；聚焦输入框后视口 686→302，composer、发送、模型 trigger 仍全部可见，未被软键盘遮挡。 |
| 字号/对比 | 中等 | 12 处 <12px 文字；11px 灰字对比度 **3.71:1**，低于 WCAG AA 4.5:1；8px 版本号偏小。 |
| hover 残留 | 静态风险 | 43 条注入 CSS 的 `:hover` 未被 `@media (hover:hover)` 包裹，触屏点后理论上有粘住高亮的风险；本次未直接观测到。 |

---

## 1. 命中区清单（CSS px 实测，含物理换算）

换算：平板物理 = CSS × **1.75**；手机（未重测）= CSS × **2.4375**。Android 建议最小 **48dp ≈ 48 CSS px**；紧凑场景 40 CSS px 可作下限。

### 1.1 主聊天 / composer

| 控件 | 实测 rect (x,y,w,h) | 平板物理 | 手机物理(估算) | 判定 |
|---|---:|---:|---:|---|
| 发送按钮 `._6P3sla_primary` (aria=发送消息) | (982.9, 616.3, **32×32**) | 56×56 | 78×78 | <40，<48 |
| 输入框 `[role=textbox]` | (348.9, 564.3, 670×**36**, min-height:36px) | 1173×63 | 1635×88 | 高 36<40 |
| 模型 trigger `[class*=XgL0oq_trigger]` | (719, 618.3, 239.8×**28**) | 420×49 | 585×68 | 高 28<40；由 `ModelPickerStyleScript` 的 `padding:2px 8px` 压缩 |
| 账号 trigger `[class*=ErjMVa_trigger]`（侧栏展开） | (8, 644.3, 264×**32**) | 462×56 | 644×78 | 高 32<40 |
| 账号 trigger（侧栏折叠） | (9.7, 634.3, **36×36**) | 63×63 | 88×88 | <40 |
| 左/右侧栏折叠按钮 | (244,22,**28×28**) / (1064.3,10,**28×28**) | 49×49 | 68×68 | <40 |
| 会话搜索/视图选项/添加工作区 | 3 × **28×28** (y=236) | 49×49 | 68×68 | <40 |
| 工作区/会话行内操作图标 `._8CYaja_iconButton` | 多个 **24×24** | 42×42 | 58.5×58.5 | <40，**最小之一** |
| 会话/工作区行 `_8CYaja_sessionRow/projectRow` | 264×**32**（逐行 32px 高） | 462×56 | 644×78 | <40 |
| "展开其余 N 个会话" | 264×**28** | 462×49 | 644×68 | <40 |
| 侧栏品牌按钮 | 220×**24** | 385×42 | 537×59 | <40 |

### 1.2 设置面板（`iotV-q_panel`，rect 149.1,24,800×638.3，完全在视口内 ✓）

| 控件 | 实测 rect | 判定 |
|---|---:|---|
| **字号增大/减小箭头** `[aria-label=增大字号/减小字号]` | (840.6, 393.9/407.9, **17×12**) | **严重 <24**，物理仅 29.8×21 / 41×29；手指极易点错 |
| 更多字体设置 expander | (896.6, 394.9, **24×24**) | <40 |
| 开关 `.nr9DGG_switch` | 多个 **36×20** (x=884.6) | <40，高仅 20 |
| 各类 selector（权限/语言/标准/…） | 82–138 × **36** | 高 36<40 |
| 关闭按钮 `.iotV-q_close` | **28×28** | <40 |
| 打开配置文件 | 93.1×**28** | <40 |
| 导航 cell `.iotV-q_navCell` | 164×**40** | 恰好 40，仍 <48 |

### 1.3 插件面板（打开时实测）

| 控件 | 实测 rect | 判定 |
|---|---:|---|
| 卡片标题 button `.QaJXAW_cardTitle` | 56×**20**、98×**20**、28×**20**、71×20… (x=387.1) | **高仅 20**，虽文字可点但命中区极窄 |
| 卡片开关 `.nr9DGG_switch` | **36×20** (x=1013.8，多行) | <40 |
| 说明按钮 `QaJXAW_infoButton` | **20×20** (y=-20，部分在视口外) | <24 |
| 添加插件方式下拉 | **32×32** | <40 |
| 插件 tab pill | 120×**30** | <40 |
| 刷新/添加插件 | 71×32 / 96×32 | 高 32<40 |
| 更多 | 62×28 | <40 |

> 说明：40×40 与 48dp 都是"建议值"而非硬性失败；本清单如实列出实测，**不宣称这些按钮点不到**——它们都能点，只是误差容忍度低，(long list + 32px 行距) 在手机横屏 443 CSS px 高度下误触概率会明显上升。

---

## 2. 滚动 / 惯性

实测滚动容器（CSS px）：

| 容器 | scrollHeight / clientHeight | scrollTop | overflow-y | overscroll-behavior-y | touch-action |
|---|---:|---:|---|---|---|
| `pHLXHW_scrollArea`（侧栏） | 644 / 526 | 0 | auto | **auto** | auto |
| `ctHQda_listArea`（会话列表） | 1008 / 490 | 0 | auto | **auto** | auto |
| `iotV-q_options`（设置内容） | 1131 / 584 | 0 | auto | **auto** | auto |
| `sKzP5G_scrollBody`（聊天记录） | 2302 / 610 | 1685 | auto | **none** ✓ | auto |

- 根：`<html data-platform="android">` 与 `body` 由 `MainActivity.kt:1101` 注入 `overscroll-behavior:none`，**根层橡皮筋已被禁用** ✓。
- 内层容器除 `sKzP5G_scrollBody` 外都是 `overscroll-behavior:auto` → 滚到边界会把滚动链传给父级/根层，嵌套滚动冲突的**静态条件成立**。设置面板与聊天记录叠加时尤其明显。
- `-webkit-overflow-scrolling` 计算值为空（未显式设置）。Chrome 131/Android 对 `overflow:auto` 默认原生惯性滚动，因此预计有惯性；但 **CDP 无法测量真实 fling 曲线/摩擦**，本次未做触摸惯性真机实测 → 标为**未测**。
- 手势干扰：`SwipeSidebarScript.kt` 的边缘滑动监听是 `passive` 且不 `preventDefault()`，并通过 `blockedTarget()` 避开 textbox/dialog/menu/分栏手柄 → **不阻塞滚动** ✓。
- `SettingsScrollFix.kt` 在切 tab 时重置所有可见 options 容器 scrollTop → 已处理"切 tab 后内容滚到视口上方"的已知问题 ✓（与滚动手感无直接冲突）。

---

## 3. 点击反馈 / 触摸延迟 / hover

### 3.1 全局禁用默认点击高亮
`MainActivity.kt:1101` 注入：
```
html[data-platform="android"] *{ -webkit-tap-highlight-color:transparent; }
```
→ 浏览器默认按压闪色被**全局移除**。

### 3.2 自定义 `:active` 覆盖极少
全页约 6411 条叶子 CSS 规则中仅 **13 条 `:active`**，且大多是插件类（`.dsm-*`, `.QaJXAW-*`, `.Al_Xia_ghost`）；核心控件没有任何按下态。

CDP `CSS.forcePseudoState` 实测（强制 `:active` / `:hover` 后读 computed style）：

| 控件 | `:active` 差异 | `:hover` 差异 |
|---|---|---|
| 发送按钮 | 无 | 无 |
| 模型 trigger | 无 | 无 |
| 账号 trigger | 无 | 无 |
| 设置关闭按钮 | 无 | 无 |
| 字号箭头 | 无 | 无 |
| 开关 `.nr9DGG_switch` | 无 | 无 |
| 设置导航 cell | 无 | 无 |
| 插件 ghost button `.Al_Xia_ghost` | 有：背景 `transparent → rgba(38,49,72,0.1)` | 无 |

**结论**：用户点按主要控件时几乎没有任何即时视觉反馈（既无默认高亮，也无 `:active`）。

### 3.3 300ms 点击延迟
- viewport meta：`width=device-width, initial-scale=1`（无 `user-scalable=no`）。Chrome 131 在 `width=device-width` 下已取消 300ms 延迟 → **预计无延迟问题**。
- 全页 `touch-action` 均为 `auto`，没有 `manipulation`；属于"防御性缺失"而非实际延迟。

### 3.4 hover 残留（静态风险，未直接观测）
- `:hover` 规则共 397 条；其中 354 条在 `@media (hover:hover)` 内（触屏不会触发 ✓）。
- **43 条未加媒体保护**，全部来自注入的插件/桌宠 CSS：`dsm-*`、`dsh-pet-*`、`pet-chat-*`、`dsh-pet-menu-*`，例如 `.dsm-plugin-card:hover{border-color:...}`、`.pet-chat-send:hover{...}`。触屏 tap 后 WebView 可能让 `:hover` 粘住 → 卡片边框/按钮底色保持高亮。
- 测试时这些面板未打开，`document.querySelectorAll(sel)` 无可见目标，因此**没有直接观测到粘住现象**，只标记静态风险。

---

## 4. 横屏 / 软键盘

- 平板横屏：`innerWidth=1098, innerHeight=686`，`screen=1098×686`，`visualViewport = 1098.3×686.3, scale=1, offset=0, pageTop=0`，`orientation=landscape-primary (angle 90)`。
- 桌面 viewport meta = `width=device-width, initial-scale=1`；`matchMedia('(pointer:coarse)').matches=true`、`(hover:hover)=false` → 媒体查询可安全用于触屏专属修复。
- **软键盘实测**：聚焦 composer 后 `innerHeight 686 → 302`、`visualViewport.height 686.3 → 302.3`、`pageTop=0`、`scale=1`（视口resize 模式，非 overlay）。此时：
  - composer：`y=180, bottom=216` ✓ 可见
  - 发送按钮：`y=232, bottom=264` ✓ 可见
  - 模型 trigger：`y=234, bottom=262` ✓ 可见
  - `document.scrollHeight=302`、`scrollY=0` → 无额外滚动
  - 失焦后恢复 `686 / 686.3` ✓
- **平板结论**：键盘不遮挡 composer/发送/模型 trigger，无需专门修复。
- 源码中 `UiLayoutFix.kt` 使用 `visualViewport` 仅用于 fixed 菜单定位原点；未发现 composer 专用键盘适配，但实测 resize 路径工作正常。
- **手机 390dpi（984×443 CSS 高）未测**（离线）：键盘若把高度压到 ~200–250 CSS px，composer+trigger 的可见性需要在真机复核。

---

## 5. 字号 / 对比度

- 根字号 `html/body = 16px`；正文/会话/插件卡片多为 14px，代码/输入 16px → 主流字号可读。
- 可见文本中 <12px 共 **12 处**：

| 元素 | font-size | 颜色 / 背景 | 对比度 |
|---|---:|---|---:|
| `pHLXHW_buildVersion`（版本号 "0.2.2-rc.5…"） | **8px** | 白 / 深色 | 18.9:1（对比够，字太小） |
| `VQ6tQG_entryDescription` / `StasRq_description` 等灰字 | **11px** | rgb(129,133,140) / 白 | **3.71:1（<4.5，不达 AA）** |
| `_1t9ENW_tag.b9WGea_badge`（"退出码 1/2"） | 11px | rgb(97,102,107) / 白 | 5.80:1 ✓ |
| `<code>` 插件名（dsh-profile-stats 等） | 11.375px | rgb(15,17,21) / 浅底 | 18.9:1 ✓ |

- 物理尺寸换算：11px 在平板上约 19 物理 px、在手机上约 27 物理 px；**对比度问题比字号本身更值得修**。
- 未测：暗色主题下的同类文字对比度（本次页面为浅色主题）。

---

## 6. 优化建议（按 ROI 排序，通用方案，不逐插件 hack）

> **总体原则**：所有修复放进一个通用注入脚本/样式里，用 `html[data-platform="android"]` + `@media (pointer:coarse)` 限定，不碰 `_59QN7a_surface` 这类通用弹层选择器（历史上导致"所有菜单跑到右下角"），不改 `XgL0oq_menu` 的 fixed 定位逻辑，不给插件面板/悬浮窗/workspace 单独打补丁。

### P0-1：通用按下反馈（零布局风险，收益最大）
**文件**：`app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt:1101`（现有 Android 全局 style 注入点），或新建 `TouchFeelScript.kt` 并在 `InjectedScripts.kt` 注册。
**改法**：在全局 style 后追加：
```css
@media (pointer:coarse){
  html[data-platform="android"] :is(button,[role="button"],[role="tab"],[role="menuitem"],[role="switch"]):active:not(:disabled){
    filter:brightness(.88);
  }
}
```
- 用 `filter` 而非 `background`，避免覆盖主题色/圆角，暗色浅色主题都有效，不改布局。
- 保留现有 `-webkit-tap-highlight-color:transparent`，由自定义态接管反馈。

### P0-2：命中区扩大（两级）
**文件**：同上通用样式 + `ModelPickerStyleScript.kt` 一处定点。
**改法 A（零布局影响，优先）**：对"图标/箭头/开关/卡片标题"用伪元素扩命中框，不改元素自身尺寸：
```css
@media (pointer:coarse){
  html[data-platform="android"] :is([aria-label="增大字号"],[aria-label="减小字号"],
    [aria-label*="更多字体"],[class*="iconButton"],[class*="_arrow"],
    [class*="cardTitle"],[class*="_switch"],[class*="_close"]){position:relative;}
  html[data-platform="android"] :is([aria-label="增大字号"],[aria-label="减小字号"],
    [class*="iconButton"],[class*="_arrow"],[class*="cardTitle"],[class*="_switch"],[class*="_close"])::after{
    content:"";position:absolute;inset:-10px;z-index:0;
  }
}
```
- 注意：`::after` 可能覆盖相邻按钮，需对同一行密集排列的 24px 行内图标改用 `inset:-6px`，或只扩垂直方向 `top:-8px;bottom:-8px;left:0;right:0`。建议先小范围灰度验证。
- 字号 spinner 17×12 的两箭头垂直相距 14px，`inset:-10px` 会互相重叠 → 对它们单独用 `top:-6px;bottom:-6px;left:-8px;right:-8px`，保证两箭头各自命中区不交叉。

**改法 B（有布局余量处）**：对行类控件设 `min-height:40px`（不要全局 `!important`）：
```css
@media (pointer:coarse){
  html[data-platform="android"] :is([class*="_panelRow"],[class*="_navCell"],
    [class*="_sessionRow"],[class*="_projectRow"]){min-height:40px;}
}
```
- 会话行会从 32→40px，一屏少显示约 2–3 行；可接受，且不影响滚动容器本身。

**改法 C（模型 trigger 定点）**：`ModelPickerStyleScript.kt` 的 `triggerCSS` 把 `padding:2px 8px!important` 改为 `padding:6px 8px!important;min-height:40px!important`。`fixMenus()` 每次从 trigger rect 现算菜单位置，改高度不会让菜单错位；已实测菜单右对齐 + 8px 间距逻辑稳定。

**改法 D（发送按钮）**：32×32 圆形按钮可给 `min-width:40px;min-height:40px`；composer 宽 670 CSS px，空间充足；手机横屏也够。

### P1-1：滚动链收敛 + 惯性明确化
**文件**：同通用样式（或 `SettingsScrollFix.kt` 所在脚本里加一段通用 CSS）。
**改法**：
```css
html[data-platform="android"] :is([class*="_scrollArea"],[class*="_listArea"],
  [class*="_options"],[class*="_scrollBody"],[class*="_scroll"],[class*="Scroll"]){
  overscroll-behavior:contain;
  -webkit-overflow-scrolling:touch;
}
```
- 根层已是 `none`，内层设 `contain` 可避免滚到底继续拖动父层；`none` 的 `sKzP5G_scrollBody` 不受影响。
- 不改 `touch-action:auto`：横向 swipe 侧栏手势依赖它，`SwipeSidebarScript` 已用 passive 监听避开冲突。
- 真机 fling 惯性未测，加 `-webkit-overflow-scrolling:touch` 是防御性措施（Chrome 131 默认已支持原生惯性）。

### P1-2：小字下限 + 灰字对比度
**文件**：同通用样式。
**改法**：用一条通用规则避免"逐插件 hack"：在注入脚本里做一次 DOM 扫描（并在 `MutationObserver` 中补扫），给 computed `font-size < 12px` 的可见文本元素打 `data-dsh-touch-tiny` 属性，然后：
```css
html[data-platform="android"] [data-dsh-touch-tiny]{font-size:12px!important;line-height:1.35;}
html[data-platform="android"] [data-dsh-touch-tiny][class*="description"],
html[data-platform="android"] [data-dsh-touch-tiny][class*="_tag"]{color:#6b7280!important;} /* 对白底约 4.8:1 */
```
- 8px 版本号提到 12px 即可；11px 灰字提到 12px 并把颜色压深到 ≥4.5:1。
- 不建议 `*{font-size:max(12px,1em)}`——会破坏所有 em/rem 与内联字号体系。

### P1-3：`touch-action: manipulation` 防御性补齐
**文件**：`MainActivity.kt:1101` 同一 style。
**改法**：`html[data-platform="android"] button,[role="button"]{touch-action:manipulation;}`
- viewport meta 已消除 300ms 延迟，这条主要是防止双击缩放带来的手感抖动，对现有手势无副作用（边缘 swipe 用的是 `touchstart/move`，不在 button 上）。

### P2-1：给注入 hover 规则加媒体保护
**文件**：`PluginUiScript.kt` / 桌宠相关注入脚本的 CSS 字符串拼接处（43 条未保护规则），或在通用注入器里统一包裹。
**改法**：把这些注入 CSS 整体包进 `@media (hover:hover){ ... }`，触屏上不再应用 hover 态；已有 354 条上游规则就是这么做的。
- 这是"通用包裹"，不是逐条改插件选择器；完成后检查插件面板/桌宠的 `:active` 仍有反馈（P0-1 会兜底）。

### P2-2：手机横屏键盘复核
手机 `ZY32MZXR7D` 离线。建议恢复连接后重复 §4 的聚焦测试：CSS 984×443 若键盘压到 ~250px，需确认 composer 与发送按钮仍在视口内；若被遮挡，再考虑在通用脚本里监听 `visualViewport.resize` 给 composer 容器加 `transform:translateY(-offset)` 或 `scrollIntoView({block:'end'})`——**目前平板实测无需此修复，不要提前引入**。

---

## 7. 未测项 / 限制（如实标注）

1. **手机 390dpi（ZY32MZXR7D）离线**：所有数字均为平板 280dpi 实测；手机物理换算按 dpr 2.4375 估算，未实测。
2. **真实触摸惯性 / fling**：CDP 无法测量滚动速度与摩擦；`overscroll-behavior`、容器尺寸是静态/脚本证据，惯性顺滑度未实测。
3. **hover 粘住**：43 条未保护 hover 规则是静态发现；测试时相关面板不可见，**未直接观测** tap 后高亮粘住。
4. **暗色主题**字号/对比度未测（本次为浅色主题）。
5. **插件面板卡片标题父级命中区**：子 button 20px 高，但父容器可能有更大的点击代理；未逐一验证父级 `onclick` 兜底，因此卡片标题"能否点到"以实测为准，此处只报 button 自身 rect。
6. **右键/contextmenu、hover 交互**：按分工由另一个 agent 负责，本报告未涉及。
7. **启动/内存性能**：由性能 agent 负责，本报告未涉及。
8. 审查中途页面自然重载一次；已等待恢复后补采，但"设置面板打开瞬间"的浮层状态可能与稳态略有差异。

---

## 8. 证据文件索引

| 文件 | 内容 |
|---|---|
| `_tools/touch_baseline.js` / `touch_baseline_clean.json` / `touch_baseline_summary.json` | 全页交互元素 rect / small / tiny 清单、滚动容器、viewport/媒体查询 |
| `_tools/touch_composer.js` / `touch_composer_out.json` / `touch_composer_after_reload.json` | composer、发送、模型/账号 trigger、滚动 raw（含 overscroll） |
| `_tools/touch_settings_probe3.js` / `touch_settings_out3.json` | 设置面板 27 个控件 rect，字号箭头 17×12、开关 36×20 |
| `_tools/touch_css_font.js` / `touch_css_sum.json`、`touch_rule_count.js` | 6411 条叶子规则统计（13 `:active` / 397 `:hover` / 354 媒体保护 / 43 未保护）、12 处 <12px 文本 |
| `_tools/touch_feedback.mjs` / `touch_feedback_out.json` | `CSS.forcePseudoState` 前后 computed style 对比 |
| `_tools/touch_focus2.js` / `touch_focus2_out.json`、`touch_keyboard_check_out.json` | 键盘弹起前后视口与 composer/发送/trigger 可见性 |
| `_tools/touch_hover_count.js` / `touch_hover_targets.js` | 未保护 hover 规则统计与可见目标搜索 |
| `_shots/feel_current.png` | 平板横屏主界面（折叠侧栏 + composer） |
| `_shots/feel_state2.png` | 审查中途的自然重载页 |
| `_tools/DPI_COMPAT_TEST.md` | 手机 390dpi 参数与历史命中区发现（17×12 / 36×20） |
