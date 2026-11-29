# INDEX_SOURCE_DIAGNOSIS — “插件-索引源：当前环境无法保存索引源”只读排查

> 范围：只读。未改源码、未构建、未安装、未用 adb 改状态。设备 `20042969` 在线（仅 `adb devices -l` / `logcat -d` 只读）。
> 时间盒内交付；未做真机 UI 复现（CDP `127.0.0.1:9222` 未开放）。

## 1. 结论

**这不是保存 API 故障，也不是审批/门禁、workspace/SAF 路径或 provider 缺失问题；是 Android Worker 上有意的诚实降级。**

用户点击**插件 → 发现 → 管理索引源…/添加索引源 → 添加或移除**时，Client 调用 Remote `pluginMarket/setIndexes`；Android WebView Worker 中的 `WorkerMarketIndex.setIndexes()` **无条件抛出** `plugin-market/settings-unavailable`，原因是设备端插件市场目录固定为已安装 overlay（`/api/plugin-overlays`），没有 profile 目录 / Settings 条目可持久化索引源。Client 把该错误码映射为 `sourceUnavailable`，中文文案即“当前环境无法保存索引源”。

分类：**安卓不适用、需诚实降级**（当前代码已如此实现）。若要求设备端真的能保存索引源，则属于**新功能开发**，不是修 bug。

## 2. 报错文案与触发路径

上游根目录：`D:\dsh plus\deepseek-harness-master\deepseek-harness-master`。

| 环节 | 证据 |
|---|---|
| 中文文案 | `packages/client/ui-plugin-market/src/client/locales.ts:34` → `sourceUnavailable: '当前环境无法保存索引源'`；英文同键 `:136` 为 `Index sources cannot be saved here.` |
| UI 映射 | `packages/client/ui-plugin-market/src/client/DiscoverSection.tsx:56-63`：`case 'unavailable': return t('sourceUnavailable')`；`:371` 在索引源对话框内以 `role="alert"` 显示 |
| 保存调用 | `packages/client/ui-plugin-market/src/client/market-store.ts:416-443`：`addSource()` / `removeSource()`(`:231`) → `saveSources()` → `await this.ctx.remote.pluginMarket.setIndexes(urls)` |
| 错误码映射 | `market-store.ts:150-156`：`failure.code === 'plugin-market/settings-unavailable'` → `{ kind: 'unavailable' }` |
| RPC 形态 | Typert Remote 方法 `pluginMarket/setIndexes`，生成客户端见 `packages/boot/plugin-market/lib/typert.remote-client.js:362`；Host 服务方法 `packages/boot/plugin-market/src/index.ts:215-230` |

> 用户原文前缀“插件-索引源：”在仓库中未找到逐字字符串，推测是外层提示/用户描述；后缀与 locale 完全一致，不影响定位。

## 3. 根因证据

### 3.1 设备分支直接拒绝保存

- `packages/boot/plugin-market/src/worker-market.ts:164-174`：
  `setIndexes(_urls)` 直接 `throw new RemoteError('plugin-market/settings-unavailable', 'The device market reads installed overlays; index sources cannot be configured on the device', {})`。
- `worker-market.ts:30`：`users cannot add profile index URLs on the device`；`:23` 固定唯一索引 `device://plugin-overlays`。
- `packages/boot/plugin-market/src/index.ts:139-149`：构造时 `isWorkerMarket()` 为真则 `entryId = undefined`、创建 `WorkerMarketIndex`；`:217` 的 `setIndexes` 首先 `if (this.worker !== undefined) return this.worker.setIndexes(urls)`，**在桌面 `settings.update` 路径（`:226-230`）之前返回**。
- 设计记录：`android/_tools/COMPAT_MARKET_LIVESHARE.md:24` 明确“`setIndexes` 报 `plugin-market/settings-unavailable`，不伪造已保存的 profile 索引”；`:87` 明确“Worker 不能 `setIndexes`，无法浏览远程 profile 索引”。

### 3.2 APK/VFS 里确实是这套代码

- `android/build-dsha.ps1:26-41` 把 `apps/web/dist/preview`（含 `vfs-image.tar.gz` → `vfs-image.tar.gz.bin`）拷入 APK assets。
- `android/app/src/main/assets/preview-app/preview/vfs-image.tar.gz.bin`（2026-11-29 18:51，14.3 MB）只读解包核对：
  - 含 `node_modules/@deepseek-ai/dsh-plugin-market/lib/index.js`，其中有 `device://plugin-overlays` 和 `plugin-market/settings-unavailable` / `The device market reads installed overlays; index sources cannot be configured on the device`；
  - 含 `node_modules/@deepseek-ai/dsh-client-ui-plugin-market/lib/client.js`，其中有 `sourceUnavailable:\`当前环境无法保存索引源\``；
  - `node_modules/@deepseek-ai/dsh-experimental-plugin-market-bundle/cordis.patch.yml` 中 `plugin-market` 行的禁用条件为 `!ctx.get('profileContext') && process.title !== 'dsh-webworker'`，即 Worker 下**启用**，`ui-plugin-market` 同批插入。因此该 UI 在设备上可见且会走到上述拒绝分支。
- 设备端数据源：`android/app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt:1308` 提供 `GET /api/plugin-overlays`（返回 overlay URL 数组），overlay 注册表在 `PluginOverlayStore.kt:44` / `PluginPatchGuard.kt:19` 的 `files/plugin-overlays`。

### 3.3 排除项

- **不是审批门禁 / dev.fs 写入失败**：`setIndexes` 的设备实现只有 `throw`，没有任何 RPC 或 `dev.fs.write`；`device.fs.write` 只出现在安装路径 `worker-market.ts:200-226`（源码 URL → 工作区 → `plugin.install.local`），与索引源保存无关。
- **不是 workspace 未选 / SAF 越界**：保存路径不访问工作区或 SAF。`android/_tools/EXPERIMENTAL_COMPAT_MISC.md:49` 和 `COMPAT_MARKET_LIVESHARE.md:87` 说明缺口是 profile 目录、Host Git、pnpm/HMR，而非工作区权限。
- **不是 provider 缺失**：`pluginMarket` 服务已注册（`plugin-market-bundle/cordis.patch.yml:15-16` + VFS 产物），Remote 调用能到达服务并被明确拒绝；若服务缺失应表现为 method-unavailable/绑定错误，而非本错误码。
- **不是桌面式 Settings 问题**：桌面路径 `index.ts:226-230` 需要 `settings` 服务与 `entryId`（profile entry），二者在 Worker 构造中被刻意置空（`:143-145`）。
- **`index_search` / WorkspaceIndex 是另一回事**：`android/app/src/main/java/ai/deepseek/dsh/android/host/WorkspaceIndex.kt:16-24` 是对 SAF 工作区文本的有界文件索引（`.dsh-vcs/index/index.json`），与插件市场索引源无关；`DeviceTypertBridge.kt:122` 同属工作区能力。
- **Kotlin `plugin_market` 工具是另一条路径**：`host/PluginManager.kt:295` 返回 `MARKET_UNAVAILABLE`（`:327-329`），与 Web Worker 的 `pluginMarket` Remote 并存；它不是本 UI 文案来源，但口径一致（设备端无市场索引持久化/远程安装能力）。

### 3.4 真机只读探测

- `adb -s 20042969 devices` 状态 `device`，设备在线。
- `adb -s 20042969 logcat -d -t 8000 | Select-String 'settings-unavailable|索引源|plugin-market'` 无输出：失败发生在 UI/JS 层，Kotlin logcat 本就不记录该错误。
- CDP `http://127.0.0.1:9222/json/list` 连接被拒（无端口转发），未建立 CDP 会话；未做 UI 点击复现，也未执行任何会改变设备状态的命令。

## 4. 修复建议（按分类）

### A. 可修 bug：无（保存失败本身是设计行为）

不建议把设备端改回“假装保存成功”——那是 `COMPAT_MARKET_LIVESHARE.md` 明确要避免的欺骗行为。

可视为**UX 缺陷**并修：设备在 `setIndexes` 必然失败时仍展示可点击的“添加索引源/移除”。建议：

1. 在 `packages/client/ui-plugin-market/src/client/market-store.ts` 增加只读的设备目录标记（例如由 Host 在 `listIndexes` 结果里给出显式 capability，或从 `indexes` 中识别 `device://plugin-overlays`，避免硬编码字符串散落）。
2. `DiscoverSection.tsx` 的 SourcesDialog（`:322-371`）与工具栏（`:526`、`:642`）在设备目录模式下隐藏/禁用“添加”“移除”，改为说明：“设备端插件目录由已安装 overlay 决定，不能添加索引源；请用本地插件安装”。
3. `packages/client/ui-plugin-market/src/client/locales.ts` 增加对应 zh/en 文案；按 `packages/client/AGENTS.md` 跑 `pnpm run test:gui`，再走 `build-dsha.ps1` 重打包，否则设备仍加载旧 VFS。
4. 备选（产品层面）：若不想展示发现页，可恢复 `EXPERIMENTAL_COMPAT_MISC.md:83-92` 的做法——在 Worker 下禁用 `plugin-market` 与 `ui-plugin-market` 两行；代价是失去“查看已装 overlay/本地安装入口”。

### B. 需要 workspace/权限配置：不适用

选择/授权工作区或 SAF 目录不能解决此错误：保存动作不写工作区，也不调用 `settings.update`。无需调整权限或审批策略。

### C. 安卓不适用、诚实降级：当前已实现

- 保留 `WorkerMarketIndex.setIndexes` 的显式拒绝；把用户引导到可用替代：`plugin_install_local({path:"/dsh/workspace/plugins/<name>"})` / 插件面板的本地安装，装完重载页面激活（`EXPERIMENTAL_COMPAT_MISC.md:91-92`、`COMPAT_MARKET_LIVESHARE.md:85`）。
- 建议把 UI 文案从通用的“当前环境无法保存索引源”换成设备专属说明（见 A），这是最低成本的诚实降级改进。

### D. 若要求设备端真正保存索引源（新功能，非 quick fix）

需要同时补齐：

- 设备侧“settings/profile”持久化通道（app 私有存储或 SAF 工作区内受控文件），并让 `PluginMarket` Worker 分支拿到 `entryId`/等价写入口；改 `worker-market.ts:164-174`、`index.ts:139-149,215-230`。
- 受控的远程索引读取：经同源 WebFetch 取 JSON 并复用 `normalizeIndexUrl`/索引校验；Git 源依赖 Host Git/SSH，**设备端无法支持，必须继续拒绝**。
- 信任与安全：索引源会引入代码来源，需保留用户确认/白名单语义，不能只把 URL 写进文件。
- 同步更新 `packages/boot/plugin-market/README.zh.md:53`、`packages/client/ui-plugin-market/README.zh.md:29`、`COMPAT_MARKET_LIVESHARE.md:87`，以及 `tests/worker-market.spec.ts:66`、`tests/market.spec.ts:452-454` 的断言。

## 5. 限制

- 全程只读：未改源码、未构建、未安装、未用 adb 改状态；仅创建本报告。
- 未做 CDP 实时 DOM/RPC 抓取（9222 不可达），结论来自源码 + 已刷入 APK 的 VFS 构建产物 + 设计文档；设备在线且 logcat 无相关异常。
- 用户前缀“插件-索引源：”未逐字命中；文案主体与 `sourceUnavailable` 完全一致。
- 时间盒内未评估其它 overlay 插件是否自定义了同名提示；若用户复现路径不是“插件 → 发现 → 索引源对话框”，需补一段 CDP 截图/DOM 证据再复核。
