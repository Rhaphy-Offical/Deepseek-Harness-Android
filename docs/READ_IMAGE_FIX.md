# `read_image` 在 Android Worker 中的两处修复

## 一、"bytes do not decode"（已修复并在真机验证）

### 根因

`attachments.saveImage()` 抛出的 `INVALID_IMAGE` 来自 `packages/attachment/attachment-local/src/image.ts` 的 `detectImage()`：

1. `requireSharp()` 经 `createLazyRequire('sharp')` 调用 Worker 的 `require('sharp')`。
2. Worker 的 `EXTERNALS.sharp` 工厂返回 **ESM 命名空间对象** `{ __esModule: true, default: refuse }`，不是可调用值。打包产物 `worker-CpUCKGcU.js` 中：`var jb = xe("sharp","default")`、`var Wb = Ce({__esModule:()=>!0, default:()=>jb})`、`td = {..., sharp:()=>Wb,...}`。`createNodeBuiltins()` 只对 `BUILTINS` 做 `asCommonJs` 包装，`EXTERNALS` 不经过该包装；VFS 的 `dsh-lazy-require` 也只是裸 `require(specifier)`。
3. `sharp(data, ...)` 变成“调用对象”，抛 `TypeError`，`nativeDecoderUnavailable()` 判为 false，直接产生 `INVALID_IMAGE`，`headerImage()` 回退从未执行。因此所有合法图片（含 1x1 PNG、真实 JPEG）都报同一错误。

真机取证：修复前触发 `read_image` 时，控制台没有出现桩函数的 `web-preview: sharp.default is not available in the worker host` 日志；修复后该日志多次出现，说明桩函数已被真正调用，header 回退命中。Worker CDP 的 `Runtime.evaluate` 在本 WebView 上无响应，故运行时形态由已构建产物 + 控制台证据 + 回归探针确认。

### 改动

- `packages/attachment/attachment-local/src/sharp.ts`：`requireSharp()` 同时接受 Node 的可调用 CommonJS 入口和 Worker 的 `{__esModule, default}` 命名空间，取 `default` 后返回可调用值；Node 行为不变。
- `packages/attachment/attachment-local/src/image.ts`：`nativeDecoderUnavailable()` 改为按 `code` 字符串结构化判断，不再依赖 `error instanceof Error`。

## 二、"Unable to persist attachment"（本轮定位并修复）

### 根因

新报错对应 `ATTACHMENT_WRITE_FAILED`，由 `store.ts` 的 `stageImmutableObject()` / `syncDirectory()` 把底层异常包装而成；`saveFailureDetail()` 对该 code 不追加细节，所以模型只看到 "Unable to persist attachment."，看不到 cause。

真实 cause：**`store.ts` 使用数字形式的 `fs.constants` 标志调用 `fs.promises.open`，而 Worker 的文件系统只接受 Node 的字符串标志。**

- `stageImmutableObject()`：`open(temporary, constants.O_CREAT | constants.O_EXCL | constants.O_WRONLY, 0o600)`。
- `syncDirectory()`：`open(path, constants.O_RDONLY)`（Worker 的 `process.platform === 'linux'`，不会在 Windows 分支提前返回，因此也会执行）。

Worker 的两条实现路径都不接受数字：

- VFS 路径（`storage/memory.ts`）：`openFileSync(path, flags)` → `openMode(flags: string)` → `flags.slice(...)`；数字标志抛 `TypeError: flags.slice is not a function`。
- Android 设备桥（`android/device-fs.ts`）：`deviceOpen(path, flagsOrRead?: string)` → `flags.includes('x')`；数字标志抛 `TypeError: flags.includes is not a function`。

`fs.ts` 的 `promises.open` 本身声明为 `flags?: string`，只是把值原样透传，所以错误在更深层才爆出，并被 `ATTACHMENT_WRITE_FAILED` 静默吞掉。

本地用 Worker 的真实 `MemoryVfs.openFileSync` 验证：`'wx'` → OK（writable/create/exclusive），数字 `64|128|1` → `flags.slice is not a function`。

### 改动

- `packages/attachment/attachment-local/src/store.ts`：
  - 移除 `constants` 导入；
  - `open(temporary, 'wx', 0o600)` 取代数字 `O_CREAT|O_EXCL|O_WRONLY`；
  - `open(path, 'r')` 取代数字 `O_RDONLY`。
  字符串标志是 Node 与 Worker 共有的写法：Node 语义完全等价；Worker VFS 的 `openMode('wx')` 给出 writable/create/truncate/exclusive，设备桥的 `DeviceFileHandle` 同样识别 `'x'`；目录 `'r'` 由 `openHandleSync` 的目录特例处理（`sync()` 落到 VFS flush），设备桥下为只读句柄。

未改 `webworker-runtime`、`device-tools`、Kotlin、注入脚本，未新增依赖。

## 验证结果

- `pnpm exec tsc -p packages/attachment/attachment-local/tsconfig.json --noEmit`：通过。
- `pnpm exec tsc -p packages/fs/tool-fs/tsconfig.json --noEmit`：通过（第一轮修复时执行，本轮未改动该包）。
- `pnpm exec vitest run packages/attachment/attachment-local/tests`：11 个测试文件通过，106 passed / 1 skipped。
- 第一轮临时回归探针（模拟 `require('sharp')` 返回命名空间）：2 个用例通过，验证后已删除。
- Worker `MemoryVfs` 标志验证：`'wx'` 成功；数字标志报 `flags.slice is not a function`。
- 真机控制台证据：`read_image_pre_fix_console.json`（第一轮，无 sharp 桩日志）、`ri_persist_console.json`（第二轮，多次 `web-preview: sharp.default is not available`，确认 header 回退已命中）。

按边界要求**未运行** `pnpm run build:artifacts` 或 `build-dsha.ps1 -Artifacts`；设备端需统一重建后才会包含这两处修复。

## 残留限制

- 必须重建并重启预览，设备上的 VFS 镜像才会更新。本次没有做真机复测持久化成功路径，结论来自源码 + Worker 存储实现的标志验证。
- Worker 无原生解码器时走**仅容器头**探测：校验 PNG/JPEG/WebP/GIF 的签名与头部必需字段，但不做完整像素解码或 CRC 校验。签名/头部非法的字节仍返回 `INVALID_IMAGE`；“合法头 + 坏载荷”文件可能通过准入。
- 设备端不做转码/降采样：`headerOnly` 图片原样写盘，16-bit PNG 与超大图不会被归一化，请求投影仍受提供方字节/尺寸上限约束。
- 持久化路径在设备桥下依赖 `device.fs.chmod`；该 RPC 不支持时设备桥会回退到 shell `chmod` 并忽略失败（仅 debug 日志），因此只读权限位在部分 SAF 工作区可能无法真正生效，但不影响文件写入与读取。
- Worker CDP 的 Runtime 域在该 WebView 上不可用，无法直接打印 Worker 内的异常对象；cause 由代码实现路径与本地 VFS 验证推定。
