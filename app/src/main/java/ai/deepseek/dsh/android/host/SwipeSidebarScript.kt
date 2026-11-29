package ai.deepseek.dsh.android.host

/**
 * 主界面边缘滑动呼出 / 收起侧边栏（Android WebView 注入脚本）。
 *
 * 上游 client UI 已经自带完整的侧栏状态机：
 * - 折叠按钮 `[data-sidebar-toggle]`（aria-label 打开/收起侧边栏）
 * - 抽屉模式（viewport < 768）下的遮罩 `[data-sidebar-mask]` 与开门器 `[data-sidebar-opener]`
 * - 帧节点上的 `data-sidebar-collapsed` / `data-sidebar-drawer`
 * 但没有 touch/swipe 手势（AppFrame / SidebarRoot 里均无 touch 监听）。
 *
 * 本脚本不复制状态机、不改上游 bundle：只监听 document 上的 touch，
 * 识别"左边缘右滑"与"侧栏右边缘左滑"，然后触发上游自己的 toggle。
 * 所有监听器 passive，不 preventDefault，不插 DOM，不改 CSS，
 * 因此不影响横向滚动、会话列表、模型菜单、拖拽手柄与插件面板。
 */
object SwipeSidebarScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_SWIPE_SIDEBAR__) return;
  window.__DSH_SWIPE_SIDEBAR__ = true;

  // CSS px（WebView viewport 单位，已随 density 缩放）
  var OPEN_EDGE = 28;      // 左边缘起手势带宽
  var CLOSE_EDGE = 30;     // 侧栏右边缘起手势带宽
  var MIN_DX = 56;         // 水平位移阈值
  var MAX_SLOPE = 0.65;    // |dy| <= 0.65 * |dx|
  var MAX_MS = 900;        // 手势最长时长
  var COOLDOWN_MS = 500;   // 两次 toggle 最小间隔

  var gesture = null;
  var lastToggleAt = 0;

  function collapsed() {
    try { return !!document.querySelector('[data-sidebar-collapsed]'); } catch (e) { return false; }
  }
  function drawer() {
    try { return !!document.querySelector('[data-sidebar-drawer]'); } catch (e) { return false; }
  }
  function visible(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    var cs = getComputedStyle(el);
    return cs.visibility !== 'hidden' && cs.display !== 'none';
  }
  function blockedTarget(t) {
    if (!t || !t.closest) return false;
    if (t.closest('input,textarea,select,[contenteditable],[role="textbox"]')) return true;
    if (t.closest('[role="menu"],[role="listbox"],[role="dialog"],[role="alertdialog"],[data-modal],[data-popover],[class*="XgL0oq_menu"]')) return true;
    // 上游分栏拖拽手柄有自己的 pointer capture + touch-action:none，不能抢。
    if (t.closest('[data-side="sidebar"],[data-side="rightbar"]')) return true;
    return false;
  }
  function horizontalScroller(t) {
    var n = t, depth = 0;
    while (n && n.nodeType === 1 && depth++ < 10) {
      var cs = getComputedStyle(n);
      if (cs.overflowX === 'auto' || cs.overflowX === 'scroll' || cs.overflowX === 'overlay') {
        if (n.scrollWidth > n.clientWidth + 4) return true;
      }
      n = n.parentElement;
    }
    return false;
  }
  function activeModal() {
    try {
      // 不能用 [data-modal-autofocus]：抽屉模式下上游会给侧栏折叠按钮加这个属性。
      var list = document.querySelectorAll('[role="dialog"],[role="alertdialog"],[data-modal-root],[data-dsh-modal]');
      for (var i = 0; i < list.length; i++) {
        if (visible(list[i])) return true;
      }
    } catch (e) {}
    return false;
  }
  function sidebarRect() {
    try {
      var el = document.querySelector('[class*="sidebarCol"]');
      return el ? el.getBoundingClientRect() : null;
    } catch (e) { return null; }
  }

  /**
   * 兜底：从折叠按钮的 React fiber 上找到上游 SidebarRoot 的 toggleSidebar action。
   * 抽屉收起时按钮在 visibility:hidden + inert 的列里、开门器可能尚未渲染，
   * 这条路径仍能直接调用上游状态机（与点击按钮等价）。
   */
  function reactToggle() {
    try {
      var btn = document.querySelector('[data-sidebar-toggle]');
      if (!btn) return false;
      var fk = null;
      var keys = Object.keys(btn);
      for (var i = 0; i < keys.length; i++) {
        if (/^__reactFiber/.test(keys[i])) { fk = keys[i]; break; }
      }
      if (!fk) return false;
      var f = btn[fk];
      for (var depth = 0; f && depth < 20; depth++) {
        var p = f.memoizedProps;
        if (p && typeof p.toggleSidebar === 'function') {
          p.toggleSidebar();
          return true;
        }
        f = f.return;
      }
    } catch (e) {}
    return false;
  }

  function fire(close) {
    if (Date.now() - lastToggleAt < COOLDOWN_MS) return;
    lastToggleAt = Date.now();
    var before = collapsed();
    var btn = document.querySelector('[data-sidebar-toggle]');
    var opener = document.querySelector('[data-sidebar-opener]');
    var mask = document.querySelector('[data-sidebar-mask]');
    var target = null;
    if (close) {
      if (visible(btn)) target = btn;
      else if (visible(mask)) target = mask;
    } else {
      if (visible(opener)) target = opener;
      else if (visible(btn)) target = btn;
    }
    var clicked = false;
    if (target) {
      try { target.click(); clicked = true; } catch (e) {}
    }
    if (!clicked) { reactToggle(); return; }
    // 若按钮处于 inert/hidden 导致上游未响应，补一次 React action；只补一次。
    setTimeout(function () {
      if (collapsed() === before) reactToggle();
    }, 140);
  }

  function onStart(e) {
    if (gesture || !e.touches || e.touches.length !== 1) { gesture = null; return; }
    var t = e.touches[0];
    var close = false;
    if (collapsed()) {
      // 呼出：只认屏幕左边缘的右滑
      if (t.clientX > OPEN_EDGE) return;
    } else {
      // 收起：侧栏右边缘左滑，或抽屉遮罩上的左滑
      var r = sidebarRect();
      var fromEdge = r && t.clientX >= r.right - CLOSE_EDGE && t.clientX <= r.right + 2;
      var fromMask = false;
      var mask = document.querySelector('[data-sidebar-mask]');
      if (mask && visible(mask)) {
        var mr = mask.getBoundingClientRect();
        fromMask = t.clientX >= mr.left && t.clientX <= mr.right && t.clientY >= mr.top && t.clientY <= mr.bottom;
      }
      if (!fromEdge && !fromMask) return;
      close = true;
    }
    if (blockedTarget(e.target)) return;
    if (activeModal()) return;
    if (horizontalScroller(e.target)) return;
    gesture = { id: t.identifier, x: t.clientX, y: t.clientY, at: Date.now(), close: close };
  }

  function onMove(e) {
    // 多指（缩放等）直接作废；passive 监听不 preventDefault。
    if (gesture && (!e.touches || e.touches.length !== 1)) gesture = null;
  }

  function onEnd(e) {
    if (!gesture) return;
    var g = gesture;
    gesture = null;
    if (e.touches && e.touches.length > 0) return;
    var changed = e.changedTouches || [];
    var t = null;
    for (var i = 0; i < changed.length; i++) {
      if (changed[i].identifier === g.id) { t = changed[i]; break; }
    }
    if (!t) return;
    var dx = t.clientX - g.x;
    var dy = t.clientY - g.y;
    if (Date.now() - g.at > MAX_MS) return;
    if (Math.abs(dy) > Math.abs(dx) * MAX_SLOPE) return;
    if (g.close ? dx > -MIN_DX : dx < MIN_DX) return;
    fire(g.close);
  }

  function onCancel() { gesture = null; }

  try {
    document.addEventListener('touchstart', onStart, { passive: true });
    document.addEventListener('touchmove', onMove, { passive: true });
    document.addEventListener('touchend', onEnd, { passive: true });
    document.addEventListener('touchcancel', onCancel, { passive: true });
  } catch (e) {}

  // 只读自检入口：CDP 可查是否注入、阈值与当前折叠态（不触发手势）。
  window.__DSH_SWIPE_SIDEBAR_STATE__ = function () {
    return {
      injected: true, openEdge: OPEN_EDGE, closeEdge: CLOSE_EDGE,
      minDx: MIN_DX, maxSlope: MAX_SLOPE, maxMs: MAX_MS,
      collapsed: collapsed(), drawer: drawer(), lastToggleAt: lastToggleAt
    };
  };
})();
""".trimIndent()
}
