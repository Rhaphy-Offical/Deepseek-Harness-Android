package ai.deepseek.dsh.android.host

/**
 * 页面主世界的同源 fetch 补丁：把任意插件的 `/plugins/<包名>/...` 请求
 * 交给页面已经建立的 Worker tunnel（`window.__DSH_TRANSPORT__.fetch`）。
 *
 * 这里不再硬编码 WorkBuddy 包名：任何新装的 GitHub/npm 插件 client 只要走
 * `/plugins/<包名>/` 同源路径，都自动获得同一条改道，与包名无关。
 *
 * 设备内 127.0.0.1:3080 由 Kotlin 宿主监听，它没有插件路由；
 * 原生 fetch 落到兜底 405 "method not allowed"，插件 client 再对其做 JSON.parse
 * 就报 `Unexpected token 'm'`。而 Worker 的 webServer 路由表里确实注册了这些路径，
 * tunnel 会把非 API 请求交给那份路由表，所以这里是唯一正确的转接位置。
 *
 * 必须在插件 client bundle 求值之前注入（MainActivity.onPageStarted →
 * InjectedScripts.ALL）。补丁位于 localTokenScript() 之后，因此它包住的 fetch
 * 已经会给 API 请求加本机 token；本脚本只拦插件路径，API 与静态资源保持原样。
 */
object PluginFetchBridgeScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_PLUGIN_FETCH_BRIDGE__) return;
  window.__DSH_PLUGIN_FETCH_BRIDGE__ = true;
  var stats = window.__DSH_PLUGIN_FETCH_BRIDGE_STATS__ = {
    calls: 0, fallback: 0, errors: [], lastPath: ''
  };
  var originalFetch = window.fetch;
  if (typeof originalFetch !== 'function') return;
  // 通用：任意插件包名，不再硬编码 dsh-connect-workbuddy。
  var PREFIX = '/plugins/';
  var PLUGIN_ROUTE = /^\/plugins\/[^/]+\//;
  // 插件也可用 webServer 注册自己的路由段（如 dsh-pet 的 /dsh-pet-7340），
  // 经 document.baseURI 拼成 "<页面路径>/<路由段>/..."。这类同源路径同样改道。
  var PAGE_ROUTE_PREFIX = location.pathname.replace(/\/$/, '') + '/';

  /** Return the normalized same-origin plugin path, or null for every other URL. */
  function pluginPath(input, base) {
    var text;
    if (typeof input === 'string') text = input;
    else if (input && typeof input.url === 'string') text = input.url;
    else if (input && typeof input.toString === 'function') text = String(input);
    else return null;
    var absolute;
    try { absolute = new URL(text, base); } catch (e) { return null; }
    if (absolute.origin !== location.origin) return null;
    var path = absolute.pathname;
    // 插件按 document.baseURI 拼路由：预览页会多出 /preview-app/preview.html。
    var at = path.indexOf(PREFIX);
    if (at !== -1) {
      var candidate = path.slice(at);
      if (PLUGIN_ROUTE.test(candidate)) return candidate + absolute.search;
    }
    // 插件自注册路由段：页面 base 路径下第一段路由（如 /preview-app/preview.html/dsh-pet-7340/config）。
    // Worker webServer 注册的是 /dsh-pet-7340（无页面前缀），因此改道时去掉页面前缀，
    // 否则 tunnel 收到的 path 多了 /preview-app/preview.html 会 404。
    if (path.indexOf(PAGE_ROUTE_PREFIX) === 0 && path.indexOf('/api/') === -1) {
      var rest = path.slice(PAGE_ROUTE_PREFIX.length);
      if (/^[A-Za-z0-9._-]+\//.test(rest)) return '/' + rest + absolute.search;
    }
    return null;
  }

  // 带页面前缀的同源 API 路径归一化："/preview-app/preview.html/api/xxx" → "/api/xxx"。
  // DSH 插件/交付物按 document.baseURI 拼路由；Kotlin 宿主只认无前缀 /api/*。
  function normalizePrefixedApi(raw) {
    try {
      var u = new URL(String(raw || ''), location.href);
      if (u.origin !== location.origin) return null;
      // 页面在 /preview-app/preview.html；相对 "api/x" 解析成 /preview-app/api/x
      // （URL 把 preview.html 当文件名替换）。用页面所在目录 /preview-app/ 做前缀。
      var dir = location.pathname.slice(0, location.pathname.lastIndexOf('/') + 1);
      if (u.pathname.indexOf(dir) === 0) {
        var rest = u.pathname.slice(dir.length);
        if (rest.indexOf('api/') === 0) return '/api/' + rest.slice(4) + u.search;
      }
    } catch (e) {}
    return null;
  }
  window.fetch = function (input, init) {
    // window.fetch 也归一化带页面前缀的 API，走原生宿主路由（不进 tunnel）。
    var normalized = normalizePrefixedApi(typeof input === 'string' ? input : (input && input.url) || '');
    if (normalized !== null) {
      var args = Array.prototype.slice.call(arguments);
      args[0] = normalized;
      return originalFetch.apply(this, args);
    }
    var path = pluginPath(input, location.href);
    if (path === null) return originalFetch.apply(this, arguments);
    var transport = window.__DSH_TRANSPORT__;
    if (!transport || typeof transport.fetch !== 'function') {
      stats.fallback++;
      return originalFetch.apply(this, arguments);
    }
    stats.calls++;
    stats.lastPath = path;
    try {
      var request = input;
      if (typeof input === 'string' || input instanceof URL) request = path;
      else if (input && typeof input.url === 'string') request = new Request(new URL(path, location.origin), input);
      return transport.fetch(request, init);
    } catch (e) {
      stats.errors.push(String(e));
      return originalFetch.apply(this, arguments);
    }
  };

  // <img> 不走 window.fetch（浏览器原生图片加载器），插件路由的图片会 404/破图。
  // 用 MutationObserver 把指向插件路由的 img src 经上面的 fetch 补丁取回，转成 blob URL，
  // 绕过原生加载器。对任意插件的 logo/头像/图片通用生效。
  function rewritePluginImages(root) {
    var imgs = (root && root.querySelectorAll) ? root.querySelectorAll('img[src]') : [];
    for (var i = 0; i < imgs.length; i++) rewriteOneImage(imgs[i]);
  }
  function rewriteOneImage(img) {
    var path = pluginPath(img.getAttribute('src'), location.href);
    if (path === null || img.__dshBlobRewritten) return;
    img.__dshBlobRewritten = true;
    var src = img.getAttribute('src');
    // 用原始 src（带页面前缀的完整 URL）走 patched fetch，pluginPath 才会识别并改道到 tunnel。
    window.fetch(src).then(function (r) {
      if (!r.ok) return null;
      // tunnel 的 Response.blob() 会损字节；arrayBuffer() 正确，显式按 content-type 造 Blob。
      return r.arrayBuffer().then(function (buf) {
        var type = r.headers.get('content-type') || 'application/octet-stream';
        return new Blob([buf], { type: type });
      });
    }).then(function (blob) {
      if (!blob) return;
      var blobUrl = URL.createObjectURL(blob);
      img.src = blobUrl;
    }).catch(function () {});
  }
  try {
    var obs = new MutationObserver(function (muts) {
      for (var i = 0; i < muts.length; i++) {
        var adds = muts[i].addedNodes;
        for (var j = 0; j < adds.length; j++) {
          if (adds[j].nodeType === 1) {
            if (adds[j].tagName === 'IMG') rewriteOneImage(adds[j]);
            rewritePluginImages(adds[j]);
          }
        }
      }
    });
    obs.observe(document.documentElement || document, { childList: true, subtree: true });
    rewritePluginImages(document);
  } catch (e) {}
})();
""".trimIndent()
}
