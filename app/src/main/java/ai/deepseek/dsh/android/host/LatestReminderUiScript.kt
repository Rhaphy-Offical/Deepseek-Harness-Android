package ai.deepseek.dsh.android.host

/**
 * 「设备权限」面板中的 latest_reminder 可选开关。
 *
 * 该脚本刻意独立于 INJECT_BRIDGE_JS：设置面板由 INJECT_BRIDGE_JS 的
 * dshInstallSettingsPanels 注入，本脚本只通过 MutationObserver 等待
 * `[data-dsh-permissions-panel]` 出现，再把一行开关追加到面板里。
 * 行插在 `[data-dsh-perm-list]` 之后（作为兄弟节点），因为权限面板刷新时会
 * 对列表执行 `innerHTML = ''`，放进列表的自定义行会被反复清掉。
 *
 * 状态经 `window.__DSH_POST__('latestReminder.get' / 'latestReminder.set')`
 * 读写，对应 Kotlin 侧的 SharedPreferences（默认关闭）。
 * 不触碰悬浮窗相关节点与 INJECT_BRIDGE_JS 主体。
 */
object LatestReminderUiScript {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_LATEST_REMINDER_UI__) return;
  window.__DSHA_LATEST_REMINDER_UI__ = true;

  var MARK = 'data-dsh-latest-reminder-row';
  var scheduled = false;

  function load(checkbox) {
    if (!checkbox || !checkbox.isConnected) return;
    if (typeof window.__DSH_POST__ !== 'function') return;
    window.__DSH_POST__('latestReminder.get', {}).then(function (r) {
      if (checkbox.isConnected) checkbox.checked = !!(r && r.enabled);
    }).catch(function () { /* 桥未就绪：保留默认关闭 */ });
  }

  function install(panel) {
    if (!panel || !panel.isConnected) return;
    if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
    if (panel.querySelector('[' + MARK + ']')) return;

    var row = document.createElement('div');
    row.setAttribute(MARK, '1');
    row.style.cssText = 'display:flex;align-items:center;gap:8px;padding:7px 0;border-top:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.2));';

    var label = document.createElement('label');
    label.style.cssText = 'display:flex;align-items:center;gap:8px;flex:1;cursor:pointer;font-size:13px;';
    var checkbox = document.createElement('input');
    checkbox.type = 'checkbox';
    checkbox.style.cssText = 'width:16px;height:16px;cursor:pointer;';
    var text = document.createElement('span');
    text.textContent = '发送用户元信息（日期/地区/平台/语言）';
    checkbox.onchange = function () {
      var on = !!checkbox.checked;
      if (typeof window.__DSH_POST__ === 'function') {
        window.__DSH_POST__('latestReminder.set', { enabled: on }).catch(function () {
          checkbox.checked = !on; /* 写入失败回滚 */
        });
      }
    };
    label.appendChild(checkbox);
    label.appendChild(text);
    row.appendChild(label);
    panel.appendChild(row);
    load(checkbox);
  }

  function scan() {
    scheduled = false;
    if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
    var panels = document.querySelectorAll('[data-dsh-permissions-panel]');
    for (var i = 0; i < panels.length; i++) install(panels[i]);
  }

  function schedule() {
    if (scheduled) return;
    scheduled = true;
    setTimeout(scan, 0);
  }

  if (typeof MutationObserver !== 'undefined') {
    new MutationObserver(schedule).observe(document, { childList: true, subtree: true });
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', schedule, { once: true });
  else schedule();
  setTimeout(scan, 800);
})();
"""
}
