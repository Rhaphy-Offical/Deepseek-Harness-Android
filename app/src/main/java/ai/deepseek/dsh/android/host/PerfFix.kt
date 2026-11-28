package ai.deepseek.dsh.android.host

/**
 * 按钮响应性能支撑脚本（纯 JS 注入，零新依赖，零功能删减）。
 *
 * 背景（见 android/_tools/perf/BASELINE.md / RESULT.md）：
 * - 真机 CPU profile 显示点击后 0.4~0.5s 花在样式重算，JS 执行只有 ~0.06s。
 *   主要来源是 DSH 自带插件管理器页面的 header `measure()`：clone 整个 header、
 *   插回 body、两轮 getBoundingClientRect 强制同步布局；其次是 DockKit 的 gBCR 测量。
 * - 实测把 window.MutationObserver 全局替换为共享节流包装后，新会话点击的
 *   点击→DOM 更新从 24ms 退化到 180~220ms（DOM 生成型 observer 被延后 100ms），
 *   因此**不再全局替换构造函数**。共享调度器只以显式 API 暴露，供
 *   UiLayoutFix / DSH 侧按需接入（见 RESULT.md 的"需配合"部分）。
 *
 * 本脚本保留两项无回归的改动：
 * 1. CSS containment：把插件页测量克隆体的布局/样式失效限制在自身子树，
 *    降低 gBCR 触发的全文档重排成本（探针规则仅为旧 APK 兼容保留）。
 * 2. `window.__DSH_SHARED_OBSERVER__`：rAF 合并 + 100ms trailing debounce + Set 去重 +
 *    120ms maxWait 防饥饿的单一调度器；`observeMutations/observeSize` 供其它注入脚本
 *    复用，避免各脚本各建 observer、各自排程。默认不改变任何既有 observer 的行为。
 *
 * 接入：由 [InjectedScripts.ALL] 在 UiLayoutFix 之前拼接，脚本自身幂等。
 */
object PerfFix {

    const val SCRIPT = """
(function(){
  if (window.__DSH_PERF_FIX_INSTALLED__) return;
  window.__DSH_PERF_FIX_INSTALLED__ = true;

  // ---------- 1) CSS containment：缩小强制布局/样式重算范围 ----------
  try {
    var css = document.createElement('style');
    css.setAttribute('data-dsh-perf-fix', '1');
    css.textContent =
      '[data-measuring]{contain:layout style;}' +        // 插件页测量克隆体
      '[data-dsh-uifix-probe]{contain:layout style;}';   // UiLayoutFix 原点探针
    (document.head || document.documentElement).appendChild(css);
  } catch (e) { /* CSS 注入失败不影响桥能力 */ }

  // ---------- 2) 单一共享 observer 调度器（显式 API，不全局替换构造函数） ----------
  var pending = new Set();
  var jobs = new Map();
  var rafId = 0, timerId = 0, firstAt = 0, uid = 0;
  var stat = { scheduled: 0, coalesced: 0, flushes: 0, maxBatch: 0 };

  function mergeRecords(target, incoming) {
    if (!Array.isArray(target) || !Array.isArray(incoming)) return;
    for (var i = 0; i < incoming.length && target.length < 64; i++) target.push(incoming[i]);
  }
  function schedule() {
    var now = Date.now();
    if (!firstAt) firstAt = now;
    var wait = Math.max(0, 100 - (now - firstAt));
    if (now - firstAt > 120) wait = 0; // 防饥饿：连续触发也不能无限延后
    if (timerId) clearTimeout(timerId);
    timerId = setTimeout(function(){
      timerId = 0;
      if (!rafId) rafId = requestAnimationFrame(flush);
    }, wait);
  }
  function flush() {
    rafId = 0;
    firstAt = 0;
    var keys = Array.from(pending);
    pending.clear();
    stat.flushes++;
    for (var i = 0; i < keys.length; i++) {
      var job = jobs.get(keys[i]);
      jobs.delete(keys[i]);
      if (!job) continue;
      try { job.fn(job.arg, job.obs); }
      catch (e) { console.error('[DSH PerfFix] observer callback failed', e); }
    }
  }
  function enqueue(key, fn, arg, obs) {
    stat.scheduled++;
    var job = jobs.get(key);
    if (job) {
      stat.coalesced++;
      mergeRecords(job.arg, arg);
    } else {
      jobs.set(key, { fn: fn, arg: arg, obs: obs });
      pending.add(key);
    }
    stat.maxBatch = Math.max(stat.maxBatch, pending.size);
    schedule();
  }
  function wrap(Native, isSize) {
    // 平台缺少对应 observer 构造器时降级为 no-op，不能让调用方的后续注册中断。
    if (typeof Native !== 'function') {
      return function () {
        return {
          observe: function () {}, unobserve: function () {}, disconnect: function () {},
          takeRecords: isSize ? undefined : function () { return []; }
        };
      };
    }
    return function (cb) {
      if (typeof cb !== 'function') throw new TypeError('observer callback required');
      var facade = this;
      facade.__dshPerfKey = (isSize ? 'ro' : 'mo') + (++uid);
      var real = new Native(function(records, obs){
        enqueue(facade.__dshPerfKey, cb, Array.prototype.slice.call(records), obs);
      });
      facade.observe = function(target, options){
        if (isSize) real.observe(target); else real.observe(target, options);
        return facade;
      };
      if (isSize) facade.unobserve = function(target){ real.unobserve(target); };
      facade.disconnect = function(){
        real.disconnect();
        jobs.delete(facade.__dshPerfKey);
        pending.delete(facade.__dshPerfKey);
      };
      facade.takeRecords = isSize ? undefined : function(){ return real.takeRecords(); };
      return facade;
    };
  }

  window.__DSH_SHARED_OBSERVER__ = {
    stats: stat,
    /** 显式复用：返回由共享调度器驱动的 observer facade。 */
    observeMutations: function(target, options, cb) {
      var o = wrap(window.MutationObserver || window.WebKitMutationObserver, false).call({}, cb);
      o.observe(target, options);
      return o;
    },
    observeSize: function(target, cb) {
      var o = wrap(window.ResizeObserver, true).call({}, cb);
      o.observe(target);
      return o;
    }
  };
})();
"""
}
