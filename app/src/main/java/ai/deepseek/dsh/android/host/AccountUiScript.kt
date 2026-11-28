package ai.deepseek.dsh.android.host

/**
 * 设置页「账号 / 凭据」面板：调用 `window.__DSH_ACCOUNT__` 的 OAuth 与 API Key 能力。
 * 幂等注入，dialog 级事件委托切换，避免与 DSH 原生设置 tab 互相残留。
 *
 * 注意：当 `window.__DSH_DISABLE_SETTINGS_PANELS__ === true` 时本脚本整体 no-op，
 * 不插入任何节点、不注册监听器，账号能力改由 [AndroidSettingsScript] 的独立浮层提供。
 */
object AccountUiScript {

    const val SCRIPT = """
(function(){
  if (window.__DSH_DISABLE_SETTINGS_PANELS__ || window.__DSH_ACCOUNT_UI_INSTALLED__) return;
  window.__DSH_ACCOUNT_UI_INSTALLED__ = true;
  function acc(){ return window.__DSH_ACCOUNT__ || {}; }
  function toast(text, isError){
    var d = document.createElement('div');
    d.setAttribute('data-dsh-oauth-toast', isError ? 'error' : 'hint');
    d.style.cssText = 'position:fixed;left:16px;bottom:16px;z-index:99999;max-width:420px;background:' +
      (isError ? '#9b2c2c' : '#1b7f4b') + ';color:#fff;padding:10px 14px;border-radius:8px;font-size:13px;';
    d.textContent = text;
    document.body.appendChild(d);
    setTimeout(function(){ if (d.parentNode) d.parentNode.removeChild(d); }, 6000);
  }
  function statusText(el, s){
    el.textContent = s && s.signedIn ? ('已登录' + (s.user && s.user.name ? '：' + s.user.name : ''))
      : '未登录（可使用 API Key 凭据）';
  }
  function refresh(panel){
    var st = panel.querySelector('[data-dsh-account-status]');
    Promise.resolve(acc().oauthStatus ? acc().oauthStatus() : {signedIn:false})
      .then(function(s){ statusText(st, s); }, function(){ statusText(st, {signedIn:false}); });
  }
  function tryInject(){
    if (document.querySelector('[data-dsh-account-panel]')) return;
    var dialogs = Array.prototype.filter.call(document.querySelectorAll('[role="dialog"]'), function(d){
      return (d.textContent || '').indexOf('通用设置') >= 0 && (d.textContent || '').indexOf('插件') >= 0;
    });
    if (!dialogs.length) return;
    var dialog = dialogs[dialogs.length - 1];
    var nav = dialog.querySelector('nav') || dialog.querySelector('[class*="navList"]');
    var contents = Array.prototype.filter.call(dialog.querySelectorAll('[class*="VOzbGW_content"]'), function(e){
      return !e.hasAttribute('data-dsh-permissions-panel') && !e.hasAttribute('data-dsh-llm-panel') &&
             !e.hasAttribute('data-dsh-plugin-panel') && !e.hasAttribute('data-dsh-account-panel');
    });
    var nativeContent = contents[0] || null;
    var panel = document.createElement('section');
    panel.setAttribute('data-dsh-account-panel', '1');
    panel.className = 'VOzbGW_content';
    panel.style.cssText = 'max-width:720px;padding:12px 14px;display:none;';
    var title = document.createElement('div');
    title.textContent = '账号 / 凭据';
    title.style.cssText = 'font-weight:600;font-size:14px;margin:0 0 6px;';
    panel.appendChild(title);
    var st = document.createElement('div');
    st.setAttribute('data-dsh-account-status', '');
    st.style.cssText = 'font-size:12px;color:var(--dsw-alias-label-tertiary,#888);padding:4px 0;';
    st.textContent = '查询中…';
    panel.appendChild(st);
    var row = document.createElement('div');
    row.style.cssText = 'display:flex;gap:8px;flex-wrap:wrap;padding:8px 0;';
    function button(label, fn, okMessage){
      var b = document.createElement('button');
      b.type = 'button'; b.textContent = label;
      b.style.cssText = 'height:30px;padding:0 12px;border-radius:15px;border:1px solid var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;cursor:pointer;font-size:12px;';
      b.onclick = function(){ Promise.resolve(fn()).then(function(r){
        if (r === false) { st.textContent = label + '失败，请重试'; return; }
        if (r && r.ok === false) { st.textContent = '登录失败：' + (r.reason || r.message || '未知原因'); return; }
        if (okMessage) st.textContent = okMessage;
        refresh(panel);
      }, function(e){ st.textContent = '操作失败：' + String(e && e.message ? e.message : e); }); };
      row.appendChild(b);
    }
    button('浏览器登录', function(){ return acc().oauthStart ? acc().oauthStart() : {ok:false, reason:'桥接未就绪'}; },
      '已请求打开系统浏览器；若没有弹出，请检查默认浏览器设置后再试。');
    button('刷新状态', function(){ return true; });
    button('退出登录', function(){ return acc().oauthSignOut ? acc().oauthSignOut() : false; });
    panel.appendChild(row);
    var keyInput = document.createElement('input');
    keyInput.type = 'password';
    keyInput.placeholder = 'DeepSeek API Key（留空不修改）';
    keyInput.style.cssText = 'width:100%;height:30px;padding:0 8px;margin:4px 0;border-radius:6px;border:1px solid var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;font-size:12px;';
    panel.appendChild(keyInput);
    button('保存 API Key', function(){ return acc().setApiKey ? acc().setApiKey(keyInput.value.trim()) : false; });
    if (nativeContent) dialog.insertBefore(panel, nativeContent); else dialog.appendChild(panel);
    if (nav) {
      var navList = nav.querySelector('[class*="navList"]') || nav.firstElementChild;
      if (navList && !nav.querySelector('[data-dsh-account-nav]')) {
        var base = navList.querySelector('button');
        var entry = document.createElement('button');
        entry.type = 'button';
        entry.setAttribute('data-dsh-account-nav', '1');
        entry.className = base ? base.className.replace(/VOzbGW_active/g, '').trim() : 'VOzbGW_navCell';
        entry.textContent = '账号';
        entry.onclick = function(){
          Array.prototype.forEach.call(navList.querySelectorAll('button'), function(b){
            if (b !== entry) { b.classList.remove('VOzbGW_active'); b.removeAttribute('aria-current'); }
          });
          entry.classList.add('VOzbGW_active'); entry.setAttribute('aria-current', 'true');
          panel.style.display = '';
          if (nativeContent) nativeContent.style.display = 'none';
          refresh(panel);
        };
        dialog.addEventListener('click', function(e){
          var t = e.target && e.target.closest ? e.target.closest('button,[role="tab"]') : null;
          if (!t || t === entry || t.hasAttribute('data-dsh-account-nav')) return;
          if (t.hasAttribute('data-dsh-perm-nav') || t.hasAttribute('data-dsh-plugin-nav')) return;
          panel.style.display = 'none';
          if (nativeContent) nativeContent.style.display = '';
        }, true);
        navList.appendChild(entry);
      }
    }
    refresh(panel);
  }
  // 原版「更多 → 登录」按钮走 DSH account RPC（本宿主未实现），
  // 拦截它并改用浏览器 OAuth；捕获阶段阻止原处理器触发。
  document.addEventListener('click', function(e){
    var t = e.target && e.target.closest ? e.target.closest('button,[role="menuitem"]') : null;
    if (!t || (t.textContent || '').trim() !== '登录') return;
    if (!t.closest('[role="menu"],[role="listbox"]')) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    Promise.resolve(acc().oauthStart ? acc().oauthStart() : {ok:false, reason:'桥接未就绪'})
      .then(function(r){
        if (!r || r.ok === false) {
          toast('浏览器登录失败：' + ((r && (r.reason || r.message)) || '未知原因'), true);
          return;
        }
        toast('已请求打开系统浏览器；若没有弹出，请检查默认浏览器设置后再试。', false);
      }, function(e){ toast('浏览器登录失败：' + String(e && e.message ? e.message : e), true); });
  }, true);
  if (typeof MutationObserver !== 'undefined') {
    var obs = new MutationObserver(function(){ tryInject(); });
    obs.observe(document.documentElement || document.body, {childList:true, subtree:true});
    setTimeout(tryInject, 1500);
  }
})();
"""
}
