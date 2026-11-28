# DSHA Android 真正 Python 执行能力（Pyodide / micropip）

## 1. 结论与边界

- 新增的是**真正的 CPython 3.14.2**（CPython 编译为 WebAssembly，Pyodide `314.0.8`），不是 JS 子集模拟。
- `dev_run` / `DevRuntime.kt` / JS 桥 / 其它既有工具**完全未改动**。Python 走独立链路：`python_run` → RPC `python.run` → `PythonCompat` → `window.__DSH_PYTHON__.run` → `pyodide.runPythonAsync`。
- 支持顶层 `await`、stdout/stderr 捕获、`import micropip; await micropip.install('包名')`（经同源 PyPI 代理）。
- 失败一律如实返回，不伪造成功；原生/C 扩展 wheel 在 WASM 下明确报错。

## 2. 架构

```
Model
  └─ tool python_run (packages/experimental/device-tools/src/index.ts)
       └─ POST /api/python.run  (X-Dsh-Local-Token)
            └─ LocalDshHost.respondRpc → pythonRuntime.handle("python.run", args)
                 └─ PythonCompat.run(code, timeoutMs)
                      └─ JsRuntime.evaluator = WebView.evaluateJavascript
                           └─ window.__DSH_PYTHON__.run(code, timeoutMs)   [页面主线程]
                                ├─ 惰性加载 /pyodide/pyodide.js → loadPyodide({indexURL:'/pyodide/'})
                                ├─ 预执行 Python prelude：改写 pyodide.http.pyfetch → /api/pypi/raw
                                ├─ py.loadPackage('micropip')（本地 wheel）
                                ├─ py.setStdout/setStderr → 内存缓冲
                                └─ py.runPythonAsync(code) → {ok,stdout,stderr,result}
       micropip PyPI 请求 → GET /api/pypi/raw?url=<encoded> → Kotlin 白名单代理 → pypi.org / files.pythonhosted.org
```

`/pyodide/...` 由现有 `respondStatic` → `loadStaticAsset` 直接提供（assets 内相对路径），**不需要新的静态路由**；只需补一个 MIME 分支（见 §5）。

## 3. 文件清单

| 文件 | 作用 |
| --- | --- |
| `android/app/src/main/assets/pyodide/pyodide.js` | UMD 加载器，提供 `window.loadPyodide` |
| `android/app/src/main/assets/pyodide/pyodide.asm.mjs` | Emscripten 胶水（由 `pyodide.js` 动态 import） |
| `android/app/src/main/assets/pyodide/pyodide.asm.wasm` | CPython WASM 内核 |
| `android/app/src/main/assets/pyodide/python_stdlib.zip` | 标准库 |
| `android/app/src/main/assets/pyodide/pyodide-lock.json` | 裁剪到只剩 `micropip` 条目的锁文件 |
| `android/app/src/main/assets/pyodide/micropip-0.11.1-py3-none-any.whl` | micropip wheel（与锁文件 SHA256 一致） |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/PythonRuntimeScript.kt` | 页面注入脚本常量 `SCRIPT`，定义 `window.__DSH_PYTHON__` |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/PythonCompat.kt` | Kotlin RPC 侧统一信封与超时/未就绪处理 |
| `packages/experimental/device-tools/src/index.ts` | 新增 `python_run` 工具（dev_run 及其余工具未改） |
| `packages/experimental/webworker-runtime/src/client/android-context.ts` | 新增 `== PYTHON RUNTIME ==` 段（其它段未改） |

## 4. 体积与裁剪策略

| 文件 | 字节 |
| --- | ---: |
| `pyodide.asm.wasm` | 9,597,892 |
| `python_stdlib.zip` | 2,545,550 |
| `pyodide.asm.mjs` | 1,250,259 |
| `micropip-0.11.1-py3-none-any.whl` | 115,486 |
| `pyodide.js` | 18,726 |
| `pyodide-lock.json`（裁剪后） | 1,230 |
| **合计** | **13,529,143 B ≈ 12.90 MiB / 13.53 MB** |

裁剪策略：

- 只保留**最小可运行集**：加载器 + 胶水 + WASM 内核 + stdlib + micropip。
- 未打包：`pyodide.js.map` / `pyodide.mjs.map` / `pyodide.d.ts` / `ffi.d.ts` / `console*.html` / README / `pyodide.mjs`（我们走 `.js` UMD，不需要 ESM 加载器）——省约 280 KB 且无运行时影响。
- 未打包任何科学计算/第三方 wheel（numpy、pandas 等几十 MB）；需要时装纯 Python wheel 或如实失败。
- 原 `pyodide-lock.json` 为 119,077 B，裁到 1,230 B：仅保留 `info` 与 `micropip` 条目。**原因**：micropip 遇到锁文件内已列出的包名会优先走 `loadPackage(name)` 从本地 `/pyodide/` 取 wheel；未随包发布的条目会导致假性“安装失败”。裁掉后这些包会正常回退到 PyPI 代理。
- micropip wheel 取自 Pyodide 官方 CDN（v314.0.8），SHA256 `e2d528...af6`，与锁文件完全一致。**注意**：PyPI 上同名 0.11.1 wheel 的 SHA256 是 `768de1...d3`，与锁文件不符，直接塞 PyPI 版本会触发 SRI 校验失败；必须用 CDN 版本。
- 大文件不会常驻堆：`LocalDshHost.MAX_CACHED_ASSET_BYTES = 1 MiB`，wasm/stdlib 不进静态缓存。

## 5. Kotlin 接入点（接线清单，未替你修改这些文件）

### 5.1 `InjectedScripts.kt`：注入页面脚本

在 `InjectedScripts.ALL` 的外层 IIFE 收尾前加一行：

```kotlin
        UiLayoutFix.SCRIPT + "\n" +
        ai.deepseek.dsh.android.host.PythonRuntimeScript.SCRIPT + "\n" +   // 新增
        "})();"
```

`PythonRuntimeScript.SCRIPT` 自带 IIFE 与幂等保护，重复注入不会覆盖已有实例。

### 5.2 `LocalDshHost.kt`：MIME

`mimeOf(path)` 增加（否则 `instantiateStreaming` 可能退回慢路径）：

```kotlin
        path.endsWith(".wasm") -> "application/wasm"
```

`.whl` / `.zip` 继续走 `application/octet-stream`，无需改动。

### 5.3 `LocalDshHost.kt`：PyPI 同源代理

在 `handle()` 的 `method == "GET" && path == "/api/webfetch"` 分支之后加入：

```kotlin
                        method == "GET" && path == "/api/pypi/raw" -> {
                            if (!requireLocalToken(s, headerValue("X-Dsh-Local-Token"))) return
                            servePypiProxy(s, parseQuery(rawPath)["url"], headerValue("Accept"))
                            return
                        }
```

新增方法（可放在 `serveWebFetch` 附近；**必须回传二进制原始字节**，不能像 webfetch 那样按 UTF-8 解码）：

```kotlin
    /** micropip 的 PyPI 下载走同源白名单代理；只放 pypi.org/simple 与 files.pythonhosted.org/packages。 */
    private fun servePypiProxy(socket: Socket, rawUrl: String?, accept: String?) {
        var current = try { java.net.URL(rawUrl ?: "") } catch (_: Exception) { null }
        fun allowed(u: java.net.URL?): Boolean {
            val h = u?.host?.lowercase() ?: return false
            return u.protocol == "https" &&
                ((h == "pypi.org" && u.path.startsWith("/simple/")) ||
                 (h == "files.pythonhosted.org" && u.path.startsWith("/packages/")))
        }
        if (!allowed(current)) {
            send(socket, 400, "application/json",
                JSONObject().put("ok", false).put("error", "invalid-pypi-url").toString().toByteArray(Charsets.UTF_8))
            return
        }
        var conn: java.net.HttpURLConnection? = null
        try {
            repeat(4) {
                conn = (current!!.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", accept?.takeIf { it.isNotBlank() } ?: "*/*")
                }
                val code = conn!!.responseCode
                if (code in 300..399) {
                    val next = conn!!.getHeaderField("Location")
                        ?.let { loc -> runCatching { java.net.URL(current, loc) }.getOrNull() }
                    conn!!.disconnect()
                    conn = null
                    if (next == null || !allowed(next)) throw IllegalArgumentException("redirect outside PyPI allowlist")
                    current = next
                    return@repeat
                }
                val bytes = (if (code in 200..299) conn!!.inputStream else conn!!.errorStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                val ct = conn!!.contentType ?: "application/octet-stream"
                send(socket, code, ct, bytes) // wheel 是二进制，禁止转 String
                return
            }
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "pypi redirect limit").toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "pypi proxy failed").toString().toByteArray(Charsets.UTF_8))
        } finally {
            conn?.disconnect()
        }
    }
```

要点：只接受本机 token；`instanceFollowRedirects=false` 且逐跳校验目标 host/path，避免开放重定向；wheel 原样透传字节。

### 5.4 `LocalDshHost.kt`：注册 `python.run`

紧挨 `devRuntime` 定义处新增：

```kotlin
    /** 真正 CPython/WASM 运行时；JS/dev_run 路径不变。 */
    private val pythonRuntime by lazy { PythonCompat(engine.exposedJsRuntime()) }
```

在 `respondRpc` 的 `dev.` 分支附近新增（不放进 `PUBLIC_RPCS`，继续受本机 token 门禁保护）：

```kotlin
            if (rpcMethod.startsWith("python.")) {
                val args = payload.optJSONObject("args") ?: payload
                return respondOk(socket, rpcId, pythonRuntime.handle(rpcMethod, args), keepAlive)
            }
```

## 6. 使用与可安装范围

模型侧调用：

```json
{"code": "import struct; print(struct.unpack('<I', b'\\x01\\x02\\x03\\x04'))"}
```

```python
import micropip
await micropip.install('six==1.17.0')
import six
print(six.__version__)
```

- **可安装**：纯 Python wheel（`py3-none-any` / `py2.py3-none-any`），经 `/api/pypi/raw` 代理从 PyPI 拉取。micropip 自带 vendored `packaging`，不依赖额外 wheel。
- **不可安装**：带 C 扩展 / 原生 ABI 的 wheel（numpy、pandas、cryptography 等），以及只能源码构建的 sdist。micropip 会返回 `Can't find a pure Python 3 wheel ...`，脚本以 `ok:false` + `PYTHON_EXCEPTION` 如实失败。
- 同一 Python 会话内安装的包在后续 `python_run` 调用中立即可用；应用进程重启后 MEMFS 丢失，需重装。
- Python 的 FS 是 WASM 内存 FS，**不是设备工作区**；要读写工作区请用 `device_fs_*` / `bash`，把数据作为 code 文本传入。

## 7. 验证结果

| 检查 | 结果 |
| --- | --- |
| `pnpm exec tsc -p packages/experimental/device-tools/tsconfig.json --noEmit --pretty false` | 通过（无输出） |
| `pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit --pretty false` | 通过（无输出） |
| `gradle.bat -p D:\dsh plus\android :app:compileDebugKotlin --offline --no-configuration-cache -x :app:checkDebugAarMetadata` | `BUILD SUCCESSFUL`，日志 `android/_compile_python_compat.log` |

`-x :app:checkDebugAarMetadata` 是本项目已知的 AGP 8.7.3 + Gradle 9.5 假报错规避项（见 `android/RUNTIME_ENV.md`），仅编译，未 assemble；按约定也没有跑 `build:artifacts` / `build-dsha.ps1`。真机 WebView 端到端验证留给你统一构建后进行。

额外运行时验证（临时 Node 24 测试台，非仓库文件）：

- `struct.unpack`、`print` → `stdout` 正确；`sys.stderr` 与异常 traceback → `stderr` 正确，异常返回 `ok:false / PYTHON_EXCEPTION`。
- 顶层 `await`（`async def f(): ...; r = await f()`）→ `result: "awaited"`。
- `loadPackage('micropip')` 加载 0.11.1 成功；模拟同源代理下 `await micropip.install('six==1.17.0')` 成功并 `import six` 打印 `1.17.0`。
- `await micropip.install('numpy==2.0.0')` 如实返回 `Can't find a pure Python 3 wheel ...`，没有伪成功。

## 8. 限制与注意事项

1. **首次加载较重**：约 13 MB 资源 + WASM 编译，建议在一次调用中批量完成 Python 工作；后续调用复用同一解释器。
2. **超时不可中断**：WASM 无法安全抢占 Python 执行。超时返回 `PYTHON_TIMEOUT`，后台代码可能仍在跑；后续调用需观察实际返回，不可假定已停止。
3. **输出上限**：stdout/stderr 各 200,000 字符；`JsRuntime.run` 还会把跨桥结果截断到 200,000 字符。超长输出会丢失尾部，需分批取数。
4. **未缓冲的半行 stdout** 可能要等换行才出现在 `batched` 回调里。
5. **无 shell `python3`**：`bash python3 ...` 仍然不存在；`python_run` 是新的独立执行通道，`AGENTS.md` 中“不要探测 python3”的规则不变。
6. **审批**：`python_run` 与 `dev_run` 一样不注册额外用户审批弹窗；权限来自本机 token + 设备权限模式菜单。
7. **页面依赖**：必须在 `InjectedScripts.ALL` 注入 `PythonRuntimeScript.SCRIPT`；未注入时 `PythonCompat` 明确返回 `PYTHON_BRIDGE_UNAVAILABLE`。
8. **WebView 要求**：需支持动态 `import()`（加载 `pyodide.asm.mjs`）与 WebAssembly；缺 `application/wasm` MIME 时 Pyodide 会退回非流式实例化，仍能运行但更慢。
9. **PyPI simple API v1.4** 会让 micropip 打印 `APIVersionWarning`；实测不影响解析与安装，stderr 中看到该告警不等于失败。
10. 代理只放行 `pypi.org/simple/*` 与 `files.pythonhosted.org/packages/*`；其它 index URL 或 arbitrary URL 不被代理，micropip 会如实失败。
