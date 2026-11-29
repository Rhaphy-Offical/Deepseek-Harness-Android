# DSH 插件适配器三个根因 bug 修复说明

> 任务来源：`PLUGIN_ADAPTATION_DIAGNOSIS.md`（adb 实测 `8 entries did not activate`）。
>
> **边界遵守**：只改源码 `android/app/src/main/java/ai/deepseek/dsh/android/host/PluginAutoAdapter.kt`
> 与 `_tools/plugin-adapter/*_selftest.js`。**未构建、未安装 APK、未 adb、未改 GitHub**。
> 未触碰模型菜单 / workspace UI / 悬浮窗 / 插件面板开关 / 终端 / Worker TS。
>
> 修复时间：2026-11-29。所有真机结论均为「待主 agent 验证」，本文不声称插件已激活。

---

## 0. 改动清单

| 文件 | 改动 |
|---|---|
| `PluginAutoAdapter.kt:703-713` | `lowerEsm` 的 `export default` 分支：按括号净增量决定是否追加 `;`；同时修复匿名 `function/class` 默认导出会被写成 `exports.default = ;` 的同类缺口 |
| `PluginAutoAdapter.kt` `splitMinifiedEsm` | inline `export default` 拆行时不再给未闭合的开括号追加 `;` |
| `PluginAutoAdapter.kt` `resolveNpmClosure()` / `resolveWorkspaceClosure()`（新增） | npm 与本地两条安装路径都解析 manifest `dependencies`，按包边界补齐兄弟包闭包；补不齐则明确 warning |
| `PluginAutoAdapter.kt` `buildHomePatch()` | 由「只保留 id/name 的正则拍平」改为「按缩进层级过滤、整段 YAML 原文保留」；删除 mcp-client 特例注入 |
| `PluginAutoAdapter.kt` `baseImagePackages()` / `forEachTarName()` / `overlayPackageNames()`（新增） | 从 assets 的 VFS 镜像懒加载包名集合，作为依赖可用性判断的第二个来源 |
| `_tools/plugin-adapter/default_export_fix_selftest.js`（新增） | P0-1 的 `node --check` 级验证 |
| `_tools/plugin-adapter/patch_config_fix_selftest.js`（新增） | P1 patch 保留/降级/跳过验证（含真实 mnemon / ouroboros patch） |
| `_tools/plugin-adapter/universal_pipeline_selftest.js` | 新增 #20 用例，并把已过时的 mcp-client 特例断言改为通用保留断言 |

---

## 1. P0-1：`export default <多行对象>` 被降级成 `exports.default = {;`

### 现象与根因
- adb：`dsh-whale-widget/lib/index.js failed to compile: Unexpected token ';'`；归档 `node --check` 定位 `exports.default = {;`。
- 旧 `lowerEsm` 逐行 `matchEntire`，`export default {` 只拿到 `value="{"`，`def` 分支无条件拼 `exports.default = $value;` → 语法错误。

### 修法
在 `lowerEsm` 的 `def` 分支用已有 `braceDelta(value)` 判断该行是否「打开了尚未闭合的块」：

```kotlin
val opensBlock = braceDelta(value) > 0
val named = Regex("""^(?:async\s+)?(?:function|class)\s+([A-Za-z0-9_$]+)""").find(value)
if (named != null && !opensBlock) {
    out.append("$value\nexports.default = ${named.groupValues[1]};\n")   // 具名声明式导出
} else {
    out.append("exports.default = $value${if (opensBlock) "" else ";"}\n") // 跨行表达式：不追加 `;`
}
```

- 跨行对象/数组/箭头函数/`function`/`class`：`exports.default = {` 后面的原文件行（含闭合 `}`）自然构成完整赋值表达式，**不再由适配器提前插入 `;`**。
- 具名单行 `export default function foo(){}` 保持旧行为；匿名 `function(){}` 改走表达式赋值，避免产生 `exports.default = ;`。
- 单行 `export default answer` / `export default { name, inject, apply }` / `export default require_dist()` **字节完全不变**（现有 6 插件幂等）。
- `splitMinifiedEsm` 的 inline `export default` 渲染同步加了 `braceDelta` 判断，防止更早一步产生 `export default {;`。

### 为什么通用
判断只依赖「该行括号净增量」与「是否具名声明」，无任何插件名/包名判断。`braceDelta` 是已存在的、会跳过字符串与行注释的轻量词法统计，不引入新 AST 依赖。

### 验证
`node default_export_fix_selftest.js`：**6/6 PASS**；产物 `node --check` 全部 exit=0。
覆盖：whale 形态多行对象（含 `/[{}()]/g` 正则与模板串）、跨行数组、跨行箭头函数、既有单行形态不改写、splitMinifiedEsm 不再加游离分号。
`node universal_pipeline_selftest.js`：**17/17 PASS**（新增 #20）。

---

## 2. P0-2：依赖闭包缺失（6 个兄弟包 `package.json is not in the image`）

### 现象与根因
- `adaptSources()` 把所有文件统一写到 `node_modules/<主包>/`；`readWorkspaceFiles()` 又显式跳过任何 `node_modules` 路径段。
- 结果：mnemon 的 19 个 `dsh-mnemon-*` 兄弟包一个都没进 overlay；`cordis.patch.yml` 里却照样插入它们的 entry → `cannot resolve ... package.json is not in the image`。
- 旧代码既不安装也不警告：`checkMetadata()` / `collectCompatWarnings()` 只看原生/Electron 与 `@deepseek-ai/dsh-host-webserver`。

### 修法
新增两条路径共用的闭包解析（同样的 `adaptSources` 改写管线，因此改写能力一致）：

1. **npm 路径** `resolveNpmClosure()`：
   - 读取包 manifest 的 `dependencies`，过滤原生/Electron、Worker 内建、`node:*`、`workspace:`/`file:`/`link:`/`git` spec、以及基线镜像/主包中已有的包。
   - 从同一个 registry 逐包 `fetchMetadata → selectVersion → downloadToFile → extractTarGzStream → adaptSources`，写入同一个 overlay 的 `node_modules/<依赖名>/`。
   - **按深度分层 BFS**：先补齐全部直接兄弟包，再消费传递依赖，避免深层依赖抢光配额导致 bundle 子包缺失。
   - 硬上限：`MAX_CLOSURE_PACKAGES=20`、`MAX_CLOSURE_DEPTH=2`、`MAX_CLOSURE_BYTES=48MB`（保护 256MB 堆与安装耗时）。
2. **本地工作区路径** `resolveWorkspaceClosure()`：在「插件目录旁 / 插件目录内 node_modules / 工作区 node_modules」三处查找同名兄弟包目录，逐个按包边界写入 overlay；不再整包跳过 `node_modules`。
3. **可用性来源** `baseImagePackages()` 从 assets 的 `vfs-image.tar.gz.bin` 懒加载包名集合（实测 451 个包，含 `@deepseek-ai/cosmokit` / `schemastery` / `cordis` 等），避免重复下载宿主已提供的包。
4. **如实降级**：闭包 `resolved` / `missing` 写进安装结果 `adaptation.dependencyClosure`；缺失依赖逐条 warning。同时 `buildHomePatch()` 会跳过引用缺失包的 insert 行（见 §3）。

### 为什么通用
闭包解析完全由 manifest `dependencies` 驱动，深度/体积/包数都是常量上限，没有 `dsh-mnemon` 或语音包的特例。npm 与本地路径共用同一 `adaptSources`，所以改写行为一致。

### 验证
- 静态：真实 mnemon 包 manifest 解析出 19 个 `dsh-mnemon-*` 兄弟依赖，其中基线镜像已含 2 个 `@deepseek-ai/*`；剩余 17 个在 20 包预算内。**未联网实测**（按约束不发网络请求）。
- patch 侧：本地 selftest 验证「可用集合只有 `dsh-mnemon` 时，source/strategy 嵌套 insert 全部被跳过并告警」。
- 真机待验证：重新安装 mnemon 后 `__DSH_BOOT__.entries` 是否出现 8 条 mnemon entry，且不再有 `package.json is not in the image`。

---

## 3. P1：`buildHomePatch()` 丢掉 `group` / 嵌套 `config`

### 现象与根因
- 旧 `flush()` 只留 `id` / `name`，再逐条输出 `- insert: - id/name`；`mnemon-bundle` 的 `group: true` 与整棵 `config:` 被拍平丢弃 → `Group.update` 里 `undefined.map`。
- ouroboros 的 `transport: stdio` / `command: uvx` / `env` 同样被丢，才需要 mcp-client 特例注入死端口 config 来掩盖 `reading 'transport'`。

### 修法
`buildHomePatch()` 改为「按缩进层级过滤 + 整段 YAML 原文保留」：

- `degradeJs()`：对 `key: !!js <expr>` 与 `key: !!js >-` 块标量统一降级为 `key: ''`，并逐条 warning。Worker 不执行任意 JS 配置表达式，因此这是如实降级而非静默丢弃。
- `filterAtIndent()`：在每个 `- id:` 缩进层级过滤入口块，**块内所有原文行（group / config / 注释 / 嵌套子项）原样保留**；只跳过三类行：`disabled: true`、基线已有同名 id、引用包不在可用集合（避免「有 entry 无代码」的空壳）。
- 删除 mcp-client 特例：不再注入 `streamable-http` / `url: http://127.0.0.1:9/mcp`；ouroboros 自己的 config 会被保留（`transport: stdio`，`!!js` env 降级为空串，`failOnStartupError: false` 仍生效），软失败路径仍由插件自身声明。
- 保留原有 YAML plain scalar 自检（`@` / `` ` `` 首字符加引号），防止 boot 503。
- 签名新增 `availablePackages: Set<String>`，由「overlay 实际落地包 ∪ 基线镜像包」构成。

### 为什么通用
过滤规则只看 YAML 结构与包名是否在可用集合，没有任何插件名判断；任意插件的 `group` / `config` / 嵌套子项都会被保留。`!!js` 的安全策略对所有插件一致。

### 验证
`node patch_config_fix_selftest.js`：**4/4 PASS**（直接读真实归档）：
- mnemon：`group: true`、`routingGuidance: true`、`lowScoreThreshold: 0.25` 全保留；`disabled: !!js >-` 降级为 `disabled: ''` 且有 warning；`disabled: true` 的 strategy 行跳过。
- 可用集合仅 `dsh-mnemon` 时，`- id: mnemon-source-runtime` 等嵌套子项被跳过且有明确 warning。
- ouroboros：`transport: stdio` / `command: uvx` 保留，`OUROBOROS_LLM_BACKEND: ''`，**不再出现 `streamable-http` 特例**。
- 全量可用时 9 条 `use: dsh-mnemon-provider-*` 配置保留。

---

## 4. 真机待验证项（主 agent 统一构建/安装后）

1. 重新安装 `dsh-whale-widget`：`node --check` 级别不再出现 `exports.default = {;`；页面 `__DSH_BOOT__.entries` 是否出现 `dsh-whale-widget`。
2. 重新安装 `dsh-mnemon`：`/api/plugin-overlays` 的 `adaptation.dependencyClosure.resolved` 是否包含 `dsh-mnemon-source-*` / `dsh-mnemon-strategy-*`；`missing` 是否为空；logcat 是否仍有 8 条 `did not activate` / `package.json is not in the image`。
3. `home/cordis.patch.yml` 是否包含 `group: true` 与 `mnemon.config.*`；`Group.update reading 'map'` 是否消失。
4. ouroboros 重新安装后是否不再 `reading 'transport'`，且 boot 不 503（`!!js` 降级后 config 仍能被 schema 接受）。
5. 工作区本地安装：把 `voice-input-bundle` 与其 4 个 `workspace:*` 兄弟包放在同级目录，检查是否全部进入 overlay（注意 §5 的 SenseVoice 平台限制）。
6. 回归：cost-meter / billion-context / web-ui / ouroboros / pet / surfcore 六插件的安装结果与改写计数不应退化。

---

## 5. 限制与已知风险（如实）

1. **未编译验证**：按约束没有构建，Kotlin 改动只经过括号平衡静态检查（0 偏差）与 JS 镜像 selftest；主 agent 构建时若发现 Kotlin 语法/API 问题请直接修。
2. **`!!js` 一律降级为空串**：这是安全策略，不等价于原表达式。ouroboros 的凭证 env 会变成空串，需要用户自己在 profile 里覆盖；mnemon 的 `disabled` 继承表达式会失效（`disabled: ''` 为假）。
3. **依赖闭包预算**：20 包 / 2 层 / 48MB。超出部分进 `missing` 并告警，对应 insert 行被跳过；不会伪造 stub 包。**闭包只是把包放进 overlay，不代表插件在 Android 上一定能跑通**（原生 addon、子进程、外部服务仍不可用）。
4. **语音识别仍属平台限制**：`speech-to-text-sensevoice` 依赖 `sherpa-onnx-node` 原生 addon + 子进程 + GB 级模型，上游自身在 Worker 运行时走 `DEVICE_REMOTE_API_REQUIRED` 降级；本修复只解决「包不在镜像里 / config 被丢」，不试图让本地 SenseVoice 在 WebView Worker 中运行。
5. **whale-widget 归档的其它损伤**：从设备取回的 `_diag_whale_x/.../lib/index.js` 即使把 `exports.default = {;` 修好，整文件 `node --check` 仍报 `Unexpected end of input`——`adaptRequestBody` 把 `function readBody(req){...}` 插在原对象闭合之前，疑似另一个改写器缺口（不在本次三个根因范围内）。因此本次 selftest 对该文件只做「坏行消失」的针对性断言，不对整文件语法背书。若真机仍失败，请优先查 `adaptRequestBody` 的对象闭合处理。
6. **本地 `node_modules` 边界**：`resolveWorkspaceClosure()` 按 manifest 依赖名在三处候选目录中查找兄弟包；不递归扫描任意深层嵌套的 `node_modules`（避免把整个依赖树拖进 256MB 堆）。未识别的包会在 `warnings` 中列出。
7. **patch YAML 解析**：本地没有可用的 YAML parser，未做 `yaml.parse` 级验证；`group` / `config` 是否会被 Cordis schema 正确接受需真机确认。原有的 plain scalar 自检保留，可在一定程度上防止 boot 503。
8. **面板开关语义未改**（M5）：`setUiState()` / `setEnabled()` 仍只改 UI 快照，不会真的停 VFS fiber；这是另一个任务范围，本次未触碰。
