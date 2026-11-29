# DSHA 高 DPI / 屏幕尺寸兼容性测试报告

- 测试设备：`ZY32MZXR7D`（motorola XT2537-4，Android 16）
- 测试方式：只读 CDP 探针 + 截图；**未修改任何 App 源码**。仅在 `_tools/` 新增测试探针脚本（`dpi_*.js` / `dpi_*.mjs`）。
- 测试时间盒：60 分钟。后段设备被主 agent 接管（写 API Key / 选工作区 / 验证修复），因此部分项目未完成，均如实标注「未测」。
- 截图目录：`D:\dsh plus\android\_shots\`

---

## 1. 设备参数对比

| 参数 | 新设备 ZY32MZXR7D（本次实测） | 旧设备 Redmi Pad SE（参照） |
|---|---|---|
| 机型 | motorola XT2537-4 | Redmi Pad SE（adb `20042969`） |
| Android | 16 | 15（来自既有报告） |
| 物理分辨率 | 1080×2400；当前横屏 `cur=2400x1080` | 约 1920×1200（任务描述） |
| `wm density` | 390（`Physical density: 390`） | 280（`FLOAT_WINDOW.md` 记录） |
| `devicePixelRatio` | **2.4375** | **1.75**（`ui_layout_fix_report.md` / `workspace-perf/REPORT.md`） |
| CSS viewport | `innerWidth=984`, `innerHeight=443`；`screen=985×444` | `1098×686` |
| `visualViewport` | `984.6×443.1`, `scale=1`, `offsetLeft/Top=0` | `scale=1` |
| 方向 | `landscape-primary`（ROTATION_90） | 横屏 |
| 根字号 | `html/body font-size: 16px`，正文样本 12–16px | — |
| 备注 | 横屏时 `dw=985dp`、`dh=443dp`，CSS px ≈ dp；物理像素 = CSS px × 2.4375 | 旧机参数来自本地既有报告，本次未重新实测 |

**关键换算**：新机上 1 CSS px ≈ 2.4375 物理 px；200 CSS px 固定宽度菜单 ≈ **487 物理 px**（约占 2400px 屏宽的 20%），2400×1080 横屏下并不算过宽。

---

## 2. 测试清单结果

| # | 项目 | 结果 | 截图 / 证据 |
|---|---|---|---|
| 1 | 启动页 / 空白态 | ✓ | `dpi_home.png`（已有，深色横屏，侧栏与标题正常）；`dpi_metrics_probe.js`：`dpr=2.4375`, `inner=984×443`, `root/body=16px`，侧栏图标 28px、文字 14px，标题「探索未至之境」清晰不溢出。 |
| 2 | 设置面板 | ◐ 部分 | `dpi_settings_general.png`（通用设置，✓）、`dpi_current0.png`（模型页，✓）；设备权限 / 内置插件 / Agent 预设 / 关于页未逐一截图（设备被接管）。 |
| 3 | 模型选择两级菜单 | ◐ 部分 | 位置探针见 §3.1；`dpi_menu_level1.png`（模型菜单，位置正确）；**用户报告的「菜单跑到右下角」已定位根因（见 §3.2）**。二级列表因设备无 API Key、模型不可用（`暂无可用模型`）未测。 |
| 4 | 悬浮窗 | 未测 | 需要工作区 + 真实对话，设备交接期间未完成。 |
| 5 | 工作区选择对话框（SAF） | 未测 | 同上。 |
| 6 | 插件面板卡片网格 | 未测 | 设置页 `内置插件` tab 已确认存在，但未截图验证网格。 |
| 7 | dsh-pet 桌宠 | 未测 | 未见桌宠渲染；设置页导航项为 `通用设置/模型/内置插件/Agent 预设/设备权限/关于`，**无「桌宠配置」入口**（可能不在设置内）。 |
| 8 | 通用布局 / 键盘 | ◐ 部分 | 见 §3.3 观察；未发现文字重叠；键盘弹起遮挡未测。 |

---

## 3. 详细发现

### 3.1 模型菜单本身定位是**正确**的（公式没问题）

点击右下角 trigger 后实测（CSS px）：

```
trigger button.XgL0oq_trigger : x=773.4  y=375.1  w=124.3  h=28  right=897.7
menu    ._59QN7a_surface.XgL0oq_menu :
  第 1 次（暂无可用模型）: x=698  y=269  w=200  h=98   right=898  bottom=367
  第 2 次（signedOutMenu）: x=698  y=237  w=200  h=129.6 right=898  bottom=366.6
computed: position:fixed; left:698px; top:269px/237px; z-index:1100; transform:none
祖先链：menu → body → html，全部 transform/filter/perspective/contain = none
```

关系计算：

- 菜单右边缘 − trigger 右边缘 = **+0.3 px** → 右对齐 ✓
- 菜单底边 − trigger 顶边 = **−8.1 px** → 上方间距 8px ✓
- `dpr=2.4375`, `visualViewport.scale=1`, `offsetLeft/Top=0`, `getBoundingClientRect()` 与 CSS `left/top` 同为 CSS px → **不需要任何 DPR / 物理像素换算**。

结论：`fixMenus` 中 `left = tr.right - width`、`top = tr.y - h - 8` 在 390dpi 横屏手机上的坐标系、间距、宽度都是对的；固定 200 CSS px 也合适。

证据：`dpi_menu_level1.png`、探针 `dpi_menu_probe.js` / `dpi_ancestor_probe.js`。

### 3.2 【严重 / 已确认根因、主 agent 修复中】所有弹层被强行搬到模型 trigger 位置

**症状**：点左下角账号按钮（`191******51`），弹出的「设置 / 意见反馈 / 退出登录」菜单**不在账号按钮旁**，而是出现在右下角模型 trigger 上方——即「菜单弹出的位置不是点击位置」。

实测坐标（CSS px）：

```
账号按钮 button.ErjMVa_trigger(aria-label="账号菜单"):
  x=8  y=401.1  w=264  h=32  right=272   bottom=433.1
模型 trigger button.XgL0oq_trigger:
  x=773.4  y=375.1  w=124.3  h=28  right=897.7
账号菜单 ._59QN7a_surface.SFqIKW_list.ErjMVa_signedOutMenu:
  x=698  y=237  w=200  h=129.6  right=898  bottom=366.6
  computed: position:fixed; left:698px; top:237px
```

- 账号菜单右边缘比账号按钮右边缘偏 **626 CSS px ≈ 1526 物理 px**（几乎横跨整个屏幕），却与模型 trigger 右边缘只差 0.3px。
- 菜单还被 `menuCSS` 染成白底卡片（账号菜单本应是深色卡片）。
- 证据：`dpi_account_menu_probe.js` 输出、`dpi_account_menu_wrongpos.png` / `dpi_account_menu_cdpshot.png`（截图时菜单因失焦自动关闭，DOM 探针数据是可靠证据）。

**精确根因**（非坐标系、非 DPR、非 visualViewport）：
`ModelPickerStyleScript.kt` 的 `fixMenus()` 与 `menuCSS` 使用了**通用类选择器** `[class*="_59QN7a_surface"]`。该类是 DSH 所有 Popover 弹层的通用 surface 类（账号菜单、设置菜单、权限菜单等都会带上），并非模型菜单专属。`fixMenus()` 用 `querySelectorAll` 把所有匹配元素都按 `[class*="XgL0oq_trigger"]`（模型 trigger）的 rect 强制定位，于是任何弹层都被搬到右下角模型 trigger 处。

源码位置（当前工作区，主 agent 已改、尚未构建）：
- `android/app/src/main/java/ai/deepseek/dsh/android/host/ModelPickerStyleScript.kt:33` — `menuCSS` 选择器
- 同文件 `:59` — `fixMenus()` 的 `querySelectorAll` 选择器

主 agent 已执行的修复方向（本报告确认正确）：把两处选择器都收窄为**仅** `[class*="XgL0oq_menu"]`。

补充建议（可选加固）：
1. 用 trigger 自身容器限定作用域，例如 `trigger.closest('[class*="XgL0oq_root"]')?.querySelectorAll('[class*="XgL0oq_menu"]')`，避免未来上游换类名再次误伤。
2. 不要再用 `_59QN7a_surface` 这类通用前缀做业务样式/定位钩子；如需给菜单加白底，应限定到 `XgL0oq_menu` 或其子级。
3. 修复后必须重新构建安装 APK，并在新设备上复测：账号菜单应出现在左下角账号按钮上方、`设置` 可点开；模型菜单仍保持右对齐 + 8px 间距。

### 3.3 通用布局观察（低 / 中）

1. **设置页内容很高但可滚动**：通用设置页 dialog 为 `x=92.3,y=24,w=800,h=395.1`，完全在视口内 ✓；但内部 section 高 **1104.2 CSS px**（bottom=1182.2），远超视口 443px。实测内容区有滚动条，滚动可用，未见内容被永久裁掉。证据：`dpi_settings_general.png`、`dpi_settings_tab.js`。
2. **小按钮**：设置页检测到若干 hit area 偏小的控件：`17×12`、`36×20` CSS px（≈`41×29`、`88×49` 物理 px）。主要是字号输入的 spinner 箭头和少量图标按钮；在 390dpi 手机上偏小，建议主 agent 评估是否放大到 ≥24 CSS px（≈58 物理 px）。证据：`dpi_settings_tab.js` 的 `smallBtns`。
3. **加载/旋转瞬态视口**：一次探针曾读到 `innerHeight=103`（屏幕 444dp），稍后恢复 443；对应 CDP target 描述 `height=252` 物理 px。疑似 WebView 在启动/旋转过程中短暂按极小高度布局。因 `fixMenus` 每 600ms 重跑且 MutationObserver 兜底，未造成持续错位，但**若菜单恰在瞬态窗口打开可能短暂错位**；建议主 agent 评估是否需要等待布局稳定再定位。
4. 未观察到文字重叠、溢出到屏幕外无法召回、或按钮完全不可点的情况（已测页面）。

### 3.4 待修复确认后的复测项

- 账号菜单位置与「设置」入口可点性（修完先测这个）。
- 有模型时的两级菜单：一级（模型/推理等级/智能体团队协作）与二级列表的位置、200px 宽度、文字换行；等主 agent 写入 API Key 后测。
- 设置页其余 tab（设备权限 / 内置插件 / Agent 预设 / 关于）逐页截图。
- 权限下拉菜单（`PermissionSelect`，`side="top" portal`）在新机上的位置；旧机已有 `UiLayoutFix` 处理 anchor() 不支持问题，新机需复核是否同样生效。
- 悬浮窗 Logo / 卡片（300dp）/ 消息气泡、SAF 对话框、插件网格、dsh-pet、键盘遮挡。

---

## 4. 总体结论

- **高 DPI 基本可用**：390dpi 横屏手机上主界面、设置面板、侧栏、字号、图标尺寸整体协调，CSS px 坐标系与 `getBoundingClientRect()` 一致，固定 200 CSS px 菜单宽度合适，无需为 DPR 做特殊换算。
- **必须修**：仅一处严重问题——通用弹层选择器导致「所有菜单跑到右下角模型 trigger 位置」（§3.2），已由主 agent 定位并修复中，需重新构建后复测。
- **建议优化**：设置页小按钮命中区（§3.3-2）、WebView 启动/旋转瞬态视口（§3.3-3）。
- **尚未覆盖**：悬浮窗、SAF、插件网格、桌宠、真实对话下的二级模型菜单、键盘遮挡——因设备被主 agent 接管而未测，不能判定通过。

---

## 5. 证据文件索引

| 文件 | 内容 |
|---|---|
| `dpi_home.png` | 启动/空白态横屏深色界面（任务提供） |
| `dpi_current0.png` | 设置 → 模型 页（API 密钥输入态） |
| `dpi_menu_level1.png` | 模型 trigger → 一级菜单，右对齐 +8px，位置正确 |
| `dpi_account_menu_wrongpos.png` / `dpi_account_menu_cdpshot.png` | 账号菜单被搬到右下角（截图时菜单已失焦关闭，以 DOM 探针为准） |
| `dpi_settings_general.png` | 设置 → 通用设置页，内部滚动条可见 |
| `dpi_metrics_probe.js` / `dpi_metrics2_probe.js` | dpr / inner / screen / visualViewport / 字号 |
| `dpi_menu_probe.js` / `dpi_ancestor_probe.js` / `dpi_account_menu_probe.js` / `dpi_open_account.js` | 菜单位置与祖先链 |
| `dpi_settings_tab.js` / `dpi_shot.mjs` / `dpi_runner.mjs` / `dpi_find.js` / `dpi_click.js` / `dpi_ancestor_probe.js` 等 | 通用只读探针（新增，未触碰 App 源码） |
