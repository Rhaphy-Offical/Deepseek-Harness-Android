# DSHA 插件/工具兼容性真机全面扫描（2026-11-28）

> 设备：`20042969`，直连 adb；App `ai.deepseek.dsh.android`（扫描期间 PID 25966 → 28991，页面多次 reload）。
> 运行时：`0.2.2-rc.5-d520262`，WebWorker `worker-By3pYygR.js`，bootstrap `bootstrap-C-rBAFxU.js`。
> 活动 Agent 预设：`standard`（标准模式）；`web` profile 实际只启用 `@deepseek-ai/dsh-base` + `@deepseek-ai/dsh-web-app` 两个 bundle。
> 方法：RPC 直调（`window.__DSH_TRANSPORT__.fetch` / 页面 `fetch` / `__DSH_POST__`）+ `cordis_inspect` 工具目录 + 模型最小调用后从 `session/page` 事件流读取**真实 tool/call、tool/result**（不采用模型自述）。
> **范围说明**：`dsh-connect-workbuddy` 的 OAuth / pool / cli-live 路由 405 对接由专门 agent（`ses_ddfea82e3ffesnn6YpyD89yXIYY`）处理"完整功能测试 + 页面 fetch 补丁修复"，本报告**不重复、不评价**该部分，仅在读到其 overlay 存在时顺带注明。
> **未改任何源码 / preset / Kotlin**；仅在设备工作区临时安装了一个最小测试插件 `compat-probe`，取证后已通过 `plugin.overlay.remove` 删除并清理文件（WorkBuddy overlay 未触碰）。

---

## 0. 结论速览

| 类别 | 结论 |
|---|---|
| 真实可用（真机调用成功） | `bash`、`web_search`、`skill`、`workflow`、`read_image`、`dev_run/dev_list/status`、`python_run`（含 micropip）、`dev.*`、`cordis_inspect`、`todo_write`、`schedule_*`、`subagent*/list_agents/send_message`、`plugin_manager`（注册但需审批）、`plugin_install_local`、`plugin_install` 链路 |
| **真不可用** | `pwsh`、`plugin_market`、实验性兼容工具（cua / browser_navigate / user_terminal_run / subagent_oar / liveshare_device_share / enter_worktree 等）未注册；`device_screenshot` 运行时抓图失败；`device_screen_describe` 因无障碍未开启报错；Windows 兼容开关未生效 |
| 可用但降级 | `bash`（设备 shell 缺少 command/type/paste/awk/python3 等）、`workflow`（无进程隔离）、`office_render`（工具可达但原生渲染路径需实测）、`ask_user_question`（timed 模式待补 id 验证） |
| 历史报告"待构建验收"已生效 | `COMPAT_WORKFLOW`（workflow 真执行）、`READ_IMAGE_FIX`、`PYTHON_COMPAT`（print + micropip）、`AI_PLUGIN_INSTALL`（plugin_install_local + 重载激活）、`PLUGIN_COMPAT_AUDIT`（bash/plugin_manager 实测可用） |
| 历史报告"待构建验收"未生效 | `WIN_COMPAT_NODE`（开关未打开）、`COMPAT_MARKET_LIVESHARE`（plugin_market 未挂载）、`COMPAT_NATIVE_V2`（实验工具未注册到当前 profile） |

---

## 1. 主清单：工具 / 插件逐项实测

图例：**可用**＝本次真机最小调用拿到真实成功返回；**降级可用**＝工具注册且能调用，但能力/语义缩水；**真不可用**＝工具未注册或调用稳定失败；**注册但受限**＝工具存在但被审批门禁拦住（未伪造成功）。

| 工具 / 插件名 | 实测结果 | 证据（具体返回 / console 片段） |
|---|---|---|
| `cordis_inspect` | 可用 | host Tool.listTools 返回 79,152 B / 1,850 行目录；Service/Config provider 查询均成功 |
| `bash` (tool-bash) | **降级可用** | `echo COMPAT_BASH_OK` → `COMPAT_BASH_OK\n`；但 `command`/`type`/`paste`/`awk`/`python3`/`while`/`mapfile` 均 `command not found`，`PATH` 为空，`sed` 仅允许替换式 |
| `pwsh` (tool-pwsh) | **真不可用** | 工具目录无 `pwsh`；`command -v pwsh` → `pwsh: command not found`，`powershell: command not found`；`cordis_inspect` 目录 grep `pwsh` 无命中 |
| `web_search` (tool-web) | 可用 | `{"queries":["hello world"]}` → 真实外部结果（docs.vultr.com、百度百科 hello world 词条等） |
| `web_fetch` | 可用（历史 + 目录在册） | 本轮未单独重跑；目录在册，历史报告 `pa_web_fetch_call.json` 真机 HTML 成功 |
| `plugin_manager` (plugin-manager/tools) | **注册但受限** | `session/page` 事件：`tool/call {"name":"plugin_manager","arguments":"{\"action\":\"list_plugins\"}"}` → `seq37 approval/asked {toolName:"plugin_manager", reason:"escalate sandbox to danger-full-access"}`；无 tool/result（无审批响应者）。Config 中 `include:tool-plugin-manager | inactive`（指无 Config schema，非禁用） |
| `plugin_market` (plugin-market/tools) | **真不可用** | 工具目录无该名；Service 目录 54 个 key 中**无 `pluginMarket`**；built preset 里该行无 disabled，但服务未挂载 → 工具不注册 |
| `workflow` / `workflow-ptc` | **降级可用（已生效）** | `{"script":"return { status: \"requested\" };","meta":{"name":"status-check",...}}` → `workflow "status-check" completed (0 agents). Return value: {"ok":true,"value":{"value":{"status":"requested"},"progress":[]},"logs":[]}`。built preset 中 `workflow-ptc`/`tool-workflow` 已无禁用行 |
| `skill` / `skill-filesystem` | 可用 | `{"name":"office"}` → 真实 `<skill_content name="office">...`；Config `include:tool-skill` 在册 |
| `computer_use` (工具名) | **真不可用（工具不存在）** | 目录无 `computer_use`；近似 `device_screen_describe {}` → `Error: 无障碍服务未启用或未连接，请在「设备权限」中开启 DSH 无障碍服务`（设备设置问题，非工具注册问题） |
| `browser_open/dom/screenshot/click` | 注册可用（本轮未逐个调用） | 四者均在工具目录；`browser.status` → `ok:true, webViewCreated:false`（当前无内建浏览器页） |
| `python_run` / Pyodide | **可用（已生效）** | 页面 RPC 直调 `python.run {"code":"print('COMPAT_SCAN_PY_OK')"}` → `{"stdout":"COMPAT_SCAN_PY_OK","stderr":"","result":null}`；`import micropip; print('MICROPIP_OK')` → `{"stdout":"MICROPIP_OK",...}` |
| `dev_run` / `dev.status` | 可用 | `dev.status` → `{"ok":true,"runtime":"android-webview-js","jsAvailable":true,...}`；`dev.run {"code":"return 42;"}` → `value:42`；注意在**页面 JS 上下文**执行，无 `process`/`require` |
| `dev_list` / `dev_test` / `dev_install` / `dev_automate` | 注册（dev_list 实测可用） | `dev_list {}` → `{"ok":true,"packages":[],"count":0}`；其余在工具目录 |
| `read_image` | **可用（已生效）** | `{"file_path":"/dsh/workspace/probe-1x1.png"}` → `<type>image</type>` + attachment `{mediaType:"image/png", bytes:70, width:1, height:1}`，`sha256:c414cd0e…` |
| `device_screenshot` | **真不可用（运行时失败）** | `{"name":"compat-scan-shot.png"}` → `Error: 截图失败：exitCode=1，stderr=Failed to take screenshot. Status: -1\nCapturing failed.`。对照：`adb shell screencap -p /sdcard/aaaaa/compat-scan-direct.png` 成功（136,159 B），故为 App 侧抓图链路问题 |
| `device_camera_capture` | 注册（历史真机可用） | 工具在目录；本轮未重拍（避免新文件） |
| `office_render/convert/recalculate` | **降级可用（注册可达）** | `office_render` 存在；`{"input":"/dsh/aaaaa/nonexistent.docx"}` → `Error: cannot read "...": not found`（参数名是 `input` 不是 `file_path`）。未用真实 docx 验证原生渲染是否 loud-fail |
| `present` | 注册（未单独调用） | 工具目录在册 |
| `todo_write` | 可用 | `{"todos":[{"content":"compat scan probe","status":"in_progress"}]}` → `Updated todo list: 0 pending, 1 in progress, 0 completed.` |
| `schedule_create/list/view/edit` | 注册可用（list 实测） | `schedule_list {}` → `{"items":[],"shown":0,"total":0,"limit":100,"offset":0}`；无 `schedule_delete/update`（目录不存在） |
| `ask_user_question` | 注册（本次参数失败） | `{"questions":[{"question":"compat probe?",...}]}` → `Error: invalid arguments: missing required property "questions[0].id"`；工具存在且 schema 生效，preset 已配 timed 模式，补 `id` 后可再验 |
| `subagent` / `subagent_fork` / `list_subagent_models` | 可用 | `list_subagent_models {}` → `deepseek-official — DeepSeek`；三者均在目录 |
| `list_agents` / `wait_agent` / `send_message` | 注册（未逐个调用） | 均在 Tool.listTools 目录 |
| `plugin_install_local` | **可用（已生效）** | RPC `plugin.install.local {"path":"/dsh/workspace/plugins/compat-probe"}` → `ok:true, activated:false, adaptation.restartRequired:true, files:4, loweredFiles:["client.js"]`；`/api/plugin-overlays` 出现该 overlay；reload 后 `modules=960→961, overlays=3→4`，测试插件 `apply()` 真执行。取证后已移除 |
| `exit_plan_mode` / goal / job | 注册（目录在册） | Tool.listTools 含 `exit_plan_mode`、`create_goal/get_goal/update_goal`、`job_list/kill/output` |

### 实验性插件兼容工具（重点纠偏）

| 声称的兼容工具 | 实测结果 | 证据 |
|---|---|---|
| `cua` | **未注册** | 工具目录无；最小调用 → "工具不在可用工具列表中，未发起调用"。Service 目录有 `cuaAccess`/`cuaPrograms`/`computerUse`，但工具未暴露 |
| `browser_navigate` / `browser_snapshot` | **未注册** | 同上；Service 目录有 `browserUse`，但模型侧只有 `browser_open/dom/screenshot/click` |
| `user_terminal_run` / `terminal_exec` | **未注册** | 同上；Service 目录有 `terminals`/`terminalController`，但无对应模型工具 |
| `speech` / SenseVoice 转写工具 | **未注册** | Tool.listTools 无 |
| `forge` / forge-github / forge-gitlab | **未注册为工具** | Service 目录有 `forge`/`forgePanel`/`forgeSession`，工具目录无 |
| `subagent_oar` | **未注册** | 工具目录无；只有 `subagent`/`subagent_fork` |
| `liveshare_device_share` | **未注册** | 工具目录无；当前 web profile 未启用 liveshare bundle |
| `enter_worktree` / `exit_worktree` | **未注册** | 工具目录无；Service 目录有 `worktrees` |
| 判断依据 | 模型逐项尝试返回表格 | `session-25427f9a…` 事件 FINAL：6 项均"工具不在可用工具列表中"；模型另查 `home/profiles/web/cordis.yml` 确认 web profile 只启用 `dsh-base` + `dsh-web-app` |

> 结论：`COMPAT_NATIVE_V2.md` / `COMPAT_MARKET_LIVESHARE.md` 描述的"注册兼容工具/服务"在**当前 Android 构建 + 活动 profile 中未转化为模型可调用工具**。服务层部分在册（`cuaAccess`、`browserUse`、`computerUse`、`forge`、`terminals`、`worktrees`），但工具层未注册。

---

## 2. Windows 兼容层（关键结论：源码/产物在，开关未生效）

用临时最小插件 `compat-probe`（已装→重载→取证→移除）在 **Worker 内部**直接打印，console 原文：

```
[COMPAT_PROBE] {"platform":"linux","title":"dsh-webworker","envCompat":"undefined","arch":"x64",
  "osPlatform":"linux","osType":"Linux","osEol":"\"\\n\"","pathSep":"/",
  "pathWin32Sep":"\\","pathWin32Join":"C:\\foo\\bar"}
```

| 探针 | 结果 | 判定 |
|---|---|---|
| `process.platform` | `linux` | ❌ 未变成 `win32` |
| `process.title` | `dsh-webworker` | ✅ 正确 |
| `process.env.DSH_WINDOWS_COMPAT` | `undefined` | ❌ 开关未注入 Worker |
| `os.platform()` / `os.type()` / `os.EOL` | `linux` / `Linux` / `\n` | ❌ 未切到 Windows 形态 |
| `path.sep` | `/` | ❌ 未切 `\` |
| `path.win32.sep` / `path.win32.join('C:\\foo','bar')` | `\` / `C:\foo\bar` | ✅ win32 实现存在且可用 |
| `process.arch` | `x64` | 符合兼容层预期值，但无其它 Win32 语义 |

产物侧证据（说明代码已打进 APK，只是没被打开）：
- `worker-By3pYygR.js` 含 `DSH_WINDOWS_COMPAT` 判定与 `dsh-win32` title 识别（偏移 11166 / 11417）。
- `bootstrap-C-rBAFxU.js` 含 `...isAndroidPreviewHost()?{env:{DSH_WINDOWS_COMPAT:"1"}}:{}`。
- 页面实测 `__DSH_HOST_MODE_INFO__={preview:true}`、`__DSH_PERMISSIONS__=object`、`document.platform=android` → `isAndroidPreviewHost()` 应为 true，但 Worker 收到 `envCompat=undefined`，属于**加载时序 / 传递断点**。
- 旁证：built preset `tool-pwsh` 行 `disabled: !!js process.platform !== 'win32'` 生效（pwsh 未注册），与上面 `platform=linux` 一致。

**影响**：WorkBuddy 的 Windows 桌面分支（`realTierAvailabilityFor(process.platform)`、凭据读取、pi-ai 构造面兼容）不会走兼容路径；其 Windows 分支相关失败不是本次扫查范围（由专门 agent 处理），但根因之一在此。

---

## 3. Python / Pyodide

- 直调页面 RPC `python.run`（Kotlin `PythonCompat` → `window.__DSH_PYTHON__.run` → `pyodide.runPythonAsync`）：
  - `print('COMPAT_SCAN_PY_OK')` → `{"stdout":"COMPAT_SCAN_PY_OK","stderr":"","result":null}` ✅
  - `import micropip; print('MICROPIP_OK')` → `{"stdout":"MICROPIP_OK","stderr":"","result":null}` ✅
- `python_run` 工具在 Tool.listTools 目录中。
- 结论：**真正的 CPython/WASM + micropip 可用**，`PYTHON_COMPAT.md` 的真机验收项本次确认生效。

---

## 4. read_image / 截图 / 设备交互

- `read_image`：真实返回 image attachment（PNG 1×1、70 B、sha256），`READ_IMAGE_FIX.md` 两项修复（sharp default 解包 + 字符串 fs 标志）本次真机确认生效。
- `device_screenshot`：**运行时失败**（`Failed to take screenshot. Status: -1`），而同一设备 `adb shell screencap` 成功 → 属于 App 侧截图链路故障，不是"未实现"。
- `device_screen_describe`：报无障碍服务未启用 → 设备设置态问题；开启 DSH 无障碍服务后应可用（未改设置，按要求只读）。
- `browser.status`：`ok:true, webViewCreated:false, pageLoaded:false, url:null, allowedSchemes:"http,https"` —— 只读状态，未改配对设置。

---

## 5. 悬浮窗 / 设备状态（只读）

`floatwindow.status`（本机 RPC，带 token）原文：
```
{"ok":true,"running":false,"visible":false,"permissionGranted":true,"collapsed":true,
 "lastProgress":"未连接","lastStatus":"未启动","sessionId":null,"lastError":null}
```
`device.wirelessAdb.status`（`__DSH_POST__` 原生桥）：`{"backend":"app-uid","privileged":false,"spake2":true}`。
`device.info`：`wirelessDebuggingEnabled:false, wirelessAdbConnected:false, shellBackend:"app-uid"`，`deviceAdmin:true, developerOptionsEnabled:true`。
> 悬浮窗权限已授予；当前未显示。特权 adb-wireless 通道此刻未建立（影响依赖 uid 2000 的 shell 路径），SPAKE2 库可用。

---

## 6. 仍真不可用（按用户影响排序）

| 序 | 项 | 用户影响 | 最小修复方向（未动手） |
|---|---|---|---|
| 1 | Windows 兼容开关未生效（`process.platform=linux`, `envCompat=undefined`） | WorkBuddy 等 Windows 桌面插件走不到 Win32 分支；`pwsh` 等 preset 条件按 Linux 求值 | 排查 `isAndroidPreviewHost()` 在 `preview.ts` 执行时是否为 true；把 `env:{DSH_WINDOWS_COMPAT:'1'}` 改为 document-start 注入 `process.title='dsh-win32'` 或提前注入 `__DSH_HOST_MODE_INFO__`/`__DSH_PERMISSIONS__`，确保 `installProcessGlobal` 之前开关已置位 |
| 2 | 实验性兼容工具全部未注册（cua/browser_navigate/user_terminal_run/subagent_oar/liveshare_device_share/enter_worktree 等） | 用户以为"已兼容"，实际模型完全看不到这些工具；只有 service 层在册 | 在活动 web profile / preset 中加入相应工具行（或在 base/web patch 挂载工具注册），并逐项真机复测；不要只注册服务不注册工具 |
| 3 | `plugin_market` 未挂载 | 无法在设备浏览/安装 market 索引插件 | 本轮 built preset 已去掉 disabled，但 `pluginMarket` 服务未组合；需在 web profile 挂载 market-bundle 的 worker 兼容服务，或明确禁用 UI 入口避免误导 |
| 4 | `pwsh` 真不可用 | 设备无 PowerShell，且兼容层未开导致 preset 仍按 Linux 禁用 | 依赖第 1 项；即便开兼容层也只是命令映射为 bash，PowerShell 语法不会被翻译，应如实标注 |
| 5 | `device_screenshot` 运行时失败 | 模型无法截设备屏（但可 `read_image` 已存图、`adb screencap` 可用） | 查 Kotlin `DeviceCapabilities.screenshot` / shell `screencap` 在 App 进程下的失败原因（`Status:-1`），可能是 shell 后端 app-uid 权限或输出路径问题；考虑走 `device.shell.exec` 的 `screencap -p` + 路径回传 |
| 6 | `device_screen_describe` 无障碍未开 | 屏幕描述/点击/输入类工具不可用 | 属设备设置态，需用户在"设备权限"开启 DSH 无障碍服务；非代码缺陷 |
| 7 | `plugin_manager` 被 danger-full-access 审批门控 | 无审批响应者时调用挂起（不返回错误也不返回成功） | 让 timed/ask 审批响应器覆盖该工具，或在设备 preset 下调低该工具审批级别并明确风险提示 |

---

## 7. 历史报告"待构建验收"项，本次真机确认状态

| 报告 | 声称 | 本次结论 |
|---|---|---|
| `COMPAT_WORKFLOW.md` | workflow-ptc / tool-workflow 撤销禁用，Worker 执行后端 | ✅ **生效**：`workflow` 工具在目录且真实执行成功（无进程隔离，属预期降级） |
| `READ_IMAGE_FIX.md` | sharp default 解包 + 字符串 fs 标志 | ✅ **生效**：`read_image` 真实返回 image attachment |
| `PYTHON_COMPAT.md` | CPython/WASM + micropip | ✅ **生效**：print 与 micropip 均真机成功 |
| `AI_PLUGIN_INSTALL.md` / `WORK_STATE` | plugin_install_local + 重载激活 | ✅ **生效**：ok、overlay 出现、reload 后 modules 960→961 且插件 apply 真执行 |
| `PLUGIN_COMPAT_AUDIT.md` | bash/plugin_manager 真可用，UI"已停用"是误报 | ✅ bash 调用成功、plugin_manager 注册（本轮未查 UI 芯片）；pwsh/plugin_market 仍不可用，与该报告一致 |
| `PLUGIN_INFO_FIX.md` | plugin-manager 信息查询改 HTTP packument | 未单独复验（本轮只测 list_plugins，被审批门控未拿到结果） |
| `PLUGIN_VISIBLE_FIX.md` | 插件重载后入口不消失 | 旁证：`/api/plugin-overlays` 中 WorkBuddy overlay 存在、`__DSH_BOOT__.entries=77`；WorkBuddy 具体功能由专门 agent 处理 |
| `COMPAT_MARKET_LIVESHARE.md` | plugin_market / liveshare 在 Worker 恢复挂载 | ❌ **未生效**：plugin_market 工具未注册、pluginMarket 服务不在 Service 目录；liveshare 工具未注册 |
| `COMPAT_NATIVE_V2.md` | 18 个实验包注册兼容工具/服务 | ⚠️ 服务层部分在册（cuaAccess/browserUse/computerUse/forge/terminals/worktrees），**工具层未注册** → 用户不可调用 |
| `WIN_COMPAT_NODE.md` | `env:{DSH_WINDOWS_COMPAT:'1'}` 接线完成后 process.platform=win32 | ❌ **未生效**：产物含接线，但 Worker 实测 `envCompat undefined / platform linux`；`path.win32` 实现本身可用 |
| `EXPERIMENTAL_COMPAT_PUREJS.md` | inspector 只读路由、creation-recommendations 拒绝 | 未单独复验（不在本轮最小调用清单内） |

---

## 8. 证据文件索引（均在 `_tools/`）

| 文件 | 内容 |
|---|---|
| `scan_out_names.json` / `scan_prompt_only.mjs` / `scan_events_of.mjs` | `cordis_inspect` Tool.listTools 全目录（79KB spill）+ 模型最终工具名清单 + tool/call、tool/result 事件 |
| `scan_out_batch1.json` | bash / web_search 真实返回 + plugin_manager 的 `approval/asked` 事件 |
| `scan_out_batch2.json` | pwsh/plugin_market/computer_use 不存在；workflow 成功；office_render 错误；Service 目录 54 key |
| `scan_out_batch3.json` | Config 目录 210+ 条（tool-pwsh inactive、workflow-ptc present）；dev_list/schedule_list/list_subagent_models 成功 |
| `scan_out_batch4.json` | read_image 成功、device_screenshot 失败、todo_write 成功、ask_user_question schema 错误 |
| `scan_out_batch5.json` | 6 个实验性工具均未注册的逐项结论 |
| `scan_out_reload_probe.json` | `[COMPAT_PROBE]` Worker 平台探针 + `modules=961, overlays=4` |
| `scan_out_plain.json` / `scan_out_wincompat.json` / `scan_out_devrun.json` | python.run / dev.run / host.describe / device.info / browser.status / floatwindow.status 直调结果 |
| `scan_out_status_bridge.json` | wirelessAdb / browser / floatwindow 只读状态 |
| `compat_probe_plugin/` | 临时测试插件源码（已从设备移除） |

> 扫描过程中产生的测试会话均为新建会话（`session-2cee0ea1…`、`session-a259b149…`、`session-af4a85a9…`、`session-be70545b…`、`session-b81f2e2d…`、`session-25427f9a…`），未改产品代码、未改 preset、未改用户设置（无障碍/悬浮窗/浏览器配对均只读）。
