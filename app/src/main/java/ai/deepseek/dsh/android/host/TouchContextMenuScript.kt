package ai.deepseek.dsh.android.host

/**
 * 触摸长按 → 合成 `contextmenu` 手势桥（Android WebView 注入脚本）。
 *
 * 上游把 `contextmenu` 当作"对象操作菜单"的规范入口（`ui-context-menu/.../trigger.ts`：
 * `getTriggerProps` 只挂 `onContextMenu` + `onKeyDown`），但 Android WebView 的触摸
 * 长按不会为普通元素合成 DOM `contextmenu`。于是文件树行、面包屑、右侧栏 tab、
 * Markdown 纯文本链接等"只有右键、没有省略号按钮"的目标在触摸下完全不可达。
 *
 * 本脚本只做一件事：在 document 上用 passive touch 监听识别 500ms 长按，若命中元素
 * （或近邻祖先）带有 React `onContextMenu` prop，或属于已知的可菜单语义元素，就把
 * 该元素的 `contextmenu` 事件派发出来（保留真实坐标），并用一次性捕获阶段 click
 * 监听吞掉随后由抬手产生的 click，避免"弹菜单的同时把文件打开"。
 *
 * 判定完全基于元素特征（React props / 语义属性），不按插件类名 hack；带
 * `[data-context-menu-trigger]` 的省略号按钮本身直接跳过（已有 click 兜底，避免双开）。
 * 输入框、可编辑区、文本交互源（有 selection 路径）一律跳过，保留原生选词/复制。
 *
 * 与 [SwipeSidebarScript] 共存：
 * - 两者都是 document 上的 passive 监听，都不 preventDefault。
 * - 折叠态屏幕左边缘、展开态左侧栏右边缘与抽屉遮罩范围归左侧栏手势；
 *   屏幕右边缘、展开态右侧栏左边缘归右侧栏手势；本脚本都不接。
 *   阈值从 __DSH_SIDEBAR_SWIPE_ZONE__ 读取（SwipeSidebarScript 先注入），避免硬编码漂移。
 * - 多指（缩放等）任一方都作废。
 * - SwipeSidebarScript 先注册，touchstart 时把侧栏/右栏几何写到
 *   `__DSH_SWIPE_ZONE_GEOMETRY__`；本脚本同帧直接复用，避免重复 querySelector/gBCR。
 */
object TouchContextMenuScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_TOUCH_CONTEXT_MENU__) return;
  window.__DSH_TOUCH_CONTEXT_MENU__ = true;

  // ---- 可调阈值（CSS px / ms）----
  var LONG_PRESS_MS = 500;      // 长按判定时长
  var MOVE_TOL = 10;            // 位移超过该值视为滚动/拖动，取消
  var CLICK_SUPPRESS_MS = 800;  // click 抑制兜底上限（正常抬手后 350ms 解除）
  var MAX_DEPTH = 12;           // 向上查找菜单目标的最大层级

  var gesture = null;
  var suppressHandler = null;
  var suppressTimer = 0;
  var lastLongPressAt = 0;

  function visible(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    var cs = getComputedStyle(el);
    return cs.visibility !== 'hidden' && cs.display !== 'none';
  }

  // 菜单/弹层/拖拽手柄内部不插手，避免干扰模型菜单、设置面板、悬浮窗。
  function inOverlay(t) {
    if (!t || !t.closest) return false;
    return !!t.closest('[role="menu"],[role="listbox"],[role="dialog"],[role="alertdialog"],' +
      '[data-modal],[data-popover],[class*="XgL0oq_menu"],[data-side="sidebar"],[data-side="rightbar"]');
  }

  // 侧栏手势专属区域：阈值取 SwipeSidebarScript 暴露的共享值，避免两边漂移。
  // 左边缘起步归左侧栏；展开态左侧栏右边缘与抽屉遮罩也归左侧栏。
  // 右边缘起步与展开态右侧栏左边缘归右侧栏。
  var _zone = window.__DSH_SIDEBAR_SWIPE_ZONE__ || {};
  var SWIPE_OPEN_EDGE = _zone.openEdge || 48;
  var SWIPE_CLOSE_EDGE = _zone.closeEdge || 36;
  var SWIPE_RIGHT_OPEN_EDGE = _zone.rightOpenEdge || 48;
  var SWIPE_RIGHT_CLOSE_EDGE = _zone.rightCloseEdge || 36;
  function sidebarOwns(x, y) {
    try {
      // SwipeSidebarScript 的 document 捕获监听先注册，同一次 touchstart 里几何已就绪。
      var geo = window.__DSH_SWIPE_ZONE_GEOMETRY__;
      if (geo && Date.now() - geo.at < 100) {
        if (geo.hasRightCol && x >= innerWidth - SWIPE_RIGHT_OPEN_EDGE && x <= innerWidth + 2) return true;
        if (geo.rightbar && x >= geo.rightbar.left - 2 && x <= geo.rightbar.left + SWIPE_RIGHT_CLOSE_EDGE && y >= geo.rightbar.top && y <= geo.rightbar.bottom) return true;
        if (geo.collapsed) return x <= SWIPE_OPEN_EDGE;
        if (geo.sidebar && x >= geo.sidebar.right - SWIPE_CLOSE_EDGE && x <= geo.sidebar.right + 2) return true;
        if (geo.mask && x >= geo.mask.left && x <= geo.mask.right && y >= geo.mask.top && y <= geo.mask.bottom) return true;
        return false;
      }
      // 独立注入（没有 swipe 脚本）时的等价回退路径。
      var rightCol = document.querySelector('[data-rightbar-col]');
      if (rightCol) {
        var rr = rightCol.getBoundingClientRect();
        if (x >= innerWidth - SWIPE_RIGHT_OPEN_EDGE && x <= innerWidth + 2) return true;
        if (rr.width > 0 && x >= rr.left - 2 && x <= rr.left + SWIPE_RIGHT_CLOSE_EDGE && y >= rr.top && y <= rr.bottom) return true;
      }
      if (document.querySelector('[data-sidebar-collapsed]')) return x <= SWIPE_OPEN_EDGE;
      var col = document.querySelector('[class*="sidebarCol"]');
      if (col) {
        var r = col.getBoundingClientRect();
        if (r.width > 0 && x >= r.right - SWIPE_CLOSE_EDGE && x <= r.right + 2) return true;
      }
      var mask = document.querySelector('[data-sidebar-mask]');
      if (mask && visible(mask)) {
        var m = mask.getBoundingClientRect();
        if (x >= m.left && x <= m.right && y >= m.top && y <= m.bottom) return true;
      }
    } catch (e) {}
    return false;
  }

  // React 18 把宿主组件 props 挂在 DOM 节点的 __reactProps$ 键上；
  // 找不到时退回 fiber 的 memoizedProps（React 根委托下拿不到原生 listener，只能读 props）。
  function reactProps(el) {
    var keys;
    try { keys = Object.keys(el); } catch (e) { return null; }
    var i, k, p;
    for (i = 0; i < keys.length; i++) {
      k = keys[i];
      if (k.indexOf('__reactProps') === 0) {
        p = el[k];
        if (p && typeof p === 'object') return p;
      }
    }
    for (i = 0; i < keys.length; i++) {
      k = keys[i];
      if (k.indexOf('__reactFiber') !== 0) continue;
      var f = el[k];
      for (var d = 0; f && d < 8; d++) {
        if (f.memoizedProps && typeof f.memoizedProps.onContextMenu === 'function') return f.memoizedProps;
        f = f.return;
      }
    }
    return null;
  }

  /**
   * 从触摸目标向上找最近的菜单目标。命中省略号按钮（或其子孙）直接放弃整条链，
   * 因为那是走 click 的 external trigger，长按再合成 contextmenu 会双开菜单。
   */
  function menuTarget(start) {
    var n = start;
    for (var depth = 0; n && n.nodeType === 1 && depth < MAX_DEPTH; depth++, n = n.parentElement) {
      if (inOverlay(n)) return null;
      if (n.hasAttribute && n.hasAttribute('data-context-menu-trigger')) return null;
      var props = reactProps(n);
      if (props && typeof props.onContextMenu === 'function') return n;
      // 语义/已知 data 属性兜底：cover 还没有 React props 可读的懒加载子树。
      if (n.matches && n.matches('[data-row-key],[data-files-entry],[role="treeitem"],a[href]')) return n;
    }
    return null;
  }

  function cancelGesture() {
    if (gesture && gesture.timer) clearTimeout(gesture.timer);
    gesture = null;
  }

  function disarmClick() {
    if (suppressTimer) { clearTimeout(suppressTimer); suppressTimer = 0; }
    if (suppressHandler) {
      try { document.removeEventListener('click', suppressHandler, true); } catch (e) {}
      suppressHandler = null;
    }
  }

  function armClick() {
    disarmClick();
    suppressHandler = function (ev) {
      try {
        ev.preventDefault();
        ev.stopPropagation();
        if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
      } catch (e) {}
      disarmClick();
    };
    document.addEventListener('click', suppressHandler, true);
    suppressTimer = setTimeout(disarmClick, CLICK_SUPPRESS_MS);
  }

  function fireContextMenu(el, x, y) {
    try {
      var ev = new MouseEvent('contextmenu', {
        bubbles: true, cancelable: true, composed: true, view: window,
        button: 2, buttons: 2, clientX: x, clientY: y, screenX: x, screenY: y
      });
      window.__DSH_TOUCH_GESTURE_LONGPRESS__ = true;
      lastLongPressAt = Date.now();
      try { el.dispatchEvent(ev); } finally {
        setTimeout(function () { window.__DSH_TOUCH_GESTURE_LONGPRESS__ = false; }, 60);
      }
      // 轻量触感反馈；不支持则静默跳过。
      try { if (navigator.vibrate) navigator.vibrate(10); } catch (e) {}
    } catch (e) {}
  }

  function onStart(e) {
    // 只在 Android 宿主页生效；其余页面（如 OAuth 新窗口）保持浏览器原生行为。
    if (!document.documentElement || document.documentElement.getAttribute('data-platform') !== 'android') return;
    if (!e.touches || e.touches.length !== 1) { cancelGesture(); return; }
    if (gesture) { cancelGesture(); return; }
    disarmClick(); // 新手势先解除上一次的 click 抑制
    var t = e.touches[0];
    var target = e.target;
    if (!t || !target) return;
    if (inOverlay(target)) return;
    if (sidebarOwns(t.clientX, t.clientY)) return;
    // 文本输入/选词区域交给原生：这些上游有 selectionchange 路径。
    if (target.closest && target.closest('input,textarea,select,[contenteditable],[role="textbox"],[data-text-interaction-source]')) return;
    var candidate = menuTarget(target);
    if (!candidate) return;

    var g = {
      id: t.identifier, x: t.clientX, y: t.clientY, at: Date.now(),
      el: candidate, fired: false, timer: 0
    };
    gesture = g;
    g.timer = setTimeout(function () {
      if (gesture !== g || g.fired) return;
      // 用户已经在选词：让系统文本菜单接管。
      var sel = window.getSelection && window.getSelection();
      if (sel && !sel.isCollapsed && sel.rangeCount) { cancelGesture(); return; }
      g.fired = true;
      armClick();               // 先挂 click 抑制，再派发 contextmenu
      fireContextMenu(g.el, g.x, g.y);
    }, LONG_PRESS_MS);
  }

  function onMove(e) {
    if (!gesture) return;
    if (!e.touches || e.touches.length !== 1) { cancelGesture(); return; }
    var g = gesture, t = null;
    for (var i = 0; i < e.touches.length; i++) {
      if (e.touches[i].identifier === g.id) { t = e.touches[i]; break; }
    }
    if (!t) { cancelGesture(); return; }
    if (Math.abs(t.clientX - g.x) > MOVE_TOL || Math.abs(t.clientY - g.y) > MOVE_TOL) cancelGesture();
  }

  function onEnd(e) {
    if (!gesture) return;
    var g = gesture;
    var fired = g.fired;
    cancelGesture();
    if (fired && (!e.touches || e.touches.length === 0)) {
      // 抬手后 click 会紧接着派发；给它一个短窗口，之后解除抑制，
      // 避免吞掉用户下一步点击菜单项。
      setTimeout(disarmClick, 350);
    }
  }

  function onCancel() { cancelGesture(); disarmClick(); }

  try {
    document.addEventListener('touchstart', onStart, { passive: true });
    document.addEventListener('touchmove', onMove, { passive: true });
    document.addEventListener('touchend', onEnd, { passive: true });
    document.addEventListener('touchcancel', onCancel, { passive: true });
  } catch (e) {}

  // 只读自检入口：CDP 可确认注入、阈值与最近一次长按时间（不触发手势）。
  window.__DSH_TOUCH_CONTEXT_MENU_STATE__ = function () {
    return {
      injected: true, longPressMs: LONG_PRESS_MS, moveTol: MOVE_TOL,
      clickSuppressMs: CLICK_SUPPRESS_MS, lastLongPressAt: lastLongPressAt,
      swipeZone: {
        openEdge: SWIPE_OPEN_EDGE, closeEdge: SWIPE_CLOSE_EDGE,
        rightOpenEdge: SWIPE_RIGHT_OPEN_EDGE, rightCloseEdge: SWIPE_RIGHT_CLOSE_EDGE
      },
      gestureActive: !!gesture, clickSuppressed: !!suppressHandler
    };
  };
})();
""".trimIndent()
}
