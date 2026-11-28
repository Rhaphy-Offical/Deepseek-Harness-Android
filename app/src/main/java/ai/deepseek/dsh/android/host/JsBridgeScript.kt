package ai.deepseek.dsh.android.host

/**
 * 注入到 WebView 主世界的脚本：给 run_code 生成的 JS 提供「类似 Python 标准库」的能力。
 *
 * 依赖 MainActivity 的桥注入先行暴露 `window.__DSH_POST__(type, payload)`（返回 Promise）。
 * 所有能力最终由 Kotlin 侧实现：网络（web_fetch/web_search）、命令（bash/job_*）、
 * 工作区文件、图片与文档处理（MediaTools）。
 */
object JsBridgeScript {

    const val SCRIPT = """
(function(){
  if (window.__DSH_JS_BRIDGE_INSTALLED__) return;
  window.__DSH_JS_BRIDGE_INSTALLED__ = true;
  function post(type, payload) {
    if (typeof window.__DSH_POST__ !== 'function') return Promise.reject(new Error('native bridge unavailable'));
    return window.__DSH_POST__(type, payload || {});
  }
  function asText(r) {
    if (r == null) return '';
    if (typeof r === 'string') return r;
    if (r.text !== undefined) return String(r.text);
    return JSON.stringify(r);
  }
  window.__dsh = {
    // 爬虫：Kotlin 原生 HttpURLConnection，无 CORS 限制；JS 用 DOMParser/正则解析。
    web: {
      fetch: async (url, opts) => {
        const r = await post('js.web.fetch', { url, method: (opts && opts.method) || 'GET',
          headers: (opts && opts.headers) || null, body: (opts && opts.body) || null });
        return { ok: !!(r && r.ok !== false), status: (r && r.status) || 0, text: asText(r), json: () => {
          try { return JSON.parse(asText(r)); } catch (e) { return null; }
        } };
      },
      search: async (query) => asText(await post('js.web.search', { query: String(query) })),
      // 批量：循环留在 Kotlin 并并发执行，避免每条网络请求都跨一次 JS↔Native 桥。
      fetchMany: async (urls) => {
        const r = await post('js.web.fetchMany', { urls: urls.map(String) });
        return Array.isArray(r) ? r : [];
      },
    },
    // 子进程：Kotlin DeviceShell（App UID / 无线 ADB），需审批；后台任务走 job_*。
    shell: {
      run: async (command, opts) => asText(await post('js.shell.run', { command, cwd: (opts && opts.cwd) || null })),
      background: async (command, label) => asText(await post('js.shell.background', { command, label: label || '' })),
      jobs: async () => asText(await post('js.shell.jobs', {})),
      output: async (jobId, tail) => asText(await post('js.shell.output', { jobId, tail: tail || 200 })),
      kill: async (jobId) => asText(await post('js.shell.kill', { jobId })),
      runMany: async (commands) => {
        const r = await post('js.shell.runMany', { commands: commands.map(String) });
        return Array.isArray(r) ? r : [];
      },
    },
    // 工作区文件：限定在 SAF 选定目录内。
    fs: {
      read: async (path) => asText(await post('js.fs.read', { path })),
      write: async (path, content) => asText(await post('js.fs.write', { path, content })),
      list: async (path) => asText(await post('js.fs.list', { path: path || '' })),
      readMany: async (paths) => {
        const r = await post('js.fs.readMany', { paths: paths.map(String) });
        return Array.isArray(r) ? r : [];
      },
      writeMany: async (files) => {
        const r = await post('js.fs.writeMany', { files: files });
        return Array.isArray(r) ? r : [];
      },
    },
    // 图片与文档：Kotlin 原生能力，等价于 PIL / PDF 文本提取。
    image: {
      info: async (source) => asText(await post('js.image.info', { source })),
      transform: async (source, op, params) => asText(await post('js.image.transform', {
        source, op, params: params || {} })),
    },
    document: {
      text: async (path) => asText(await post('js.document.text', { path })),
    },
    // 权限：脚本可自查/申请（申请需用户在系统设置确认）。
    capability: {
      status: async () => asText(await post('js.capability.status', {})),
      request: async (key) => asText(await post('js.capability.request', { key })),
    },
    // 设备权限命令行：脚本里可直接 __dsh.dshctl('dshctl perm status')
    dshctl: async (command) => asText(await post('js.dshctl', { command: String(command) })),
    // 能力发现：桌面 agent 会找库解决问题；这里提供等价的内置库注册表 + 技能加载。
    libs: {
      list: () => Object.keys(LIBS),
      load: (name) => {
        if (Object.prototype.hasOwnProperty.call(LIBS, name)) return LIBS[name];
        throw new Error('library not found: ' + name + '; available: ' + Object.keys(LIBS).join(', '));
      },
      require: (name) => window.__dsh.libs.load(name),
      skill: async (name) => asText(await post('js.skill.load', { name: String(name) })),
    },
    // npm 式能力获取（类似 pip install）：下载 tarball 到应用私有目录，解包后 eval 为 CommonJS 模块。
    npm: {
      install: async (name, version) => asText(await post('js.npm.install', { name: String(name), version: version || null })),
      list: async () => { const r = await post('js.npm.list', {}); return Array.isArray(r) ? r : []; },
      require: async (name) => asText(await post('js.npm.require', { name: String(name) })),
      remove: async (name) => asText(await post('js.npm.remove', { name: String(name) })),
      eval: async (name) => {
        const code = await window.__dsh.npm.require(name);
        if (!code || code.indexOf('安装失败') >= 0) throw new Error(code || 'not installed');
        const module = { exports: {} };
        const fn = new Function('module', 'exports', 'require', '__dsh', code);
        fn(module, module.exports, function () {
          throw new Error('sync require unavailable; install and eval each dependency separately');
        }, window.__dsh);
        return module.exports;
      },
    },
  };
  // 纯 JS 内置库：零下载，覆盖脚本中最常见的“找库”需求。
  var LIBS = {
    csv: {
      parse: function (text, delimiter) {
        var d = delimiter || ',';
        var rows = String(text).split(/\r?\n/).filter(function (l) { return l.length > 0; });
        return rows.map(function (row) {
          var out = [], cur = '', quoted = false;
          for (var i = 0; i < row.length; i++) {
            var c = row[i];
            if (c === '"') { if (quoted && row[i + 1] === '"') { cur += '"'; i++; } else quoted = !quoted; }
            else if (c === d && !quoted) { out.push(cur); cur = ''; }
            else cur += c;
          }
          out.push(cur); return out;
        });
      },
      stringify: function (rows, delimiter) {
        var d = delimiter || ',';
        return rows.map(function (r) { return r.map(function (v) {
          var s = v == null ? '' : String(v);
          return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
        }).join(d); }).join('\n');
      }
    },
    stats: {
      sum: function (a) { return a.reduce(function (x, y) { return x + y; }, 0); },
      mean: function (a) { return a.length ? this.sum(a) / a.length : 0; },
      median: function (a) { var s = a.slice().sort(function (x, y) { return x - y; }); var m = s.length >> 1;
        return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; },
      stdev: function (a) { var m = this.mean(a); return Math.sqrt(this.mean(a.map(function (x) { return (x - m) * (x - m); }))); },
    },
    html: {
      text: function (html) { var doc = new DOMParser().parseFromString(html, 'text/html');
        return (doc.body.textContent || '').replace(/\s+/g, ' ').trim(); },
      links: function (html, base) { var doc = new DOMParser().parseFromString(html, 'text/html');
        var out = []; Array.prototype.forEach.call(doc.querySelectorAll('a[href]'), function (a) {
          try { out.push(new URL(a.getAttribute('href'), base || location.href).href); } catch (e) {}
        }); return out; },
      select: function (html, selector) { var doc = new DOMParser().parseFromString(html, 'text/html');
        return Array.prototype.map.call(doc.querySelectorAll(selector), function (e) { return e.textContent.trim(); }); },
    },
    url: {
      params: function (url) { var o = {}; new URL(url, location.href).searchParams.forEach(function (v, k) { o[k] = v; }); return o; },
      build: function (base, params) { var u = new URL(base, location.href);
        Object.keys(params || {}).forEach(function (k) { u.searchParams.set(k, params[k]); }); return u.href; },
    },
    date: {
      iso: function (d) { return (d ? new Date(d) : new Date()).toISOString(); },
      format: function (d) { var x = new Date(d); return x.getFullYear() + '-' + String(x.getMonth() + 1).padStart(2, '0') + '-' + String(x.getDate()).padStart(2, '0'); },
    },
    json: {
      safeParse: function (s, fallback) { try { return JSON.parse(s); } catch (e) { return fallback; } },
      pick: function (o, keys) { var r = {}; keys.forEach(function (k) { if (o[k] !== undefined) r[k] = o[k]; }); return r; },
    },
  };
  // DSH 原生「更多 → 登录」走本宿主未实现的 account RPC；捕获阶段改走浏览器 OAuth。
  document.addEventListener('click', function(e){
    var t = e.target && e.target.closest ? e.target.closest('button,[role="menuitem"]') : null;
    if (!t || (t.textContent || '').trim() !== '登录') return;
    if (!t.closest('[role="menu"],[role="listbox"]')) return;
    // preview 真运行时已有 DSH 原生 account provider，不能劫持原生「登录」入口。
    if (window.__DSH_HOST_MODE_INFO__ && window.__DSH_HOST_MODE_INFO__.preview) return;
    if (!window.__DSH_ACCOUNT__ || typeof window.__DSH_ACCOUNT__.oauthStart !== 'function') return;
    e.preventDefault();
    e.stopImmediatePropagation();
    Promise.resolve(window.__DSH_ACCOUNT__.oauthStart()).then(function(){}, function(){});
  }, true);
  // run_code 的执行入口：捕获 console.log 与返回值/异常，统一以 JSON 字符串回传 Kotlin。
  window.__DSH_RUN_CODE__ = function (code) {
    return Promise.resolve().then(async function () {
      var logs = [];
      var orig = console.log;
      console.log = function () {
        logs.push(Array.from(arguments).map(String).join(' '));
        orig.apply(console, arguments);
      };
      try {
        var fn = new Function('__dsh', 'console', 'return (async function(){' + code + '\n})()');
        var value = await fn(window.__dsh, console);
        console.log = orig;
        return JSON.stringify({ ok: true, value: value === undefined ? null : value, logs: logs });
      } catch (e) {
        console.log = orig;
        return JSON.stringify({ ok: false, error: String(e), logs: logs });
      }
    });
  };
})();
"""
}
