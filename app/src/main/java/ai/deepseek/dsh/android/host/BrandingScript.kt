package ai.deepseek.dsh.android.host

/**
 * Android 端品牌化：把 DSH 默认「DSH 本地构建 / DSH Local Build」替换为
 * 「Deepseek Harness Android」，并同步浏览器标题。运行时改写文本节点，
 * 不改 DSH 源码、不重建 VFS 镜像。
 */
object BrandingScript {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_BRANDING_INSTALLED__) return;
  window.__DSHA_BRANDING_INSTALLED__ = true;
  var NAME = 'Deepseek Harness Android';
  var RE = /DSH\s*本地构建|DSH\s*Local\s*Build/g;
  // 与 RE 同模式但无 g：无 lastIndex 副作用，用于子树快速排除。
  var HAS = /DSH\s*本地构建|DSH\s*Local\s*Build/;
  function walk(node) {
    if (!node) return;
    if (node.nodeType === 3) {
      var value = node.nodeValue || '';
      if (RE.test(value)) {
        RE.lastIndex = 0;
        node.nodeValue = value.replace(RE, NAME);
      }
      RE.lastIndex = 0;
      return;
    }
    if (node.nodeType === 1) {
      // 原生 textContent 先扫整棵子树：没有品牌文案时跳过 JS 递归遍历。
      // 子树的 textContent 包含所有后代文本节点，因此不会漏掉跨节点的匹配。
      if (!HAS.test(node.textContent || '')) return;
      var kids = node.childNodes || [];
      for (var i = 0; i < kids.length; i++) walk(kids[i]);
    }
  }
  function fixTitle() {
    if (document.title && RE.test(document.title)) {
      RE.lastIndex = 0;
      document.title = document.title.replace(RE, NAME);
    }
    RE.lastIndex = 0;
  }
  function apply() {
    walk(document.body || document.documentElement);
    fixTitle();
  }
  try {
    var observer = new MutationObserver(function (records) {
      for (var i = 0; i < records.length; i++) {
        var record = records[i];
        if (record.type === 'characterData') walk(record.target);
        else if (record.type === 'childList') {
          var added = record.addedNodes || [];
          for (var j = 0; j < added.length; j++) walk(added[j]);
        }
      }
      fixTitle();
    });
    function start() {
      apply();
      var root = document.documentElement || document.body;
      if (root) observer.observe(root, { subtree: true, childList: true, characterData: true });
      setTimeout(apply, 1500);
    }
    if (document.documentElement) start();
    else document.addEventListener('DOMContentLoaded', start, { once: true });
  } catch (e) {}
})();
"""
}
