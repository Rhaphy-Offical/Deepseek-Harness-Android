# DSH 右键 / hover 内容在 DSHA Android WebView 下的适配排查报告

> 只读排查。未改源码、未构建、未装 APK、未改设备持久状态；CDP 仅做 DOM/样式读取与一次瞬态长按手势观察（已用 Escape 关闭弹出的菜单）。
> 设备：平板 `20042969`（手机 `ZY32MZXR7D` 未连接）。时间盒内完成；未测项在文末如实列出。

---

## 0. 环境结论（CDP 实测）

页面：`http://127.0.0.1:3080/preview-app/preview.html`，`data-platform="android"`，UA 含 `DSHAndroid/1.0`、Chrome/131 Android WebView。

`_tools/hover_probe1.js` 实测输出（原样摘录）：

```json
{
  "href": "http://127.0.0.1:3080/preview-app/preview.html",
  "maxTouchPoints": 5, "ontouchstart": true,
  "anyHoverHover": false, "hoverHover": false,
  "pointerFine": false, "pointerCoarse": true,
  "platformAttr": "android", "dpr": 1.75, "viewport": [1098, 686],
  "counts": { "title": 2, "contextMenuTrigger": 26, "treeitem": 27,
              "textSource": 0, "tooltip": 0, "menu": 0, "buttons": 117 },
  "hoverRuleCount": 43
}
```

`_tools/hover_probe3.js` 实测媒体查询：

```json
{"(hover: none)":true,"(hover: hover)":false,"(any-hover: none)":true,
 "(any-hover: hover)":false,"(pointer: coarse)":true,"(pointer: fine)":false}
```

即：**CSS 的 `:hover` / `@media (hover: hover)` 整类规则在当前 WebView 中永不命中**；`(hover: none)` 分支命中。JS 侧 `matchMedia('(any-hover: hover)')` 为 `false`，上游凡是据此做的 touch 保护都会生效（这既避免了一些问题，也意味着 hover 内容不会被自动补偿）。

第二屏（进入会话后）同样实测到 `title` 属性承载的说明文字：

```json
"titleSamples":[
 {"tag":"SPAN","title":"处理代码、文件和资料，适合大多数任务。Agent 会按需使用检索、编辑和终端等工具。","cls":"wiDGHq_label"},
 {"tag":"BUTTON","title":"DeepSeek-V4.1-Flash · High","cls":"XgL0oq_trigger"}
]
```

来源：上游 `packages/client/ui-model-selection/src/client/ModelSelect.tsx:498`（`title={triggerLabel}`）。原生 `title` 气泡在触摸设备上没有可靠的显示路径。

---

## 1. 依赖右键 / hover 的功能清单 + 证据

### 1.1 右键（`contextmenu`）触发

| 功能 | 上游证据（文件:行号） | 触摸可达性判断 |
|---|---|---|
| 通用右键绑定工厂 `getTriggerProps`：只挂 `onContextMenu` + `onKeyDown`，没有 `onClick` | `packages/client/ui-context-menu/src/client/trigger.ts:25-39` | **高风险**：没有 click 路径 |
| 工作区行 / 会话行右键菜单（重命名、删除、归档、置顶等） | `packages/client/ui-workspace/src/client/rows/Rows.tsx:209,575`；菜单动作 `ui-workspace/src/client/index.ts:330-349` | 有 `contextMenu.button` 省略号兜底（`Rows.tsx:232,658`）→ 可达 |
| 侧栏文件树的文件/目录右键（复制路径、下载、另存为、复制图片） | `ui-sidebar-files/src/client/FileTree.tsx:230-249`（仅 `rowTriggerProps`）；`FileNavigator.tsx:260-264`；动作 `ui-file-actions/src/client/context-menus.tsx:48-100` | **高风险**：无省略号按钮，只有右键 |
| 面包屑/当前目录右键 | `ui-sidebar-files/src/client/FilesBody.tsx:77` | **高风险**（同上） |
| Markdown 文件链接 / URL / 图片右键 | `ui-primitives/src/markdown/render.tsx:613`；`ui-chat/src/client/chat/ChatView.tsx:70-81,277`；`ui-tool/.../web-row.tsx:35-47` 等 | 部分图片/文件行有省略号；纯文本链接无 → 部分不可达 |
| 右侧栏 tab 右键（关闭/关闭其他/关闭右侧） | `ui-sidebar-right/src/client/index.ts:141-158`；`SidebarRight.tsx:393-395` | 未见通用省略号兜底 → 高风险 |
| 会话头部 / 项目行右键 | `ui-conversation/src/client/skeleton/ConversationSession.tsx:180,211`；`ui-session-panel/src/client/ProjectRow.tsx:28-48`（有省略号） | 部分可达 |
| 聊天正文选中文本右键（引用/复制等） | `ui-chat/src/client/chat/text-interaction.ts:223-253`（`root.addEventListener('contextmenu')`）；contract `ui-conversation/src/client/contract/text-interaction.ts:5` | 选中文本时 `selectionchange` 会派发 `trigger:'selection'`（`text-interaction.ts:183-196`）→ 有替代路径；右键专用菜单项仍不可达 |
| 轨迹时间线右键（防止浏览器菜单） | `ui-trajectory/src/client/TrajectoryTimeline.tsx:603-609` | 仅阻止默认，功能性低 |
| 全局 contextmenu 关闭监听 | `ui-context-menu/src/client/index.ts:148-160` | 说明整套菜单体系以 `contextmenu` 为规范手势之一 |

**CDP 实测证据（React props，非 DOM 原生 listener）**：`_tools/hover_probe2.js` 在当前页面找到 35 个带 `onContextMenu` 的可见元素；示例：

```json
{"tag":"DIV","label":"mods","cls":"_8CYaja_projectRow",
 "keys":["onClick","tabIndex","onContextMenu","onKeyDown","draggable",...]},
{"tag":"DIV","label":"推荐几个dsh插件23分钟","cls":"_8CYaja_sessionRow _8CYaja_selected",
 "keys":["tabIndex","onClick","onKeyDown","onContextMenu","onPointerEnter","onPointerLeave",...]},
{"tag":"A","label":"https://cdn.dsh.so/market/index.json","keys":["tabIndex","onContextMenu","onKeyDown","onClick"]}
```

`_tools/cdp_listeners.mjs` 对 `[data-context-menu-trigger]` 与 `[data-row-key]` 得到只有 React 委托层之外的 `click` 原生 listener；说明 `onContextMenu` 走 React 根委托，不能用 `DOMDebugger.getEventListeners` 看到——这也是必须用 React props 读取的原因。

省略号按钮存在且可见（CDP）：

```json
{"tag":"BUTTON","aria":"工作区“mods”的操作","rect":[214,272,24,24],"display":"flex"}
```

### 1.2 hover / tooltip 触发

| 功能 | 上游证据 | 触摸表现 |
|---|---|---|
| 通用 Tooltip：touch 直接 `return`；只有 `openOnClick` 的少数实例支持点击固定 | `ui-primitives/src/Tooltip.tsx:234-268`（尤其 236-238、248-260）；`openOnClick` 使用点仅 9 处，如 `ui-chat/.../StatsPills.tsx:186`、`ui-file-navigator/...:128`、`ui-plugin-manager/.../PluginManagerPage.tsx:1742` | **绝大多数 tooltip 文案在触摸下永不显示** |
| 通用 HoverCard：touch 直接 `return`，点击反而 `dismissFromAnchor` 关闭 | `ui-primitives/src/HoverCard.tsx:330-348` | workspace/session 的 cwd、创建时间、状态详情（`ui-workspace/.../Rows.tsx:257-271,671-686`）在触摸下不可见 |
| 行内快捷操作（归档/置顶）由 hover 控制显示 | `ui-workspace/.../Rows.module.css:303-345`；`@media (hover:none)` 故意隐藏 `rowQuickActions` 子项 | 设计上改为省略号菜单，不算 bug；但属于“hover 内容消失”的来源 |
| 审批风险提示 HoverCard | `ui-approval/src/client/ApprovalWarning.tsx:37,82-91` | 已有 `onClick=show` 兜底，触摸可用 |
| 子代理谱系切换器（hover 打开） | `ui-subagent/src/client/SubagentHeaderLineage.tsx:129,138,185-186` | `pointerType==='touch'` 被显式排除，仅有 `onClick` 打开 → 可读，但 hover 自动展开没有 |
| Jobs 停止按钮 hover 进入 “确认停止” 态 | `ui-jobs/src/client/JobsSection.tsx:275-276` | 触摸无法 arm，首次点击即执行停止，缺确认缓冲 |
| Turn 导航条的预览气泡 | `ui-chat/src/client/chat/TurnNavigator.tsx:238-242,267-270` | 设计为 hover 预览；触摸无预览（点击仍可跳转） |
| 命令弹层选项 hover 高亮 | `ui-commands/src/client/PopupSelectView.tsx:144` | 触摸下靠点击选中可行，高亮预览丢失 |
| 时间线 hover 线 / “加载更早”提示 | `ui-trajectory/src/client/TrajectoryTimeline.tsx:214-227,600-623` | hover 线不显示；按钮点击仍可用 |
| 首页 fish hover 动画 | `ui-conversation/src/client/skeleton/EmptyHero.tsx:143-149` | 纯装饰，缺失可接受 |
| 原生 `title` 属性说明 | `ModelSelect.tsx:498` 等；CDP 实测 2 个 | 触摸下没有可靠显示 |
| 运行时插件注入的 `:hover` 规则 | CDP `hoverRuleCount=43`，样例 `.dsm-workbuddy-*.hover`、`.dsh-pet-*.hover`、`.pet-chat-*.hover` | 都是视觉态；`hover:hover=false` 时样式不生效（多为次要反馈） |

---

## 2. 失效原因（机制）

1. **Gestalt 不匹配**：Web 端把 `contextmenu` 作为“对象操作菜单”的规范手势（`trigger.ts:25-39`），Android WebView 的触摸没有右键。省略号按钮 `contextMenu.button` 只为**部分**目标提供 click 兜底。
2. **长按 ≠ contextmenu（实测）**：`_tools/cdp_longpress_probe.mjs` 对一个可见 `[data-context-menu-trigger]`（"更多操作"）做 900ms CDP 触摸长按，捕获到的只有 `pointerdown-touch`，**没有 `contextmenu` 事件**；抬手后触发 `click`，菜单才打开：

```json
"during": {"menus":0,"expanded":0,
 "events":[{"type":"pointerdown-touch","tag":"use"},{"type":"pointerdown-touch","tag":"use"}]},
"after":  {"menus":1,"expanded":1,"events":[/* 仍无 contextmenu */]}
```

   即：**Android WebView 长按不会为普通元素合成 DOM `contextmenu`**。只依赖 `onContextMenu` 的控件（文件树行、tab、链接）在触摸下无路可达。（注：该手势作用在带 click 兜底的按钮上，所以菜单是由 click 打开的；对没有 click 兜底的目标，长按预计无效果。）
3. **hover 媒体查询恒假**：`(hover: hover)` / `(any-hover: hover)` 均为 false，CSS `:hover` 规则与 JS 的 hover 分支全部不执行。上游对 touch 做了保护（`Tooltip.tsx:236-238`、`HoverCard.tsx:330-332`、`ApprovalWarning.tsx:37`），但**保护只避免误触，并没有把内容转成可触摸入口**。
4. **样式层已做对的部分**：`@media (hover:none)` 让行级省略号按钮常显（`Rows.module.css:326-331`），CDP 中 26 个 `data-context-menu-trigger` 均可见；因此工作区/会话菜单本身不是故障点。

---

## 3. DSHA 已有适配机制（排查结论）

- `app/src/main/java/ai/deepseek/dsh/android/host/` 下全部 `*Script.kt` 已逐个检查关键词 `touch / pointerType / hover / contextmenu / longpress / any-hover / mouseenter`：**无任何匹配**。DSHA 目前**没有**“右键/hover 转点击/长按”的注入脚本。
- 可参考的同类模式：`host/ModelPickerStyleScript.kt:15-104`（全局 CSS + MutationObserver 定位修正，带 `window.__DSH_MODEL_PICKER_STYLE__` 幂等标记，只约束目标类、不碰其他菜单）。
- 接入点：`host/InjectedScripts.kt:37-54` 在 `MainActivity.onPageStarted` 经**单次** `evaluateJavascript` 注入（`MainActivity.kt:318`）。新增脚本只需在 `InjectedScripts.ALL` 中追加一行即可；document-start 脚本是另一组（`MainActivity.kt:292-302`），本适配不需要上移到那里。
- `MainActivity.kt:360` 已 `setSupportMultipleWindows(true)`（为 OAuth `window.open`），与 contextmenu 无关；`WebViewClient` 未覆写原生 context menu。

---

## 4. 通用适配方案（按优先级）

> 原则：**不逐插件 hack**。优先“手势桥 + 全局样式镜像”，只在确实无法从宿主侧通用解决时才建议上游源码一行式改动。

### P0 — 全局“长按 → 合成 contextmenu”桥（DSHA 侧，新文件）

新增 `app/src/main/java/ai/deepseek/dsh/android/host/TouchGestureScript.kt`，在 `InjectedScripts.ALL` 中紧跟 `ModelPickerStyleScript.SCRIPT` 之后拼接。要点：

- 幂等标记 `window.__DSH_TOUCH_GESTURE__`。
- `touchstart`（capture，非 passive）记录 `target / x / y / 时间戳`，启动 **500ms** 定时器；`touchmove` 位移 > 10px、`touchend`、`touchcancel`、滚动一律取消。
- 定时器触发时：
  - 从命中元素向上找最近的可菜单目标：`[data-context-menu-trigger]`（已有 click 兜底→跳过）、带 React `onContextMenu` prop 的元素、`[data-row-key]`、`[data-files-entry]`、`[data-text-interaction-source]`、`a[href]`、`[role="treeitem"]`。
  - 跳过 `input / textarea / [contenteditable="true"]` 与 `[data-text-interaction-source]`（这些有 selection 路径，交给原生选词）。
  - 在该元素上 `dispatchEvent(new MouseEvent('contextmenu', {bubbles:true, cancelable:true, button:2, buttons:2, clientX, clientY}))`；保留真实坐标，避免上游 `trigger.ts:30` 的 `(0,0)` 兜底。
  - **必须抑制随后的 click**：设置一次性 capture 阶段 `click` 监听 `preventDefault()+stopPropagation()`，否则文件行会被同时“打开”。
  - 加 `window.__DSH_TOUCH_GESTURE_LONGPRESS__` 标志，避免与 native trusted `contextmenu` 重复（只处理 `!event.isTrusted` 的合成事件由应用侧自然消费，不做二次派发）。
- 不 `preventDefault()` `touchstart`，保留滚动与文本选择；只在长按时给一次轻量 `navigator.vibrate?.(10)`（可选）。
- 收益：文件树、tab、链接、图片等**无省略号**目标立刻可操作。

### P1 — hover 内容转可读（上游一行式 + DSHA 兜底）

1. **上游通用改法（推荐）**：`ui-primitives/src/Tooltip.tsx` 把 `openOnClick` 默认值改为“触摸环境为真”，例如 `openOnClick = !window.matchMedia('(any-hover: hover)').matches`；`HoverCard.tsx:330-348` 在 `pointerType==='touch'` 时改为点击打开（当前 `onClickCapture={dismissFromAnchor}` 会关闭）。两处都是组件层一次性改动，覆盖全部插件，符合通用适配要求。
2. **DSHA 侧兜底（若暂不改上游）**：在同一 `TouchGestureScript` 中做“轻点显示说明气泡”：
   - `touchstart` 时取 `closest('[title], [aria-label]')`，若有文本则创建固定定位气泡显示该文本，2s 后或下一次触摸移除；坐标按 `getBoundingClientRect()` 并夹在视口内。
   - 这直接解决 CDP 实测到的 `title` 说明（模型选择器、模式标签）以及图标按钮的 `aria-label`；不覆盖深层 Tooltip 的富文本（快捷键提示等），如实标注为部分覆盖。
   - 不要在 `[role="menu"]`、`[role="dialog"]` 内部弹气泡，避免干扰模型菜单 / 设置面板 / 悬浮窗。

### P2 — `:hover` 样式镜像到 `:active` / `:focus-visible`（DSHA 侧，同一脚本或独立 `TouchHoverStyleScript.kt`）

- 在 `document` 就绪后遍历 `document.styleSheets`（同源，失败即跳过）：对每条 `CSSStyleRule`，若 `selectorText` 含 `:hover` 且不含 `::`（排除 `::-webkit-scrollbar-thumb:hover`），生成两份副本，分别把 `:hover` 替换为 `:active` 与 `:focus-visible`，全部塞进一个 `<style data-dsh-touch-hover>`，并包在 `@media (hover: none)` 内。
- 幂等 + MutationObserver 防重复；只复制规则，不改原规则。
- 作用：pet / workbuddy 等运行时插件的 43 条 hover 视觉态、以及上游未被 `(hover:none)` 覆盖的 hover 反馈在触摸时可见。
- 风险：`:focus-visible` 在部分 Android WebView 点击后会保持，导致“高亮卡住”；可只镜像 `:active`，或给 `:focus-visible` 副本加 `body:not([data-dsh-touch-active])` 门闩。建议先只做 `:active`，真机确认后再开 `:focus-visible`。

### P3 — 明确不做（记录，不实施）

- TurnNavigator 预览、时间线 hover 线、Jobs 停止确认、PopupSelect 高亮、子代理谱系 hover 自动展开：这些是桌面交互范式的产品行为，宿主侧全局注入无法无副作用地补偿；应由上游在 touch 下定义替代交互。DSHA 不要按类名 hack。

### P4 — WebView 设置

- `setSupportMultipleWindows(true)` 已开启（OAuth 用），**无需改**。
- 不建议覆写 `WebView` 的原生 context menu / `setOnCreateContextMenuListener(null)`：长按选词、复制仍是有效能力，禁用会伤害输入体验；DOM 层合成事件已足够。
- 不建议全局禁用 text selection CSS：会破坏引用/复制功能。

### 风险清单

- 长按与点击语义冲突：必须用一次性 click 抑制，且位移阈值取消，否则滚动/点开文件被误吞。
- 与模型菜单、workspace 行、悬浮窗冲突：桥只绑定“具备 `onContextMenu`/已知 data 属性”的元素；弹气泡排除 `[role=menu|dialog]`；`ModelPickerStyleScript` 的 `XgL0oq_*` 范围不动。
- 合成 `contextmenu` 为 `isTrusted=false`，某些库会忽略；上游 React 委托不会区分，实测路径可用（但需在真机回归）。
- 幂等：脚本需与 `InjectedScripts.ALL` 的多次 `onPageStarted` 注入兼容（用全局标记）。

---

## 5. 后续真机验证建议（主 agent 执行）

1. **基线**：`adb -s 20042969 exec-out screencap -p > _shots/hover_baseline.png`；CDP `node _tools/cdp_eval_quiet.mjs _tools/hover_probe1.js` 复核 media 查询。
2. **文件树右键替代（P0，主验证）**：打开任一会话 → 侧栏文件面板 → 长按一个文件行 500~700ms → 截图 `_shots/hover_file_longpress.png`；期望出现“复制路径/下载/另存为”菜单，且文件**没有**被打开；再单击同一行确认仍能打开文件（回归）。
3. **tab 右键替代**：右侧栏打开多 tab → 长按 tab → 期望“关闭/关闭其他/关闭右侧”；单击仍切换 tab。
4. **滚动冲突**：在文件树/会话列表上长按后滑动 → 期望只滚动、不弹菜单。
5. **已有省略号不回归**：长按工作区/会话行的省略号按钮 → 仍只开一次菜单（`[role=menu]` 数为 1），不要双开。
6. **title 气泡（P1）**：轻点模型选择器触发器与模式标签 → 截图 `_shots/hover_title_bubble.png`；期望说明文字可见、2s 后消失；再点模型菜单确认菜单正常打开（`ModelPickerStyleScript` 未受影响）。
7. **HoverCard（P1，若改上游）**：长按/轻点工作区行 → 期望 cwd/创建时间卡片可见且可复制；点击省略号仍能开菜单。
8. **样式镜像（P2）**：长按带 `:hover` 反馈的插件按钮（如 workbuddy/pet）→ 截图确认按压态可见；松手后确认高亮不残留。
9. **悬浮窗/设置面板回归**：打开悬浮窗与设置 → 确认菜单、气泡不穿透、无重复 section。
10. **CDP 断言**：长按前后用 `_tools/cdp_longpress_probe.mjs` 模式捕获事件数组，确认出现 `contextmenu` 且只出现一次；菜单数从 0→1。

---

## 6. 未测项 / 不确定处（如实标注）

- **未对“纯 `onContextMenu`、无 click 兜底”的文件行做真机长按验证**：当前页面进入会话后文件树未展开/目标不在视口，CDP `scrollIntoView` 对虚拟列表无效；报告中“长按会失效”是基于 `trigger.ts` 只有 `onContextMenu` + 前述按钮长按实测无 `contextmenu` 的推断，**需要主 agent 按 §5.2 真机确认**。
- **原生 `title` 气泡在 Android WebView 长按是否显示**：未验证；报告按“不可靠”处理，P1 兜底方案不依赖它。
- **文本选中态的 `contextmenu`**：未实测；上游 `selectionchange` 路径存在，但右键专属动作（如引用）是否可达未验证。
- **43 条运行时 `:hover` 规则中是否有功能性（display/opacity）规则**：未在运行时 CSSOM 逐条展开，按“视觉态”归类；P2 方案若发现功能性规则需单独复核。
- **手机 `ZY32MZXR7D`**：未连接，所有设备侧结论仅来自平板 `20042969`。
- **`_tools/cdp_longpress_probe.mjs` / `cdp_longpress_text.mjs` / `hover_probe*.js` / `cdp_listeners.mjs` 为本报告新建的只读探针**，未修改任何应用源码；`cdp_longpress_probe` 最后按 Escape 关闭了菜单。
