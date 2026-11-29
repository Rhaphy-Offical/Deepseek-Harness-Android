# 工作区两个实测问题修复报告（真机验证）

设备：`20042969`（adb `C:\Users\MECHREVO\AppData\Local\Android\Sdk\platform-tools\adb.exe`）
构建：`assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata`，BUILD SUCCESSFUL；`adb install -r` 成功。
改动文件：`app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceUiSyncScript.kt`（仅此文件；未碰悬浮窗注入链、未碰前端 bundle）。

---

## 问题 1：主界面「添加工作区」仍是 VFS 目录浏览器

### 真机定位到的 DOM 特征

主界面（对话空白态 hero）的入口不是侧栏那个 `+` 按钮，链路是两级：

1. 锚点按钮：`<button class="M6BHmW_workspace" aria-label="选择工作区">酷盒</button>`，空白对话页中央（实测 rect `[334,299,78,28]`）。
2. 点击后弹出菜单，末项是：`<button role="menuitem" class="SFqIKW_item">添加工作区…</button>`（实测 rect `[338,514]`）。
   - **没有 `aria-label`、没有 `title`**，可访问名只来自 textContent `添加工作区…`（U+2026 省略号）。
   - 旧 `isAdd()` 只读 `aria-label`/`title`，所以完全漏掉这一项；侧栏 `+` 有 `aria-label="添加工作区"` 才被拦住。
   - 前端来源：`ui-workspace/src/client/WorkspacePicker.tsx` 的 `t('menu.addWorkspace')` → `MenuEntry` → `ui-primitives/MenuRow.tsx` 的 `<button role="menuitem">`，只有 text 子节点。

### 修复

`WorkspaceUiSyncScript.kt` 尾部 click 拦截器：

```js
function isAdd(el) {
  var a = el && el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title') || '');
  var t = el && el.textContent ? el.textContent : '';
  return /添加工作区|add workspace/i.test(String(a))
      || /^\s*(添加工作区|add workspace)\s*[….\.]?\s*$/i.test(String(t));
}
```

- `closest('button,[role=button]')` 已能命中 `role=menuitem` 的 `<button>`，无需改选择器。
- 拦截后额外 `dispatchEvent(new KeyboardEvent('keydown', {key:'Escape', ...}))` 关掉因 `stopImmediatePropagation()` 而不会被 React `onSelect` 关掉的菜单。
- 后续链路不变：`__DSH_DIRECTORY_PICKER__.pick()` → `directory.pick` → 系统 SAF → `createWorkspace/startSession`。

### 验证证据

- CDP 点击主界面 `role=menuitem` 文本 `添加工作区…`，`__DSH_NATIVE_PICK_ENTRY_LOG__` 出现 `click 添加工作区…`。
- `adb shell dumpsys activity activities | grep topResumedActivity` →
  `com.google.android.documentsui/com.android.documentsui.picker.PickActivity`（**原生 SAF 已弹出**）。
- 侧栏 `+` 回归：CDP 点击后同样 `pickLog` 有记录、同样弹出 DocumentsUI PickActivity。

---

## 问题 2：退出重进后工作区失效 `/dsh/_`

### 根因（真机确认）

旧 `safeName` 用 `[^A-Za-z0-9._-]+ → '_'`：中文目录名 `酷盒` → `_`，VFS 路径 `/dsh/_`。
重启后 Worker VFS 中不存在该目录，控制台持续出现：

```
workspace-changes: Error: ENOENT: realpath failed, realpath '/dsh/_'
```

且已持久化 session 的 working-directory 仍是 `/dsh/_`。

### 修复

`safeName(s, fullPath)` 改为确定性 Unicode 安全编码：

- ASCII `[A-Za-z0-9._-]` 原样保留 → 已有 `/dsh/mywork` 等路径和旧 session **零改动**。
- 其余字符按 UTF-16 code unit 编码为定长 `_uXXXX`（`酷盒` → `_u9177_u76d2`）。
- 追加基于**完整真实路径**的 FNV-1a 短哈希 `_hhhhhh`：同名不同父目录可区分；超长名截断到 60 字符后哈希仍覆盖完整路径，不碰撞。
- `.`/`..` 单独处理；总长恒 ≤ 60。

真机 `window.__DSH_WS_NAME_FNS__.safeName` 实测：

| 输入 | 输出 |
|---|---|
| `中文测试` @ `/storage/emulated/0/中文测试` | `_u4e2d_u6587_u6d4b_u8bd5_hb46a1b` |
| `我的工作` | `_u6211_u7684_u5de5_u4f5c_h9aef4c` |
| `mywork` | `mywork`（兼容旧路径） |
| 30 个中文字符 | `_u4e2d…_u4e_h9593d8`（长度 60，含哈希） |

`deterministic = true`；`diffPath = true`（同名不同父目录不同）。

### 重启恢复（关键补充）

只改 safeName 只能保证**新装**工作区正确；已持久化 session 仍指向旧 `/dsh/_`，且 Worker VFS 在重启后不保留新建的 `/dsh/<name>`。因此新增 document-start 恢复逻辑：

- 页面就绪后从 Kotlin `host.workspace.list` 取权威 SAF 当前路径；
- 用同一个 `safeName` 算出 VFS 路径并 `directoryPicker/createDirectory`（幂等）；
- **同时补建旧的 `/dsh/_` 兼容目录**，让已经持久化的旧 session 不再 `realpath` ENOENT（迁移代价最低、无需改 Worker 会话数据）。

真机证据（`__DSH_WS_RESTORE_LOG__`）：

```
ensure /storage/emulated/0/酷盒 -> /dsh/_u9177_u76d2_hd92fa5
mkdir true
legacy-mkdir true
```

VFS `/dsh` 实测 entries：`_, _u9177_u76d2_hd92fa5, config, home, node_modules, tmp, workspace`。
重启后 console 全文检索 `realpath '/dsh/_'` / `working-directory` / `directory does not exist` → **0 条**。

### 文件访问验证

- `js.fs.list` 对 `/storage/emulated/0/酷盒`（中文真实目录）返回 `ok:true`，条目 `bootanimation.zip, perm-probe.png`。
- `js.fs.write` 在本构建受审批策略门禁（`standard` 预设下直接 `APPROVAL_REJECTED`，`permissive` 下走模型工具审批流程），**未用桥直接写文件验证**；这不是本次改动引入的行为。模型侧 `device_fs_write（绝对中文路径）` 在此前会话中已验证成功。如实记录，未伪造写成功。

### 迁移可行性评估

- 已持久化 session 的 cwd 在 Worker 会话存储内，没有公开的「改 cwd」RPC；直接改会话 JSON 风险高。
- 采用兼容目录 `/dsh/_` 重建方案：旧 session 不再报错、仍可正常使用；新工作区一律使用确定性唯一路径。代价是旧会话仍显示旧 cwd 字符串（无用户可见错误）。
- 若用户希望旧会话也指向新路径，需要用户在前端重新选一次目录（新 session 即使用新 VFS 路径）。

---

## 回归

- 侧栏 `+` 入口：仍弹原生 SAF（已实测）。
- 主界面菜单入口：现弹原生 SAF（已实测）。
- fetch 桥 / `directory.pick` / `host.workspace.*`：未改动。
- 悬浮窗注入链：未改动（另一 agent 负责）。
- `WorkBuddy` / `dsh-pet overlay`：启动日志正常注册，无 `Failed to load plugins`。
- 构建：BUILD SUCCESSFUL；安装：Success。

## 附：真机脚本（均在 `_tools/`）

`ws_probe_ascii.js`、`ws_probe_newsession.js`、`ws_probe_hero_menu2.js`（定位入口）、
`ws_click_item_now.js`、`ws_click_sidebar.js`（SAF 验证）、
`ws_verify_encoding.js`、`ws_probe_vfs2.js`、`ws_console2.out`（编码/恢复/无报错验证）、
`cdp_extract.mjs`（CDP 输出提取辅助）。
