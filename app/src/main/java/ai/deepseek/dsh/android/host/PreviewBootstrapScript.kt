package ai.deepseek.dsh.android.host

import org.json.JSONObject

/**
 * preview 启动期的单次 JS 表达式。
 *
 * 密钥只在 Kotlin 拼装注入表达式时以字符串字面量出现一次；表达式执行完即丢弃，
 * 不挂到 `window`，不写 DOM 持久化，不经过任何 Kotlin HTTP 路由。
 * 注入走 DSH 自身的 `/api/credentials/set` RPC（经 `window.__DSH_TRANSPORT__.fetch`
 * 进入 Worker），因此写的是 Worker 的内存凭据存储，而不是经典宿主的引擎。
 */
object PreviewBootstrapScript {

    private const val REF = "DEEPSEEK_API_KEY"

    /** 供主 agent 的 JsBridgeScript 拦截条件读取；不携带任何机密。 */
    fun hostModeExpression(preview: Boolean): String =
        "window.__DSH_HOST_MODE_INFO__ = { preview: $preview };"

    /**
     * 构造一次性注入表达式。回调是 JSON 字符串 `{ok, configured, reason?}`，
     * 不含密钥，也不含 RPC 响应体。
     */
    fun credentialInjectionExpression(apiKey: String): String {
        val literal = JSONObject.quote(apiKey)
        return """
            (function(){
              var t = window.__DSH_TRANSPORT__;
              if (!t || typeof t.fetch !== 'function') return JSON.stringify({ok:false,reason:'transport-unavailable'});
              function rpc(method, args){
                return t.fetch('/api/' + method, {
                  method: 'POST',
                  headers: { 'content-type': 'application/json' },
                  body: JSON.stringify({
                    type: 'client-request',
                    rpcId: 'preview-cred-' + Date.now() + '-' + Math.random(),
                    method: method,
                    payload: { args: args }
                  })
                }).then(function(r){ return r.json(); });
              }
              return rpc('credentials/set', { ref: '$REF', value: $literal }).then(function(set){
                if (!set || !set.result || !set.result.ok) return {ok:false, reason:'set-rejected'};
                return rpc('credentials/describe', { refs: ['$REF'] }).then(function(d){
                  var v = d && d.result && d.result.value;
                  var c = v && (v['$REF'] || (v.credentials && v.credentials['$REF']));
                  var on = !!(c && c.configured);
                  return {ok:on, configured:on};
                });
              }).catch(function(e){ return {ok:false, reason:'rpc-error'}; })
                .then(function(r){ window.__DSH_CRED_RESULT__ = JSON.stringify(r); });
            })()
        """.trimIndent()
    }

    /** UI 状态提示；只含固定文案与布尔结果，不回显任何密钥。 */
    fun toastExpression(ok: Boolean): String {
        val text = JSONObject.quote(
            if (ok) "preview 凭据已注入 Worker" else "凭据注入失败：请确认 API Key 已配置"
        )
        return """
            (function(){
              var old = document.querySelector('[data-dsh-preview-cred-toast]');
              if (old && old.parentNode) old.parentNode.removeChild(old);
              var d = document.createElement('div');
              d.setAttribute('data-dsh-preview-cred-toast', '1');
              d.textContent = $text;
              d.style.cssText = 'position:fixed;right:16px;bottom:16px;z-index:2147483000;max-width:420px;background:' +
                (${ok} ? '#1b7f4b' : '#9b2c2c') +
                ';color:#fff;padding:10px 14px;border-radius:8px;font-size:13px;box-shadow:0 4px 16px rgba(0,0,0,.25);';
              document.body && document.body.appendChild(d);
              setTimeout(function(){ if (d.parentNode) d.parentNode.removeChild(d); }, 6000);
            })()
        """.trimIndent()
    }
}
