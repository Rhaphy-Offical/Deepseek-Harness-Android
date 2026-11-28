package ai.deepseek.dsh.android.host

/**
 * WebView 页面侧的真正 Python 运行时脚本（`window.__DSH_PYTHON__`）。
 *
 * 只定义惰性入口，不在注入时下载/启动 Pyodide；首次 `run()` 才加载
 * `/pyodide/pyodide.js` 与 `loadPyodide({indexURL:'/pyodide/'})`。
 * 脚本必须在 WebView 主线程页面世界执行；Kotlin 侧通过
 * [PythonCompat] 调用 `window.__DSH_PYTHON__.run(code, timeoutMs)`。
 *
 * 接入方式：把 [SCRIPT] 追加到 `InjectedScripts.ALL` 的外层 IIFE 中即可，
 * 不改 DevRuntime / dev_run 的任何路径。
 */
object PythonRuntimeScript {

    /**
     * 注入脚本。返回统一对象：
     * - 成功 `{ok:true, stdout, stderr, result}`
     * - 失败 `{ok:false, error:{code,message}, stdout, stderr}`
     *
     * stdout/stderr 用 Pyodide 的 `setStdout`/`setStderr` 捕获（含 C 层输出），
     * 每次执行前后安装/复位；上限 [CAP] 字符，避免无限输出拖垮 WebView。
     */
    val SCRIPT: String = """;(function () {
  if (window.__DSH_PYTHON__) return;
  var INDEX = '/pyodide/';
  var CAP = 200000;
  var state = { phase: 'idle', promise: null, pyodide: null };

  // PyPI 下载改走同源代理：micropip 在 import 时从 pyodide.http 取 pyfetch，
  // 所以必须在 loadPackage('micropip') 之前替换。
  var PRELUDE = `
import pyodide.http as _dsh_http
from urllib.parse import quote as _dsh_quote

try:
    from js import window as _dsh_window
    _dsh_token = str(getattr(_dsh_window, '__DSH_LOCAL_TOKEN__', '') or '')
except Exception:
    _dsh_token = ''

_dsh_orig_pyfetch = _dsh_http.pyfetch
_DSH_PYPI_HOSTS = ('https://pypi.org/', 'https://files.pythonhosted.org/')

async def _dsh_pyfetch(url, *args, **kwargs):
    if isinstance(url, str) and url.startswith(_DSH_PYPI_HOSTS):
        url = '/api/pypi/raw?url=' + _dsh_quote(url, safe='')
        try:
            headers = dict(kwargs.get('headers') or {})
        except Exception:
            headers = {}
        if _dsh_token:
            headers['X-Dsh-Local-Token'] = _dsh_token
        kwargs['headers'] = headers
    return await _dsh_orig_pyfetch(url, *args, **kwargs)

_dsh_http.pyfetch = _dsh_pyfetch
_DSH_PYTHON_PROXY_PATCHED = True
`;

  function push(buf, s) {
    if (buf.length < CAP) buf.push(String(s).slice(0, CAP - buf.length));
  }
  function text(buf) { return buf.join('\n'); }

  function failure(code, message, stdout, stderr) {
    var out = stdout || '';
    var err = stderr || '';
    var msg = String(message || code);
    if (err) msg += '\n[stderr] ' + err.slice(-2000);
    return {
      ok: false,
      error: { code: code, message: msg.slice(0, 4000) },
      stdout: out,
      stderr: err
    };
  }

  function loadScript(src) {
    return new Promise(function (resolve, reject) {
      var tag = document.createElement('script');
      tag.src = src;
      tag.async = true;
      tag.onload = function () { resolve(); };
      tag.onerror = function () { reject(new Error('无法加载 ' + src)); };
      document.head.appendChild(tag);
    });
  }

  function load() {
    if (state.pyodide) return Promise.resolve(state.pyodide);
    if (state.promise) return state.promise;
    state.phase = 'loading';
    state.promise = (async function () {
      try {
        await loadScript(INDEX + 'pyodide.js');
        if (typeof window.loadPyodide !== 'function') {
          throw new Error('pyodide.js 未暴露 loadPyodide');
        }
        var py = await window.loadPyodide({ indexURL: INDEX });
        py.runPython(PRELUDE);
        await py.loadPackage('micropip');
        // 兜底：若 micropip 已被其它脚本先导入，重写它缓存的 pyfetch 引用。
        py.runPython(
          'import micropip._compat._compat_in_pyodide as _m; _m.pyfetch = _dsh_pyfetch'
        );
        state.pyodide = py;
        state.phase = 'ready';
        return py;
      } catch (e) {
        state.phase = 'error';
        state.promise = null; // 允许下次重试，不缓存失败状态
        throw e;
      }
    })();
    return state.promise;
  }

  function safe(v, depth, seen) {
    if (v === null || v === undefined) return null;
    if (typeof v === 'string' || typeof v === 'boolean') return v;
    if (typeof v === 'number') return isFinite(v) ? v : String(v);
    if (typeof v === 'bigint') return v.toString();
    if (depth > 8) return '[depth-limit]';
    if (seen.indexOf(v) >= 0) return '[circular]';
    if (Array.isArray(v)) {
      seen.push(v);
      var a = [];
      for (var i = 0; i < Math.min(v.length, 5000); i++) a.push(safe(v[i], depth + 1, seen));
      seen.pop();
      return a;
    }
    if (typeof v === 'object') {
      if (typeof v.destroy === 'function') return '[pyproxy]';
      seen.push(v);
      var o = {};
      var keys = Object.keys(v).slice(0, 5000);
      for (var k = 0; k < keys.length; k++) o[keys[k]] = safe(v[keys[k]], depth + 1, seen);
      seen.pop();
      return o;
    }
    return String(v);
  }

  function convertResult(py, value) {
    if (value === undefined || value === null) return null;
    if (typeof value.destroy === 'function') {
      var proxies = [];
      try {
        var jsValue = py.toJs(value, {
          depth: 8,
          pyproxies: proxies,
          create_pyproxies: false,
          dict_converter: Object.fromEntries,
          default_converter: function (v) { return String(v); }
        });
        return safe(jsValue, 0, []);
      } catch (e) {
        return { conversionError: String(e && e.message || e) };
      } finally {
        try { value.destroy(); } catch (_) {}
        for (var i = 0; i < proxies.length; i++) {
          try { proxies[i].destroy(); } catch (_) {}
        }
      }
    }
    return safe(value, 0, []);
  }

  function withTimeout(promise, ms, onTimeout) {
    return new Promise(function (resolve, reject) {
      var done = false;
      var timer = setTimeout(function () {
        if (done) return;
        done = true;
        onTimeout();
        reject(new Error('PYTHON_TIMEOUT'));
      }, ms);
      promise.then(
        function (v) { if (!done) { done = true; clearTimeout(timer); resolve(v); } },
        function (e) { if (!done) { done = true; clearTimeout(timer); reject(e); } }
      );
    });
  }

  async function run(code, timeoutMs) {
    if (typeof code !== 'string' || code.trim() === '') {
      return failure('EMPTY_CODE', 'Python 代码为空，未执行');
    }
    var budget = Number(timeoutMs);
    if (!isFinite(budget) || budget <= 0) budget = 60000;
    budget = Math.max(1000, Math.min(300000, budget));

    var py;
    try {
      py = await load();
    } catch (e) {
      return failure('PYODIDE_LOAD_FAILED', e && e.message ? e.message : String(e));
    }

    var out = [];
    var err = [];
    py.setStdout({ batched: function (s) { push(out, s); } });
    py.setStderr({ batched: function (s) { push(err, s); } });

    var timedOut = false;
    try {
      var raw = await withTimeout(py.runPythonAsync(code), budget, function () {
        timedOut = true;
      });
      if (timedOut) {
        return failure('PYTHON_TIMEOUT',
          'Python 执行超时（' + budget + 'ms）；WASM 无法中断，后台可能仍在运行',
          text(out), text(err));
      }
      // batched 输出在重置时 flush，必须先复位再读缓冲区，否则 stdout/stderr 为空。
      try { py.setStdout(); py.setStderr(); } catch (_) {}
      // 等 batched 写回的 microtask/定时器完成，否则读到的 stdout 还是空。
      await new Promise(function (r) { setTimeout(r, 0); });
      return { ok: true, stdout: text(out), stderr: text(err), result: convertResult(py, raw) };
    } catch (e) {
      var msg = e && e.message ? String(e.message) : String(e);
      if (timedOut) {
        return failure('PYTHON_TIMEOUT',
          'Python 执行超时（' + budget + 'ms）；WASM 无法中断，后台可能仍在运行',
          text(out), text(err));
      }
      return failure('PYTHON_EXCEPTION', msg, text(out), text(err));
    } finally {
      try { py.setStdout(); py.setStderr(); } catch (_) {}
    }
  }

  window.__DSH_PYTHON__ = {
    run: run,
    load: load,
    status: function () { return state.phase; }
  };
})();"""
}
