package ai.deepseek.dsh.android.host

/**
 * Android 触摸手感通用适配（注入样式 + 小字标记）。
 *
 * 背景：`MainActivity` 的 Android 全局样式把 `-webkit-tap-highlight-color` 设成了
 * transparent，而上游几乎所有核心控件都没有 `:active` 反馈（CDP 实测 6411 条叶子规则
 * 里只有 13 条 `:active`）。同时图标/箭头/开关/卡片标题/设置字号箭头的命中区普遍
 * 20–36 CSS px，行类控件 32px。
 *
 * 本脚本注入一段仅作用于 `html[data-platform="android"]` 且仅在 `@media (pointer:coarse)`
 * 下生效的通用样式：
 * - P0-1：按钮/触发器/开关/导航 cell 按下时 `filter:brightness(.9)`；用 filter 而非
 *   background，不改主题色、圆角与布局，亮/暗主题都有效。
 * - P0-2：用 `::after` 给图标/箭头/开关/卡片标题/关闭按钮扩命中框，不改元素自身尺寸；
 *   对密集排列的行内图标只扩垂直方向，对字号 spinner 两个箭头用更小的垂直外扩，
 *   避免相邻按钮互吞。行类控件补 `min-height:40px`，发送按钮补 40×40。
 * - P1：内层滚动容器 `overscroll-behavior:contain`、`touch-action:manipulation` 防御性补齐；
 *   小字（computed font-size <12px）由轻量 DOM 扫描打标后提到 12px，灰字压深到约 4.8:1。
 *
 * 性能补充（见 _tools/SWIPE_PERF_FIX.md）：侧栏展开/收起是 grid-template-columns + width
 * 的布局动画，平板真机每帧要重算整棵 UI 树；仅在 coarse pointer 的 Android 上把该
 * 动画时长 0.3s 缩短到 0.16s（缓动曲线与视觉顺序不变，可用
 * `window.__DSH_DISABLE_TOUCH_ANIM_OPT__` 关闭）。小字扫描在动画期间延后，避免与
 * 上游 React 重渲染争主线程。
 *
 * 边界：不改任何通用弹层选择器（如 `_59QN7a_surface`），不改模型菜单定位，不给
 * workspace / 悬浮窗 / 插件面板单独打补丁。扩框规则用 `:where()` 降到零优先级，
 * 作者样式里已有的 `position:absolute/fixed` 或 `::after` 内容不会被覆盖。
 */
object TouchFeelScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_TOUCH_FEEL__) return;
  window.__DSH_TOUCH_FEEL__ = true;

  var CSS = '@media (pointer:coarse){' +
    // P0-1 通用按下反馈（filter 不改布局；disabled/aria-disabled 不亮）。
    // 注意：务必保持 :active 限定——CDP 实测静止态 computed filter 必须为 none；
    // 若把 brightness 误写成常驻样式，右下角模型按钮等控件会一直偏暗。
    'html[data-platform="android"] :is(button,[role="button"],[role="tab"],[role="menuitem"],[role="switch"],[role="combobox"],summary,a[href]):active:not(:disabled):not([aria-disabled="true"]){filter:brightness(.9)!important;}' +
    // P0-2A 命中区扩框。:where() 零优先级：已定位元素保留原 position，未定位的 static 元素补 relative。
    ':where(html[data-platform="android"]) :where([aria-label="增大字号"],[aria-label="减小字号"],[aria-label*="更多字体"],[class*="iconButton"],[class*="_arrow"],[class*="cardTitle"],[class*="_switch"],[class*="_close"],[class*="_expander"]){position:relative;}' +
    ':where(html[data-platform="android"]) :where([aria-label="增大字号"],[aria-label="减小字号"],[aria-label*="更多字体"],[class*="iconButton"],[class*="_arrow"],[class*="cardTitle"],[class*="_switch"],[class*="_close"],[class*="_expander"])::after{content:"";position:absolute;top:-10px;bottom:-10px;left:-8px;right:-8px;z-index:0;}' +
    // 行内密集 24px 图标：只扩垂直方向，避免左右相邻按钮互吞。
    ':where(html[data-platform="android"]) :where([class*="iconButton"])::after{top:-10px;bottom:-10px;left:-2px;right:-2px;}' +
    // 字号 spinner 两箭头垂直仅相距 14px：各自只扩 ±6px，保证不交叉。
    ':where(html[data-platform="android"]) :where([aria-label="增大字号"],[aria-label="减小字号"])::after{top:-6px;bottom:-6px;left:-8px;right:-8px;}' +
    // P0-2B 行类控件最小高度（不用全局 !important，仅限定这几类）。
    ':where(html[data-platform="android"]) :where([class*="_panelRow"],[class*="_navCell"],[class*="_sessionRow"],[class*="_projectRow"]){min-height:40px;}' +
    // P0-2D 发送按钮补到 40×40（composer 横向空间充足）。
    ':where(html[data-platform="android"]) [aria-label="发送消息"]{min-width:40px;min-height:40px;}' +
    // P1-1 内层滚动链收敛；根层 overscroll-behavior:none 由 MainActivity 注入，这里不碰。
    'html[data-platform="android"] :is([class*="_scrollArea"],[class*="_listArea"],[class*="_options"],[class*="_scrollBody"],[class*="_scroll"],[class*="Scroll"]){overscroll-behavior:contain;-webkit-overflow-scrolling:touch;}' +
    // P1-3 防双击缩放带来的手感抖动；侧栏 swipe 用 touchstart/move，不受影响。
    'html[data-platform="android"] :is(button,[role="button"]){touch-action:manipulation;}' +
    // P1-4 小字下限 + 灰字对比度（标记由下面的 DOM 扫描完成）。
    'html[data-platform="android"] [data-dsh-touch-tiny]{font-size:12px!important;line-height:1.35;}' +
    'html[data-platform="android"] [data-dsh-touch-tiny]:is([class*="description"],[class*="_tag"]){color:#6b7280!important;}' +
    '}';

  // 侧栏轨道动画只缩时长，不改属性/曲线；独立 style 节点便于按需移除做 A/B。
  var ANIM_CSS = '@media (pointer:coarse){' +
    'html[data-platform="android"] [data-animating]{transition-duration:160ms!important;}' +
    'html[data-platform="android"] [data-animating] [data-slot="sidebar"] > *{transition-duration:160ms!important;}' +
    '}';

  var styleInstalled = false;
  var animStyleInstalled = false;
  var tinyMarked = 0;
  var animScansDeferred = 0;
  var incrementalScans = 0;
  var animRescanPending = false;

  function installStyle() {
    if (styleInstalled) return true;
    var host = document.head || document.documentElement;
    if (!host) return false;
    try {
      var s = document.createElement('style');
      s.setAttribute('data-dsh-touch-feel', '');
      s.textContent = CSS;
      host.appendChild(s);
      styleInstalled = true;
    } catch (e) { return false; }
    try {
      if (window.__DSH_DISABLE_TOUCH_ANIM_OPT__ !== true) {
        var a = document.createElement('style');
        a.setAttribute('data-dsh-touch-anim-opt', '');
        a.textContent = ANIM_CSS;
        host.appendChild(a);
        animStyleInstalled = true;
      }
    } catch (e) {}
    return true;
  }
  if (!installStyle()) {
    document.addEventListener('DOMContentLoaded', installStyle, { once: true });
    var tries = 0;
    var t = setInterval(function () {
      if (installStyle() || ++tries > 40) clearInterval(t);
    }, 50);
  }

  // ---- P1-4 轻量 DOM 扫描：只给"自身带文本节点且 computed font-size < 12px"的元素打标 ----
  function markOne(el) {
    if (!el.isConnected || el.hasAttribute('data-dsh-touch-tiny')) return;
    if (el.namespaceURI && el.namespaceURI !== 'http://www.w3.org/1999/xhtml') return;
    var ownText = false;
    var nodes = el.childNodes;
    for (var c = 0; c < nodes.length; c++) {
      if (nodes[c].nodeType === 3 && nodes[c].nodeValue && nodes[c].nodeValue.trim()) { ownText = true; break; }
    }
    if (!ownText) return;
    var cs;
    try { cs = getComputedStyle(el); } catch (e) { return; }
    var fs = parseFloat(cs.fontSize);
    if (!isFinite(fs) || fs >= 12) return;
    // 模型菜单内部不打标，避免改变已验证的菜单位置/行高。放到最后：
    // 只有真正的候选节点才付 closest() 的代价（实测每次全文档扫描省 ~8ms）。
    if (el.closest && el.closest('[role="menu"],[class*="XgL0oq_menu"]')) return;
    el.setAttribute('data-dsh-touch-tiny', '');
    tinyMarked++;
  }

  function scanTiny(root) {
    if (!root || !root.querySelectorAll) return;
    markOne(root);
    var all;
    try { all = root.querySelectorAll('*'); } catch (e) { return; }
    for (var i = 0; i < all.length; i++) markOne(all[i]);
  }

  /**
   * observer 只监听 childList：只需要检查新增节点子树，不再每次全文档扫描。
   * PerfFix 的共享调度器最多保留 64 条记录，超出时退回全量避免漏标。
   */
  function markTiny(records) {
    if (!document.body) return;
    if (!document.documentElement || document.documentElement.getAttribute('data-platform') !== 'android') return;
    // 侧栏展开/收起期间上游 React 正在重排整棵 UI 树；此时扫描会与之争主线程。
    // 延后到 700ms（上游 settle 是 600ms）后补一次，小字下限晚一帧出现不影响可读性。
    if (document.querySelector('[data-animating]')) {
      if (!animRescanPending) {
        animRescanPending = true;
        animScansDeferred++;
        setTimeout(function () { animRescanPending = false; markTiny(); }, 700);
      }
      return;
    }
    if (!Array.isArray(records)) { scanTiny(document.body); return; }
    var roots = [], i, j, added, n;
    for (i = 0; i < records.length; i++) {
      added = records[i] && records[i].addedNodes;
      if (!added) continue;
      for (j = 0; j < added.length; j++) {
        n = added[j];
        if (n && n.nodeType === 1) roots.push(n);
      }
    }
    if (records.length >= 64) roots.push(document.body);
    for (i = 0; i < roots.length; i++) scanTiny(roots[i]);
    incrementalScans++;
  }

  function startScan() {
    markTiny();
    try {
      if (window.__DSH_SHARED_OBSERVER__ && window.__DSH_SHARED_OBSERVER__.observeMutations) {
        window.__DSH_SHARED_OBSERVER__.observeMutations(document, { childList: true, subtree: true }, markTiny);
      } else if (window.MutationObserver) {
        var mo = new MutationObserver(markTiny);
        mo.observe(document, { childList: true, subtree: true });
      }
    } catch (e) {}
  }
  if (document.body) startScan();
  else document.addEventListener('DOMContentLoaded', startScan, { once: true });

  window.__DSH_TOUCH_FEEL_STATE__ = function () {
    return { injected: true, styleInstalled: styleInstalled, animStyleInstalled: animStyleInstalled,
             tinyMarked: tinyMarked, animScansDeferred: animScansDeferred,
             incrementalScans: incrementalScans };
  };
})();
""".trimIndent()
}
