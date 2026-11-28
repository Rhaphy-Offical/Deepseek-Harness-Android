package ai.deepseek.dsh.android.host

/**
 * document-start 注入：尽早让页面拿到原生目录选择器。
 *
 * DSH 的 ui-directory-picker-native 插件在 apply() 时读取
 * `globalThis.__DSH_DIRECTORY_PICKER__`，存在则用原生 pick，缺失则退回 VFS 浏览器
 * （只能看到 DSH 内部虚拟目录，选不到设备真实文件夹）。原注入在 onPageStarted
 * 的 evaluateJavascript，晚于 bootstrap/插件求值，因此必须在 document-start 就位。
 *
 * pick() 延迟等待主桥 `window.__DSH_POST__` 就绪并复用它（含 response 分发），
 * 不自建 pending，避免响应无人 resolve。
 */
object DirectoryPickerEarlyScript {
    val SCRIPT: String = """
(function () {
  if (window.__DSH_DIRECTORY_PICKER_EARLY__) return;
  window.__DSH_DIRECTORY_PICKER_EARLY__ = true;
  function waitPost(cb, tries) {
    if (typeof window.__DSH_POST__ === 'function') { cb(window.__DSH_POST__); return; }
    if (tries <= 0) return;
    setTimeout(function () { waitPost(cb, tries - 1); }, 100);
  }
  window.__DSH_DIRECTORY_PICKER__ = {
    pick: function () {
      return new Promise(function (resolve, reject) {
        waitPost(function (post) {
          post('directory.pick', {}).then(function (r) {
            resolve(r && r.path ? r.path : null);
          }, reject);
        }, 150);
      });
    }
  };
})();
""".trimIndent()
}
