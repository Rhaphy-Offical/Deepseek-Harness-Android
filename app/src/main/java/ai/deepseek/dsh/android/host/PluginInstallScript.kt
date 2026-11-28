package ai.deepseek.dsh.android.host

/**
 * 把 DSH 插件页的「添加插件」入口接到本项目的 Android 插件适配器。
 *
 * 点击后弹出本地安装对话框，输入 npm 包名 -> plugin.add 桥；进度由
 * plugin.install.progress 事件逐行显示，并同步写入工作区 progress.md。
 * 不修改 DSH 源码，激活必须重载页面，桥结果不会伪造 activated=true。
 */
object PluginInstallScript {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_PLUGIN_INSTALL_INSTALLED__) return;
  window.__DSHA_PLUGIN_INSTALL_INSTALLED__ = true;
  var DLG_ID = 'dsha-plugin-install-dialog';
  function labelOf(el) {
    if (!el) return '';
    return (el.getAttribute && (el.getAttribute('aria-label') || '')) + ' ' + ((el.textContent || '').trim());
  }
  function cssVar(name, fallback) {
    try {
      var v = getComputedStyle(document.body || document.documentElement).getPropertyValue(name).trim();
      return v || fallback;
    } catch (e) { return fallback; }
  }
  /** 从当前 DSH 页面读取原生 computed style / 主题变量，避免对话框写死浅色。 */
  function nativeTheme() {
    var host = document.querySelector('[role="dialog"]') || document.body || document.documentElement;
    var cs = getComputedStyle(host);
    var transparent = /^(transparent|rgba\(0, 0, 0, 0\))$/;
    return {
      bg: (!transparent.test(cs.backgroundColor) ? cs.backgroundColor : '') || cssVar('--dsw-alias-bg-elevated', '#fff'),
      fg: cs.color || cssVar('--dsw-alias-label-primary', '#0f1115'),
      sub: cssVar('--dsw-alias-label-secondary', '#61666b'),
      border: cssVar('--dsw-alias-border-l3', '#ddd'),
      surface: cssVar('--dsw-alias-bg-base', '#f5f6f7'),
      radius: cssVar('--dsw-alias-radius-md', '20px')
    };
  }
  function openDialog() {
    var old = document.getElementById(DLG_ID);
    if (old) { if (old.parentNode) old.parentNode.removeChild(old); }
    var t = nativeTheme();
    var BTN_CSS = 'height:34px;padding:0 16px;border-radius:12px;border:1px solid ' + t.border +
      ';background:transparent;color:' + t.fg + ';cursor:pointer;font-family:inherit;font-size:14px;';
    var wrap = document.createElement('div');
    wrap.id = DLG_ID;
    wrap.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:2147483600;background:rgba(0,0,0,.45);display:flex;align-items:center;justify-content:center;';
    var box = document.createElement('div');
    box.style.cssText = 'width:min(620px,92vw);max-height:86vh;overflow:auto;background:' + t.bg +
      ';color:' + t.fg + ';border:1px solid ' + t.border + ';border-radius:' + t.radius +
      ';padding:22px 24px;box-shadow:0 12px 40px rgba(0,0,0,.3);font-family:inherit;font-size:14px;';
    function node(tag, css, text) {
      var el = document.createElement(tag);
      if (css) el.style.cssText = css;
      if (text) el.textContent = text;
      return el;
    }
    box.appendChild(node('div', 'font-size:16px;font-weight:600;margin-bottom:6px;', '添加插件（DSHA 本地适配）'));
    box.appendChild(node('div', 'font-size:12px;color:' + t.sub + ';margin-bottom:12px;', '仅接受 npm 包名（可带 @scope 与精确版本）。安装过程会逐行写入工作区，重载页面后插件才会激活。'));
    var input = node('input', 'width:100%;height:38px;border:1px solid ' + t.border + ';border-radius:10px;padding:0 12px;box-sizing:border-box;margin-bottom:10px;font-family:inherit;font-size:14px;background:' + t.surface + ';color:' + t.fg + ';');
    input.type = 'text';
    input.placeholder = 'npm 包名，例如 @scope/name@1.2.3';
    box.appendChild(input);
    var status = node('div', 'font-size:13px;color:' + t.sub + ';margin-bottom:8px;', '请输入包名');
    box.appendChild(status);
    var log = node('pre', 'max-height:240px;overflow:auto;background:' + t.surface + ';color:' + t.fg + ';border-radius:12px;padding:12px;font-size:12px;white-space:pre-wrap;margin:0 0 12px;', '');
    box.appendChild(log);
    var bar = node('div', 'display:flex;gap:8px;justify-content:flex-end;');
    var closeBtn = node('button', BTN_CSS, '关闭');
    var reloadBtn = node('button', BTN_CSS, '重载页面');
    var installBtn = node('button', 'height:34px;padding:0 16px;border-radius:12px;border:1px solid ' + t.fg +
      ';background:' + t.fg + ';color:' + t.bg + ';cursor:pointer;font-family:inherit;font-size:14px;', '开始安装');
    closeBtn.onclick = function () {
      window.__DSHA_PLUGIN_PROGRESS__ = null;
      if (wrap.parentNode) wrap.parentNode.removeChild(wrap);
    };
    reloadBtn.onclick = function () { location.reload(); };
    installBtn.onclick = function () {
      var spec = String(input.value || '').trim();
      if (!spec) { status.textContent = '请输入 npm 包名'; return; }
      log.textContent = '';
      var safe = spec.replace(/[^a-zA-Z0-9@._\/-]/g, '_');
      status.textContent = '正在安装，进度同时写入 /dsh/workspace/.dsh-plugin-install/' + safe + '/progress.md';
      window.__DSHA_PLUGIN_PROGRESS__ = function (line) {
        log.textContent += String(line || '') + '\n';
        log.scrollTop = log.scrollHeight;
      };
      if (typeof window.__DSH_POST__ !== 'function') {
        status.textContent = '桥不可用：请确认运行在 DSHA 本机宿主页面';
        return;
      }
      installBtn.disabled = true;
      window.__DSH_POST__('plugin.add', { spec: spec }).then(function (r) {
        installBtn.disabled = false;
        status.textContent = (r && r.message) || '安装结束';
        if (r && r.logPath) log.textContent += '\n工作区日志：' + r.logPath + '\n';
        if (r && r.ok) status.textContent += '；重载页面后才会激活（activated=false）。';
      }).catch(function (e) {
        installBtn.disabled = false;
        status.textContent = '安装失败：' + ((e && e.message) || e);
      });
    };
    bar.appendChild(closeBtn);
    bar.appendChild(reloadBtn);
    bar.appendChild(installBtn);
    box.appendChild(bar);
    wrap.appendChild(box);
    wrap.addEventListener('click', function (e) { if (e.target === wrap) closeBtn.onclick(); });
    document.body.appendChild(wrap);
    input.focus();
  }
  document.addEventListener('click', function (e) {
    if (e.target && e.target.closest && e.target.closest('#' + DLG_ID)) return;
    var el = e.target && e.target.closest ? e.target.closest('button,[role="button"],span,div') : null;
    if (!el) return;
    if (labelOf(el).indexOf('添加插件') < 0) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    openDialog();
  }, true);
})();
"""
}
