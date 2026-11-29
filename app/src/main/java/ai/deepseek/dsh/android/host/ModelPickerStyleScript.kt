package ai.deepseek.dsh.android.host

/**
 * 给输入框右下角的模型选择触发器补一个背景胶囊。
 *
 * DSH 上游的 `.XgL0oq_trigger` 在 Android WebView 下 computed style 为
 * background:transparent / border:none，视觉上像"少了个背景框"（左边的权限按钮
 * 也是透明，但用户只要求模型框）。这里用注入 CSS + MutationObserver 在元素出现时
 * 加一层浅色背景/圆角/内边距，与 DSH 玻璃卡片风格一致；不改上游 bundle，带标记幂等。
 */
object ModelPickerStyleScript {
    val SCRIPT: String = """
(function () {
  if (window.__DSH_MODEL_PICKER_STYLE__) return;
  window.__DSH_MODEL_PICKER_STYLE__ = true;
  var CSS = '[class*="XgL0oq_trigger"]{' +
    'background:rgba(255,255,255,0.95)!important;' +
    'color:#0F1115!important;' +
    'border:1px solid rgba(0,0,0,0.06)!important;' +
    'border-radius:8px!important;' +
    'padding:2px 8px!important;' +
    'margin-left:6px!important;' +
    'width:fit-content!important;min-width:0!important;max-width:none!important;' +
    'white-space:nowrap!important;flex:0 0 auto!important;}' +
    '[class*="XgL0oq_root"]{width:fit-content!important;min-width:0!important;}' +
    // 弹出的模型菜单：Android WebView 下 surface 的展开动画卡在 9px + overflow:hidden，
    // 导致白底只有顶部一小条、内容（3 行模型）浮在框外。强制高度包住内容 + overflow 可见。
    '[class*="XgL0oq_menu"],[class*="_59QN7a_surface"]{' +
    'background:#ffffff!important;' +
    'border:1px solid rgba(0,0,0,0.08)!important;' +
    'box-shadow:0 8px 24px rgba(0,0,0,0.12)!important;' +
    'height:auto!important;min-height:98px!important;overflow:visible!important;}' +
    // 菜单文字居中（heading 与每个选项）
    // 对齐 DeepSeek App 原生模型选择器：内容占满整行、左对齐、选项整行可选。
    '[class*="XgL0oq_menu"] [class*="XgL0oq_groups"],' +
    '[class*="XgL0oq_menu"] [class*="_2V0CvG_group"]{' +
    'width:100%!important;left:0!important;right:0!important;' +
    'box-sizing:border-box!important;}' +
    '[class*="XgL0oq_menu"] [class*="XgL0oq_option"]{' +
    'width:100%!important;justify-content:flex-start!important;' +
    'text-align:left!important;padding:6px 12px!important;' +
    'min-height:38px!important;}' +
    '[class*="XgL0oq_menu"] [class*="_2V0CvG_heading"]{' +
    'text-align:left!important;padding:6px 12px!important;}';
  try {
    var s = document.createElement('style');
    s.setAttribute('data-dsh-model-picker-style', '');
    s.textContent = CSS;
    (document.head || document.documentElement).appendChild(s);
  } catch (e) {}

  // Android WebView 不支持 CSS anchor positioning（anchor-name/anchor()）。
  // DSH 用锚点定位弹出菜单，二级菜单在 WebView 里会回退到屏幕左上角（文字跑飞、
  // 背景卡片却留在 trigger 上方）。这里用 MutationObserver 检测跑飞的菜单/内容，
  // 手动定位到 trigger 附近，覆盖失效的锚点定位。对任意层级菜单通用。
  function fixAnchors() {
    try {
      var trigger = document.querySelector('[class*="XgL0oq_trigger"]');
      if (!trigger) return;
      var tr = trigger.getBoundingClientRect();
      if (tr.width === 0) return;
      function place(el, isCard) {
        var r = el.getBoundingClientRect();
        if (r.width === 0) return;
        // 每次按当前实际位置判断（幂等）：跑飞就归位；位置对了就不动。
        // 不能用一次性标记 —— 二级菜单复用同一元素但内容/尺寸会变，需要重算。
        // WebView 不支持 anchor()：CSS 的 right:anchor(right)/bottom:calc(anchor(top)) 失效，
        // left:12px 硬编码把菜单拉到屏幕左边。彻底改成相对 trigger 的固定定位，
        // 必须清掉失效的 right/bottom（否则和 left 冲突）。
        if (isCard || Math.abs(r.x - tr.x) > 120) {
          el.style.setProperty('position', 'fixed', 'important');
          el.style.setProperty('right', 'auto', 'important');
          el.style.setProperty('bottom', 'auto', 'important');
          el.style.setProperty('left', Math.round(tr.x) + 'px', 'important');
          el.style.setProperty('top', Math.max(8, Math.round(tr.y - r.height - (isCard ? 8 : 0))) + 'px', 'important');
          if (isCard) {
            // 宽度贴紧内容：fit-content 让白卡片按最长一行文字收缩，不固定 240px 留大空白。
            el.style.setProperty('width', 'fit-content', 'important');
            el.style.setProperty('min-width', '120px', 'important');
            el.style.setProperty('max-width', 'calc(100vw - 24px)', 'important');
          }
          el.__dshAnchorFixed = true;
        }
      }
      Array.prototype.forEach.call(document.querySelectorAll('[class*="XgL0oq_menu"],[class*="_59QN7a_surface"]'), function(m){ place(m, true); });
      Array.prototype.forEach.call(document.querySelectorAll('[class*="XgL0oq_groups"]'), function(g){ place(g, false); });
      // 二级菜单（模型列表）可能是独立 popover：找所有可见、含模型名文本、且 fixed/absolute 的容器一并归位。
      Array.prototype.forEach.call(document.querySelectorAll('[role="listbox"],[role="menu"],[class*="popover"],[class*="dropdown"]'), function(p){
        var txt = (p.innerText || '');
        if (txt.indexOf('DeepSeek') >= 0 || txt.indexOf('qwen') >= 0 || txt.indexOf('模型') >= 0) place(p, true);
      });
    } catch (e) {}
  }
  try {
    var mo = new MutationObserver(function(){ fixAnchors(); });
    mo.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true, attributeFilter: ['style','class'] });
    setInterval(fixAnchors, 600);
  } catch (e) {}
})();
""".trimIndent()
}
