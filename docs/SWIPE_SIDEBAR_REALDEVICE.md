# 侧栏双向滑动手势 —— 平板真机排查与修复报告

日期：2026-11-29
边界：**未构建、未安装 APK、未改 GitHub、未 adb 改系统设置**。adb 只用了 `input swipe`（含用于切换状态的短按式 swipe）；CDP 用于只读 DOM / 事件探针，以及把**修复后的 JS 注入隔离世界**配合真机触摸验证。验证后未改动设备系统设置。

---

## 1. 用户最终需求（按最后一条澄清）

核心是**互逆双向**：

| 手势 | 起点 | 期望 |
|---|---|---|
| 左边缘 → 右滑 | 屏幕左边缘（平板 rail 态） | 左侧栏 rail → 完整侧栏（呼出） |
| 左侧栏右边缘 → 左滑 | 完整侧栏右边缘 | 完整侧栏 → rail（滑回） |

用户先前举例的“从屏幕右边往左滑呼出右侧折叠栏”只是手势概念举例；但查清 DSH 确有右侧栏后，也把右边缘左滑适配到了真实存在的右侧栏（见 §3、§5），不局限只做一侧。

---

## 2. 真机环境

- 设备：只有平板 `20042969` 在线（`product:xun model:23073RPBFC`），density 280；手机 `ZY32MZXR7D` **离线**，无法终验。
- 物理屏：`wm size` 1200×1920（当前横屏 1920×1200）；WebView `innerWidth=1098, innerHeight=686, dpr=1.75`。
- 坐标换算：`物理 px = CSS px × 1920/1098 ≈ 1.7486`。例：CSS 20 → 物理 35；CSS 280（侧栏右缘）→ 物理 490；CSS 1086 → 物理 1900。
- 视口 1098 ≥ 768，上游 `AppFrame` 走**常驻三列 grid**，`data-sidebar-drawer` 不存在；不是抽屉模式。

截图：
- `_shots/sidebar_grid_before.png`：初始左侧栏展开、右侧栏展开。
- `_shots/right_panel.png`：**右侧栏展开态**。
- `_shots/sidebar_rail.png`：**左侧栏 rail 折叠态**（`data-sidebar-collapsed=true`，侧栏宽 56 CSS px）。

---

## 3. “右侧折叠栏”到底是什么

DSH **确实有**右侧栏，不是错觉，也不是左侧栏的别名：

- 上游包：`@deepseek-ai/dsh-client-ui-layout` 的 `AppFrame` + `@deepseek-ai/dsh-client-ui-sidebar-right` 的 `SidebarRight`。
- DOM 钩子：`[data-rightbar-col]`（class `WVjXPq_rightbarCol`），帧节点 `data-rightbar-collapsed`。
- 展开态实测：`grid-template-columns: 280px 400px 418px`，`rightCol` x=680 / w=418（左侧栏展开时）；左侧栏 rail 时为 `56px 548.286px 494px`，x=604 / w=494。
- 收起态实测：`data-rightbar-collapsed=true`，`grid-template-columns: 56px 1042.29px 0px`，`rightCol` x=1098 / w=0。
- 手动开关：
  - `[data-sidebar-right-expand]`（aria-label **“打开右侧边栏”**），收起态可见；
  - `[data-sidebar-right-toggle]`（aria-label **“收起右侧边栏”**），展开态可见；
  - `[data-sidebar-right-mode]` 全屏切换；`[data-side="rightbar"]` 是拖拽手柄。
- 面板内容：guide 入口 `data-sidebar-right-guide-entry` 有 `files` / `timeline` / `pet-chat` / 更多工具。用户截图里的“对话/轨迹”标签对应这里的**时间线 + 桌宠对话**等 tab，属于同一个右侧栏。

结论：**左侧栏和右侧栏是两个不同元素**；本次把“左边缘右滑 ↔ 左侧栏边缘左滑”做成互逆，同时让“右边缘左滑”按真实 UI 触发右侧栏。

---

## 4. 真机排查证据（修复前）

### 4.1 右边缘左滑：触摸到了页面，但脚本不认

状态：右侧栏收起 (`data-rightbar-collapsed=true`, `rightCol w=0`, `[data-sidebar-right-expand]` 可见)。

```
adb -s 20042969 shell input swipe 1900 600 1500 600 500
```

CDP document capture 探针（不修改事件）记录到完整链：
`touchstart → 多段 touchmove → touchend`，`clientX 1086 → 857`，`target = DIV.U2hvfG_scroll`，identifier 正常。**真机触摸确实到达 WebView document，没有被系统边缘手势吃掉。**

但 `__DSH_SWIPE_SIDEBAR_STATE__()`：

```
lastFire  = null
lastReject = "not-open-edge"
log 末尾 = ["not-open-edge", "not-open-edge"]
DOM: data-rightbar-collapsed 仍 true，rightCol w=0
```

根因：已安装的脚本只识别左侧栏；`collapsed()=true`（左侧栏 rail）时任何起点 x>48 都被判 `not-open-edge`，右边缘根本不在手势模型里。

### 4.2 左边缘右滑（rail 展开）在真机本来能用

```
adb -s 20042969 shell input swipe 35 600 400 600 400
→ lastFire = {close:false, via:"toggle", side:"sidebar"}
→ grid: 56px → 280px，data-sidebar-collapsed 消失
```

所以“左边缘右滑呼出”这条链本身是通的；用户体感的失败来自**右侧栏没有手势**以及**找不到对应的收起路径**。

### 4.3 侧栏最右缘的死区

从 CSS x≈274（侧栏右缘往里 6px，物理 x=480）起手左滑时，capture 探针**收不到 touch 事件**——WebView 原生滚动条命中吞事件（与上一轮报告一致）。改从 CSS x≈260（物理 x=455，往里 20px）起手即可正常收到事件。

---

## 5. 修复了什么

### `app/src/main/java/ai/deepseek/dsh/android/host/SwipeSidebarScript.kt`

1. **新增右侧栏识别**
   - `rightbarCollapsed()`：`[data-rightbar-collapsed]`；`rightbarRect()`：`[data-rightbar-col]`。
   - 右边缘带 `RIGHT_OPEN_EDGE=48`；右侧栏左边缘带 `RIGHT_CLOSE_EDGE=36`。
2. **显式方向 `dir`，不再用 `close` 反推方向**
   - 左侧栏：呼出 `dir=+1`、收起 `dir=-1`；
   - 右侧栏：从屏幕右边缘起手 `dir=-1`（收起态呼出 / 展开态收起，按当前态 toggle）；从右侧栏左边缘起手 `dir=+1`（收起）。
   - `onEnd` 统一 `if (g.dir * dx < MIN_DX) reject('short-dx')` —— 这是本轮新发现的缺陷：旧逻辑假定所有“open”都是向右滑，会让右边缘左滑永远判 `short-dx`。
3. **右边缘手势点上游按钮**
   - 呼出：`[data-sidebar-right-expand].click()`；收起：`[data-sidebar-right-toggle].click()`；不复制状态机。
4. **面板自身不再被误判为模态**：`isOwnPanel()` 同时排除左侧栏 dialog 与 `[data-rightbar-col]` / `rightbarCol`。
5. **诊断增强**：`lastFire` 增加 `side: 'sidebar'|'rightbar'`；state 增加 `rightOpenEdge/rightCloseEdge/rightbarCollapsed`；共享区 `__DSH_SIDEBAR_SWIPE_ZONE__` 增加右边缘两值。
6. 保留上一轮修复：捕获阶段监听、不 preventDefault、无 140ms 补刀、侧栏 dialog 排除、阈值 `48/36/48/0.8/1200/500`。

### `app/src/main/java/ai/deepseek/dsh/android/host/TouchContextMenuScript.kt`

- `sidebarOwns()` 把**屏幕右边缘**和**右侧栏左边缘**也划给滑动手势，长按脚本不再抢；自检 `swipeZone` 暴露右边缘阈值。

两份源码同步到 `_public/app/src/main/java/...` 镜像（hash 已核对一致）；两段 JS 均通过 `node --check`。

---

## 6. 真机 swipe 验证（修复后）

验证方式：把修复后的 JS 用 `Page.createIsolatedWorld` 注入当前页面，然后用 **`adb -s 20042969 shell input swipe`** 注入真实触摸；DOM 状态来自实时页面，`lastFire/lastReject/log` 来自注入脚本。

### 6.1 右边缘左滑 ↔ 右侧栏（互逆）

```
INIT           rightbar 展开，rightCol w=418，fire=null
swipe 1900→1500 (500ms)
  +200ms  data-rightbar-collapsed=true
          lastFire = {close:true,  via:"collapse", side:"rightbar"}
  +400ms  rightCol w=0
swipe 1900→1500 (500ms)
  +200ms  data-rightbar-collapsed 消失
          lastFire = {close:false, via:"expand",   side:"rightbar"}
  +400ms  rightCol w=418
```

另一轮从“两侧都收起”起步：右边缘左滑 → `fired:right:expand`，grid `56px … 494px`；右侧栏左边缘右滑（物理 1070→1440，避开拖拽手柄）→ `fired:right:collapse`，`rightCol x=1098 w=0`。**两种收起路径都生效。**

### 6.2 左侧栏 rail ↔ 完整侧栏（用户核心需求，互逆）

已安装 APK 的主世界脚本（真机、原生触摸）：

```
rail 态：input swipe 35 600 → 400 600 (400ms)
  → lastFire {close:false, via:"toggle"}
  → grid 56px → 280px，侧栏展开                          ✅ 滑出去

完整态：input swipe 455 600 → 150 600 (500ms)
  → lastFire {close:true, via:"toggle"}
  → grid 280px → 56px（约 400ms 内完成），data-sidebar-collapsed=true  ✅ 滑回来
```

修复版脚本注入隔离世界后同样记录到 `start:left:open → fired:toggle`；某次隔离世界回放出现 `too-slow`（见 §8 限制），但主世界同参数真机 swipe 正常触发，事件探针实测触摸时长 499–737ms，均小于 `MAX_MS=1200`。

---

## 7. 为什么这次真机能定位、上轮 CDP 合成事件没发现

- CDP `Input.dispatchTouchEvent` 与 `adb input swipe` 都把 touch 送进 document；本次 capture 探针证明**真机触摸确实到达**，排除了系统手势吞噬。
- 真正的差异不是“CDP vs 真机”，而是**手势模型缺了右侧栏实体和方向语义**：旧脚本只建模左侧栏，右边缘起点一律 `not-open-edge`；新增右侧栏后若仍用 `close` 反推方向，右滑又会被判 `short-dx`。两个问题都靠真机日志 `lastReject` 暴露，纯 CDP 成功用例覆盖不到。

---

## 8. 限制与待主 agent 终验

1. **未构建/未安装**：修复只在源码 + CDP 隔离世界验证；真机触摸是真的，但跑的是注入的 JS，不是新 APK。主 agent 统一构建安装后需按 §6 复测。
2. 手机 `ZY32MZXR7D` 离线，**抽屉态（viewport<768）本轮未真机终验**；上一轮的抽屉态修复逻辑保留未动。
3. 左侧栏最右约 4–6 CSS px 是原生滚动条死区，收起手势请从侧栏右缘往里约 20 CSS px 起手（本报告用物理 x=455）。
4. 右边缘左滑对右侧栏是 **toggle**：收起态呼出、展开态收起；若产品上希望它改为控制左侧栏，需要明确取舍（当前按真实 UI 适配）。
5. 隔离世界回放偶发 `too-slow`：CDP 隔离世界事件派发时序与主线程不完全一致；主世界同参数触摸 499–737ms，未触发该拒绝。
6. 系统级左/右边缘返回手势未在本设备出现冲突；其它 ROM 上若系统优先消费边缘区域，WebView 层无法绕过。
7. 右边缘起手点用物理 x=1900（约 CSS 1086，距右缘 12 CSS px），不是贴最边 1–2 px，避免边缘系统手势与滚动条。

---

## 9. 改动文件

- `android/app/src/main/java/ai/deepseek/dsh/android/host/SwipeSidebarScript.kt`（双向 + 右侧栏手势，诊断增强）
- `android/app/src/main/java/ai/deepseek/dsh/android/host/TouchContextMenuScript.kt`（右边缘区域让位 + 自检）
- `_public/app/src/main/java/ai/deepseek/dsh/android/host/{SwipeSidebarScript,TouchContextMenuScript}.kt`（镜像同步）
- `android/_tools/SWIPE_SIDEBAR_REALDEVICE.md`（本报告）
- 验证脚本（只读/临时）：`_tools/{_swipe_probe,_swipe_state,_right_panel_probe,_point_probe,_trace_delta,_swipe_trace_install,_swipe_fixed,_touch_fixed}.js`、`_tools/{cdp_quiet_eval,rightbar_swipe_verify,rightbar_close_probe,left_swipe_verify}.mjs`、`_tools/_extract_js.cjs`
- 截图：`android/_shots/{sidebar_grid_before,right_panel,sidebar_rail}.png`
