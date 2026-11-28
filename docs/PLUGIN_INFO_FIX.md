# “无法获取插件信息：web-preview: execa 不可用”修复报告

> 调查 + 实施记录。仅改动 `packages/boot/plugin-manager/src/**`；`plugin-market`、device-tools、attachment-local、Kotlin、`webworker-runtime` 均未改动。未运行 `build:artifacts` / `artifacts/build-dsha.ps1`。

## 1. 根因

Android WebView Worker 里 `process.title === 'dsh-webworker'`。`webworker-runtime` 对 `execa` 的映射是 `notImplementedFail('execa', 'execa')`（`packages/experimental/webworker-runtime/src/node/external_packages/execa.ts:5`），一旦调用就抛 `web-preview: execa.execa is not available in the worker host`。

插件信息读取链路：

```
PluginManager.inspect() → registries() → readProfileRegistry()   → execa('pnpm', ['config','get','registry'])
                        → askRegistries() → viewProfilePackage() → execa('pnpm', ['view', spec, ...fields, '--json'])
```

两处 execa 调用都在 `packages/boot/plugin-manager/src/operations.ts`（原 L649、L680）。Worker 没有 pnpm，也没有可派发子进程的 execa，所以两条路径必然抛错；错误被 UI 包成“无法获取插件信息”。桌面路径本身没有问题。

## 2. 改动

全部在 `packages/boot/plugin-manager/src/operations.ts`；`package.json` 未加依赖（`semver` 已是既有 dependency）。

| 位置 | 改动 |
|---|---|
| 新增模块内 `isWorkerRuntime()` | `typeof process !== 'undefined' && process.title === 'dsh-webworker'`，与该仓库其余包的 Worker 判定一致。 |
| `readProfileRegistry()` | Worker 分支直接 `return null`（交由内置/已配置 registry 列表决定），**不调用 execa、不抛错**。桌面分支逐字保留。 |
| 新增 `viewRegistryOverHttp()` | Worker 分支的 `pnpm view` 等价实现：`GET <registry>/<pkg>`（`null` → `https://registry.npmjs.org/`，scope 的 `/` 编码为 `%2f`；registry 带/不带尾斜杠均可）。解析 packument 的 `dist-tags` / `versions` / `time` 与目标版本 manifest，按 `options.fields` 投影成 pnpm 会打印的 JSON。范围取 `semver.maxSatisfying`，裸名取 `dist-tags.latest`，tag 取对应 dist-tag，精确版本按版本号查表。返回 `PackageViewResult`，沿用既有 `askRegistries()` 的分类/回退逻辑。 |
| `viewProfilePackage()` | Worker 分支委托给 `viewRegistryOverHttp()`；桌面 execa 分支逐字保留。 |
| 公开 JSDoc | 补注 Worker 下 `null` 与 HTTP 查询的语义。 |

失败如实回传，不伪造插件信息：

- HTTP 404 → `ERR_PNPM_FETCH_404`，message 含真实 URL 与 `Not Found - 404` → `inspect` 报 `not-found`。
- 其它非 2xx / fetch 抛错 / 响应体读失败 → `ERR_PNPM_META_FETCH_FAIL` + 原始诊断 → `network`。
- 超时 → `timedOut: true`；调用方取消 → `exitCode: null, timedOut: false`，语义与 pnpm 路径一致。
- 响应非 JSON、非包文档、版本无 manifest → `ERR_PNPM_INVALID_META` → `unknown`。
- 无匹配版本 → `ERR_PNPM_NO_MATCHING_VERSION` → `not-found`。
- packument 超过 8 MiB（按 `content-length` 与实读字节双重限制）→ `ERR_PNPM_FETCH_TOO_LARGE`。

这些 code 只是既有失败分类器识别的标记；message 中是实际 HTTP 状态/URL/异常文本。`PluginSpecInspection` 只有在 HTTP 真的给出带 `dsh.bundle` 的 manifest 时才 `accepted`。

## 3. 验证

在 `D:\dsh plus\deepseek-harness-master\deepseek-harness-master` 下执行（未跑 build/artifacts）：

```
pnpm exec tsc -p packages/boot/plugin-manager/tsconfig.json --noEmit
  → EXIT 0

pnpm exec vitest run \
  packages/boot/plugin-manager/tests/worker-registry.spec.ts \
  packages/boot/plugin-manager/tests/operations.spec.ts \
  packages/boot/plugin-manager/tests/versions.spec.ts \
  packages/boot/plugin-manager/tests/registry.spec.ts
  → Test Files 4 passed; Tests 113 passed

pnpm exec vitest run packages/boot/plugin-manager/tests/manager.spec.ts
  → Test Files 1 failed; 105 passed / 72 failed（均为既存问题，见下）
```

新增 `tests/worker-registry.spec.ts`（14 例）覆盖：

- Worker 下 `readProfileRegistry()` 返回 `null` 且完全不触发 fetch/execa；
- `dsh-demo` / `@team/dsh-demo` 的 URL 编码、npm 默认 registry、用户指定 registry（含无尾斜杠）与 `registry: null`；
- `dist-tags.latest`、`^1`、精确版本、`next`/`latest` tag、无匹配版本；
- `versions/time/dist-tags` 输出直接喂给 `newerVersions()`、单版本输出喂给 `versionFacts()` 得到与 pnpm 路径一致的结构；
- 404 / 500 / 网络异常 / 超时 / 取消 / 响应体读失败 / 非 JSON / 非对象 / 无 versions / 无 manifest / 超大文档 / 非法 spec；
- **End-to-end**：构造真实 `PluginManager` 并调用 `inspect('dsh-demo')`，Worker 下经 mocked fetch 得到 `accepted`（name/version/description/bundle/registry 完整），证明原报错路径被打通。

桌面回归：`operations.spec.ts` 的 execa 断言、`manager.spec.ts` 的 inspect/registry 相关用例（如 `reads what a spec names before installing it`、registry 回退/超时用例）均原样通过。

### 关于 manager.spec.ts 的 72 个失败

这些失败集中在 `setBundleEnabled` / `removeBundle` / `updateBundle` 的激活阶段，报错为 `Cannot read properties of undefined (reading 'ACTIVE')`（`vendor/loader/src/config/entry.ts:161`）以及真实 Git/pnpm 子进程用例超时，与 registry/execa 切换无关。已做对照验证：**临时移除本次全部改动后**，`allows supported bundle activation and permits deselecting an unsupported saved bundle` 仍以同样断言失败；随后已恢复改动。因此判定为该 Windows 环境下的既存失败，不是本次改动引入。

## 4. 限制

- 依赖 Worker 的全局 `fetch` 能到达目标 registry；本实现没有接入 `ctx.web.fetch` / `/api/webfetch` 代理，也不读取 pnpm 的 `.npmrc` token、代理或自定义 CA。需要鉴权的私有 registry 在 Worker 下无法用本路径查询。
- Worker 下 `readProfileRegistry()` 恒为 `null`，因此 registry plan 默认只问 npm 官方 registry；要走镜像/私有 registry 须显式配置 `Config.registry`（此时 plan 含配置的首个 registry）。这是 `registryPlan()` 对 `resolved === null` 的既有语义，未改动它。
- 只覆盖 `pnpm view` 的查询等价物；安装、删除、更新本身仍需要 pnpm，在 Worker 下仍不可用（与修复前一致）。
- 未改动 `plugin-market` 的 Worker 兼容实现；两者的 Worker 入口各自独立。
- 未刷新构建产物（`lib/`）与 Web 镜像；调用方需按既定流程统一构建后再做真机验证。本次只做了源码级 typecheck 与 vitest 验证。
