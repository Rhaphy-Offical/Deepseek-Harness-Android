package ai.deepseek.dsh.android.host

/**
 * Android 登录入口与账号菜单适配。
 *
 * 菜单「登录」项原生带用户图标；因此只替换该项的文字节点，保留原有图标/样式，
 * 不整体写 textContent（会抹掉图标）、不新增自定义 logo 或浮层。
 * 登录态由 __DSH_ACCOUNT__.oauthStatus 提供；点击「登录」走宿主系统浏览器 OAuth；
 * 登录成功不 reload（避免退回 Choose Preview data），只同步菜单文案。
 */
object LoginScript {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_LOGIN_INSTALLED__) return;
  window.__DSHA_LOGIN_INSTALLED__ = true;
  var acc = function(){ return window.__DSH_ACCOUNT__ || {}; };
  var state = { signedIn: false, contact: '' };

  // 防御：若因其他原因 reload，自动恢复 preview，避免退回 fixture 选择页。
  try {
    if (sessionStorage.getItem('dsha_after_login') === '1') {
      sessionStorage.removeItem('dsha_after_login');
      var tries = 0;
      var resume = setInterval(function () {
        var b = Array.prototype.find.call(document.querySelectorAll('button,[role="button"]'), function (x) {
          return (x.textContent || '').trim() === 'Start Preview';
        });
        if (b) { clearInterval(resume); b.click(); }
        else if (++tries > 60) clearInterval(resume);
      }, 500);
    }
  } catch (e) {}

  // 只替换包含「登录」的文字节点，保留菜单项原有的 SVG 图标与结构。
  function replaceLabel(el, from, to){
    var walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      var n = walker.currentNode, v = n.nodeValue || '';
      if (v.indexOf(from) >= 0) { n.nodeValue = v.replace(from, to); return true; }
    }
    var spans = el.querySelectorAll('span');
    for (var i = spans.length - 1; i >= 0; i--) {
      if ((spans[i].textContent || '').trim() === from) { spans[i].textContent = to; return true; }
    }
    return false;
  }
  function applyState(){
    var want = state.signedIn ? '退出登录' : '登录';
    var other = state.signedIn ? '登录' : '退出登录';
    var items = document.querySelectorAll('[role="menuitem"]');
    for (var i = 0; i < items.length; i++) {
      var el = items[i];
      if ((el.textContent || '').trim() === other) replaceLabel(el, other, want);
    }
    var trigger = document.querySelector('[aria-label="账号菜单"]');
    if (trigger) {
      var spans = trigger.querySelectorAll('span');
      for (var j = 0; j < spans.length; j++) {
        var s = spans[j], t = (s.textContent || '').trim();
        if (t === '更多' || t === 'More' || t === state.contact) {
          if (state.signedIn && state.contact && s.textContent !== state.contact) s.textContent = state.contact;
          else if (!state.signedIn && t === state.contact && s.textContent !== '更多') s.textContent = '更多';
        }
      }
    }
  }
  // 在下一帧绘制前应用，避免先渲染「登录」再改成「退出登录」的闪烁。
  var scheduled = false;
  function schedule(){
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(function(){ scheduled = false; applyState(); });
  }
  function refresh(){
    return Promise.resolve(acc().oauthStatus ? acc().oauthStatus() : {signedIn:false}).then(function(s){
      var nextIn = !!(s && s.signedIn);
      var u = s && s.user;
      var nextContact = (u && (u.contact || u.name)) || '';
      if (nextIn !== state.signedIn || nextContact !== state.contact) {
        state.signedIn = nextIn; state.contact = nextContact; schedule();
      }
      return state;
    }, function(){ return state; });
  }
  function startLogin(){
    return Promise.resolve(acc().oauthStart ? acc().oauthStart() : {ok:false, reason:'桥接未就绪'}).then(function(r){
      if (!r || r.ok !== false) {
        var n = 0;
        var timer = setInterval(function(){
          n += 1;
          refresh().then(function(s){ if (s.signedIn || n > 100) clearInterval(timer); });
        }, 3000);
      }
    }).catch(function(){});
  }

  document.addEventListener('click', function(e){
    var el = e.target && e.target.closest ? e.target.closest('[role="menuitem"]') : null;
    if (!el || el.closest('[role="dialog"]')) return;
    var t = (el.textContent || '').trim();
    if (t !== '登录' && t !== '退出登录') return;
    e.preventDefault();
    e.stopImmediatePropagation();
    if (state.signedIn) {
      Promise.resolve(acc().oauthSignOut ? acc().oauthSignOut() : false).then(refresh, function(){});
    } else {
      startLogin();
    }
  }, true);

  function start(){
    refresh();
    setInterval(refresh, 3000);
    try {
      var obs = new MutationObserver(schedule);
      obs.observe(document.documentElement, { subtree: true, childList: true, characterData: true });
    } catch (e) {}
    schedule();
  }
  if (document.body) start();
  else document.addEventListener('DOMContentLoaded', start, { once: true });
})();
"""
}
