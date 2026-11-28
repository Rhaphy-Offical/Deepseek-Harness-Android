package ai.deepseek.dsh.android.host

/**
 * 独立「Android 设置」浮层脚本：账户 / 设备权限 / 插件（GitHub）。
 *
 * 与 [AccountUiScript] / [PluginUiScript] 的关键区别：
 * - 不向 `[role=dialog]` 注入任何节点，不隐藏/重建 DSH 原生设置内容；
 * - 脚本执行期只暴露全局对象，不创建 DOM；面板在显式 `open()` 时才创建；
 * - `close()` 只隐藏自己的浮层，不触碰 DSH 原生 DOM；
 * - 不检查 `__DSH_DISABLE_SETTINGS_PANELS__`（该标志只用于禁用旧的内嵌面板）。
 *
 * 依赖均为惰性读取、缺失时降级为文案，不抛异常：
 * - `window.__DSH_ACCOUNT__`：status / oauthStatus / oauthStart / oauthSignOut / setApiKey；
 * - `window.__DSH_PERMISSIONS__`：status / request；
 * - `window.__DSH_POST__(type, payload)`：plugin.overlay.list / install / remove。
 *
 * 所有异步调用经 safe() 包装：factory 同步异常、Promise 拒绝、回调内异常全部被吞掉，
 * 不产生未捕获 Promise。Kotlin raw string 中不出现 `${`，JS 不使用模板字符串。
 */
object AndroidSettingsScript {

    const val SCRIPT = """
(function(){
  if (window.__DSH_ANDROID_SETTINGS_INSTALLED__) return;
  window.__DSH_ANDROID_SETTINGS_INSTALLED__ = true;

  // ---------- 样式（独立浮层：右上角、高层级、可关闭） ----------
  var PANEL_CSS = 'position:fixed;right:16px;top:64px;z-index:2147483000;' +
    'box-sizing:border-box;width:360px;max-width:calc(100vw - 32px);' +
    'max-height:calc(100vh - 96px);overflow:auto;padding:14px;border-radius:12px;' +
    'border:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.4));' +
    'background:var(--dsw-alias-bg-elevated,#1e1e1e);color:inherit;' +
    'box-shadow:0 10px 36px rgba(0,0,0,.4);font-family:inherit;font-size:13px;line-height:1.5;';
  var HEAD_CSS = 'display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:10px;';
  var TITLE_CSS = 'font-weight:600;font-size:15px;';
  var BTN_CSS = 'height:30px;padding:0 12px;border-radius:15px;border:1px solid ' +
    'var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;cursor:pointer;font-size:12px;';
  var CLOSE_BTN_CSS = BTN_CSS + ';padding:0 10px;';
  var INPUT_CSS = 'box-sizing:border-box;width:100%;height:34px;padding:0 10px;border-radius:8px;' +
    'border:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.35));background:transparent;' +
    'color:inherit;font:inherit;font-size:13px;';
  var SEC_CSS = 'padding:10px 0;border-top:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.2));';
  var SEC_TITLE_CSS = 'font-weight:600;font-size:14px;margin-bottom:6px;';
  var TEXT_CSS = 'font-size:12px;color:var(--dsw-alias-label-secondary,#888);line-height:18px;min-height:18px;';
  var LABEL_CSS = 'font-size:12px;color:var(--dsw-alias-label-secondary,#888);margin:8px 0 4px;';
  var ROW_CSS = 'display:flex;align-items:center;gap:8px;padding:6px 0;';

  // ---------- 通用工具：异常吞噬 / DOM 构造 ----------
  function errText(e) {
    try {
      if (e == null) return '未知错误';
      if (typeof e === 'string') return e;
      if (e.message) return String(e.message);
      return String(e);
    } catch (_) { return '未知错误'; }
  }
  /** factory 同步抛错、Promise 拒绝、onOk/onErr 内部抛错一律不向外传播。 */
  function safe(factory, onOk, onErr) {
    var fail = function (e) { try { if (onErr) onErr(e); } catch (_) {} };
    try {
      Promise.resolve().then(factory).then(function (r) {
        try { if (onOk) onOk(r); } catch (e) { fail(e); }
      }, fail);
    } catch (e) { fail(e); }
  }
  function onClick(node, fn) {
    node.onclick = function () { try { fn(); } catch (e) {} };
  }
  function el(tag, css, text) {
    var n = document.createElement(tag);
    if (css) n.style.cssText = css;
    if (text != null) n.textContent = text;
    return n;
  }
  function makeBtn(label, css) {
    var b = el('button', css || BTN_CSS, label);
    b.type = 'button';
    return b;
  }
  function section(title) {
    var s = el('div', SEC_CSS);
    s.appendChild(el('div', SEC_TITLE_CSS, title));
    return s;
  }
  function accObj() { return window.__DSH_ACCOUNT__ || {}; }
  function permObj() { return window.__DSH_PERMISSIONS__ || null; }
  function post(type, payload) {
    if (typeof window.__DSH_POST__ !== 'function') return Promise.reject(new Error('原生桥不可用'));
    return window.__DSH_POST__(type, payload || {});
  }

  // 面板只在 open() 内创建；脚本注入期不碰任何 DOM。
  var panel = null;

  // ---------- 账号 ----------
  function fmtAccount(s) {
    if (s && s.signedIn) {
      var u = s.user || {};
      var who = u.name || u.email || '';
      return '已登录' + (who ? '：' + who : '');
    }
    if (s && (s.configured || s.provider === 'api-key')) return '未登录（已配置 API Key）';
    return '未登录（可使用 API Key 凭据）';
  }
  function refreshAccount(p) {
    var st = p.querySelector('[data-dsh-as-status]');
    if (!st) return;
    var a = accObj();
    if (typeof a.oauthStatus !== 'function' && typeof a.status !== 'function') {
      st.textContent = '账号桥接未就绪';
      return;
    }
    st.textContent = '查询中…';
    safe(function () {
      var src = typeof a.oauthStatus === 'function' ? a.oauthStatus() : a.status();
      if (typeof a.status !== 'function') return src;
      // OAuth 视图只给 {signedIn,user}；API Key 配置态从 account.status().provider 补。
      return Promise.all([src, a.status()]).then(function (r) {
        var oauth = r[0] || {}, st = r[1] || {};
        return { signedIn: !!oauth.signedIn, user: oauth.user,
          configured: !!st.configured || st.provider === 'api-key' };
      });
    }, function (s) {
      st.textContent = fmtAccount(s);
    }, function (e) {
      st.textContent = '状态查询失败：' + errText(e);
    });
  }
  function makeAccount(p) {
    var sec = section('账号');
    var st = el('div', TEXT_CSS, '未查询');
    st.setAttribute('data-dsh-as-status', '');

    var row = el('div', 'display:flex;gap:8px;flex-wrap:wrap;padding:6px 0;');
    var login = makeBtn('浏览器登录');
    onClick(login, function () {
      st.textContent = '正在打开浏览器登录…';
      safe(function () {
        var a = accObj();
        if (typeof a.oauthStart !== 'function') return Promise.reject(new Error('桥接未就绪'));
        return a.oauthStart();
      }, function (r) {
        if (r && r.ok === false) {
          st.textContent = '登录失败：' + (r.reason || '未知原因');
          return;
        }
        st.textContent = '已发起浏览器登录，完成后请点击刷新状态';
        refreshAccount(p);
      }, function (e) { st.textContent = '登录失败：' + errText(e); });
    });

    var refresh = makeBtn('刷新状态');
    onClick(refresh, function () { refreshAccount(p); });

    var signout = makeBtn('退出登录');
    onClick(signout, function () {
      st.textContent = '正在退出…';
      safe(function () {
        var a = accObj();
        if (typeof a.oauthSignOut === 'function') return a.oauthSignOut();
        if (typeof a.signOut === 'function') return a.signOut();
        return Promise.reject(new Error('桥接未就绪'));
      }, function () {
        st.textContent = '已退出登录';
        refreshAccount(p);
      }, function (e) { st.textContent = '退出失败：' + errText(e); });
    });
    row.appendChild(login); row.appendChild(refresh); row.appendChild(signout);

    var keyLabel = el('div', LABEL_CSS, 'DeepSeek API Key（留空不修改）');
    var keyInput = el('input', INPUT_CSS);
    keyInput.type = 'password';
    keyInput.placeholder = '仅写入原生凭据，绝不回显';
    var save = makeBtn('保存 API Key');
    onClick(save, function () {
      var key = String(keyInput.value || '').trim();
      if (!key) { st.textContent = '请输入 API Key'; return; }
      st.textContent = '正在保存…';
      safe(function () {
        var a = accObj();
        if (typeof a.setApiKey !== 'function') return Promise.reject(new Error('桥接未就绪'));
        return a.setApiKey(key);
      }, function () {
        keyInput.value = '';
        st.textContent = 'API Key 已保存';
        refreshAccount(p);
      }, function (e) { st.textContent = '保存失败：' + errText(e); });
    });

    sec.appendChild(st); sec.appendChild(row);
    sec.appendChild(keyLabel); sec.appendChild(keyInput); sec.appendChild(save);
    return sec;
  }

  // ---------- 设备权限 ----------
  var PERM_ROWS = [
    ['accessibility', '无障碍服务'],
    ['deviceAdmin', '设备管理员'],
    ['storage', '文件与存储'],
    ['notifications', '通知'],
    ['camera', '相机'],
    ['microphone', '麦克风'],
    ['media', '媒体文件'],
    ['overlay', '悬浮窗'],
    ['installUnknown', '安装未知应用'],
    ['wirelessAdb', '无线调试提权']
  ];
  function permMsg(p, text) {
    var m = p.querySelector('[data-dsh-as-perm-msg]');
    if (m) m.textContent = text;
  }
  function renderPerms(p, s) {
    var list = p.querySelector('[data-dsh-as-perm-list]');
    if (!list) return;
    list.innerHTML = '';
    PERM_ROWS.forEach(function (row) {
      var key = row[0], label = row[1];
      var on = !!(s && s[key]);
      var line = el('div', ROW_CSS);
      var name = el('span', 'flex:1;font-size:13px;', label);
      var flag = el('span', 'font-size:12px;color:' +
        (on ? 'var(--dsw-alias-state-success-primary,#16a34a)' : 'var(--dsw-alias-label-tertiary,#888)') + ';',
        on ? '已开启' : '未开启');
      var btn = makeBtn(on ? '查看' : '去开启');
      onClick(btn, function () {
        btn.disabled = true;
        safe(function () {
          var ps = permObj();
          if (!ps || typeof ps.request !== 'function') return Promise.reject(new Error('桥接未就绪'));
          return ps.request(key);
        }, function () {
          btn.disabled = false;
          setTimeout(function () { try { refreshPerms(p); } catch (e) {} }, 800);
        }, function (e) {
          btn.disabled = false;
          permMsg(p, '授权未完成：' + errText(e));
          setTimeout(function () { try { refreshPerms(p); } catch (_) {} }, 500);
        });
      });
      line.appendChild(name); line.appendChild(flag); line.appendChild(btn);
      list.appendChild(line);
    });
  }
  function refreshPerms(p) {
    var list = p.querySelector('[data-dsh-as-perm-list]');
    if (!list) return;
    list.innerHTML = '';
    var ps = permObj();
    if (!ps || typeof ps.status !== 'function') {
      permMsg(p, '设备权限桥接未就绪');
      return;
    }
    permMsg(p, '查询中…');
    safe(function () { return ps.status(); }, function (s) {
      permMsg(p, '');
      try { renderPerms(p, s || {}); } catch (e) { permMsg(p, '渲染失败：' + errText(e)); }
    }, function (e) { permMsg(p, '状态查询失败：' + errText(e)); });
  }
  function makePerms(p) {
    var sec = section('设备权限');
    var msg = el('div', TEXT_CSS, '');
    msg.setAttribute('data-dsh-as-perm-msg', '');
    var refresh = makeBtn('刷新权限状态');
    onClick(refresh, function () { refreshPerms(p); });
    var list = el('div', '');
    list.setAttribute('data-dsh-as-perm-list', '');
    sec.appendChild(msg); sec.appendChild(refresh); sec.appendChild(list);
    return sec;
  }

  // ---------- 插件（GitHub） ----------
  function pluginItems(r) {
    if (Array.isArray(r)) return r;
    if (r && Array.isArray(r.items)) return r.items;
    return [];
  }
  function pluginMsg(p, text) {
    var m = p.querySelector('[data-dsh-as-plugin-msg]');
    if (m) m.textContent = text;
  }
  function renderPlugins(p, items, finalText) {
    var list = p.querySelector('[data-dsh-as-plugin-list]');
    if (!list) return;
    list.innerHTML = '';
    if (!items.length) {
      list.appendChild(el('div', TEXT_CSS, '暂无已安装插件'));
    } else {
      items.forEach(function (it) {
        var id = it && it.id != null ? String(it.id) : '';
        var row = el('div', ROW_CSS + ';border-top:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.2));');
        var name = el('span', 'flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;',
          String((it && (it.name || it.id)) || '未命名插件'));
        if (it && it.path) name.title = String(it.path);
        var bits = [];
        if (it && it.size) bits.push(String(it.size));
        if (it && it.installedAt) bits.push(String(it.installedAt));
        var meta = el('span', 'font-size:11px;color:var(--dsw-alias-label-tertiary,#888);', bits.join(' · '));
        var rm = makeBtn('移除');
        onClick(rm, function () {
          if (!id) { pluginMsg(p, '缺少插件 id，无法移除'); return; }
          rm.disabled = true;
          safe(function () { return post('plugin.overlay.remove', { id: id }); }, function () {
            rm.disabled = false;
            refreshPlugins(p, '已移除');
          }, function (e) {
            rm.disabled = false;
            pluginMsg(p, '移除失败：' + errText(e));
          });
        });
        row.appendChild(name); row.appendChild(meta); row.appendChild(rm);
        list.appendChild(row);
      });
    }
    pluginMsg(p, finalText);
  }
  function refreshPlugins(p, finalText) {
    pluginMsg(p, '正在加载已安装插件…');
    safe(function () { return post('plugin.overlay.list', {}); }, function (r) {
      var items = pluginItems(r);
      renderPlugins(p, items, finalText || (items.length ? '已加载 ' + items.length + ' 个插件' : '暂无已安装插件'));
    }, function (e) {
      renderPlugins(p, [], '加载失败：' + errText(e));
    });
  }
  function makePlugins(p) {
    var sec = section('插件（GitHub）');
    sec.appendChild(el('div', TEXT_CSS, '输入 GitHub 预编译插件包 URL，安装到 VFS overlay。'));

    var urlInput = el('input', INPUT_CSS);
    urlInput.type = 'text';
    urlInput.placeholder = 'https://github.com/.../releases/download/...zip';
    var nameInput = el('input', INPUT_CSS);
    nameInput.type = 'text';
    nameInput.placeholder = '名称（可选）';
    var install = makeBtn('安装');
    install.style.marginTop = '10px';
    onClick(install, function () {
      var url = String(urlInput.value || '').trim();
      var name = String(nameInput.value || '').trim();
      if (!url) { pluginMsg(p, '请输入 GitHub 插件包 URL'); return; }
      install.disabled = true;
      pluginMsg(p, '正在安装，请稍候…');
      safe(function () { return post('plugin.overlay.install', { url: url, name: name }); }, function (r) {
        install.disabled = false;
        urlInput.value = '';
        var text = r && r.text != null ? String(r.text) : '安装完成';
        refreshPlugins(p, text);
      }, function (e) {
        install.disabled = false;
        pluginMsg(p, '安装失败：' + errText(e));
      });
    });

    var msg = el('div', TEXT_CSS, '');
    msg.setAttribute('data-dsh-as-plugin-msg', '');
    var listTitle = el('div', 'font-weight:600;font-size:13px;margin:10px 0 4px;', '已安装插件');
    var list = el('div', '');
    list.setAttribute('data-dsh-as-plugin-list', '');
    sec.appendChild(el('div', LABEL_CSS, '插件包 URL')); sec.appendChild(urlInput);
    sec.appendChild(el('div', LABEL_CSS, '名称（可选）')); sec.appendChild(nameInput);
    sec.appendChild(install); sec.appendChild(msg); sec.appendChild(listTitle); sec.appendChild(list);
    return sec;
  }

  // ---------- 浮层生命周期 ----------
  function build() {
    if (panel && panel.isConnected) return panel;
    var root = document.body || document.documentElement;
    if (!root) return null;
    panel = el('div', PANEL_CSS);
    panel.setAttribute('data-dsh-android-settings', '1');
    panel.style.display = 'none';
    var head = el('div', HEAD_CSS);
    head.appendChild(el('span', TITLE_CSS, 'Android 设置'));
    var closeBtn = makeBtn('关闭', CLOSE_BTN_CSS);
    onClick(closeBtn, close);
    head.appendChild(closeBtn);
    panel.appendChild(head);
    panel.appendChild(makeAccount(panel));
    panel.appendChild(makePerms(panel));
    panel.appendChild(makePlugins(panel));
    root.appendChild(panel);
    return panel;
  }
  function open() {
    try {
      var p = build();
      if (!p) return;
      p.style.display = 'block';
      refreshAccount(p); refreshPerms(p); refreshPlugins(p);
    } catch (e) {}
  }
  function close() {
    try { if (panel) panel.style.display = 'none'; } catch (e) {}
  }
  window.__DSH_ANDROID_SETTINGS__ = {
    open: open,
    close: close,
    isOpen: function () {
      try { return !!panel && panel.isConnected && panel.style.display !== 'none'; }
      catch (e) { return false; }
    }
  };
})();
"""

}
