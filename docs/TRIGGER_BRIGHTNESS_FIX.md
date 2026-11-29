# 右下角模型触发器暗色主题"太暗"修复报告

日期：2026-11-29（时间盒 45 分钟内完成）
范围：仅改 Kotlin 注入样式源码；**未构建、未安装、未 adb 改状态、未改定位逻辑、未碰其他功能**。

## 1. 结论（原因）

用户反馈"右下角按钮似乎有点太暗了"。CDP 只读排查后确认是两个叠加原因，**不是** TouchFeel 的按压 filter 常驻：

1. **选择器子串误命中（主因之一）**
   `ModelPickerStyleScript.kt` 原注入选择器为 `[class*="XgL0oq_trigger"]`。
   这是**子串匹配**，实测它同时命中 4 个元素：
   - `BUTTON.XgL0oq_trigger`（真正的按钮）
   - `svg.XgL0oq_triggerIcon`
   - `SPAN.XgL0oq_triggerLabel`（模型名）
   - `SPAN.XgL0oq_triggerEffort`（推理等级 High）

   于是 `background:rgba(127,127,127,0.16)!important` 被重复刷到文字 span 上，
   按钮底色叠了两层灰；`color:inherit!important` 也压在 span 上。
   暗色主题里胶囊本就靠一层 16% 中灰提亮，双层叠加 + 上游 caption 灰文字，
   视觉上比相邻按钮更沉、更发灰。

2. **颜色全是硬编码中性色，没有主题感知（主因之二）**
   - 底色固定 `rgba(127,127,127,0.16)`：亮色底上变浅灰（可见），暗色底上只是"深灰上加一点灰"，
     与暗色主题的 composer 表面（`#232324` / `#2c2c2e`）接近，几乎融进背景。
   - `color:inherit` 依赖父链文字色，不是主题 token；上游 `.XgL0oq_trigger` 本来用
     `var(--dsw-alias-label-secondary)`，effort/chevron 用 `var(--dsw-alias-label-caption)`。
     暗色下 caption = `#81858c`（中灰），"High" 与箭头明显偏暗。

3. **已排除：TouchFeel brightness 误常驻**
   `TouchFeelScript.kt` 中 `filter:brightness(.9)!important` 选择器带
   `:active:not(:disabled):not([aria-disabled="true"])`，且整段包在 `@media (pointer:coarse)` 内。
   CDP 实测静止态触发器及相邻按钮 `computed filter = none`、`opacity = 1`，
   没有任何常驻压暗。无需改逻辑，只补了防回归注释。

## 2. CDP 只读证据

设备：`20042969`（平板，CDP 9222 已 forward，页面 `127.0.0.1:3080/preview-app/preview.html`）。
手机 `ZY32MZXR7D` 未上线，`adb devices -l` 只列出平板。

### 2.1 触发器与相邻控件静止态 computed style（平板，浅色主题）

| 元素 | background-color | color | filter | opacity | border |
|---|---|---|---|---|---|
| `BUTTON.XgL0oq_trigger` | `rgba(127,127,127,0.16)` | `rgb(15,17,21)` | `none` | `1` | `0.57px solid rgba(127,127,127,0.22)` |
| `SPAN.XgL0oq_triggerLabel` | `rgba(127,127,127,0.16)` ← 重复叠加 | `rgb(15,17,21)` | `none` | `1` | — |
| `SPAN.XgL0oq_triggerEffort` | `rgba(127,127,127,0.16)` ← 重复叠加 | `rgb(15,17,21)` | `none` | `1` | — |
| `svg.XgL0oq_chevron` | transparent | `rgb(173,178,184)`（caption 灰） | `none` | `1` | — |
| `BUTTON._8bjjea_trigger`（完全权限，相邻） | transparent | `rgb(97,102,107)` | `none` | `1` | — |
| `BUTTON._6P3sla_add`（+） | `rgb(245,246,247)` | `rgb(15,17,21)` | `none` | `1` | — |
| `BUTTON._6P3sla_primary`（发送） | `rgb(65,118,230)` | `rgb(255,255,255)` | `none` | `0.4`（空输入禁用态） | — |

要点：所有控件 `filter:none`；只有模型触发器的文字 span 被额外刷上了按钮底色。

### 2.2 子串 vs 词匹配（同一页面）

```
[class*="XgL0oq_trigger"]  → 4 个：BUTTON.XgL0oq_trigger, svg.XgL0oq_triggerIcon,
                              SPAN.XgL0oq_triggerLabel, SPAN.XgL0oq_triggerEffort
[class~="XgL0oq_trigger"]  → 1 个：BUTTON.XgL0oq_trigger   ← 修复后使用
```

### 2.3 CSS 规则来源（CDP `document.styleSheets`）

- 注入样式 `style[data-dsh-model-picker-style]` 原文与源码一致（确认线上跑的就是当前源码）。
- 注入样式 `style[data-dsh-touch-feel]` 原文中 brightness 规则确实只挂在 `:active`。
- 上游规则：
  - `.XgL0oq_trigger { color: var(--dsw-alias-label-secondary); background: 0 0; height: 28px; ... }`
  - `.XgL0oq_triggerEffort { color: var(--dsw-alias-label-caption); ... }`
  - `.XgL0oq_chevron { color: var(--dsw-alias-label-caption); ... }`
  - `.XgL0oq_trigger:hover:not(:disabled) { background: var(--dsw-alias-interactive-bg-hover); }`

### 2.4 暗色主题 token（来自本地上游主题 CSS，非设备实测）

`app/src/main/assets/plugins/@deepseek-ai/dsh-client-ui-theme/client.js` 中
`body[data-ds-dark-theme]` 块：

| token | 暗色值 | 亮色值 |
|---|---|---|
| `--dsw-alias-label-primary` | `#f9fafb`（近白） | `#0f1115` |
| `--dsw-alias-label-caption` | `#81858c`（中灰） | `#adb2b8` |
| `--dsw-alias-interactive-bg-hover` | `#ffffff14` | `#2631480f` |
| `--dsw-alias-bg-base` | `#151517` | `#fff` |
| `--dsw-alias-bg-layer-1/2` | `#232324` / `#2c2c2e` | `#fff` |

主题开关为 `body[data-ds-dark-theme]`（`assets/index.html` 中
`document.body.toggleAttribute('data-ds-dark-theme', dark)`），当前平板该属性为 `false`。

## 3. 改法（已落盘）

### `app/src/main/java/ai/.../host/ModelPickerStyleScript.kt`（触发器 CSS）

1. `[class*="XgL0oq_trigger"]` → **`[class~="XgL0oq_trigger"]`**（class 词匹配），
   只命中按钮本体，杜绝底色/内边距重复刷到文字 span。
2. `color:inherit` → **`color:var(--dsw-alias-label-primary,#0f1115)`**：
   亮色主题仍是 `#0f1115`（零视觉回退），暗色主题自动变近白 `#f9fafb`。
3. 新增暗色主题专属规则（主题开关 `body[data-ds-dark-theme]`）：
   - 背景 `rgba(127,127,127,0.16)` → **`rgba(255,255,255,0.14)`**
   - 描边 `rgba(127,127,127,0.22)` → **`rgba(255,255,255,0.22)`**
   - effort 与 chevron 的 caption 灰 → **`color:inherit`**（跟随按钮近白字）
4. 保留所有尺寸/定位相关声明（`min-height:40px`、`box-sizing:border-box`、
   `width:fit-content`、`margin-left:6px` 等）与 `fixMenus()` 两级菜单逻辑**完全不动**。

静态校验：拼接出的 CSS 5 个 `{` / 5 个 `}`，选择器与声明串语法正确（Node 本地求值检查）。

### `app/src/main/java/ai/.../host/TouchFeelScript.kt`（仅注释）

在 brightness 规则上方补防回归注释：必须保持 `:active` 限定，
静止态 computed filter 必须为 `none`。**逻辑零改动**。

### 预期暗色效果（按 token 计算，非设备截图）

- 按钮底：旧 `rgba(127,127,127,.16)` 叠在 `#232324`≈`#32`；新 `rgba(255,255,255,.14)`≈`#42`，
  提升约 16 级灰度，与相邻控件同亮度量级且不再叠双层灰。
- 模型名 / High / 箭头文字：旧近白 + caption 灰混排；新统一近白 `#f9fafb`。

## 4. 真机待验证项（主 agent 构建安装后）

1. **手机 `ZY32MZXR7D`（暗色主题）**：确认触发器胶囊明显比之前亮，
   模型名、"High"、箭头均为近白字；与"完全权限"/发送按钮亮度协调，不刺眼。
2. **平板 `20042969`（浅色主题）零回归**：文字仍为深色、胶囊浅灰底；
   两级模型菜单位置（右对齐 + 8px 间距）与展开高度仍正常。
3. **按压态**：长按触发器确认仍有 `brightness(.9)` 按压反馈，松开恢复；
   静止态 `getComputedStyle(trigger).filter === 'none'`（CDP 只读复查）。
4. **命中区**：`min-height:40px` 仍生效（词匹配选择器不影响按钮本体）。
5. 若新底色在真机上偏亮，可把 `rgba(255,255,255,0.14)` 调到 `0.10~0.12`；
   若仍偏暗则调到 `0.18`。仅改这一处，不要动定位逻辑。

## 5. 边界声明

- 未构建 APK、未安装、未执行 `adb` 状态修改、未操作 GitHub。
- CDP 全部为 `Runtime.evaluate` 只读表达式 + `CSS.getMatchedStylesForNode`/`getComputedStyleForNode`；
  未注入临时样式、未切主题、未点击页面。
- 因手机离线，暗色效果为 token + 合成色推算，需真机确认（见第 4 节）。
