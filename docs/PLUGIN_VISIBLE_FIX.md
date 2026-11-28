# dsh-connect-workbuddy 重载后从界面消失：根因与修复

设备：`20042969`（Android 15，真机直连 adb）。
构建日志：`android/_build_plugin_visible.log`（`BUILD SUCCESSFUL in 43s`）。
安装包：`app/build/outputs/apk/debug/app-debug.apk`，`adb install -r` 成功。

## 1. 结论

插件入口消失的直接原因不是 slot 没注册，而是 **`home/profiles/web/cordis.patch.yml`
被写成 `[]` 紧接 `- insert: dsh-connect-workbuddy`**：这不是合法 YAML，Cordis
在 boot 阶段解析失败，页面停在 `HARNESS / Failed to load plugins`，设置对话框和
WorkBuddy 卡片根本没有挂载。此时 console 里残留的
`[dsh-connect-workbuddy] registered 7 slots ...` 是Worker 上一轮的日志，不能证明
当前页面已挂载。

已做三层修复（只改 Kotlin，未动 webworker-runtime / VFS 打包 / DSH 源码）：

1. 启动、重载、页面保存 profile patch 时自动剔除与已安装 overlay 重复的 `- insert:` 行，
   并修复 `[]` + 列表项共存的非法写法。
2. 同一插件的 `local-` / `auto-` overlay 安装时互相替换，注册表只保留一条。
3. 保留产品文案不变，没有新增冗长提示。

## 2. A：UI 入口如何决定，为什么 `pluginInventory/list` 不是依据

- WorkBuddy 浏览器半部 `lib/client.js` 用
  `ctx.slots.inject("settings.section", ...)` 注册设置页入口；只要宿主声明了
  `settings.section` 且 Worker boot 成功，设置对话框导航就会出现 `WorkBuddy`。
  真机验证：导航为
  `通用设置 / 模型 / 内置插件 / Agent 预设 / WorkBuddy / 设备权限 / 关于`，点开后
  卡片正文以 `接入使用 WorkBuddy 积分与模型（dsh-connect-workbuddy）` 开头。
- 可见性依据是 `window.__DSH_BOOT__.entries`（真机 77 条，含
  `id: dsh-connect-workbuddy`）。复现失败态时它是 `null`，同时出现原生恢复面板。
- `pluginInventory/list` 由 Kotlin `DshHostEngine.pluginInventory()` 实现，只遍历
  APK `assets/plugins/`（42 条核心 @deepseek-ai 条目），**不读取 overlay 注册表**，
  也不是设置页插件入口的判定源。因此它没有 workbuddy 是既有诊断面的事实，不是本次
  故障原因；本次不改它，避免把经典宿主投影误当成 Worker 激活证据。
- overlay 的挂载行本身不缺字段：`home/cordis.patch.yml` 里的
  `- insert: {id: dsh-connect-workbuddy, name: dsh-connect-workbuddy}` 已能挂载；
  往 `home/profiles/web/cordis.patch.yml` 再加同一行才是重复挂载。

## 3. B：复现「重载」

用 `patch_profile.js` 或直接在 `filesDir` 写入下面这段，再点插件设置里的
**「重载页面」**（`PluginInstallScript.kt` 注入的按钮）或调用 `plugin.reload` RPC：

```yaml
# ...注释...
[]
- insert:
    - id: dsh-connect-workbuddy
      name: dsh-connect-workbuddy
```

修复前真机状态（`state_probe.js`）：

```json
{
  "failedPlugins": true,
  "boot": false,
  "entries": null,
  "bodyHead": "HARNESS\nFailed to load plugins\nweb-preview tunnel: boot payload failed with HTTP 503: Error: dsh: failed to parse overlay /dsh/home/profiles/web/cordis.patch.yml: YAMLParseError: Unexpected seq-item-ind at node end at line 5, column 1:\n[]\n- insert:\n^\n插件加载失败\n可停用问题插件后恢复。\n…"
}
```

同一时刻 console：

```
web-preview tunnel: request 1 GET http://127.0.0.1:3080/__boot__ → HTTP 503:
Error: dsh: failed to parse overlay /dsh/home/profiles/web/cordis.patch.yml:
YAMLParseError: Unexpected seq-item-ind at node end at line 5, column 1:
[]
- insert:
^
```

所以「重载后插件消失」可以稳定复现，且是 YAML 冲突，不是 slot 注册问题。

## 4. 改动

| 文件 | 改动 |
|---|---|
| `host/PluginPatchGuard.kt`（新增） | 从 overlay tar.gz 读取 `home/cordis.patch.yml`，收集 `- insert:` 的 id；清理 profile patch 中与这些 id 重复的行，并把 `[]` + 列表项还原为合法数组。只动重复行，其它补丁配置原样保留。 |
| `host/LocalDshHost.kt` | `init` 启动时自愈；`pluginReload()` 重载前自愈，并在结果里回 `normalized`；`/api/vfs/save` 写 `home/profiles/web/cordis.patch.yml` 时先归一化再落盘。 |
| `host/PluginAutoAdapter.kt` | `registerOverlay()`  installs 同一 `name` 的旧 overlay（local-/auto- 前缀）并删除目录，避免两个 overlay 各自带一条 insert。 |

未改：`MainActivity` 的 `window.open` 处理、`PluginBootRecovery.kt`、
`device-tools/attachment-local`、webworker-runtime、VFS 打包。

## 5. C：真机验证矩阵

CDP：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`，
脚本在 `android/_tools/`，输出文件同名 `diag_*.txt` / `final_wb_card.txt`。

| 场景 | 结果 | 证据 |
|---|---|---|
| 冷启动自愈 | 把非法 patch 直接写入 `filesDir` 后覆盖安装并启动；patch 变为注释 + `[]`，`__DSH_BOOT__.entries=77`，设置导航含 `WorkBuddy`，`bodyHasWorkbuddy=true` | `diag_guard_startup.txt` |
| 保存时归一化 | `patch_profile.js` 经 `/api/vfs/save` 写冲突 patch，返回 `{"ok":true,"saved":1}`；落盘内容仍是注释 + `[]`；logcat：`I LocalDshHost: normalized duplicate plugin mounts: [dsh-connect-workbuddy]` | `diag_patch.js`、`logcat` |
| 插件设置「重载页面」按钮 | 插件页 →「添加插件」→「重载页面」；15 秒后 `entries=77`，`nav` 含 `WorkBuddy`，卡片正文可见，`__dshWorkBuddyModelLabel__.verdict=claimed` | `diag_guard_button_reload.txt` |
| `plugin.reload` RPC | 注册表已是单条 `local-dsh-connect-workbuddy-5.34.0`；重载后 UI 保持可见 | `diag_final_reload.txt` |
| 安装去重 | 注册表原有 local+auto 两条；再次 `plugin.install.local` 后只剩 local 一条，overlay 目录也只剩 local | `diag_install_dedupe_small.js` + `run-as ai.deepseek.dsh.android cat files/plugin-overlays/registry.json`（安装前后各一次） |
| 重启 App | 新 pid `25002`；`entries=77`，导航含 `WorkBuddy`，`bodyHasWorkbuddy=true`，`htmlHasWorkbuddy=true` | `diag_final_restart.txt` |
| 卡片内容 | 点开 WorkBuddy 导航，对话框正文包含 `国内版 / 国际版`、`允许模型自主生图`、`在输入框工具栏显示积分读数` 等卡片控件 | `final_wb_card.txt` |
| 最终状态 | 单 overlay、`entries=77`、`verdict=claimed`、`nav` 含 `WorkBuddy`、`bodyHasWorkbuddy=true` | `diag_final_state.txt` |

关键 console（修复后，重启后抓）：

```
[dsh-connect-workbuddy] registered 7 slots (settings form: bound, sidebar panel: off, model label: parent-not-mounted)
dsh-connect-workbuddy: load probe unavailable while re-applying the selection; the roster keeps no load levels {}
webworker host: tree active (modules=960, data overlays=3, lazy archives=5, ...)
```

`registered 7 slots` 出现两次是 settings scope 重绑定导致 `rebindSlots` 再注册一次，
属于正常路径；`load probe unavailable` 只影响繁忙徽章，可忽略，本次不改。
日志里的 `parent-not-mounted` 是第一次注册时的快照；真正的 label 结果以
`window.__dshWorkBuddyModelLabel__` 为准，真机为
`{verdict:"claimed", slotKind:"single", seats:1, claimed:true}`。

## 6. 能力边界（如实说明）

- **侧栏卡片**：插件配置 `sidebarPanel` 默认 `false`，console 明确 `sidebar panel: off`。
  默认没有侧栏卡片是产品默认，不是故障；需要在 WorkBuddy 设置里打开该开关才会注册
  `sidebar.panellist` 行。本次没有伪造或强制打开。
- **模型标签**：已在宿主模型选择器注册并 `claimed`；但 `pluginInventory/list` 仍是
  Kotlin 经典宿主的 42 条 assets 投影，不含 WorkBuddy。两者是不同诊断面。
- **产品 UI**：没有新增提示、免责声明或技术说明；用户看到的仍是原来的设置页与卡片。
