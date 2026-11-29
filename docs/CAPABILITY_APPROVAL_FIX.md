# 适配性修复交付：设备能力工具补全 + 审批门禁修复

> 日期：2026-11-29　时间盒：75 分钟
> 依据：`_tools/ANDROID_ADAPT_AUDIT_CAPABILITIES.md`、`_public/docs/RUNTIME_COMPLETENESS_AUDIT.md`、`_tools/PLUGIN_API_EXPOSURE.md`
> **边界遵守**：只改源码/提示词/工具 schema；**未构建、未安装 APK、未 adb、未连设备、未改 GitHub**。主 agent 统一构建验证。
> 两份 Kotlin 源码树（`android/app/...` 与 `_public/app/...`）中原本逐字节相同的 `LocalDshHost.kt`、`DeviceShell.kt`、`AndroidShellCommands.kt` 已同步改两份；`DshHostEngine.kt`、`AgentGuidance.kt` 逐处同步改两份（两树其它段落原有差异未动）。

---

## 1. 任务 1：设备能力工具补全（让 AI 知道已有 RPC）

### 1.1 Worker 工具目录 `packages/experimental/device-tools/src/index.ts`

发现：`notify_bubble`、`notify_pending`、`media_record`、`media_stop` **在审查之前就已存在**（文件 mtime 2026-11-27），审查里的「toolSchemas() 没有」指的是经典宿主 `DshHostEngine.staticToolSchemas()`，不是 Worker 的 device-tools。因此没有重建后端，只做补全与纠偏：

| 改动 | 内容 |
|---|---|
| 相机 schema（第 473 行） | 原文「Ask the device camera to capture a photo…」改为 **「Silently capture one JPEG frame with the device Camera2 backend… NO system camera UI and NO user shutter press」**，并强调落盘路径出现前不得报成功。与 `DeviceCamera.kt` 实现一致。 |
| `notify_bubble` | 明示只发**本 App** `dsh_agent_bubble` 通知、不读他人通知；回复经 `notify_pending` 消费。 |
| `notify_pending` | 明示 **stateful / 会消费**（`notifier.drain`），非纯只读。 |
| 新增 `notify_status` | 包装**已存在**的 `notifier.status` RPC，非消费式窥视，供先看队列再看回复。 |
| 新增 `media_status` | 包装**已存在**的 `media.status` RPC，只读录音/录像状态。 |
| `device_screen_describe/click/input` | 如实标注：无障碍服务 + **系统总开关**缺一不可；`accessibility=false` 时**当前不可用**，并给出精确引导路径（设置 → 辅助功能/无障碍 → 已下载的服务 → DSH → 打开）。工具保留，不再假装可用。 |
| `SENSITIVE_CALLS` | 新增 `notify_bubble`、`notify_pending`、`media_record`、`media_stop` 四项审批提示（此前这四项在模型工具路径上无门禁）。 |

> 新工具均为只读 RPC 包装，未新增未实现的后端；`dsh-rpc.json` 未触碰。

### 1.2 Kotlin 提示词 / schema

- `DshHostEngine.kt`（两树）：`device_camera` 描述从「打开系统相机、用户按快门」改为 **Camera2 静默抓帧、无系统相机 UI、无用户快门**；`computer_use` / `device_screen` 描述加入「accessibility=false（总开关关闭）时当前不可用 + 精确引导路径」，消除「服务不在」的误判。
- `AgentGuidance.kt`（两树）：新增 `== DEVICE CAPABILITIES: WHAT IS REALLY AVAILABLE ==` 段，覆盖无障碍三态、相机静默抓拍、Worker 侧通知/媒体工具、设备管理员「只激活无策略」、shell 真实边界、dev/python 免/需审批口径。
- `webworker-runtime/src/android/capability-guidance.ts`：
  - 提权表述由「已经提权」改为**会话态、需每次复核**；
  - `input tap|swipe`、`wm size|density` 写入从「可用于屏幕操作」改为**不可用/只查询**，改推 `device_screen_*` / `computer_use`；
  - 管道/重定向从「不支持」改为**支持 `|`、`&&`/`||`、子 shell、分组、重定向；不支持循环/函数/case/进程替换**（与 `webworker-runtime/README.md:74` 一致）；
  - 审批段改为：`dev_run`/`dev_test`/`python.run` 在 standard/permissive 免弹窗，`dev_install`/`dev_automate` 有门禁；设备工具自身也注册审批提示。

### 1.3 有意未做（停手项）

- **设备管理员策略工具未新增**：`device_admin.xml` 声明 8 类策略，但全代码树无 `DevicePolicyManager` 调用。新增 `device_admin_lock/wipe` 会是假 API（高风险权限提升），按「不新增未实现后端」原则停手；只在提示词里明确「仅激活、无可执行策略」。
- **经典宿主 `DshHostEngine.toolSchemas()` 未加入 notifier/media 工具**：Worker 已覆盖；经典宿主加工具需要同时加分发分支与快照，超出本次时间盒与验证范围，留待主 agent 决策。

---

## 2. 任务 2：审批门禁修复

### 2.1 模型 `dev.*` 路径注入 authorize（不再默认放行）

- `DshHostEngine.kt`（两树）：
  - 把原先内联在 `jsBridge` 里的 `authorize` lambda 提取为唯一实现 `jsBridgeAuthorize`，页面桥与预览 dev 运行时共用，避免口径漂移；
  - 新增 `authorizeJsBridge(op,args)` 与 `authorizeDevRuntime(op,args)`；
  - `authorizeDevRuntime` 的**窄门禁**：`dev.status`/`dev.list` 直接放行；`dev.run`/`dev.test` 在 standard/permissive 放行（**保护已验证主路径**），strict 下按敏感脚本审批；`dev.install`/`dev.automate` 始终映射到页面桥 `js.shell.run` 口径审批。拿不到会话或门禁异常一律 fail-closed。
- `LocalDshHost.kt`（两树）：`devRuntime` 构造传入 `authorize = { op,args -> engine.authorizeDevRuntime(...) }`（异常 fail-closed）。

设计取舍：任务要求「审批只在危险动作上」。把 `dev.run` 全量门禁会直接破坏审计里 CDP 实测通过的 `dev.run`/`dev.test`（RPC 没有会话上下文，会一律 APPROVAL_REJECTED），因此按上表收窄；`python.run` 保持原路径不变。

### 2.2 `/api/respond` 自签堵口（双凭证）

- `LocalDshHost.kt`（两树）：
  - 新增独立随机凭证 `approvalToken`，存私有文件 `dsh-approval-token`，**与 `dsh-local-token` 分离**，不通过任何 RPC / 窗口全局暴露；
  - `localTokenScript()` 注入的 `window.fetch` 补丁在 `/api/respond` 请求上附加 `X-Dsh-Approval-Token`；凭证只存在于 IIFE 闭包变量 `approvalSecret` 中（不挂 `window`，`window.fetch.toString()` 只看得到变量名）；
  - `respondRpc` 增加 `approvalHeader` 参数；`client-response` 必须同时具备合法 RPC token **和**合法审批凭证，否则 401 + 明确错误文案；其它 RPC 口径不变。
- **威胁覆盖**：Worker 插件只持有 `localToken` 与 `deviceBridge.token`，拿不到审批凭证 → 不能给自己的请求自签。页面 UI 走被打补丁的 `window.fetch`，审批流程继续可用（`_tools/verify_all.js` 等页面脚本自动获得新头）。
- **残留风险（如实）**：页面主世界里的恶意插件可以在 UI 调用 `fetch` 时包裹/观察 `init.headers` 从而窃得审批凭证；这要求它在页面上下文执行任意代码，而该上下文本来就持有完整 RPC token。彻底隔离需要原生审批对话框 + 独立 `@JavascriptInterface` 回传（跨仓改造），本次未做。

### 2.3 `AndroidShellCommands.confirm()` 真正接线

- `AndroidShellCommands.kt`（两树）：新增构造参数 `confirmationGate`；`pm clear` / `settings put` 登记一次性令牌后调用 `gatePending(...)`，**只有宿主明确批准才调用 `confirm(token, true)` 真正执行**；未注入门禁、异常或拒绝时令牌立即作废并返回「未执行」，不伪造成功。
- `DeviceShell.kt`（两树）：新增 `@Volatile confirmationGate` 并注入兼容层；回调异常按拒绝处理。
- `LocalDshHost.kt`（两树）：`shell.confirmationGate = { kind, description, token -> engine.requestShellConfirmation(...) }`。
- `DshHostEngine.kt`（两树）：新增 `requestShellConfirmation()`，用当前工具会话 `toolSessionId`/`currentAgentSessionId` 走原 `requestApproval`，无会话 fail-closed。

效果：`bash` 工具里的 `pm clear` / `settings put` 会真的弹审批并在批准后执行；插件直连 `device.shell.exec` 无会话时**不执行**（保守）。令牌依然一次性、不可重放。

### 2.4 提权通道下「误拦命令」的处置（停手项，保守）

`AndroidShellCommands` 在 `DeviceShell.exec` 里先于 adb-wireless 拦截，导致 `input tap/swipe`、`wm size/density` 写入等不可用。**未放行**，理由：
1. 坐标注入属于其他 agent 的「触摸注入」边界；
2. 让路给 adb-wireless 会让全局显示写入/事件注入绕过现有审批门禁，违反「不绕过审批」；
3. 这些命令本就有替代路径（`device_screen_*` / `computer_use`，需无障碍总开关）。

改为在拒绝文案与提示词里**如实说明**：提权通道不绕过应用级门禁、命令未执行、参数未改变。安全起见宁可 gate 更严。

---

## 3. 门禁设计一览

```
模型 dev.* / shell 工具
  → DshHostEngine (toolSessionId 钉会话)
     → ApprovalPolicy.preset() 判定 ask
        → requestApproval → approval/requested mux 帧 (rpcId)
           → UI 页面 window.fetch(patched) 带 X-Dsh-Local-Token + X-Dsh-Approval-Token
              → POST /api/respond → respondRpc 双凭证校验 → respondToClient → 执行
Worker 插件直连 /api/dev.* 或 /api/device.shell.exec
  → 只有 localToken；dev.install/automate 与 shell 待确认操作拿不到会话 → fail-closed
```

---

## 4. 主 agent 验证方式（我未构建/未 adb）

1. **构建**：`android/app` 与 `_public/app` 两树 Kotlin 编译 + `device-tools` / `webworker-runtime` TS 类型检查（新增两个只读工具可能影响工具数量快照，需同步）。
2. **不回归主路径**（standard 预设，页面 `fetch`，无会话）：
   - `dev.status`、`dev.run {code:"console.log(1+1); return 42;"}`、`dev.run {code:"const x: number = 7; return x+1;", language:"ts"}`、`python.run {code:"print('OK')"}`、`device.shell.exec {command:"echo OK"}` → 均应 HTTP 200 且返回真实值（`dev.install`/`dev.automate` 例外，见下）。
3. **门禁生效**：
   - `POST /api/respond` 只带 `X-Dsh-Local-Token` → 401，错误文案含「审批凭证无效」；页面 fetch 自动带双头时仍 200（走一次真实 UI 审批）。
   - `dev.install` / `dev.automate` 无会话 → `{ok:false,error:{code:"APPROVAL_REJECTED"}}`。
   - strict 预设下 `dev.run` 无会话 → APPROVAL_REJECTED；恢复 standard 后恢复。
   - 模型 `bash` 工具执行 `settings put system dsh_probe 1` → 触发审批；批准后设置真的写入（用 `settings get` 复查），拒绝/无会话时 `get` 应仍为 null。
4. **工具目录**：`device_camera_capture` 描述含 `silent`/`Camera2`/`NO user shutter`；`accessibility=false` 时 `device_screen_*` 描述含「currently unavailable」；`notify_status` / `media_status` 可调通 `notifier.status` / `media.status`。
5. **提示词**：确认预览 system prompt 中不再出现「input tap|swipe / wm 写入可用」「管道/重定向不支持」。

---

## 5. 限制与未决

- 未构建、未安装、未真机复测；一切运行时结论需主 agent 验证。
- `/api/respond` 双凭证只隔离 Worker 侧插件；页面主世界的恶意脚本仍可观察 header（见 §2.2）。
- `dev.install` / `dev.automate` 在**无会话的 preview RPC 路径**上现在默认拒绝（fail-closed）；若主 agent 希望它们可用，需要走带会话的模型工具路径或设计宿主直连审批（本次未做）。
- `AndroidShellCommands.confirm()` 的审批同步阻塞 shell 线程最多 5 分钟（与现有 `requestApproval` 一致）。
- **未修**：preview 的 `dshctl` 高危子命令仍走 `LocalDshHost.dispatchBuiltin`，只回显 `pendingConfirmation` token，没有响应者（与 `AndroidShellCommands` 的 pending map 不同）。本次未动该路径，避免同时改两个审批门造成语义冲突。
- 无障碍总开关、设备管理员策略、位置/蓝牙/传感器缺失等属于设备/策略层问题，源码侧只做如实描述，未改系统设置。

---

## 6. 回滚

按文件逐项撤销（无需改数据结构）：

1. `packages/experimental/device-tools/src/index.ts`：删除 `notify_status` / `media_status` 两个工具块、四个 `SENSITIVE_CALLS` 条目；恢复相机/屏幕/通知描述原文。
2. `webworker-runtime/src/android/capability-guidance.ts`：恢复 §1.2 所列段落原文（尤其 line 21/29/30/33/37/46）。
3. 两树 `DshHostEngine.kt`：删除 `jsBridgeAuthorize` / `authorizeJsBridge` / `authorizeDevRuntime` / `requestShellConfirmation`，把 `authorize = jsBridgeAuthorize` 还原为原 lambda；恢复三处 schema 文案。
4. 两树 `LocalDshHost.kt`：删除 `approvalToken` 与 `localTokenScript()` 的审批头；`devRuntime` 去掉 `authorize` 参数；`respondRpc` 去掉 `approvalHeader` 参数并把调用点还原为 4 参；删除 `shell.confirmationGate` 注入。
5. 两树 `DeviceShell.kt`：删除 `confirmationGate` 属性，恢复 `AndroidShellCommands(context, fullAccess = ...)` 单行构造。
6. 两树 `AndroidShellCommands.kt`：删除 `confirmationGate` 构造参数与 `gatePending()`，`pmClear`/`settings put` 恢复原 `ok(pendingConfirmation…)` 返回；恢复三处拒绝文案。
7. 两树 `AgentGuidance.kt`：删除新增的 `DEVICE CAPABILITIES` 段。

> 若只需回滚安全修复而保留提示词纠偏，做 3–6 即可（两段提示词与工具描述彼此独立）。
