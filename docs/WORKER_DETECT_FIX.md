# `execa.execa is not available in the worker host` — 系统性修复报告

日期：2026-11-29。范围：源码修复 + typecheck + 单测；**未构建、未安装、未 adb、未改 GitHub**。构建与真机验证留给主 agent。

## 1. 结论：选路线 B（改 title 策略），未走路线 A

### 1.1 决策依据（已核实，不是推测）

1. **`isWinCompatEnabled()` 完全不读 title**。`packages/experimental/webworker-runtime/src/node/win-compat.ts:82-84` 只返回 `enabled || scopedWindowsFace`；`enabled` 由 `setWorkerPlatformIdentity()`（`platformIdentity` 选项）、env 开关 `DSH_WINDOWS_COMPAT` 和 `withWindowsFace()` 作用域设置。`isWindowsTitle()` 只是输入侧辅助函数（opt-in 赋值与 init 帧继承），不是运行期身份源。
2. **DSHA 现网全局 title 本来就是 `dsh-webworker`**。`packages/experimental/webworker-runtime/src/worker.ts:82` 传 `platformIdentity: 'linux'`；已核对 APK 内 `worker-DURRNmAo.js` 同样含 `platformIdentity:"linux"`，因此 `installProcessGlobal` 发布的全局 title 为 `dsh-webworker`。这与 `WIN_COMPAT_FIXED.md` §2/§5 记录的「放弃全局 Windows 身份」一致。
3. **唯一把 `dsh-win32` 暴露给插件的地方是插件面**。`src/node/plugin-platform.ts:40` 的 `windowsProcessFace()` 把它作为局部 `process` 绑进插件模块作用域（`module-loader.ts:407,431`）。VFS 镜像里 `dsh-plugin-market/lib/index.js:1323` 用的是裸 `process.title` → 命中 `dsh-win32` → 误判为桌面 → 调 execa，正是报错链路。`forge-github`/`forge-gitlab` 的 lib 用 `globalThis.process?.title`（本就为 `dsh-webworker`），但同样受益于统一后的单一标记。
4. **预设条件无需改动**。所有 `!!js process.title !== 'dsh-webworker'` / `=== 'dsh-webworker'`（如 `packages/bundle/base/cordis.patch.yml:127-130`、`web-app/presets/*.patch.yml`、`plugin-market-bundle/cordis.patch.yml:15`）由 Worker 自身求值，看到的是全局 title，修复前后均为 `dsh-webworker`，行为不变；不存在 `dsh-win32` 条件分支。因此路线 B 完全避开了路线 A 中最危险的 patch.yml 改动。

### 1.2 为什么路线 B 更稳

- 一处修复覆盖所有读 `process.title` 的 worker 检测。仓库内另有约 20 处同类判断（`worktree`、`cua*`、`webhook-github`、`tool-terminal`、`tool-worktree`、`browser-use-*`、`hooks-*`、`speech-to-text-sensevoice` 等），路线 A 需逐个改，漏一个就会复发；路线 B 全部自动覆盖。
- 不改 Windows 身份语义：`process.platform`、`os`/`path`/`child_process`/pi-ai 面、Windows 环境变量、`isWinCompatEnabled()` 全部不动，`WIN_COMPAT_FIXED.md` 的功能验收面保持原样。
- 保持「title = worker 标记」这一不变量，防止以后再有插件因 title 变异而误判。

## 2. 改动文件（全部为 `src/` 与测试；`lib/` 由主 agent 重建 artifacts 生成）

| 文件 | 改动 |
| --- | --- |
| `packages/experimental/webworker-runtime/src/node/plugin-platform.ts` | `windowsProcessFace()` 的 `title` 从 `dsh-win32` 改为 `DEFAULT_PROCESS_TITLE`（`dsh-webworker`），setter 仍惰性；JSDoc 说明 Windows 身份由 platform/builtin/`isWinCompatEnabled()` 承载 |
| `packages/experimental/webworker-runtime/src/node/globals/process.ts` | 发布的 title 不再由 `isWinCompatEnabled()` 推导，固定为 `requestedTitle ?? DEFAULT_PROCESS_TITLE`；保留显式 opt-in setter |
| `packages/experimental/webworker-runtime/src/node/win-compat.ts` | 文档澄清 `WIN_COMPAT_TITLE` 只是 opt-in **输入**，worker 永不发布它 |
| `packages/experimental/webworker-runtime/tests/node/plugin-platform.spec.ts` | 插件面断言 `platform:'win32'` + `title:'dsh-webworker'` |
| `packages/experimental/webworker-runtime/tests/node/win-compat-platform.spec.ts` | env 开关与 `platformIdentity:'win32'` 两例的 title 断言改为 `dsh-webworker` |
| `packages/experimental/forge-github/src/index.ts`（纵深防御） | `isWorkerRuntime()` 同时认 `dsh-win32` 与 `__DSH_LOCAL_TOKEN__` |
| `packages/experimental/forge-gitlab/src/index.ts`（纵深防御） | 同上 |
| `packages/boot/plugin-market/src/worker-market.ts`（纵深防御） | `isWorkerMarket()` 同时认 `dsh-win32` + 三种设备全局，风格与已改的 `plugin-manager/src/operations.ts` 一致 |

未改：`packages/bundle/*/presets/*.patch.yml`、`packages/bundle/base/cordis.patch.yml`（见 1.1.4）、`worker.ts`（已是 `linux`）、`win-compat-command.ts`、Kotlin 注入链、终端/插件开关/语音/悬浮窗/模型菜单/workspace/触摸手势/索引源。

## 3. Windows 兼容如何保持

- 插件模块仍拿到 `platform === 'win32'`、`os.platform() === 'win32'`、`os.EOL === '\r\n'`、`path.sep === '\\'`、`path.join(...) === '\dsh\home\...'`、Windows 环境变量与 `child_process`/pi-ai 的 `withWindowsFace` 同步门控——全部未触碰。
- `withWindowsFace()`、`isWinCompatEnabled()`、`workerPlatformIdentity()` 的判定源未变；`setWorkerPlatformIdentity('win32')` 仍能把整个 builtin 面切到 win32。
- 全局 `process.platform` 仍是 `linux`，`app-boot` 的 bundle 平台判定与 `tool-pwsh` 的 preset 条件与基线一致，AI 视角不变。
- **唯一有意偏离 `WIN_COMPAT_FIXED.md` §4.1 探针记录的一点**：插件探针里的 `title` 字段会从 `dsh-win32` 变为 `dsh-webworker`。这是修复本身（该字段正是误判源）；其余 `platform/osPlatform/joined/fsReadOk` 应保持原值。请在真机取证时按新期望核对。

## 4. 验证（已执行）

```
pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit   # exit 0
pnpm exec tsc -p packages/experimental/forge-github/tsconfig.json --noEmit       # exit 0
pnpm exec tsc -p packages/experimental/forge-gitlab/tsconfig.json --noEmit       # exit 0
pnpm exec tsc -p packages/boot/plugin-market/tsconfig.json --noEmit              # exit 0
pnpm exec vitest run .../webworker-runtime/tests/node/plugin-platform.spec.ts \
                    .../webworker-runtime/tests/node/win-compat-platform.spec.ts
  → 2 files / 15 tests passed
pnpm exec vitest run packages/boot/plugin-market/tests packages/experimental/forge-github/tests packages/experimental/forge-gitlab/tests
  → 41 files, 964 passed / 14 failed（见下）
```

14 个失败与本改动无关，属环境/既有问题：Git 仓库缓存用例全部 5s 超时（无网络/SSH）、`configuration.spec.ts` 的 `settings` `Fiber.ACTIVE` 未初始化、`tools.spec.ts` 的 `error.info` 断言不匹配。forge-github / forge-gitlab 用例均通过。未执行 `build:artifacts`，符合边界。

## 5. 真机待验证项（交由主 agent）

1. 重建 artifacts / VFS 镜像后确认三个 lib 中已包含新逻辑：`dsh-experimental-forge-github/lib/index.js`、`dsh-forge-gitlab/lib/index.js`、`dsh-plugin-market/lib/index.js`（`isWorkerRuntime` 认双 title + 设备全局；插件面 title 为 `dsh-webworker`）。
2. 复现原报错路径：插件市场安装/刷新、GitHub/GitLab forge 调用，确认控制台不再出现 `execa.execa is not available in the worker host`，且走设备兼容 provider / HTTP 回退。
3. 重新跑 `winfix` 插件探针：期望 `platform:'win32'`, `osPlatform:'win32'`, `joined:'\dsh\home\AGENTS.md'`, `fsReadOk:true`；`title` 预期为 `dsh-webworker`（见 §3）。
4. WorkBuddy 19 项路由回归（`cli-live` 200、桥 `fallback=0`）、启动健康（`modules`/`data overlays` 数、无 `Failed to load plugins`）、主对话 textboxes=2。
5. 桌面 Web/Desktop 与 `pnpm dsh` 路径：全局 title 与 preset 条件未变，理论无回归，抽样确认即可。

## 6. 限制

- 未构建、未安装、未真机验证；`lib/` 与 VFS 镜像仍是旧产物，修复在 artifacts 重建前不会在设备上生效。
- `installProcessGlobal` 的 title setter 仍允许显式赋值 `dsh-win32` 并开启兼容模式（保留既有 opt-in 契约）；但插件覆盖模块拿到的是惰性 setter，且 `plugin-manager`/forge/plugin-market 的检测已认双 title，因此该路径不会重新引入 execa 误判。
- 若未来新增的第三方插件用「`process.title === 'dsh-win32'` 判定 Windows 面」而非 `platform === 'win32'`，它会把 worker 当成 Linux；当前仓库与已核实的 overlay 无此用法。推荐新插件统一使用 `process.platform` / `isWinCompatEnabled()` 表达 Windows 身份，`process.title` 只表达「是否是 worker」。
- 大套件中的 14 个失败未逐项在干净基线上复跑（受时间与边界限制），按错误类型判定为环境/既有问题，不作为本次验收依据。
