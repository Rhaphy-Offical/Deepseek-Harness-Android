package ai.deepseek.dsh.android.host

/**
 * 设置页 tab 切换滚动位置修复。
 *
 * DSH 的设置对话框里每个 tab 都有自己的 `iotV-q_options` 容器，React 只切换它们的
 * display；注入的「内置插件 / 设备权限 / 关于」面板也是同一父节点下的 options 容器。
 * 从内容很长的 tab 切到内置插件时，真正可见的容器会保留 scrollTop（真机实测 2019），
 * 新 tab 内容被滚到视口上方——表现为"文字堆叠/错乱"。
 *
 * 旧实现用 `dlg.querySelector('[class*="_options"]')` 只重置第一个节点，而那通常是
 * display:none、scrollHeight=0 的隐藏容器，真正需要重置的可见容器没被处理。
 * 这里改为重置所有当前可见的 options / 注入面板容器，并在点击后的多个时机兜底
 * （DSH 会在点击后异步重建内容区）。
 */
object SettingsScrollFix {
    const val SCRIPT = """
(function(){
  if (window.__DSHA_SETTINGS_SCROLL_FIX__) return;
  window.__DSHA_SETTINGS_SCROLL_FIX__ = true;

  function resetDialog(dlg) {
    if (!dlg || !dlg.isConnected) return;
    var nodes = dlg.querySelectorAll('[class*="_options"],[class*="_content"],[data-dsh-plugin-panel],[data-dsh-permissions-panel],[data-dsh-about-panel]');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (!el.isConnected || el.scrollTop <= 0) continue;
      var cs = window.getComputedStyle ? getComputedStyle(el) : null;
      if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) continue;
      el.scrollTop = 0;
    }
  }

  document.addEventListener('click', function (e) {
    var btn = e.target && e.target.closest ? e.target.closest('nav button,[role="tab"]') : null;
    if (!btn) return;
    var dlg = btn.closest('[role="dialog"]');
    if (!dlg) return;
    // 捕获阶段先重置，React 异步重建后再兜底几次。
    resetDialog(dlg);
    requestAnimationFrame(function () { resetDialog(dlg); });
    [60, 150, 300, 600].forEach(function (ms) {
      setTimeout(function () { resetDialog(dlg); }, ms);
    });
  }, true);
})();
"""
}
