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

  // 触发器：参考 App 内其他按钮（"选择工作区"/"标准模式"/"+"）的中性半透明风格。
  // 不用写死白色底 + 深色字——那样在暗色主题里是一块刺眼白胶囊。
  //
  // 关键点：必须用 [class~="XgL0oq_trigger"]（class 词匹配）而不是 *= 子串匹配。
  // 子串匹配会连 .XgL0oq_triggerLabel / .XgL0oq_triggerEffort 一起命中，把按钮底色
  // 重复刷到文字 span 上，暗色主题下整块胶囊比相邻按钮更暗、字也发灰。
  //
  // 颜色改用主题 token：亮色主题沿用 --dsw-alias-label-primary(#0f1115)，与原 inherit 一致；
  // 暗色主题底改成半透明白（rgba(255,255,255,.14)）、描边提亮、文字近白(#f9fafb)，
  // 并把 effort/chevron 上游的 caption 灰(#81858c)拉到同一亮度。
  var triggerCSS = '[class~="XgL0oq_trigger"]{' +
    'background:rgba(127,127,127,0.16)!important;' +
    'color:var(--dsw-alias-label-primary,#0f1115)!important;' +
    'border:1px solid rgba(127,127,127,0.22)!important;' +
    'border-radius:8px!important;' +
    // 触摸命中区：把 28px 高的胶囊补到 40px。用 border-box 保证 padding 不额外撑高；
    // fit-content / 贴文字宽度保持不变，fixMenus() 每次从 trigger rect 现算菜单位置，
    // 因此增高不会让菜单错位（P2 已验证的右对齐 + 8px 间距逻辑不动）。
    'padding:6px 8px!important;min-height:40px!important;box-sizing:border-box!important;margin-left:6px!important;' +
    'width:fit-content!important;min-width:0!important;max-width:none!important;' +
    'white-space:nowrap!important;flex:0 0 auto!important;}' +
    // 子串选择器升级为词匹配后，effort 会回到上游 caption 灰；这里继续沿用按钮色，
    // 保持亮色主题里"模型名 + High"同色，避免视觉回退。
    '[class~="XgL0oq_trigger"] [class*="XgL0oq_triggerEffort"]{color:inherit!important;}' +
    // 暗色主题：body[data-ds-dark-theme] 是上游主题开关（见 assets/index.html）。
    'body[data-ds-dark-theme] [class~="XgL0oq_trigger"]{' +
      'background:rgba(255,255,255,0.14)!important;border-color:rgba(255,255,255,0.22)!important;}' +
    'body[data-ds-dark-theme] [class~="XgL0oq_trigger"] [class*="XgL0oq_chevron"]{' +
      'color:inherit!important;}' +
    '[class*="XgL0oq_root"]{width:fit-content!important;min-width:0!important;}';

  // 只给模型菜单补白底/圆角。绝不能用通用 _59QN7a_surface（所有弹层都有），
  // 否则会把设置/权限等所有菜单都染成白卡并参与下面的定位。
  var menuCSS = '[class*="XgL0oq_menu"]{' +
    'background:#ffffff!important;' +
    'border:1px solid rgba(0,0,0,0.08)!important;' +
    'box-shadow:0 8px 24px rgba(0,0,0,0.12)!important;' +
    // 高度由 fixMenus() 按触发器上方可用空间约束；这里必须允许裁剪，
    // 否则内部滚动容器被外层 visible 撑开，列表既没有滚动条也滚不动。
    'border-radius:12px!important;overflow:hidden!important;display:flex!important;flex-direction:column!important;}' +
    // 模型列表的滚动条：WebView 默认是叠加式、滚动时才出现，触摸下等于没有。
    // 显式给宽度与滑块颜色，让「下面还有内容」始终可见。
    // 不要同时写 scrollbar-width：Chromium 121+ 会因此忽略下面的 ::-webkit-scrollbar，
    // 滚动时两条滚动条样式来回切换，视觉上就是滚动条抽搐。
    '[class*="XgL0oq_groups"]{overscroll-behavior:contain;scrollbar-gutter:stable;overflow-anchor:none;}' +
    '[class*="XgL0oq_groups"]::-webkit-scrollbar{width:10px!important;}' +
    '[class*="XgL0oq_groups"]::-webkit-scrollbar-thumb{background:rgba(120,120,120,0.55)!important;border-radius:5px!important;}' +
    '[class*="XgL0oq_groups"]::-webkit-scrollbar-track{background:rgba(120,120,120,0.10)!important;border-radius:5px!important;}';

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
  // menusPresent 同时作为兜底 ticker 的开关：只有菜单存在时才需要周期复检。
  var menusPresent = false;
  function fixMenus() {
    menusPresent = false;
    try {
      var trigger = document.querySelector('[class*="XgL0oq_trigger"]');
      if (!trigger) return;
      var tr = trigger.getBoundingClientRect();
      if (tr.width === 0) return;

      // 只处理模型菜单 XgL0oq_menu；通用 surface 属于所有弹层，碰了就会让所有菜单跑到右下角。
      var menus = document.querySelectorAll('[class*="XgL0oq_menu"]');
      menusPresent = menus.length > 0;
      Array.prototype.forEach.call(menus, function (menu) {
        // 关键：上游 groups 是 position:fixed（锚点定位），会脱离卡片浮在页面别处。
        // 改回 static 让它回到卡片内正常文档流，文字才会落在白底里。
        Array.prototype.forEach.call(menu.querySelectorAll('[class*="XgL0oq_groups"]'), function (g) {
          setStyle(g, 'position', 'static');
          setStyle(g, 'left', 'auto'); setStyle(g, 'right', 'auto');
          setStyle(g, 'top', 'auto'); setStyle(g, 'bottom', 'auto');
          setStyle(g, 'width', '100%');
          setStyle(g, 'height', 'auto');
          // 列表自身滚动：模型多时（WorkBuddy 两个区合计几十个）必须能滚，
          // 否则整张菜单长到 2000px 被视口裁掉，既无滚动条也滚不动。
          setStyle(g, 'flex', '1 1 auto');
          setStyle(g, 'min-height', '0');
          setStyle(g, 'max-height', '100%');
          setStyle(g, 'overflow-y', 'auto');
          setStyle(g, '-webkit-overflow-scrolling', 'touch');
          setStyle(g, 'touch-action', 'pan-y');
        });
        var r = menu.getBoundingClientRect();
        if (r.width === 0) return;
        // WebView 下 fit-content 会塌陷成最小宽度、展开动画把高度卡在 9px。
        // 宽度基线放宽到 340px，足够容纳 "模型名 · x0.00 限时免费/Pro Only" 这类
        // 最长的 WorkBuddy 标签行；若未来仍有更长的行被裁切，再按实际 scrollWidth
        // 放宽一次（上限 420px，与上游 max-width 一致），避免来回抖动。
        var maxW = Math.min(420, Math.round(innerWidth - 24));
        var w = Math.min(maxW, 340);
        var needW = 0;
        Array.prototype.forEach.call(menu.querySelectorAll('[class*="XgL0oq_modelName"]'), function (n) {
          var sw = n.scrollWidth || 0;
          var cw = n.clientWidth || 0;
          if (sw > cw + 1) needW = Math.max(needW, sw + 58);
        });
        if (needW > w) w = Math.min(maxW, Math.min(420, Math.round(needW)));
        setStyle(menu, 'width', w + 'px');
        setStyle(menu, 'min-width', w + 'px');
        setStyle(menu, 'max-width', maxW + 'px');
        setStyle(menu, 'position', 'fixed');
        setStyle(menu, 'right', 'auto');
        setStyle(menu, 'bottom', 'auto');
        setStyle(menu, 'left', Math.round(Math.max(12, Math.min(tr.right - w, innerWidth - w - 12))) + 'px');
        setStyle(menu, 'height', 'auto');
        setStyle(menu, 'min-height', '98px');
        // 菜单在触发器上方展开：可用高度 = 触发器顶到视口顶，最少留 160px；
        // 同时不超过视口的 72%，避免超长列表把整屏占满。
        var avail = Math.max(160, Math.round(tr.y - 16));
        var maxH = Math.min(avail, Math.round(innerHeight * 0.72));
        setStyle(menu, 'max-height', maxH + 'px');
        var h = menu.getBoundingClientRect().height;
        var top = Math.max(8, Math.round(tr.y - h - 8));
        setStyle(menu, 'top', top + 'px');
      });
    } catch (e) {}
  }
  // MutationObserver 是主驱动：菜单打开/关闭、属性变化（style/class）都会立即触发一次
  // fixMenus。setInterval 从“永久空转”降级为“仅在菜单存在时的兜底复检”——WebView 的
  // anchor 定位缺失，上游可能用 rAF/transform 悄悄挪动菜单而不产生可观察的属性变化，
  // 所以菜单打开期间保留 600ms 双保险；菜单收起后立刻停表，空闲时不再做 DOM 查询。
  var ticker = null;
  var TICK_MS = 600;
  function stopTicker() {
    if (ticker !== null) { clearInterval(ticker); ticker = null; }
  }
  function syncTicker() {
    if (menusPresent) {
      if (ticker === null) {
        ticker = setInterval(function () {
          // 菜单可能已被 observer 之外的路径移除；复检时兜底停表。
          fixMenus();
          if (!menusPresent) stopTicker();
        }, TICK_MS);
      }
    } else {
      stopTicker();
    }
  }
  function onMutation(records) {
    // 以前任何 DOM 变化（尤其后台流式输出逐字追加）都会触发 fixMenus，
    // 菜单打开时每次 token 都重新量布局并重设样式，滚动条跟着抖动。
    // 现在只在「菜单出现/消失」或「变更发生在菜单内部」时处理，其余变更忽略。
    var hasMenu = document.querySelector('[class*="XgL0oq_menu"]') !== null;
    if (!hasMenu) {
      if (menusPresent) { menusPresent = false; stopTicker(); }
      return;
    }
    var relevant = !menusPresent;
    if (!relevant && records) {
      for (var i = 0; i < records.length; i++) {
        var t = records[i].target;
        var el = t && t.nodeType === 1 ? t : (t && t.parentElement);
        if (!el || !el.closest) continue;
        if (el.closest('[class*="XgL0oq_menu"]')) { relevant = true; break; }
        if (t && t.nodeType === 1 && t.querySelector && t.querySelector('[class*="XgL0oq_menu"]')) { relevant = true; break; }
      }
    }
    if (!relevant) return;
    fixMenus();
    syncTicker();
  }
  function schedule() {
    try {
      var mo = new MutationObserver(onMutation);
      mo.observe(document.documentElement || document, {
        childList: true,
        subtree: true,
        characterData: true,
        attributes: true,
        attributeFilter: ['style','class'],
      });
      fixMenus();
      syncTicker();
    } catch (e) {}
  }
  schedule();
})();
""".trimIndent()
}
