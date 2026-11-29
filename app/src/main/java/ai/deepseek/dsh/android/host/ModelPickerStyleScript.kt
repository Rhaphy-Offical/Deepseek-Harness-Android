package ai.deepseek.dsh.android.host

/**
 * 模型选择器在 Android WebView 下的视觉与定位适配。
 *
 * 只做两件事：
 * 1. 右下角触发器：白底胶囊、宽度只包住文字（去掉上游 240px 固定宽度），颜色贴主界面。
 * 2. 弹出菜单：Android WebView 不支持 CSS anchor positioning（anchor()），上游菜单会跑飞/压扁；
 *    用 MutationObserver 把菜单归位到 trigger 上方、宽度贴合内容，并补白底/圆角。
 *
 * 严格只作用于模型菜单（[class*=XgL0oq_menu]），不碰一级设置菜单的 cell 布局，
 * 也不给非模型菜单注入任何东西（避免"智能体团队协作"菜单出现搜索框等问题）。
 * 不接价格/标签（由插件通过 slot 提供），不改上游 bundle。
 */
object ModelPickerStyleScript {
    val SCRIPT: String = """
(function () {
  if (window.__DSH_MODEL_PICKER_STYLE__) return;
  window.__DSH_MODEL_PICKER_STYLE__ = true;

  // 触发器：白底胶囊、贴文字、深色字。
  var triggerCSS = '[class*="XgL0oq_trigger"]{' +
    'background:rgba(255,255,255,0.95)!important;' +
    'color:#0F1115!important;' +
    'border:1px solid rgba(0,0,0,0.06)!important;' +
    'border-radius:8px!important;' +
    'padding:2px 8px!important;margin-left:6px!important;' +
    'width:fit-content!important;min-width:0!important;max-width:none!important;' +
    'white-space:nowrap!important;flex:0 0 auto!important;}' +
    '[class*="XgL0oq_root"]{width:fit-content!important;min-width:0!important;}';

  // 菜单白底/圆角/可见内容；不改任何布局属性（避免误伤一级菜单 cell）。
  var menuCSS = '[class*="XgL0oq_menu"],[class*="_59QN7a_surface"]{' +
    'background:#ffffff!important;' +
    'border:1px solid rgba(0,0,0,0.08)!important;' +
    'box-shadow:0 8px 24px rgba(0,0,0,0.12)!important;' +
    'border-radius:12px!important;overflow:visible!important;}';

  try {
    var s = document.createElement('style');
    s.setAttribute('data-dsh-model-picker-style', '');
    s.textContent = triggerCSS + menuCSS;
    (document.head || document.documentElement).appendChild(s);
  } catch (e) {}

  function setStyle(el, prop, value) {
    try { if (el.style.getPropertyValue(prop) !== value) el.style.setProperty(prop, value, 'important'); } catch (e) {}
  }

  // WebView 不支持 anchor()：上游菜单的 left:12px / right:anchor(right) / bottom:calc(anchor(top))
  // 会让菜单跑飞或压成一条。把每个模型菜单归位到 trigger 上方，宽度贴合内容。
  function fixMenus() {
    try {
      var trigger = document.querySelector('[class*="XgL0oq_trigger"]');
      if (!trigger) return;
      var tr = trigger.getBoundingClientRect();
      if (tr.width === 0) return;

      Array.prototype.forEach.call(document.querySelectorAll('[class*="XgL0oq_menu"],[class*="_59QN7a_surface"]'), function (menu) {
        // 关键：上游 groups 是 position:fixed（锚点定位），会脱离卡片浮在页面别处。
        // 改回 static 让它回到卡片内正常文档流，文字才会落在白底里。
        Array.prototype.forEach.call(menu.querySelectorAll('[class*="XgL0oq_groups"]'), function (g) {
          setStyle(g, 'position', 'static');
          setStyle(g, 'left', 'auto'); setStyle(g, 'right', 'auto');
          setStyle(g, 'top', 'auto'); setStyle(g, 'bottom', 'auto');
          setStyle(g, 'width', '100%');
          setStyle(g, 'height', 'auto');
        });
        var r = menu.getBoundingClientRect();
        if (r.width === 0) return;
        // WebView 下 fit-content 会塌陷成最小宽度、展开动画把高度卡在 9px。
        // 用固定宽度贴合最长文字（约 144px + padding）+ 强制最小高度包住 3 行。
        var w = 200;
        setStyle(menu, 'width', w + 'px');
        setStyle(menu, 'min-width', w + 'px');
        setStyle(menu, 'max-width', 'calc(100vw - 24px)');
        setStyle(menu, 'position', 'fixed');
        setStyle(menu, 'right', 'auto');
        setStyle(menu, 'bottom', 'auto');
        setStyle(menu, 'left', Math.round(Math.max(12, Math.min(tr.right - w, innerWidth - w - 12))) + 'px');
        setStyle(menu, 'height', 'auto');
        setStyle(menu, 'min-height', '98px');
        setStyle(menu, 'max-height', 'none');
        var h = menu.getBoundingClientRect().height;
        var top = Math.max(8, Math.round(tr.y - h - 8));
        setStyle(menu, 'top', top + 'px');
      });
    } catch (e) {}
  }
  function schedule() {
    try {
      var mo = new MutationObserver(fixMenus);
      mo.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true, attributeFilter: ['style','class'] });
      setInterval(fixMenus, 600);
      fixMenus();
    } catch (e) {}
  }
  schedule();
})();
""".trimIndent()
}
