package ai.deepseek.dsh.android.host

/**
 * Android preview UI 首帧同步定位修正（纯 JS 注入，零新依赖）。
 *
 * 根因：DSH 的 `PermissionSelect` / `AccountMenu` 等组件用 `<Menu side="top" portal>`，
 * portaled 列表完全依赖 CSS anchor positioning（`position-anchor` / `anchor()` /
 * `position-try-fallbacks`）。Android WebView 上垂直方向的 `anchor()` 不生效，
 * `.portal[data-anchor-side='top']` 的 `top: max(12px, --dsh-frame-overlay-top)`
 * 把菜单钉在视口顶部（rect y≈68），而触发按钮在 y≈618；随后旧版脚本用 rAF+debounce
 * 事后纠正，用户看到「先出现在上方、再瞬移到按钮旁」。
 *
 * 本版改为首帧前同步定位，并把 observer 分成两层：
 * 1. `document` 捕获阶段 click 监听识别触发按钮（aria-label/title 模式、aria-haspopup、
 *    已知菜单文案），立即用 `getBoundingClientRect()` + `window.visualViewport` 记录
 *    锚点 rect、视口原点与期望位置快照。
 * 2. **快路径**：一个很窄的同步 `MutationObserver`，观察根节点的 `childList + subtree`
 *    （portaled menu 都挂到 body），不观察任何 attributes；微任务回调在绘制前直接写
 *    `position:fixed; left/top` 并关掉 `position-try-fallbacks`，无 rAF / 无 debounce。
 *    不写 DOM 探针，避免 observer 自触发与额外重排。
 * 3. **兜底层**：视口外/远离锚点、`role` 变更、非 body 子树菜单、视觉视口 resize/scroll
 *    等低频场景，优先复用 `window.__DSH_SHARED_OBSERVER__`（PerfFix 的 rAF+debounce
 *    单一调度器），不存在时退回自建的窄 observer；兜底不参与首帧路径。
 * 4. fixed 原点由 `visualViewport` 偏移 + `documentElement` rect + scroll 直接算出，
 *    不再插入/移除探针节点，因此不会自触发 MutationObserver。
 *
 * 根节点未就绪时延后到 DOMContentLoaded + 短轮询；`__DSH_UI_FIX_INSTALLED__` 只在注册成功后写入。
 * 接入：由 `InjectedScripts.ALL` 在 PerfFix 之后拼接注入，不单独 evaluateJavascript。
 */
object UiLayoutFix {

    const val SCRIPT = """
(function(){
  // 安装成功前不写 INSTALLED：observe(null) 或共享 observer 缺失时必须允许重试。
  // STARTING 只阻止重复排队，不代表已注册成功。
  if (window.__DSH_UI_FIX_INSTALLED__ || window.__DSH_UI_FIX_STARTING__) return;
  window.__DSH_UI_FIX_STARTING__ = true;

  var doc = document;
  var MENU_SEL = '[role="menu"],[role="listbox"]';
  var TRIGGER_SEL = 'button,[role="button"],[role="menuitem"],summary,a,[aria-haspopup]';
  var ANCHOR_TTL = 2500;

  var handledMenus = new Set();
  var anchors = new WeakMap();
  var pending = null;
  var lastTrigger = null, lastTriggerAt = 0;
  var currentMenu = null;

  // 按模式识别触发器，不绑定单一按钮文案：aria-label/title、aria-haspopup 与菜单文案。
  var LABEL_PATTERNS = [
    '访问模式', '权限', '账号', '账户', '更多', '操作', '模型', '选择', '登录', '设置', '菜单',
    'account', 'permission', 'access', 'model', 'more', 'menu', 'select', 'login', 'sign'
  ];
  var TEXT_WORDS = [
    '工作区内修改', '仅可查看', '完全权限', '自动审查', '请选择模型', '选择模型',
    '账号菜单', '更多操作', '更多', '登录', '设置', '模型'
  ];

  function now(){ return Date.now(); }
  function isEl(n){ return !!n && n.nodeType === 1; }
  function clamp(v, lo, hi){ return Math.max(lo, Math.min(v, hi)); }
  function bounds(el){
    if (!el || !el.getBoundingClientRect) return null;
    try { return el.getBoundingClientRect(); } catch (e) { return null; }
  }

  // 不写 DOM 的 fixed 原点计算：fixed(0,0) 在 rect 空间中的位置由视觉视口偏移
  // 加根元素滚动补偿得到。真机实测与临时探针结果一致（offset 0/0、root rect 0/0）。
  function origin(){
    var vv = window.visualViewport;
    var de = bounds(doc.documentElement);
    var sx = window.scrollX || window.pageXOffset || 0;
    var sy = window.scrollY || window.pageYOffset || 0;
    return {
      x: (vv ? (vv.offsetLeft || 0) : 0) + (de ? (de.left + sx) : 0),
      y: (vv ? (vv.offsetTop || 0) : 0) + (de ? (de.top + sy) : 0)
    };
  }

  function metrics(){
    var vv = window.visualViewport;
    var scale = (vv && vv.scale > 0) ? vv.scale : 1;
    var offL = vv ? (vv.offsetLeft || 0) : 0;
    var offT = vv ? (vv.offsetTop || 0) : 0;
    var o = origin();
    var cw = window.innerWidth || doc.documentElement.clientWidth;
    var ch = window.innerHeight || doc.documentElement.clientHeight;
    return {
      scale: scale, offL: offL, offT: offT,
      ox: o.x, oy: o.y,
      w: Math.max(200, Math.min(cw, vv && vv.width ? vv.width / scale : cw)),
      h: Math.max(200, Math.min(ch, vv && vv.height ? vv.height / scale : ch))
    };
  }

  function hasPattern(text){
    if (!text) return false;
    for (var i = 0; i < LABEL_PATTERNS.length; i++) {
      if (text.indexOf(LABEL_PATTERNS[i]) >= 0) return true;
    }
    return false;
  }

  function isKnownTrigger(el){
    if (!isEl(el)) return false;
    var hp = el.getAttribute && el.getAttribute('aria-haspopup');
    if (hp && hp !== 'false') return true;
    var al = (el.getAttribute('aria-label') || '') + ' ' + (el.title || '');
    if ((el.getAttribute('aria-label') || '').indexOf('访问模式') === 0) return true;
    if (hasPattern(al)) return true;
    if (el.closest && el.closest('[aria-label^="访问模式"]')) return true;
    var text = (el.textContent || '').trim();
    if (text.length <= 40) {
      for (var j = 0; j < TEXT_WORDS.length; j++) {
        if (text === TEXT_WORDS[j]) return true;
      }
    }
    return false;
  }

  // 捕获阶段立即记录锚点坐标与期望位置（菜单尚未插入，此时 rect 是最可信的）。
  function recordAnchor(el){
    var r = bounds(el);
    if (!r) return;
    var m = metrics();
    var pad = 12, gap = 6;
    pending = {
      el: el,
      rect: { left: r.left, top: r.top, right: r.right, bottom: r.bottom,
              width: r.width, height: r.height },
      m: m,
      expected: {
        left: clamp(r.left, pad, Math.max(pad, m.w - Math.min(r.width, 240) - pad)),
        below: r.bottom + gap,
        above: r.top - gap,
        right: r.right + gap
      },
      at: now()
    };
    lastTrigger = el; lastTriggerAt = now();
  }

  function freshPending(){
    if (!pending || now() - pending.at > ANCHOR_TTL) return null;
    return pending;
  }

  function pickAnchor(menu){
    var p = freshPending();
    if (p && p.el && p.el.isConnected) return p.el;
    var active = doc.activeElement;
    // 子菜单：锚点是菜单里当前获得焦点的 menuitem 行。
    if (isEl(active) && active !== doc.body && active.getAttribute
        && active.getAttribute('role') === 'menuitem'
        && active.closest && active.closest('[role="menu"],[role="listbox"]')) return active;
    if (lastTrigger && now() - lastTriggerAt < 3000 && lastTrigger.isConnected) return lastTrigger;
    if (isEl(active) && active !== doc.body && bounds(active)) return active;
    var dialog = menu.closest ? menu.closest('[role="dialog"]') : null;
    if (dialog) {
      var button = dialog.querySelector('button');
      if (button) return button;
    }
    return null;
  }

  // 设置对话框内的菜单/详情展开是原生行为（如内置插件卡片的下拉说明），
  // 不是 portaled anchor menu；干预会导致「标识：」一闪后立刻弹回。
  function inDialog(el){
    return !!(el && el.closest && el.closest('[role="dialog"]'));
  }

  function isOffscreen(menu){
    var r = bounds(menu);
    if (!r) return false;
    var m = metrics();
    return r.bottom <= 0 || r.top >= m.h || r.right <= 0 || r.left >= m.w || r.top < 0;
  }

  // / 与 @ 面板常以已有节点切换可见性的方式出现（不产生 childList 变更），
  // 因此还需要按矩形判断是否溢出视口，供低频扫描兜底。
  function isOverflow(menu){
    var r = bounds(menu);
    if (!r) return false;
    var m = metrics();
    return r.bottom > m.h + 4 || r.right > m.w + 4 || r.left < -4 || r.top < -4;
  }

  // Android 适配：/ 指令面板与 @ 提及面板属于输入框的下拉层。
  // 移动端输入框在屏幕底部且输入法会抬起视觉视口，必须贴着输入框上沿展开，
  // 而不是按桌面 anchor() 规则往下方溢出。
  function isComposerAnchor(el){
    if (!isEl(el) || !el.getAttribute) return false;
    if (el.getAttribute('role') === 'textbox') return true;
    if (el.tagName === 'TEXTAREA' || el.isContentEditable) return true;
    return false;
  }
  function composerAnchor(){
    var active = doc.activeElement;
    if (isComposerAnchor(active)) return active;
    var editors = doc.querySelectorAll('[role="textbox"],textarea,[contenteditable="true"]');
    return editors.length ? editors[editors.length - 1] : null;
  }
  function dismissAutoComposer(){
    try {
      doc.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
    } catch (e) {}
  }
  function placeComposer(menu){
    var surface = menu.parentElement;
    var card = surface && surface.closest ? surface.closest('[class*="card"]') : null;
    var ar = bounds(card || composerAnchor());
    if (!ar || !bounds(menu)) return false;
    // 面板外层 surface 锚在输入框卡片的 overlayAnchor 上，必须修外层而不是内层：
    // 内层 listbox 在 WebView 里 position:fixed 并不相对视口，会被钉到左上角。
    if (surface && (String(surface.className || '').indexOf('menu') >= 0)) {
      ['position', 'left', 'right', 'top', 'bottom', 'width', 'max-width', 'max-height', 'overflow-y', 'position-try-fallbacks']
        .forEach(function(p){ menu.style.removeProperty(p); });
      menu.style.setProperty('width', '100%');
      menu.style.setProperty('max-height', '100%');
      menu.style.setProperty('overflow-y', 'auto');
      var gap = 8, pad = 10;
      surface.style.setProperty('position', 'absolute');
      surface.style.setProperty('top', 'auto');
      surface.style.setProperty('bottom', gap + 'px');
      surface.style.setProperty('left', '0');
      surface.style.setProperty('right', '0');
      surface.style.setProperty('max-height', Math.max(120, ar.top - pad - gap) + 'px');
      surface.style.setProperty('position-try-fallbacks', 'none');
      surface.setAttribute('data-dsh-uifix', 'composer');
    } else {
      var m = metrics(), width = Math.max(200, m.w - 20);
      menu.style.setProperty('position', 'fixed');
      menu.style.setProperty('left', Math.round(10 - m.ox) + 'px');
      menu.style.setProperty('right', 'auto');
      menu.style.setProperty('top', 'auto');
      menu.style.setProperty('bottom', Math.round(m.h - (ar.top - 8) - m.oy) + 'px');
      menu.style.setProperty('width', width + 'px');
      menu.style.setProperty('max-width', width + 'px');
      menu.style.setProperty('max-height', Math.max(120, ar.top - 18) + 'px');
      menu.style.setProperty('overflow-y', 'auto');
      menu.style.setProperty('position-try-fallbacks', 'none');
    }
    menu.setAttribute('data-dsh-uifix', 'composer');
    handledMenus.add(menu);
    currentMenu = menu;
    return true;
  }
  function isComposerPopup(menu){
    if (!isEl(menu) || menu.getAttribute('role') !== 'listbox') return false;
    return !!composerAnchor();
  }
  function handleComposerMenu(menu){
    var surface = menu.parentElement;
    if (window.__DSHA_MENU_BY_BUTTON__ === true) {
      window.__DSHA_MENU_BY_BUTTON__ = false;
      placeComposer(menu);
      return;
    }
    if (surface && surface.getAttribute('data-dsh-uifix') === 'composer') {
      placeComposer(menu);
      return;
    }
    dismissAutoComposer();
  }

  function needsFix(menu, anchor){
    if (isOffscreen(menu)) return true;
    if (!anchor) return false;
    var r = bounds(menu), a = bounds(anchor);
    if (!r || !a) return false;
    var limit = Math.max(160, metrics().h * 0.35);
    if (Math.abs(r.top - a.top) > limit) return true;
    if (r.top > a.bottom + 240) return true;
    return false;
  }

  // 同步定位：调用方处于 click 后的 MutationObserver 微任务中，浏览器尚未绘制。
  function place(menu, anchor){
    var m = metrics();
    var r = bounds(menu);
    if (!r) return;
    var pad = 12, gap = 6;
    var maxW = Math.max(160, m.w - 2 * pad);
    if (r.width > maxW) {
      menu.style.setProperty('max-width', maxW + 'px');
      r = bounds(menu);
      if (!r) return;
    }
    var a = anchor && anchor.isConnected ? bounds(anchor) : null;
    var snapshot = a ? null : freshPending();
    var ar = a || (snapshot ? snapshot.rect : null);
    var side = menu.getAttribute && menu.getAttribute('data-anchor-side');
    var align = menu.getAttribute && menu.getAttribute('data-anchor-align');

    var left;
    if (ar) {
      left = (align === 'end') ? (ar.right - r.width) : ar.left;
      if (side === 'right') left = ar.right + gap;
    } else {
      left = (m.w - r.width) / 2;
    }
    left = clamp(left, pad, Math.max(pad, m.w - r.width - pad));

    var top;
    if (side === 'right' && ar && ar.left + r.width + gap + pad <= m.w) {
      top = ar.top;
    } else if (ar) {
      var below = ar.bottom + gap;
      var above = ar.top - r.height - gap;
      if (side === 'top') top = (above >= pad) ? above : below;
      else if (side === 'bottom') top = below;
      else if (below + r.height <= m.h - pad) top = below;
      else if (above >= pad) top = above;
      else top = below;
    } else {
      top = (m.h - r.height) / 2;
    }
    top = clamp(top, pad, Math.max(pad, m.h - r.height - pad));

    var fx = Math.round((left - m.ox) * 100) / 100;
    var fy = Math.round((top - m.oy) * 100) / 100;
    menu.style.setProperty('position', 'fixed');
    menu.style.setProperty('left', fx + 'px');
    menu.style.setProperty('top', fy + 'px');
    menu.style.setProperty('right', 'auto');
    menu.style.setProperty('bottom', 'auto');
    menu.style.setProperty('max-width', maxW + 'px');
    // 阻止 position-try 回退再把菜单推回视口顶部。
    menu.style.setProperty('position-try-fallbacks', 'none');
    menu.setAttribute('data-dsh-uifix', '1');
    handledMenus.add(menu);
    anchors.set(menu, anchor || null);
    currentMenu = menu;
  }

  // 新菜单首次插入：同步按已存锚点定位，绝不经过 rAF / setTimeout。
  function handleNewMenu(menu){
    if (!isEl(menu)) return;
    if (inDialog(menu)) return;
    if (isComposerPopup(menu)) { handleComposerMenu(menu); return; }
    if (menu.getAttribute('data-dsh-uifix') === '1' && handledMenus.has(menu)) return;
    var anchor = pickAnchor(menu);
    if (anchor) { place(menu, anchor); return; }
    if (isOffscreen(menu)) place(menu, null);
  }

  // 通用兜底（手动复核 / 视口变化）：无 rAF，立即执行。
  function run(){
    // 设置对话框内的菜单由 DSH 原生管理，不重排也不关闭（内置插件等详情展开）。
    var dialogs = doc.querySelectorAll('[role="dialog"] [role="menu"],[role="dialog"] [role="listbox"]');
    for (var di = 0; di < dialogs.length; di++) {
      if (dialogs[di].hasAttribute('data-dsh-uifix')) {
        dialogs[di].removeAttribute('data-dsh-uifix');
        handledMenus.delete(dialogs[di]);
      }
    }
    handledMenus.forEach(function(menu){
      if (!menu.isConnected) {
        handledMenus.delete(menu);
        anchors.delete(menu);
        if (currentMenu === menu) currentMenu = null;
      }
    });
    var menus = doc.querySelectorAll(MENU_SEL);
    for (var i = 0; i < menus.length; i++) {
      var menu = menus[i];
      if (inDialog(menu)) continue;
      if (isComposerPopup(menu)) { handleComposerMenu(menu); continue; }
      if (menu.getAttribute('data-dsh-uifix') === '1') continue;
      var anchor = pickAnchor(menu);
      if (anchor && needsFix(menu, anchor)) place(menu, anchor);
      else if (!anchor && isOffscreen(menu)) place(menu, null);
    }
  }

  // 只重排当前菜单：vv scroll 高频触发时用这条轻量路径，避免全量 querySelectorAll。
  function repositionCurrent(){
    if (currentMenu && currentMenu.isConnected) {
      if (isComposerPopup(currentMenu)) { placeComposer(currentMenu); return; }
      var remembered = anchors.get(currentMenu);
      place(currentMenu, remembered && remembered.isConnected ? remembered : null);
    }
  }

  function reposition(){
    repositionCurrent();
    run();
  }

  // 低频兜底：捕获 /、@ 等以可见性切换而非节点插入方式出现的面板。
  function sweep(){
    if (doc.visibilityState === 'hidden') return;
    // 空闲时没有任何菜单是常态；querySelector 命中即止，避免每 500ms 构造 NodeList。
    // 无菜单时后续整段循环本就没有任何副作用（sweep 不做 handledMenus 清理）。
    if (!doc.querySelector(MENU_SEL)) return;
    var menus = doc.querySelectorAll(MENU_SEL);
    for (var i = 0; i < menus.length; i++) {
      var menu = menus[i];
      if (inDialog(menu)) continue;
      if (isComposerPopup(menu)) { handleComposerMenu(menu); continue; }
      if (isOverflow(menu)) { place(menu, pickAnchor(menu)); continue; }
      if (menu.getAttribute('data-dsh-uifix') === '1') continue;
      var anchor = pickAnchor(menu);
      if (anchor && needsFix(menu, anchor)) place(menu, anchor);
      else if (!anchor && isOffscreen(menu)) place(menu, null);
    }
  }

  var listenersDone = false, vvDone = false, pollTimer = null, tries = 0;

  // onPageStarted 注入时 documentElement/body 可能还不存在：observe(null) 会抛错，
  // 因此把全部注册推迟到根节点可用；只有注册成功才置 INSTALLED。
  function start() {
    if (window.__DSH_UI_FIX_INSTALLED__) return true;
    var root = doc.body || doc.documentElement;
    if (!root) return false;
    try {
      if (!listenersDone) {
        doc.addEventListener('click', function(e){
          var t = e.target && e.target.closest ? e.target.closest(TRIGGER_SEL) : null;
          if (!t) return;
          var r = bounds(t);
          if (!r || (r.width === 0 && r.height === 0)) return;
          if (isKnownTrigger(t)) recordAnchor(t);
          else { lastTrigger = t; lastTriggerAt = now(); }
        }, true);

        // 键盘触发（Enter / Space / ArrowDown）同样先记录锚点。
        doc.addEventListener('keydown', function(e){
          if (e.key !== 'Enter' && e.key !== ' ' && e.key !== 'ArrowDown') return;
          var t = e.target && e.target.closest ? e.target.closest(TRIGGER_SEL) : null;
          if (t && isKnownTrigger(t)) recordAnchor(t);
        }, true);
        listenersDone = true;
      }

      // ---- 快路径：观察 body/documentElement 的 childList + subtree，不观察 attributes。
      //      portaled menu 都挂到 body；本脚本写的 style / data-dsh-uifix 不会自触发回调。 ----
      if (typeof MutationObserver !== 'undefined') {
        var fast = new MutationObserver(function(records){
          for (var i = 0; i < records.length; i++) {
            var removed = records[i].removedNodes;
            for (var k = 0; k < removed.length; k++) {
              var gone = removed[k];
              if (!isEl(gone)) continue;
              if (handledMenus.has(gone)) handledMenus.delete(gone);
              if (gone.matches && gone.matches(MENU_SEL) && gone.querySelectorAll) {
                var nested = gone.querySelectorAll(MENU_SEL);
                for (var q = 0; q < nested.length; q++) {
                  if (handledMenus.has(nested[q])) handledMenus.delete(nested[q]);
                }
              }
            }
            var added = records[i].addedNodes;
            for (var j = 0; j < added.length; j++) {
              var n = added[j];
              if (!isEl(n)) continue;
              if (n.matches && n.matches(MENU_SEL)) { handleNewMenu(n); continue; }
              if (n.querySelector) {
                var inner = n.querySelector(MENU_SEL);
                if (inner) handleNewMenu(inner);
              }
            }
          }
        });
        fast.observe(root, { childList: true, subtree: true });
      }

      // ---- 兜底层：role 变更、body 外插入、离屏/远离锚点的菜单等低频场景，
      //      优先复用 PerfFix 的共享 rAF+debounce 调度器；它不参与首帧定位。 ----
      var FALLBACK_OPTS = { childList: true, subtree: true, attributes: true, attributeFilter: ['role'] };
      function fallback(records){
        for (var i = 0; i < records.length; i++) {
          var rec = records[i];
          if (rec.type === 'attributes' && rec.attributeName === 'role') { run(); return; }
          var added = rec.addedNodes;
          for (var j = 0; j < added.length; j++) {
            var n = added[j];
            if (!isEl(n)) continue;
            if (n.matches && n.matches(MENU_SEL)) { run(); return; }
            if (n.querySelector && n.querySelector(MENU_SEL)) { run(); return; }
          }
        }
      }
      var shared = window.__DSH_SHARED_OBSERVER__;
      if (shared && typeof shared.observeMutations === 'function') {
        shared.observeMutations(root, FALLBACK_OPTS, fallback);
      } else if (typeof MutationObserver !== 'undefined') {
        var slow = new MutationObserver(fallback);
        slow.observe(root, FALLBACK_OPTS);
      }

      var vv = window.visualViewport;
      if (!vvDone && vv && vv.addEventListener) {
        // 共享调度器只有 size/mutation 两类 API，没有 scroll 语义；scroll 走轻量同步路径。
        vv.addEventListener('scroll', repositionCurrent);
        if (!shared || typeof shared.observeSize !== 'function') {
          vv.addEventListener('resize', reposition);
        }
        vvDone = true;
      }
      if (shared && typeof shared.observeSize === 'function') {
        shared.observeSize(root, repositionCurrent);
      }

      window.__DSH_UI_FIX_APPLY__ = function(){ run(); };
      if (!window.__DSH_UI_FIX_SWEEP__) window.__DSH_UI_FIX_SWEEP__ = setInterval(sweep, 500);
      window.__DSH_UI_FIX_INSTALLED__ = true;
      window.__DSH_UI_FIX_STARTING__ = false;
      if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
      return true;
    } catch (e) {
      return false;
    }
  }

  if (!start()) {
    if (doc.addEventListener) doc.addEventListener('DOMContentLoaded', start, { once: true });
    pollTimer = setInterval(function(){
      if (start() || ++tries > 100) {
        if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
        window.__DSH_UI_FIX_STARTING__ = false;
      }
    }, 100);
  }
})();
"""
}
