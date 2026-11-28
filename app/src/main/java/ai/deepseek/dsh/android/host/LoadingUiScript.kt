package ai.deepseek.dsh.android.host

/**
 * 首屏加载指示（零依赖、幂等、自动消失）。
 *
 * 由 MainActivity 通过 WebViewCompat.addDocumentStartJavaScript 在 document-start 注入，
 * 因此 WebView 背景还是黑屏、#root 尚未渲染时就能看到「DSH 启动中…」。
 * 观察 document 的 childList：#root 一旦有子节点/文本即移除指示器与样式。
 * pointer-events:none 保证提示不拦截任何点击；样式全部走 CSS 变量（带兜底值），
 * 不依赖客户端 bundle 的 class 名或主题实现。
 */
object LoadingUiScript {

    const val SCRIPT: String = """
(function(){
  if (window.__DSH_LOADING_UI_INSTALLED__) return;
  window.__DSH_LOADING_UI_INSTALLED__ = true;
  var ID = 'dsh-loading-ui';
  var STYLE_ATTR = 'data-dsh-loading-ui';
  var timer = null;

  function node(){ return document.getElementById(ID); }
  function hasContent(){
    var root = document.getElementById('root') || document.getElementById('app');
    if (!root) return false;
    return root.childElementCount > 0 || ((root.textContent || '').trim().length > 0);
  }
  function remove(){
    var box = node();
    if (box && box.parentNode) box.parentNode.removeChild(box);
    var css = document.querySelector('style[' + STYLE_ATTR + ']');
    if (css && css.parentNode) css.parentNode.removeChild(css);
    if (timer !== null) { clearTimeout(timer); timer = null; }
    var obs = window.__DSH_LOADING_OBSERVER__;
    if (obs) {
      try { obs.disconnect(); } catch (e) {}
      window.__DSH_LOADING_OBSERVER__ = null;
    }
  }
  function ensure(){
    if (hasContent()) { remove(); return; }
    if (node()) return;
    var parent = document.body || document.documentElement;
    if (!parent) return;
    if (!document.querySelector('style[' + STYLE_ATTR + ']')) {
      var css = document.createElement('style');
      css.setAttribute(STYLE_ATTR, '1');
      css.textContent = [
        ':root{--dsh-loading-fg:var(--dsw-alias-label-secondary,#d0d0d0);' +
          '--dsh-loading-surface:var(--dsw-alias-bg-base,rgba(20,20,20,.92));' +
          '--dsh-loading-accent:var(--dsw-alias-state-brand-primary,#8aa0ff)}',
        '#' + ID + '{position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);' +
          'display:flex;align-items:center;gap:10px;max-width:80vw;padding:10px 16px;' +
          'border-radius:999px;background:var(--dsh-loading-surface);color:var(--dsh-loading-fg);' +
          'font:13px/1.4 system-ui,-apple-system,BlinkMacSystemFont,sans-serif;' +
          'pointer-events:none;user-select:none;-webkit-user-select:none;z-index:1;' +
          'box-shadow:0 2px 12px rgba(0,0,0,.25)}',
        '#' + ID + ' .dsh-loading-dot{width:14px;height:14px;flex:0 0 14px;border-radius:50%;' +
          'border:2px solid var(--dsh-loading-fg);border-top-color:var(--dsh-loading-accent);' +
          'animation:dsh-loading-spin .9s linear infinite}',
        '@keyframes dsh-loading-spin{to{transform:rotate(360deg)}}'
      ].join('');
      (document.head || parent).appendChild(css);
    }
    var box = document.createElement('div');
    box.id = ID;
    box.setAttribute('role', 'status');
    box.setAttribute('aria-live', 'polite');
    box.innerHTML = '<span class="dsh-loading-dot"></span><span>DSH 启动中…</span>';
    parent.appendChild(box);
  }
  function check(){ if (hasContent()) remove(); else ensure(); }

  try {
    if (typeof MutationObserver !== 'undefined') {
      var obs = new MutationObserver(function(){ check(); });
      obs.observe(document, {childList:true, subtree:true});
      window.__DSH_LOADING_OBSERVER__ = obs;
    }
  } catch (e) {}
  document.addEventListener('DOMContentLoaded', check, true);
  // 兜底：加载失败或没有 #root 的页面也不会永久挂着提示（30s 足够慢设备完成首屏）。
  timer = setTimeout(remove, 30000);
  check();
})();
"""
}
