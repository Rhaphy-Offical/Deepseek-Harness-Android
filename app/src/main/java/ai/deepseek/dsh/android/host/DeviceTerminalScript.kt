package ai.deepseek.dsh.android.host

/**
 * Android 右侧栏「新建终端」的真实设备终端（device-backed terminal）。
 *
 * 上游按钮走 PTY controller（node-pty.spawn），Worker 里是硬 stub，必然失败。
 * 本脚本在 capture 阶段接管该按钮，打开一个自绘浮层：
 * - 终端模拟器使用 MIT 许可的开源 xterm.js 6.0.0（UMD 资产 `assets/device-terminal/xterm.js`）
 *   与 @xterm/addon-fit（`assets/device-terminal/addon-fit.js`）；DSHA Web 客户端本身也打包了同版本。
 * - 首选**流式模式**：WebSocket `/api/terminal.ws?token=<localToken>` 连到 Kotlin 的
 *   `TerminalStreamService`（常驻 `/system/bin/sh` 真进程，App UID）。xterm.js 的
 *   `onData` 经行编辑器按整行写进 shell stdin，shell stdout/stderr 持续推回
 *   `term.write()`；cwd / 变量由真 shell 进程保存，`cd` / `export` 原生生效，
 *   读取 stdin 行的交互程序（python / sqlite3 REPL 等）可以连续多轮使用。
 * - 流通道不可用（老 APK、token 缺失、WS 握手失败）时**降级**为原有行编辑器 +
 *   `device.shell.exec` 单条 RPC 命令面板；cwd / export 保存在页面内存。
 *
 * 两种模式都不是 PTY：管道不是 tty，没有 isatty、没有前台进程组、没有信号、
 * 没有窗口大小；依赖 tty 的 vim/top/ssh 无法按桌面语义工作，Ctrl+C 不能中断命令。
 * 流式模式额外说明：page 侧本地回显与非 tty shell 配合工作，sed 风格的
 * 行编辑（readline/ linenoise）不可用；自动提示符用输出空闲计时器近似。
 *
 * 接入方式见 `android/_tools/DEVICE_TERMINAL_PANEL.md`：需在 InjectedScripts.ALL 中用本脚本
 * 替换 TerminalPanelGuardScript.SCRIPT；删除 TerminalPanelGuardScript.kt。
 */
object DeviceTerminalScript {
    val SCRIPT: String = """
(function () {
  if (window.__DSH_DEVICE_TERMINAL__) return;
  window.__DSH_DEVICE_TERMINAL__ = true;
  if (!document.documentElement || document.documentElement.getAttribute('data-platform') !== 'android') return;

  var BASE = location.protocol + '//' + location.host;
  var OVERLAY = 'dsh-device-terminal-overlay';
  var seq = 0;
  var st = {
    term: null, fit: null, fallback: null, input: null, titleEl: null,
    cwd: '', home: '', oldcwd: '', env: {},
    line: '', cursor: 0, busy: false,
    history: [], hist: 0, resize: null, closing: false,
    streamWs: null, streamSid: '', streamReady: false, streamTried: false,
    promptTimer: null,
  };

  function isNewTerminalButton(el) {
    if (!el || typeof el.getAttribute !== 'function') return false;
    var text = (el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || '') + ' ' + (el.textContent || '');
    text = text.toLowerCase();
    return /新建终端/.test(text) || /new terminal/.test(text) || /terminal\.new/.test(text);
  }

  function stripAnsi(s) {
    return String(s).replace(/\x1b\[[0-9;]*[A-Za-z]/g, '');
  }
  function emit(s) {
    if (!s) return;
    if (st.term) { st.term.write(String(s)); return; }
    if (st.fallback) {
      var text = stripAnsi(String(s)).replace(/\r/g, '');
      st.fallback.appendChild(document.createTextNode(text));
      st.fallback.scrollTop = st.fallback.scrollHeight;
    }
  }

  function deviceExec(command, cwd) {
    var body = {
      type: 'client-request',
      rpcId: 'dsh-device-terminal-' + (++seq) + '-' + Date.now(),
      method: 'device.shell.exec',
      // 不传 RPC 的 cwd 字段：设备 shell 会对越出 SAF 工作区的 cwd 直接拒绝
      // （如 pwd 得到的 '/'），而命令本身（echo 等）是允许执行的。cwd 切换改由
      // 命令前缀 `cd '...'` 在 shell 内完成，不受该参数校验。
      payload: { args: { command: String(command) } },
    };
    var headers = { 'content-type': 'application/json' };
    var token = window.__DSH_LOCAL_TOKEN__ || window.__DSH_DEVICE_TOKEN__ || '';
    if (token) headers['X-Dsh-Local-Token'] = token;
    // 必须用页面 window.fetch 走宿主 local server：device.shell.exec 是 Kotlin 宿主方法，
    // 经 __DSH_TRANSPORT__.fetch（Worker tunnel）会被当成 Worker 路由而返回 404。
    var doFetch = window.fetch.bind(window);
    return doFetch(BASE + '/api/device.shell.exec', {
      method: 'POST', headers: headers, body: JSON.stringify(body),
    }).then(function (r) {
      if (!r.ok) throw new Error('device.shell.exec HTTP ' + r.status);
      return r.json();
    }).then(function (reply) {
      if (!reply || reply.type !== 'server-response' || !reply.result) throw new Error('device.shell.exec 响应无效');
      if (reply.result.ok === false) {
        var error = reply.result.error || {};
        throw new Error(error.message || 'device.shell.exec 失败');
      }
      return reply.result.value || {};
    });
  }

  function normalizePath(path) {
    var out = [];
    var parts = String(path || '').split('/');
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i];
      if (!part || part === '.') continue;
      if (part === '..') { out.pop(); continue; }
      out.push(part);
    }
    return '/' + out.join('/');
  }

  function displayCwd() {
    var cwd = st.cwd || '~';
    if (st.home && cwd.indexOf(st.home) === 0) cwd = '~' + cwd.slice(st.home.length);
    var parts = cwd.split('/');
    if (parts.length > 3) cwd = '.../' + parts.slice(-2).join('/');
    return cwd;
  }
  function promptText() {
    return '\x1b[1;32muser@android\x1b[0m:\x1b[1;34m' + displayCwd() + '\x1b[0m$ ';
  }
  function prompt() {
    if (st.closing) return;
    emit(promptText());
    if (st.input) st.input.focus();
    else if (st.term) st.term.focus();
  }
  function out(s) {
    if (!s) return;
    emit(String(s).replace(/\r?\n/g, '\r\n'));
  }
  function ensureNewline(s) {
    if (!s || !/\n$/.test(s)) emit('\r\n');
  }

  // ---- 流式模式：xterm.js onData ↔ WebSocket ↔ Kotlin TerminalStreamService ----

  function streamOut(s) {
    if (!s) return;
    emit(String(s).replace(/\r?\n/g, '\r\n'));
  }

  function streamSend(data) {
    var ws = st.streamWs;
    if (!st.streamReady || !ws || ws.readyState !== 1 || !data) return false;
    try {
      ws.send(JSON.stringify({ type: 'input', data: String(data) }));
      return true;
    } catch (e) { return false; }
  }

  function schedulePrompt() {
    if (st.promptTimer) clearTimeout(st.promptTimer);
    st.promptTimer = setTimeout(function () {
      st.promptTimer = null;
      if (st.streamReady && !st.closing) emit(promptText());
    }, 260);
  }

  function fallbackToPanel() {
    if (st.streamTried === 'panel' || st.closing || !st.term) return;
    st.streamTried = 'panel';
    st.streamReady = false;
    if (st.promptTimer) { clearTimeout(st.promptTimer); st.promptTimer = null; }
    var ws = st.streamWs; st.streamWs = null;
    if (ws) { try { ws.close(); } catch (e) {} }
    if (st.titleEl) st.titleEl.textContent = '设备终端 · 命令面板';
    out('\x1b[33m[流式通道不可用，已退回单条命令模式]\x1b[0m\r\n');
    deviceExec('pwd', '').then(function (r) {
      st.home = (r.stdout || '').trim() || '';
      st.cwd = st.home; prompt();
    }).catch(function (e) {
      out('\x1b[31m' + e.message + '\x1b[0m\r\n'); prompt();
    });
  }

  function startStream() {
    var token = window.__DSH_LOCAL_TOKEN__ || window.__DSH_DEVICE_TOKEN__ || '';
    if (!token || !window.WebSocket) return false;
    st.streamTried = 'stream';
    var scheme = location.protocol === 'https:' ? 'wss://' : 'ws://';
    var url = scheme + location.host + '/api/terminal.ws?token=' + encodeURIComponent(token);
    var ws;
    try { ws = new WebSocket(url); } catch (e) { return false; }
    st.streamWs = ws;
    var guard = setTimeout(function () {
      if (!st.streamReady && !st.closing) fallbackToPanel();
    }, 5000);
    ws.onopen = function () {
      try { ws.send(JSON.stringify({ type: 'open' })); }
      catch (e) { fallbackToPanel(); }
    };
    ws.onmessage = function (ev) {
      var m; try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === 'ready') {
        clearTimeout(guard);
        st.streamSid = m.sid || '';
        st.streamReady = true;
        if (st.titleEl) st.titleEl.textContent = '设备终端 · 流式 shell';
        streamOut('\x1b[1;36mDSH 设备终端\x1b[0m\r\n');
        emit(promptText());
        if (st.term) st.term.focus();
      } else if (m.type === 'output') {
        streamOut(m.data);
        schedulePrompt();
      } else if (m.type === 'ended') {
        st.streamReady = false;
        streamOut('\r\n[shell 已结束]\r\n');
      } else if (m.type === 'error') {
        streamOut('\r\n[stream] ' + (m.message || '未知错误') + '\r\n');
      }
    };
    ws.onerror = function () { if (!st.streamReady) fallbackToPanel(); };
    ws.onclose = function () {
      clearTimeout(guard);
      if (st.closing) return;
      if (st.streamReady) {
        st.streamReady = false;
        streamOut('\r\n[流式连接已断开，已退回命令面板]\r\n');
      }
      fallbackToPanel();
    };
    return true;
  }

  // 复用与命令面板相同的行编辑器（回显/退格/历史），但回车交给真 shell：
  // 一行完整写入 stdin。非 tty 管道没有行规程，逐字符转发会让退格变成字面量，
  // 因此这里采用行缓冲；读取 stdin 行的交互程序（python/sqlite3 REPL 等）仍可用。
  function streamSubmit(command) {
    var trimmed = String(command || '').trim();
    if (st.history.length === 0 || st.history[st.history.length - 1] !== trimmed) st.history.push(trimmed);
    st.hist = st.history.length;
    emit('\r\n');
    if (!trimmed) { emit(promptText()); return; }
    streamSend(command + '\n');
    var cd = /^cd(?:\s+(.*))?$/.exec(trimmed);
    if (cd) {
      var arg = (cd[1] || '').trim();
      var target;
      if (!arg || arg === '~') target = st.home || '';
      else if (arg === '-') target = st.oldcwd || '';
      else if (arg.charAt(0) === '/') target = normalizePath(arg);
      else target = normalizePath((st.cwd || st.home || '') + '/' + arg);
      st.oldcwd = st.cwd; st.cwd = target;
    }
    // 非 tty shell 不打印 PS1：用输出空闲计时器近似提示符。
    schedulePrompt();
  }

  function onStreamData(data) { handleInput(data, streamSubmit); }

  function envPrefix() {
    var keys = Object.keys(st.env);
    var prefix = '';
    for (var i = 0; i < keys.length; i++) {
      var key = keys[i];
      if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
      var value = String(st.env[key]).replace(/'/g, "'\\''");
      prefix += 'export ' + key + '=\'' + value + '\'; ';
    }
    return prefix;
  }

  function setLine(text, cursor) {
    st.line = text;
    st.cursor = cursor === undefined ? text.length : Math.max(0, Math.min(cursor, text.length));
    if (st.input) { st.input.value = st.line; return; }
    var back = st.line.length - st.cursor;
    emit('\r\x1b[2K' + promptText() + st.line + (back > 0 ? '\x1b[' + back + 'D' : ''));
  }

  function doCd(arg) {
    var target;
    if (!arg || arg === '~') target = st.home || '';
    else if (arg === '-') target = st.oldcwd || '';
    else if (arg.charAt(0) === '/') target = normalizePath(arg);
    else target = normalizePath((st.cwd || st.home || '') + '/' + arg);
    deviceExec('pwd', target).then(function (r) {
      if (r.exitCode !== 0) {
        out('\x1b[31m' + (r.stderr || 'cd: 目录不存在') + '\x1b[0m');
        ensureNewline(r.stderr);
      } else {
        var path = (r.stdout || '').trim();
        if (path) { st.oldcwd = st.cwd; st.cwd = path; }
      }
      prompt();
    }).catch(function (e) {
      out('\x1b[31m' + e.message + '\x1b[0m'); ensureNewline(e.message); prompt();
    });
  }

  function runCommand(raw) {
    var command = String(raw || '').trim();
    if (st.history.length === 0 || st.history[st.history.length - 1] !== command) st.history.push(command);
    if (st.history.length > 200) st.history.shift();
    st.hist = st.history.length;
    if (command === '') { emit('\r\n'); prompt(); return; }
    if (command === 'clear') { if (st.term) st.term.clear(); else if (st.fallback) st.fallback.textContent = ''; prompt(); return; }
    if (command === 'help') {
      out('\r\n设备 shell。内建：cd [路径] / export 名称=值 / unset 名称 / history / clear / exit\r\n');
      out('其它命令交给 device.shell.exec 执行；每条命令单独运行，无 stdin 流与信号。\r\n');
      prompt(); return;
    }
    if (command === 'history') {
      var text = '';
      for (var i = 0; i < st.history.length; i++) text += (i + 1) + '  ' + st.history[i] + '\r\n';
      out('\r\n' + text); prompt(); return;
    }
    if (command === 'exit') { close(); return; }

    var cd = /^cd(?:\s+(.*))?$/.exec(command);
    if (cd) { doCd((cd[1] || '').trim()); return; }
    var exported = /^export\s+([A-Za-z_][A-Za-z0-9_]*)=([\s\S]*)$/.exec(command);
    if (exported) {
      var value = exported[2].trim();
      if (value.length > 1 && ((value.charAt(0) === '\'' && value.charAt(value.length - 1) === '\'')
        || (value.charAt(0) === '"' && value.charAt(value.length - 1) === '"'))) value = value.slice(1, -1);
      st.env[exported[1]] = value; prompt(); return;
    }
    var unset = /^unset\s+([A-Za-z_][A-Za-z0-9_]*)$/.exec(command);
    if (unset) { delete st.env[unset[1]]; prompt(); return; }

    st.busy = true;
    emit('\r\n');
    // cwd 切换放在命令前缀里由 shell 执行（RPC 的 cwd 参数会被 SAF 拒绝）；
    // 单引号转义，cd 失败静默，不影响命令本身执行。
    var cdPrefix = '';
    if (st.cwd && st.cwd !== '/' && st.cwd !== st.home) {
      cdPrefix = "cd '" + String(st.cwd).replace(/'/g, "'\\''") + "' 2>/dev/null; ";
    }
    deviceExec(cdPrefix + envPrefix() + command).then(function (r) {
      var stdout = r.stdout || '';
      var stderr = r.stderr || '';
      if (stdout) out(stdout);
      if (stderr) out('\x1b[31m' + stderr + '\x1b[0m');
      if (stdout) ensureNewline(stdout);
      if (stderr) ensureNewline(stderr);
      if (typeof r.exitCode === 'number' && r.exitCode !== 0) out('\x1b[33m[exit ' + r.exitCode + ']\x1b[0m\r\n');
    }).catch(function (e) {
      out('\x1b[31m' + e.message + '\x1b[0m'); ensureNewline(e.message);
    }).then(function () {
      st.busy = false; prompt();
    });
  }

  function onData(data) { handleInput(data, runCommand); }

  /** 行编辑器主体：submit(command) 决定把整行交给命令面板还是真 shell stdin。 */
  function handleInput(data, submit) {
    if (st.busy || st.closing || !data) return;
    for (var i = 0; i < data.length; i++) {
      var code = data.charCodeAt(i);
      if (code === 13) {
        var command = st.line;
        st.line = ''; st.cursor = 0; st.hist = st.history.length;
        submit(command);
        return;
      }
      if (code === 3) { emit('^C\r\n'); setLine('', 0); return; }
      if (code === 4) { emit('^D\r\n'); setLine('', 0); return; }
      if (code === 12) { if (st.term) st.term.clear(); else if (st.fallback) st.fallback.textContent = ''; prompt(); return; }
      if (code === 127 || code === 8) {
        if (st.cursor > 0) {
          var before = st.line.slice(0, st.cursor - 1);
          var after = st.line.slice(st.cursor);
          setLine(before + after, st.cursor - 1);
        }
        continue;
      }
      if (code === 1) { setLine(st.line, 0); continue; }
      if (code === 5) { setLine(st.line, st.line.length); continue; }
      if (code === 21 || code === 11) { emit('\x07'); continue; }
      if (code === 27) {
        var next = data.charAt(i + 1);
        if (next === '[') {
          var key = data.charAt(i + 2);
          if (key === 'A') {
            if (st.hist > 0) { st.hist--; setLine(st.history[st.hist] || '', 0); }
            i += 2; continue;
          }
          if (key === 'B') {
            if (st.hist < st.history.length - 1) { st.hist++; setLine(st.history[st.hist] || '', 0); }
            else { st.hist = st.history.length; setLine('', 0); }
            i += 2; continue;
          }
          if (key === 'D') { setLine(st.line, st.cursor - 1); i += 2; continue; }
          if (key === 'C') { setLine(st.line, st.cursor + 1); i += 2; continue; }
          i += 2; continue;
        }
        i += 1; continue;
      }
      if (code < 32) continue;
      var ch = data.charAt(i);
      if (st.cursor === st.line.length) {
        emit(ch);
        st.line += ch;
        st.cursor = st.line.length;
      } else {
        setLine(st.line.slice(0, st.cursor) + ch + st.line.slice(st.cursor), st.cursor + 1);
      }
      if (st.input) st.input.value = st.line;
    }
  }

  function ensureStyles() {
    if (!document.querySelector('link[data-dsh-device-term-css]')) {
      var link = document.createElement('link');
      link.rel = 'stylesheet'; link.href = BASE + '/device-terminal/xterm.css';
      link.setAttribute('data-dsh-device-term-css', '1');
      document.head.appendChild(link);
    }
  }
  function loadScript(src, done) {
    var script = document.createElement('script');
    script.src = src; script.onload = done; script.onerror = done;
    document.head.appendChild(script);
  }

  function buildFallback(host) {
    var pre = document.createElement('pre');
    pre.style.cssText = 'flex:1;margin:0;padding:12px;overflow:auto;white-space:pre-wrap;color:#e6e6e6;font:13px/1.5 monospace;';
    var row = document.createElement('div');
    row.style.cssText = 'display:flex;border-top:1px solid rgba(255,255,255,.12);';
    var input = document.createElement('input');
    input.type = 'text'; input.setAttribute('aria-label', '设备终端命令输入');
    input.style.cssText = 'flex:1;background:transparent;border:0;outline:0;color:#e6e6e6;padding:10px 12px;font:13px monospace;';
    input.addEventListener('keydown', function (e) {
      if (e.key !== 'Enter') return;
      e.preventDefault();
      var command = input.value;
      input.value = '';
      emit(promptText() + command + '\r\n');
      runCommand(command);
    });
    row.appendChild(input); host.appendChild(pre); host.appendChild(row);
    st.fallback = pre; st.input = input;
    emit('\x1b[1;36mDSH 设备终端\x1b[0m\r\n');
    deviceExec('pwd', '').then(function (r) {
      st.home = (r.stdout || '').trim() || '';
      st.cwd = st.home; prompt();
    }).catch(function () { prompt(); });
  }

  function buildXterm(host) {
    if (st.closing) return;
    var term = new window.Terminal({
      cursorBlink: true, fontSize: 13, fontFamily: 'ui-monospace, Menlo, Consolas, monospace',
      scrollback: 2000, minimumContrastRatio: 4.5,
      theme: { background: '#12141a', foreground: '#e6e6e6', cursor: '#7ee787' },
    });
    if (typeof window.FitAddon === 'function') {
      st.fit = new window.FitAddon();
      term.loadAddon(st.fit);
    }
    term.open(host);
    if (st.fit) { try { st.fit.fit(); } catch (e) { /* 容器尚未布局时忽略，resize 事件会重试 */ } }
    st.term = term;
    term.onData(function (d) { if (st.streamReady) onStreamData(d); else onData(d); });
    st.resize = function () { if (st.fit && !st.closing) { try { st.fit.fit(); } catch (e) {} } };
    window.addEventListener('resize', st.resize);
    // 优先连真 shell 流；连接/握手失败由 fallbackToPanel() 降级到单条 RPC 命令面板。
    if (!startStream()) fallbackToPanel();
  }

  function close() {
    st.closing = true;
    if (st.promptTimer) { clearTimeout(st.promptTimer); st.promptTimer = null; }
    var ws = st.streamWs; st.streamWs = null;
    if (ws) {
      try { if (ws.readyState === 1) ws.send(JSON.stringify({ type: 'close' })); } catch (e) {}
      try { ws.close(); } catch (e) {}
    }
    st.streamReady = false; st.streamSid = ''; st.streamTried = false;
    if (st.resize) { window.removeEventListener('resize', st.resize); st.resize = null; }
    if (st.term) { try { st.term.dispose(); } catch (e) {} st.term = null; }
    var overlay = document.getElementById(OVERLAY);
    if (overlay && overlay.parentNode) overlay.parentNode.removeChild(overlay);
    st.fallback = null; st.input = null; st.fit = null; st.busy = false;
    st.titleEl = null;
    st.line = ''; st.cursor = 0; st.closing = false;
  }

  function open() {
    var existing = document.getElementById(OVERLAY);
    if (existing) { if (st.term) st.term.focus(); else if (st.input) st.input.focus(); return; }
    var guardToast = document.querySelector('[data-dsh-terminal-guard-toast]');
    if (guardToast && guardToast.parentNode) guardToast.parentNode.removeChild(guardToast);

    var overlay = document.createElement('div');
    overlay.id = OVERLAY;
    overlay.setAttribute('data-dsh-device-terminal', '1');
    overlay.style.cssText = 'position:fixed;inset:0;z-index:2147483000;display:flex;align-items:center;justify-content:center;background:rgba(0,0,0,.62);padding:16px;box-sizing:border-box;';
    var panel = document.createElement('div');
    panel.style.cssText = 'width:min(860px,100%);height:min(560px,calc(100vh - 32px));display:flex;flex-direction:column;background:#12141a;color:#e6e6e6;border:1px solid rgba(255,255,255,.16);border-radius:12px;overflow:hidden;box-shadow:0 18px 60px rgba(0,0,0,.45);';
    var header = document.createElement('div');
    header.style.cssText = 'display:flex;align-items:center;gap:10px;padding:10px 14px;border-bottom:1px solid rgba(255,255,255,.12);font:600 14px/1.4 system-ui,sans-serif;';
    var title = document.createElement('span');
    title.textContent = '设备终端 · 连接中…';
    st.titleEl = title;
    header.appendChild(title);
    var spacer = document.createElement('span'); spacer.style.flex = '1'; header.appendChild(spacer);
    var closeButton = document.createElement('button');
    closeButton.type = 'button'; closeButton.textContent = '×';
    closeButton.setAttribute('aria-label', '关闭设备终端');
    closeButton.style.cssText = 'background:transparent;border:0;color:#e6e6e6;font-size:22px;line-height:1;cursor:pointer;padding:0 6px;';
    closeButton.addEventListener('click', close);
    header.appendChild(closeButton);
    var body = document.createElement('div');
    body.style.cssText = 'flex:1;min-height:0;background:#12141a;display:flex;flex-direction:column;';
    panel.appendChild(header); panel.appendChild(body);
    overlay.appendChild(panel); overlay.addEventListener('click', function (e) { if (e.target === overlay) close(); });
    (document.body || document.documentElement).appendChild(overlay);

    ensureStyles();
    var boot = function () {
      if (typeof window.Terminal === 'function') buildXterm(body);
      else buildFallback(body);
    };
    if (typeof window.Terminal === 'function') {
      if (typeof window.FitAddon === 'function') boot();
      else loadScript(BASE + '/device-terminal/addon-fit.js', boot);
    } else {
      loadScript(BASE + '/device-terminal/xterm.js', function () {
        if (typeof window.FitAddon === 'function') boot();
        else loadScript(BASE + '/device-terminal/addon-fit.js', boot);
      });
    }
  }

  function onPointer(e) {
    var target = e.target;
    var button = target && target.closest ? target.closest('button,[role="button"]') : null;
    if (!isNewTerminalButton(button)) return;
    e.preventDefault(); e.stopPropagation();
    if (e.stopImmediatePropagation) e.stopImmediatePropagation();
    if (e.type === 'click') open();
  }

  document.addEventListener('pointerdown', onPointer, { capture: true, passive: false });
  document.addEventListener('click', onPointer, { capture: true, passive: false });
})();
""".trimIndent()
}
