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
    'height:auto!important;min-height:98px!important;overflow:visible!important;}';
  try {
    var s = document.createElement('style');
    s.setAttribute('data-dsh-model-picker-style', '');
    s.textContent = CSS;
    (document.head || document.documentElement).appendChild(s);
  } catch (e) {}
})();
""".trimIndent()
}
