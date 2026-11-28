package ai.deepseek.dsh.android.host

/**
 * Android preview 自动恢复：后台切回 / 重启后 WebView 重新加载 preview.html 会停在
 * "Choose Preview data" 选择器，看起来像整个 App 重启且丢失工作区。
 *
 * 这里在文档开始时把上次选择过的 fixture 以 `?preview-fixture=<id>` 附加到 URL，
 * 让 source-chooser 直接返回该 fixture 的 overlays，不渲染选择页；
 * 用户从未选择过时保持原样，不擅自改变首次启动体验。
 */
object PreviewAutoStartScript {
    const val SCRIPT = """
(function(){
  try {
    var u = new URL(location.href);
    if (u.searchParams.has('preview-fixture')) return;
    var saved = sessionStorage.getItem('dsha_preview_fixture') || localStorage.getItem('dsha_preview_fixture');
    if (!saved) return;
    u.searchParams.set('preview-fixture', saved);
    history.replaceState(null, '', u.toString());
  } catch (e) {}
})();
"""

    /** 主世界注入：记录用户点击 Start Preview 时实际选中的 fixture（radio 的 value）。 */
    const val CAPTURE_SCRIPT = """
(function(){
  if (window.__DSHA_PREVIEW_CAPTURE__) return;
  window.__DSHA_PREVIEW_CAPTURE__ = true;
  document.addEventListener('click', function (e) {
    var b = e.target && e.target.closest ? e.target.closest('button,[role="button"]') : null;
    if (!b || (b.textContent || '').trim() !== 'Start Preview') return;
    var sel = document.querySelector('input[name="preview-source"]:checked');
    var id = sel ? sel.value : null;
    if (!id) return;
    try { localStorage.setItem('dsha_preview_fixture', id); sessionStorage.setItem('dsha_preview_fixture', id); }
    catch (err) {}
  }, true);
})();
"""
}
