# Web Worker 运行时性能优化报告

- 范围：`packages/experimental/webworker-runtime/src/` 全目录 + 该包配置（本次未改配置）。
- 硬约束：启动协议、boot gate、transport/unary/stream 路由、VFS 读写语义、fixture/持久化恢复、模块加载顺序、错误码与消息、工具执行结果一律不变；`fetchPersistedVfsSource` 的坏文件/超限文件跳过容错、`chooseWorkerHostSource` 的读回顺序、boot gate 位置均保持原样。
- 日期：2026-11-27

## 1. 取证：先定位真实热点

按“先 grep/read 找热点，再改最小几处”执行。逐项结论：

| 位置 | 取证结论 | 是否改 |
| --- | --- | --- |
| `src/client/index.ts:115-137` `fetchPersistedVfsSource` | **真实热点**：逐文件 `await fetch(target)`，N 个持久化文件串行，启动恢复耗时 ≈ Σ 单文件 RTT。 | **改**（并行化） |
| `src/worker-host.ts:127-133, 326-327` | **真实热点**：每个 overlay 被 `parseTar` 两次——`overlays.map(homePatchOf)` 一次，`for (overlay) loadVfsOverlay(overlay, ...)` 内又一次。overlay 可达 64 MB、上百条目，重复构建完整条目数组。 | **改**（一次解析，两个消费方共享） |
| `src/storage/memory.ts:248-260` `publish` | **真实热点（分配）**：每次 mutation 都新建 observers 数组 + sink 闭包；append 型会话日志在 250 ms 窗口内可产生上千次。无序列化，但分配重复。 | **改**（闭包建一次、按快照语义迭代） |
| `src/storage/http-vfs-sink.ts:105-139, 142-167` | `record` 已按 overlay 相对路径用 `Map` 合并同文件 pending；`flush` 只对最新值做一次 `base64` 与一次 `JSON.stringify`。**未发现**重复字符串化、无界历史或重复路径解析。 | 不改 |
| `src/storage/memory.ts:1177-1208` `seed`/`seedDirectory` | `seed` 末尾触碰父目录，`seedDirectory` 仅在新建目录时触碰祖辈目录，二者路径不同，**不是**重复触碰；`key()` 已有快速路径（注释明确），不重复 `normalize(resolve())`。 | 不改 |
| `src/node/builtins.ts:192-215` `createNodeBuiltins` | 生产只在 `worker.ts:69` 调用一次；`commonJsFactory` 已记忆化 `asCommonJs`，不会每次 `require` 重建。测试中多次调用不影响运行时。 | 不改 |
| `src/module-system/module-loader.ts:139-167, 196-211` | 静态表 `Map`、前缀数组、条件集在构造器建一次；`manifests`/`modules` 均有缓存。 | 不改 |
| `src/client/source-chooser.ts` DOM 构建 | 只在用户选择阶段执行一次，静态样式与 `innerHTML` 拼装不是启动热路径。 | 不改 |
| `src/client/client.ts` tunnel 消息解析 | `receive` 为事件驱动 `switch`，无重复解析帧；`Object.fromEntries(new Headers(...))` 是必要的规范化。 | 不改 |
| `src/node/builtin_modules/**` | 未发现启动期重复初始化；shim 的自启动成本由各 shim 在首次需要时承担（设计如此）。 | 不改 |

## 2. 改动与等价性

### 改动 1：`src/client/index.ts` — 持久化文件并行读取（有界窗口）

- 将“逐文件串行 fetch”改为“目录序收集请求 + 最多 4 并发的有界流水线 + 目录序消费结果”。
- 新增 `fetchPersistedFile(target)`：把 `fetch`、`!ok` 静默跳过、`arrayBuffer()` 解码异常统一收敛为 `bytes | missing | error` 三类结果，函数自身不抛。
- `launch()` 按目录序发起 fetch，仅当 `active < 4` 时发起；每次消费一个结果后补位，故同时最多 4 个请求、4 个响应体在内存。
- 消费循环严格按目录序执行，且顺序保持原语义：
  1. `name in files` → 跳过（重复路径仅首次成功入档）；
  2. `error` → `console.debug('webworker client: skipped unreadable persisted file', name, error)` 后跳过；
  3. `missing`（HTTP 非 2xx）→ 静默跳过；
  4. `bytes.length > 16 MB` 或累计 `> 64 MB` → 跳过，**不**加入 `files`、`total`；
  5. 否则按目录序写入 `files[name]`，`total` 累加。
- `packTar(files)` 仍按对象插入序输出，所以 overlay 内条目名与字节顺序不变；`chooseWorkerHostSource` 仍先 `await fetchPersistedVfsSource()`，命中即返回，不渲染 chooser；boot gate 仍在 `holdWorkerHostBoot()` 原位置。

**等价性**：结果 overlay 的字节内容、tar 条目顺序、单文件/总量限额判定、坏文件跳过与 debug 日志文本和相对顺序均与串行版一致。请求发起顺序仍为 catalog 顺序（第一个请求仍是 manifest）。唯一可观察差异是网络层：目录序中排在后面、但前面条目已被成功接收的**重复路径**会多发一次 HTTP 请求；该请求的结果不会改变 `files`（被 `name in files` 挡住），也不产生日志。这属于任务允许的“可并行”范围，且换取的是 N 个 RTT → ⌈N/4⌉ 个 RTT 的启动收益。URL 构造仍在 `try` 外，失败仍由外层 `catch` 统一返回 `undefined`。

### 改动 2：`src/worker-host.ts` + `src/storage/memory.ts` — overlay tar 只解析一次

- `memory.ts` 从 `loadVfsOverlay(image, root, vfs)` 中抽出 `applyVfsOverlayEntries(entries, root, vfs)`，原函数变为 `applyVfsOverlayEntries(parseTar(image), root, vfs)` 的薄包装；公开 API `loadVfsOverlay` 签名与行为不变。
- `worker-host.ts` 改为 `const parsedOverlays = overlays.map(overlay => parseTar(overlay))`，再用同一份条目数组分别做 `homePatchOf(parsedOverlays[i])` 与 `applyVfsOverlayEntries(parsedOverlays[i], root, mounted)`。
- 两阶段顺序保持：先解析并收集全部 overlay 的 home patch，再按序挂载全部 overlay，最后 `mergeHomePatches` 并 `seed(patchPath, ...)`；`IMAGE_EMPTY_DIRECTORIES` 补种、`setActiveVfs`、模块加载器构造位置均未动。

**等价性**：`parseTar` 是纯函数，输入字节不变（overlay 字节在 `readImage` 后不再变更），故解析结果逐字段一致；`applyVfsOverlayEntries` 的循环体与原 `loadVfsOverlay` 逐字相同（路径校验、`IMAGE_OVERLAY_DIRECTORIES` 白名单、目录/文件冲突错误文案、`vfs.seed` 的 mode 传递均不变）。`entry.bytes` 仍是同一 overlay buffer 的 subarray 视图，`seed` 持有的字节身份不变。错误时机仍在“全部 overlay 完成解析”之后再进入挂载阶段，与原先 `homePatchOf` 先解析全部的顺序一致。新增导出未加入 `index.ts`，包公开导出面不变。

### 改动 3：`src/storage/memory.ts` — `publish` 去除每次 mutation 的闭包/数组分配

- `sinkObserver` 在构造器建一次；`publish` 改为先 `notify(sinkObserver, mutation)`，再对 `mutationListeners` 的**快照**逐个 `notify`。
- `notify` 与原循环体同为 `try/catch + console.error('webworker vfs: mutation observer failed', error)`。
- 无 listener 时不分配数组。

**等价性**：观察者调用顺序仍是 sink 先、listener 按订阅序；每个观察者独立 `try/catch`，单个观察者失败不影响其他观察者、不回滚写入；快照迭代保留了“listener 在投递过程中订阅/退订另一 listener 不影响本轮”的原有语义；`this.sink?.record` 与 `this.sink.record` 在 `sinkObserver` 已判非空的前提下等价。

## 3. 验证

在 `D:\dsh plus\deepseek-harness-master\deepseek-harness-master` 执行：

1. `pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit --pretty false`
   → **exit 0**（改动前基线亦为 0）。
2. `pnpm exec vitest run --project thread-safe packages/experimental/webworker-runtime/tests/`
   → **45 个测试文件、720 个用例全部通过**，exit 0。重点覆盖：
   - `tests/client/persisted-vfs-source.spec.ts`（manifest 请求顺序、tar 条目顺序）
   - `tests/storage/http-vfs-sink.spec.ts`、`tests/storage/memory-vfs.spec.ts`、`tests/storage/tar.spec.ts`
   - `tests/node/builtins-table.spec.ts` 及全部 node/shell/transport/polyfill 用例
3. 额外取证脚本（临时文件，未提交仓库）：用错峰延迟（60/10/5/20/40 ms）制造乱序完成，catalog 含非法路径、重复路径、抛异常文件、17 MB 超限文件；断言 HTTP 发起顺序、tar 条目名与内容顺序、debug 日志顺序。
   → `PASS: parallel persisted fetch preserves content, order, dedup, limits, and error handling`。
4. 未运行全仓 `build`/artifacts，未运行 `build-dsha.ps1`，未改 assets，未触碰 device-tools / fs / attachment / web / android 工程 / apps/web/src。

## 4. 未做项与原因

- **`http-vfs-sink.record` 的 `new Uint8Array(mutation.bytes)` 拷贝**：理论上可延后到 `flush` 再拷贝，但 `readFileSync` 会把 `node.bytes` 以视图形式交给消费者；延后拷贝会把消费者原地改写暴露到持久化结果，属于语义变化，不做。现有 `pending` Map 已合并同文件写入。
- **`base64()` 的两段式 `String.fromCharCode` + `btoa`**：是浏览器原生编码路径，每个 batch 每文件只调用一次；无重复调用，改为手工编码不会有收益且增加风险。
- **`memory.ts` `readdirSync` 冷路径的 `[...files.keys(), ...deferred.keys(), ...directories]`**：结果有 `listings` 缓存，仅冷启动/删除后首次触发；改动收益低于风险。
- **`module-loader.probe` 的 `existsSync` + `statSync` 双查**：合并会改变 deferred/lazy archive 的错误码与触发时机（可能提前触发 fetch 或改变 `EISDIR`/`ENOENT` 分支），不做。
- **`createNodeBuiltins` 预构建全局表**：生产只调用一次且已记忆化；改成模块级单例只会引入跨测试共享状态，不做。
- **`client/source-chooser.ts`、`client/client.ts`**：非热路径，且 UI 文案/帧解析属协议面，不做。
- **`apps/web/src`**：本次无需改动，无建议项。
