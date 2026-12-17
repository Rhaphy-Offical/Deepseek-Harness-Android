package ai.deepseek.dsh.android.host

/**
 * 注入到 preview Worker 顶部的「LLM 增量透传」前置脚本。
 *
 * 背景：preview 的 Agent 循环只把完整的 assistant/message 发给页面，LLM 的逐字
 * text_delta / thinking_delta 在 Worker 内部就被消费掉了，页面 DOM 因此整段跳出，
 * 悬浮窗只能镜像到「整段」。本前置脚本在 Worker 里包住 globalThis.fetch，对
 * /chat/completions 的 SSE 响应做 tee：一路原样交回 Agent（回合逻辑完全不变），
 * 另一路解析增量并经 BroadcastChannel 广播给页面。BroadcastChannel 不走 Worker
 * 隧道的 onmessage，因此不会触发隧道对未知帧的 throw，纯旁路、additive。
 *
 * 由 LocalDshHost.readStaticAsset 在 serve worker-*.js 时拼接到字节流头部，
 * 资产文件本身保持与上游字节一致。
 */
internal object WorkerLiveDeltaPreamble {
    private val JS = """
(function () {
  try {
    if (globalThis.__DSH_LIVE_WRAPPED__) return;
    globalThis.__DSH_LIVE_WRAPPED__ = true;
    var bc;
    try { bc = new BroadcastChannel('dsh-live-delta'); } catch (e) { return; }
    var origFetch = globalThis.fetch;
    if (typeof origFetch !== 'function') return;
    function post(m) { try { bc.postMessage(m); } catch (e) {} }
    globalThis.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && (input.url || input.href)) || '';
      var p = origFetch.apply(this, arguments);
      if (!/\/chat\/completions/.test(url)) return p;
      return p.then(function (resp) {
        try {
          if (!resp || !resp.ok || !resp.body || typeof resp.body.tee !== 'function') return resp;
          var branches = resp.body.tee();
          post({ t: 'start' });
          (async function () {
            try {
              var reader = branches[1].getReader();
              var dec = new TextDecoder();
              var buf = '';
              for (;;) {
                var r = await reader.read();
                if (r.done) break;
                buf += dec.decode(r.value, { stream: true });
                var idx;
                while ((idx = buf.indexOf('\n')) >= 0) {
                  var line = buf.slice(0, idx).trim();
                  buf = buf.slice(idx + 1);
                  if (!line.startsWith('data:')) continue;
                  var data = line.slice(5).trim();
                  if (data === '[DONE]') { post({ t: 'done' }); continue; }
                  var j; try { j = JSON.parse(data); } catch (e) { continue; }
                  var choices = (j && j.choices) || [];
                  for (var c = 0; c < choices.length; c++) {
                    var d = choices[c].delta || {};
                    if (typeof d.content === 'string' && d.content) post({ t: 'text', d: d.content });
                    var rc = d.reasoning_content != null ? d.reasoning_content : d.reasoning;
                    if (typeof rc === 'string' && rc) post({ t: 'think', d: rc });
                  }
                }
              }
              post({ t: 'done' });
            } catch (e) { post({ t: 'done' }); }
          })();
          return new Response(branches[0], { status: resp.status, statusText: resp.statusText, headers: resp.headers });
        } catch (e) { return resp; }
      });
    };
  } catch (e) {}
})();
"""

    val bytes: ByteArray = JS.toByteArray(Charsets.UTF_8)
}