# 文件预览 VFS 路径别名端到端映射修复

> 本轮只改源码并做静态验证：**未构建 APK、未安装、未 adb、未改 GitHub**。
> 相关前置诊断：`_tools/FILE_RENDER_NOTFOUND.md`。

---

## 0. 结论（TL;DR）

主 agent 的 Worker 改动（`resolveDevicePath` 支持 `/dsh/<name>` 别名）只打通了
**Worker 适配器内部**那一条链。`device.fs.*` 还有若干**直连 RPC** 调用方，它们把
VFS 绝对路径原样发给 Kotlin；Kotlin 侧 `resolveWithin` 不认识 `/dsh/...` 别名，
按真实绝对路径做 SAF 边界校验，于是返回 `PATH_OUTSIDE_WORKSPACE`。
本次把别名映射下沉到 Kotlin 的共用解析器，并给 Worker 的 RPC 参数与 shell 改写
补上同一份别名规则，两端对同一组路径给出一致结果。

---

## 1. 不一致点（逐条追链路）

### 1.1 Worker 侧实际发送的是什么

`packages/experimental/webworker-runtime/src/android/device-fs.ts` 的
`deviceStat` / `statDevice` / `deviceReadFile` / `deviceWriteFile` / `deviceReaddir`
等全部先经 `deviceFor() → resolveDevicePath(path)`，再把 **`device.relative`**
放进 RPC 参数：

```ts
deviceRpc('device.fs.stat', { path: device.relative })
deviceRpc('device.fs.list', { path: device.relative })
deviceRpc('device.fs.read', { path: deviceRpcPath(device), ... })
```

也就是说 Worker **没有把 `root` 发给 Kotlin**，只发 workspace-relative 路径
（根目录为 `.`）。`DevicePath.root` 只用于 `mapShellScript` 的 shell 改写。
真机 CDP 里出现的原始 `/dsh/workspace` 不是 `device-fs.ts` 发出的，而是**绕过
Worker 适配器的直连调用**发出的。

### 1.2 Kotlin 侧为什么拒绝

`DeviceTypertBridge.kt` 的 `device.fs.list/read/stat/...` 最终都进入
`resolveWithin(raw, workspaceRoot())`。原来的规则是：

```kotlin
} else if (raw.startsWith("/") || WINDOWS_DRIVE.matches(raw)) {
    File(raw)          // /dsh/workspace 被当成真实绝对路径
}
...
if (!isInside(resolved, root)) fail("PATH_OUTSIDE_WORKSPACE", ...)
```

`/dsh/workspace` 是绝对路径但落在 SAF 真实根目录（如
`/storage/emulated/0/xxx`）之外，必然拒绝。这与 CDP 实测的
`PATH_OUTSIDE_WORKSPACE` 完全一致。

### 1.3 谁会传原始 VFS 路径（直连调用方）

| 调用方 | 证据 | 结果 |
|---|---|---|
| CDP / 手工 RPC 探针 | 真机实测 `device.fs.list {path:'/dsh/workspace'}` | 被 Kotlin 拒绝 |
| 模型工具 `device_fs_read/list/write` | `packages/experimental/device-tools/src/index.ts:421/442/461`：`{ path: args.path }` 原样透传 | 模型给出的 VFS 路径同样被拒绝 |
| 侧栏编辑器保存 | `LocalDshHost.kt:1502-1507` `writeSidebarFile → resolveInside` | `/dsh/<name>/file` 判越界，保存报 `PATH_OUTSIDE_WORKSPACE` |
| Worker shell 改写 | `device-bridge.ts` 原 `mapShellScript` 只硬编码替换 `/dsh/workspace` | `/dsh/<name>/file` 在命令里没有改写成真实路径 |

因此只修 Worker 的 `resolveDevicePath` 不能覆盖端到端：**宿主侧不认识别名，
任何不经过 Worker fs 适配器的调用都会失败**。

### 1.4 与前置诊断的关系

`FILE_RENDER_NOTFOUND.md` §4.3 已经预判了这一层的缺口（Kotlin `resolveWithin`
与 `LocalDshHost.resolveInside` 都需要同一套解析器）。本次按该方向落地，并把
Worker 侧的别名规则也统一到同一份判定函数里，避免两端规则再次漂移。

---

## 2. 修法（改动清单）

### 2.1 Kotlin：新增共用解析器

新增 `android/app/src/main/java/ai/deepseek/dsh/android/host/DeviceWorkspacePaths.kt`：

- `workspaceRelative(raw): String?`
- `/dsh/workspace/...` 与任意 `/dsh/<name>/...`（`name` 不是
  `home/config/node_modules/tmp`）→ 返回 workspace-relative POSIX 路径；
  别名根本身返回 `.`。
- 其他 `/dsh/...`（含保留目录）返回 `null`，保持原有语义（不映射、照常越界拒绝）。
- 只做拼写归一，**不含**边界校验。

接入点：

- `DeviceTypertBridge.kt:899` `resolveWithin`：先把 VFS 别名归一，再走原来的
  `canonical()` + 分段 containment 校验。所有 `device.fs.list/read/stat/write/
  remove/rename/mkdir/search` 与 `device.shell.exec` 的 `cwd` 同时受益。
- `DeviceTypertBridge.kt:242-246` `fsList` 的 `content://` 分支：VFS 别名直接返回
  `WORKSPACE_NOT_FILE_BACKED`，与 Worker 的错误语义一致，不再误报越界。
- `LocalDshHost.kt:1534` `resolveInside`：侧栏编辑器保存也接受同一种别名拼写。

### 2.2 Worker：统一别名判定与 RPC 参数

- `device-bridge.ts`：抽出 `isWorkspaceAliasSegment()`，让 `workspaceAliasRoot()`
  与 `mapShellScript()` 共用同一份规则（`workspace` 是别名，其余保留目录不是）。
- `device-bridge.ts`：新增 `deviceRpcPath(device)`，作为 `DevicePath → RPC path`
  的唯一出口；`device-fs.ts` 的 12 处 `device.fs.*` 参数全部改用它。
- `device-bridge.ts` `mapShellScript`：从只替换 `/dsh/workspace` 扩展为替换所有
  工作区别名，保留目录原样不动；引号内外的两种替换路径都走同一判定。

### 2.3 测试

`tests/android/device-bridge.spec.ts` 新增三组用例：

1. 别名映射：`/dsh/my-workspace/doc.md`、中文编码名 `_u4E2D_h1A2B3C/doc.md`
   都得到 `relative = 'doc.md'`，别名根得到 `.`；四个保留目录仍返回 `undefined`。
2. 别名路径的读/写：发出的 `device.fs.read` / `device.fs.write` 参数是
   workspace-relative 路径，不是 `/dsh/...`。
3. shell 改写：别名被改写、`/dsh/home` 保持不变。

---

## 3. 两端契约（本次固定下来的规则）

| 输入拼写 | Worker | Kotlin / Host | 结果 |
|---|---|---|---|
| `/dsh/workspace/file` | `relative='file'` | 接受 `file`；直连时也把 `/dsh/workspace/file` 映射为 `file` | 读到真实工作区文件 |
| `/dsh/<name>/file`（非保留名，含 `_uXXXX_hXXXXXX`） | 同上 | 同上 | 同上 |
| `/dsh/<name>`（别名根） | `relative='.'` | 归一为 SAF 根目录 | 列根目录 |
| 相对路径 `file` | `relative='file'`（按默认 cwd 解析） | `File(root, 'file')` | 同上 |
| `/dsh/home`、`/dsh/config`、`/dsh/node_modules`、`/dsh/tmp` | `resolveDevicePath` 返回 `undefined` → 走内存 VFS | 不映射；直连时仍判越界 | 保持镜像 VFS 行为 |
| 真实绝对路径 `/storage/...` | 不由 Worker 适配 | `File(raw)` 后做 canonical containment | 仅在 SAF 工作区内可用 |
| `content://` 工作区 | `WORKSPACE_NOT_FILE_BACKED` | 同名错误码 | 平台限制，不猜路径 |

安全不变式：所有路径最终都经 `canonicalFile`，并用**分段比较**判定是否位于
当前 SAF 工作区内；`..` 穿越与软链接逃逸仍被拒绝。别名归一发生在边界校验
**之前**，因此不会放宽边界。

---

## 4. 验证与结果

| 验证 | 命令 | 结果 |
|---|---|---|
| Worker 类型检查 | `pnpm exec tsc -p tsconfig.json --noEmit --pretty false`（包目录） | 通过，无输出 |
| Worker 单测 | `pnpm exec vitest run packages/experimental/webworker-runtime/tests/android/device-bridge.spec.ts` | **10 passed / 0 failed** |
| Kotlin 语法检查 | Kotlin 2.0.21 PSI 解析器（`KotlinCoreEnvironment` + `PsiErrorElement`）解析 3 个改动文件 | 3 个文件 `errors=0` |

说明：PowerShell 把 vitest 启动时的 `vite-tsconfig-paths` 警告经 stderr 当作
NativeCommandError，shell 退出码显示 1；vitest 自己的汇总为 `10 passed`，
无失败用例。Kotlin 独立字节码编译尝试受 Kotlin 2.0.21 编译器与本机 JDK 25 的
版本解析限制，未采用；改用同一编译器的 PSI 解析做语法检查。

**未做**：APK 构建、安装、adb、真机复测（按任务边界）。

---

## 5. 限制与后续

1. **需要主 agent 重新构建并装 APK 后复测**：CDP 再调
   `device.fs.list {path:'/dsh/workspace'}` 应返回 `{ok:true,...}`；
   打开一个 cwd 为 `/dsh/<工作区名>` 的会话，文档预览应不再报
   `error.notFound`。本次没有真机证据。
2. **单工作区假设**：当前 `DirectoryPicker.selectedPath()` 只有一个活动 SAF
   工作区，任意 `/dsh/<name>` 都映射到它。这与 `FileActions.resolvePath` 的
   既有假设一致；历史会话来自另一个工作区时仍可能指错目录，属于既有限制。
3. **SAF `content://` 工作区不支持**读写真实文件（平台限制），别名只会得到
   `WORKSPACE_NOT_FILE_BACKED`。
4. **变更失效（次因）未处理**：Worker 的 `watch` 只覆盖内存 VFS，感知不到
   Kotlin 侧 `device.fs.write/rename/remove` 造成的变化；旧预览 tab 仍可能
   缓存失败或旧内容。属 `FILE_RENDER_NOTFOUND.md` §4.4，未纳入本次范围。
5. **未改 `FileActions.kt`**（文件交接三操作）及其他被边界排除的模块；
   它们已有自己的 `/dsh/...` 回映射。
