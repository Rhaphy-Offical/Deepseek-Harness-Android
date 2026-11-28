package ai.deepseek.dsh.android.host

/**
 * 注入到 WebView 主世界的「插件安装面板」脚本。
 *
 * 依赖 MainActivity 的桥注入先暴露 `window.__DSH_POST__(type, payload)`（返回 Promise）。
 * 安装后端由 Kotlin 侧的 PluginOverlayStore 实现，本脚本只负责 UI 与桥接协议：
 *
 * - `plugin.overlay.list`：payload `{}`，返回 `{items:[{id,name,path,size,installedAt}]}`，也可能直接返回数组。
 * - `plugin.overlay.install`：payload `{url,name}`，返回 `{text:"..."}`（展示在安装状态文本中）。
 * - `plugin.overlay.remove`：payload `{id}`，返回 `{ok:true}`。
 *
 * 面板注入沿用设置对话框现有的「nav 入口 + dialog 级事件委托 + 隐藏原生内容」模式，
 * 且与「设备权限」面板共存：点击本入口隐藏原生内容（含权限面板），点击其它 tab 恢复。
 *
 * 注意：当 `window.__DSH_DISABLE_SETTINGS_PANELS__ === true` 时本脚本整体 no-op，
 * 不插入任何节点、不注册监听器，插件能力改由 [AndroidSettingsScript] 的独立浮层提供。
 */
object PluginUiScript {

    const val SCRIPT = """
(function(){
  if (window.__DSH_DISABLE_SETTINGS_PANELS__ || window.__DSH_PLUGIN_UI_INSTALLED__) return;
  window.__DSH_PLUGIN_UI_INSTALLED__ = true;

  var INPUT_STYLE = 'box-sizing:border-box;width:100%;height:34px;padding:0 10px;border-radius:8px;' +
    'border:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.35));background:transparent;' +
    'color:inherit;font:inherit;font-size:13px;';
  var BUTTON_STYLE = 'height:30px;padding:0 12px;border-radius:15px;border:1px solid ' +
    'var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;cursor:pointer;font-size:12px;';

  function post(type, payload) {
    if (typeof window.__DSH_POST__ !== 'function') return Promise.reject(new Error('原生桥不可用'));
    return window.__DSH_POST__(type, payload || {});
  }
  function errText(e) {
    if (e == null) return '未知错误';
    if (e && e.message) return String(e.message);
    return String(e);
  }
  /** 所有桥调用都经此包装：成功/失败回调内的异常也被吞掉，不产生未捕获 Promise。 */
  function call(type, payload, onOk, onErr) {
    try {
      Promise.resolve().then(function () { return post(type, payload); }).then(function (r) {
        try { onOk(r); } catch (e) { onErr(e); }
      }, onErr);
    } catch (e) { onErr(e); }
  }
  function settingsDialog() {
    var ds = Array.prototype.filter.call(document.querySelectorAll('[role="dialog"]'), function (d) {
      var t = d.textContent || '';
      return t.indexOf('通用设置') >= 0 && t.indexOf('插件') >= 0;
    });
    return ds.length ? ds[ds.length - 1] : null;
  }
  function navList(dialog) {
    var nav = dialog.querySelector('nav');
    return nav ? (nav.querySelector('[class*="navList"]') || nav.firstElementChild) : null;
  }
  function tokens(el) {
    return ((el && el.className) || '').toString().split(/\s+/).filter(Boolean);
  }
  /** 从当前原生 nav 推导 base/active class；React 重建 nav 后仍能重新取值。 */
  function navClasses(list) {
    var buttons = list ? Array.prototype.slice.call(list.querySelectorAll('button')) : [];
    var native = buttons.filter(function (b) { return !b.hasAttribute('data-dsh-plugin-nav'); });
    var active = native.filter(function (b) { return b.getAttribute('aria-current') === 'true'; })[0] || null;
    var inactive = native.filter(function (b) { return b !== active; })[0] || null;
    var at = tokens(active), it = tokens(inactive);
    var activeCls = at.filter(function (t) { return it.indexOf(t) < 0; });
    var baseCls = (inactive ? it : at).filter(function (t) { return activeCls.indexOf(t) < 0; });
    return { baseCls: baseCls.join(' ') || 'VOzbGW_navCell', activeCls: activeCls.join(' ') };
  }
  /** dialog 直接子节点中排除 nav 与本面板，其余都是原生内容（含设备权限面板）。 */
  function natives(dialog, panel) {
    var nav = dialog.querySelector('nav');
    return Array.prototype.filter.call(dialog.children || [], function (el) {
      return el !== panel && el !== nav && !el.hasAttribute('data-dsh-plugin-panel');
    });
  }
  function setStatus(panel, text) {
    var el = panel.querySelector('[data-dsh-plugin-status]');
    if (el) el.textContent = text;
  }
  function normalizeItems(r) {
    if (Array.isArray(r)) return r;
    if (r && Array.isArray(r.items)) return r.items;
    return [];
  }

  function renderList(panel, items) {
    var list = panel.querySelector('[data-dsh-plugin-list]');
    if (!list) return;
    list.innerHTML = '';
    if (!items.length) {
      var empty = document.createElement('div');
      empty.textContent = '暂无已安装插件';
      empty.style.cssText = 'font-size:12px;color:var(--dsw-alias-label-tertiary,#888);padding:6px 0;';
      list.appendChild(empty);
      return;
    }
    items.forEach(function (it) {
      var id = it && it.id != null ? String(it.id) : '';
      var row = document.createElement('div');
      row.style.cssText = 'display:flex;align-items:center;gap:8px;padding:7px 0;border-top:1px solid ' +
        'var(--dsw-alias-border-l3,rgba(128,128,128,.2));';
      var name = document.createElement('span');
      name.textContent = String((it && (it.name || it.id)) || '未命名插件');
      if (it && it.path) name.title = String(it.path);
      name.style.cssText = 'flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;' +
        'white-space:nowrap;font-size:13px;';
      var meta = document.createElement('span');
      var bits = [];
      if (it && it.size) bits.push(String(it.size));
      if (it && it.installedAt) bits.push(String(it.installedAt));
      meta.textContent = bits.join(' · ');
      meta.style.cssText = 'font-size:11px;color:var(--dsw-alias-label-tertiary,#888);';
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.textContent = '移除';
      btn.setAttribute('data-dsh-plugin-remove', '');
      btn.setAttribute('data-id', id);
      btn.style.cssText = BUTTON_STYLE;
      btn.onclick = function () { removePlugin(panel, btn); };
      row.appendChild(name); row.appendChild(meta); row.appendChild(btn);
      list.appendChild(row);
    });
  }

  /** statusText 为本次刷新完成后的最终文案（安装/移除结果）。 */
  function refresh(panel, statusText) {
    if (!panel || !panel.isConnected) return;
    setStatus(panel, '正在加载已安装插件…');
    call('plugin.overlay.list', {}, function (r) {
      if (!panel.isConnected) return;
      var items = normalizeItems(r);
      renderList(panel, items);
      setStatus(panel, statusText || (items.length ? ('已加载 ' + items.length + ' 个插件') : '暂无已安装插件'));
    }, function (e) {
      if (!panel.isConnected) return;
      renderList(panel, []);
      setStatus(panel, '加载失败：' + errText(e));
    });
  }

  function install(panel) {
    var urlEl = panel.querySelector('[data-dsh-plugin-url]');
    var nameEl = panel.querySelector('[data-dsh-plugin-name]');
    var btn = panel.querySelector('[data-dsh-plugin-install]');
    var url = urlEl ? String(urlEl.value || '').trim() : '';
    var name = nameEl ? String(nameEl.value || '').trim() : '';
    if (!url) { setStatus(panel, '请输入 GitHub 插件包 URL'); return; }
    if (btn) btn.disabled = true;
    setStatus(panel, '正在安装，请稍候…');
    call('plugin.overlay.install', { url: url, name: name }, function (r) {
      if (!panel.isConnected) return;
      if (btn) btn.disabled = false;
      if (urlEl) urlEl.value = '';
      var text = r && r.text != null ? String(r.text) : '安装完成';
      refresh(panel, text);
    }, function (e) {
      if (!panel.isConnected) return;
      if (btn) btn.disabled = false;
      setStatus(panel, '安装失败：' + errText(e));
    });
  }

  function removePlugin(panel, btn) {
    var id = btn.getAttribute('data-id') || '';
    if (!id) { setStatus(panel, '缺少插件 id，无法移除'); return; }
    btn.disabled = true;
    setStatus(panel, '正在移除…');
    call('plugin.overlay.remove', { id: id }, function () {
      if (!panel.isConnected) return;
      btn.disabled = false;
      refresh(panel, '已移除');
    }, function (e) {
      if (!panel.isConnected) return;
      btn.disabled = false;
      setStatus(panel, '移除失败：' + errText(e));
    });
  }

  function makeLabel(text) {
    var el = document.createElement('div');
    el.textContent = text;
    el.style.cssText = 'font-size:12px;color:var(--dsw-alias-label-secondary,#666);margin:8px 0 4px;';
    return el;
  }
  function makeInput(attr, placeholder) {
    var el = document.createElement('input');
    el.type = 'text';
    el.setAttribute(attr, '');
    el.placeholder = placeholder;
    el.style.cssText = INPUT_STYLE;
    return el;
  }
  function makePanel(contentClass) {
    var panel = document.createElement('section');
    panel.setAttribute('data-dsh-plugin-panel', '1');
    panel.className = contentClass || '';
    panel.style.cssText = 'max-width:720px;padding:12px 14px;display:none;';

    var title = document.createElement('div');
    title.textContent = '插件（GitHub）';
    title.style.cssText = 'font-weight:600;font-size:14px;margin:0 0 4px;';
    var hint = document.createElement('div');
    hint.textContent = '输入 GitHub 预编译插件包 URL，安装到 VFS overlay。';
    hint.style.cssText = 'font-size:12px;color:var(--dsw-alias-label-tertiary,#888);margin-bottom:8px;';

    var urlLabel = makeLabel('插件包 URL');
    var urlInput = makeInput('data-dsh-plugin-url', 'https://github.com/.../releases/download/...zip');
    var nameLabel = makeLabel('名称（可选，留空则使用包名）');
    var nameInput = makeInput('data-dsh-plugin-name', '显示名称');
    var installBtn = document.createElement('button');
    installBtn.type = 'button';
    installBtn.textContent = '安装';
    installBtn.setAttribute('data-dsh-plugin-install', '');
    installBtn.style.cssText = BUTTON_STYLE + ';margin-top:10px;';
    installBtn.onclick = function () { install(panel); };

    var status = document.createElement('div');
    status.setAttribute('data-dsh-plugin-status', '');
    status.style.cssText = 'font-size:12px;line-height:18px;min-height:18px;margin:8px 0 4px;' +
      'color:var(--dsw-alias-label-secondary,#666);';
    var listTitle = document.createElement('div');
    listTitle.textContent = '已安装插件';
    listTitle.style.cssText = 'font-weight:600;font-size:13px;margin:10px 0 4px;';
    var list = document.createElement('div');
    list.setAttribute('data-dsh-plugin-list', '');

    panel.appendChild(title); panel.appendChild(hint);
    panel.appendChild(urlLabel); panel.appendChild(urlInput);
    panel.appendChild(nameLabel); panel.appendChild(nameInput);
    panel.appendChild(installBtn); panel.appendChild(status);
    panel.appendChild(listTitle); panel.appendChild(list);
    return panel;
  }

  /** 面板显示时隐藏全部当前原生内容，退出时恢复原先的 inline display。 */
  function setPanel(state, on) {
    var dialog = state && state.panel && state.panel.parentElement;
    if (!dialog || !dialog.isConnected) return;
    state.active = !!on;
    state.panel.style.display = on ? '' : 'none';
    var list = state.navList;
    var entries = list ? list.querySelectorAll('button[data-dsh-plugin-nav]') : [];
    Array.prototype.forEach.call(entries, function (entry) {
      entry.className = on ? (state.baseCls + (state.activeCls ? ' ' + state.activeCls : '')) : state.baseCls;
      if (on) entry.setAttribute('aria-current', 'true'); else entry.removeAttribute('aria-current');
    });
    if (on) {
      var native = list ? Array.prototype.slice.call(list.querySelectorAll('button:not([data-dsh-plugin-nav])')) : [];
      var previous = native.filter(function (b) { return b.getAttribute('aria-current') === 'true'; })[0] || null;
      state.nativeActive = previous;
      state.nativeActiveClass = previous ? (previous.className || '').toString() : '';
      native.forEach(function (b) {
        b.removeAttribute('aria-current');
        b.className = tokens(b).filter(function (t) { return t !== state.activeCls; }).join(' ');
      });
    } else if (state.nativeActive && state.nativeActive.isConnected) {
      state.nativeActive.setAttribute('aria-current', 'true');
      state.nativeActive.className = state.nativeActiveClass;
      state.nativeActive = null;
    }
    natives(dialog, state.panel).forEach(function (el) {
      if (on) {
        if (!state.saved.has(el)) state.saved.set(el, el.style.display);
        el.style.display = 'none';
      } else if (state.saved.has(el)) {
        el.style.display = state.saved.get(el);
        state.saved.delete(el);
      }
    });
    if (on) refresh(state.panel);
  }

  function installForDialog(dialog) {
    var list = navList(dialog);
    if (!list || !list.isConnected) return;
    var state = dialog.__dshPluginUi;
    var panel = state && state.panel && dialog.contains(state.panel) ? state.panel : null;
    if (!panel) {
      var existing = dialog.querySelector('[data-dsh-plugin-panel]');
      if (existing && existing.parentElement === dialog) panel = existing;
    }
    if (!panel) {
      var native = natives(dialog, null)[0];
      var contentClass = native ? (native.className || '').toString() : '';
      panel = makePanel(contentClass);
      if (native) dialog.insertBefore(panel, native); else dialog.appendChild(panel);
    }
    if (!state) {
      state = dialog.__dshPluginUi = {
        panel: panel, navList: list, active: false, saved: new Map(),
        baseCls: 'VOzbGW_navCell', activeCls: '', nativeActive: null, nativeActiveClass: ''
      };
    }
    state.panel = panel;
    state.navList = list;
    var cls = navClasses(list);
    if (cls.baseCls) state.baseCls = cls.baseCls;
    if (cls.activeCls) state.activeCls = cls.activeCls;

    // 重复注入防护：只保留一个入口；React 重建 nav 后若丢失则补回。
    var entries = list.querySelectorAll('button[data-dsh-plugin-nav]');
    for (var i = 1; i < entries.length; i++) entries[i].remove();
    var entry = entries[0];
    if (!entry) {
      entry = document.createElement('button');
      entry.type = 'button';
      entry.setAttribute('data-dsh-plugin-nav', '1');
      entry.className = state.baseCls;
      entry.innerHTML = '<svg width="16" height="16" viewBox="0 0 16 16" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M2.5 4.8L8 2l5.5 2.8v6.4L8 14l-5.5-2.8V4.8Z" stroke="currentColor" stroke-width="1.2"/><path d="M2.7 5L8 7.6 13.3 5M8 7.6V14" stroke="currentColor" stroke-width="1.2"/></svg><span>插件（GitHub）</span>';
      list.appendChild(entry);
    }
    // 事件委托挂在 dialog 而非具体按钮：nav 延迟渲染/重建后仍能捕获任意原生 tab 的点击。
    if (!dialog.__dshPluginNavDelegate) {
      dialog.__dshPluginNavDelegate = true;
      dialog.addEventListener('click', function (e) {
        var st = dialog.__dshPluginUi;
        if (!st) return;
        var btn = e.target && e.target.closest ? e.target.closest('button,[role="tab"],[role="button"]') : null;
        if (!btn || !st.navList || !st.navList.contains(btn)) return;
        if (btn.hasAttribute('data-dsh-plugin-nav')) {
          setPanel(st, true);
        } else if (st.active) {
          setPanel(st, false);
          // 原生 tab 会重建内容区；只在内容节点真正变化后恢复一次，且只恢复仍应显示的面板。
          var gen = dialog.__dshContentGen || 0;
          requestAnimationFrame(function () {
            var s = dialog.__dshPluginUi;
            if (s && s.active && (dialog.__dshContentGen || 0) > gen) setPanel(s, true);
          });
        }
      });
    }
    // 只同步 nav 入口/类名，不再在此强制 setPanel：面板当前是否显示由点击委托独占决定，
    // 否则 MutationObserver 的每次扫描都会重做 setPanel(true) 造成闪缩与交叉错乱。
  }

  var scanScheduled = false;
  function scan() {
    var dialog = settingsDialog();
    if (dialog) installForDialog(dialog);
  }
  function scheduleScan() {
    if (scanScheduled) return;
    scanScheduled = true;
    setTimeout(function () { scanScheduled = false; scan(); }, 0);
  }
  if (typeof MutationObserver !== 'undefined') {
    new MutationObserver(scheduleScan).observe(document.documentElement || document.body, { childList: true, subtree: true });
  }
  setTimeout(scan, 800);
})();
"""
}
