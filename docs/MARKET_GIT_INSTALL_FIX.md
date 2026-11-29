# 市场 Git 源插件安装修复（HTTP 归档路径）

## 结论

设备端不再把市场的 `git+https://...` spec 交给 Worker plugin-manager（那里会调用 `execa('git', ...)`，Worker stub 直接抛 `execa.execa is not available in the worker host`）。现在由 Kotlin `PluginAutoAdapter` 把公开 Git 仓库映射成 HTTP 源码归档下载，并复用 npm 包已有的适配流水线生成 VFS overlay。

**没有**做 UI 禁用/降级：用户要的是真安装，按钮保持可用。npm registry 源路径完全未改；桌面 Web/Desktop 代码未改（修复全部在 Android Kotlin 宿主侧）。

## 改动

### 1. `android/app/src/main/java/ai/deepseek/dsh/android/host/PluginAutoAdapter.kt`

- 新增 `GitSource` 与 `parseGitSpec()`：识别 `git+https://host/owner/repo.git#<commit>[&path:/dir]`、`https://host/...`、`git+ssh://git@host/...`、`github:owner/repo#...`、`gitlab:owner/repo#...`。
  - 只放行 `github.com` / `gitlab.com`；其它 host 以 `unsupported-host` 明确拒绝，不猜归档 URL。
  - fragment 里的第一个非 `path:` 参数作为 ref（精确 commit SHA，也接受简单分支/标签名），无 ref 时用默认分支 `HEAD`。`path:` 参数限定仓库子目录。
- `gitInspection(spec)`：`pluginManager/inspect` 的只读回答，不下载、不落盘。
- `install()` / `check()` 先走 `parseGitSpec()`；Git spec 进入新的 `installGit()`，npm spec 原样走 `installNpm()` / `checkNpm()`。
- `installGit()`：
  1. 生成归档 URL（GitHub `https://codeload.github.com/<owner>/<repo>/tar.gz/<ref>`；GitLab `https://gitlab.com/<owner>/<repo>/-/archive/<ref>/<repo>-<ref>.tar.gz`）。
  2. 复用现有 `downloadToFile()`（流式、16KB 缓冲、`MAX_TARBALL_BYTES` / 重定向上限 / 超时）下载，**不新开明文 HTTP、不调用 git 二进制**。
  3. `extractTarGzStream()` 解包；`stripArchiveRoot()` 剥掉归档自带的 `<repo>-<ref>/` 顶层目录；`path:` 参数再剥一层子目录。
  4. 从包内 `package.json` 取真实 npm 包名（如 `@Ebony-Vinyl/dsh-our-free-model`），取不到/非法则拒绝，不用猜名字伪造挂载。
  5. 复用 `checkMetadata` / `checkJsSources` / `collectCompatWarnings` / `adaptSources` / `resolveNpmClosure` / `buildHomePatch` / `registerOverlayStream`。为了不复制这一大段，把 npm 路径原有的适配尾部抽成共用的 `adaptAndRegister()`。
- `asGitChangeResult()`：把适配器结果映射成插件页期望的 `ChangeResult`——成功为 `restart-required`（overlay 只在 Worker 启动时装载，必须重载页面），失败为 `application: 'failed'` + `operation-error` + 原始诊断文本。
- 修正 `parseSpec()` 的拒绝文案：Git 不再是“本项目不接收”，而是要走 `git+https` 归档地址。

### 2. `android/app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt`

在 RPC 分发处、`deviceTypert` / `typert` 转发之前，拦截 `pluginManager/inspect` 与 `pluginManager/installBundle`：

- 仅当 `parseGitSpec` 认出 Git spec 时拦截；npm spec 继续走原链路。
- inspect → 返回 `PluginSpecInspection`（`status: accepted`、`kind: git`、`name`、`version`、`host`、`bundle: null`、`registry: null`）。
- installBundle → `pluginAdapter.install(spec, ...)` → `asGitChangeResult()` → `respondOk()`。
- 不支持的 host / 解析失败抛 `AdapterException`，由现有外层 catch 返回带明确 `message` 的 RPC 失败，**用户不会再看到 execa 原始错误**。

客户端（`packages/client/ui-plugin-market`、`ui-plugin-manager`）**零改动**：市场按钮仍走 `installFrom()` → `pluginManager/inspect` → `pluginManager/installBundle`，只是这两步在 Android 宿主权上被接管。

## 解析规则

| spec 形式 | 处理 |
| --- | --- |
| `git+https://github.com/<owner>/<repo>.git#<sha>` | codeload tarball，pin SHA |
| `git+https://github.com/<owner>/<repo>.git#<sha>&path:/<dir>` | 同上，只适配子目录 |
| `https://github.com/<owner>/<repo>#<branch>` | 同上，归档用分支名 |
| `github:owner/repo#<sha>` / `git+ssh://git@github.com/owner/repo#sha` | 归一化为 HTTPS 归档 |
| `git+https://gitlab.com/<group>/<sub>/<repo>.git#<sha>` | GitLab archive API（支持 subgroup） |
| `gitlab:...` / `git+ssh://git@gitlab.com/...` | 同上 |
| 无 fragment | ref 取 `HEAD`（默认分支） |
| 其它 host（含自托管 GitLab/Gitea） | `unsupported-host`，明确拒绝 |
| 私有仓库 / 需认证 | 归档请求 404/401 → `network` + HTTP 状态，明确拒绝 |
| 包内原生 `.node` / `.so` / `.dll` | `unsupported`，明确拒绝 |

## 验证方式（留给主 agent，本次未构建/未安装/未 adb）

1. 构建 APK 后，在设备打开 cdn.dsh.so 榜单，安装 `@Ebony-Vinyl/dsh-our-free-model`（spec `git+https://github.com/Ebony-Vinyl/dsh-our-free-model.git#748d97a9...`）。
2. 观察安装进度与工作区 `/dsh/workspace/.dsh-plugin-install/<包名>/progress.md`：应出现「收到 Git spec」「下载公开仓库归档」「解包完成」「overlay 已注册」；不应出现 `execa`。
3. 安装结果应为 `restart-required`；按提示重载页面后用 `window.__DSH_BOOT__.entries` 确认插件 entry 出现。
4. 回归：装一个 npm registry 源插件，确认仍按原路径成功；桌面 Web/Desktop 行为应完全不变。
5. 负例（可选）：把 spec 换成自托管 host 或私有仓库，应看到明确的 `unsupported-host` / HTTP 404 文案而非 execa。

## 限制

- 只支持 GitHub.com / GitLab.com 的**公开**仓库；自托管 Git 服务、需要认证的私有仓库不走此路径（按边界如实拒绝）。
- 依赖 GitHub codeload / GitLab archive 端点可达；ref 仅允许 SHA 或简单分支/标签名（不含 `/`），多段分支名需先传完整 SHA。
- 归档超过 `MAX_TARBALL_BYTES`（本设备 256MB）、单文件/解压总量超预算、原生模块、源码适配失败都按既有规则拒绝并写日志，不静默吞掉。
- Git 仓库若未在根目录提供 `package.json`（monorepo），必须用 spec 的 `path:` 参数指向子目录，否则 `invalid-package`。
- overlay 需重载页面才能激活；Kotlin 侧始终返回 `activated: false`，不伪造激活成功。
- 设备侧 `PluginAutoAdapter` 实例没有接 `onProgress` 事件总线（进度仍写 progress.md）；UI 实时逐行进度只对 DesktopBridge 那个实例有效。这是本次未扩大的改动面。

## 未做的事

- 未构建、未安装 APK、未 adb、未跑测试（按任务边界交给主 agent）。
- 未改 `packages/` 下任何 Client 源码；之前为“禁用按钮”方案做的试探性改动已全部还原。
- Worker 侧 `git-transport.ts` 的 execa stub 未改：设备上 Git spec 已被 Kotlin 宿主在更上层接管，不会再走到那里；桌面仍保留原行为。
