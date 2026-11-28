package ai.deepseek.dsh.android.host

/**
 * Android 上 MIUI 等 ROM 会把 type=password / autocomplete=new-password 的输入框
 * 强制切换成"安全键盘"，导致无法粘贴 API Key。本脚本在页面侧把凭据输入框改为
 * 普通文本框并关闭自动填充，仅影响本机 WebView，不改 DSH 源码。
 */
object CredentialInputScript {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_CREDENTIAL_INPUT_INSTALLED__) return;
  window.__DSHA_CREDENTIAL_INPUT_INSTALLED__ = true;
  function fix(input) {
    if (!input || input.tagName !== 'INPUT') return;
    var type = (input.getAttribute('type') || '').toLowerCase();
    if (type === 'password') {
      input.setAttribute('type', 'text');
      input.setAttribute('data-dsha-plain-credential', '1');
    }
    if ((input.getAttribute('autocomplete') || '').toLowerCase() === 'new-password') {
      input.setAttribute('autocomplete', 'off');
    }
  }
  function scan(root) {
    if (!root) return;
    if (root.nodeType === 1 && root.tagName === 'INPUT') fix(root);
    if (root.querySelectorAll) {
      var inputs = root.querySelectorAll('input');
      for (var i = 0; i < inputs.length; i++) fix(inputs[i]);
    }
  }
  try {
    var observer = new MutationObserver(function (records) {
      for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (r.type === 'childList') {
          for (var j = 0; j < r.addedNodes.length; j++) scan(r.addedNodes[j]);
        } else if (r.type === 'attributes' && r.target && r.target.tagName === 'INPUT') {
          fix(r.target);
        }
      }
    });
    function start() {
      scan(document);
      observer.observe(document.documentElement || document.body, {
        subtree: true, childList: true, attributes: true,
        attributeFilter: ['type', 'autocomplete'],
      });
      setTimeout(function () { scan(document); }, 1500);
    }
    if (document.documentElement) start();
    else document.addEventListener('DOMContentLoaded', start, { once: true });
  } catch (e) {}
})();
"""
}
