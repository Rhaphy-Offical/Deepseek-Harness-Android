package ai.deepseek.dsh.android.browser

import org.json.JSONObject

/**
 * 在页面主世界执行的只读 DOM 提取 / 点击脚本。
 *
 * 限制：文本最多 20000 字符，可交互元素最多 120 个；单个标签/链接最多 500 字符。
 * 这些上限既防止把整页塞进模型上下文，也防止恶意页面用超长文本挤爆结果。
 */
internal object BrowserJs {
    const val MAX_TEXT = 20_000
    const val MAX_ELEMENTS = 120

    val DOM: String = """
        (function(){
          try {
            var limitText = 20000, limitItems = 120;
            var body = document.body || document.documentElement;
            var text = ((body && (body.innerText || body.textContent)) || '').replace(/\n{3,}/g, '\n\n');
            var selector = 'a[href],button,input,textarea,select,[role="button"],[onclick]';
            var all = document.querySelectorAll(selector);
            var items = [];
            for (var i = 0; i < all.length && items.length < limitItems; i++) {
              var el = all[i];
              var r = el.getBoundingClientRect();
              var st = window.getComputedStyle(el);
              var visible = (r.width > 0 || r.height > 0) && st.display !== 'none' &&
                            st.visibility !== 'hidden' && parseFloat(st.opacity) > 0;
              var label = (el.innerText || el.value || el.getAttribute('aria-label') ||
                           el.getAttribute('title') || el.getAttribute('placeholder') || '').trim();
              items.push({
                index: i,
                tag: (el.tagName || '').toLowerCase(),
                type: (el.getAttribute('type') || '').toLowerCase(),
                text: label.slice(0, 200),
                href: (el.getAttribute('href') || '').slice(0, 500),
                name: (el.getAttribute('name') || '').slice(0, 100),
                id: (el.id || '').slice(0, 100),
                visible: !!visible
              });
            }
            return JSON.stringify({
              ok: true, url: location.href, title: document.title || '',
              text: text.slice(0, limitText),
              textTruncated: text.length > limitText,
              elements: items,
              elementCount: all.length,
              elementsTruncated: all.length > limitItems
            });
          } catch (e) {
            return JSON.stringify({ok:false, error:{code:'DOM_READ_FAILED', message:String((e && e.message) || e)}});
          }
        })()
    """

    /**
     * 按索引优先、其次按可见文本（精确或子串）查找可交互元素并触发 click。
     * text 经 JSONObject.quote 编码后拼入脚本，避免页面提供的文本变成脚本注入。
     */
    fun click(text: String?, index: Int): String {
        val wanted = JSONObject.quote(text ?: "")
        val idx = if (index >= 0) index else -1
        return """
            (function(){
              try {
                var wanted = $wanted, wantedIndex = $idx;
                var selector = 'a[href],button,input,textarea,select,[role="button"],[onclick]';
                var all = document.querySelectorAll(selector);
                var target = null;
                if (wantedIndex >= 0) {
                  target = all[wantedIndex] || null;
                } else if (wanted) {
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    var label = (el.innerText || el.value || el.getAttribute('aria-label') ||
                                 el.getAttribute('title') || '').trim();
                    if (label === wanted || label.indexOf(wanted) >= 0) { target = el; break; }
                  }
                }
                if (!target) {
                  return JSON.stringify({ok:false, error:{code:'ELEMENT_NOT_FOUND',
                    message:'没有找到文本或索引匹配的可交互元素'}});
                }
                var clicked = {
                  index: Array.prototype.indexOf.call(all, target),
                  tag: (target.tagName || '').toLowerCase(),
                  text: (target.innerText || target.value || '').trim().slice(0, 200),
                  href: (target.getAttribute('href') || '').slice(0, 500)
                };
                target.click();
                return JSON.stringify({ok:true, clicked: clicked, url: location.href});
              } catch (e) {
                return JSON.stringify({ok:false, error:{code:'CLICK_FAILED',
                  message:String((e && e.message) || e)}});
              }
            })()
        """.trimIndent()
    }
}
