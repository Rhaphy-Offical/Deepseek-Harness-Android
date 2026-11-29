# 插件适配 Round 2：两个"仍未适配"插件的残留根因修复

> 任务来源：用户实测"现有的两个插件似乎还是没适配上"。针对 `PLUGIN_ADAPTER_FIX.md` §5 明确标注的未覆盖残留问题（whale-widget 整文件 `Unexpected end of input`）以及 mnemon 依赖闭包是否真能落地。
>
> **边界遵守**：只改源码 `android/app/src/main/java/ai/deepseek/dsh/android/host/PluginAutoAdapter.kt` 与 `_tools/plugin-adapter/body_adapter_fix_selftest.js`（新增）+ 本报告。**未构建、未安装 APK、未 adb 改状态、未改 GitHub**；未碰触摸/侧栏/终端/模型菜单/workspace UI。registry 访问仅为只读 GET 元数据/tarball 用于验证，未向任何服务写入。
>
> 时间：2026-11-29。所有真机结论均为「待主 agent 统一构建/安装后验证」，本文不声称插件已激活。

---

## 0. 改动清单

| 位置 | 改动 |
|---|---|
| `PluginAutoAdapter.kt:1569` `adaptWorkerRequestBodyGeneral` | 废弃 `[\s\S]*?\n\}` 的脆弱正则；改为「正则定位函数头 + `matchingBraceEnd` 逐字符括号配平」，只替换函数自身范围，保留原缩进与 `async` 前缀，并保留 `const x = function…` 形态 |
| `PluginAutoAdapter.kt:1926` `matchingBraceEnd()`（新增） | 与既有 `matchingParen` 同源的轻量词法扫描：跳过字符串/模板串/行块注释/正则字面量，返回与 `{` 配对的 `}` 下标；不引入 AST 依赖 |
| `PluginAutoAdapter.kt:798` `resolveWorkspaceClosure` | 候选目录增加**工作区根 `node_modules`**，覆盖 `plugins/foo` 这类嵌套布局里 hoist 到根的兄弟包 |
| `_tools/plugin-adapter/body_adapter_fix_selftest.js`（新增） | 旧/新改写器镜像对照 + 真实 whale 归档复现；`--emit` 产物可直接 `node --check` |

---

## 1. `auto-dsh-whale-widget-0.4.2`

### 1.1 残留根因（上一轮 §5 的"未覆盖问题"）

上一轮已修 `export default {` → `exports.default = {;`（P0-1），但设备取回归档 `node --check` 仍报 `Unexpected end of input`。实测定位：

- `_diag_whale_x/node_modules/dsh-whale-widget/lib/index.js:735` = `exports.default = {;`（已知坏行）。
- 只把该行改成 `exports.default = {` 后，`node --check` 在 **line 3280** 报 `SyntaxError: Unexpected end of input`。
- 归档末尾 `:3267` 为 `/* dsh-android: body-adapter */`，`:3268-3275` 为注入的 `function readBody(req){…}`，**其后再无任何闭合**。
- 在文件尾补回 `});\n  },\n}` 后 `node --check` 立即通过（exit=0）。

结论：`adaptRequestBody` 的旧正则

```
function\s+(readJsonBody|readBody)\s*\([^)]*\)\s*\{[\s\S]*?\n\}
```

要求闭合 `}` 必须**在列 0**，且不跟踪嵌套括号。whale 的原始 `readBody` 嵌套在默认导出对象的 `apply()` → `effect(() => {…})` 回调里（缩进 4），其自身闭合是 `    }`，不匹配 `\n\}`；正则一路吞到列 0 的对象闭合 `}`，同时吞掉中间的 `});` 与 `  },`，并把新函数渲染在列 0。结果对象/回调永远不闭合 → `Unexpected end of input`。这与 P0-1 坏行是**两个独立缺口**，只修前者不够。

### 1.2 修法（通用，不逐插件硬编码）

1. 用 `fnRe = ([ \t]*)(async[ \t]+)?function\s+(readJsonBody|readBody)\s*\([^)]*\)\s*\{` 只定位**函数头**；`m.range.last` 即开括号位置。
2. `matchingBraceEnd(out, open)` 从开括号逐字符扫描，用深度计数找**该函数自己的**闭括号；扫描时跳过：
   - 单/双引号与模板串（含转义）；
   - `//` 与 `/* */` 注释；
   - 正则字面量（如 `/}/g`，用 `lastSig` 启发式 + `[...]` 字符类跟踪），避免 `/}/` 之类误减深度。
3. 只替换 `[函数头 … 匹配闭括号]` 这一区间；新函数逐行加回原缩进，并保留捕获到的 `async ` 前缀。
4. 语句位置守卫：匹配点前 64 字符 `trimEnd()` 后若以标识符/`.` 等非语句边界结尾则跳过；以 `=` / `:` / `(` / `[` / `{` / `,` / `;` / `}` 结尾或空前缀才改写。因此 `function readBody`、`async function readBody`、`readBody: function…`、`const x = function readBody` 都能覆盖，注释/字符串里的同名文本不会误伤。
5. 幂等：文件一旦含 `/* dsh-android: body-adapter */` 标记，整个改写器直接跳过（原语义保留）。

### 1.3 本地验证证据

`node _tools/plugin-adapter/body_adapter_fix_selftest.js --emit _tools/plugin-adapter/round2_out` → **6/6 PASS**：

| 用例 | 结果 |
|---|---|
| 旧实现复现：嵌套 `readBody` 吞掉对象闭合 | `node --check` → `Unexpected end of input`（`round2_out/01_buggy_broken.js`，**故意保留的失败样本**） |
| 新实现：嵌套形态原地替换、闭合保留 | `node --check` OK（`02_fixed_nested.js`），二次调用 `patched=0` |
| 顶层 `readBody`（WorkBuddy 形态） | `node --check` OK（`03_fixed_toplevel.js`），幂等 |
| 函数体内含正则 `/}/g`、模板串 `${…}`、注释 `}` | `node --check` OK（`04_fixed_tricky.js`），未被误判函数结束 |
| `const x = function readBody` 赋值形态 | `node --check` OK（`04b_fixed_assigned.js`） |
| **真实 whale 归档** | 只修坏行仍 EOF 错；补回 `});\n  },\n}` 即通过；还原注入前源码后新实现改写产物 `node --check` OK（`05_fixed_real_whale.js`） |

回归：既有 selftest 全过 — `universal_pipeline_selftest.js` **17/17**、`default_export_fix_selftest.js` **6/6**、`patch_config_fix_selftest.js` **4/4**、`adapter_selftest.js` **11/11**。Kotlin 文件静态括号平衡检查：`unclosed [] bad []`。

---

## 2. `auto-dsh-mnemon-0.5.56`

### 2.1 上一轮闭包修复的可达性核验（本轮只读实测）

上一轮新增 `resolveNpmClosure()` / `resolveWorkspaceClosure()`，但报告只做了静态推断（且写"剩余 17 个兄弟包"）。本轮实际核验：

1. **基线镜像包名扫描**：本地解 `app/src/main/assets/preview-app/preview/vfs-image.tar.gz.bin`，扫到 **451 个包**。mnemon 的 23 个 `dependencies` 中，`@deepseek-ai/cosmokit`、`@deepseek-ai/schemastery`、`fflate`、`yaml`、`zod` 已在镜像内；**不在镜像内的恰好是 18 个 `dsh-mnemon-*` 兄弟包**（9 provider + 4 source + 5 strategy），不是 17 个。
2. **registry 可达性与包存在性**：对这 18 个包逐个只读 GET `https://registry.npmjs.org/<name>`，再按 manifest 里的**精确版本**取 `dist.tarball` 并下载解包：
   - **18/18 OK**：manifest 里声明的版本都存在，tarball 可下载，包内 `package.json` 的 `name` 与依赖名一致，**0 个原生二进制**。
   - 体积：tarball 合计 **0.76MB**，解压合计 **2.85MB**，远低于 `MAX_CLOSURE_BYTES=48MB`；包数 18 < `MAX_CLOSURE_PACKAGES=20`（余 2 个名额给传递依赖）。
   - 这直接覆盖 adb 里报的 6 条 `package.json is not in the image`（`dsh-mnemon-source-runtime/documents/memory-spaces/skills`、`strategy-default-three-tier`，以及 mnemon 自身解析 source-memory-spaces 失败）：它们的包与版本都真实可取，上一轮的 BFS 分层下载路径**没有 registry/包名解析层面的阻断**。
3. **patch 侧**：`buildHomePatch()` 的 `availablePackages` 在 `files.putAll(closure.files)` **之后**重新由 `overlayPackageNames(files.keys) + baseImagePackages()` 计算，因此上述 18 个包落地后，`- id: mnemon-source-*` / `mnemon-strategy-*` 与 `use: dsh-mnemon-provider-*` 的 insert 行不会再因"无源码"被跳过；`group: true` 与整段 `config` 的保留由上一轮 P1 修复负责（本轮回归 4/4 通过）。
4. **语法侧**：对取回归档 `_diag_mnemon_x/.../lib/*.js` 全部跑 `node --check`：**14/14 通过**，mnemon 的失败不是语法问题，而是包解析问题，与依赖闭包修复路径一致。

### 2.2 本轮补的一个真实漏洞（工作区路径）

`resolveWorkspaceClosure()` 原候选目录为「插件目录旁 / 插件目录内 `node_modules` / 父目录 `node_modules`」。当插件位于 `根/plugins/foo` 时，父目录是 `根/plugins`，于是 hoist 在 **`根/node_modules`** 的兄弟包永远找不到（这正是 workspace 布局的常见形态）。本轮加入 `File(root, "node_modules")` 候选，且仍受 `canonicalInside(dir, root)` 约束，不会越出 SAF 工作区。

`readWorkspaceFiles()` 虽然跳过 rel 路径中的 `node_modules` 段，但传入的 `dir` 本身就是兄弟包目录，其 rel 路径形如 `lib/index.js`，因此**不会**把兄弟包自己的文件跳过 — 无需改那里。

### 2.3 如实降级（未改）

- npm 路径若个别包确实取不到（网络/registry 临时故障），进入 `closure.missing` 并 warning；`buildHomePatch()` 跳过无源码的 insert 行，不伪造 stub。
- 本地路径找不到的兄弟包同样进 `missing` + warning（`以下兄弟包未在工作区找到…`）。
- **闭包只保证包进入 overlay，不代表插件在 Android Worker 上功能完整**：记忆 provider 的外部服务/凭证、`!!js` 表达式降级为空串等限制沿用上一轮报告 §5。

---

## 3. 真机待验证项（主 agent 统一构建/安装后）

1. 重装 `dsh-whale-widget`：`/api/plugin-overlays` 安装结果的 `rewriteCounts.adaptRequestBody` 应为 1；从 overlay 取回 `lib/index.js` 跑 `node --check` 应 exit=0，且**不再出现** `exports.default = {;`、注入函数后仍有 `});\n  },\n}` 形态的闭合；`__DSH_BOOT__.entries` 应出现 `dsh-whale-widget`，logcat 不再有 `failed to compile: Unexpected token ';'` / `Unexpected end of input`。
2. 重装 `dsh-mnemon`：安装结果 `adaptation.dependencyClosure.resolved` 应包含全部 18 个 `dsh-mnemon-*@版本`，`missing` 为空；`__DSH_BOOT__.entries` 应出现 8 条 mnemon entry；logcat 不再有 `package.json is not in the image` / `mnemon-bundle … reading 'map'`。
3. `home/cordis.patch.yml` 应含 `group: true`、`config.mnemon.routingGuidance`、`lowScoreThreshold: 0.25` 与 9 条 `use: dsh-mnemon-provider-*`；boot 不 503。
4. 本地工作区安装回归：把 `voice-input-bundle` 与 4 个 `workspace:*` 兄弟包放在 `根/plugins/*` 或把兄弟包 hoist 到 `根/node_modules`，检查 `resolved` 是否包含 4 个兄弟包（SenseVoice 本身仍属平台限制，见下）。
5. 六插件回归：cost-meter / billion-context / web-ui / ouroboros / pet / surfcore 的安装结果与改写计数不应退化（本轮 selftest 17/17 + 11/11 已覆盖静态部分）。

---

## 4. 剩余限制（如实）

1. **未编译验证**：按约束未构建。Kotlin 改动只经过括号平衡静态检查；`matchingBraceEnd` 中的 `when` + `continue`、字符串模板 `${asyncPrefix}` 等需主 agent 构建时确认，若有 Kotlin 语法/API 问题请直接修。
2. **JS 镜像非 Kotlin 字节码**：selftest 是纯 JS 镜像，逐行对照改写器逻辑；不能替代真机 Kotlin 产物。真实 whale 归档是**已适配产物**，本轮通过"补回被吞闭合 / 还原注入前源码"间接复现，未拿到上游未适配的原始 tarball。
3. **正则字面量启发式**：`matchingBraceEnd` 用 `lastSig` 判断 `/` 是否为正则起始；极端形态（如除号紧接 `}`、JSX/TS 语法）可能误判，此时最多导致该 `readBody` 不被替换（保守跳过），不会破坏原有闭合。
4. **依赖闭包仍是"把包放进去"**：18 个兄弟包可下载且无原生二进制，但 provider 的外部 API、凭证、`!!js` 配置求值在 Worker 侧仍降级；闭包预算 20 包 / 2 层 / 48MB 未变。
5. **语音识别仍属平台限制**：`speech-to-text-sensevoice` 依赖 `sherpa-onnx-node` 原生 addon + 子进程 + GB 级模型，上游自身在 Worker 走 `DEVICE_REMOTE_API_REQUIRED`；本轮未尝试让它在 Android 上跑。
6. **面板开关语义未改**（M5）：`setUiState()` / `setEnabled()` 仍只改 UI 快照，不在本任务范围。
