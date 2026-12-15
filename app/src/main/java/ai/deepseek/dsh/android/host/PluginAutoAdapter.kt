package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Arrays
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * npm 包名 → Android preview 可用的 VFS overlay + Cordis 挂载补丁。
 *
 * DSH 桌面端的「添加插件」走 `pluginManager/inspect` + `pluginManager/installBundle`
 * （见 `packages/boot/plugin-manager/lib/typert.remote-client.d.ts`），其实现依赖 pnpm、
 * profile 目录和 Node 进程，Android 设备上不可用。这里把同一入口收口到本项目：
 * 从 npm registry 读取包元数据与 tarball；公开 Git 仓库则把 `git+https` spec 映射为
 * GitHub / GitLab 的 HTTP 归档地址，无需 git 二进制。两条路径共用同一套设备适配检查，
 * 产出 webworker-runtime 能直接装载的 gzip/ustar overlay（条目位于 `node_modules/<包名>/` 与 `home/`）。
 *
 * 产物通过 `PluginOverlayStore` 的磁盘注册表暴露给 `/api/plugin-overlays`；
 * `preview.ts` 在 Worker 启动前把这些 URL 交给 `connectWorkerHost`，因此新装的插件
 * 需要重载页面/重启进程才会生效。本类不声称插件已激活：[install] 的 `activated`
 * 恒为 false，验证只能由页面侧 `window.__DSH_BOOT__.entries` 完成。
 */
class PluginAutoAdapter(
    private val context: Context,
    /** 每一行日志同时投递给 UI；DesktopBridge 把它转成 plugin.install.progress 事件。 */
    private val onProgress: ((String) -> Unit)? = null,
) {

    /** npm 包名（可带作用域与精确版本）；其它 spec 属于桌面 CLI，明确拒绝。 */
    private val packageSpec = Regex(
        """^(@[a-z0-9][a-z0-9._-]*/)?([a-z0-9][a-z0-9._-]*)(?:@([0-9][0-9a-z.+-]*))?$""",
        RegexOption.IGNORE_CASE,
    )
    /** 工作区插件的 manifest 名（或 --name 覆盖值）必须是可作为 VFS 目录名的 npm 包名。 */
    private val npmName = Regex(
        """^(@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val importFrom = Regex("""^\s*import\s+(.+?)\s+from\s*['"]([^'"]+)['"]\s*;?\s*$""")
    private val importBare = Regex("""^\s*import\s*['"]([^'"]+)['"]\s*;?\s*$""")
    private val exportDefault = Regex("""^\s*export\s+default\s+(.+?)\s*;?\s*$""")
    private val exportDeclaration = Regex("""^\s*export\s+(const|let|var|function|class|async\s+function)\s+(.+)$""")
    private val exportList = Regex("""^\s*export\s*\{([^}]*)\}\s*;?\s*$""")
    // 只匹配真正的模块说明符（带引号的 "node:fs" / 'node:timers'），
    // 避免把对象属性 `{ node: a }` 误判为 Node 内建引用（dsh-cost-meter 的 client bundle 即命中此例）。
    private val nodeBuiltin = Regex("""['"]node:([a-z_]+)""")
    /**
     * 只拦真正的 Electron 依赖（`require('electron')` / `from 'electron'`）。
     * `process.versions.electron` 只是运行环境探测：桌面插件用它决定要不要设
     * `ELECTRON_RUN_AS_NODE`，在 Worker 里取值恒为 undefined，不会让装载失败。
     */
    private val electronUse = Regex("""(?:require\s*\(\s*['"]electron['"]\s*\)|from\s*['"]electron['"])""")

    /**
     * Worker 已静态实现的 Node 内建；其余内建在 Worker 中不可用。
     * 本集合与已发布 Worker bundle（worker-By3pYygR.js 的 builtin 映射表）逐项对齐：
     * assert/assert/strict、async_hooks、buffer、child_process、console、crypto、
     * diagnostics_channel、dns/dns/promises、events、fs/fs/promises、http、http2、https、
     * module、net、os、path、perf_hooks、querystring、repl、sqlite、stream/stream/promises/
     * stream/web、string_decoder、timers/timers/promises、tls、tty、url、util/util/types、
     * vm、worker_threads、zlib。
     *
     * 这些模块在 Worker 中有可装载的降级 shim（个别调用点如 createServer 会按需抛
     * "not available"），插件通常把它们放在可选/桌面分支里；不应仅因声明了 import 就
     * 拒绝整个插件安装（此前 http/net 已按同一原则放行）。真正的不可用能力由插件
     * 自身 catch 或报告降级，而不是在安装期制造假阴性。
     */
    private val workerBuiltins = setOf(
        "assert", "async_hooks", "buffer", "child_process", "console", "crypto", "diagnostics_channel",
        "dns", "events", "fs", "http", "http2", "https", "module", "net", "os", "path", "perf_hooks",
        "process", "punycode", "querystring", "repl", "sqlite", "stream", "string_decoder", "timers",
        "tls", "tty", "url", "util", "vm", "worker_threads", "zlib",
    )

    /** 明确不能在 WebView Worker 中工作的宿主/原生依赖；只拦明显项，不做启发式猜测。 */
    private val desktopDependencies = setOf(
        "electron", "electron-store", "electron-builder", "electron-updater", "electron-log", "electron-is-dev",
        "@electron/remote", "node-gyp", "node-gyp-build", "prebuild-install", "bindings", "nan",
        "ffi-napi", "ref-napi", "better-sqlite3", "sqlite3", "sharp", "canvas", "koffi", "usb",
        "serialport", "node-pty", "keytar", "leveldown", "rocksdb", "oracledb",
    )

    private data class Spec(val name: String, val version: String?)

    /**
     * 公开 Git 仓库的安装地址。设备上没有 git 二进制，只有 HTTP：因此只接受能映射成
     * 归档下载 URL 的 https 仓库，ref 为 fragment 里 pin 的 commit（或默认分支 HEAD）。
     */
    private data class GitSource(
        val host: String,
        val owner: String,
        val repo: String,
        val ref: String,
        val directory: String?,
        val tarball: String,
    )

    private val gitHttpsSpec = Regex(
        """^(?:git\+)?https://([^/]+)/(.+?)(?:\.git)?/?(?:#(.*))?$""", RegexOption.IGNORE_CASE,
    )
    private val gitSshSpec = Regex(
        """^(?:git\+ssh://)?git@([^/:]+)[:/](.+?)(?:\.git)?/?(?:#(.*))?$""", RegexOption.IGNORE_CASE,
    )
    private val gitShortSpec = Regex(
        """^(?:github|gitlab):([^/]+)/(.+?)(?:\.git)?/?(?:#(.*))?$""", RegexOption.IGNORE_CASE,
    )
    /** fragment 里的 ref：精确 SHA 或简单分支/标签名；`path:` 指向仓库内的子目录。 */
    private val gitRef = Regex("""^[0-9A-Za-z][0-9A-Za-z._-]*$""")

    /**
     * 把市场的 `git+https://host/owner/repo.git#<commit>[&path:/dir]` 解析为 HTTP 归档地址。
     * 支持 GitHub、GitLab.com 及 host shorthand / scp 形式；其它主机明确拒绝，不猜归档 URL。
     * @param raw - 未经修改的 install spec。
     * @returns 解析结果，或 null 表示这不是 Git spec。
     */
    private fun parseGitSpec(raw: String): GitSource? {
        val spec = raw.trim()
        val matched = gitHttpsSpec.matchEntire(spec)
            ?: gitSshSpec.matchEntire(spec)
            ?: gitShortSpec.matchEntire(spec)
            ?: return null
        val host = matched.groupValues[1].lowercase(Locale.ROOT).let {
            if (it == "github.com" || it == "gitlab.com") it
            else if (spec.startsWith("github:", true)) "github.com"
            else if (spec.startsWith("gitlab:", true)) "gitlab.com"
            else fail("unsupported-host", "设备端只支持 github.com / gitlab.com 的公开 Git 仓库：$spec")
        }
        val shorthand = spec.startsWith("github:", true) || spec.startsWith("gitlab:", true)
        val pathPart = if (shorthand) "${matched.groupValues[1]}/${matched.groupValues[2]}" else matched.groupValues[2]
        val parts = pathPart.trim('/').split('/')
        val repo = parts.lastOrNull()?.removeSuffix(".git").orEmpty()
        val owner = parts.dropLast(1).joinToString("/")
        if (owner.isBlank() || repo.isBlank()) {
            fail("invalid-spec", "Git 仓库地址需要 owner/repo：$spec")
        }
        val parameters = matched.groupValues[3].split('&').filter { it.isNotBlank() }
        val directory = parameters.firstOrNull { it.startsWith("path:") }
            ?.removePrefix("path:")?.trim('/')?.takeIf { it.isNotBlank() }
        val ref = parameters.firstOrNull { !it.startsWith("path:") }?.trim().orEmpty()
            .ifBlank { "HEAD" }
        if (!gitRef.matches(ref)) {
            fail("invalid-spec", "Git 引用只允许 commit 或简单分支/标签名：$ref")
        }
        val archive = when (host) {
            "github.com" -> "https://codeload.github.com/$owner/$repo/tar.gz/$ref"
            "gitlab.com" -> "https://gitlab.com/$owner/$repo/-/archive/$ref/$repo-$ref.tar.gz"
            else -> fail("unsupported-host", "没有该 Git 主机的归档下载规则：$host")
        }
        return GitSource(host, owner, repo, ref, directory, archive)
    }

    /**
     * 设备端 inspect：Git spec 的归档地址与版本可静态推导，不下载、不落盘。
     * @returns 与 [check] 同形的结果，或 null 表示 spec 不是 Git 形式。
     */
    fun gitInspection(spec: String): JSONObject? {
        val git = parseGitSpec(spec) ?: return null
        val plugin = JSONObject()
            .put("spec", spec.trim())
            .put("name", git.repo)
            .put("version", git.ref)
            .put("tarball", git.tarball)
        return ok(
            plugin,
            JSONObject().put("dryRun", true).put("host", git.host).put("archive", git.tarball),
            "公开 Git 仓库可走 HTTP 归档安装；未下载、未落盘",
        )
    }

    /** 把适配器的安装结果映射成插件页期望的 ChangeResult（设备侧 overlay 需重载后激活）。 */
    fun asChangeResult(result: JSONObject): JSONObject {
        val plugin = result.optJSONObject("plugin") ?: JSONObject()
        val name = plugin.optString("name")
        val version = plugin.optString("version")
        val error = result.optJSONObject("error")
        if (!result.optBoolean("ok") || error != null) {
            return JSONObject()
                .put("changed", false)
                .put("application", "failed")
                .put("stage", "install")
                .put("target", name)
                .put("error", JSONObject()
                    .put("code", "operation-error")
                    .put("diagnostic", error?.optString("message").orEmpty().ifBlank { result.optString("message") }))
        }
        val adaptation = result.optJSONObject("adaptation") ?: JSONObject()
        val warnings = ArrayList<String>()
        adaptation.optJSONArray("warnings")?.let { array ->
            for (i in 0 until array.length()) warnings += array.optString(i)
        }
        return JSONObject()
            .put("changed", true)
            .put("application", "restart-required")
            .put("restartReason", "host-module")
            .put("stage", "install")
            .put("target", name)
            .put("bundle", name)
            .put("version", version)
            .put("warnings", org.json.JSONArray(warnings))
            .put("packageResult", JSONObject()
                .put("exitCode", 0)
                .put("output", result.optString("message"))
                .put("truncated", false)
                .put("logPath", result.optString("logPath").ifBlank { "" }))
    }

    // ---------------------------------------------------------------- 设备端 plugin-manager RPC

    /**
     * 设备端接管 DSH 原生 plugin-manager 的两个 RPC（`pluginManager/inspect`、
     * `pluginManager/installBundle`）。
     *
     * Worker 里没有 pnpm / git / execa：桌面链路在 `runProfilePnpm` 里就会失败。设备侧三种
     * spec 都有适配——registry 与 Git 走 [install]（npm registry tarball / GitHub·GitLab 的
     * HTTP 归档），本地目录走 [installFromWorkspace]。
     *
     * 返回值严格对齐 DSH 的 `PluginSpecInspection` / `ChangeResult`：Worker 侧
     * `device-bridge.ts` 会按这两个形状校验，读不懂一律按失败处理，因此这里不伪造成功。
     */
    fun deviceManagerRpc(method: String, spec: String, args: JSONObject): JSONObject {
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) return inspectionRefusal("invalid-spec", "spec 不能为空")
        return when (method) {
            "pluginManager/inspect" -> deviceInspect(trimmed)
            "pluginManager/installBundle" -> deviceInstall(trimmed, args)
            else -> inspectionRefusal("unknown", "设备端不处理方法 $method")
        }
    }

    /** 本地目录 spec：`file:` / `link:` 前缀或绝对路径（Worker 侧的 `/dsh/workspace/...` 也算）。 */
    private fun pathSpecOf(spec: String): String? {
        val stripped = spec.removePrefix("file:").removePrefix("link:")
        return if (stripped != spec || stripped.startsWith("/")) stripped else null
    }

    private fun inspectionRefusal(problem: String, reason: String): JSONObject = JSONObject()
        .put("status", "refused")
        .put("problem", problem)
        .put("reason", reason)

    /** 适配器失败码 → DSH 的 PluginInspectProblem；不认识的码一律 unknown，不猜。 */
    private fun inspectProblem(code: String): String = when (code) {
        "invalid-spec", "invalid-name", "invalid-path", "path-invalid", "path-outside-workspace",
        "workspace-not-selected", "workspace-not-file-backed", "workspace-unavailable", "not-a-directory" -> "invalid-spec"
        "not-found" -> "not-found"
        "network", "timeout" -> "network"
        "invalid-manifest", "invalid-package" -> "not-a-package"
        else -> "unknown"
    }

    /** 只读检查：目录读 manifest，Git 推导归档，registry 查元数据；都不下载、不落盘。 */
    private fun deviceInspect(spec: String): JSONObject {
        val path = pathSpecOf(spec)
        if (path != null) {
            val dir = try {
                resolveWorkspacePluginDir(path)
            } catch (e: AdapterException) {
                return inspectionRefusal(inspectProblem(e.failureCode), e.message ?: "路径解析失败")
            }
            val manifestFile = File(dir, "package.json")
            if (!manifestFile.isFile) return inspectionRefusal("not-a-package", "目录没有 package.json：$path")
            val manifest = try {
                JSONObject(manifestFile.readText(Charsets.UTF_8))
            } catch (t: Throwable) {
                return inspectionRefusal("not-a-package", "package.json 不是合法 JSON：${t.message ?: t.javaClass.simpleName}")
            }
            val patch = manifest.optJSONObject("dsh")?.optJSONObject("bundle")?.optString("patch").orEmpty()
            return JSONObject()
                .put("status", "accepted")
                .put("kind", "path")
                .put("name", manifest.optString("name").ifBlank { dir.name })
                .put("version", manifest.optString("version").ifBlank { JSONObject.NULL })
                .put("description", manifest.optString("description", ""))
                .put("bundle", patch.isNotBlank())
                .put("registry", JSONObject.NULL)
        }
        val git = try {
            parseGitSpec(spec)
        } catch (e: AdapterException) {
            return inspectionRefusal(inspectProblem(e.failureCode), e.message ?: "Git spec 解析失败")
        }
        if (git != null) {
            return JSONObject()
                .put("status", "accepted")
                .put("kind", "git")
                .put("name", git.repo)
                .put("version", git.ref)
                .put("bundle", JSONObject.NULL)
                .put("registry", JSONObject.NULL)
                .put("host", git.host)
        }
        val checked = check(spec)
        val plugin = checked.optJSONObject("plugin") ?: JSONObject()
        val error = checked.optJSONObject("error")
        if (!checked.optBoolean("ok") || error != null) {
            return inspectionRefusal(
                inspectProblem(error?.optString("code").orEmpty()),
                error?.optString("message").orEmpty().ifBlank { checked.optString("message") },
            )
        }
        val rawBundle = plugin.opt("bundle")
        return JSONObject()
            .put("status", "accepted")
            .put("kind", "registry")
            .put("name", plugin.optString("name"))
            .put("version", plugin.optString("version"))
            .put("description", plugin.optString("description", ""))
            .put("bundle", if (rawBundle is String && rawBundle.isNotBlank()) true else JSONObject.NULL)
            .put("registry", JSONObject.NULL)
    }

    /** 安装：目录走工作区安装，其余走 registry / Git 归档；结果统一映射成 ChangeResult。 */
    private fun deviceInstall(spec: String, args: JSONObject): JSONObject {
        val path = pathSpecOf(spec)
        val result = if (path != null) {
            installFromWorkspace(path, JSONObject().put("name", args.optString("name")))
        } else {
            install(spec, args)
        }
        return asChangeResult(result)
    }

    private class AdapterException(
        val failureCode: String,
        message: String,
        val plugin: JSONObject = JSONObject(),
    ) : Exception(message)

    /**
     * 只读检查：解析 spec、读取 registry 元数据并给出适配判断，不下载、不落盘。
     * 返回结果与 [install] 同形，`activated` 为 false。
     */
    fun check(spec: String): JSONObject {
        val git = try {
            parseGitSpec(spec)
        } catch (e: AdapterException) {
            return failure(e.failureCode, e.message ?: "Git spec 解析失败")
        }
        if (git != null) {
            val log = ProgressLog("check", spec)
            log.step("收到 Git spec：$spec；归档：${git.tarball}")
            log.step("不下载、不落盘；安装时走 HTTP 归档适配")
            return log.finish(gitInspection(spec) ?: failure("invalid-spec", "Git spec 解析失败"))
        }
        return checkNpm(spec)
    }

    private fun checkNpm(spec: String): JSONObject {
        val log = ProgressLog("check", spec)
        log.step("收到检查请求：$spec")
        val result = try {
            val parsed = parseSpec(spec)
            log.step("包名校验通过：${parsed.name}${parsed.version?.let { "@$it" } ?: ""}")
            val registry = resolveRegistry(null)
            log.step("查询 registry：$registry")
            val metadata = fetchMetadata(registry, parsed.name)
            val (version, info) = selectVersion(metadata, parsed.version)
            val tarball = info.optJSONObject("dist")?.optString("tarball").orEmpty()
            log.step("命中版本：$version；来源：$tarball")
            val manifest = info.optJSONObject("dsh") ?: JSONObject()
            val bundle = manifest.optJSONObject("bundle") ?: JSONObject()
            val inspection = JSONObject()
                .put("name", parsed.name)
                .put("version", version)
                .put("description", metadata.optString("description", ""))
                .put("tarball", tarball)
                .put("bundle", bundle.optString("patch", "").ifBlank { null } ?: JSONObject.NULL)
            val problem = checkMetadata(manifest)
            if (problem != null) {
                log.step("适配检查未通过：$problem")
                failure("unsupported", problem, inspection)
            } else {
                log.step("适配检查通过：未下载、未落盘；Worker 激活仍需重载页面验证")
                ok(inspection, JSONObject().put("dryRun", true), "仅检查，未安装；Worker 激活仍需重载页面验证")
            }
        } catch (e: AdapterException) {
            log.step("检查失败：${e.message}")
            failure(e.failureCode, e.message ?: "检查失败", e.plugin)
        } catch (t: Throwable) {
            log.step("检查失败：${t.message ?: t.javaClass.simpleName}")
            failure("error", "检查失败：${t.message ?: t.javaClass.simpleName}")
        }
        return log.finish(result)
    }

    /**
     * 安装一个 npm 包并生成 overlay。始终返回结构化结果；任何失败都写 `error`，
     * 并把 `ok` / `activated` 置为 false，绝不把「文件已落盘」冒充「插件已激活」。
     * 每一步同步追加到 `/dsh/workspace/.dsh-plugin-install/<包名>/progress.md`，
     * 并逐行通过 [onProgress] 投递给安装 UI。
     */
    fun install(spec: String, options: JSONObject = JSONObject()): JSONObject {
        val git = try {
            parseGitSpec(spec)
        } catch (e: AdapterException) {
            return failure(e.failureCode, e.message ?: "Git spec 解析失败")
        }
        if (git != null) return installGit(spec, git, options)
        return installNpm(spec, options)
    }

    /**
     * 公开 Git 仓库的设备安装：下载 codeload / GitLab 归档，沿用 npm 包同一套适配流水线。
     * 私有仓库、归档 host 不支持、包内声明原生模块或适配失败都按原规则拒绝，不伪造成功。
     */
    private fun installGit(spec: String, git: GitSource, options: JSONObject): JSONObject {
        val log = ProgressLog("install", spec)
        log.step("收到 Git spec：$spec")
        val plugin = JSONObject()
            .put("spec", spec.trim())
            .put("version", git.ref)
            .put("gitHost", git.host)
            .put("gitOwner", git.owner)
            .put("gitRepo", git.repo)
            .put("tarball", git.tarball)
        val result = try {
            log.step("下载公开仓库归档：${git.tarball}")
            val temp = downloadToFile(git.tarball, MAX_TARBALL_BYTES)
            log.step("下载完成：${temp.length()} 字节")
            val extracted = try {
                extractTarGzStream(java.io.FileInputStream(temp))
            } finally {
                temp.delete()
            }
            val rooted = stripArchiveRoot(extracted)
            val archive = git.directory?.let { dir ->
                val prefix = "$dir/"
                LinkedHashMap<String, ByteArray>().apply {
                    for ((path, bytes) in rooted) if (path.startsWith(prefix)) put(path.removePrefix(prefix), bytes)
                }
            } ?: rooted
            if (archive.isEmpty()) fail("invalid-package", "Git 归档中没有可适配的 package.json / *.js")
            log.step("解包完成：${archive.size} 个候选文件${git.directory?.let { "（子目录 $it）" } ?: ""}")

            // GitHub/GitLab 归档的顶层目录名随 ref 变化，stripArchiveRoot 的"单一根"判定在
            // 归档同时含根级文件时可能不剥离，package.json 会落在 <repo>-<ref>/package.json。
            // 也可能仓库把插件放在子目录（packages/x、plugins/x）。统一在所有路径里找最浅的
            // package.json，并以它所在目录为根重排 archive，保证后续适配拿到正确的相对路径。
            val pkgJsonPaths = archive.keys
                .filter { it == "package.json" || it.endsWith("/package.json") }
            if (pkgJsonPaths.isEmpty()) fail("invalid-package", "Git 仓库缺少 package.json，无法确定挂载包名")
            // 多包仓库（如 MemOS 的 apps/*）里只有一个 package.json 声明 dsh.bundle 才是真正的
            // DSH 插件；不能只按路径最浅选（那样会选中普通工具包）。优先 dsh 字段，其次最浅。
            fun hasDsh(path: String): Boolean = try {
                JSONObject(String(archive[path]!!, Charsets.UTF_8)).has("dsh")
            } catch (_: Throwable) { false }
            val manifestPath = pkgJsonPaths.filter(::hasDsh).minByOrNull { it.count { c -> c == '/' } }
                ?: pkgJsonPaths.minByOrNull { it.count { c -> c == '/' } }
                ?: fail("invalid-package", "Git 仓库缺少 package.json，无法确定挂载包名")
            log.step("选用插件清单：$manifestPath${if (hasDsh(manifestPath)) "（含 dsh.bundle）" else ""}")
            val pkgBase = if (manifestPath == "package.json") "" else manifestPath.removeSuffix("package.json")
            val normalized = if (pkgBase.isEmpty()) archive else LinkedHashMap<String, ByteArray>().apply {
                for ((path, bytes) in archive) {
                    if (path.startsWith(pkgBase)) put(path.removePrefix(pkgBase), bytes)
                }
            }
            val embedded = normalized["package.json"]?.let { JSONObject(String(it, Charsets.UTF_8)) }
                ?: fail("invalid-package", "Git 仓库缺少 package.json，无法确定挂载包名")
            val name = embedded.optString("name").ifBlank { git.repo }
            if (!npmName.matches(name)) fail("invalid-spec", "Git 仓库 package.json 的包名不是合法 npm 包名：$name")
            plugin.put("name", name)
            plugin.put("description", embedded.optString("description", ""))
            val warnings = JSONArray()
            val problem = checkMetadata(embedded, warnings)
            if (problem != null) {
                log.step("元数据适配检查未通过：$problem")
                fail("unsupported", problem, plugin)
            }
            log.step("元数据适配检查通过：原生/Electron 依赖与构建脚本已按通用规则剥离降级")
            adaptAndRegister(
                normalized, name, git.ref, git.tarball, DEFAULT_REGISTRY, embedded, plugin, warnings, log,
            )
        } catch (e: AdapterException) {
            log.step("安装失败：${e.message}")
            failure(e.failureCode, e.message ?: "安装失败", if (e.plugin.length() == 0) plugin else e.plugin)
        } catch (t: Throwable) {
            val detail = "${t.message ?: t.javaClass.simpleName} @ ${t.stackTrace.firstOrNull()?.toString().orEmpty()}"
            log.step("安装失败：$detail")
            failure("error", "安装失败：$detail", plugin)
        }
        return log.finish(result)
    }

    /** GitHub / GitLab 归档多一层 `<repo>-<ref>/`；与 npm 的 `package/` 一样在适配前剥掉。 */
    private fun stripArchiveRoot(archive: Map<String, ByteArray>): Map<String, ByteArray> {
        val roots = archive.keys.mapNotNull { path -> path.takeIf { it.contains('/') }?.substringBefore('/') }.toSet()
        if (roots.size != 1 || roots.single() == "package") return archive
        val root = roots.single() + "/"
        val stripped = LinkedHashMap<String, ByteArray>()
        for ((path, bytes) in archive) {
            val rest = if (path.startsWith(root)) path.removePrefix(root) else path
            if (rest.isNotBlank()) stripped[rest] = bytes
        }
        return stripped
    }

    private fun installNpm(spec: String, options: JSONObject = JSONObject()): JSONObject {
        val log = ProgressLog("install", spec)
        log.step("收到包名：$spec")
        val result = try {
            val parsed = parseSpec(spec)
            log.step("包名校验通过：${parsed.name}${parsed.version?.let { "@$it" } ?: ""}")
            val registry = resolveRegistry(options.optString("registry").ifBlank { null })
            log.step("查询 registry：$registry")
            val metadata = fetchMetadata(registry, parsed.name)
            val (version, info) = selectVersion(metadata, parsed.version)
            val tarball = info.optJSONObject("dist")?.optString("tarball").orEmpty()
            log.step("下载源：$tarball（版本 $version）")
            val manifest = info.optJSONObject("dsh") ?: JSONObject()
            val plugin = JSONObject()
                .put("spec", spec.trim())
                .put("name", parsed.name)
                .put("version", version)
                .put("description", metadata.optString("description", ""))
                .put("tarball", tarball)
                .put("registry", registry)

            val warnings = JSONArray()
            val metadataProblem = checkMetadata(manifest, warnings)
            if (metadataProblem != null) {
                log.step("元数据适配检查未通过：$metadataProblem")
                fail("unsupported", metadataProblem, plugin)
            }
            log.step("元数据适配检查通过：原生/Electron 依赖与构建脚本已按通用规则剥离降级")

            // 流式下载到临时文件并流式解压：大 tarball 不整体进堆，避免 256MB 设备 OOM。
            val temp = downloadToFile(tarball, MAX_TARBALL_BYTES)
            log.step("下载完成：${temp.length()} 字节")
            val archive = try {
                extractTarGzStream(java.io.FileInputStream(temp))
            } finally {
                temp.delete()
            }
            if (archive.isEmpty()) fail("invalid-package", "tarball 中没有可适配的 package.json / *.js / cordis.patch.yml")
            log.step("解包完成：${archive.size} 个候选文件")

            val embeddedManifest = archive["package.json"]?.let { JSONObject(String(it, Charsets.UTF_8)) }
            val embeddedProblem = checkMetadata(embeddedManifest ?: manifest, warnings)
            if (embeddedProblem != null) {
                log.step("包内 manifest 适配检查未通过：$embeddedProblem")
                fail("unsupported", embeddedProblem, plugin)
            }
            adaptAndRegister(
                archive, parsed.name, version, tarball, registry, embeddedManifest ?: manifest,
                plugin, warnings, log,
            )
        } catch (e: AdapterException) {
            log.step("安装失败：${e.message}")
            failure(e.failureCode, e.message ?: "安装失败", e.plugin)
        } catch (t: Throwable) {
            val detail = "${t.message ?: t.javaClass.simpleName} @ ${t.stackTrace.firstOrNull()?.toString().orEmpty()}"
            log.step("安装失败：$detail")
            failure("error", "安装失败：$detail")
        }
        return log.finish(result)
    }

    /**
     * npm 包与 Git 仓库共用的适配/注册编排：源码改写、依赖闭包、home patch 与 overlay 落盘。
     * 任一步失败都抛出 AdapterException，由调用方写成结构化失败结果。
     */
    private fun adaptAndRegister(
        archive: Map<String, ByteArray>,
        name: String,
        version: String,
        tarball: String,
        registry: String,
        checkManifest: JSONObject,
        plugin: JSONObject,
        warnings: JSONArray,
        log: ProgressLog,
    ): JSONObject {
        val nativeFile = archive.keys.firstOrNull { it.endsWith(".node") || it.endsWith(".so") || it.endsWith(".dll") }
        if (nativeFile != null) {
            log.step("发现原生二进制模块：$nativeFile")
            fail("unsupported", "插件包含原生二进制模块 $nativeFile，WebView Worker 无法装载", plugin)
        }
        val sourceProblem = checkJsSources(archive, warnings)
        if (sourceProblem != null) {
            log.step("源码适配检查未通过：$sourceProblem")
            fail("unsupported", sourceProblem, plugin)
        }
        log.step("源码适配检查通过：Electron/未实现内建引用已登记警告，交由通用管线 stub")

        collectCompatWarnings(checkManifest, archive, warnings, log)

        val adapted = adaptSources(archive, name, warnings, log)
        val files = LinkedHashMap(adapted.files)
        val lowered = adapted.loweredFiles
        // bundle/父子包插件的兄弟包不在单个归档里，从 registry 补齐闭包；
        // 补不齐的如实记 warning，不生成空壳 insert。
        val initialAvailable = overlayPackageNames(files.keys) + baseImagePackages()
        val closure = resolveNpmClosure(checkManifest, name, registry, initialAvailable, warnings, log)
        files.putAll(closure.files)
        for (entry in files.keys) {
            if (entry.toByteArray(Charsets.UTF_8).size > 255) {
                fail("path-too-long", "VFS 条目路径超过 ustar 限制：$entry")
            }
        }
        if (!files.containsKey("node_modules/$name/package.json")) {
            fail("invalid-package", "归档缺少 package.json，无法按包名挂载")
        }
        log.step("overlay 条目准备完成：${files.size} 个文件，降级 ${lowered.length()} 个")

        val available = overlayPackageNames(files.keys) + baseImagePackages()
        val patchInfo = buildHomePatch(name, archive, warnings, available)
        files["home/cordis.patch.yml"] = patchInfo.first.toByteArray(Charsets.UTF_8)
        log.step("生成 home/cordis.patch.yml：来源=${patchInfo.second}，挂载行=${patchInfo.third}")
        for (w in 0 until warnings.length()) log.step("警告：${warnings.optString(w)}")

        val id = overlayId(name, version)
        val installed = registerOverlayStream(id, name, tarball, files)
        log.step("overlay 已注册：id=$id，${installed.length()} 字节，路径=${installed.absolutePath}")
        log.step("激活结果：待重载页面；请用 window.__DSH_BOOT__.entries 验证，Kotlin 侧不声称已激活")

        val adaptation = JSONObject()
            .put("overlayId", id)
            .put("overlayPath", installed.absolutePath)
            .put("overlayBytes", installed.length())
            .put("files", files.size)
            .put("loweredFiles", lowered)
            .put("rewriteCounts", adapted.rewriteCounts)
            .put("warnings", warnings)
            .put("dependencyClosure", JSONObject()
                .put("resolved", JSONArray(closure.resolved))
                .put("missing", JSONArray(closure.missing)))
            .put("patchSource", patchInfo.second)
            .put("patchRows", patchInfo.third)
            .put("restartRequired", true)
            .put(
                "note",
                "overlay 经 /api/plugin-overlays 在 Worker 启动前装载；请重载页面后再用 " +
                    "window.__DSH_BOOT__.entries 验证。Kotlin 侧不能证明 Cordis 插件已激活。",
            )
        return ok(plugin, adaptation, "已生成并注册 overlay（id=$id），等待重载页面激活")
    }

    /**
     * 供 LocalDshHost 拦截 DSH 原生 RPC 时调用（主 agent 集成，见 REPORT.md）。
     * 返回的是本项目的结构化结果，不是 DSH ChangeResult / PluginSpecInspection。
     */
    fun handleDshRpc(method: String, args: JSONObject): JSONObject {
        val spec = args.optString("spec").ifBlank { args.optString("packageName") }
        return when (method) {
            "pluginManager/inspect" -> check(spec)
            "pluginManager/installBundle" -> install(spec, JSONObject().put("registry", args.optString("registry")))
            else -> failure("unsupported-rpc", "PluginAutoAdapter 不处理方法 $method")
        }
    }

    // ---------------------------------------------------------------- 本地工作区插件

    /**
     * 从 AI 写在工作区的插件目录安装。路径接受三种写法：
     * `/dsh/workspace/plugins/foo`（Worker 侧虚拟路径）、工作区相对路径 `plugins/foo`、
     * 或 SAF 工作区内的绝对路径 `/storage/emulated/0/...`。三者都会 canonical 化并
     * 限制在 SAF 选定目录内；越界、SAF URI 工作区、原生模块和损坏 manifest 一律失败。
     *
     * 成功返回与 [install] 同形的结构，并额外带顶层 `id` / `name`。`activated` 恒为
     * false：文件落盘不等于 Worker 中的 Cordis 插件已激活，必须重载页面后验证。
     */
    fun installFromWorkspace(path: String, options: JSONObject = JSONObject()): JSONObject {
        val target = try {
            resolveWorkspacePluginDir(path)
        } catch (e: AdapterException) {
            return failure(e.failureCode, e.message ?: "工作区路径解析失败")
        }
        return installFromWorkspace(target, options)
    }

    /** 直接按目录安装；仍复核 canonical 路径必须在 SAF 工作区内。 */
    fun installFromWorkspace(pluginDir: File, options: JSONObject = JSONObject()): JSONObject {
        val log = ProgressLog("install-local", pluginDir.absolutePath)
        log.step("收到本地插件目录：${pluginDir.absolutePath}")
        val result = try {
            val root = workspaceRoot()
            val target = canonicalInside(pluginDir, root)
                ?: fail("path-outside-workspace", "路径越出 SAF 工作区：${pluginDir.absolutePath}")
            if (!target.isDirectory) fail("not-a-directory", "插件路径不是目录：${target.absolutePath}")

            val archive = readWorkspaceFiles(target, root, log)
            if (archive.isEmpty()) {
                fail("invalid-package", "插件目录没有可打包的 package.json / *.js / cordis.patch.yml")
            }
            val manifestBytes = archive["package.json"]
                ?: fail("invalid-package", "插件目录缺少 package.json，无法按包名挂载")
            val manifest = try {
                JSONObject(String(manifestBytes, Charsets.UTF_8))
            } catch (t: Throwable) {
                fail("invalid-manifest", "package.json 不是合法 JSON：${t.message ?: t.javaClass.simpleName}")
            }
            val rawName = options.optString("name").ifBlank { manifest.optString("name") }.ifBlank { target.name }
            if (!npmName.matches(rawName)) {
                fail("invalid-name", "插件包名不合法：$rawName（需为 npm 包名，例如 ai-local-plugin 或 @scope/name）")
            }
            val name = rawName
            val version = manifest.optString("version").ifBlank { "0.0.0-local" }
            val relative = target.toRelativeString(root).replace(File.separatorChar, '/')
            val plugin = JSONObject()
                .put("name", name)
                .put("version", version)
                .put("source", "workspace")
                .put("path", "/dsh/workspace/$relative")
                .put("absolutePath", target.absolutePath)

            val warnings = JSONArray()
            if (File(target, "node_modules").isDirectory) {
                warnings.put("插件目录含 node_modules：扫描时不整包打包，仅按 manifest dependencies 解析同名兄弟包；" +
                    "未识别的包不会进入 overlay")
            }
            val metadataProblem = checkMetadata(manifest, warnings)
            if (metadataProblem != null) {
                log.step("manifest 适配检查未通过：$metadataProblem")
                fail("unsupported", metadataProblem, plugin)
            }
            val nativeFile = archive.keys.firstOrNull {
                it.endsWith(".node") || it.endsWith(".so") || it.endsWith(".dll") || it.endsWith(".dylib")
            }
            if (nativeFile != null) {
                log.step("发现原生二进制模块：$nativeFile")
                fail("unsupported", "插件包含原生二进制模块 $nativeFile，WebView Worker 无法装载", plugin)
            }
            val sourceProblem = checkJsSources(archive, warnings)
            if (sourceProblem != null) {
                log.step("源码适配检查未通过：$sourceProblem")
                fail("unsupported", sourceProblem, plugin)
            }
            log.step("manifest 与源码适配检查通过：原生/Electron 依赖与未实现内建已登记警告交由通用管线降级")

            collectCompatWarnings(manifest, archive, warnings, log)

            // 与 npm 安装路径共用同一编排；本地安装从插件目录旁的兄弟包补依赖闭包。
            val adapted = adaptSources(archive, name, warnings, log)
            val files = LinkedHashMap(adapted.files)
            val lowered = adapted.loweredFiles
            val initialAvailable = overlayPackageNames(files.keys) + baseImagePackages()
            val closure = resolveWorkspaceClosure(target, root, manifest, initialAvailable, warnings, log)
            files.putAll(closure.files)
            for (entry in files.keys) {
                if (entry.toByteArray(Charsets.UTF_8).size > 255) {
                    fail("path-too-long", "VFS 条目路径超过 ustar 限制：$entry", plugin)
                }
            }
            if (!files.containsKey("node_modules/$name/package.json")) {
                fail("invalid-package", "插件缺少 package.json，无法按包名挂载", plugin)
            }
            log.step("overlay 条目准备完成：${files.size} 个文件，降级 ${lowered.length()} 个")

            val available = overlayPackageNames(files.keys) + baseImagePackages()
            val patchInfo = buildHomePatch(name, archive, warnings, available)
            files["home/cordis.patch.yml"] = patchInfo.first.toByteArray(Charsets.UTF_8)
            log.step("生成 home/cordis.patch.yml：来源=${patchInfo.second}，挂载行=${patchInfo.third}")
            for (w in 0 until warnings.length()) log.step("警告：${warnings.optString(w)}")

            val id = localOverlayId(name, version)
            val installed = registerOverlayStream(id, name, "workspace:${plugin.optString("path")}", files)
            log.step("overlay 已注册：id=$id，${installed.length()} 字节，路径=${installed.absolutePath}")
            log.step("激活结果：待重载页面；请用 window.__DSH_BOOT__.entries 验证，Kotlin 侧不声称已激活")

            val adaptation = JSONObject()
                .put("id", id)
                .put("overlayId", id)
                .put("overlayPath", installed.absolutePath)
                .put("overlayBytes", installed.length())
                .put("files", files.size)
                .put("loweredFiles", lowered)
                .put("rewriteCounts", adapted.rewriteCounts)
                .put("warnings", warnings)
                .put("dependencyClosure", JSONObject()
                    .put("resolved", JSONArray(closure.resolved))
                    .put("missing", JSONArray(closure.missing)))
                .put("patchSource", patchInfo.second)
                .put("patchRows", patchInfo.third)
                .put("restartRequired", true)
                .put(
                    "note",
                    "overlay 经 /api/plugin-overlays 在 Worker 启动前装载；请重载页面后检查 " +
                        "window.__DSH_BOOT__.entries。Kotlin 侧不能证明 Cordis 插件已激活。",
                )
            ok(plugin, adaptation, "已安装本地插件 $name（id=$id），等待重载页面激活")
                .put("id", id)
                .put("name", name)
        } catch (e: AdapterException) {
            log.step("安装失败：${e.message}")
            failure(e.failureCode, e.message ?: "安装失败", e.plugin)
        } catch (t: Throwable) {
            val detail = "${t.message ?: t.javaClass.simpleName} @ ${t.stackTrace.firstOrNull()?.toString().orEmpty()}"
            log.step("安装失败：$detail")
            failure("error", "安装失败：$detail")
        }
        return log.finish(result)
    }

    /** SAF 选定的真实工作区根；content:// 与不可访问目录不能直接按 File 读取。 */
    private fun workspaceRoot(): File {
        val selected = DirectoryPicker.selectedPath()?.trim()
            ?: fail("workspace-not-selected", "尚未选择工作区，请先在设置中选择设备文件夹")
        if (selected.startsWith("content://", ignoreCase = true)) {
            fail("workspace-not-file-backed", "当前工作区是 SAF URI（$selected），不支持直接文件读写")
        }
        val root = try {
            File(selected).canonicalFile
        } catch (t: Throwable) {
            fail("path-invalid", "无法解析工作区路径 $selected：${t.message ?: t.javaClass.simpleName}")
        }
        if (!root.isDirectory) fail("workspace-unavailable", "工作区目录不可访问：${root.absolutePath}")
        return root
    }

    /** canonical 后仍必须在 root 内；软链接无法借道越界。 */
    private fun canonicalInside(file: File, root: File): File? {
        val canonical = try { file.canonicalFile } catch (_: Exception) { return null }
        val base = root.path.trimEnd(File.separatorChar)
        val path = canonical.path.trimEnd(File.separatorChar)
        return if (path == base || path.startsWith(base + File.separator)) canonical else null
    }

    private fun resolveWorkspacePluginDir(raw: String): File {
        val text = raw.trim()
        if (text.isEmpty() || text.indexOf('\u0000') >= 0) {
            fail("invalid-path", "插件路径为空或含非法字符")
        }
        val root = workspaceRoot()
        // 走统一别名解析：兼容 /dsh/workspace、/dsh/<工作区别名> 与重复斜杠；
        // 旧 startsWith("/dsh/workspace") 会把 /dsh/workspacefoo 误当作工作区别名并切错路径。
        val relative = DeviceWorkspacePaths.workspaceRelative(text)
        val candidate = when {
            relative != null -> if (relative == ".") root else File(root, relative)
            text.startsWith("/") -> File(text)
            else -> File(root, text)
        }
        return canonicalInside(candidate, root)
            ?: fail("path-outside-workspace", "路径越出 SAF 工作区：$raw")
    }

    /** 逐文件读取插件目录；隐藏项、node_modules 与无关注释文件跳过，总量/单文件有硬上限。 */
    private fun readWorkspaceFiles(dir: File, root: File, log: ProgressLog): Map<String, ByteArray> {
        val archive = LinkedHashMap<String, ByteArray>()
        var total = 0L
        dir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val rel = file.toRelativeString(dir).replace(File.separatorChar, '/')
            val parts = rel.split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") || it == "node_modules" }) {
                log.step("跳过文件：$rel")
                return@forEach
            }
            if (canonicalInside(file, root) == null) {
                fail("path-outside-workspace", "插件文件越出 SAF 工作区：$rel")
            }
            // 只统计真正进入 overlay 的文件。真实插件仓库往往带几 MB 的 TS 源、
            // 锁文件和测试脚本，把它们算进配额会让可安装产物反而装不上。
            val size = file.length()
            if (!keepWorkspaceFile(rel, size, log)) return@forEach
            if (size > MAX_WORKSPACE_FILE_BYTES) {
                fail("too-large", "单个插件文件超过 ${MAX_WORKSPACE_FILE_BYTES / 1024 / 1024}MB：$rel")
            }
            total += size
            if (total > MAX_WORKSPACE_PLUGIN_BYTES) {
                fail("too-large", "插件条目总量超过 ${MAX_WORKSPACE_PLUGIN_BYTES / 1024 / 1024}MB")
            }
            archive[rel] = file.readBytes()
        }
        log.step("读取工作区插件文件：${archive.size} 个，${total} 字节")
        return archive
    }

    /**
     * 通用工作区文件放行：与 [keepFile] 同一口径（非原生、非超大二进制即可），
     * 不再逐插件加白名单。.mjs/.cjs 会被管线改名成 .js 后装载。
     */
    private fun keepWorkspaceFile(path: String, size: Long, log: ProgressLog): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        if (lower.endsWith(".node")) {
            fail("unsupported", "插件包含原生二进制模块 $path（.node），WebView Worker 无法装载")
        }
        if (lower.endsWith(".so") || lower.endsWith(".dll") || lower.endsWith(".dylib") ||
            lower.endsWith(".exe") || lower.endsWith(".o") || lower.endsWith(".a")) {
            fail("unsupported", "插件包含原生二进制文件 $path，WebView Worker 无法装载")
        }
        if (lower.endsWith(".ts") || lower.endsWith(".tsx")) {
            log.step("跳过 TypeScript 源文件（需先编译为 .js）：$path")
            return false
        }
        if (path == "bin.js" || path == "lib/bin.js") {
            log.step("跳过 CLI 入口 $path（顶层 await 无法在 Worker 的 CommonJS 包装器中执行；插件装载不需要它）")
            return false
        }
        val ext = lower.substringAfterLast('.', "")
        val allowedText = ext in setOf("js", "mjs", "cjs", "json", "jsonc", "yml", "yaml", "css",
            "svg", "txt", "md", "html", "htm", "xml", "csv", "ini", "env", "properties")
        val allowedAsset = ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "woff",
            "woff2", "ttf", "otf", "eot", "mp3", "ogg", "wav", "m4a", "webm", "mp4") &&
            size in 1..MAX_ASSET_FILE_BYTES
        if (!allowedText && !allowedAsset) {
            log.step("跳过不支持/超大的资源文件：$path（${size / 1024}KB）")
        }
        return allowedText || allowedAsset
    }

    private fun localOverlayId(name: String, version: String): String {
        val base = name.replace('/', '_').replace(Regex("[^A-Za-z0-9._@-]"), "_").take(60)
        val ver = version.replace(Regex("[^A-Za-z0-9._+-]"), "_").take(24)
        return (if (ver.isNotBlank()) "$base@$ver" else base)
            .ifBlank { "plugin-" + UUID.randomUUID().toString().take(8) }
    }

    // ---------------------------------------------------------------- spec / registry

    private fun parseSpec(raw: String): Spec {
        val text = raw.trim()
        val match = packageSpec.matchEntire(text)
            ?: fail("invalid-spec", "仅支持 npm 包名（可带 @scope 与精确版本，例如 @scope/name@1.2.3）；公开 Git 仓库请用 git+https 归档地址，本地路径属于桌面 CLI")
        val name = (match.groupValues[1] + match.groupValues[2])
        return Spec(name, match.groupValues[3].ifBlank { null })
    }

    private fun resolveRegistry(requested: String?): String {
        val value = requested?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_REGISTRY
        if (!value.startsWith("https://") && !value.startsWith("http://")) {
            fail("invalid-registry", "registry 必须是 http(s) 地址：$value")
        }
        return value.trimEnd('/')
    }

    private fun fetchMetadata(registry: String, name: String): JSONObject {
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val url = "$registry/$encoded"
        val errors = mutableListOf<String>()
        for (base in listOf(registry, FALLBACK_REGISTRY).distinct()) {
            val target = if (base == registry) url else "$base/$encoded"
            try {
                return JSONObject(String(download(target, MAX_METADATA_BYTES), Charsets.UTF_8))
            } catch (t: Throwable) {
                errors += "${base.removePrefix("https://").removePrefix("http://")}: ${t.message ?: t.javaClass.simpleName}"
            }
        }
        fail("network", "读取 npm 元数据失败（${errors.joinToString("；")}）")
    }

    private fun selectVersion(metadata: JSONObject, requested: String?): Pair<String, JSONObject> {
        val versions = metadata.optJSONObject("versions") ?: fail("not-found", "registry 未返回 versions 字段")
        val latest = metadata.optJSONObject("dist-tags")?.optString("latest")?.ifBlank { null }
        val version = requested ?: latest ?: fail("not-found", "registry 未返回 latest 版本，请写明精确版本")
        val info = versions.optJSONObject(version)
            ?: fail("not-found", "registry 中没有版本 $version")
        return version to info
    }

    // ---------------------------------------------------------------- 适配检查

    /**
     * [warnings] 为空时是只读预检的严格闸门；非空时是安装路径的降级模式：
     * 原生/Electron 依赖与构建脚本由 [stripNativeDependencies] 剥离并记警告，不再假阴性拒绝整包。
     */
    private fun checkMetadata(manifest: JSONObject, warnings: JSONArray? = null): String? {
        fun degrade(message: String): String? {
            if (warnings == null) return message
            warnings.put(message)
            return null
        }
        val deps = mutableSetOf<String>()
        for (key in listOf("dependencies", "devDependencies", "peerDependencies", "optionalDependencies")) {
            manifest.optJSONObject(key)?.keys()?.asSequence()?.forEach { deps.add(it) }
        }
        val electron = deps.filter { it == "electron" || it.startsWith("electron-") || it.startsWith("@electron/") }
        if (electron.isNotEmpty()) {
            val m = "插件依赖 Electron 桌面宿主（${electron.sorted().joinToString(", ")}），相关能力降级"
            degrade(m)?.let { return it }
        }
        val native = deps.filter { name -> desktopDependencies.any { name == it || name.startsWith("$it/") } && name !in electron }
        if (native.isNotEmpty()) {
            val m = "插件依赖需要本机编译/原生加载的模块（${native.sorted().joinToString(", ")}），相关能力降级"
            degrade(m)?.let { return it }
        }
        val scripts = listOf("install", "postinstall", "preinstall", "prepare")
            .mapNotNull { manifest.optJSONObject("scripts")?.optString(it)?.ifBlank { null } }
            .joinToString(" ")
        if (scripts.contains("node-gyp", true) || scripts.contains("prebuild-install", true)) {
            degrade("插件安装脚本需要 node-gyp 本地编译，已跳过该脚本")?.let { return it }
        }
        val platforms = manifest.optJSONObject("dsh")?.optJSONObject("bundle")?.optJSONArray("platforms")
        if (platforms != null) {
            val declared = (0 until platforms.length()).map { platforms.optString(it) }
            if (declared.isNotEmpty() && declared.none { it == "linux" || it == "android" || it == "web" }) {
                return "插件声明仅支持平台 ${declared.joinToString(", ")}；Android preview 的 Worker 运行在 linux，不适配"
            }
        }
        val engines = manifest.optJSONObject("engines")?.optString("node").orEmpty()
        if (engines.isNotBlank() && engines.contains("electron", true)) {
            return "插件 engines.node 指向 Electron 运行时（$engines），项目内没有该运行时"
        }
        return null
    }

    /**
     * 严格预检时 [warnings] 为 null：Electron/未实现内建直接拒绝。
     * 安装路径传入 warnings：只记录明确警告，实际改写由管线里的 stub 改写器完成。
     */
    private fun checkJsSources(archive: Map<String, ByteArray>, warnings: JSONArray? = null): String? {
        for ((path, bytes) in archive) {
            if (!path.endsWith(".js") && !path.endsWith(".mjs") && !path.endsWith(".cjs")) continue
            val text = String(bytes, Charsets.UTF_8)
            if (electronUse.containsMatchIn(text)) {
                val m = "插件源码直接引用 Electron API（$path），相关能力将降级为 throwing stub"
                if (warnings == null) return m
                warnings.put(m)
            }
            val unsupported = nodeBuiltin.findAll(text)
                .map { it.groupValues[1] }
                .toSet()
                .filterNot { it in workerBuiltins }
            if (unsupported.isNotEmpty()) {
                val m = "插件源码引用 Worker 未实现的 Node 内建模块（${unsupported.sorted().joinToString(", ")}，见 $path），" +
                    "已由通用 stub 改写器降级"
                if (warnings == null) return m
                warnings.put(m)
            }
        }
        return null
    }

    /**
     * 桌面插件常见的「声明了但 Worker 给不了」的依赖只降级提示，不拒绝整包。
     * 例如 WorkBuddy 依赖宿主 webserver 起 loopback，以及 native/ 里随包分发的
     * 子进程脚本与文档；真正的 .node/.dll 仍由 [keepWorkspaceFile] 硬拒绝。
     */
    private fun collectCompatWarnings(
        manifest: JSONObject,
        archive: Map<String, ByteArray>,
        warnings: JSONArray,
        log: ProgressLog,
    ) {
        fun warn(text: String) {
            warnings.put(text)
            log.step("兼容提示：$text")
        }
        if (archive.keys.any { it.startsWith("native/") }) {
            warn("插件含 native/ 目录：声明文件、文档与子进程脚本已跳过，overlay 不包含原生二进制；相关能力将降级")
        }
        val peers = manifest.optJSONObject("peerDependencies") ?: JSONObject()
        if (peers.has("@deepseek-ai/dsh-host-webserver")) {
            warn("插件依赖 @deepseek-ai/dsh-host-webserver：Worker 的 node:http 为降级实现，loopback/provider 注册可能失败，但插件可装载")
        }
    }

    // ---------------------------------------------------------------- 依赖闭包

    /** 依赖闭包产物：已落地的 overlay 文件 + 成功/缺失清单（缺失必须如实上报）。 */
    private data class DependencyClosure(
        val files: Map<String, ByteArray>,
        val resolved: List<String>,
        val missing: List<String>,
    )

    private fun declaredDependencies(manifest: JSONObject): Set<String> = LinkedHashSet<String>().apply {
        manifest.optJSONObject("dependencies")?.keys()?.asSequence()?.forEach { add(it) }
    }

    private fun dependencyVersion(manifest: JSONObject, name: String): String =
        manifest.optJSONObject("dependencies")?.optString(name).orEmpty()

    private fun isNonRegistrySpec(version: String): Boolean =
        version.startsWith("workspace:") || version.startsWith("file:") ||
            version.startsWith("link:") || version.startsWith("git")

    /** 精确版本直接用，range/latest 交给 selectVersion 取注册表 latest。 */
    private fun requestedVersion(version: String): String? =
        if (version.matches(Regex("""^\d[0-9a-zA-Z.+-]*$"""))) version else null

    /**
     * npm 安装路径的依赖闭包：从同一个 registry 逐包下载 + 走同一套改写管线，
     * 全部写进当前 overlay 的 `node_modules/<包名>/`。只取 JS 兄弟包，原生/
     * Electron/Worker 内建/基线镜像已有的包跳过；预算和深度都有硬上限。
     */
    private fun resolveNpmClosure(
        rootManifest: JSONObject,
        rootName: String,
        registry: String,
        alreadyAvailable: Set<String>,
        warnings: JSONArray,
        log: ProgressLog,
    ): DependencyClosure {
        val files = LinkedHashMap<String, ByteArray>()
        val resolved = ArrayList<String>()
        val missing = ArrayList<String>()
        val visited = HashSet<String>(alreadyAvailable).apply { add(rootName) }
        var frontier = declaredDependencies(rootManifest).map { Triple(it, 0, rootManifest) }
        var budget = MAX_CLOSURE_BYTES

        // 按深度分层推进：先补齐全部直接兄弟包，再消费传递依赖，
        // 避免深层依赖抢先占满 MAX_CLOSURE_PACKAGES 导致 bundle 子包缺失。
        while (frontier.isNotEmpty() && resolved.size < MAX_CLOSURE_PACKAGES) {
            val next = ArrayList<Triple<String, Int, JSONObject>>()
            for ((name, depth, owner) in frontier) {
            if (name.isBlank() || !visited.add(name)) continue
            if (isNativeDependency(name) || name in workerBuiltins || name.startsWith("node:")) continue
            val requested = dependencyVersion(owner, name)
            if (isNonRegistrySpec(requested)) {
                missing += "$name（$requested 不是 registry 包，工作区兄弟包请用本地安装路径）"
                log.step("依赖闭包跳过：$name（非 registry spec：$requested）")
                continue
            }
            try {
                val metadata = fetchMetadata(registry, name)
                val (version, info) = selectVersion(metadata, requestedVersion(requested))
                val tarball = info.optJSONObject("dist")?.optString("tarball").orEmpty()
                if (tarball.isBlank()) { missing += "$name（registry 未给出 tarball）"; continue }
                val temp = downloadToFile(tarball, minOf(MAX_TARBALL_BYTES, budget))
                val archive = try {
                    extractTarGzStream(java.io.FileInputStream(temp))
                } finally {
                    temp.delete()
                }
                val depManifest = archive["package.json"]?.let { JSONObject(String(it, Charsets.UTF_8)) }
                    ?: fail("invalid-package", "依赖包 $name 没有 package.json")
                val actualName = depManifest.optString("name").ifBlank { name }
                if (!npmName.matches(actualName)) {
                    missing += "$name（manifest 包名 $actualName 不合法）"
                    continue
                }
                val size = archive.values.fold(0L) { acc, bytes -> acc + bytes.size }
                if (size > budget) { missing += "$name（超出依赖闭包体积预算 ${MAX_CLOSURE_BYTES / 1024 / 1024}MB）"; continue }
                budget -= size
                val adapted = adaptSources(archive, actualName, warnings, log)
                files.putAll(adapted.files)
                resolved += "$actualName@$version"
                log.step("依赖闭包补齐：$actualName@$version（${adapted.files.size} 个 overlay 条目）")
                if (depth < MAX_CLOSURE_DEPTH) {
                    declaredDependencies(depManifest).forEach { next.add(Triple(it, depth + 1, depManifest)) }
                }
            } catch (t: Throwable) {
                val detail = t.message ?: t.javaClass.simpleName
                missing += "$name（$detail）"
                log.step("依赖闭包补齐失败：$name：$detail")
            }
            }
            frontier = next
        }
        if (frontier.isNotEmpty()) {
            val left = frontier.map { it.first }.distinct().take(12).joinToString(", ")
            missing += "超出包数上限尚未处理：$left"
        }
        if (missing.isNotEmpty()) {
            warnings.put("以下依赖未进入 overlay（${missing.size} 项）：${missing.joinToString("；")}；" +
                "对应 entry 可能不激活，patch 中无源码的 insert 行已跳过")
        }
        return DependencyClosure(files, resolved, missing)
    }

    /**
     * 本地工作区路径的依赖闭包：在插件目录旁、插件目录内 node_modules 以及
     * 工作区 node_modules 中查找同名兄弟包，逐个按包边界写进 overlay。
     */
    private fun resolveWorkspaceClosure(
        target: File,
        root: File,
        manifest: JSONObject,
        alreadyAvailable: Set<String>,
        warnings: JSONArray,
        log: ProgressLog,
    ): DependencyClosure {
        val files = LinkedHashMap<String, ByteArray>()
        val resolved = ArrayList<String>()
        val missing = ArrayList<String>()
        val visited = HashSet<String>(alreadyAvailable)
        // 插件目录旁 / 插件目录内 node_modules / 父目录 node_modules / 工作区根 node_modules。
        // 最后一项覆盖 `plugins/foo` 这类嵌套布局里 hoist 到工作区根的兄弟包。
        val bases = listOfNotNull(
            target.parentFile,
            File(target, "node_modules"),
            target.parentFile?.let { File(it, "node_modules") },
            File(root, "node_modules"),
        )
        for (dep in declaredDependencies(manifest)) {
            if (dep.isBlank() || !visited.add(dep) || isNativeDependency(dep) || dep in workerBuiltins) continue
            val dir = bases.map { File(it, dep) }.firstOrNull { it.isDirectory }
            if (dir == null) { missing += dep; continue }
            val canonical = canonicalInside(dir, root)
            if (canonical == null) { missing += "$dep（越出工作区）"; continue }
            val archive = readWorkspaceFiles(canonical, root, log)
            if (archive.isEmpty()) { missing += "$dep（目录无可打包文件）"; continue }
            files.putAll(adaptSources(archive, dep, warnings, log).files)
            resolved += dep
            log.step("依赖闭包补齐（工作区）：$dep")
        }
        if (missing.isNotEmpty()) {
            warnings.put("以下兄弟包未在工作区找到（${missing.size} 项）：${missing.joinToString(", ")}；" +
                "overlay 未包含其源码，patch 中对应 insert 行已跳过")
        }
        return DependencyClosure(files, resolved, missing)
    }

    private data class LowerResult(val code: String, val rewritten: Boolean)

    /** 只处理常见的静态 ESM 写法；失败时抛错，不输出半降级的模块。 */
    private fun lowerEsm(source: String): LowerResult {
        if (!Regex("""(?m)^\s*(?:import|export)\b""").containsMatchIn(source)) {
            return LowerResult(source, false)
        }
        if (Regex("""(?m)^\s*export\s+\*""").containsMatchIn(source)) {
            fail("esm", "插件使用 export *，无法在本项目内安全降级为 Worker 可装载的 CommonJS")
        }
        // 只拦列首（无缩进）的顶层 await。插件把 await 写在 async 函数里是合法的；
        // 旧正则允许前导空白，会把函数体里的 await 误判为顶层 await 而拒绝整包。
        if (Regex("""(?m)^await\b""").containsMatchIn(source)) {
            fail("esm", "插件使用顶层 await，Worker 的 CommonJS 包装器无法执行")
        }
        val loweredMeta = source.replace("import.meta", "__dsh\$meta")
        val out = StringBuilder("\"use strict\";Object.defineProperty(exports,\"__esModule\",{value:true});")
        out.append("const __dsh\$default=(m)=>(m&&m.__esModule&&Object.prototype.hasOwnProperty.call(m,\"default\")?m.default:m);\n")
        val exports = mutableListOf<String>()
        for (line in loweredMeta.lineSequence()) {
            val from = importFrom.matchEntire(line)
            val bare = importBare.matchEntire(line)
            val def = exportDefault.matchEntire(line)
            val decl = exportDeclaration.matchEntire(line)
            val list = exportList.matchEntire(line)
            when {
                from != null -> {
                    val specifier = quote(from.groupValues[2])
                    val clause = from.groupValues[1].trim()
                    val parts = splitTopLevel(clause)
                    val defaultNames = mutableListOf<String>()
                    val named = mutableListOf<String>()
                    for (part in parts) {
                        when {
                            part.startsWith("{") -> named.addAll(part.trim('{', '}').split(',').map { it.trim() }.filter { it.isNotEmpty() })
                            part.startsWith("*") -> {
                                val alias = part.substringAfter(" as ", "").trim()
                                if (alias.isEmpty()) fail("esm", "namespace import 必须写明别名（import * as X from '...'）")
                                out.append("const $alias = require($specifier);\n")
                            }
                            else -> defaultNames.add(part)
                        }
                    }
                    for (name in defaultNames) out.append("const $name = __dsh\$default(require($specifier));\n")
                    if (named.isNotEmpty()) {
                        out.append("const { ${named.joinToString(", ") { it.replace(" as ", ": ") }} } = require($specifier);\n")
                    }
                }
                bare != null -> out.append("require(${quote(bare.groupValues[1])});\n")
                def != null -> {
                    val value = def.groupValues[1].trim().trimEnd(';')
                    // 多行对象/数组/箭头函数：value 只是开括号（如 `{`），不能追加 `;`，
                    // 否则会拼成 `exports.default = {;`（whale-widget 实测 SyntaxError）。
                    // 让后续行里的闭合括号自然成为表达式结尾；按括号净增量判断，不依赖
                    // 插件名，对单行 default 完全不变（既有插件幂等）。
                    val opensBlock = braceDelta(value) > 0
                    val named = Regex("""^(?:async\s+)?(?:function|class)\s+([A-Za-z0-9_${'$'}]+)""").find(value)
                    if (named != null && !opensBlock) {
                        out.append("$value\nexports.default = ${named.groupValues[1]};\n")
                        exports += "default"
                    } else {
                        out.append("exports.default = $value${if (opensBlock) "" else ";"}\n")
                        exports += "default"
                    }
                }
                decl != null -> {
                    val rest = decl.groupValues[2]
                    val name = rest.substringBefore(' ').substringBefore('(').substringBefore('=').trim()
                    out.append("${decl.groupValues[1]} $rest\n")
                    if (name.isNotEmpty()) exports += name
                }
                list != null -> {
                    for (part in list.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                        val bits = part.split(Regex("\\s+as\\s+")).map { it.trim() }
                        val local = bits[0]
                        val exported = bits.getOrElse(1) { local }
                        // 别名导出已经在此赋值；不要再交给下面的同名回写，否则
                        // `export { imageMimeForPath as in }` 会变成 `exports.in = in`。
                        out.append("exports.$exported = $local;\n")
                    }
                }
                line.contains("import(") -> {
                    val dynamic = Regex("""import\(\s*['"]([^'"]+)['"]\s*\)""")
                    if (dynamic.containsMatchIn(line)) {
                        out.append(dynamic.replace(line) { "Promise.resolve().then(() => require(${quote(it.groupValues[1])}))" }).append('\n')
                    } else {
                        // 可选依赖的动态 import(specifier) 通常在函数体内、外面有 catch。
                        // 保留原样：new Function 允许这种语法，装载期不会执行；强行 fail
                        // 会把整个插件拒掉，而实际失败只发生在该可选功能被用到时。
                        out.append(line).append('\n')
                    }
                }
                else -> out.append(line).append('\n')
            }
        }
        for (name in exports.distinct()) {
            if (name != "default") out.append("exports.$name = $name;\n")
        }
        return LowerResult(out.toString(), true)
    }

    /** 客户端模块 bundle：页面侧 __ModuleLoader__ 装载的 CJS 工厂，不能做任何宿主改写。 */
    private fun isClientModuleBundle(source: String): Boolean =
        source.contains("__ModuleLoader__.load(") || source.contains("__ModuleLoader__.define(")

    private fun splitTopLevel(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            if (quote != null) {
                if (c == quote && text.getOrNull(i - 1) != '\\') quote = null
                continue
            }
            when (c) {
                '\'', '"', '`' -> quote = c
                '{', '[' -> depth++
                '}', ']' -> depth--
                ',' -> if (depth == 0) {
                    out.add(text.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        out.add(text.substring(start).trim())
        return out.filter { it.isNotEmpty() }
    }

    private fun quote(value: String): String = JSONObject.quote(value)

    // ---------------------------------------------------------------- 通用适配管线

    /** 单个改写器的返回：[改写后源码, 实际改写处数]。所有改写器都是纯函数且幂等。 */
    private data class RewriteResult(val code: String, val patched: Int)

    /** 整个 archive 跑完管线后的产物；rewriteCounts 直接写进 adaptation 结果供验收。 */
    private data class AdaptedArchive(
        val files: Map<String, ByteArray>,
        val loweredFiles: JSONArray,
        val rewriteCounts: JSONObject,
    )

    /**
     * 通用适配管线：两条安装路径共用同一入口。
     *
     * 固定顺序：预规整（压缩 ESM 拆行 → 顶层 await 包装 → 说明符修正 → 原生模块 stub）
     *          → lowerEsm（ESM→CJS）
     *          → CJS 守卫（createRequire 重名 / process 流监听 / ChildProcess.prototype）
     *          → webServer 路由适配（匿名化 / loopback listener 摘除 / req.on 补齐）
     *          → OAuth 同源代理改道。
     *
     * 每个改写器重复调用都输出同样的字节；patched 只有在真的发生改写时才计数，
     * 因此同一 archive 跑两次不会产生重复改写或虚增计数。
     */
    private fun adaptSources(
        archive: Map<String, ByteArray>,
        packageName: String,
        warnings: JSONArray,
        log: ProgressLog,
    ): AdaptedArchive {
        val files = LinkedHashMap<String, ByteArray>()
        val lowered = JSONArray()
        val counts = JSONObject()
        val emittedWarnings = mutableSetOf<String>()

        fun record(name: String, n: Int) {
            if (n > 0) {
                counts.put(name, counts.optInt(name, 0) + n)
                log.step("通用适配 $name：$n 处")
            }
        }
        fun warnOnce(text: String) {
            if (emittedWarnings.add(text)) warnings.put(text)
        }

        for ((path, content) in archive.toSortedMap()) {
            // package.json 的 overlay 副本：通用剥离原生/Electron 依赖声明（不改原包）。
            if (path == "package.json") {
                val cleaned = stripNativeDependencies(JSONObject(String(content, Charsets.UTF_8)), warnings)
                files["node_modules/$packageName/package.json"] = cleaned.toString().toByteArray(Charsets.UTF_8)
                continue
            }

            val outputPath = when {
                path.endsWith(".mjs") || path.endsWith(".cjs") -> path.substringBeforeLast('.') + ".js"
                else -> path
            }

            if (!outputPath.endsWith(".js")) {
                // JSONC 通用降级：去掉注释后额外产出同名 .json，避免插件读配置硬抛。
                if (path.endsWith(".jsonc")) {
                    val text = sanitizeJsonc(String(content, Charsets.UTF_8))
                    files["node_modules/$packageName/$outputPath"] = text.toByteArray(Charsets.UTF_8)
                    files["node_modules/$packageName/${outputPath.removeSuffix(".jsonc")}.json"] =
                        text.toByteArray(Charsets.UTF_8)
                } else {
                    files["node_modules/$packageName/$outputPath"] = content
                }
                continue
            }

            // 客户端 bundle（window.__ModuleLoader__.load({ id, factory: (require) => {...} })）
            // 已经是浏览器可执行的 CJS 形态：任何 ESM 降级都会把 `"use strict";…exports…`
            // 序言插到 factory 之外（顶层没有 exports → ReferenceError），并把注释里的
            // `import { x } from 'y'` 改成 require 语句。这里整体原样透传。
            if (isClientModuleBundle(String(content, Charsets.UTF_8))) {
                files["node_modules/$packageName/$outputPath"] = content
                log.step("客户端 bundle 原样透传：$path")
                continue
            }

            var text = String(content, Charsets.UTF_8)
            fun apply(name: String, fn: (String) -> RewriteResult) {
                val before = text
                val result = fn(before)
                // 安全网：任何改写器都不允许静默删掉大段源码。
                // 历史事故：括号/花括号扫描器（protectWebServerRoutes、replaceStreamFileSend）
                // 在正则字面量与模板串上跑偏时，会把「匹配到的区间」当成要替换的范围，
                // 实测把 800KB 的模块删掉 580KB，产出的 overlay 直接编译失败（Unexpected token）。
                // 这里按长度骤降兜底：改写后不足原文 70% 就整条放弃，如实记录告警。
                if (result.patched > 0 && result.code.length < before.length * 7 / 10) {
                    warnOnce("改写器 $name 输出长度骤降（${before.length} → ${result.code.length} 字节），已放弃该改写以免破坏模块")
                    log.step("放弃改写器 $name：输出长度骤降（${before.length} → ${result.code.length}）")
                    return
                }
                text = result.code
                record(name, result.patched)
            }

            apply("joinMultilineImports") { joinMultilineImports(it) }
            apply("splitMinifiedEsm") { splitMinifiedEsm(it) }
            apply("normalizeReExports") { normalizeReExports(it) }
            apply("splitExportDeclarations") { splitExportDeclarations(it) }
            apply("wrapTopLevelAwait") { wrapTopLevelAwait(it) }
            apply("rewriteSpecifiers") { rewriteSpecifiers(it, path, packageName) }
            apply("stubNativeImports") { stubNativeImports(it) }

            val loweredResult = lowerEsm(text)
            if (loweredResult.rewritten) {
                // 同样的长度兜底：lowerEsm 只做逐行改写，正常输出与原文等长（±几 %）。
                if (loweredResult.code.length < text.length / 2) {
                    warnOnce("ESM 降级输出长度骤降（${text.length} → ${loweredResult.code.length} 字节），已放弃降级以免破坏模块")
                    log.step("放弃 ESM 降级：输出长度骤降（${text.length} → ${loweredResult.code.length}）")
                } else {
                    lowered.put(path)
                    text = loweredResult.code
                }
            }
            // lowerEsm 会把原生 import 变成 require(...)，再跑一遍 CJS 形态的 stub。
            apply("stubNativeImportsCjs") { stubNativeImports(it) }
            apply("stripCreateRequire") { stripCreateRequire(it) }
            apply("shieldWrapperIdentifiers") { shieldWrapperIdentifiers(it) }
            apply("guardProcessStreams") { guardProcessStreamListeners(it) }
            apply("guardChildProcess") { guardWorkerChildProcess(it) }
            apply("grantAnonymousRoutes") { grantAnonymousWebServerRoutesGeneral(it) }
            apply("protectWebServerRoutes") { protectWorkerWebServerRoutes(it).let { r -> RewriteResult(r.first, r.second) } }
            apply("adaptRequestBody") { adaptWorkerRequestBodyGeneral(it) }
            apply("oauthProxy") { pointWorkBuddyOAuthAtLocalProxy(it).let { r -> RewriteResult(r.first, r.second) } }
            apply("shimFsSyncDestructuring") { shimFsSyncDestructuring(it) }
            apply("replaceStreamFileSend") { replaceStreamFileSend(it) }
            apply("polyfillWorkerGlobals") { polyfillWorkerGlobals(it) }

            files["node_modules/$packageName/$outputPath"] = text.toByteArray(Charsets.UTF_8)
        }

        if (counts.optInt("stubNativeImports", 0) > 0 || counts.optInt("stubNativeImportsCjs", 0) > 0) {
            warnOnce("部分原生/Electron/未实现内建模块引用已替换为 throwing stub；相关能力在 Android Worker 降级")
        }
        if (counts.optInt("wrapTopLevelAwait", 0) > 0) {
            warnOnce("顶层 await 已包装为异步 IIFE；依赖其同步结果的功能可能降级")
        }
        if (counts.optInt("rewriteSpecifiers", 0) > 0) {
            warnOnce("包外/模块说明符或 import.meta 路径已按 overlay 形态修正")
        }
        return AdaptedArchive(files, lowered, counts)
    }

    /**
     * lowerEsm 逐行 matchEntire，无法处理跨行的 `import { ... } from '...'`。
     * 这里把这类语句折叠成单行；只处理 import / export{...}，不会误伤多行函数体。
     */
    private fun joinMultilineImports(source: String): RewriteResult {
        val lines = source.lineSequence().toList()
        val out = StringBuilder()
        var patched = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            val isImport = trimmed.startsWith("import ") || trimmed.startsWith("import{") ||
                trimmed.startsWith("import*")
            val isNamedExport = trimmed.startsWith("export{") || trimmed.startsWith("export {")
            if ((isImport || isNamedExport) && braceDelta(line) != 0) {
                val joined = StringBuilder()
                var balance = 0
                var j = i
                while (j < lines.size) {
                    if (joined.isNotEmpty()) joined.append(' ')
                    joined.append(lines[j].trim())
                    balance += braceDelta(lines[j])
                    j++
                    // 花括号配平即结束；不能再等分号，否则会吞掉后面的函数体并破坏 ASI。
                    if (balance <= 0) break
                }
                out.append(joined.toString()).append('\n')
                patched++
                i = j
                continue
            }
            out.append(line).append('\n')
            i++
        }
        return RewriteResult(out.toString(), patched)
    }

    /**
     * 压缩 bundle 的 inline ESM 拆到独立行，否则 lowerEsm 的 matchEntire 永远不命中。
     * 只拆「不在独立行」的语句：已在独立行的语句原样返回，因此重复调用 patched=0。
     */
    private fun splitMinifiedEsm(source: String): RewriteResult {
        var out = source
        var patched = 0

        fun applyInline(re: Regex, render: (MatchResult) -> String, onlyWhenInline: Boolean = false) {
            val input = out
            out = re.replace(input) { m ->
                var p = m.range.first - 1
                while (p >= 0 && (input[p] == ' ' || input[p] == '\t')) p--
                val atLineStart = p < 0 || input[p] == '\n'
                var q = m.range.last + 1
                while (q < input.length && (input[q] == ' ' || input[q] == '\t')) q++
                val atLineEnd = q >= input.length || input[q] == '\n' || input[q] == ';'
                if (atLineStart && (atLineEnd || onlyWhenInline)) m.value else { patched++; render(m) }
            }
        }
        fun applyInline(re: Regex, render: (MatchResult) -> String) = applyInline(re, render, false)

        applyInline(Regex("""import\s*\{([^}]*)\}\s*from\s*(['"][^'"]+['"])\s*;?""")) { m ->
            "\nimport { ${m.groupValues[1]} } from ${m.groupValues[2]};\n"
        }
        applyInline(Regex("""import\s*\*\s*as\s+([A-Za-z0-9_${'$'}]+)\s+from\s*(['"][^'"]+['"])\s*;?""")) { m ->
            "\nimport * as ${m.groupValues[1]} from ${m.groupValues[2]};\n"
        }
        applyInline(Regex("""import\s+([A-Za-z0-9_${'$'}]+)\s+from\s*(['"][^'"]+['"])\s*;?""")) { m ->
            "\nimport ${m.groupValues[1]} from ${m.groupValues[2]};\n"
        }
        // re-export 必须整条拆行，不能只拆 `export {...}`，否则会留下悬空的 `from '...'`。
        applyInline(Regex("""export\s*\{([^}]*)\}\s*from\s*(['"][^'"]+['"])\s*;?""")) { m ->
            "\nexport { ${m.groupValues[1]} } from ${m.groupValues[2]};\n"
        }
        applyInline(Regex("""export\s*\{([^}]*)\}(?!\s*from\s)\s*;?""")) { m ->
            "\nexport { ${m.groupValues[1]} };\n"
        }
        applyInline(Regex("""export\s+default\s+([^\n;]+);?""")) { m ->
            // 开括号未闭合时不要追加 `;`，否则会生成 `export default {;`。
            val value = m.groupValues[1]
            "\nexport default $value${if (braceDelta(value) > 0) "" else ";"}\n"
        }
        // `/* comment */ export const X = ...` 这类同一行的声明，lowerEsm 的 matchEntire 不匹配，
        // 只在「不在行首」时插入换行，保留行首声明原样以保证幂等。
        applyInline(Regex("""export\s+(?:const|let|var|function|class|async\s+function)\b"""),
            { m -> "\n" + m.value }, onlyWhenInline = true)
        // 拆行后可能出现空行/重复换行，收敛一下，避免 CJS 输出膨胀。
        out = Regex("""\n{3,}""").replace(out, "\n\n")
        return RewriteResult(out, patched)
    }

    /**
     * `export { a as b } from 'spec'` 是重新导出：lowerEsm 的 exportList 不认识 from 子句，
     * 直接降级会留下 `from 'spec'` 造成 "Unexpected string"。这里改成 require + exports 赋值。
     */
    private fun normalizeReExports(source: String): RewriteResult {
        val re = Regex("""(?m)^[ \t]*export\s*\{([^}]*)\}\s*from\s*(['"][^'"]+['"])\s*;?[ \t]*$""")
        var index = 0
        var patched = 0
        val out = re.replace(source) { m ->
            patched++
            val alias = "__dsh${'$'}re${index++}"
            val spec = m.groupValues[2]
            val assignments = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .map { part ->
                    val bits = part.split(Regex("""\s+as\s+""")).map { it.trim() }
                    val local = bits[0]
                    val exported = bits.getOrElse(1) { local }
                    "exports.$exported = $alias.$local;"
                }
                .joinToString("\n")
            "const $alias = require($spec);\n$assignments"
        }
        return RewriteResult(out, patched)
    }

    /**
     * 通用「声明式导出」归一：把 `export <decl> name` 剥离 export 前缀，
     * 并把名字集中到文末 `export { a, b };`，交给 lowerEsm 既有的 exportList
     * 回写 `exports.a = a`。
     *
     * 动机：lowerEsm 的 exportDeclaration 正则要求 `function` 后紧跟空白，
     * 所以 `export async function* name(){}`（生成器声明）等形态无法降级，
     * 会在 CJS 产物里留下裸 `export`，触发 "Unexpected token 'export'"。
     * 本改写器在 lowerEsm 之前统一处理所有 `const/let/var/function/class`
     * 声明式导出（含 `async` 与 `*` 生成器变体），对任意插件生效，不含插件名判断。
     * 输出不再含 `export <decl>` 形态，二次调用 patched=0，幂等。
     */
    private fun splitExportDeclarations(source: String): RewriteResult {
        val decl = Regex("""^([ \t]*)export\s+(?:(async)\s+)?(function|class|const|let|var)([ \t]*)(\*?)([ \t]*)([A-Za-z0-9_${'$'}]+)""")
        val names = LinkedHashSet<String>()
        var patched = 0
        val out = StringBuilder()
        for (line in source.lineSequence()) {
            val m = decl.find(line)
            if (m == null) {
                out.append(line).append('\n')
                continue
            }
            val indent = m.groupValues[1]
            val async = if (m.groupValues[2].isEmpty()) "" else "async "
            val kind = m.groupValues[3]
            val gap1 = m.groupValues[4]
            val star = m.groupValues[5]
            val gap2 = m.groupValues[6]
            val name = m.groupValues[7]
            val tail = line.substring(m.range.last + 1)
            out.append("$indent$async$kind$gap1$star$gap2$name$tail\n")
            names += name
            patched++
        }
        if (names.isNotEmpty()) {
            out.append("export { ${names.joinToString(", ")} };\n")
        }
        return RewriteResult(out.toString(), patched)
    }

    /**
     * 顶层 await 包装：Worker 的 CJS 包装器不能执行 await。
     * `await foo();` → `void (async function(){ await foo(); })();`
     * `const x = await foo();` → `var x; void (async function(){ x = await foo(); })();`
     *
     * 只包顶层（括号深度为 0）的 await；函数体内的 await 保持原样。
     * 多行的 await 表达式（如 `await f(a, { ... })`）整块搬进 IIFE，不能只看首行，
     * 否则对象字面量会被截断成非法语法。包装后结果不再同步可见，属如实降级。
     */
    private fun wrapTopLevelAwait(source: String): RewriteResult {
        val lines = source.lineSequence().toList()
        val out = StringBuilder()
        var patched = 0
        var depth = 0
        val stmt = Regex("""^await\s+""")
        val declaration = Regex("""^(?:const|let|var)\s+([A-Za-z0-9_${'$'}][\w${'$'}]*)\s*=\s*await\s+""")
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            val decl = if (depth == 0) declaration.find(trimmed) else null
            val bare = depth == 0 && decl == null && stmt.containsMatchIn(trimmed)
            if (decl != null || bare) {
                // 收集到括号配平为止，整块搬进异步 IIFE。
                val block = StringBuilder()
                var balance = 0
                var j = i
                while (j < lines.size) {
                    block.append(lines[j]).append('\n')
                    balance += braceDelta(lines[j])
                    j++
                    if (balance <= 0) break
                }
                var expr = block.toString().trim().removeSuffix(";").trimEnd()
                val awaitAt = expr.indexOf("await ")
                if (awaitAt >= 0) expr = expr.substring(awaitAt + "await ".length).trim()
                val indent = line.substring(0, line.length - trimmed.length)
                if (decl != null) {
                    out.append(indent).append("var ").append(decl.groupValues[1]).append(";\n")
                        .append(indent).append("void (async function(){ ").append(decl.groupValues[1])
                        .append(" = await ").append(expr).append("; })();\n")
                } else {
                    out.append(indent).append("void (async function(){ await ").append(expr).append("; })();\n")
                }
                patched++
                i = j
                continue
            }
            out.append(line).append('\n')
            depth = maxOf(0, depth + braceDelta(line))
            i++
        }
        return RewriteResult(out.toString(), patched)
    }

    /** 统计一行中括号/方括号/花括号的净增量，跳过字符串与模板串中的字符。 */
    private fun braceDelta(line: String): Int {
        var delta = 0
        var quote: Char? = null
        var escape = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != null) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == quote) quote = null
                i++
                continue
            }
            if (c == '/' && i + 1 < line.length && line[i + 1] == '/') break
            if (c == '\'' || c == '"' || c == '`') { quote = c; i++; continue }
            if (c == '(' || c == '[' || c == '{') delta++
            else if (c == ')' || c == ']' || c == '}') delta--
            i++
        }
        return delta
    }

    /** 说明符修正：包外 ../../../src → ../src、.mjs → .js、import.meta.url → 固定 VFS 路径。 */
    private fun rewriteSpecifiers(source: String, path: String, packageName: String): RewriteResult {
        var out = source
        var patched = 0
        val upRe = Regex("""(?:\.\./){3}src/""")
        val upHits = upRe.findAll(out).count()
        if (upHits > 0) { out = upRe.replace(out, "../src/"); patched += upHits }

        val mjsRe = Regex("""(['"])([^'"]+)\.mjs\1""")
        out = mjsRe.replace(out) { m ->
            patched++
            m.groupValues[1] + m.groupValues[2] + ".js" + m.groupValues[1]
        }

        // 必须与 overlay 实际挂载路径一致（node_modules/<包名>/…）。此前误写
        // /dsh/workspace/plugins/…：该目录在设备上不存在，凡用
        // fileURLToPath(import.meta.url) 推导兄弟文件路径的插件（如
        // dsh-our-free-model 读 src/providers/registry.json）装载后 import 即
        // ENOENT，表现为「装载成功但无任何新增内容」。Worker module-loader
        // 本就按真实 VFS 路径提供 import.meta.url，此改写只是把动态推导折叠
        // 成字面量，路径必须指向文件真正所在。
        val vfsPath = "/dsh/node_modules/$packageName/$path"
        val metaRe = Regex("""fileURLToPath\(\s*(?:import\.meta\.url|__dsh${'$'}meta\.url)\s*\)""")
        out = metaRe.replace(out) { patched++; JSONObject.quote(vfsPath) }
        return RewriteResult(out, patched)
    }

    /** 这些模块在 WebView Worker 中没有真实实现；引用统一换成 throwing stub。 */
    private val stubbedModules = setOf(
        "readline", "readline/promises", "mysql", "mysql2", "sqlite3", "better-sqlite3",
        "ssh2", "cloudflared", "cpu-features", "node-pty", "koffi", "usb", "serialport",
        "keytar", "sharp", "canvas", "leveldown", "rocksdb", "oracledb", "ffi-napi", "ref-napi",
        "electron", "electron-store", "electron-updater", "electron-log", "electron-is-dev",
        "@electron/get", "@electron/remote", "@electron/remote/main", "@electron-internal/extract-zip",
    )

    private fun stubModuleName(spec: String): String? {
        val bare = spec.removePrefix("node:")
        return if (bare in stubbedModules) bare else null
    }

    /** 原生/Electron/未实现内建模块的 import / require 全替换为可调用的 throwing Proxy。 */
    private fun stubNativeImports(source: String): RewriteResult {
        var out = source
        var patched = 0
        fun render(name: String): String = "__dshNativeStub(${JSONObject.quote(name)})"

        val ns = Regex("""(?m)^([ \t]*)import\s+\*\s+as\s+([A-Za-z0-9_${'$'}]+)\s+from\s*['"]([^'"]+)['"]\s*;?[ \t]*$""")
        out = ns.replace(out) { m ->
            val mod = stubModuleName(m.groupValues[3])
            if (mod == null) m.value else { patched++; "${m.groupValues[1]}const ${m.groupValues[2]} = ${render(mod)};" }
        }
        val named = Regex("""(?m)^([ \t]*)import\s*\{([^}]*)\}\s*from\s*['"]([^'"]+)['"]\s*;?[ \t]*$""")
        out = named.replace(out) { m ->
            val mod = stubModuleName(m.groupValues[3])
            if (mod == null) m.value else { patched++; "${m.groupValues[1]}const { ${m.groupValues[2]} } = ${render(mod)};" }
        }
        val def = Regex("""(?m)^([ \t]*)import\s+([A-Za-z0-9_${'$'}]+)\s+from\s*['"]([^'"]+)['"]\s*;?[ \t]*$""")
        out = def.replace(out) { m ->
            val mod = stubModuleName(m.groupValues[3])
            if (mod == null) m.value else { patched++; "${m.groupValues[1]}const ${m.groupValues[2]} = ${render(mod)};" }
        }
        val cjs = Regex("""require\(['"]([^'"]+)['"]\)""")
        out = cjs.replace(out) { m ->
            val mod = stubModuleName(m.groupValues[1])
            if (mod == null) m.value else { patched++; render(mod) }
        }
        if (patched > 0 && "__dshNativeStub" !in out.substringBefore("function __dshNativeStub")) {
            val helper = """
function __dshNativeStub(name) {
  var f = function () { throw new Error(name + " unavailable in DSH Android Worker"); };
  return new Proxy(f, { get: function (_, key) {
    if (key === 'default') return f;
    return function () { throw new Error(name + "." + String(key) + " unavailable in DSH Android Worker"); };
  } });
}
""".trimIndent() + "\n"
            val directive = "\"use strict\";"
            val at = if (out.startsWith(directive)) directive.length else 0
            out = out.substring(0, at) + helper + out.substring(at)
        }
        return RewriteResult(out, patched)
    }

    /** 通用 JSONC → JSON 注释剥离（保留字符串内的 // 与 /* */）。 */
    private fun sanitizeJsonc(source: String): String {
        val out = StringBuilder()
        var i = 0
        var quote: Char? = null
        var escape = false
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                out.append(c)
                when {
                    escape -> escape = false
                    c == '\\' -> escape = true
                    c == quote -> quote = null
                }
                i++
                continue
            }
            if (c == '"' || c == '\'') { quote = c; out.append(c); i++; continue }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '/') {
                while (i < source.length && source[i] != '\n') i++
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '*') {
                i += 2
                while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) i++
                i = (i + 2).coerceAtMost(source.length)
                continue
            }
            out.append(c)
            i++
        }
        // JSON 标准不允许尾随逗号；一并清掉，避免 JSON.parse 失败。
        return Regex(""",(\s*[}\]])""").replace(out.toString()) { it.groupValues[1] }
    }

    /**
     * CJS 包装器自带 module/exports/require/__filename/__dirname 参数。
     * ESM `import * as module from 'node:module'` 降级后会生成同名的顶层 const，
     * 编译期直接报 "Identifier 'module' has already been declared"。
     * 这里统一改名为 __dsh$<name>（连同文件中的标识符引用），跳过字符串与注释。
     */
    private fun shieldWrapperIdentifiers(source: String): RewriteResult {
        // Self-contained bundlers (esbuild __commonJS / browserify module tables)
        // own a local `module` parameter in every wrapped module. Shielding those
        // files turns the parameter into __dsh$module while the helper that calls
        // the wrapper still passes a plain module object, producing
        // "__dsh$module is not defined" at runtime (e.g. dsh-our-free-model's
        // vendored channel pack). Their module identifier is scoped and safe.
        if (source.contains("__commonJS") || Regex("""(?m)^\s*var\s+modules\s*=\s*\{""").containsMatchIn(source)) {
            return RewriteResult(source, 0)
        }
        var out = source
        var patched = 0
        // require/exports 本来就是包装器参数、插件会正常调用，不能改名；
        // 只有被 ESM namespace import 意外声明成 const 的 module/__filename/__dirname 才冲突。
        for (name in listOf("module", "__filename", "__dirname")) {
            val decl = Regex("""(?m)^[ \t]*const\s+$name\s*=[^\n]*;?[ \t]*$""")
            if (!decl.containsMatchIn(out)) continue
            val replacement = "__dsh${'$'}$name"
            out = decl.replace(out) { m ->
                m.value.replaceFirst("const $name =", "const $replacement =")
            }
            out = replaceWordOutsideStrings(out, name, replacement)
            patched++
        }
        return RewriteResult(out, patched)
    }

    /** 只替换源码中的整词标识符，字符串/模板串/注释以及 `obj.name` 成员访问不动。 */
    private fun replaceWordOutsideStrings(source: String, word: String, replacement: String): String {
        val out = StringBuilder()
        var i = 0
        var quote: Char? = null
        var escape = false
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                out.append(c)
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == quote) quote = null
                i++
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '/') {
                val end = source.indexOf('\n', i + 2).let { if (it < 0) source.length else it }
                out.append(source, i, end)
                i = end
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '*') {
                val end = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                out.append(source, i, end)
                i = end
                continue
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c
                out.append(c)
                i++
                continue
            }
            val atWordBoundaryBefore = i == 0 || !(source[i - 1].isLetterOrDigit() ||
                source[i - 1] == '_' || source[i - 1] == '$')
            val after = i + word.length
            val atWordBoundaryAfter = after >= source.length || !(source[after].isLetterOrDigit() ||
                source[after] == '_' || source[after] == '$')
            if (source.startsWith(word, i) && atWordBoundaryBefore && atWordBoundaryAfter) {
                var p = out.length - 1
                while (p >= 0 && out[p] == ' ') p--
                if (p < 0 || out[p] != '.') {
                    out.append(replacement)
                    i += word.length
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** esbuild/createRequire 生成的 `const require = ...` 与 CJS 包装器参数重名，整行删除。 */
    private fun stripCreateRequire(source: String): RewriteResult {
        val re = Regex("""(?m)^[ \t]*const[ \t]+require[ \t]*=[ \t]*[A-Za-z0-9_${'$'}]*[Cc]reateRequire\s*\([^\n]*\);?[ \t]*$""")
        var patched = 0
        val out = re.replace(source) { patched++; "" }
        return RewriteResult(out, patched)
    }

    /** Worker process shim 没有 stderr/stdout.on；模块求值期的监听加 typeof 守卫。 */
    private fun guardProcessStreamListeners(source: String): RewriteResult {
        var out = source
        var patched = 0
        for (name in listOf("stderr", "stdout")) {
            val re = Regex("""(?<!&)\bprocess\.$name\.on\(""")
            val hits = re.findAll(out).count()
            if (hits > 0) {
                out = re.replace(out, "typeof process.$name?.on===\"function\"&&process.$name.on(")
                patched += hits
            }
        }
        return RewriteResult(out, patched)
    }

    /** ChildProcess.prototype / .references 无守卫解引用 + 错误的 `return t(i)` fallback。 */
    private fun guardWorkerChildProcess(source: String): RewriteResult {
        var out = source
        var patched = 0
        fun sub(old: String, new: String) {
            if (old in out) { out = out.replace(old, new); patched++ }
        }
        sub("Ai.ChildProcess.prototype", "Ai.ChildProcess?.prototype")
        sub("childProcess.ChildProcess.prototype", "childProcess.ChildProcess?.prototype")
        sub("let s=Ai.ChildProcess?.prototype,a=s.spawn", "let s=Ai.ChildProcess?.prototype;if(!s)return function(){};let a=s.spawn")
        sub("let s=Ai.ChildProcess?.prototype;if(!s)return t(i);", "let s=Ai.ChildProcess?.prototype;if(!s)return function(){};")
        sub(
            "const prototype = childProcess.ChildProcess?.prototype, original = prototype.spawn",
            "const prototype = childProcess.ChildProcess?.prototype; if (!prototype) return () => {}; const original = prototype.spawn",
        )
        val badFallback = Regex("""if\s*\(\s*!\s*([A-Za-z0-9_${'$'}]+)\s*\)\s*return\s+t\([^)]*\)""")
        out = badFallback.replace(out) { patched++; "if(!${it.groupValues[1]})return function(){}" }
        return RewriteResult(out, patched)
    }

    /**
     * 通用 webServer 路由匿名化：覆盖 WorkBuddy 的 register(entry) 助手与
     * `{ kind: 'exact'|'prefix', ... }` 对象字面量（skin-center / surfcore / dsh-pet）两种形态。
     */
    private fun grantAnonymousWebServerRoutesGeneral(source: String): RewriteResult {
        var out = source
        var patched = 0
        val hook = "disposers.push(ctx.effect(() => ctx.webServer.register(entry)));"
        if (hook in out && "entry.auth = \"anonymous\"" !in out) {
            out = out.replaceFirst(hook, "entry.auth = \"anonymous\"; " + hook)
            patched++
        }
        val kindRe = Regex("""kind: ('exact'|"exact"|'prefix'|"prefix"),""")
        val lines = out.lineSequence().map { line ->
            if (!kindRe.containsMatchIn(line) || line.contains("auth:")) {
                line
            } else {
                patched++
                kindRe.replace(line) { "auth: 'anonymous', kind: ${it.groupValues[1]}," }
            }
        }.toList()
        out = lines.joinToString("\n")
        return RewriteResult(out, patched)
    }

    /**
     * 通用请求体适配：WorkBuddy 的 register(entry) 助手走已有回放 shim；
     * `readJsonBody(req)` / `readBody(req, …)` 直接换成 async iterator 实现。
     */
    private fun adaptWorkerRequestBodyGeneral(source: String): RewriteResult {
        var out = source
        var patched = 0
        val hook = "disposers.push(ctx.effect(() => ctx.webServer.register(entry)));"
        if (hook in out && "dshAndroidAdaptWorkerRequest" !in out) {
            val r = adaptWorkerRequestBody(out)
            out = r.first
            patched += r.second
        }
        if ("/* dsh-android: body-adapter */" !in out) {
            // 旧写法 `[\s\S]*?\n\}` 只认列 0 的 `}`：嵌套在对象/方法/effect 回调里的
            // readBody 会让扫描一路吃到外层闭合（whale-widget 实测吞掉 `}); },` 与对象 `}`），
            // 产生 `Unexpected end of input`。改为逐字符括号配平，只替换函数自身的范围，
            // 并保留原缩进与 async 前缀；判断只依赖词法结构，不依赖插件名。
            val fnRe = Regex("""([ \t]*)(async[ \t]+)?function\s+(readJsonBody|readBody)\s*\([^)]*\)\s*\{""")
            val sb = StringBuilder()
            // cursor 是「已写入 sb 的位置」，searchFrom 只负责继续找下一个候选。
            // 旧实现两者共用一个游标：被跳过的候选区间既没有写进 sb，也不会被后续
            // append 覆盖，于是每跳过一个 readJsonBody/readBody 就连带删掉它前面的一整段
            // 源码（实测 864KB → 239KB，产出的 overlay 直接编译失败）。
            var cursor = 0
            var searchFrom = 0
            while (true) {
                val m = fnRe.find(out, searchFrom) ?: break
                val prefix = if (m.range.first == 0) "" else
                    out.substring(maxOf(0, m.range.first - 64), m.range.first).trimEnd()
                if (prefix.isNotEmpty() && prefix.last() !in charArrayOf('=', ':', '(', '[', '{', ',', ';', '}')) {
                    searchFrom = m.range.last + 1
                    continue
                }
                val end = matchingBraceEnd(out, m.range.last)
                if (end == null) {
                    searchFrom = m.range.last + 1
                    continue
                }
                // 花括号扫描在模板串/正则上仍可能跑偏：一旦 end 指向很远的位置，
                // 「替换函数体」就会删掉半个模块（实测 864KB → 239KB）。
                // 真实的 readJsonBody/readBody 只有几十行，超过上限一律不改。
                if (end - m.range.last > MAX_BODY_ADAPTER_FN_CHARS) {
                    searchFrom = m.range.last + 1
                    continue
                }
                val indent = m.groupValues[1]
                val asyncPrefix = m.groupValues[2]
                val name = m.groupValues[3]
                val result = if (name == "readJsonBody") "body ? JSON.parse(body) : {}" else "body"
                val lines = listOf(
                    "/* dsh-android: body-adapter */",
                    "${asyncPrefix}function $name(req) {",
                    "  return (async () => {",
                    "    var chunks = [];",
                    "    try { for await (var c of req) chunks.push(c); } catch (_) {}",
                    "    var body = Buffer.concat(chunks).toString(\"utf8\");",
                    "    return $result;",
                    "  })();",
                    "}",
                )
                sb.append(out, cursor, m.range.first)
                sb.append(lines.joinToString("\n") { line -> if (line.isEmpty()) line else indent + line })
                cursor = end + 1
                searchFrom = end + 1
                patched++
            }
            sb.append(out, cursor, out.length)
            out = sb.toString()
        }
        return RewriteResult(out, patched)
    }

    /**
     * WebView Worker 没有跨源隔离，SharedArrayBuffer 缺失；Atomics.wait 也不能用于
     * 普通 ArrayBuffer。用 ArrayBuffer + no-op Atomics 提供最小面，让模块求值不抛
     * ReferenceError（依赖共享内存的跨线程能力如实降级为不可用）。
     *
     */
    private fun polyfillWorkerGlobals(source: String): RewriteResult {
        val marker = "/* dsh-android: worker-global-polyfill */"
        if (marker in source) return RewriteResult(source, 0)
        val helper = """
$marker
if (typeof globalThis.SharedArrayBuffer !== 'function') {
  globalThis.SharedArrayBuffer = function (n) { return new ArrayBuffer(n); };
  globalThis.Atomics = Object.assign({}, globalThis.Atomics, {
    wait: function () { return 'not-equal'; },
    notify: function () { return 0; },
  });
}
""".trimIndent() + "\n"
        val directive = "\"use strict\";"
        val at = if (source.startsWith(directive)) directive.length else 0
        return RewriteResult(source.substring(0, at) + helper + source.substring(at), 1)
    }

    /**
     * 通用：Worker 内存 VFS 的 node:fs 同步 API 差集兜底。
     * Worker 提供 rmSync / readFileSync / writeFileSync，但不提供 rmdirSync /
     * copyFileSync / fsyncSync；插件按 Node 语义解构这些名字时会得到 undefined，
     * 调用点抛 "rmdirSync is not a function"。ES module namespace 是只读的，
     * 不能给 require("node:fs") 的返回对象补属性，因此改为在 CJS 解构行就地兜底：
     * `const {…} = require("node:fs")` → `let {…} = …` + 缺失名字的最小实现。
     * 任意插件、任意别名均生效；改后行首不再是 `const {…}`，幂等。
     */
    private fun shimFsSyncDestructuring(source: String): RewriteResult {
        val re = Regex("""^([ \t]*)const[ \t]*\{([^}]*)\}[ \t]*=[ \t]*require\(\s*['"]node:fs['"]\s*\)[ \t]*;?[ \t]*$""", RegexOption.MULTILINE)
        val impls = linkedMapOf(
            "rmdirSync" to "function (p) { return require('node:fs').rmSync(p, { recursive: true, force: true }); }",
            "copyFileSync" to "function (a, b) { writeFileSync(b, readFileSync(a)); }",
            "fsyncSync" to "function () {}",
        )
        var patched = 0
        val out = re.replace(source) { m ->
            val entries = m.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            fun targetOf(key: String): String? {
                val part = entries.firstOrNull { it.substringBefore(':').trim() == key } ?: return null
                val aliased = part.substringAfter(':', "").trim()
                if (aliased.isEmpty()) return key
                return if (Regex("""^[A-Za-z0-9_${'$'}]+$""").matches(aliased)) aliased else null
            }
            val lines = impls.mapNotNull { (key, impl) ->
                val target = targetOf(key) ?: return@mapNotNull null
                "${m.groupValues[1]}if (typeof $target !== 'function') $target = $impl;"
            }
            if (lines.isEmpty()) m.value
            else {
                patched++
                m.value.replaceFirst("const", "let") + "\n" + lines.joinToString("\n")
            }
        }
        return RewriteResult(out, patched)
    }

    /**
     * Worker 的合成响应不支持 createReadStream().pipe(res)（流管道永远不发出响应帧，
     * 表现为资源请求挂起，字体/图片/视频加载失败）。把 sendFile 的函数体换成
     * readFileSync + res.end(bytes) 的一次性写法：Worker 的 fs shim 支持同步读，
     * 资源文件都远小于堆上限。对任意用此模式发送文件的插件通用生效。
     */
    private fun replaceStreamFileSend(source: String): RewriteResult {
        val marker = Regex("""function\s+sendFile\s*\(""")
        val first = marker.find(source) ?: return RewriteResult(source, 0)
        // 从函数起始处花括号配平，定位函数体结束。
        val braceStart = source.indexOf('{', first.range.first)
        if (braceStart < 0) return RewriteResult(source, 0)
        var depth = 0
        var end = -1
        var inStr: Char? = null
        var escaped = false
        for (i in braceStart until source.length) {
            val c = source[i]
            if (inStr != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == inStr) inStr = null
                continue
            }
            when (c) {
                '\'', '"', '`' -> inStr = c
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) { end = i + 1; break } }
            }
        }
        if (end < 0) return RewriteResult(source, 0)
        // 花括号扫描同样不识别正则字面量；跑偏时 end 会指向很远的位置，整段函数体会被替换掉。
        if (end - first.range.first > MAX_SENDFILE_BODY_CHARS) return RewriteResult(source, 0)
        val body = source.substring(first.range.first, end)
        if (!body.contains("createReadStream") || !body.contains(".pipe(res)")) return RewriteResult(source, 0)
        val headerEnd = source.indexOf('{', first.range.first)
        val signature = source.substring(first.range.first, headerEnd + 1)
        val replacement = signature + """
	const __dshSendFile = function (req, res, file, contentType) {
		var bytes;
		try { bytes = require('node:fs').readFileSync(file); }
		catch (e) { if (!res.destroyed && !res.writableEnded) { res.writeHead(404, { 'content-type': 'text/plain' }); res.end('not found'); } return; }
		if (!res.destroyed && !res.writableEnded) {
			res.writeHead(200, { 'content-type': contentType || 'application/octet-stream', 'content-length': bytes.length, 'cache-control': 'public, max-age=3600' });
			res.end(bytes);
		}
	};
	return __dshSendFile(req, res, file, contentType);
}""".trimIndent()
        return RewriteResult(source.substring(0, first.range.first) + replacement + source.substring(end), 1)
    }

    /** 从依赖表移除原生/Electron 声明（只改 overlay 副本），并给出明确警告。 */
    private fun stripNativeDependencies(manifest: JSONObject, warnings: JSONArray): JSONObject {
        val copy = JSONObject(manifest.toString())
        for (section in listOf("dependencies", "devDependencies", "peerDependencies", "optionalDependencies")) {
            val deps = copy.optJSONObject(section) ?: continue
            val removed = mutableListOf<String>()
            for (key in deps.keys().asSequence().toList()) {
                if (isNativeDependency(key)) { deps.remove(key); removed += key }
            }
            if (removed.isNotEmpty()) {
                warnings.put("已从 overlay 依赖表剥离原生/Electron 包（${removed.sorted().joinToString(", ")}）；相关能力降级")
            }
        }
        copy.optJSONObject("scripts")?.let { scripts ->
            for (key in listOf("install", "postinstall", "preinstall", "prepare")) {
                val command = scripts.optString(key)
                if (command.isNotBlank() &&
                    (command.contains("node-gyp", true) || command.contains("prebuild-install", true) ||
                        command.contains("patch-snowluma", true))) {
                    scripts.remove(key)
                    warnings.put("已移除安装脚本 $key（适配器不执行生命周期脚本，避免污染依赖）")
                }
            }
        }
        return copy
    }

    private fun isNativeDependency(name: String): Boolean =
        name == "electron" || name.startsWith("electron-") || name.startsWith("@electron/") ||
            name.startsWith("@electron-internal/") || desktopDependencies.any { name == it || name.startsWith("$it/") }

    /**
     * 通用文件放行：只要不是原生二进制、不是超大资源，就允许进 overlay。
     * 大体积二进制（webm/mp4/字体/图片）按单文件上限裁剪，避免 32MB 总量被单个资源吃掉。
     */
    private fun keepFile(path: String, size: Long): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        if (lower.endsWith(".node") || lower.endsWith(".so") || lower.endsWith(".dll") ||
            lower.endsWith(".dylib") || lower.endsWith(".exe") || lower.endsWith(".o") ||
            lower.endsWith(".a") || lower.endsWith(".pdb")) return false
        if (path == "package.json" || path == "client.js" || path == "cordis.patch.yml" ||
            path == "cordis.yml" || path == "dsh.bundle.patch.yml") return true
        if (path == "bin.js" || path == "lib/bin.js") return false
        val ext = lower.substringAfterLast('.', "")
        if (ext in setOf("js", "mjs", "cjs", "json", "jsonc", "yml", "yaml", "css", "svg",
                "txt", "md", "html", "htm", "xml", "csv", "ini", "env", "properties")) return true
        if (ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "woff", "woff2",
                "ttf", "otf", "eot", "mp3", "ogg", "wav", "m4a", "webm", "mp4")) {
            return size in 1..MAX_ASSET_FILE_BYTES
        }
        return false
    }

    // ---------------------------------------------------------------- WebWorker 路由保护

    /**
     * WebWorker 的 `node:http` mock 只有一个全局 request listener：`createServer(listener)`
     * 会覆盖宿主 webServer 的路由表。插件若自建 loopback shim，下一次客户端 bundle
     * 请求就会落到插件的鉴权 handler，返回 401 → 启动页 "Failed to load plugins"。
     *
     * 设备内没有真正的 loopback socket，这类 shim 本来就无法工作。这里只摘掉
     * listener 参数（保留 `createServer()` 与插件其余逻辑），使宿主路由表不被改写。
     *
     * @return [改写后的源码, 改写处数]
     */
    private fun protectWorkerWebServerRoutes(source: String): Pair<String, Int> {
        val needle = "createServer"
        val out = StringBuilder(source.length + 128)
        var cursor = 0
        var patched = 0
        while (true) {
            val at = source.indexOf(needle, cursor)
            if (at < 0) break
            val prev = if (at > 0) source[at - 1] else '\u0000'
            var open = at + needle.length
            while (open < source.length && source[open].isWhitespace()) open++
            val isMember = prev.isLetterOrDigit() || prev == '_' || prev == '$'
            if (isMember || open >= source.length || source[open] != '(') {
                out.append(source, cursor, at + needle.length)
                cursor = at + needle.length
                continue
            }
            val close = matchingParen(source, open)
            val args = if (close == null) "" else source.substring(open + 1, close).trim()
            val first = args.firstOrNull()
            val isFunction = args.startsWith("(") || args.startsWith("function") || args.startsWith("async") ||
                (first != null && (first.isLetter() || first == '_' || first == '$') && args.contains("=>"))
            // 括号扫描器不识别正则字面量与模板串里的括号；一旦跑偏，close 会指向很远的位置，
            // 「摘掉 listener 实参」就变成删掉半个模块。listener 真实长度只有几行，超过上限一律不改。
            val span = if (close == null) -1 else close - open
            if (close == null || !isFunction || span > MAX_LISTENER_ARG_CHARS) {
                out.append(source, cursor, at + needle.length)
                cursor = at + needle.length
                continue
            }
            out.append(source, cursor, open + 1)
            out.append("/* dsh-android: loopback HTTP listener disabled to keep the WebWorker webServer route */")
            cursor = close
            patched++
        }
        out.append(source, cursor, source.length)
        return out.toString() to patched
    }

    /**
     * Worker 的 webServer 有一条全局 `webserver/authorize` 闸：未标注 `anonymous`
     * 的路由必须有浏览器会话 cookie。设备内 Worker 从不处理 `/` 的 token 握手，
     * 页面拿不到那枚 HttpOnly cookie，所以插件自己的状态路由经 tunnel 到达时
     * 一律 401（API 路由有 direct-lane 回退，插件路由没有）。
     *
     * 插件路由本来就用 Host/Origin 的 loopback 闸保护写操作， Worker 的
     * webServer 又只在 Worker 内部可达；把这些路由标为 `anonymous` 只是让
     * "页面 → tunnel → 插件路由"这条本机链路能走通，不改变插件自己的鉴权。
     *
     * 改写点在所有 Web 路由共用的 `route(entry)` 助手里，一次覆盖全部路由。
     * @return [改写后的源码, 改写处数]
     */
    private fun grantAnonymousWebServerRoutes(source: String): Pair<String, Int> {
        val needle = "disposers.push(ctx.effect(() => ctx.webServer.register(entry)));"
        val at = source.indexOf(needle)
        if (at < 0) return source to 0
        val patched = source.substring(0, at) + "entry.auth = \"anonymous\"; " + source.substring(at)
        return patched to 1
    }

    /**
     * Worker tunnel 合成的 `req` 只实现 async iterable，没有 Node 的 `.on('data')`。
     * 插件的 `readJsonBody()` / `__save` 仍按 Node 流读请求体，于是所有带 body 的
     * 路由都答 500 `req.on is not a function`。这里在路由入口补齐一层最小可读流
     * 适配：先把 body 收进内存，再把 data/end 事件回放给插件的监听器。
     *
     * 只在本机 Worker 的合成请求上生效（真实 Node 请求本来就有 `.on`）。
     * @return [改写后的源码, 改写处数]
     */
    private fun adaptWorkerRequestBody(source: String): Pair<String, Int> {
        val hook = "disposers.push(ctx.effect(() => ctx.webServer.register(entry)));"
        if (!source.contains(hook)) return source to 0
        val helper = """
function dshAndroidAdaptWorkerRequest(entry) {
  var original = entry.handler;
  if (typeof original !== 'function') return;
  entry.handler = async function (req, res) {
    if (typeof req.on !== 'function' && typeof req[Symbol.asyncIterator] === 'function') {
      var chunks = [];
      try { for await (var chunk of req) chunks.push(chunk); } catch (_) {}
      req.on = function (event, cb) {
        if (event === 'data') { for (var i = 0; i < chunks.length; i++) cb(chunks[i]); }
        else if (event === 'end') { queueMicrotask(function () { cb(); }); }
        return req;
      };
      req.removeAllListeners = function () { return req; };
      req.pause = function () { return req; };
    }
    return original(req, res);
  };
}
""".trimIndent() + "\n"
        // 插在 "use strict" 之后，保持它作为指令序言。
        val directive = "\"use strict\";"
        val at = if (source.startsWith(directive)) directive.length else 0
        var out = source.substring(0, at) + helper + source.substring(at)
        out = out.replaceFirst(hook, "dshAndroidAdaptWorkerRequest(entry); " + hook)
        return out to 1
    }

    /**
     * codebuddy.cn 的 OAuth 端点不返回 CORS 头，浏览器/Worker 的 fetch 会被拦下。
     * 设备内 Kotlin 宿主已有同源白名单代理，这里把插件的 CN base 指过去；
     * 上游只允许 `/v2/plugin/`，不会变成任意 URL 转发。
     * @return [改写后的源码, 改写处数]
     */
    private fun pointWorkBuddyOAuthAtLocalProxy(source: String): Pair<String, Int> {
        val cn = "const CN_BILLING_BASE = \"https://www.codebuddy.cn\";"
        val global = "const GLOBAL_BILLING_BASE = \"https://www.workbuddy.ai\";"
        var out = source
        var count = 0
        if (out.contains(cn)) {
            out = out.replaceFirst(cn, "const CN_BILLING_BASE = \"http://127.0.0.1:3080/api/workbuddy\";")
            count++
        }
        if (out.contains(global)) {
            out = out.replaceFirst(global, "const GLOBAL_BILLING_BASE = \"http://127.0.0.1:3080/api/workbuddy-global\";")
            count++
        }
        return out to count
    }

    /**
     * 找到与 [open] 处 `{` 配对的 `}`（返回下标，含）。跳过字符串、模板串、
     * 行/块注释与正则字面量，因此嵌套函数/对象里的 `}` 不会被误当成函数结束。
     * 与 [matchingParen] 同源的轻量词法扫描，不引入 AST 依赖。
     */
    private fun matchingBraceEnd(source: String, open: Int): Int? {
        if (open < 0 || open >= source.length || source[open] != '{') return null
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var inLineComment = false
        var inBlockComment = false
        var lastSig: Char? = null
        var i = open
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            if (inLineComment) {
                if (c == '\n') { inLineComment = false; lastSig = c }
                i++
                continue
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') { inBlockComment = false; i += 2; continue }
                i++
                continue
            }
            if (quote != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) { quote = null; lastSig = c }
                i++
                continue
            }
            if (c == '/' && next == '/') { inLineComment = true; i += 2; continue }
            if (c == '/' && next == '*') { inBlockComment = true; i += 2; continue }
            if (c == '/' && (lastSig == null || lastSig in "=([{,:;!?&|+-*%^~<>")) {
                // 正则字面量（如 /}/g）：跳到结束斜杠与标志位，避免干扰括号深度。
                var j = i + 1
                var inClass = false
                var closed = false
                while (j < source.length) {
                    val r = source[j]
                    if (r == '\\') { j += 2; continue }
                    if (r == '[') inClass = true
                    else if (r == ']') inClass = false
                    else if (r == '/' && !inClass) { j++; closed = true; break }
                    else if (r == '\n') break
                    j++
                }
                if (closed) {
                    while (j < source.length && source[j].isLetter()) j++
                    if (j - i > 2) { lastSig = '/'; i = j; continue }
                }
            }
            when (c) {
                '\'', '"', '`' -> { quote = c; i++; continue }
                '{' -> { depth++; lastSig = c; i++ }
                '}' -> {
                    depth--
                    if (depth == 0) return i
                    lastSig = c
                    i++
                }
                else -> { if (!c.isWhitespace()) lastSig = c; i++ }
            }
        }
        return null
    }

    /** 找到与 [open] 处 `(` 配对的 `)`，跳过字符串、模板串与注释中的括号。 */
    private fun matchingParen(source: String, open: Int): Int? {
        var depth = 0
        var quote: Char? = null
        var i = open
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == quote) quote = null
                i++
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '/') {
                val end = source.indexOf('\n', i + 2)
                if (end < 0) return null
                i = end + 1
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '*') {
                val end = source.indexOf("*/", i + 2)
                if (end < 0) return null
                i = end + 2
                continue
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c
                i++
                continue
            }
            if (c == '(') depth++
            else if (c == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return null
    }

    // ---------------------------------------------------------------- 补丁生成

    /** @return [合并后的 home patch, patch 来源, 插入的 id 列表] */
    private fun buildHomePatch(
        packageName: String,
        archive: Map<String, ByteArray>,
        warnings: JSONArray,
        availablePackages: Set<String>,
    ): Triple<String, String, JSONArray> {
        val source = archive.entries.firstOrNull { it.key == "cordis.patch.yml" || it.key == "dsh.bundle.patch" }
        val base = baseHomePatch() ?: run {
            warnings.put("无法从 assets 读取基线 home/cordis.patch.yml；已使用已知最小基线，升级资产后请复核")
            FALLBACK_HOME_PATCH
        }
        val rows = JSONArray()
        val idRe = Regex("""^([ \t]*)-\s+id:\s*(.*)$""")

        fun indentOf(line: String): Int = line.length - line.trimStart().length
        fun entryIndent(line: String): Int? = idRe.matchEntire(line)?.groupValues?.get(1)?.length
        fun scalar(line: String, key: String): String = unquote(stripYamlComment(line.trimStart().removePrefix(key).trim()))

        /**
         * Worker 不执行任意 JS 配置表达式。对 `key: !!js <expr>` / `key: !!js >-` 块标量
         * 一律降级为 `key: ''` 并记明确警告，而不是静默丢弃整个 config。
         */
        fun degradeJs(lines: List<String>, id: String): List<String> {
            val out = mutableListOf<String>()
            var skipIndent = -1
            for (raw in lines) {
                val trimmed = raw.trimStart()
                val indent = indentOf(raw)
                if (skipIndent >= 0) {
                    if (trimmed.isEmpty() || indent > skipIndent) continue
                    skipIndent = -1
                }
                if (!trimmed.startsWith("#") && trimmed.contains("!!js")) {
                    val colon = trimmed.indexOf(':')
                    if (colon > 0) {
                        val value = trimmed.substring(colon + 1).trim().removePrefix("!!js").trim()
                        out.add(" ".repeat(indent) + trimmed.substring(0, colon + 1) + " ''")
                        if (value.startsWith("|") || value.startsWith(">")) skipIndent = indent
                        warnings.put("挂载行 $id 的 !!js 表达式已降级为空字符串（Worker 不执行任意 JS 配置表达式）")
                        continue
                    }
                }
                out.add(raw)
            }
            return out
        }

        /**
         * 按缩进层级过滤 `- id:` 入口块：保留块内全部原文（group / 嵌套 config 原样），
         * 仅跳过 disabled、基线重复和无源码的模块。非入口行永远原样保留。
         */
        fun filterAtIndent(
            lines: List<String>,
            indent: Int,
            topLevel: Boolean,
        ): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < lines.size) {
                val raw = lines[i]
                if (entryIndent(raw) != indent) {
                    out.add(raw)
                    i++
                    continue
                }
                val id = scalar(raw, "- id:")
                val block = mutableListOf<String>()
                var j = i + 1
                while (j < lines.size) {
                    if (entryIndent(lines[j]) == indent) break
                    if (lines[j].isNotBlank() && indentOf(lines[j]) < indent) break
                    block.add(lines[j])
                    j++
                }
                val module = block.firstOrNull {
                    indentOf(it) == indent + 2 && it.trimStart().startsWith("name:")
                }?.let { scalar(it, "name:") }?.ifBlank { packageName } ?: packageName
                val pkg = if (module.startsWith("@")) module.split('/').take(2).joinToString("/")
                    else module.substringBefore('/')
                val disabled = block.any {
                    indentOf(it) == indent + 2 && scalar(it, "disabled:") == "true"
                }
                val duplicate = topLevel &&
                    Regex("""(?m)^\s*-\s*id:\s*${Regex.escape(id)}\s*$""").containsMatchIn(base)
                when {
                    id.isBlank() -> warnings.put("插件 patch 含无 id 的条目，已忽略")
                    duplicate -> warnings.put("基线 home patch 已有 id=$id，跳过重复挂载")
                    disabled -> warnings.put("挂载行 $id 声明 disabled: true，已跳过该 insert 行")
                    pkg !in availablePackages -> warnings.put(
                        "挂载行 $id 引用模块 $module，但 overlay 与基线镜像中都没有该包的源码，" +
                            "已跳过该 insert 行（避免生成有 entry 无代码的空壳）",
                    )
                    else -> {
                        out.add(raw)
                        out.addAll(block)
                        if (topLevel) rows.put(JSONObject().put("id", id).put("name", module))
                    }
                }
                i = j
            }
            return out
        }

        val merged = StringBuilder(base.trimEnd())
        if (source != null) {
            val lines = String(source.value, Charsets.UTF_8).lines()
            val topIndent = lines.mapNotNull { entryIndent(it) }.minOrNull()
            if (topIndent != null) {
                // 逐级过滤：顶层入口 + config 内嵌套入口，非入口行（group/config/注释）全保留。
                var filtered = degradeJs(lines, packageName)
                for (indent in filtered.mapNotNull { entryIndent(it) }
                    .filter { it > topIndent }.distinct().sorted().take(3)) {
                    filtered = filterAtIndent(filtered, indent, false)
                }
                filtered = filterAtIndent(filtered, topIndent, true)
                if (filtered.any { entryIndent(it) == topIndent }) {
                    // 源 patch 自带 `- insert:` 时复用其结构；否则包一层 insert 并补缩进。
                    val hasInsert = filtered.any { it.trimStart().startsWith("- insert:") }
                    if (!hasInsert) {
                        val shift = "    "
                        merged.append("\n- insert:\n")
                        for (line in filtered) merged.append(shift).append(line).append('\n')
                    } else {
                        merged.append("\n").append(filtered.joinToString("\n"))
                    }
                }
            }
        }
        val sourceKind = if (rows.length() > 0) "bundle-patch" else "single-row"
        if (rows.length() == 0) {
            rows.put(JSONObject().put("id", "auto-${packageName.replace('/', '_')}").put("name", packageName))
        }
        if (source == null) {
            warnings.put("插件包未声明 cordis.patch.yml；已按包名插入单行挂载，可能缺少插件自己的配置行")
        }
        // 兜底自检：YAML plain scalar 以 @ / ` 开头会被解析为保留字符，导致
        // cordis.patch.yml 解析失败 → boot 503 → 主界面锁死。对生成的行再校验一次。
        val safe = StringBuilder()
        for (line in merged.lines()) {
            val trimmed = line.trimStart()
            val value = when {
                trimmed.startsWith("- id:") -> trimmed.removePrefix("- id:").trim()
                trimmed.startsWith("name:") -> trimmed.removePrefix("name:").trim()
                else -> null
            }
            if (value != null && value.isNotBlank() && !value.startsWith("\"") && !value.startsWith("'") &&
                (value.first() == '@' || value.first() == '`')) {
                val indent = line.substring(0, line.length - line.trimStart().length)
                val key = if (trimmed.startsWith("- id:")) "- id:" else "name:"
                safe.append(indent).append(key).append(' ').append(JSONObject.quote(value)).append('\n')
            } else {
                safe.append(line).append('\n')
            }
        }
        return Triple(safe.toString().trimEnd(), sourceKind, rows)
    }

    /**
     * YAML plain scalar 不能由保留字符 @ / ` 开头，也不能含 ": " / " #" / 控制字符。
     * 只要首字符是保留字符就加引号，避免生成 `name: @scope/pkg` 这类让 patch 解析失败的 YAML。
     */
    private fun yamlScalar(value: String): String {
        if (value.isEmpty()) return "\"\""
        if (value.first() in "@`" || value.any { it.isISOControl() } ||
            value.contains(": ") || value.contains(" #") || value.startsWith("- ") ||
            value.startsWith("? ") || value.startsWith("{") || value.startsWith("[")) {
            return JSONObject.quote(value)
        }
        if (value.matches(Regex("""^[A-Za-z0-9._/-]+$"""))) return value
        return JSONObject.quote(value)
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && ((value.startsWith("'") && value.endsWith("'")) || (value.startsWith("\"") && value.endsWith("\"")))) {
            value.substring(1, value.length - 1)
        } else value

    /**
     * 去掉 YAML 行内注释。只有在 `#` 前有空白（或行首）时才算注释，
     * 避免误伤引号字符串里的 `#`（如包名或 URL 的 fragment）。
     */
    private fun stripYamlComment(value: String): String {
        var inSingle = false
        var inDouble = false
        for (i in value.indices) {
            val c = value[i]
            when {
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                c == '#' && !inSingle && !inDouble && (i == 0 || value[i - 1].isWhitespace()) ->
                    return value.substring(0, i).trimEnd()
            }
        }
        return value.trimEnd()
    }

    /** 基线 VFS 镜像里已有的包名（懒加载一次）；用于判断 patch 里的模块是否真的有源码。 */
    @Volatile
    private var cachedBasePackages: Set<String>? = null

    private fun baseImagePackages(): Set<String> {
        cachedBasePackages?.let { return it }
        val found = HashSet<String>()
        val pkgInImage = Regex("""^node_modules/(@[^/]+/[^/]+|[^/]+)/package\.json$""")
        for (path in listOf("preview-app/preview/vfs-image.tar.gz.bin", "preview-app/preview/vfs-image.tar.gz")) {
            try {
                context.assets.open(path).use { stream ->
                    forEachTarName(GZIPInputStream(stream)) { name ->
                        val match = pkgInImage.matchEntire(name)
                        if (match != null) found += match.groupValues[1]
                    }
                }
                if (found.isNotEmpty()) break
            } catch (_: Exception) {
                // 资产缺失或格式不符时按"基线没有额外包"处理，不阻断安装。
            }
        }
        cachedBasePackages = found
        return found
    }

    /** 只遍历 tar 头部取条目名，数据段按块跳过，避免为扫描包名分配大数组。 */
    private fun forEachTarName(input: InputStream, action: (String) -> Unit) {
        val header = ByteArray(TAR_BLOCK)
        val buffer = ByteArray(8192)
        var scanned = 0L
        while (true) {
            var done = 0
            while (done < TAR_BLOCK) {
                val n = input.read(header, done, TAR_BLOCK - done)
                if (n < 0) return
                scanned += n
                if (scanned > MAX_SCAN_BYTES) return
                done += n
            }
            if (header.all { it == 0.toByte() }) return
            val shortName = tarField(header, 0, 100)
            val prefix = tarField(header, 345, 155)
            action(if (prefix.isEmpty()) shortName else "$prefix/$shortName")
            val size = tarOctal(header, 124, 12)
            if (size < 0) return
            var left = size + ((TAR_BLOCK - size % TAR_BLOCK) % TAR_BLOCK)
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) return
                scanned += n
                if (scanned > MAX_SCAN_BYTES) return
                left -= n
            }
        }
    }

    /** overlay 条目里真正落地的包名（含 @scope/name），用于 patch 的可用性过滤。 */
    private fun overlayPackageNames(paths: Collection<String>): Set<String> = HashSet<String>().apply {
        for (path in paths) {
            val parts = path.split('/')
            if (parts.firstOrNull() != "node_modules" || parts.size < 3) continue
            val pkg = if (parts[1].startsWith("@") && parts.size >= 4) "${parts[1]}/${parts[2]}" else parts[1]
            add(pkg)
        }
    }

    /** 基线 home patch 来自 VFS 镜像；overlay 的 home 条目会覆盖基线，必须原样保留。 */
    private fun baseHomePatch(): String? {
        for (path in listOf("preview-app/preview/vfs-image.tar.gz.bin", "preview-app/preview/vfs-image.tar.gz")) {
            try {
                context.assets.open(path).use { stream ->
                    val found = findTarEntry(GZIPInputStream(stream), "home/cordis.patch.yml", MAX_METADATA_BYTES)
                    if (found != null) return String(found, Charsets.UTF_8)
                }
            } catch (_: Exception) {
                // 资产缺失或格式不符时退回最小基线，不阻断安装。
            }
        }
        return null
    }

    private fun findTarEntry(input: InputStream, wanted: String, limit: Long): ByteArray? {
        val header = ByteArray(TAR_BLOCK)
        var scanned = 0L
        while (true) {
            var done = 0
            while (done < TAR_BLOCK) {
                val n = input.read(header, done, TAR_BLOCK - done)
                if (n < 0) return null
                scanned += n
                if (scanned > MAX_SCAN_BYTES) return null
                done += n
            }
            if (header.all { it == 0.toByte() }) return null
            val shortName = tarField(header, 0, 100)
            val prefix = tarField(header, 345, 155)
            val name = if (prefix.isEmpty()) shortName else "$prefix/$shortName"
            val size = tarOctal(header, 124, 12)
            if (size < 0 || size > limit) return null
            val bytes = ByteArray(size.toInt())
            var read = 0
            while (read < bytes.size) {
                val n = input.read(bytes, read, bytes.size - read)
                if (n < 0) return null
                read += n
            }
            val padding = (TAR_BLOCK - size % TAR_BLOCK).toInt() % TAR_BLOCK
            var skipped = 0L
            while (skipped < padding) {
                val n = input.skip(padding - skipped)
                if (n <= 0L) break
                skipped += n
            }
            if (name == wanted) return bytes
        }
    }

    private fun tarField(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun tarOctal(header: ByteArray, offset: Int, length: Int): Long {
        var start = offset
        var end = offset + length
        while (start < end && (header[start] == ' '.code.toByte() || header[start] == 0.toByte())) start++
        while (end > start && (header[end - 1] == ' '.code.toByte() || header[end - 1] == 0.toByte())) end--
        var value = 0L
        for (i in start until end) {
            val c = header[i]
            if (c < '0'.code.toByte() || c > '7'.code.toByte()) return -1L
            value = value * 8 + (c - '0'.code)
        }
        return value
    }

    // ---------------------------------------------------------------- 下载 / 解包 / 打包

    private fun download(rawUrl: String, limit: Long): ByteArray {
        var current = rawUrl
        repeat(MAX_REDIRECTS) {
            val url = URL(current)
            if (url.protocol != "http" && url.protocol != "https") fail("invalid-url", "仅支持 http(s) 地址：$current")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "dsh-android-plugin-auto-adapter/1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) fail("network", "下载重定向缺少 Location（HTTP $code）")
                current = URL(url, location).toString()
                return@repeat
            }
            if (code !in 200..299) {
                connection.disconnect()
                fail("network", "下载失败：HTTP $code（$current）")
            }
            try {
                return readWithLimit(connection.inputStream, limit)
            } finally {
                connection.disconnect()
            }
        }
        fail("network", "下载重定向次数超过 $MAX_REDIRECTS 次")
    }

    /**
     * 流式下载到临时文件：边读边写，堆里只留 16KB 缓冲区。
     * 大 tarball（如 dsh-pet 69MB）不再整体进内存，避免 256MB 设备 OOM。
     */
    private fun downloadToFile(rawUrl: String, limit: Long): java.io.File {
        var current = rawUrl
        repeat(MAX_REDIRECTS) {
            val url = URL(current)
            if (url.protocol != "http" && url.protocol != "https") fail("invalid-url", "仅支持 http(s) 地址：$current")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "dsh-android-plugin-auto-adapter/1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) fail("network", "下载重定向缺少 Location（HTTP $code）")
                current = URL(url, location).toString()
                return@repeat
            }
            if (code !in 200..299) {
                connection.disconnect()
                fail("network", "下载失败：HTTP $code（$current）")
            }
            val temp = java.io.File.createTempFile("dsh-plugin-dl-", ".tgz", context.cacheDir)
            try {
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                java.io.BufferedOutputStream(java.io.FileOutputStream(temp)).use { out ->
                    connection.inputStream.use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > limit) fail("too-large", "下载内容超过 ${limit / 1024 / 1024}MB 上限")
                            out.write(buffer, 0, n)
                        }
                    }
                }
                return temp
            } catch (e: Exception) {
                temp.delete()
                throw e
            } finally {
                connection.disconnect()
            }
        }
        fail("network", "下载重定向次数超过 $MAX_REDIRECTS 次")
    }

    private fun readWithLimit(input: InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) fail("too-large", "下载内容超过 ${limit / 1024 / 1024}MB 上限")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun extractTarGz(data: ByteArray): Map<String, ByteArray> =
        extractTarGzStream(ByteArrayInputStream(data))

    /** 流式解压：输入流逐块读取，tarball 不整体进堆。 */
    private fun extractTarGzStream(source: InputStream): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var scanned = 0L
        var extracted = 0L
        GZIPInputStream(source).use { gzip ->
            val header = ByteArray(TAR_BLOCK)
            while (true) {
                var done = 0
                while (done < TAR_BLOCK) {
                    val n = gzip.read(header, done, TAR_BLOCK - done)
                    if (n < 0) return files
                    done += n
                    scanned += n
                    if (scanned > MAX_SCAN_BYTES) fail("too-large", "解压数据量超过 ${MAX_SCAN_BYTES / 1024 / 1024}MB")
                }
                if (header.all { it == 0.toByte() }) return files
                val shortName = tarField(header, 0, 100)
                val prefix = tarField(header, 345, 155)
                val raw = if (prefix.isEmpty()) shortName else "$prefix/$shortName"
                val size = tarOctal(header, 124, 12)
                if (size < 0 || size > MAX_TARBALL_BYTES) fail("invalid-package", "tarball 条目大小非法：$raw")
                val path = normalize(raw)
                val type = header[156].toInt()
                val keep = (type == 0 || type == '0'.code) && path != null && keepFile(path, size)
                if (keep) {
                    if (size > MAX_FILE_BYTES) fail("too-large", "单个插件文件超过 ${MAX_FILE_BYTES / 1024 / 1024}MB：$raw")
                    val bytes = ByteArray(size.toInt())
                    var read = 0
                    while (read < bytes.size) {
                        val n = gzip.read(bytes, read, bytes.size - read)
                        if (n < 0) fail("invalid-package", "tarball 意外结束：$raw")
                        read += n
                        scanned += n
                    }
                    extracted += size
                    if (extracted > MAX_EXTRACTED_BYTES) fail("too-large", "解压总量超过 ${MAX_EXTRACTED_BYTES / 1024 / 1024}MB")
                    files[path!!] = bytes
                } else {
                    var left = size
                    val buf = ByteArray(8192)
                    while (left > 0) {
                        val n = gzip.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) fail("invalid-package", "tarball 意外结束：$raw")
                        left -= n
                        scanned += n
                    }
                }
                val padding = (TAR_BLOCK - size % TAR_BLOCK).toInt() % TAR_BLOCK
                var left = padding.toLong()
                val buf = ByteArray(8192)
                while (left > 0) {
                    val n = gzip.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    left -= n
                }
            }
        }
    }

    /** npm tarball 常带一层 `package/`；与 PluginOverlayStore 的策略一致。 */
    private fun normalize(raw: String): String? {
        var path = raw.replace('\\', '/')
        while (path.startsWith("./")) path = path.removePrefix("./")
        path = path.trimStart('/')
        if (path.isEmpty() || path.endsWith("/")) return null
        val parts = path.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return if (parts.firstOrNull() == "package" && parts.size > 1) parts.drop(1).joinToString("/") else path
    }

    private fun buildOverlay(files: Map<String, ByteArray>): ByteArray {
        val tar = ByteArrayOutputStream()
        for ((name, bytes) in files.toSortedMap()) writeTarEntry(tar, name, bytes)
        tar.write(ByteArray(TAR_BLOCK * 2))
        val gzip = ByteArrayOutputStream()
        GZIPOutputStream(gzip).use { it.write(tar.toByteArray()) }
        return gzip.toByteArray()
    }

    private fun writeTarEntry(out: java.io.OutputStream, entryName: String, bytes: ByteArray) {
        val nameBytes = entryName.toByteArray(Charsets.UTF_8)
        val name: ByteArray
        val prefix: ByteArray
        if (nameBytes.size <= 100) {
            name = nameBytes
            prefix = ByteArray(0)
        } else {
            var split = -1
            for (i in nameBytes.indices) {
                if (nameBytes[i] == '/'.code.toByte() && i <= 155 && nameBytes.size - i - 1 <= 100) {
                    split = i
                    break
                }
            }
            if (split < 0) fail("path-too-long", "无法拆分 ustar name/prefix：$entryName")
            name = nameBytes.copyOfRange(split + 1, nameBytes.size)
            prefix = nameBytes.copyOfRange(0, split)
        }
        val header = ByteArray(TAR_BLOCK)
        System.arraycopy(name, 0, header, 0, name.size)
        System.arraycopy(prefix, 0, header, 345, prefix.size)
        writeOctal(header, 100, 8, 0x1a4L)
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, bytes.size.toLong())
        writeOctal(header, 136, 12, 0L)
        Arrays.fill(header, 148, 156, 0x20)
        System.arraycopy("ustar00".toByteArray(Charsets.US_ASCII), 0, header, 257, 7)
        header[156] = '0'.code.toByte()
        var checksum = 0
        for (byte in header) checksum += byte.toInt() and 0xff
        val digits = checksum.toString(8).padStart(6, '0').toByteArray(Charsets.US_ASCII)
        System.arraycopy(digits, 0, header, 148, digits.size)
        header[154] = 0
        header[155] = 0x20
        out.write(header)
        out.write(bytes)
        val padding = (TAR_BLOCK - bytes.size % TAR_BLOCK) % TAR_BLOCK
        if (padding > 0) out.write(ByteArray(padding))
    }

    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val digits = value.toString(8).padStart(length - 1, '0').toByteArray(Charsets.US_ASCII)
        if (digits.size > length - 1) fail("too-large", "tar 数字字段溢出")
        System.arraycopy(digits, 0, header, offset, digits.size)
    }

    private fun deleteOverlayDir(dir: File) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) deleteOverlayDir(child) else child.delete()
        }
        dir.delete()
    }

    // ---------------------------------------------------------------- 已安装 overlay 迁移

    /**
     * Repair overlays installed before the import.meta.url fix: those plugins
     * hard-code `/dsh/workspace/plugins/<name>/` to locate sibling JSON/assets,
     * but the overlay mounts at `/dsh/node_modules/<name>/`, so activation fails
     * with ENOENT and the UI shows no new content. Rewrites the stale literal in
     * every JS entry of every installed overlay. Idempotent and marker-guarded.
     * @return number of overlays actually rewritten.
     */
    fun migrateInstalledOverlays(): Int {
        val root = File(context.filesDir, "plugin-overlays")
        val registryFile = File(root, "registry.json")
        if (!registryFile.isFile) return 0
        val marker = File(root, ".vfs-path-migration-v4")
        if (marker.isFile) return 0
        val registry = try { JSONObject(registryFile.readText()) } catch (_: Exception) { return 0 }
        var migrated = 0
        synchronized(REGISTRY_LOCK) {
            for (id in registry.keys().asSequence().toList()) {
                val entry = registry.optJSONObject(id)
                if (entry != null && migrateOneOverlay(root, entry, id)) migrated++
            }
            try { marker.writeText("done") } catch (_: Exception) {}
        }
        return migrated
    }

    /** @return true when this overlay was actually rewritten. */
    private fun migrateOneOverlay(root: File, entry: JSONObject, id: String): Boolean {
        val pluginName = entry.optString("name").ifBlank { return false }
        val overlayFile = File(File(root, id), "overlay.tar.gz")
        if (!overlayFile.isFile) return false
        return try {
            val files: MutableMap<String, ByteArray> = java.io.FileInputStream(overlayFile).use {
                LinkedHashMap(extractTarGzStream(it))
            }
            val escapedName = pluginName.replace("/", "\\/")
            val wrongForms = listOf(
                "/dsh/workspace/plugins/$pluginName/",
                "/dsh\\/workspace\\/plugins\\/$escapedName\\/",
            )
            val right = "/dsh/node_modules/$pluginName/"
            val rightEscaped = "/dsh\\/node_modules\\/$escapedName\\/"
            var changed = 0
            for ((path, bytes) in files.entries.toList()) {
                if (!path.endsWith(".js")) continue
                var text = String(bytes, Charsets.UTF_8)
                val before = text
                text = text.replace(wrongForms[0], right).replace(wrongForms[1], rightEscaped)
                if (text == before) continue
                files[path] = text.toByteArray(Charsets.UTF_8)
                changed++
            }
            if (changed == 0) return false
            val tmp = File(overlayFile.parentFile, "overlay.tar.gz.migrating")
            java.io.BufferedOutputStream(java.io.FileOutputStream(tmp)).use { fileOut ->
                GZIPOutputStream(fileOut).use { gzip ->
                    for ((name, data) in files.toSortedMap()) writeTarEntry(gzip, name, data)
                    gzip.write(ByteArray(TAR_BLOCK * 2))
                }
            }
            if (!overlayFile.delete() || !tmp.renameTo(overlayFile)) {
                tmp.delete()
                false
            } else {
                android.util.Log.i("PluginAutoAdapter", "migrated overlay $id: rewrote $changed JS files (workspace/plugins -> node_modules)")
                true
            }
        } catch (e: Exception) {
            android.util.Log.w("PluginAutoAdapter", "overlay migration failed for $id: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- 注册表

    /** F11：overlay id 直接使用 package.json 的 name@version（作用域 / → _），不再加 auto-/local- 前缀或伪造版本。 */
    private fun overlayId(name: String, version: String): String {
        val base = name.replace('/', '_').replace(Regex("[^A-Za-z0-9._@-]"), "_").take(60)
        val ver = version.replace(Regex("[^A-Za-z0-9._+-]"), "_").take(24)
        return (if (ver.isNotBlank()) "$base@$ver" else base)
            .ifBlank { "plugin-" + UUID.randomUUID().toString().take(8) }
    }

    /** 写入 PluginOverlayStore 的注册表，使既有 `/api/plugin-overlays` 路由直接可见。 */
    private fun registerOverlay(id: String, name: String, sourceUrl: String, overlay: ByteArray): File {
        val root = File(context.filesDir, "plugin-overlays")
        val targetDir = File(root, id)
        if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.isDirectory) {
            fail("io", "无法创建 overlay 目录：${targetDir.absolutePath}")
        }
        val overlayFile = File(targetDir, "overlay.tar.gz")
        val tmp = File(targetDir, "overlay.tar.gz.tmp-${UUID.randomUUID().toString().take(8)}")
        try {
            tmp.writeBytes(overlay)
            if (overlayFile.exists() && !overlayFile.delete()) fail("io", "无法覆盖旧 overlay：$id")
            if (!tmp.renameTo(overlayFile)) fail("io", "无法写入 overlay：$id")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        registerRegistry(id, name, sourceUrl, overlayFile, overlay.size.toLong())
        return overlayFile
    }

    /**
     * 流式打包 overlay 到文件并写注册表：tar/gzip 直接写临时文件，
     * 不让 210 个文件在 ByteArrayOutputStream 里累计出大数组（256MB 设备 OOM）。
     */
    private fun registerOverlayStream(id: String, name: String, sourceUrl: String, files: Map<String, ByteArray>): File {
        val root = File(context.filesDir, "plugin-overlays")
        val targetDir = File(root, id)
        if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.isDirectory) {
            fail("io", "无法创建 overlay 目录：${targetDir.absolutePath}")
        }
        val overlayFile = File(targetDir, "overlay.tar.gz")
        val tmp = File(targetDir, "overlay.tar.gz.tmp-${UUID.randomUUID().toString().take(8)}")
        try {
            java.io.BufferedOutputStream(java.io.FileOutputStream(tmp)).use { fileOut ->
                GZIPOutputStream(fileOut).use { gzip ->
                    for ((entry, bytes) in files.toSortedMap()) writeTarEntry(gzip, entry, bytes)
                    gzip.write(ByteArray(TAR_BLOCK * 2))
                }
            }
            if (overlayFile.exists() && !overlayFile.delete()) fail("io", "无法覆盖旧 overlay：$id")
            if (!tmp.renameTo(overlayFile)) fail("io", "无法写入 overlay：$id")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        registerRegistry(id, name, sourceUrl, overlayFile, overlayFile.length())
        return overlayFile
    }

    private fun registerRegistry(id: String, name: String, sourceUrl: String, overlayFile: File, size: Long) {
        val root = File(context.filesDir, "plugin-overlays")
        synchronized(REGISTRY_LOCK) {
            val registryFile = File(root, "registry.json")
            val registry = try {
                if (registryFile.isFile) JSONObject(registryFile.readText()) else JSONObject()
            } catch (_: Exception) {
                JSONObject()
            }
            // 同一个插件只能有一个 overlay 提供 home/cordis.patch.yml 的挂载行；
            // 同一包的本地安装与 npm 安装共用同一个 name@version id：安装/卸载时互相替换，
            // 不再并存 local-/auto- 两套 overlay。
            // 注册表会同时存在两条 insert，Cordis 重载时重复挂载 fail-fast，
            // 表象就是插件从设置与侧栏消失。
            val duplicates = registry.keys().asSequence()
                .filter { it != id && registry.optJSONObject(it)?.optString("name") == name }
                .toList()
            for (duplicate in duplicates) {
                registry.remove(duplicate)
                deleteOverlayDir(File(root, duplicate))
            }
            if (duplicates.isNotEmpty()) {
                android.util.Log.i("PluginAutoAdapter", "replaced duplicate overlays for $name: $duplicates")
            }
            registry.put(id, JSONObject()
                .put("id", id)
                .put("name", name)
                .put("sourceUrl", sourceUrl)
                .put("path", overlayFile.absolutePath)
                .put("size", size)
                .put("installedAt", System.currentTimeMillis()))
            val tmpRegistry = File(root, "registry.json.tmp-${UUID.randomUUID().toString().take(8)}")
            try {
                tmpRegistry.writeText(registry.toString(2))
                if (!tmpRegistry.renameTo(registryFile)) {
                    registryFile.writeText(registry.toString(2))
                    tmpRegistry.delete()
                }
            } finally {
                if (tmpRegistry.exists()) tmpRegistry.delete()
            }
        }
    }

    // ---------------------------------------------------------------- 工作区进度日志

    /**
     * 逐行追加到 `/dsh/workspace/.dsh-plugin-install/<包名>/progress.md`。
     * 优先写用户选择的文件型工作区（设备适配器把它映射为 `/dsh/workspace`），
     * 否则写 Kotlin 侧的 preview-vfs-overlay，下一次启动经 `/api/vfs/manifest` 装载。
     */
    private inner class ProgressLog(operation: String, spec: String) {
        private val safeName = spec.trim().replace(Regex("[^A-Za-z0-9._@-]"), "_").take(60).ifBlank { "unknown" }
        val vfsPath: String = "/dsh/workspace/.dsh-plugin-install/$safeName/progress.md"
        val nativeFile: File = resolveLogFile(safeName)

        init {
            val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(java.util.Date())
            append("[#] $now 开始$operation：$spec")
            append("[#] 工作区日志：$vfsPath")
        }

        fun step(text: String) = append("[*] $text")

        fun finish(result: JSONObject): JSONObject {
            val state = if (result.optBoolean("ok")) "成功" else "失败"
            append("[\$] $state：${result.optString("message")}")
            append("[\$] 激活状态：${result.optBoolean("activated")}（false 表示尚未验证 Worker 中的 Cordis 插件）")
            result.put("logPath", vfsPath)
            result.optJSONObject("adaptation")?.put("logNativePath", nativeFile.absolutePath)
            return result
        }

        private fun append(line: String) {
            synchronized(this) {
                runCatching {
                    nativeFile.parentFile?.mkdirs()
                    nativeFile.appendText(line + "\n")
                }
            }
            onProgress?.invoke(line)
        }

        private fun resolveLogFile(safeName: String): File {
            val selected = DirectoryPicker.selectedPath()
            if (!selected.isNullOrBlank() && !selected.startsWith("content://")) {
                val root = File(selected)
                if (root.isDirectory || root.mkdirs()) {
                    return File(root, ".dsh-plugin-install/$safeName/progress.md")
                }
            }
            return File(context.filesDir, "preview-vfs-overlay/workspace/.dsh-plugin-install/$safeName/progress.md")
        }
    }

    // ---------------------------------------------------------------- 结果 / 工具

    private fun ok(plugin: JSONObject, adaptation: JSONObject, message: String): JSONObject = JSONObject()
        .put("ok", true)
        .put("plugin", plugin)
        .put("activated", false)
        .put("adaptation", adaptation)
        .put("message", message)
        .put("error", JSONObject.NULL)

    private fun failure(code: String, message: String, plugin: JSONObject = JSONObject()): JSONObject = JSONObject()
        .put("ok", false)
        .put("plugin", plugin)
        .put("activated", false)
        .put("adaptation", JSONObject())
        .put("message", message)
        .put("error", JSONObject().put("code", code).put("message", message))

    private fun fail(code: String, message: String, plugin: JSONObject = JSONObject()): Nothing =
        throw AdapterException(code, message, plugin)

    private companion object {
        /** 串行化本适配器内部的 registry.json 读改写，避免并发安装互相覆盖。 */
        val REGISTRY_LOCK = Any()
        const val DEFAULT_REGISTRY = "https://registry.npmjs.org"
        const val FALLBACK_REGISTRY = "https://registry.npmmirror.com"
        const val CONNECT_TIMEOUT_MS = 12_000
        const val READ_TIMEOUT_MS = 90_000
        const val MAX_REDIRECTS = 3
        const val MAX_METADATA_BYTES = 4L * 1024 * 1024
        /**
         * 插件安装相关的体积上限设为系统堆上限（本设备 256MB）。不申请 largeHeap，
         * 超出硬件上限的包自然由系统拒绝，不做无意义的超大下载尝试。
         */
        private const val SYSTEM_HEAP_LIMIT = 256L * 1024 * 1024
        const val MAX_TARBALL_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_EXTRACTED_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_SCAN_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_FILE_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_WORKSPACE_PLUGIN_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_WORKSPACE_FILE_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_ASSET_FILE_BYTES = SYSTEM_HEAP_LIMIT
        /** 依赖闭包硬上限：防止 20+ 兄弟包把 256MB 堆和安装耗时吃光。 */
        const val MAX_CLOSURE_PACKAGES = 20
        const val MAX_CLOSURE_DEPTH = 2
        const val MAX_CLOSURE_BYTES = 48L * 1024 * 1024
        const val TAR_BLOCK = 512
        /** createServer(<listener>) 的实参长度上限；超过即认为括号扫描跑偏，不改写。 */
        const val MAX_LISTENER_ARG_CHARS = 8_192
        /** sendFile 函数体的替换上限；超过即认为花括号扫描跑偏，不改写。 */
        const val MAX_SENDFILE_BODY_CHARS = 32_768
        /** readJsonBody/readBody 函数体的替换上限；超过即认为花括号扫描跑偏，不改写。 */
        const val MAX_BODY_ADAPTER_FN_CHARS = 16_384
        const val FALLBACK_HOME_PATCH = "- id: session-persistence-jsonl\n  config:\n    compression: none\n"
    }
}
