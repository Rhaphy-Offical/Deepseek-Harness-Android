package ai.deepseek.dsh.android.host

/**
 * 右侧栏「文件」页的交接动作入口（Android 专用，随 InjectedScripts 在主世界注入）。
 *
 * 上游静态包 ui-sidebar-files 已经把每个文件行渲染成
 * `li[data-files-entry="file"][data-files-path="<绝对路径>"]`，并在行内留了 accessory 槽。
 * 本脚本不改上游 bundle：定时扫描这些行，往行内追加三个按钮，
 * 通过 __DSH_POST__ 调 Kotlin 的 file.reveal / file.openWith / file.saveAs。
 * 交付物面板由 ui-deliverables 插件自己渲染同类按钮；这里只对尚未接入的旧 chip 兜底。
 */
object FileActionsScript {

    const val SCRIPT: String = """
(function () {
  if (window.__DSH_FILE_ACTIONS_SCRIPT__) return;
  window.__DSH_FILE_ACTIONS_SCRIPT__ = true;
  window.__DSH_FILE_ACTIONS_ANDROID__ = true;

  function post(type, payload) {
    if (typeof window.__DSH_POST__ !== 'function') return Promise.reject(new Error('native bridge unavailable'));
    return window.__DSH_POST__(type, payload || {});
  }
  window.__DSH_FILE_ACTIONS__ = {
    reveal: function (path) { return post('file.reveal', { path: path }); },
    open: function (path) { return post('file.openWith', { path: path }); },
    saveAs: function (path) { return post('file.saveAs', { path: path }); },
  };

  var zh = /^zh/i.test(navigator.language || '');
  var L = zh
    ? { reveal: '在文件夹中显示', open: '用默认应用打开', save: '另存为', glyphReveal: '⌖', glyphOpen: '↗', glyphSave: '⇩' }
    : { reveal: 'Show in folder', open: 'Open with default app', save: 'Save as', glyphReveal: '⌖', glyphOpen: '↗', glyphSave: '⇩' };

  if (!document.querySelector('style[data-dsh-file-actions]')) {
    var style = document.createElement('style');
    style.setAttribute('data-dsh-file-actions', '1');
    style.textContent = '.dsh-fa-acts{display:inline-flex;align-items:center;gap:2px;margin-left:auto;flex:none;opacity:.6}' +
      '.dsh-fa-acts:hover,.dsh-fa-acts:focus-within{opacity:1}' +
      '.dsh-fa-btn{color:var(--dsw-alias-label-tertiary);background:var(--dsw-alias-interactive-bg-hover);border:none;' +
      'border-radius:4px;font:inherit;font-size:11px;line-height:18px;padding:0 5px;margin:0;cursor:pointer;flex:none}' +
      '.dsh-fa-btn:hover{color:var(--dsw-alias-label-primary);background:var(--dsw-alias-interactive-bg-active)}' +
      '.dsh-fa-btn:focus-visible{box-shadow:inset 0 0 0 2px var(--dsw-alias-border-l3);outline:none}';
    document.head.appendChild(style);
  }

  function btn(type, path, label, glyph) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'dsh-fa-btn';
    b.setAttribute('data-dsh-file-action', type);
    b.setAttribute('title', label);
    b.setAttribute('aria-label', label);
    b.textContent = glyph;
    b.addEventListener('click', function (ev) {
      ev.preventDefault();
      ev.stopPropagation();
      window.__DSH_FILE_ACTIONS__[type === 'file.reveal' ? 'reveal' : type === 'file.openWith' ? 'open' : 'saveAs'](path)
        .catch(function () {});
    });
    return b;
  }
  function actions(path) {
    var wrap = document.createElement('span');
    wrap.className = 'dsh-fa-acts';
    wrap.appendChild(btn('file.reveal', path, L.reveal, L.glyphReveal));
    wrap.appendChild(btn('file.openWith', path, L.open, L.glyphOpen));
    wrap.appendChild(btn('file.saveAs', path, L.save, L.glyphSave));
    return wrap;
  }

  function scan() {
    // 右侧栏文件页的每一行（绝对路径就在 data-files-path 上）。
    var rows = document.querySelectorAll('li[data-files-entry="file"][data-files-path]');
    for (var i = 0; i < rows.length; i++) {
      var li = rows[i];
      if (li.getAttribute('data-dsh-fa-done') === '1') continue;
      var row = li.firstElementChild;
      if (!row) continue;
      row.appendChild(actions(li.getAttribute('data-files-path')));
      li.setAttribute('data-dsh-fa-done', '1');
    }
    // 文件页头部的当前工作区路径：整目录在文件管理中显示。
    var headers = document.querySelectorAll('[data-files-page] [data-files-path]');
    for (var j = 0; j < headers.length; j++) {
      var h = headers[j];
      // 文件行与内容区也带 data-files-path；这里只要页头的工作区路径。
      if (h.closest('li[data-files-entry]') || h.closest('[data-files-content]')) continue;
      if (h.getAttribute('data-dsh-fa-header') === '1') continue;
      var bar = document.createElement('span');
      bar.className = 'dsh-fa-acts';
      bar.appendChild(btn('file.reveal', h.getAttribute('data-files-path'), L.reveal, L.glyphReveal));
      (h.parentElement || h).appendChild(bar);
      h.setAttribute('data-dsh-fa-header', '1');
    }
    // 交付物 chip 兜底：若插件版本尚未带系统动作，给裸 chip 补一组。
    var chips = document.querySelectorAll('[data-produced-files-row] button[title]');
    for (var k = 0; k < chips.length; k++) {
      var chip = chips[k];
      if (chip.getAttribute('data-dsh-fa-done') === '1') continue;
      if (chip.parentElement && chip.parentElement.querySelector('[data-dsh-file-action]')) continue;
      var p = chip.parentElement;
      if (!p) continue;
      p.appendChild(actions(chip.getAttribute('title')));
      chip.setAttribute('data-dsh-fa-done', '1');
    }
  }

  // 只做追加，不监听 DOM 变化：避免自身插入触发观察器形成循环。
  setTimeout(scan, 300);
  setInterval(scan, 700);
})();
"""
}
