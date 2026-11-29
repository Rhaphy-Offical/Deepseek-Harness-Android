# 插件删除入口 + 停用开关修复报告

日期：2026-11-29 ｜ 设备：平板 `20042969`（在线）｜ CDP：`localabstract:webview_devtools_remote_<pid>` → `tcp:9222`

---

## 1. 根因（为什么"看不到删除入口"）

上一轮的"已安装插件"改动**并没有丢**：真机注入的注入脚本里模板、渲染与删除逻辑都在。真正的问题有两层：

### A. 排查时打开了错误的入口（第一轮误判的原因）
- 设置对话框的入口不在侧栏"插件"/"更多"。真机导航实测：
  - 侧栏 `aria-label="插件"` → 打开独立插件管理页（DSH 原生行为），**不是**含 `[data-dsh-plugin-panel]` 的设置对话框；
  - 侧栏"更多"也不含该面板；
  - 正确路径：**账号菜单（`aria-label="账号菜单"`）→ menuitem「设置Ctrl,」→ 设置对话框 → nav「内置插件」**。
- CDP 证据：
  - `document.querySelectorAll('[role="dialog"]').length === 0`（未打开设置时）；
  - 用旧探针「精确文本 === '设置' 的叶子节点」命中数 = 0（菜单项是「设置Ctrl,」，不是「设置」）；
  - 改用 `aria-label="账号菜单"` → `[role=menuitem]` 包含「设置」后，`dialog.modal === "settings"`，`[data-dsh-plugin-panel]`、四个分组、`[data-dsh-plugin-installed-list]` 与 4 个删除按钮全部存在。

### B. 即使打开正确入口，删除入口也在可视区外（用户"看不到"的根因）
- `dshMakePluginPanel()` 的分组 DOM 顺序是 `session → global → assets → installed`：
  - 会话插件 29 张卡（高 ~3432px）+ APK assets 42 张卡（高 ~5060px）排在前面；
  - 真机 CDP 实测「已安装的插件」组 `y≈8814`、`bottom≈9419`，而视口只有 `innerHeight=686`，面板滚动容器 `scrollTop=0`、需要滚动约 **8300px** 才能看到。
- 结论：不是模板/注入条件失败，也不是数据未到达；是**可发现性**问题。`plugin.panel.data` 正常返回 4 个 installed，`removeBtns=4`，按钮 `onclick` 存在。

---

## 2. 修法（源码，仅 `INJECT_BRIDGE_JS` 字符串内）

两份完全一致的文件都已同步修改（SHA256 一致）：
- `android/app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`
- `_public/app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`

### 2.1 删除入口置顶（修复"看不到"）
`dshMakePluginPanel()`（约 line 1959）：给「已安装的插件」组加一行

```js
installed.style.order = '-1';
```

`groups` 是 `display:flex; flex-direction:column` 容器，用 flex `order` 把该组提到**视觉首位**；DOM 顺序保持不变，因此：
- 按 `[data-dsh-plugin-group]` 取值/统计的既有审计脚本不受影响；
- `pluginPanelApplyNativeStyles()` 的原生样式采样（取第一个 `[data-dsh-plugin-group-title]`）不变。

效果：打开 设置 → 内置插件 后，"已安装的插件"组和每项"删除"按钮**立即出现在搜索框下方**，无需滚动。

### 2.2 "停用/启用"改为开关（新增需求）
`pluginPanelActionRow()`（约 line 1719，asset 卡片）与 `pluginPanelCard()`（约 line 1520，会话插件卡片——这里也有独立的 toggle 创建点，必须一并改，否则 29 张会话卡仍是原生按钮）：

- 非删除项 `<button>` 改为：`role="switch"`、`aria-checked="true|false"`、`aria-label="停用/启用插件：<id>"`、`data-dsh-plugin-switch="1"`、`aria-describedby` 指向帮助文字；
- 滑块由 CSS `::after` 绘制，**不写 `textContent`**，避免把可访问名称覆盖成"停用/启用"文字；
- 帮助文字：asset 卡片沿用现有"仅本地状态；APK 内置不可删除"；会话卡片新增"仅本地状态；重载/重启生效"；
- `pluginToggle(panel, scope, id, !enabled, btn, chip)` / `pluginToggle(p, 'ui', id, !enabled, toggle, status)` **调用完全不变**；
- `pluginToggle()`（约 line 1653）成功分支改为按 `data-dsh-plugin-switch` 更新 `aria-checked` + `aria-label`（原文本分支仅保留给非开关形态）；CSS 依 `[aria-checked="true"]` 自动换轨道/滑块视觉，状态与 `enabled` 同步；禁用中 `btn.disabled=true` 也由 `:disabled` 规则变灰；
- 开关 CSS 注入在 `installAndroidChrome()`（约 line 1106）的独立 `<style data-dsh-plugin-switch-style>`，**仅作用 `html[data-platform="android"]`**，颜色/圆角/边框/焦点全部复用 DSH token（`--dsw-alias-state-brand-primary`、`--dsw-alias-bg-layer-2`、`--dsw-alias-border-l3`、`--dsw-alias-bg-base`），不走 Material 原生外观；含 `:focus-visible` 轮廓与 160ms 过渡；
- **删除按钮形态未变**（用户只要求停用改开关）：`btn.textContent = '删除'` + 原 cssText 保留。

### 2.3 删除链路（未改动，已核验）
```
[删除] button.onclick
  → pluginRemove(panel, id)
  → window.__DSH_POST__('plugin.overlay.remove', { id })
  → DesktopBridge.kt:260  host?.pluginOverlayRemove(id)
  → LocalDshHost.kt:462  pluginOverlays.remove(id)
  → PluginOverlayStore.kt:149  注册表移除 + writeRegistry + deleteRecursively(overlay 目录)
  → 面板状态提示「已删除：<id>，请重载页面后验证」并 pluginPanelData(panel, true) 刷新
```

---

## 3. 真机证据

### 3.1 正确入口打开后的 DOM（CDP 运行时）
```
dialog.modal        = "settings"
navLabels           = [通用设置,模型,内置插件,Agent 预设,桌宠配置,WorkBuddy,设备权限,关于]
panels              = { plugin:true, perm:true, about:true }
pluginGroups        = [session, global, assets, installed]
installedList       = true
removeBtns          = 4
removeBtnIds        = [local-dsh-connect-workbuddy-5.34.0,
                       auto-dsh-pet-0.4.9,
                       auto-dsh-whale-widget-0.4.2,
                       auto-dsh-mnemon-0.5.56]
installedChildren   = 4   （数据已到达，含真实 overlay.tar.gz 路径与大小）
assetRows           = 42
```

### 3.2 修复后（CDP 套用同款 `order` + 开关 CSS 的运行时模拟）
```
installedGroupOrder = "-1"
installedGroupRect  = { y:210, bottom:815 }   ← 从 y≈8814 提到首屏
removeBtns          = 4
switchCount         = 71                       ← 29 会话 + 42 assets 全部改为开关
switchSample        = { role:"switch", aria-checked:"false",
                        aria-label:"启用插件：persona",
                        aria-describedby:"dsh-plugin-hint-ui-persona",
                        bg:"rgb(255,255,255)", thumbTransform:"none" }
platform            = "android"
```
截图：
- `_shots/plugin_delete_entry.png` —— 设置 → 内置插件，"已安装的插件"组在首屏，3 个"删除"按钮可见；
- `_shots/plugin_switch.png` —— 会话插件开关（关闭态 + 帮助文字可见；开启态为蓝色轨道/滑块右移）。

### 3.3 删除 RPC 桥（避免误删真实插件）
用**不存在的 id** 调 `plugin.overlay.remove` 做无损探针：
```
beforeInstalled = 4
removeResult    = { ok: false }     ← 桥、宿主、store 全链路可达，未知 id 不误删
afterInstalled  = 4
```

### 3.4 静态校验
```
node plugin_delete_entry_check.cjs
  ok=true, bytes=102815
  markers: installedOrder / switchCss / switchRole / switchAria /
           switchDescribedBy / deleteUnchanged / toggleCall / removeBridge 全部 true
node --check plugin_delete_entry_injected.js  → exit 0
```
两份 `MainActivity.kt` SHA256 一致：`55031487B44735F4FF752B20BCBEE5924FBA7C22CD078DEA6DAF5359C75AAA88`。

---

## 4. 限制 / 交接说明

1. **未构建、未安装 APK**（按分工由主 agent 统一构建）。设备当前仍是旧 APK，源码修复不会自动出现在真机上；主 agent 构建安装后，`order` 与开关样式才会随注入脚本生效。
2. 两张截图是 **CDP 运行时套用与源码完全相同的 `order` 和 CSS** 得到的模拟效果（仅改 DOM/CSS，不改设备/插件状态），用于验证修复的视觉与结构结果；不是新 APK 的截图。
3. 未真实点击"删除"或切换开关：删除会改变设备插件状态，开关会写 SharedPreferences，均超出本轮"不改状态"边界。删除链路通过源码全路径核对 + 无损 RPC 探针验证；开关点击链路通过"调用点未变 + `pluginToggle` 成功分支更新 `aria-checked`"核对。
4. `html[data-platform="android"]` 由 `installAndroidChrome()` 设置；若宿主页面尚未创建 `<html>`，逻辑在 `DOMContentLoaded` 兜底执行，与既有 Android chrome 注入同一时机。
5. 新增的辅助脚本（均在 `android/_tools/`）：`plugin_delete_entry_check.cjs`、`plugin_delete_entry_injected.js`、`pdel_probe1..6.js`、`pdel_rpc_probe.js`、`pdel_verify_shot.mjs`、`pdel_switch_shot.mjs`、`pdel_hint_probe.js`、`pdel_scroll_probe.js`。它们只做 CDP 读取/页面内 DOM 模拟，不写设备状态。
