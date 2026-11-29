package ai.deepseek.dsh.android.host

/**
 * document-start 注入：把原生 SAF 选中的真实目录同步到 DSH 前端的 workspace 实体。
 *
 * 背景：前端 `NativeDirectoryFlow.onPicked(path) → adoptDirectory(path) → createWorkspace({path})`
 * 走 typert 的 `workspace/create`（斜杠端点），由 Worker VFS 的 `WorkspaceRegistry.create`
 * 处理。VFS 对真实 Android 路径（/storage/...）执行 fs.realpath 会 ENOENT 失败，
 * 于是 adoptDirectory 的 catch 只弹错误框，前端仍停留在 VFS 默认工作区
 * （title === 'default-workspace' → 侧栏/顶栏都显示本地化名 "workspace"）。
 * Kotlin 的 SAF 多工作区（DirectoryPicker）其实已切到新目录，两套状态没联动。
 *
 * 修复（在页面侧、不动 Worker bundle / VFS baseline / preset）：
 * 1. 通过 `window.__DSH_TRANSPORT__` 的属性 setter，在 Worker transport 被赋值时
 *    立即包住 `fetch`（连接插件 installConnection 会在之后捕获它，晚注入就无效）。
 * 2. 拦截 `workspace/create`：真实路径时
 *    - 在 VFS `/dsh/<目录名>` 建一个可见目录，让 VFS `workspace/create` 成功；
 *      返回的 VFS workspace id 使 `onPick → startSession` 在 VFS 会话表里可解析。
 *    - 用 VFS `workspace/rename` 把该实体标题持久化为真实目录名，这样
 *      `workspace/follow` 流后续基线/增量不会再把它退回 "workspace"/"home"。
 *    - 把 create 响应里的 title/path 改回真实值，立刻反映到 UI。
 *    - 同源带 token 调 Kotlin `workspace.create`（点号端点）登记/选中真实 SAF 目录，
 *      确保 device.fs.* 等文件工具继续指向选中的真实目录。
 *
 * 只处理 `/storage/`、`/sdcard/` 开头的路径和 `workspace/create` 端点，
 * 其余 RPC 原样透传，不影响 document-start DirectoryPickerEarlyScript、
 * fetch 插件桥、多工作区 RPC、OAuth 与悬浮窗会话 tracker。
 */
object WorkspaceUiSyncScript {
    val SCRIPT: String = """
(function () {
  if (window.__DSH_WORKSPACE_UI_SYNC__) return;
  window.__DSH_WORKSPACE_UI_SYNC__ = true;
  var val;
  window.__DSH_WORKSPACE_UI_SYNC_LOG__ = [];
  var LOG = window.__DSH_WORKSPACE_UI_SYNC_LOG__;

  function basename(p) {
    var s = String(p || '').replace(/\/+$/, '');
    return s.slice(s.lastIndexOf('/') + 1) || s;
  }
  // 工作区目录名必须跨启动稳定且唯一：旧实现把中文等全部替换成 '_'，纯中文目录会变成
  // '/dsh/_'，重启后该 VFS 目录不存在，session 持久化的 working-directory 就失效。
  // ASCII 合法字符原样保留（兼容已有 /dsh/<英文名>），其余字符按 UTF-16 code unit
  // 编码成定长 '_uXXXX'，再附一个基于完整真实路径的确定性短哈希：
  //  - 中文/非法字符不再坍缩成 '_'，且同名不同父目录也能区分；
  //  - 超长名字截断后哈希仍来自完整路径，避免碰撞；
  //  - 总长 <= 60，与 VFS 目录名上限一致。
  function hash32(s) {
    var h = 0x811c9dc5 >>> 0;
    for (var i = 0; i < s.length; i++) {
      h ^= s.charCodeAt(i);
      h = Math.imul(h, 0x01000193) >>> 0;
    }
    return ('00000000' + h.toString(16)).slice(-8);
  }
  function safeName(s, fullPath) {
    var raw = String(s || '') || 'workspace';
    var encoded = '';
    var escaped = false;
    for (var i = 0; i < raw.length; i++) {
      var c = raw.charAt(i), code = raw.charCodeAt(i);
      if (/[A-Za-z0-9._-]/.test(c)) encoded += c;
      else { encoded += '_u' + ('0000' + code.toString(16)).slice(-4); escaped = true; }
    }
    if (encoded === '.' || encoded === '..') {
      encoded = '_u002e' + (encoded.length === 2 ? '_u002e' : '');
      escaped = true;
    }
    var truncated = encoded.length > 60;
    if (escaped || truncated) {
      var suffix = '_h' + hash32(String(fullPath || raw)).slice(0, 6);
      if (encoded.length + suffix.length > 60) encoded = encoded.slice(0, 60 - suffix.length);
      encoded += suffix;
    }
    return encoded.slice(0, 60) || 'workspace';
  }
  function isReal(p) { return /^\/(storage|sdcard)\//.test(String(p || '')); }
  // 供重启恢复逻辑复用（同一 document-start 脚本内的另一个 IIFE）。
  window.__DSH_WS_NAME_FNS__ = { basename: basename, safeName: safeName, isReal: isReal };

  function wrap(t) {
    if (!t || typeof t.fetch !== 'function' || t.__dshWsUiSync) return t;
    t.__dshWsUiSync = true;
    var orig = t.fetch;

    // VFS (Worker) slash method: through the captured Worker transport.
    function vfsCall(method, payload) {
      var msg = { type: 'client-request', rpcId: 'v-' + Math.random(), method: method, payload: payload };
      return orig.call(t, 'api/' + method, {
        method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(msg)
      }).then(function (r) { return r.json(); });
    }
    // Kotlin host dot method: same-origin HTTP with local token.
    function kotlinCall(method, payload) {
      var msg = { type: 'client-request', rpcId: 'k-' + Math.random(), method: method, payload: payload };
      return fetch('/api/' + method, {
        method: 'POST',
        headers: { 'content-type': 'application/json', 'X-Dsh-Local-Token': window.__DSH_LOCAL_TOKEN__ || '' },
        body: JSON.stringify(msg)
      }).then(function (r) { return r.json(); });
    }
    // workspace.create 的 sameOrUnder 会命中第一个祖先（如 Pictures），
    // 按精确路径重新选中 SAF 刚授权的那个目录，保证文件工具落在它里面。
    function selectExact(path) {
      var msg = { type: 'client-request', rpcId: 'se-' + Math.random(), method: 'host.workspace.list', payload: {} };
      return fetch('/api/host.workspace.list', {
        method: 'POST',
        headers: { 'content-type': 'application/json', 'X-Dsh-Local-Token': window.__DSH_LOCAL_TOKEN__ || '' },
        body: JSON.stringify(msg),
      }).then(function (r) { return r.json(); }).then(function (j) {
        var v = j.result && j.result.value;
        var list = (v && v.workspaces) || [];
        var hit = list.find(function (w) { return w.path === path; });
        if (!hit) return null;
        return kotlinCall('host.workspace.select', { workspaceId: hit.id, id: hit.id });
      }).catch(function () { return null; });
    }

    t.fetch = function (input, init) {
      // 前端 client.js 用 new URL(...) 对象调 fetch：URL 对象只有 .href，没有 .url；
      // Request 对象才是 .url；字符串直接用。三者都要识别，否则工作区拦截永远不命中。
      var rawUrl = typeof input === 'string' ? input
        : (input && (input.url || input.href || String(input)));
      var u = String(rawUrl || '');

      // 带页面前缀的 /api/*（如 /preview-app/preview.html/api/present.host）归一化后再发，
      // 否则 Worker tunnel 把前缀当路由段 → 404/204（交付物面板报"无法读取主机桌面信息"）。
      // 关键：只归一化 URL，不在这里提前 return——否则 workspace/create 的带前缀请求会被
      // 直接透传，绕过下面的工作区同步拦截。
      var target = u;
      try {
        var abs = new URL(u, location.href);
        // 相对 "api/x" 会解析成页面所在目录下的 /preview-app/api/x（preview.html 被当文件名替换）。
        var dir = location.pathname.slice(0, location.pathname.lastIndexOf('/') + 1);
        if (abs.origin === location.origin && abs.pathname.indexOf(dir) === 0) {
          var rest = abs.pathname.slice(dir.length);
          if (rest.indexOf('api/') === 0) {
            target = '/api/' + rest.slice(4) + abs.search;
          }
        }
      } catch (e) {}

      // 统一构造归一化后的请求入参（保留 URL/Request/string 的原始形态）。
      function normalizedInput() {
        if (target === String(rawUrl || '')) return input;
        return (typeof input === 'string') ? target
          : new Request(new URL(target, location.origin), input);
      }
      var outInput = normalizedInput();

      if (u.indexOf('workspace/create') < 0 || !init || typeof init.body !== 'string') {
        return orig.call(this, outInput, init);
      }
      var body;
      try { body = JSON.parse(init.body); } catch (e) { return orig.call(this, outInput, init); }
      var req = body.payload && body.payload.args && body.payload.args.request;
      var path = req && req.path;
      if (!isReal(path)) return orig.call(this, outInput, init);

      var title = basename(path);
      var name = safeName(title, path);
      var vfsPath = '/dsh/' + name;
      LOG.push('sync ' + path + ' -> ' + vfsPath);

      return (async function () {
        var mkdir = await vfsCall('directoryPicker/createDirectory', { args: { path: '/dsh', name: name } });
        LOG.push('mkdir ' + (mkdir.result && mkdir.result.ok));
        var patchedBody = JSON.parse(init.body);
        patchedBody.payload.args.request.path = vfsPath;
        var init2 = {};
        for (var k in init) init2[k] = init[k];
        init2.body = JSON.stringify(patchedBody);

        var resp = await orig.call(t, outInput, init2);
        var text = await resp.text();
        var out;
        try { out = JSON.parse(text); }
        catch (e) { out = { type: 'server-response', rpcId: body.rpcId, result: { ok: false, error: { message: 'bad create response' } } }; }
        var w = out.result && out.result.value && out.result.value.workspace;
        if (w) {
          var rn = await vfsCall('workspace/rename', { args: { request: { workspaceId: w.workspaceId, title: title } } });
          LOG.push('rename ' + (rn.result && rn.result.ok));
          w.title = title;
          w.path = path;
        }
        var kr = await kotlinCall('workspace.create', { path: path });
        LOG.push('kotlin ' + (kr.result && kr.result.ok));
        var sel = await selectExact(path);
        LOG.push('select ' + (sel && sel.result && sel.result.ok));
        LOG.push('done ' + (w && w.workspaceId));
        return new Response(JSON.stringify(out), { status: 200, headers: { 'content-type': 'application/json' } });
      })();
    };
    return t;
  }

  Object.defineProperty(window, '__DSH_TRANSPORT__', {
    configurable: true,
    get: function () { return val; },
    set: function (t) { val = wrap(t); if (window.__DSH_WS_RESTORE_NOW__) window.__DSH_WS_RESTORE_NOW__(); }
  });
})();

/**
 * 重启后恢复：Worker VFS 的 /dsh/<name> 在应用重启后可能不存在，而 session 仍持久化着
 * 这个 working-directory（旧版纯中文名会坍缩成 /dsh/_，于是报 ENOENT）。页面就绪后
 * 用权威的 SAF 当前目录重新算出同一个确定性 VFS 路径并 mkdir；对 ASCII 目录名是幂等的，
 * 不改变已有会话。
 */
(function () {
  if (window.__DSH_WS_RESTORE__) return;
  window.__DSH_WS_RESTORE__ = true;
  var LOG = window.__DSH_WS_RESTORE_LOG__ = [];
  var FNS = window.__DSH_WS_NAME_FNS__ || {};
  var basename = FNS.basename, safeName = FNS.safeName, isReal = FNS.isReal;
  var fired = false;

  function pvfsCall(method, payload) {
    var t = window.__DSH_TRANSPORT__;
    if (!t || typeof t.fetch !== 'function') return Promise.resolve(null);
    var msg = { type: 'client-request', rpcId: 'r-' + Math.random(), method: method, payload: payload };
    return t.fetch('api/' + method, {
      method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(msg)
    }).then(function (r) { return r.json(); }).catch(function () { return null; });
  }
  function kotlinList() {
    var msg = { type: 'client-request', rpcId: 'rl-' + Math.random(), method: 'host.workspace.list', payload: {} };
    return fetch('/api/host.workspace.list', {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'X-Dsh-Local-Token': window.__DSH_LOCAL_TOKEN__ || '' },
      body: JSON.stringify(msg)
    }).then(function (r) { return r.json(); }).catch(function () { return null; });
  }
  function ensure() {
    if (fired || !window.__DSH_LOCAL_TOKEN__ || !basename || !safeName || !isReal) return;
    fired = true;
    return kotlinList().then(function (j) {
      var v = j && j.result && j.result.value;
      var list = (v && v.workspaces) || [];
      var path = v && v.path;
      if (!list.length || !isReal(path)) { LOG.push('skip ' + path + ' n=' + list.length); return; }
      var name = safeName(basename(path), path);
      LOG.push('ensure ' + path + ' -> /dsh/' + name);
      return pvfsCall('directoryPicker/createDirectory', { args: { path: '/dsh', name: name } })
        .then(function (r) {
          LOG.push('mkdir ' + (r && r.result && r.result.ok));
          // 旧版纯中文名曾坍缩成 /dsh/_：已持久化的 session 仍以它为 cwd。
          // 同时建一个空的兼容目录，避免重启后 realpath('/dsh/_') 报 ENOENT；
          // 新工作区一律使用上面的确定性唯一路径。
          return pvfsCall('directoryPicker/createDirectory', { args: { path: '/dsh', name: '_' } });
        })
        .then(function (r) { LOG.push('legacy-mkdir ' + (r && r.result && r.result.ok)); });
    }).catch(function (e) { LOG.push('err ' + String(e)); });
  }
  window.__DSH_WS_RESTORE_NOW__ = ensure;
  function poll(tries) {
    if (window.__DSH_TRANSPORT__ && window.__DSH_LOCAL_TOKEN__) { ensure(); return; }
    if (tries <= 0) return;
    setTimeout(function () { poll(tries - 1); }, 200);
  }
  poll(150);
})();

/**
 * 侧栏「添加工作区」(+) 入口：当前 build 的 workspace.picker.directoryFlow slot 被
 * VFS 浏览器插件占用，点击后弹出的是 VFS 目录浏览器而不是系统 SAF。这里在捕获阶段
 * 拦下该按钮点击，改走 __DSH_DIRECTORY_PICKER__.pick()（→ directory.pick → 系统 SAF），
 * 再把结果喂给前端已暴露的 createWorkspace/startSession，复用上面已验证的同步链路。
 * 其它按钮、其它点击一律不拦；原生 picker 不可用时原样放行。
 */
(function () {
  if (window.__DSH_NATIVE_PICK_ENTRY__) return;
  window.__DSH_NATIVE_PICK_ENTRY__ = true;
  var LOG = window.__DSH_NATIVE_PICK_ENTRY_LOG__ = [];

  function isAdd(el) {
    // 侧栏 (+) 用 aria-label="添加工作区"；主界面（对话空白页的「选择工作区」菜单）
    // 里的同功能项只有文本 "添加工作区…"（role=menuitem，无 aria-label）。两者都要拦。
    var a = el && el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title') || '');
    var t = el && el.textContent ? el.textContent : '';
    return /添加工作区|add workspace/i.test(String(a)) || /^\s*(添加工作区|add workspace)\s*[….\.]?\s*$/i.test(String(t));
  }
  // Kotlin 端 SAF 授权完成后，host.workspace.list.path 是权威的当前真实目录。
  function currentPath() {
    var msg = { type: 'client-request', rpcId: 'cp-' + Math.random(), method: 'host.workspace.list', payload: {} };
    return fetch('/api/host.workspace.list', {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'X-Dsh-Local-Token': window.__DSH_LOCAL_TOKEN__ || '' },
      body: JSON.stringify(msg),
    }).then(function (r) { return r.json(); })
      .then(function (j) { return j.result && j.result.value && j.result.value.path; })
      .catch(function () { return null; });
  }
  function waitChange(before, tries) {
    return currentPath().then(function (after) {
      LOG.push('poll ' + after);
      if (after && after !== before) return after;
      if (tries <= 0) return null;
      return new Promise(function (res) { setTimeout(res, 500); })
        .then(function () { return waitChange(before, tries - 1); });
    });
  }
  function appFns() {
    var el = Array.from(document.querySelectorAll('*')).find(function (e) {
      return Object.keys(e).some(function (k) { return k.indexOf('__reactFiber$') === 0; });
    });
    if (!el) return null;
    var key = Object.keys(el).find(function (k) { return k.indexOf('__reactFiber$') === 0; });
    var root = el[key]; while (root && root.return) root = root.return;
    var fns = { cw: null, ss: null }; var seen = new Set();
    (function walk(f, d) {
      if (!f || d > 50 || seen.has(f)) return; seen.add(f);
      var p = f.memoizedProps || {};
      if (typeof p.createWorkspace === 'function') fns.cw = p.createWorkspace;
      if (typeof p.startSession === 'function') fns.ss = p.startSession;
      walk(f.child, d + 1); walk(f.sibling, d);
    })(root, 0);
    return fns;
  }

  document.addEventListener('click', function (ev) {
    var t = ev.target;
    var btn = t && t.closest ? t.closest('button,[role=button]') : null;
    if (!btn || !isAdd(btn)) return;
    var picker = window.__DSH_DIRECTORY_PICKER__;
    if (!picker || typeof picker.pick !== 'function') return;
    LOG.push('click ' + (btn.getAttribute('aria-label') || btn.textContent || ''));
    ev.preventDefault(); ev.stopPropagation(); ev.stopImmediatePropagation();
    // 菜单项被拦截后 React 的 onSelect 不会执行，菜单会留在屏幕上；用 Escape 关掉它。
    try { btn.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true })); } catch (e) {}
    var fns = appFns();
    var before = null;
    // 原生 pick() 的桥响应在部分 OEM 上会迟到/为空；轮询 Kotlin 的权威当前目录，
    // 一旦变化就喂给已验证的 createWorkspace/startSession 同步链路。
    currentPath().then(function (p) { before = p; return Promise.resolve(picker.pick()); }).then(function (picked) {
      LOG.push('picked ' + picked);
      if (picked) return picked;
      return waitChange(before, 200);
    }).then(function (path) {
      LOG.push('path ' + path);
      if (!path || !fns || !fns.cw) return;
      return fns.cw({ path: path }).then(function (ws) {
        LOG.push('cw ' + (ws && ws.workspaceId));
        if (ws && fns.ss) return fns.ss(ws.workspaceId, { clearPreviousDraft: false });
      });
    }).catch(function (e) { LOG.push('err ' + String(e)); });
  }, true);
})();
""".trimIndent()
}
