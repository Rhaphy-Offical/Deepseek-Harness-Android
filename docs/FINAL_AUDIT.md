# DSHA 整体成果校对报告（FINAL_AUDIT）

校对时间：2026-11-29（约 11:30–11:40）
校对方式：只读审查 + 真机抽查（设备 20042969 / Android 15 / CDP forward tcp:9222）
校对范围：GitHub 公开包 `D:\dsh plus\_public`、工程 `D:\dsh plus\android`、文档 `docs/`、真机运行状态

---

## 总体结论

**可交付，但有一个进行中的一致性风险需主 agent 收尾。**

- 已上传的公开包（GitHub `bd0d4dd`）与远端 HEAD 完全一致，`app/src/main` 与工程源码在校对开始时逐文件一致，无敏感信息；真机抽查 6 项全部通过。
- **但校对期间主 agent 仍在改动**：`ModelPickerStyleScript.kt` 于 11:34:34 被改为 `width:fit-content`（白卡宽度自适应），晚于最后提交（11:29）与公开包；APK 于 11:36:34 重新构建，但该版本**尚未安装到真机、未提交、未同步到 `_public`**。真机验证结果对应的是公开包所含的旧版本（固定 240px）。
- 处理建议：完成构建 → 安装真机 → 复核模型菜单 → 提交并推送 → 重新同步 `_public` → 再跑一次全树 hash 对比；或回退该改动，使工程回到 `bd0d4dd` 状态。在此之前，**公开包本身是自洽且可交付的**。

---

## 逐项状态

### 1. GitHub 仓库一致性 ✓（附说明）

| 检查 | 结果 |
|---|---|
| 本地 HEAD vs 远端 | `git ls-remote` 实测远端 `refs/heads/main = bd0d4dd749f77107236d6c3bb4bcfba5a11d4171`，本地 HEAD 同为 `bd0d4dd` ✓ |
| `git status` 显示 `ahead 5` | 仅为本地 `origin/main` 跟踪引用过期，**非真实分叉**；`git fetch` 即可消除显示 |
| 敏感文件 | 跟踪文件中无 `*.jks` / `*.keystore` / `local.properties` / `*.log` / `*.pem` / `.env` ✓ |
| 误报排查 | `libabsl_cordz_sample_token.so` 为 abseil 合法库；`PRIVATE KEY` 仅出现在 `AdbKey.kt` / `DeviceShell.kt` 的 adb key 生成代码，非密钥 ✓ |
| 文本密钥扫描 | `sk-*` / `ghp_*` / `AIza*` / 疑似 key/token 赋值：无命中 ✓ |
| `.gitignore` | 覆盖 `**/build/`、`*.apk`、`local.properties`、`*.jks`、`*.keystore`、`gradle.properties.local` ✓ |
| 双语 README | `README.md` 第 3 行 `[简体中文](README_zh.md) · English` ✓；`README_zh.md` 第 3 行 `English · [简体中文](README_zh.md)`——"English" 未做成超链接（低优先级） |
| 内容准确性 | 架构/能力/构建安装/许可描述与源码一致；唯一过时点：`WORK_STATE.md` L103 写"4 张真机截图"，实际 `shots/` 有 5 张（含 `5_tools.png`，README 已引用） |

### 2. 源码完整性 ✓ → 出现漂移（见 P0）

- 校对你的初始快照：7 个关键文件 hash **全部 MATCH**（MainActivity / ModelPickerStyleScript / WorkspaceUiSyncScript / FloatWindowService / DirectoryPicker / LatestReminderPrefs / LatestReminderUiScript）。
- 全树对比（468 vs 468 文件）：**1 处差异** —— `host/ModelPickerStyleScript.kt`（工程 11:34:34 改为 `fit-content`，公开包仍为固定 240px）。
- APK：校对开始时为 11:25:22（晚于关键源码 11:24:01，与公开包版本对应 ✓）；校对期间被重建为 11:36:34，正在收尾，未安装真机。

### 3. 报告完整性 ✓（有缺口，见 P1）

- `docs/` 共 23 个文件 = **22 份报告 + README.md** ✓
- 指定 6 份均存在且时间覆盖本轮：`FLOAT_CHAT_UI.md`(11/29 09:45)、`WORKSPACE_MAIN_ENTRY_FIX.md`(11/29 09:14)、`WORKSPACE_UI_SYNC.md`(11/28 23:42)、`LATEST_REMINDER.md`(11/29 09:31)、`TOOL_CALLS_UPGRADE_PLAN.md`(11/29 09:11)、`WORK_STATE.md`(11/29 10:09，含 11-29 条目 L74/80/85) ✓
- 未发现报告之间互相矛盾的核心结论。
- 缺口：最后 3 个 model 菜单提交（10:22 / 11:00 / 11:29）与 11:34 的宽度改动没有独立报告，`WORK_STATE.md` 停留在 10:09；其中 L80–83「待统一构建」已被后续构建完成，结论过时。

### 4. 真机抽查 ✓ 全部通过

设备期间掉线 2 次，均在有限重试（≤20s）后恢复，未死等；所有探针最终串行重跑并取得结果。

| 项目 | 结果 | 证据 |
|---|---|---|
| 启动健康 | ✓ | URL `/preview-app/preview.html`；title「在吗 — Deepseek Harness Android」；`textboxes=1`；`failedPlugins=false`；无 405 / 无 Uncaught；`token=string`、桥接函数可用 |
| present.host | ✓ | `GET /api/present.host` → **200**，`application/json; charset=utf-8`，body `{"name":"dsh-android-local","available":false,"fileManager":null}` |
| 模型两级菜单 | ✓ | trigger `(738,618,240×28)`；一级白卡 `(738,499,240×111)`，`rgb(255,255,255)`，含「模型 / DeepSeek-V4.1-Flash」；二级 `(738,512,240×98)`，bottom=610 ≤ trigger.y=618 → **在 trigger 上方**；文本「DeepSeek / DeepSeek-V4.1-Flash / DeepSeek-V4-Pro」全部在框内（overflowX/Y=0），无跑飞元素 |
| latestReminder 开关 | ✓ | `__DSH_POST__('latestReminder.get',{})` → `{"enabled":false}`，结构化返回、无异常 |
| 核心不退化 | ✓ | overlay：`local-dsh-connect-workbuddy-5.34.0` + `auto-dsh-pet-0.4.9`；boot entries 含 `dsh-connect-workbuddy`、`dsh-pet` 及完整内置插件；主对话 composer/contenteditable/send 按钮齐备，历史会话有正常 assistant 回答（DeepSeek-V4.1-Flash） |
| 全局注入 | ✓ | `__DSH_MODEL_PICKER_STYLE__` / `__DSH_WORKSPACE_UI_SYNC__` / `__DSH_FLOAT_SESSION_TRACKER__` 均存在 |

控制台其他条目（非阻断、已知限制）：`copilot.tencent.com/v2/chat/busy` CORS 失败；dsh-pet 桌面 Electron 不可用（Android 降级）；`DEEPSEEK_API_KEY` 缺失导致余额/碎碎念生成失败（设备状态，非代码回归）。

### 5. 未验证 / 已知限制（如实标注）

- **未验证**：11:34 的 `fit-content` 宽度改动 —— 构建中/新 APK 未安装真机，其菜单宽度与文字 containment 未复测。
- **未验证**：本轮未发送真实 LLM 消息（设备当前无 `DEEPSEEK_API_KEY`），仅验证 UI 链路与历史回复；早期报告（`key_chat_verify.js` → 回答 12）证明链路曾通。
- 设备两次掉线期间曾有一次并行探针全部失败（CDP socket 关闭），重连后逐项重跑，无遗漏。
- 报告已记录的限制：`write`/`edit` 原子写临时文件回读缺陷（非阻断，模型用 bash 绕过）；MIUI SAF 敏感目录不可选（系统限制）；Windows env 注入时序问题待修；SPAKE2 未打包时无法真正配对（后续已接入 `libadb.so`）；PC 直连 3080 无 token 时 RPC 返回 401（安全设计）。

---

## 问题清单（按严重程度）

**P0 — 工程源码 / APK / 公开包三方漂移（需立即收尾）**
`android/app/src/main/java/ai/deepseek/dsh/android/host/ModelPickerStyleScript.kt` 在 11:34:34 被改为 `width:fit-content; min-width:120px`，而 `_public` 与 GitHub `bd0d4dd` 仍是 `width: max(240,min(tr.width,300))px`。APK 11:36:34 重建但真机未安装。后果：公开包与工程源码不一致；若以工程为准交付，则未经真机验证与提交。

**P1 — 文档缺口**
最后 3 个 model picker 提交（10:22 / 11:00 / 11:29）与 11:34 宽度改动无报告记录；`WORK_STATE.md` 停留 10:09，其中「待统一构建」已过时。

**P2 — 低优先级**
- `README_zh.md` 的 "English" 未链接 `README.md`。
- `WORK_STATE.md` L103「4 张真机截图」与实际 5 张不符。
- 本地 `origin/main` 跟踪引用过期，`git status` 误报 `ahead 5`；建议 `git fetch`。

---

## 建议

1. 等 `_build_submenu_width.log` 出现 `BUILD SUCCESSFUL`，确认 APK 时间戳稳定 → 安装到 20042969。
2. 用 `_tools/_audit_model_menu.js`（或 `step1_trigger.js` + `step2_modelrow.js`）复测两级菜单：重点确认 `fit-content` 后白卡宽度仍≥120px、不跑飞、二级仍在 trigger 上方且文字在框内。
3. 重新执行 `_public` ↔ `android/app/src/main` 全树 468 文件 hash 对比，归零差异。
4. 提交推送；`git fetch` 刷新跟踪引用；`git ls-remote` 复核 HEAD；重新打包/同步 `_public` 并复查敏感信息。
5. 补一份 `MODEL_MENU_FINAL.md` 或在 `WORK_STATE.md` 追加 11-29 尾段，记录最后 4 次改动与真机结论。
6. 顺手修 README_zh 英文链接与截图数量描述。

---

## 附：本次真机证据命令

```
adb -s 20042969 forward tcp:9222 localabstract:webview_devtools_remote_<appPid>
node _tools/cdp.mjs _tools/verify_all_final.js 0       # 启动健康 / globals / latestReminder（已有脚本）
node _tools/cdp.mjs _tools/fc_regression.js 0          # textboxes / failedPlugins（已有脚本）
node _tools/cdp.mjs _tools/present_host_probe.js 0     # present.host
node _tools/cdp.mjs _tools/lr_bridge_probe.js 0        # latestReminder.get
node _tools/cdp.mjs _tools/_audit_model_menu.js 0      # 模型两级菜单几何与 containment（本次新增，保留供复测）
```
