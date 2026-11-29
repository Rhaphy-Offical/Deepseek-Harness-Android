# 悬浮窗显示思维链（thinking / reasoning）—— 调研、改动与待验证

时间盒：2026-11-29。本次**只改源码**，未构建、未安装 APK、未做 adb 操作（由主 agent 统一构建验证）。

## 1. 结论：思维链数据源在哪，不在哪

### 1.1 `ui.progress.get` 里没有思维链正文

- Kotlin 侧实现：`app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt:815` 的 `uiProgress()`。
- 返回字段：`busy / sessionId / title / running / phase / detail / turn / step / updatedAt / sessions / source`。
- `phase` 确实会出现 `"thinking"`，但它来自 `step/start` 事件（`:864-868`），只是固定文案「推理步骤 N」，
  **不是模型思维链文本**。该函数的 `when(ev.type)` 只处理 turn/step/tool/approval/assistant-message/user-message，
  Kotlin 引擎会话事件里没有任何 `reasoning` / `thinking` 分支。
- 因此：悬浮窗每秒轮询的 `ui.progress.get` 拿不到思维链；在 Kotlin 侧新增 `ui.thinking.get` 也无数据可取
  （`DshHostEngine.kt` 全文无 `reasoning` 字面量），这条路线不成立，已放弃。

### 1.2 真正的数据源：`session.history` 的 `assistant/message` 内容块

上游 DSH 会话格式（snapshot 实证，如 `snapshots/acp/cancel/session.v4.jsonl`）：

```json
{"type":"assistant/message","data":{"turn":1,"step":1,"message":{"role":"assistant",
  "content":[
    {"type":"reasoning","text":"The user wants me to ..."},
    {"type":"text","text":"最终答复"}
  ]}}}
```

- 思维链**不是独立事件**，没有 `assistant/thinking.get` 之类 RPC；
  它是 `data.message.content[]` 中 `type === "reasoning"`（兼容 `thinking` / `redacted_thinking`）的 block。
- 佐证 1：`packages/llm/llm-deepseek/src/translate.ts:74` 把 `thinking_delta` 折进 `content.type === "reasoning"`。
- 佐证 2：`assets/plugins/@deepseek-ai/dsh-client-ui-trajectory/client.js:6601,6625` 把 `kind/type === "reasoning"`
  映射成展示用 `thinking`。
- 佐证 3：Kotlin 侧 `host/SessionQueryTools.kt:526-529`、`host/SessionExporter.kt:141` 已把
  `"text" | "reasoning" | "output_text"` 当作正文块识别。
- 佐证 4：前端主会话渲染 `dsh-client-ui-conversation/client.js:9481` 把 `kind === "reasoning"` 渲染成
  `ReasoningRow`（Think 折叠行，`data-variant="think"`，正文节点 class 含 `thinkBody`，摘要 class 含 `summary`）。
- `dsh-rpc.json` 只是 golden RPC 响应样本，未定义任何 thinking 专用 RPC；worker-runtime `src/`
  也没有 thinking 路由（只在 provider/model 配置层出现 `reasoning` 字段）。

### 1.3 悬浮窗的两条取数路径都要改

| 模式 | 历史数据来源 | 之前为何看不到思维链 |
| --- | --- | --- |
| classic（Kotlin 引擎） | `FloatWindowService.parseHistory()` 解析 RPC `session.history` | 只取 `type == "text"` 的 block，`reasoning` 被丢弃 |
| preview（默认，页面/Worker） | `MainActivity` 注入 tracker 的 `foldMessages(events)` → `floatwindow.session` bridge → `onPageSession` | 同样只取 `text`，且快照签名不含思维链，流式增长不推送 |

UI 会话（`session-<uuid>`）在 Worker 的 `session.history` 里查不到，tracker 回退读页面 DOM
（`readDomMessages()`），所以 DOM 里的 Think 行也要单独采集。

## 2. 改动（仅悬浮窗相关文件）

1. `bridge/FloatWindowService.kt`
   - `parseHistory()`：把 assistant 消息的内容块分两路收集，`text/output_text` → `text`，
     `reasoning/thinking/redacted_thinking` → 新增 `thinking` 字段；仅思维链的消息也会保留（流式中间态）。
   - 正文上限仍 1200 字，思维链上限 1600 字，避免长推理把视图撑爆。
   - 未改 `ui.progress.get`、`session.prompt`、会话归属、空态、Logo/collapse 逻辑。
2. `MainActivity.kt`（仅 `INJECT_BRIDGE_JS_A` 的悬浮窗 tracker 区块）
   - 新增 `contentParts(content)`：`{text, thinking}` 双通道解析；`foldMessages()` 用其结果。
   - 新增 `readDomThinking(node)`：从 `[data-variant="think"]` 的 `[class*="thinkBody"]`
     取正文，取不到时退到 `[class*="summary"]` 摘要行；从 assistant 正文里剔除一次 Think 行文本，避免重复。
   - `pushSnapshot()` 的签名追加 `tailThinking`，思维链流式增长会触发推送（仍受 1s tracker 节流）。
   - 推送 payload 从 `{role,text}` 变为 `{role,text,thinking}`；之前的字段和发送/排队逻辑未动。
3. `bridge/FloatChatAdapter.kt`
   - 数据项改为 `ChatItem(role, text, thinking)`；渲染签名包含 thinking。
   - 每条 AI 气泡下可挂一个思维链区：默认折叠为「Think · 展开」，点击展开灰色小字，
     再点收起；展开状态按消息下标保存在 `expandedThinking`，流式重建列表不会突然收起。
   - 样式只用现有 `FloatTheme` / 页面 token（次级/三级文字色、细边框、小圆角、非 Material 强调色），
     与正文气泡同一套 DSH 语义色。正文仍限 16 行，思维链正文限 10 行 + 省略号。
4. `res/layout/float_chat_item.xml`
   - 根由单个 `TextView` 改为 `LinearLayout`：保留 `floatBubble`，新增
     `floatThinkingBlock` / `floatThinkingHeader` / `floatThinkingBody`（默认 gone）。
   - 其它布局未动；`float_window.xml` 未改（消息列表仍是 380dp ScrollView）。

未触碰：模型菜单、workspace、latest_reminder、插件桥、Worker bundle、VFS、preset、其它插件代码。

## 3. 真机待验证项（主 agent 执行）

前置：用会思考的模型（如 `deepseek-v4-flash` 且 reasoning effort 非 off）发起一轮对话。

1. **classic 模式**：切后台展开悬浮窗 → AI 气泡下出现 `Think · 展开`；点击后显示 `reasoning` 文本，
   内容应与 DSH 主界面 Think 行展开后一致（不是「推理步骤 N」占位）。
2. **preview 模式（默认）**：同样验证；UI 会话走 DOM 回退，Worker 会话走 `session.history`。
3. **流式增量**：提问后立刻切后台并展开，观察思维链是否随页面增量变长（签名含 `tailThinking`）；
   最终答案落库后思维链仍保留。
4. **折叠/展开**：点击多次可切换；切后台→前台→后台（PAUSE/RESUME）后展开态与消息不丢。
5. **回归**：会话归属（仍是切后台前那条）、发送（优化气泡 + 页面输入框落库）、
   Logo 点击展开/拖动/× 收回、空态「前往 DSHA 开始对话」、无全屏模糊、滚动到底部。
6. 探针建议：`floatwindow.status` 的 `sessionId` 与页面 `dsh.sessions.current` 一致；
   抓一次 `floatwindow.session` payload，确认 `messages[].thinking` 非空（可用 `_tools/fc_inspect_snapshot.js` 改字段）。
7. 若真机 `thinking` 始终为空：优先检查模型是否真的输出 reasoning（主界面 Think 行是否存在），
   再看 `session.history` 的 `data.message.content` 里 block 的 `type` 是否为本报告之外的别名。

## 4. 限制与已知取舍

- 思维链不是逐 token 实时 stream：classic 2s / preview 1s 轮询粒度，且只有落库/渲染后的内容块可见。
- DOM 回退取的是页面已渲染的 Think 行；折叠状态下只能拿到摘要行（首行），
  主界面展开 Think 行后下一轮快照才可能拿到全文（取决于 DisclosureRow 是否保留正文节点）。
- 思维链截断 1600 字；正文 1200 字。超长推理只显示前段。
- 展开态按消息**下标**保存；会话切换导致列表整体变化时，展开态可能落到另一条消息上（不影响内容正确性）。
- `readDomMessages()` 中剔除 Think 行文本是字符串首次匹配；若正文里恰好有完全相同的片段，
  可能误删一段正文。属保守取舍，不影响思维链本身显示。
- 本变更未在 Kotlin 侧新增任何 RPC，也不伪造思维链：拿不到 reasoning block 时思维链区完全不显示。

## 5. 回滚

按文件粒度撤销即可，互不依赖：

- `git checkout -- android/app/src/main/java/ai/deepseek/dsh/android/bridge/FloatChatAdapter.kt`
- `git checkout -- android/app/src/main/java/ai/deepseek/dsh/android/bridge/FloatWindowService.kt`
- `git checkout -- android/app/src/main/java/ai/deepseek/dsh/android/MainActivity.kt`
- `git checkout -- android/app/src/main/res/layout/float_chat_item.xml`
- 删除本文档 `_tools/FLOAT_THINKING.md`

若只想隐藏思维链但保留数据通路：把 `FloatChatAdapter.styleThinking` 所在的 `if (item.thinking.isNotBlank())`
分支改为 `if (false)`（或布局里把 `floatThinkingBlock` 保持 gone）即可，消息解析与推送无需回滚。
