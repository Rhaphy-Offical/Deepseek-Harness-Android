package ai.deepseek.dsh.android.host

/**
 * 首次模型目录拉取延后。
 *
 * 客户端在挂载时就拉一次 `session/modelCatalog` 并缓存到整个 Host generation，
 * 而提供方插件（WorkBuddy）是在 Worker 启动过程中才注册 provider 的：客户端那次
 * 早到的拉取会拿到缺 WorkBuddy Global 的旧目录，之后只有宿主事件才能让它重拉，
 * 而 WebView Worker 隧道下这些事件到不了客户端——表现就是「模型选择栏里没有
 * WorkBuddy Global 的模型」。
 *
 * 这里不去改客户端，而是在页面主世界把**第一次** `session/modelCatalog` 的响应
 * 延后几秒：插件此时已经注册完，客户端第一次拿到的就是完整目录。只延后一次，
 * 之后的调用原样透传；延后期间不阻塞其它请求。
 */
object ModelCatalogDelayScript {

    /** 首次目录拉取的延后时长（毫秒）。 */
    private const val DELAY_MS = 6_000

    val SCRIPT: String = """
(function () {
  if (window.__DSH_MODEL_CATALOG_DELAY__) return;
  window.__DSH_MODEL_CATALOG_DELAY__ = true;

  var DELAY_MS = $DELAY_MS;
  var delayed = false;
  var wrapped = false;

  function wrap() {
    if (wrapped) return true;
    var transport = window.__DSH_TRANSPORT__;
    if (!transport || typeof transport.fetch !== 'function') return false;
    var original = transport.fetch.bind(transport);
    transport.fetch = function (input, init) {
      var url = '';
      try {
        url = typeof input === 'string' ? input : (input && input.url) ? input.url : String(input);
      } catch (error) { url = ''; }
      if (!delayed && url.indexOf('session/modelCatalog') >= 0) {
        delayed = true;
        return new Promise(function (resolve) {
          setTimeout(function () { resolve(original(input, init)); }, DELAY_MS);
        });
      }
      return original(input, init);
    };
    wrapped = true;
    return true;
  }

  // 传输对象由 bootstrap 创建，可能晚于本脚本；短轮询到出现为止。
  if (!wrap()) {
    var tries = 0;
    var timer = setInterval(function () {
      tries += 1;
      if (wrap() || tries > 60) clearInterval(timer);
    }, 250);
  }
})();
""".trimIndent()
}
