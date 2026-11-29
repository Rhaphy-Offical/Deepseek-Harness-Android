# PERF P3 — 启动期约 1000 次 session `.tmp` 读取：定位与处置

- 日期：2026-11-29
- 范围：基于 `PERFORMANCE_AUDIT.md` ROI ② 的定向排查 + 安全的 TS 侧修复。
- 边界遵守：**未改** `MainActivity.kt` / `LocalDshHost.kt` / `ModelPickerStyleScript.kt`、插件、悬浮窗、workspace；**未构建、未安装 APK、未 adb、未改 GitHub**。只改了 `experimental/webworker-runtime` 的源码与测试 TS。

---

## 1. 结论摘要

已定位读取者：**页面侧 pre-boot 的持久化 VFS 恢复** `fetchPersistedVfsSource`，不是 Worker 通过 RPC 读取，也不是某个 session 插件。

风暴根因是一个跨进程的副作用闭环：

1. Worker 内 `storage-json` 的原子写留下 `.tmp` 暂存文件；
2. VFS 镜像把这些 `.tmp` 同步到宿主；
3. 宿主 `serveVfsSave` **拒绝删除** `session_projcache/` 下的任何文件，`.tmp` 永久滞留并不断累积；
4. 每次启动 `serveVfsManifest` 把所有滞留文件列进目录，`fetchPersistedVfsSource` 以并发 4 逐个 GET，约 1000 次请求 / 5 秒；
5. 存储域只打开 `*.json`，这些 `.tmp` **从来不是有效数据**，读取后也只是被塞进 overlay 当垃圾。

因此可以在 TS 侧安全地把它们过滤掉，不影响任何 session 语义。已实施两处局部改动 + 两个回归测试。**真正的"批量读"端点需要改 Kotlin 宿主，越界，未做**；报告第 4 节给出方案。

---

## 2. 读取者调用链（文件:行号）

仓库根：`D:\dsh plus\deepseek-harness-master\deepseek-harness-master`

| 步骤 | 位置 | 行为 |
|---|---|---|
| 1 | `apps/web/src/preview.ts:34` | `const source = await chooseWorkerHostSource({ image })`，在 `new DshWorker` 与 `connectWorkerHost` **之前** await，处于 boot gate 内。 |
| 2 | `packages/experimental/webworker-runtime/src/client/index.ts:263-284` | `chooseWorkerHostSource` 先调 `fetchPersistedVfsSource()`（ `:270`），成功则直接返回恢复的 overlay，不再走 fixture 选择页。 |
| 3 | `client/index.ts:134-210` | `fetchPersistedVfsSource`：先 `GET /api/vfs/manifest`（`:140`），再对目录中每个条目构造一个 `GET /api/vfs/file?path=...`（`:160-162`）。 |
| 4 | `client/index.ts:95-103` | `fetchPersistedFile`：**一次 HTTP 只取一个文件**。 |
| 5 | `client/index.ts:82`、`:168-180` | `MAX_CONCURRENT_PERSISTED_FETCHES = 4`，有限并发调度；约 1000 个文件 × 单个 10–23 ms ⇒ 约 5 秒、峰值约 210–218 次/秒。与 logcat 计数吻合。 |
| 6 | `client/index.ts:200-208` | 把读回的所有文件 `packTar` + gzip 成一个 blob overlay，交给 Worker 挂载。 |
| 7 | `android/app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt:1028-1045` | `serveVfsManifest`：`walkTopDown()` 枚举 overlay 根下**所有**文件，每条含 `path`/`size`/`mtimeMs`，约 146 KB。 |
| 8 | `LocalDshHost.kt:1047-1064` | `serveVfsFile`：一次请求读一个文件并返回字节。 |

**为什么逐个读而不是批量**：宿主只提供单文件读端点 `/api/vfs/file`；页面客户端的实现也是"manifest 列目录 → 逐文件 GET → 本地打包 tar"。没有批量读协议可用。

### 暂存文件是怎么累积出来的（根因链）

| 位置 | 行为 |
|---|---|
| `packages/storage/storage-json/src/atomic.ts:24-39` | `writeAtomic` 先写 `.${randomUUID()}.tmp`，`rename` 到 `<id>.json`。 |
| `packages/experimental/webworker-runtime/src/storage/memory.ts:999-1006` | `rename` 发布 `remove(<uuid>.tmp)` + `write(<id>.json)` 两个 mutation。 |
| `packages/experimental/webworker-runtime/src/storage/http-vfs-sink.ts:81-169` | 写后镜像把这两个 mutation 都 POST 到 `/api/vfs/save`。 |
| `LocalDshHost.kt:972-980` | `serveVfsSave` **对 `home/storages/session_projcache/` 及 `session_projcache.json` 的 `remove` 一律跳过**（防止侧栏会话元数据丢失，语义本身合理）。于是 `.tmp` 的删除请求被吞掉，文件滞留。 |
| `packages/storage/storage-json/src/per-record-unit.ts:165-168` | 域打开时只接受 `*.json`；`.tmp` 从不被当作记录读取。 |

多轮 turn/checkpoint 后目录里堆积约 1000 个 `.tmp` → 启动风暴。

---

## 3. 为什么这是最大单一贡献项

`PERFORMANCE_AUDIT.md` 时间线：manifest 在 14:37:25.845（511 ms），紧接 14:37:27.319–32.410 的 1079 次 `/api/vfs/file`，再接 14:37:33.866 的 base image。这个顺序与 `fetchPersistedVfsSource` 的"manifest → 逐文件 GET → 打包 overlay → Worker boot 拉镜像"完全一致，且发生在页面 CDP 资源清单之外（请求由页面发往宿主 HTTP 通道，Worker 未 attach CDP），所以只能靠 logcat 看到。

---

## 4. 批量化 / 缓存方案评估

| 方案 | 可行性 | 结论 |
|---|---|---|
| 已有批量 RPC（`vfs/readMany` 等） | **不存在**。宿主只有 `/api/vfs/manifest`（列目录）、`/api/vfs/file`（单文件）、`/api/vfs/save`（批量**写**）。`session.list` / `session.history` 是 Worker 内部 RPC，读的是 Worker VFS，不能替代宿主文件读取。 | 无现成入口。 |
| 新增批量读端点 | 例如在 `LocalDshHost.kt` 增加 `POST /api/vfs/read-batch`（路径数组 → 打包 tar/base64 一次返回），或让 `serveVfsManifest` 对小文件内联 `data`。**必须改 Kotlin 宿主，属于文件边界外**。 | **未实施**，见下方建议。 |
| Worker 侧合并 | 风暴发生在 `connectWorkerHost` **之前**的页面 pre-boot 阶段，Worker 尚未创建，无法在 Worker 侧合并。 | 不可行。 |
| 延迟到真正需要（lazy） | 恢复处于 `__DSH_BOOT_READY__` gate（`client/index.ts:234-253`）内，是 Worker boot 的前置条件；延迟会破坏 boot 协议或让首屏更慢。 | 不做。 |
| 页面侧缓存恢复结果 | 页面每次启动重新执行，blob URL 不跨进程存活；进程内缓存需要 ServiceWorker/IndexedDB，引入陈旧数据与失效复杂度。 | 不做。 |
| **过滤无效 `.tmp`（本次实施）** | `.tmp` 是原子写暂存，存储域只认 `*.json`；过滤不改变任何有效数据。 | **已实施**。 |
| **停止镜像 `.tmp`（本次实施）** | 只跳过 `home/storages/session_projcache/**.tmp` 的 mutation；`rename` 的 `write(<id>.json)` 仍正常镜像。 | **已实施**。 |

### 推荐的后续"真批量"改法（越界，留给宿主线程）

在 `LocalDshHost.kt` 增加一次请求返回多个文件的只读端点，页面侧在 `fetchPersistedVfsSource` 里改调该端点即可，语义不变：

- `POST /api/vfs/read-batch`，body 为 `{ paths: string[] }`，复用 `validatedVfsPath` + `safeVfsFile`（含 `rootCanonical` 复用，`:932-941`）做安全校验，返回 `{ files: [{ path, encoding: 'base64', data }] }` 或直接返回 gzip tar 字节。
- 或在 `serveVfsManifest`（`:1028-1045`）对每个小于阈值的文件附带 `data`，页面一次请求即可拿到全部内容，彻底去掉 N 次 GET。
- 同时在 `serveVfsManifest` 里跳过 `session_projcache/**/*.tmp`，让宿主不再枚举垃圾（146 KB manifest / 511 ms 也能一并压缩）。
- 若允许改删除策略：在 `serveVfsSave`（`:972-980`）的 remove 拒绝列表里放行 `path.endsWith('.tmp')` 的子项，可清掉历史遗留文件；需保留对 `<id>.json` / `workspace.json` / `session_projcache.json` 的保护。

---

## 5. 已实施改动

| 文件 | 改动 |
|---|---|
| `packages/experimental/webworker-runtime/src/client/index.ts` | 新增 `isProjectionCacheStaging`（`:114-123`）；在目录消费循环 `:160` 跳过 `home/storages/session_projcache/` 下以 `.tmp` 结尾的条目，因此不会为其发起 HTTP GET，也不会进 overlay/tar。 |
| `packages/experimental/webworker-runtime/src/storage/http-vfs-sink.ts` | 在 `relative()`（`:95-110`）增加窄范围过滤：`home/storages/session_projcache/**.tmp` 的 write/remove 不再镜像到宿主，从源头阻止新的滞留；`<id>.json`、旧版单文件 `session_projcache.json` 仍正常镜像。 |
| `tests/client/persisted-vfs-source.spec.ts` | 新增用例：manifest 同时含 `.tmp` 与 `.json` 时，只请求/打包 `.json`。 |
| `tests/storage/http-vfs-sink.spec.ts` | 新增用例：`.tmp` 的 write/remove 不出现在 POST 批次里，`.json` 与旧版单文件仍出现。 |

**没有改** session 格式、持久化布局、Kotlin 宿主、插件或 UI。

---

## 6. 风险与回滚

- **语义风险：低。** `.tmp` 不是有效 cache 记录（`per-record-unit.ts:165-168` 只读 `*.json`）；原子写最终仍以 `rename` 的 `write(<id>.json)` 落盘，镜像只丢掉中间态。cache 本身是 fold shortcut 而非 authority（`session-projection-cache/src/index.ts:10-14`），即使个别记录缺失也只会触发日志重放。
- **残余 `.tmp` 不会自动消失**：宿主的 remove 保护仍在（越界未改），历史滞留文件继续出现在 manifest 里；但页面不再逐个 GET，启动风暴已被切断。manifest 体积/耗时本身未变（见待验证）。
- **范围控制**：过滤条件限定到 `home/storages/session_projcache/`，不会误伤 workspace 里用户自己命名的 `.tmp` 文件，也不会误伤旧版 `home/storages/session_projcache.json`。
- **回滚**：还原上述 4 个 TS 文件即可（`index.ts` 删除 helper + 跳过判断，`http-vfs-sink.ts` 删除 `relative()` 里的 4 行过滤，两个 spec 删除新增用例）。无状态迁移、无数据格式变化。
- **未验证项**：遵照边界未执行 `pnpm` typecheck / test / build，也未安装 APK；改动仅经静态审阅，需由主线构建与真机验证。

---

## 7. 真机待验证项

1. **冷启动 logcat 计数**：同一设备、同一会话集，`14:37:27–32` 对应窗口的 `GET /api/vfs/file` 应从约 1079 次降到**有效 `.json` 记录数**（预期数十级，具体取决于现存会话数）。`/api/vfs/manifest` 仍会被请求一次，约 146 KB / ~511 ms（本次未优化，见第 4 节）。
2. **会话语义回归**：侧栏会话列表、标题、`session.list` / `session.history`、冷会话恢复、fork/迁移后的会话是否都正常；确认 cache 的 `.json` 确实随 overlay 挂载（可查 Worker VFS 目录）。
3. **新滞留检查**：连续跑若干次 turn/end 后检查宿主 `preview-vfs-overlay/home/storages/session_projcache/sessions/`，确认不再新增 `.tmp`；历史 `.tmp` 是否仍在（预期仍在，需 Kotlin 侧清理）。
4. **首屏时间 A/B**：用受控 force-stop 冷启动对比"用户可用"时刻；本次只有自然重启的观察值，不能替代 A/B。
5. **Worker 侧成本转移**：`.tmp` 不再进 overlay 后 tar 体积略降；确认 gzip 解压和域打开时间没有异常变化。
6. **其他路径**：确认 workspace 中同名 `.tmp` 用户文件仍被正常恢复和镜像（过滤条件有目录前缀保护，但需真机确认）。
