# 工作区选择说明（真机验证 2026-11-28）

结论：**工作区可以选择 aaaaa 以外的目录**，多工作区链路已真机验证通过。

## 真机证据

- 点「添加工作区 / 打开文件夹」→ SAF 选择器打开，默认定位在上次目录（aaaaa）。
- 点顶部面包屑 **「Redmi Pad SE」** 回到存储根目录 → 可见 Download / Documents / 自建目录等。
- 选中自建普通目录 `dsh-test` → 系统弹出「允许访问 dsh-test 中的文件吗」→ 允许 → 工作区列表新增该目录并自动切换。
- RPC `host.workspace.list` 返回 2 条：`ws-legacy`(aaaaa) + `ws-...`(dsh-test)，current 指向 dsh-test。
- 文件工具 `device.fs.write {path:'ws-verify.txt'}` 成功，设备 `/sdcard/dsh-test/ws-verify.txt` 内容 `ok`。

## 两个导致"以为不能选"的误区

1. **SAF 默认定位在上次目录**：打开后若停在 aaaaa，需点顶部面包屑「Redmi Pad SE」（设备名）回到根目录，才能看到其它目录。
2. **系统敏感目录不可选**：MIUI/Android 对 Download、Documents、DCIM、Android、Notifications 等目录显示「无法使用此文件夹 / 为保护您的隐私，请选择其他文件夹」，底部「使用此文件夹」按钮灰色禁用。这是 **Android 11+ 的 SAF 隐私限制**，不是 DSHA 的问题。解决：在存储根目录新建一个普通文件夹（如 `dsh-test`、`my-work`），再选它即可。

## 常见目录可选择性

| 目录类型 | 可选为工作区 |
|---|---|
| 自建普通目录（/sdcard/mywork、dsh-test） | ✅ 可 |
| aaaaa（当前） | ✅ 可 |
| Download / Documents / DCIM / Pictures / Android 等系统敏感目录 | ❌ 系统禁止（SAF 隐私限制） |
| 外置 SD 卡 / 云存储 provider | ⚠️ 可选，但 uriToPath 仅映射 primary:/raw: 为文件路径，其它 provider 以 DocumentFile 方式列目录（写入可能受限） |

## 多工作区 API

`host.workspace.list` / `host.workspace.add` / `host.workspace.select` / `host.workspace.remove`；每个工作区是一条持久化 SAF tree URI 授权，跨重启有效。
