package ai.deepseek.dsh.android.host

/**
 * 主界面边缘滑动呼出 / 收起侧栏（Android WebView 注入脚本）。
 *
 * 上游 client UI 已经自带完整状态机：
 * - 左侧栏折叠按钮 `[data-sidebar-toggle]`（aria-label 打开/收起侧边栏）
 * - 左侧抽屉模式（viewport < 768）下的遮罩 `[data-sidebar-mask]` 与开门器 `[data-sidebar-opener]`
 * - 右侧栏开门器 `[data-sidebar-right-expand]`、收起按钮 `[data-sidebar-right-toggle]`
 * - 帧节点上的 `data-sidebar-collapsed` / `data-sidebar-drawer` / `data-rightbar-collapsed`
 * 但没有 touch/swipe 手势（AppFrame / SidebarRoot / SidebarRight 里均无 touch 监听）。
 *
 * 本脚本不复制状态机、不改上游 bundle：只监听 document 上的 touch，识别四种边缘手势，
 * 然后触发上游自己的 toggle：
 * - 左边缘右滑：展开左侧栏（rail → 280px，或抽屉态呼出）
 * - 左侧栏右边缘左滑 / 抽屉遮罩左滑：收起左侧栏
 * - 右边缘左滑：展开右侧栏（data-rightbar-collapsed → 正常宽度）
 * - 右侧栏左边缘右滑，或右侧栏展开时右边缘左滑：收起右侧栏
 *
 * 所有监听器 passive 捕获阶段，不 preventDefault、不 stopPropagation，
 * 不插 DOM，不改 CSS，因此不影响横向滚动、会话列表、模型菜单、拖拽手柄与插件面板。
 *
 * 性能（见 _tools/SWIPE_PERF_FIX.md）：touchmove 只做 O(1) 坐标记账；
 * touchstart 读取一次的侧栏/右栏几何通过 __DSH_SWIPE_ZONE_GEOMETRY__ 与
 * TouchContextMenuScript 共享，避免重复查询；touchend 判定通过后把上游 toggle
 * 放到下一帧的 setTimeout 执行，先让抬手帧绘制出来，再承担 React 重渲染。
 *
 * 真机不生效的根因（CDP 复现，见 _tools/SWIPE_SIDEBAR_FIX.md）：
 * 抽屉模式下上游给侧栏面板本身加了 `role="dialog" data-shortcut-modal="sidebar"`。
 * 旧版 activeModal() 把任何可见的 [role=dialog] 当成"有模态弹窗"，
 * 于是 (1) 抽屉展开后侧栏 dialog 可见 → 收起手势被拒；
 * (2) 视口切换/抽屉动画期间侧栏 dialog 的 visibility 尚未变 hidden → 呼出手势被拒；
 * (3) blockedTarget() 同样因 [role=dialog] 拒绝来自侧栏内部的收起手势。
 * 同时 140ms "补一次 toggle" 的兜底在上游异步刷新时可能把状态切回去（净零效果）。
 *
 * 平板真机补充根因（见 _tools/SWIPE_SIDEBAR_REALDEVICE.md）：
 * 平板是常驻 grid + 左侧栏 rail 折叠态，右侧栏是 `[data-rightbar-col]`。
 * 旧脚本只认左侧栏，右边缘左滑直接被判 `not-open-edge`；真机 touch 其实已到达 document。
 * 本版显式识别右侧栏边缘并点击上游的 expand/toggle 按钮。
 */
object SwipeSidebarScript {

    val SCRIPT: String = """
(function () {
  if (window.__DSH_SWIPE_SIDEBAR__) return;
  window.__DSH_SWIPE_SIDEBAR__ = true;

  // CSS px（WebView viewport 单位，已随 density 缩放）。
  // 真机上系统手势 + 手指起手误差会吃掉窄带，故适度放宽。
  var OPEN_EDGE = 48;         // 左边缘起手势带宽（= 左侧 rail 宽度）
  var CLOSE_EDGE = 36;        // 左侧栏右边缘起手势带宽
  var RIGHT_OPEN_EDGE = 48;   // 右边缘起手势带宽（呼出右侧栏）
  var RIGHT_CLOSE_EDGE = 36;  // 右侧栏左边缘起手势带宽
  var MIN_DX = 48;            // 水平位移阈值
  var MAX_SLOPE = 0.8;        // |dy| <= 0.8 * |dx|
  var MAX_MS = 1200;          // 手势最长时长
  var COOLDOWN_MS = 500;      // 两次 toggle 最小间隔

  // 与 TouchContextMenuScript 共享手势专属区域，避免长按脚本抢边缘手势。
  try {
    window.__DSH_SIDEBAR_SWIPE_ZONE__ = {
      openEdge: OPEN_EDGE, closeEdge: CLOSE_EDGE,
      rightOpenEdge: RIGHT_OPEN_EDGE, rightCloseEdge: RIGHT_CLOSE_EDGE
    };
  } catch (e) {}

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
  function rightbarCollapsed() {
    try { return !!document.querySelector('[data-rightbar-collapsed]'); } catch (e) { return false; }
  }
  function rightbarRect() {
    try { return document.querySelector('[data-rightbar-col]'); } catch (e) { return null; }
  }
  function visible(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    var cs = getComputedStyle(el);
    return cs.visibility !== 'hidden' && cs.display !== 'none';
  }

  /**
   * 面板自身：抽屉模式下左侧栏是 role=dialog + data-shortcut-modal=sidebar，
   * 右侧栏在窄屏也可能带 dialog 语义。它们不是"另一个模态弹窗"，不能挡住面板手势。
   * settings / 图片查看器 / 其它插件 dialog 仍照常阻挡。
   */
  function isOwnPanel(el) {
    if (!el || !el.closest) return false;
    try {
      if (el.closest('[data-shortcut-modal="sidebar"]')) return true;
      if (el.closest('[data-rightbar-col]')) return true;
      if (el.closest('[class*="sidebarCol"],[data-slot="sidebar"],[class*="rightbarCol"]')) return true;
    } catch (e) {}
    return false;
  }
  function blockedTarget(t, allowPanel) {
    if (!t || !t.closest) return false;
    if (t.closest('input,textarea,select,[contenteditable],[role="textbox"]')) return true;
    if (t.closest('[role="menu"],[role="listbox"],[role="dialog"],[role="alertdialog"],[data-modal],[data-popover],[class*="XgL0oq_menu"]')) {
      // 从面板内部起手的收起手势必须放行面板自己的 dialog。
      if (!(allowPanel && isOwnPanel(t))) return true;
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
      var list = document.querySelectorAll('[role="dialog"],[role="alertdialog"],[data-modal-root],[data-dsh-modal]');
      for (var i = 0; i < list.length; i++) {
        if (visible(list[i]) && !isOwnPanel(list[i])) return true;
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
   * 兜底：从左侧折叠按钮的 React fiber 上找到上游 SidebarRoot 的 toggleSidebar action。
   * 只在左侧栏找不到任何可点击的开门器/按钮/遮罩时使用（正常路径不依赖 React 内部）。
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

  /**
   * 右侧栏直接点上游按钮：展开用 [data-sidebar-right-expand]，收起用 [data-sidebar-right-toggle]。
   * 这里不再检查冷却：冷却槽位在 onEnd 安排 fire 时就已占用。
   */
  function fireRight(close) {
    var expand = document.querySelector('[data-sidebar-right-expand]');
    var collapse = document.querySelector('[data-sidebar-right-toggle]');
    var target = close ? collapse : expand;
    var via = close ? 'collapse' : 'expand';
    var clicked = false;
    if (target) {
      try { target.click(); clicked = true; } catch (e) {}
    }
    if (!clicked) { note('right-no-target'); return; }
    lastFire = { at: lastToggleAt, close: !!close, via: via, side: 'rightbar' };
    note('fired:right:' + via);
  }

  function applyFire(close, kind) {
    if (kind === 'right') { fireRight(close); return; }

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
    if (!clicked && !reactToggle()) { note('toggle-no-target'); return; }
    lastFire = { at: lastToggleAt, close: !!close, via: clicked ? via : 'react', side: 'sidebar' };
    note('fired:' + (clicked ? via : 'react'));
  }

  /**
   * 冷却槽位同步占用，真正的 toggle 让出一帧：CDP 实测同步 fire 时 touchend
   * 监听器单次耗时可达 400ms（上游 React 重渲染），抬手后整帧卡住。
   * rAF -> setTimeout 保证先绘制抬手帧，再做布局重排；手势判定语义不变。
   */
  function fire(close, kind) {
    if (Date.now() - lastToggleAt < COOLDOWN_MS) { note('cooldown'); return; }
    lastToggleAt = Date.now();
    var done = false;
    var run = function () {
      if (done) return;
      done = true;
      applyFire(close, kind);
    };
    if (typeof requestAnimationFrame === 'function') {
      try {
        requestAnimationFrame(function () { setTimeout(run, 0); });
        // rAF 被节流时（页面不可见等）兜底，避免手势丢失。
        setTimeout(run, 120);
        return;
      } catch (e) {}
    }
    setTimeout(run, 0);
  }

  function onStart(e) {
    if (gesture || !e.touches || e.touches.length !== 1) { gesture = null; note('multitouch'); return; }
    var t = e.touches[0];
    var x = t.clientX, y = t.clientY;
    var kind = '', close = false, dir = 0, allowPanel = false;

    // 几何只读一次，随后与 TouchContextMenuScript 共享；后者按 document 注册顺序后执行。
    var col = rightbarRect();
    var rcollapsed = rightbarCollapsed();
    var cr = col ? col.getBoundingClientRect() : null;
    var isCollapsed = collapsed();
    var r = isCollapsed ? null : sidebarRect();
    var mask = document.querySelector('[data-sidebar-mask]');
    var maskVisible = !!(mask && visible(mask));
    var mr = maskVisible ? mask.getBoundingClientRect() : null;
    try {
      window.__DSH_SWIPE_ZONE_GEOMETRY__ = {
        at: Date.now(), hasRightCol: !!col, collapsed: isCollapsed,
        sidebar: r ? { left: r.left, right: r.right, top: r.top, bottom: r.bottom } : null,
        rightbar: cr && cr.width > 0 ? { left: cr.left, top: cr.top, bottom: cr.bottom } : null,
        mask: mr ? { left: mr.left, right: mr.right, top: mr.top, bottom: mr.bottom } : null
      };
    } catch (e) {}

    var fromRightEdge = !!col && x >= innerWidth - RIGHT_OPEN_EDGE && x <= innerWidth + 2;
    var fromRightbarLeft = !!cr && cr.width > 0 && x >= cr.left - 2 && x <= cr.left + RIGHT_CLOSE_EDGE && y >= cr.top && y <= cr.bottom;
    if (fromRightEdge || fromRightbarLeft) {
      // 右边缘左滑：收起态 → 呼出，展开态 → 收起（同一个手势作 toggle）；
      // 右侧栏左边缘右滑也收起，避免必须把手挪到屏幕最右。
      kind = 'right';
      close = !rcollapsed;
      // 右边缘起手一定向左；右侧栏左边缘起手一定向右。
      dir = fromRightEdge ? -1 : 1;
      allowPanel = true;
    } else if (isCollapsed) {
      // 左侧栏呼出：只认屏幕左边缘的右滑
      if (x > OPEN_EDGE) { note('not-open-edge'); return; }
      kind = 'left';
      close = false;
      dir = 1;
    } else {
      // 左侧栏收起：左侧栏右边缘左滑，或抽屉遮罩上的左滑
      var fromEdge = r && x >= r.right - CLOSE_EDGE && x <= r.right + 2 && y >= r.top && y <= r.bottom;
      var fromMask = !!mr && x >= mr.left && x <= mr.right && y >= mr.top && y <= mr.bottom;
      if (!fromEdge && !fromMask) { note('not-close-edge'); return; }
      kind = 'left';
      close = true;
      dir = -1;
      allowPanel = true;
    }

    if (blockedTarget(e.target, allowPanel)) { note('blocked-target'); return; }
    if (activeModal()) { note('modal'); return; }
    if (horizontalScroller(e.target)) { note('h-scroller'); return; }
    gesture = { id: t.identifier, x: x, y: y, at: Date.now(), close: close, kind: kind, dir: dir };
    note('start:' + kind + ':' + (close ? 'close' : 'open'));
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
    if (g.dir * dx < MIN_DX) { note('short-dx'); return; }
    fire(g.close, g.kind);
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
      injected: true,
      openEdge: OPEN_EDGE, closeEdge: CLOSE_EDGE,
      rightOpenEdge: RIGHT_OPEN_EDGE, rightCloseEdge: RIGHT_CLOSE_EDGE,
      minDx: MIN_DX, maxSlope: MAX_SLOPE, maxMs: MAX_MS,
      collapsed: collapsed(), drawer: drawer(), rightbarCollapsed: rightbarCollapsed(),
      lastToggleAt: lastToggleAt, lastFire: lastFire, lastReject: lastReject, log: log.slice()
    };
  };
})();
""".trimIndent()
}
