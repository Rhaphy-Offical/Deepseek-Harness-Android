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
 * 所有监听器 passive 捕获阶段，不 preventDefault、不 stopPropagation，
 * 不插 DOM，不改 CSS，因此不影响横向滚动、会话列表、模型菜单、拖拽手柄与插件面板。
 *
 * 真机不生效的根因（CDP 复现，见 _tools/SWIPE_SIDEBAR_FIX.md）：
 * 抽屉模式下上游给侧栏面板本身加了 `role="dialog" data-shortcut-modal="sidebar"`。
 * 旧版 activeModal() 把任何可见的 [role=dialog] 当成"有模态弹窗"，
 * 于是 (1) 抽屉展开后侧栏 dialog 可见 → 收起手势被拒；
 * (2) 视口切换/抽屉动画期间侧栏 dialog 的 visibility 尚未变 hidden → 呼出手势被拒；
 * (3) blockedTarget() 同样因 [role=dialog] 拒绝来自侧栏内部的收起手势。
 * 同时 140ms "补一次 toggle" 的兜底在上游异步刷新时可能把状态切回去（净零效果）。
 *
 * 修复：精确排除侧栏自身面板（只排除 data-shortcut-modal=sidebar / sidebarCol 内的 dialog），
 * 保留 settings / 图片查看器等真正模态的阻挡；改用捕获阶段监听；
 * 移除 140ms 补刀，点击成功即信任；放宽真机可操作性阈值；增加只读诊断信息。
 */
object SwipeSidebarScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_SWIPE_SIDEBAR__) return;
  window.__DSH_SWIPE_SIDEBAR__ = true;

  // CSS px（WebView viewport 单位，已随 density 缩放）。
  // 真机上左边缘系统手势 + 手指起手误差会吃掉窄带，故适度放宽。
  var OPEN_EDGE = 48;      // 左边缘起手势带宽（= 折叠 rail 宽度）
  var CLOSE_EDGE = 36;     // 侧栏右边缘起手势带宽
  var MIN_DX = 48;         // 水平位移阈值
  var MAX_SLOPE = 0.8;     // |dy| <= 0.8 * |dx|
  var MAX_MS = 1200;       // 手势最长时长
  var COOLDOWN_MS = 500;   // 两次 toggle 最小间隔

  // 与 TouchContextMenuScript 共享手势专属区域，避免长按脚本抢边缘手势。
  try { window.__DSH_SIDEBAR_SWIPE_ZONE__ = { openEdge: OPEN_EDGE, closeEdge: CLOSE_EDGE }; } catch (e) {}

  var gesture = null;
  var lastToggleAt = 0;
  var lastFire = null;
  var lastReject = '';
  var log = [];

  function note(reason) {
    lastReject = reason;
    try { log.push(reason); if (log.length > 16) log.shift(); } catch (e) {}
  }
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

  /**
   * 侧栏自身面板：抽屉模式下它是 role=dialog + data-shortcut-modal=sidebar，
   * 但它不是"另一个模态弹窗"，不能挡住侧栏手势。
   * 真正需要阻挡的模态（settings / 图片查看器 / 其它插件 dialog）不在这里。
   */
  function isSidebarPanel(el) {
    if (!el || !el.closest) return false;
    try {
      if (el.closest('[data-shortcut-modal="sidebar"]')) return true;
      if (el.closest('[class*="sidebarCol"],[data-slot="sidebar"]')) return true;
    } catch (e) {}
    return false;
  }
  function blockedTarget(t, allowSidebarPanel) {
    if (!t || !t.closest) return false;
    if (t.closest('input,textarea,select,[contenteditable],[role="textbox"]')) return true;
    if (t.closest('[role="menu"],[role="listbox"],[role="dialog"],[role="alertdialog"],[data-modal],[data-popover],[class*="XgL0oq_menu"]')) {
      // 收起手势从侧栏内部起手时必须放行侧栏自己的 dialog。
      if (!(allowSidebarPanel && isSidebarPanel(t))) return true;
    }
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
      // 不用 [data-modal-autofocus]：抽屉模式下上游会给侧栏折叠按钮加这个属性。
      // 关键：排除侧栏自身 role=dialog，否则抽屉展开后所有手势都被误判为"模态中"。
      var list = document.querySelectorAll('[role="dialog"],[role="alertdialog"],[data-modal-root],[data-dsh-modal]');
      for (var i = 0; i < list.length; i++) {
        if (visible(list[i]) && !isSidebarPanel(list[i])) return true;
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
   * 只在找不到任何可点击的开门器/按钮/遮罩时使用（正常路径不依赖 React 内部）。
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
    if (Date.now() - lastToggleAt < COOLDOWN_MS) { note('cooldown'); return; }
    lastToggleAt = Date.now();
    var btn = document.querySelector('[data-sidebar-toggle]');
    var opener = document.querySelector('[data-sidebar-opener]');
    var mask = document.querySelector('[data-sidebar-mask]');
    var target = null, via = '';
    if (close) {
      if (visible(btn)) { target = btn; via = 'toggle'; }
      else if (visible(mask)) { target = mask; via = 'mask'; }
    } else {
      if (visible(opener)) { target = opener; via = 'opener'; }
      else if (visible(btn)) { target = btn; via = 'toggle'; }
    }
    var clicked = false;
    if (target) {
      try { target.click(); clicked = true; } catch (e) {}
    }
    // 不再做 140ms 补刀：上游若异步刷新，补刀会把状态切回去（用户体感"完全没反应"）。
    // 只有确实没有可点击元素时才走 React action 兜底。
    if (!clicked && !reactToggle()) { note('toggle-no-target'); return; }
    lastFire = { at: lastToggleAt, close: !!close, via: clicked ? via : 'react' };
    note('fired:' + (clicked ? via : 'react'));
  }

  function onStart(e) {
    if (gesture || !e.touches || e.touches.length !== 1) { gesture = null; note('multitouch'); return; }
    var t = e.touches[0];
    var close = false;
    var allowSidebarPanel = false;
    if (collapsed()) {
      // 呼出：只认屏幕左边缘的右滑
      if (t.clientX > OPEN_EDGE) { note('not-open-edge'); return; }
    } else {
      // 收起：侧栏右边缘左滑，或抽屉遮罩上的左滑
      var r = sidebarRect();
      var fromEdge = r && t.clientX >= r.right - CLOSE_EDGE && t.clientX <= r.right + 2 && t.clientY >= r.top && t.clientY <= r.bottom;
      var fromMask = false;
      var mask = document.querySelector('[data-sidebar-mask]');
      if (mask && visible(mask)) {
        var mr = mask.getBoundingClientRect();
        fromMask = t.clientX >= mr.left && t.clientX <= mr.right && t.clientY >= mr.top && t.clientY <= mr.bottom;
      }
      if (!fromEdge && !fromMask) { note('not-close-edge'); return; }
      close = true;
      allowSidebarPanel = true;
    }
    if (blockedTarget(e.target, allowSidebarPanel)) { note('blocked-target'); return; }
    if (activeModal()) { note('modal'); return; }
    if (horizontalScroller(e.target)) { note('h-scroller'); return; }
    gesture = { id: t.identifier, x: t.clientX, y: t.clientY, at: Date.now(), close: close };
    note('start:' + (close ? 'close' : 'open'));
  }

  function onMove(e) {
    // 多指（缩放等）直接作废；passive 监听不 preventDefault。
    if (gesture && (!e.touches || e.touches.length !== 1)) { gesture = null; note('multitouch-move'); }
  }

  function onEnd(e) {
    if (!gesture) return;
    var g = gesture;
    gesture = null;
    if (e.touches && e.touches.length > 0) { note('multi-end'); return; }
    var changed = e.changedTouches || [];
    var t = null;
    for (var i = 0; i < changed.length; i++) {
      if (changed[i].identifier === g.id) { t = changed[i]; break; }
    }
    if (!t) { note('no-touch'); return; }
    var dx = t.clientX - g.x;
    var dy = t.clientY - g.y;
    if (Date.now() - g.at > MAX_MS) { note('too-slow'); return; }
    if (Math.abs(dy) > Math.abs(dx) * MAX_SLOPE) { note('too-sloped'); return; }
    if (g.close ? dx > -MIN_DX : dx < MIN_DX) { note('short-dx'); return; }
    fire(g.close);
  }

  function onCancel() { if (gesture) { gesture = null; note('cancel'); } }

  // 捕获阶段：即使上游在 target/bubble 调 stopPropagation，也能先拿到手势。
  // passive：不 preventDefault、不 stopPropagation，滚动/点击行为完全交给上游。
  try {
    var opts = { passive: true, capture: true };
    document.addEventListener('touchstart', onStart, opts);
    document.addEventListener('touchmove', onMove, opts);
    document.addEventListener('touchend', onEnd, opts);
    document.addEventListener('touchcancel', onCancel, opts);
  } catch (e) {}

  // 只读自检入口：CDP 可查是否注入、阈值、最近一次手势/拒绝原因（不触发手势）。
  window.__DSH_SWIPE_SIDEBAR_STATE__ = function () {
    return {
      injected: true, openEdge: OPEN_EDGE, closeEdge: CLOSE_EDGE,
      minDx: MIN_DX, maxSlope: MAX_SLOPE, maxMs: MAX_MS,
      collapsed: collapsed(), drawer: drawer(), lastToggleAt: lastToggleAt,
      lastFire: lastFire, lastReject: lastReject, log: log.slice()
    };
  };
})();
""".trimIndent()
}
