/*
 * Presentation layer additions for the reused Chinai3 UI (desktop).
 *
 * What it does:
 *  1. Every N tool calls are folded into one collapsible row (N is configurable),
 *     so a long run does not bury the conversation in one-line-per-call noise.
 *  2. When a turn finishes, the whole thing collapses into a single row.
 *  3. A live status line above the composer says what is happening right now.
 *  4. Menu toggles for 深度思考 / 操作过程 / 完成后折叠.
 *  5. If a turn dies on a retryable error, "继续" is sent automatically.
 *
 * A separate file rather than a patch to app.js so the desktop UI stays the
 * untouched source of truth. Everything is additive.
 *
 * The script is driven by a MutationObserver, so every DOM write here MUST be
 * idempotent — writing a value that is already there re-triggers the observer
 * and can starve the event loop. Class changes go through setClass().
 */
(function () {
  "use strict";

  var PATH_STEPS = 4;   // recent navigational steps shown in the status line
  var MAX_AUTO = 2;     // automatic "继续" attempts per turn

  /** 展开操作过程: start every folded row open instead of collapsed. */
  var expandSteps = false;

  /** 完成后折叠过程: collapse the whole finished turn into one row. */
  var autoCollapse = true;

  // ---------------------------------------------------------------- helpers

  function fmtSec(ms) {
    if (!ms || ms < 0) return "";
    if (ms < 10000) return (ms / 1000).toFixed(1) + "s";
    if (ms < 60000) return Math.round(ms / 1000) + "s";
    var m = Math.floor(ms / 60000);
    var s = Math.round((ms % 60000) / 1000);
    return m + "m" + (s ? " " + s + "s" : "");
  }

  function clip(s, n) {
    s = String(s == null ? "" : s).replace(/\s+/g, " ").trim();
    return s.length > n ? s.slice(0, n - 1) + "…" : s;
  }

  function arg(seg, key) {
    var i = seg && seg.input;
    if (!i || typeof i !== "object") return "";
    var v = i[key];
    return v == null ? "" : String(v);
  }

  /**
   * Toggles a class only when it actually changes.
   *
   * Not cosmetic: the MutationObserver below would otherwise fire on this
   * script's own writes, which re-runs scan(), which writes again — a
   * self-feeding loop that starves the event loop.
   */
  function setClass(node, name, on) {
    if (!node || !node.classList) return;
    if (on) {
      if (!node.classList.contains(name)) node.classList.add(name);
    } else if (node.classList.contains(name)) {
      node.classList.remove(name);
    }
  }

  /** A single tool call, described in the user's terms. */
  function describe(seg) {
    var t = String((seg && seg.tool) || "");
    switch (t) {
      case "launchApp": return "打开「" + clip(arg(seg, "app") || arg(seg, "pkg"), 16) + "」";
      case "tapText": return "点击「" + clip(arg(seg, "text"), 16) + "」";
      case "tap": return "点击 (" + arg(seg, "x") + "," + arg(seg, "y") + ")";
      case "typeText": return "输入「" + clip(arg(seg, "text"), 16) + "」";
      case "swipe": return "滑动";
      case "scroll": return "滚动" + (arg(seg, "direction") ? " " + arg(seg, "direction") : "");
      case "longPress": return "长按";
      case "press": return "按键 " + arg(seg, "key");
      case "readScreen": return "读屏";
      case "look": return "截屏";
      case "wait": return "等待";
      case "openUrl": return "打开网页";
      case "webSearch": return "搜索「" + clip(arg(seg, "query"), 16) + "」";
      case "fetchUrl": return "抓取网页";
      case "remember": return "记住一条";
      case "forget": return "忘记一条";
      case "readFile": case "writeFile": case "appendFile":
        return "读写 " + clip(arg(seg, "path"), 20);
      case "listDir": case "mkdir": case "deleteFile": case "renameFile": case "copyFile":
        return "整理文件";
      default: return t || "操作";
    }
  }

  /** Only steps that say WHERE the agent went; used for the status path. */
  function navStep(seg) {
    var t = String((seg && seg.tool) || "");
    if (t === "launchApp") return clip(arg(seg, "app") || arg(seg, "pkg"), 12);
    if (t === "tapText") return clip(arg(seg, "text"), 12);
    if (t === "typeText") return "“" + clip(arg(seg, "text"), 12) + "”";
    if (t === "press") return clip(arg(seg, "key"), 8);
    if (t === "openUrl") return clip(arg(seg, "url").replace(/^https?:\/\//, ""), 16);
    if (t === "webSearch") return "搜索:" + clip(arg(seg, "query"), 14);
    return "";
  }

  function stepish(n) {
    return !!n && !!n.classList && (
      n.classList.contains("step") ||
      n.classList.contains("fold") ||
      n.classList.contains("turn-log")
    );
  }

  /** The rotating chevron that marks a collapsible row. */
  function marker() {
    var s = document.createElement("span");
    s.className = "fold-ic";
    s.innerHTML = '<svg class="icon"><use href="#i-chevron"/></svg>';
    return s;
  }

  /**
   * Wall-clock stamp for a segment, recorded the first time we see it.
   *
   * Written onto the segment object, which app.js keeps by reference inside
   * `messages` — so the stamp is saved with history and durations are just as
   * accurate after a reload as they were live.
   */
  function stamp(seg) {
    if (!seg || typeof seg !== "object") return;
    if (!seg.at) seg.at = Date.now();
  }

  function groupMs(segs) {
    if (!segs.length) return 0;
    var sum = segs.reduce(function (a, s) { return a + ((s && s.ms) || 0); }, 0);

    // Wall clock spans the model's thinking time between calls, which is most of
    // what the user actually waited for. It is only meaningful when the stamps
    // were recorded as the nodes ARRIVED — a conversation loaded from history
    // gets stamped all at once, which would read as ~0 elapsed. So take the
    // larger of the two: the tool-time sum is always true, and the observed span
    // wins only when it is genuinely bigger.
    var first = segs[0];
    var last = segs[segs.length - 1];
    var wall = 0;
    if (first && last && first.at && last.at && last.at > first.at) {
      wall = (last.at - first.at) + (first.ms || 0);
    }
    return Math.max(wall, sum);
  }

  /**
   * Map each direct child of `.body` back to its segment.
   *
   * Cannot be a plain index lookup: folding MOVES nodes out of `.body` into a
   * wrapper, so indices drift. Wrappers therefore record how many segments they
   * swallowed, and the walk advances past them.
   */
  function assignSegs(msgEl) {
    var body = msgEl.querySelector(".body");
    var segs = msgEl._segs || [];
    var map = new Map();
    if (!body) return map;
    var si = 0;
    Array.prototype.forEach.call(body.children, function (child) {
      if (child.classList && (child.classList.contains("fold") ||
                              child.classList.contains("turn-log"))) {
        si += child._segCount || 0;
        return;
      }
      // The usage chip is appended after the segments and is not one of them.
      if (child.classList && child.classList.contains("usage")) return;
      if (si < segs.length) map.set(child, segs[si]);
      si++;
    });
    return map;
  }

  // ----------------------------------------------------------- folding

  function unwrap(el) {
    var p = el.parentNode;
    if (!p) return;
    // MUST be the wrapper's OWN container. querySelector searches descendants,
    // and a .turn-log contains .fold elements each with a .fold-body — it would
    // grab a nested one, move someone else's children, then delete the wrapper.
    var container = null;
    for (var i = 0; i < el.children.length; i++) {
      var c = el.children[i];
      if (c.classList && (c.classList.contains("fold-body") ||
                          c.classList.contains("turn-log-body"))) {
        container = c;
        break;
      }
    }
    if (container) {
      while (container.firstChild) p.insertBefore(container.firstChild, el);
    }
    p.removeChild(el);
  }

  function unwrapAll(msgEl) {
    var body = msgEl.querySelector(".body");
    if (!body) return;
    ["turn-log", "fold"].forEach(function (cls) {
      Array.prototype.slice.call(body.querySelectorAll("." + cls))
        .forEach(function (el) { if (el.parentNode) unwrap(el); });
    });
  }

  /** Segments behind a set of nodes, de-duplicated, for totals. */
  function segsOf(nodes) {
    var out = [];
    nodes.forEach(function (n) {
      if (n._seg) { out.push(n._seg); return; }
      Array.prototype.slice.call(n.querySelectorAll(".step")).forEach(function (s) {
        if (s._seg) out.push(s._seg);
      });
    });
    return out;
  }

  /** Wraps an explicit list of nodes into one collapsible row. */
  function foldNodes(body, nodes, className, segs, labelText, bodyClass) {
    var anchor = nodes[0];
    var det = document.createElement("details");
    det.className = className;
    det._segCount = segs.length;
    // 「完成后折叠」生成的 turn-log 必须始终收起：否则用户把「思考/操作过程」
    // 设为展开后，autoCollapse 只是在外面套了一层默认展开的壳，看起来完全没折叠。
    if (expandSteps && className !== "turn-log") det.open = true;

    var sum = document.createElement("summary");
    sum.appendChild(marker());
    var lab = document.createElement("span");
    lab.className = "fold-label";
    lab.textContent = labelText;
    var meta = document.createElement("span");
    meta.className = "fold-meta";
    // segs.length 是时间线段数（think + tool + text），不是模型步数/工具数。
    // 显示真实工具调用数与思考段数，避免把 93 次工具 + 44 段思考误报成 140 步。
    var toolCount = 0;
    var thinkCount = 0;
    segs.forEach(function (s) {
      if (!s) return;
      if (s.type === "tool") toolCount++;
      else if (s.type === "think") thinkCount++;
    });
    var stats = [];
    if (toolCount) stats.push(toolCount + " 次工具");
    if (thinkCount) stats.push(thinkCount + " 段思考");
    if (!stats.length) stats.push(segs.length + " 段");
    meta.textContent = stats.join(" · ") + " · " + (fmtSec(groupMs(segs)) || "0s");
    sum.appendChild(lab);
    sum.appendChild(meta);
    det.appendChild(sum);

    var wrap = document.createElement("div");
    wrap.className = bodyClass;
    det.appendChild(wrap);

    body.insertBefore(det, anchor);
    nodes.forEach(function (n) { wrap.appendChild(n); });
    return det;
  }

  /**
   * 完成后折叠: {first step … last tool call} becomes one row.
   *
   * Any N-step chunks are unwrapped first, so a finished turn is exactly ONE
   * row holding the flat log — nesting "everything" inside "every 5" would just
   * add a level to click through.
   */
  function collapseTurn(msgEl, body) {
    Array.prototype.slice.call(body.querySelectorAll(".fold"))
      .forEach(function (el) { if (el.parentNode) unwrap(el); });
    if (body.querySelector(".turn-log")) return;

    var kids = Array.prototype.slice.call(body.children);
    var idx = [];
    kids.forEach(function (n, i) { if (stepish(n)) idx.push(i); });
    if (!idx.length) return;
    // 单步也折叠，但只在这个回合还有正文时这样做；只剩一个错误步骤时保持可见。
    var hasText = kids.some(function (n) {
      return n.classList && n.classList.contains("seg-text") && (n.textContent || "").trim();
    });
    if (idx.length < 2 && !hasText) return;

    var range = kids.slice(idx[0], idx[idx.length - 1] + 1);
    var segs = segsOf(range);
    if (!segs.length) return;
    if (segs.length < 2 && !hasText) return;
    foldNodes(body, range, "turn-log", segs, "操作过程", "turn-log-body");
  }

  function enhance(msgEl) {
    if (!msgEl || !msgEl._segs) return;
    var body = msgEl.querySelector(".body");
    if (!body) return;

    // Toggling a mode has to reshape what is ALREADY on screen, not only what
    // arrives next — so unwrap everything and rebuild under the new rules.
    var key = structureKey();
    if (msgEl._structure !== key) {
      unwrapAll(msgEl);
      msgEl._structure = key;
    }

    var map = assignSegs(msgEl);
    map.forEach(function (seg, node) {
      if (!node._seg) node._seg = seg;
      stamp(seg);
    });

    if (autoCollapse && !busy()) {
      collapseTurn(msgEl, body);
    }
  }

  function structureKey() {
    return autoCollapse ? "c1" : "c0";
  }

  // ------------------------------------------------------------ status line

  var statusEl = null;
  var turnStart = 0;
  var lastPath = "";

  function ensureStatus() {
    if (statusEl && statusEl.isConnected) return statusEl;
    var footer = document.getElementById("inputBar");
    if (!footer) return null;
    statusEl = document.createElement("div");
    statusEl.id = "androidStatus";
    statusEl.className = "android-status hidden";
    statusEl.innerHTML =
      '<span class="dot"></span><span class="s-path">就绪</span>' +
      '<span class="s-time"></span>';
    footer.insertBefore(statusEl, footer.firstChild);
    return statusEl;
  }

  function busy() {
    // 只看「当前对话」是否在跑。别的对话在后台运行时，新对话不应显示
    // “正在操作 / 已耗时”，否则会让人误以为这个新对话卡住了。
    if (typeof window.AaimCurrentRun === "function") {
      try { return !!window.AaimCurrentRun(); } catch (e) { }
    }
    var stop = document.getElementById("stopBtn");
    return !!stop && !stop.classList.contains("hidden");
  }

  function currentPath() {
    var list = document.getElementById("msgList");
    if (!list) return "";
    var msgs = list.querySelectorAll(".msg.assistant");
    for (var i = msgs.length - 1; i >= 0; i--) {
      var segs = msgs[i]._segs;
      if (!segs || !segs.length) continue;
      var tools = segs.filter(function (s) { return s && s.type === "tool"; });
      var steps = tools.map(navStep).filter(Boolean);
      if (steps.length) return steps.slice(-PATH_STEPS).join(" → ");
      if (tools.length) return describe(tools[tools.length - 1]);
      return "";
    }
    return "";
  }

  function refreshStatus() {
    var el = ensureStatus();
    if (!el) return;
    var run = (typeof window.AaimCurrentRun === "function") ? window.AaimCurrentRun() : null;
    if (run) { sawBusy = true; wasBusyForFold = true; }
    if (!run) {
      if (wasBusyForFold) { wasBusyForFold = false; setTimeout(scan, 0); }
      setClass(el, "hidden", true);
      turnStart = 0;
      lastPath = "";
      return;
    }
    // 用这一轮自己的开始时间；切走再切回来不会重新从 0 计时。
    var startedAt = (run && run.startedAt) ? run.startedAt : (turnStart || Date.now());
    turnStart = startedAt;
    var path = currentPath();
    if (path) lastPath = path;
    setClass(el, "hidden", false);
    el.querySelector(".s-path").textContent =
      lastPath ? "正在操作：" + lastPath : "正在思考…";
    el.querySelector(".s-time").textContent =
      "（已耗时 " + Math.round((Date.now() - startedAt) / 1000) + "s）";
  }

  // ---------------------------------------------------------- auto-continue

  /*
   * When a turn dies on an execution error, the user's next move is almost
   * always to type "继续". Do it for them — but only for errors a retry can
   * plausibly fix, and never more than MAX_AUTO times.
   */
  var autoCount = 0;
  var autoSending = false;

  /** Errors where "继续" is pointless — the user has to change something first. */
  var FATAL = [
    "配置未完成", "未配置 API Key", "模型尚未配置", "API Key", "Unauthorized",
    "401", "403",
    // 余额/额度类：重试多少次都还是同一个结果，只会白白多发几次请求
    // （以前没列进来，一轮对话结束后会连发两次「继续」，每次都弹余额不足）
    "Insuff",
    "insufficient",
    "Insufficient Balance",
    "insufficient_balance_error",
    "余额",
    "额度",
    "quota",
    "Quota",
    "exceeded your current quota",
    "billing",
    "402",
    "消息序列不合法",
    "未找到应用", "没有找到",
  ];

  function isFatal(raw) {
    for (var i = 0; i < FATAL.length; i++) {
      if (raw.indexOf(FATAL[i]) >= 0) return true;
    }
    return false;
  }

  /*
   * Whether the turn failed is a FACT the server reports (/api/turn/state), not
   * something read out of the answer text.
   *
   * It used to grep the assistant's prose for "出错". That meant a perfectly
   * normal answer like "如果题目出错了，那么我教你" was taken for a crash and the
   * app auto-sent 「继续」 — retrying a turn that had already succeeded. Model
   * prose cannot be evidence about the runtime.
   */
  var lastTurnSeq = 0;
  var autoCheckBusy = false;
  var autoCheckAt = 0;
  /*
   * Only a turn this page actually watched run can be auto-retried. Without
   * this, opening the app after an earlier failure would immediately resend
   * 「继续」 for something the user has long moved on from.
   */
  var sawBusy = false;
  var wasBusyForFold = false;

  function maybeAutoContinue() {
    if (busy()) return;
    if (typeof fetch !== "function") return;
    // scan() fires on every DOM mutation; a localhost GET per mutation would be
    // wasteful, and nothing changes faster than 1s anyway.
    var now = Date.now();
    if (autoCheckBusy || now - autoCheckAt < 900) return;
    autoCheckAt = now;
    autoCheckBusy = true;

    fetch("/api/turn/state").then(function (r) { return r.json(); }).then(function (d) {
      autoCheckBusy = false;
      if (!d || typeof d.seq !== "number") return;
      if (d.seq <= lastTurnSeq) return;
      lastTurnSeq = d.seq;

      if (!d.failed) { autoCount = 0; sawBusy = false; return; }
      if (!sawBusy) return;   // stale failure from before this page load
      sawBusy = false;

      var err = d.error || "";
      if (isFatal(err)) {
        notice("执行失败，且需要你先处理：" + err.slice(0, 60), 8000);
        return;
      }
      if (autoCount >= MAX_AUTO) {
        notice("已连续自动重试 " + MAX_AUTO + " 次，仍失败，请手动处理", 6000);
        return;
      }

      var input = document.getElementById("input");
      var send = document.getElementById("sendBtn");
      if (!input || !send) return;

      autoCount++;
      autoSending = true;
      input.value = "继续";
      // Let app.js see the value before the click handler reads it.
      setTimeout(function () {
        try { send.click(); } finally { autoSending = false; }
      }, 0);
      notice("执行失败，已自动发送「继续」（" + autoCount + "/" + MAX_AUTO + "）", 6000);
    }).catch(function () {
      autoCheckBusy = false;
    });
  }

  /** Transient banner in the status row. */
  var noticeTimer = 0;
  function notice(text, ms) {
    var el = ensureStatus();
    if (!el) return;
    setClass(el, "hidden", false);
    el.querySelector(".s-path").textContent = text;
    el.querySelector(".s-time").textContent = "";
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(function () {
      if (!busy()) setClass(el, "hidden", true);
    }, ms || 4000);
  }

  /** A manual send starts a fresh auto-continue budget. */
  function watchSend() {
    var send = document.getElementById("sendBtn");
    if (!send || send._androidWatched) return;
    send._androidWatched = true;
    send.addEventListener("click", function () {
      if (!autoSending) { autoCount = 0; }
    }, true);
  }

  // 桌面版回形针直接打开文件选择器（没有拍照菜单）。

  // ------------------------------------------------------------- menu items

  /** fetch is absent in some embedded contexts and throws synchronously. */
  function postConfig(body) {
    try {
      if (typeof fetch !== "function") return;
      fetch("/api/config", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body),
      }).catch(function () {});
    } catch (e) { /* config persistence is best-effort */ }
  }

  function getConfig() {
    try {
      if (typeof fetch !== "function") return Promise.resolve(null);
      return fetch("/api/config").then(function (r) { return r.json(); });
    } catch (e) {
      return Promise.resolve(null);
    }
  }

  /** Drop every message's cached structure so the next scan rebuilds it. */
  function rebuildAll() {
    var list = document.getElementById("msgList");
    if (!list) return;
    Array.prototype.forEach.call(list.querySelectorAll(".msg.assistant"), function (m) {
      m._structure = null;
    });
    scan();
  }

  /** Adds a persisted on/off item to the ⋯ menu. */
  function addMenuToggle(id, icon, labelFor, titleFor, configKey, initial, onChange, reshape) {
    // 这些是"显示"类选项，必须放进「显示」分组里。
    // 以前直接 appendChild 到 moreMenu 末尾，会掉在「退出 Aaim」后面，
    // 分类看起来驴头不对马嘴。
    var menu = document.getElementById("moreDynGroup") || document.getElementById("moreMenu");
    if (!menu || document.getElementById(id)) return;
    var btn = document.createElement("button");
    btn.className = "more-item";
    btn.id = id;
    btn.setAttribute("role", "menuitem");
    var lab = document.createElement("span");
    btn.innerHTML = '<svg class="icon"><use href="#' + icon + '"/></svg>';
    btn.appendChild(lab);
    menu.appendChild(btn);

    var on = !!initial;
    function render() {
      lab.textContent = labelFor(on);
      btn.title = titleFor(on);
    }
    render();

    btn.addEventListener("click", function (e) {
      e.stopPropagation();
      on = !on;
      render();
      postConfig((function () { var o = {}; o[configKey] = on; return o; })());
      if (typeof onChange === "function") onChange(on);
      if (reshape) rebuildAll();
      if (typeof toast === "function") toast(titleFor(on));
    });

    getConfig().then(function (d) {
      if (d && typeof d[configKey] === "boolean") {
        on = d[configKey];
        render();
        if (typeof onChange === "function") onChange(on);
        if (reshape) rebuildAll();
      }
    }).catch(function () {});
  }

  /** Adds a persisted value-cycling item to the ⋯ menu. */
  function addMenuCycle(id, icon, values, labelFor, titleFor, configKey, initial, onChange, resolveInitial) {
    var menu = document.getElementById("moreDynGroup") || document.getElementById("moreMenu");
    if (!menu || document.getElementById(id)) return;
    var btn = document.createElement("button");
    btn.className = "more-item";
    btn.id = id;
    btn.setAttribute("role", "menuitem");
    var lab = document.createElement("span");
    btn.innerHTML = '<svg class="icon"><use href="#' + icon + '"/></svg>';
    btn.appendChild(lab);
    menu.appendChild(btn);

    var idx = Math.max(0, values.indexOf(initial));
    function render() {
      lab.textContent = labelFor(values[idx]);
      btn.title = titleFor(values[idx]);
    }
    render();

    btn.addEventListener("click", function (e) {
      e.stopPropagation();
      idx = (idx + 1) % values.length;
      render();
      var o = {}; o[configKey] = values[idx];
      postConfig(o);
      if (typeof onChange === "function") onChange(values[idx]);
      rebuildAll();
      if (typeof toast === "function") toast(titleFor(values[idx]));
    });

    getConfig().then(function (d) {
      var cur = d ? d[configKey] : null;
      if ((cur === undefined || cur === null) && typeof resolveInitial === "function") {
        cur = resolveInitial(d || {});
      }
      if (cur !== undefined && cur !== null) {
        var at = values.indexOf(cur);
        if (at >= 0) {
          idx = at;
          render();
          if (typeof onChange === "function") onChange(values[idx]);
          rebuildAll();
        }
      }
    }).catch(function () {});
  }

  /*
   * 深度思考 needs two things to be true before the user sees anything: the
   * server must ask the model to reason AND to return that reasoning
   * (reasoningEffort + returnThinking), and AgentRuntime emits it as aim_think,
   * which the reused UI renders as a 思考 box.
   */
  function initDeepThink() {
    var label = { off: "关", low: "低", medium: "中", high: "高" };
    var desc = {
      off: "不做额外推理，回答最快（思考过程也不显示）",
      low: "少量推理，适合日常问答，通常几秒",
      medium: "中等推理，速度和质量的折中",
      high: "深度推理，复杂任务用；简单问题也可能想几十秒",
    };
    addMenuCycle(
      "androidDeepThink",
      "i-sparkle",
      // 从高往下降：点一下就是“降一档”，不用先绕过关/低。
      ["high", "medium", "low", "off"],
      function (v) { return "思考程度：" + (label[v] || v); },
      function (v) { return desc[v] || ""; },
      "think_level",
      "medium",
      null,
      function (d) { return d.think_level || "medium"; },
    );
  }

  /** 操作过程：折叠/展开 new rows. */
  function initExpandSteps() {
    addMenuToggle(
      "androidExpandSteps",
      "i-layers",
      function (on) { return "操作过程：" + (on ? "展开" : "折叠"); },
      function (on) {
        return on
          ? "已开启：折叠行默认展开，直接看到每一步"
          : "已折叠：折叠行只占一行，点击才展开";
      },
      "expand_steps",
      false,
      function (on) { expandSteps = on; },
      true,
    );
  }

  /** 完成后折叠过程：一轮结束后整段收成一行。 */
  function initAutoCollapseToggle() {
    addMenuToggle(
      "androidAutoCollapse",
      "i-collapse",
      function (on) { return "完成后折叠：" + (on ? "开" : "关"); },
      function (on) {
        return on
          ? "已开启：AI 干完一轮后，从第一个动作到最后一次工具调用自动收起"
          : "已关闭：操作过程一直展开着";
      },
      "auto_collapse",
      true,
      function (on) { autoCollapse = on; },
      true,
    );
  }

  // -------------------------------------------------------------- observers


  /* ================= 收藏按钮的 fkey 同步（Android 修正） ================= */

  /*
   * app.js 只在 msgEl() 创建消息时算一次 fkey：favKey(role, content)。
   *
   * 但助手消息是**先建空元素再流式填内容**的（addMsg("assistant","") →
   * updateMsg/setSegs 只改 dataset.raw），fkey 从来没跟着更新。所以每一条助手
   * 消息的 fkey 都是 favKey("assistant","") ——**完全相同**。
   *
   * 结果：收藏其中一条，favSet 里那个 key 会命中所有助手消息的收藏按钮，
   * 于是所有对话框的星标一起点亮。这里在每次扫描时把 fkey 重新对齐到当前正文。
   *
   * 注：桌面版 app.js 也有同样的问题（updateMsg/setSegs 不改 dataset.fkey），
   * 这里放在 Android 展示层修，是为了让 web-src 保持"上游原样、可随时同步"。
   */
  function syncFavKey(msg) {
    if (typeof favKey !== "function") return;
    var role = msg.dataset.role || "";
    var raw = msg.dataset.raw || "";
    var key = favKey(role, raw);
    if (!key) return;
    // 只写属性，不写 childList —— MutationObserver 不监听 attributes，
    // 所以这里不会自激。
    if (msg.dataset.fkey !== key) msg.dataset.fkey = key;
    var b = msg.querySelector(".act-btn.fav");
    if (!b) return;
    if (typeof favSet === "undefined") return;
    var on = favSet.has(key);
    setClass(b, "on", on);
    b.title = on ? "已收藏" : "收藏";
  }


  /* ================= 复制增强：复制代码 / 选中文字 ================= */

  /**
   * 每个代码块右上角一个「复制」。
   *
   * 桌面版靠拖选+右键；长按选中一段代码再复制很笨拙，而整条回答的复制
   * 按钮会把解释文字一起复制走。所以给每个 <pre> 单独一个按钮。
   */
  function decorateCodeBlocks() {
    var list = document.getElementById("msgList");
    if (!list) return;
    Array.prototype.forEach.call(list.querySelectorAll(".msg .body pre"), function (pre) {
      if (pre.dataset.copyBtn === "1") return;
      pre.dataset.copyBtn = "1";
      var btn = document.createElement("button");
      btn.type = "button";
      btn.className = "code-copy";
      btn.textContent = "复制";
      btn.addEventListener("click", function (e) {
        e.stopPropagation();
        var code = pre.querySelector("code");
        var text = code ? code.textContent : pre.textContent;
        copyPlain(text || "");
      });
      pre.appendChild(btn);
    });
  }

  function copyPlain(text) {
    if (!text) return;
    if (typeof copyText === "function") {
      try { copyText(text); return; } catch (e) { /* 退回后端剪贴板 */ }
    }
    try {
      fetch("/api/clipboard/set", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ text: text }),
      }).then(function () {
        if (typeof toast === "function") toast("已复制");
      }).catch(function () {});
    } catch (e) { /* 复制失败不该打断阅读 */ }
  }

  /**
   * 让长按能选中文字。
   *
   * app.js 在 document 冒泡阶段对 contextmenu 一律 preventDefault（桌面版为了
   * 屏蔽右键菜单）。在 WebView 里，长按正是选中文字/弹出复制菜单的入口，被拦掉
   * 之后就「长按没反应」。这里在捕获阶段截住消息正文上的 contextmenu，
   * 让它根本到不了 app.js 的那个监听器。
   */
  function initTextSelection() {
    return; // 桌面版用系统选择/右键复制
    if (document._androidSelection) return;
    document._androidSelection = true;
    document.addEventListener("contextmenu", function (e) {
      var t = e.target;
      if (t && t.closest && t.closest(".msg .body")) {
        e.stopPropagation();   // 不 preventDefault：把默认行为留还给 WebView
      }
    }, true);
  }


  /* ================= 输入与弹窗行为 ================= */

  /**
   * Enter 换行，只有发送按钮才发送。
   *
   * app.js 的输入框监听是桌面习惯：Enter 直接发送。软键盘上按 Enter 多数
   * 时候只是想换行，结果半句话就发了出去。这里在**捕获阶段**（document）截住，
   * 让事件到不了 app.js 的处理器，同时**不 preventDefault**，浏览器照常插入换行。
   * Ctrl/⌘+Enter 仍然发送，留一个快捷方式。
   */
  function initEnterNewline() {
    // 桌面版：Enter 直接发送（app.js 已绑定），不要改写成换行。
    return;
    if (document._androidEnter) return;
    document._androidEnter = true;
    document.addEventListener("keydown", function (e) {
      if (e.key !== "Enter") return;
      var t = e.target;
      if (!t || t.id !== "input") return;
      if (e.isComposing) return;             // 输入法正在选词，Enter 是"确认候选"
      if (e.ctrlKey || e.metaKey) return;    // Ctrl+Enter = 发送
      e.stopPropagation();
    }, true);
  }

  /**
   * 点空白不关闭弹层。
   *
   * 桌面版把「点背景关闭」当便利，但在滚动/点按时很容易误触，
   * 尤其是模型/API 面板这种填了一半的表单。捕获阶段拦掉背景点击，
   * 弹层只能用它自己的 × / 完成 / 取消 关闭。
   */
  function initModalBackdropGuard() {
    return; // 桌面版保留点背景关闭
    if (document._androidBackdrop) return;
    document._androidBackdrop = true;
    document.addEventListener("click", function (e) {
      var t = e.target;
      if (!t || !t.classList) return;
      if (t.classList.contains("modal-back") || t.classList.contains("modal-mask")) {
        e.stopPropagation();
      }
    }, true);
  }

  /** 侧栏开合（存在 app.js 的 config 里，所以调它的函数而不是自己记状态）。 */
  function setSidebar(open) {
    if (typeof config === "undefined" || typeof updateSidebar !== "function") return;
    if (!!config.sidebar_open === !!open) return;
    config.sidebar_open = !!open;
    updateSidebar();
    if (typeof persistConfig === "function") persistConfig();
  }

  /**
   * 左边缘右滑打开侧栏，侧栏上左滑关闭。
   *
   * 起点：屏幕**左半边**任意位置都能起手（不是贴边 20dp）。
   * 贴边会被 Android 手势导航的「返回」抢走，所以从更里面开始；范围给大一点，
   * 手指不用精确找边缘。代码块是横向滚动区，起点落在 <pre> 里就不接管。
   * 只有横向位移明显大于纵向时才判定，避免和上下滚动打架。
   */
  function initSidebarSwipe() {
    return; // 桌面版没有手势返回
    if (document._androidSwipe) return;
    document._androidSwipe = true;
    var sx = 0, sy = 0, tracking = false, decided = false, openAtStart = false;

    document.addEventListener("touchstart", function (e) {
      if (!e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      var open = !!(typeof config !== "undefined" && config.sidebar_open);
      if (open) {
        var side = document.getElementById("sidebar");
        if (!side || !(e.target === side || (side.contains && side.contains(e.target)))) return;
      } else {
        var edge = Math.round((window.innerWidth || 400) * 0.5);
        if (t.clientX > edge) return;
        // 代码块自己横向滚动，别抢它的手势。
        if (e.target && e.target.closest && e.target.closest("pre")) return;
      }
      sx = t.clientX; sy = t.clientY;
      tracking = true; decided = false; openAtStart = open;
    }, { passive: true });

    document.addEventListener("touchmove", function (e) {
      if (!tracking || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      var dx = t.clientX - sx, dy = t.clientY - sy;
      if (!decided) {
        if (Math.abs(dx) < 10 && Math.abs(dy) < 10) return;
        if (Math.abs(dy) > Math.abs(dx) * 1.2) { tracking = false; return; }  // 纵向=滚动
        decided = true;
      }
      if (!openAtStart && dx > 56) { tracking = false; setSidebar(true); }
      else if (openAtStart && dx < -56) { tracking = false; setSidebar(false); }
    }, { passive: true });

    var end = function () { tracking = false; };
    document.addEventListener("touchend", end, { passive: true });
    document.addEventListener("touchcancel", end, { passive: true });
  }


  /* ================= 悬浮窗消息同步（桌面版未启用） ================= */

  /*
   * 悬浮小窗和主界面是两个 WebView，各自维护自己的 transcript。主界面每次
   * 发完整历史给服务端，小窗只发一句——所以服务端存了一份共享转录，带 origin。
   *
   * 这里只回灌 origin === "mini" 的条目：主界面自己发的不需要重复插入。
   * 首次轮询只取基线（不插入），避免把上一次会话的旧消息倒进新对话。
   */
  var miniSeq = 0;
  var miniBaselineDone = false;
  var miniPolling = false;

  function syncMiniMessages() {
    return; // 桌面版没有悬浮窗
    if (miniPolling || typeof fetch !== "function") return;
    miniPolling = true;
    fetch("/api/live/transcript?since=" + miniSeq, { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        miniPolling = false;
        if (!d) return;
        if (!miniBaselineDone) {
          miniBaselineDone = true;
          miniSeq = d.last || 0;
          return;
        }
        var entries = d.entries || [];
        entries.forEach(function (e) {
          var seq = e && e.seq ? e.seq : 0;
          if (seq <= miniSeq) return;
          miniSeq = seq;
          if (e.origin !== "mini") return;   // 主界面自己发的不回灌
          try {
            var role = e.role === "user" ? "user" : "assistant";
            var text = e.content || "";
            if (!text) return;
            if (typeof addMessage === "function") addMessage(role, text);
            if (typeof messages !== "undefined") messages.push({ role: role, content: text });
          } catch (err) { /* 同步失败不该打断聊天 */ }
        });
      })
      .catch(function () { miniPolling = false; });
  }


  /* ================= 刷新后接回正在跑的回合 ================= */

  /*
   * 页面消费的是一次性的流式响应：刷新/重开 = 断开，正在输出的半截内容就没了，
   * 而且用户会以为 AI 也停了。
   *
   * 服务端把本轮的原始流留了一份（/api/turn/state 的 partial），这里在页面加载后：
   *  1. 先把服务端的共享转录整个铺回来（对话本身不该因刷新而消失）；
   *  2. 如果还有回合在跑，按 partial 重新渲染，并持续跟着刷新；
   *  3. 回合结束时收尾，把它并入 messages。
   */
  var restoreEl = null;
  var restoreSig = 0;
  var restoreDone = false;

  function restoreTranscript() {
    if (restoreDone) return;
    restoreDone = true;
    fetch("/api/live/transcript?since=0", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        var entries = (d && d.entries) || [];
        entries.forEach(function (e) {
          if (!e || !e.content) return;
          try {
            var role = e.role === "user" ? "user" : "assistant";
            addMessage(role, e.content);
            if (typeof messages !== "undefined") {
              messages.push({ role: role, content: e.content });
            }
          } catch (err) { /* 恢复失败不该阻止新对话 */ }
        });
      })
      .catch(function () {})
      .then(attachRunningTurn);
  }

  function attachRunningTurn() {
    // 自己正在发消息时，页面本来就有流，别插一脚。
    if (typeof generating !== "undefined" && generating) return;
    fetch("/api/turn/state", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        if (!d) return;
        var partial = d.partial || "";
        if (d.running) {
          // 不接管、也不杀：可能是其它客户端、日程或局域网正在跑。
          // 本页没有发起本轮就不显示状态；真正的孤儿回合会被服务端心跳
          // 在连接断开后 2 秒内收掉。
          return;
        } else if (restoreEl) {
          // 回合结束了：收尾并记进 messages，后续追问才有上下文。
          try {
            var text = (restoreEl.dataset && restoreEl.dataset.raw) || "";
            if (!d.running && text && typeof messages !== "undefined") {
              messages.push({ role: "assistant", content: text });
            }
          } catch (e) { /* ignore */ }
          restoreEl = null;
          setRunningChrome(false);
        }
      })
      .catch(function () {});
  }

  /** 同步"发送/停止"两个按钮的状态（停止按钮在 app.js 里已经绑好了 /api/stop）。 */
  function setRunningChrome(running) {
    var sb = document.getElementById("sendBtn");
    var tb = document.getElementById("stopBtn");
    if (sb) setClass(sb, "hidden", !!running);
    if (tb) setClass(tb, "hidden", !running);
  }


  /* ================= 顶栏整理：钥匙/设置收进 ⋯ ================= */

  /*
   * 顶栏原来排着 截图 / 上下文 / 界面上下文 / API(钥匙) / 设置 五个图标。
   * 窗口里太挤，而且后两个是"低频但重要"的设置项——收进 ⋯ 的二级菜单。
   */
  function initTopbarCleanup() {
    var menu = document.getElementById("moreMenu");
    if (!menu) return;
    // 设置/更多如今已经明确分开，不再把「设置」塞进二级菜单。
    [].forEach(function (spec) {
        var id = spec[0], icon = spec[1], label = spec[2];
        var src = document.getElementById(id);
        if (!src || src.dataset.moved) return;
        src.dataset.moved = "1";
        setClass(src, "hidden", true);
        var item = document.createElement("button");
        item.className = "more-item";
        item.id = "androidMoved_" + id;
        item.setAttribute("role", "menuitem");
        item.innerHTML = '<svg class="icon"><use href="#' + icon + '"/></svg>' + label;
        item.addEventListener("click", function (e) {
          e.stopPropagation();
          try { src.click(); } catch (err) {}
        });
        menu.appendChild(item);
      });
  }


  /* ================= 局域网消息（收件箱） ================= */

  /*
   * 别的设备往这台机器发消息时，服务端先写进收件箱。这里把它当作用户消息
   * 插进对话——AI 就能像平常一样看见并回应，而且会进入 messages，追问有上下文。
   */
  var lanSeq = 0;
  var lanBusy = false;
  // 收到的局域网消息是**给 AI 的任务**，不是只显示在屏幕上。
  var lanQueue = [];
  var lanFlushTimer = 0;

  function queueLanTask(text) {
    lanQueue.push(text);
    flushLanQueue();
  }

  function flushLanQueue() {
    if (!lanQueue.length) return;
    var busyNow = typeof generating !== "undefined" && generating;
    if (busyNow) {
      clearTimeout(lanFlushTimer);
      lanFlushTimer = setTimeout(flushLanQueue, 1500);
      return;
    }
    var next = lanQueue.shift();
    try {
      if (typeof send === "function") send({ reuse: next });
      else return;
    } catch (e) { /* 发送失败就丢掉这条，别卡住队列 */ }
    if (lanQueue.length) {
      clearTimeout(lanFlushTimer);
      lanFlushTimer = setTimeout(flushLanQueue, 2500);
    }
  }

  function syncLanInbox() {
    if (lanBusy || typeof fetch !== "function") return;
    lanBusy = true;
    fetch("/api/lan/inbox?since=" + lanSeq, { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        lanBusy = false;
        (d.entries || []).forEach(function (e) {
          var seq = e && e.seq ? e.seq : 0;
          if (seq <= lanSeq) return;
          lanSeq = seq;
          // 自动执行：交给 send()，它会插入用户消息并跑一轮。
          var text = "【局域网·" + (e.from || "设备") + "】" + (e.text || "");
          try { queueLanTask(text); } catch (err) { /* 不该打断聊天 */ }
        });
      })
      .catch(function () { lanBusy = false; });
  }

  function scan() {
    var list = document.getElementById("msgList");
    if (!list) return;
    try { decorateCodeBlocks(); } catch (e) { /* 复制按钮不该打断渲染 */ }
    // 先把每条消息的 fkey 对齐到它的真实正文，再做后续处理。
    Array.prototype.forEach.call(list.querySelectorAll(".msg"), function (m) {
      try { syncFavKey(m); } catch (e) { /* 收藏状态不该打断渲染 */ }
    });
    Array.prototype.forEach.call(list.querySelectorAll(".msg.assistant"), function (m) {
      try { enhance(m); }
      catch (e) {
        // Never break the chat, but DO say so: a silent catch here once turned a
        // ReferenceError into "folding just stopped working".
        if (window.console && console.error) console.error("[android-ui] enhance failed", e);
      }
    });
    refreshStatus();
    try { watchSend(); maybeAutoContinue(); } catch (e) { /* never break the chat */ }
    try {
      initDeepThink(); initExpandSteps();
      initAutoCollapseToggle();
      initModelAdmin(); initWebSettings();
    } catch (e) { /* never break the chat */ }
  }


  /* ================= 模型勾选 & 联网设置 ================= */

  // null = 还没从服务端读过；[] = 明确“一个都没勾”
  var enabledModels = null;

  function loadEnabled() {
    if (enabledModels) return Promise.resolve(enabledModels);
    return getConfig().then(function (d) {
      enabledModels = (d && Array.isArray(d.enabled_models)) ? d.enabled_models : [];
      return enabledModels;
    }).catch(function () { enabledModels = []; return enabledModels; });
  }

  /**
   * 给“模型管理”里每一行加一个勾选框。
   *
   * 勾上的模型才会出现在顶部的下拉框里 —— 服务商常常返回几十个模型，全塞进
   * <select> 里根本没法选。幂等：row.dataset.ck 保证重复扫描不会再插一个。
   */
  function decorateModelChecks() {
    var box = document.getElementById("aimModelList");
    if (!box) return;
    var rows = box.querySelectorAll(".model-item");
    if (!rows.length) return;
    loadEnabled().then(function (on) {
      Array.prototype.forEach.call(rows, function (row) {
        if (row.dataset.ck === "1") return;
        var nameEl = row.querySelector(".n");
        if (!nameEl) return;
        row.dataset.ck = "1";
        var name = (nameEl.textContent || "").trim();
        if (!name) return;
        var cb = document.createElement("input");
        cb.type = "checkbox";
        cb.className = "model-ck";
        // 一个都没勾 = 显示全部（旧行为），所以此时全部呈现为勾上。
        cb.checked = on.length === 0 || on.indexOf(name) >= 0;
        cb.title = "勾选的模型会出现在顶部下拉框";
        cb.addEventListener("click", function (e) { e.stopPropagation(); });
        cb.addEventListener("change", function () { saveModelChecks(name, cb.checked); });
        row.insertBefore(cb, row.firstChild);
      });
    });
  }

  function saveModelChecks(name, on) {
    var box = document.getElementById("aimModelList");
    var names = [];
    if (box) {
      Array.prototype.forEach.call(box.querySelectorAll(".model-item"), function (row) {
        var cb = row.querySelector(".model-ck");
        var n = row.querySelector(".n");
        if (cb && cb.checked && n) names.push((n.textContent || "").trim());
      });
    }
    enabledModels = names;
    try {
      fetch("/api/aim/models/enabled", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ models: names }),
      }).then(function () { refreshModelSelect(); }).catch(function () {});
    } catch (e) { /* 保存失败不阻断界面 */ }
    if (typeof toast === "function") {
      toast(names.length ? "已勾选 " + names.length + " 个模型" : "未勾选任何模型 · 显示全部");
    }
  }

  /** 勾选变化后，顶部下拉框要立刻跟着变。 */
  function refreshModelSelect() {
    var sel = document.getElementById("modelSelect");
    if (!sel || typeof fetch !== "function") return;
    fetch("/api/models").then(function (r) { return r.json(); }).then(function (d) {
      var list = (d && d.models) || [];
      if (!list.length) return;
      var cur = sel.value;
      sel.innerHTML = "";
      list.forEach(function (m) {
        var o = document.createElement("option");
        o.value = m; o.textContent = m;
        sel.appendChild(o);
      });
      if (list.indexOf(cur) >= 0) sel.value = cur;
    }).catch(function () {});
  }

  var webConfig = { mode: "api", style: "deepseek", base: "", keySet: false, strategy: "turbo" };
  var webLoaded = false;

  function initWebSettings() {
    var pane = document.getElementById("keysTabPane");
    if (!pane) return;
    if (!document.getElementById("webSettings")) {
      var box = document.createElement("div");
      box.id = "webSettings";
      box.innerHTML =
        '<div class="lbl" style="margin-top:14px;">联网方式（网页搜索 / 抓取）</div>' +
        '<div class="seg" id="webModeSeg" style="margin-bottom:6px;">' +
          '<button class="chip seg-item" data-mode="device">本机</button>' +
          '<button class="chip seg-item" data-mode="api">服务商 API</button>' +
        '</div>' +
        '<div class="muted" id="webModeHint" style="font-size:12px;margin-bottom:8px;line-height:1.5;"></div>' +
        '<div id="webApiFields">' +
          '<select id="webStyle" class="search-in" style="margin-bottom:8px;" title="服务商">' +
            '<option value="deepseek">DeepSeek（搜索 + 抓取都在它服务器）</option>' +
            '<option value="qwen">通义千问 / DashScope（模型自己联网）</option>' +
            '<option value="custom">自定义（同 DeepSeek 的 /v1/tools）</option>' +
          '</select>' +
          '<select id="webStrategy" class="search-in" style="margin-bottom:8px;" title="搜索策略">' +
            '<option value="turbo">turbo（默认，快）</option>' +
            '<option value="max">max（多源，更全）</option>' +
            '<option value="agent">agent（多轮检索）</option>' +
          '</select>' +
          '<input id="webBase" class="search-in" style="margin-bottom:8px;" ' +
            'placeholder="接口地址（留空用服务商默认）" autocomplete="off">' +
          '<div style="display:flex;gap:6px;">' +
            '<input id="webKey" class="search-in" style="margin:0;flex:1;" type="password" ' +
              'placeholder="搜索 Key（留空 = 用模型 API Key）" autocomplete="off">' +
            '<button class="chip primary" id="webSave">保存</button>' +
          '</div>' +
        '</div>';
      pane.appendChild(box);

      document.querySelectorAll("#webModeSeg .seg-item").forEach(function (b) {
        b.addEventListener("click", function () {
          webConfig.mode = b.dataset.mode;
          renderWeb();
          postConfig({ web_mode: webConfig.mode });
        });
      });
      var save = document.getElementById("webSave");
      save.addEventListener("click", function () {
        var style = document.getElementById("webStyle").value;
        var base = (document.getElementById("webBase").value || "").trim();
        var key = (document.getElementById("webKey").value || "").trim();
        webConfig.style = style;
        webConfig.base = base;
        var body = { web_api_style: style, web_api_base: base };
        // An empty field means "leave the saved key alone", not "delete it" —
        // the key is never sent back to the page, so it cannot be pre-filled.
        if (key) { webConfig.keySet = true; body.web_api_key = key; }
        postConfig(body);
        document.getElementById("webKey").value = "";
        if (typeof toast === "function") toast("联网设置已保存");
      });
    }
    renderWeb();
    // scan() runs on every mutation, so read /api/config exactly once.
    if (webLoaded) return;
    webLoaded = true;
    getConfig().then(function (d) {
      if (!d) return;
      webConfig.mode = d.web_mode || "api";
      webConfig.style = d.web_api_style || "deepseek";
      webConfig.base = d.web_api_base || "";
      webConfig.keySet = !!d.web_api_key_set;
      webConfig.strategy = d.web_search_strategy || "turbo";
      var st = document.getElementById("webStyle");
      var bs = document.getElementById("webBase");
      var sg = document.getElementById("webStrategy");
      if (st) st.value = webConfig.style;
      if (bs) bs.value = webConfig.base;
      if (sg) sg.value = webConfig.strategy;
      renderWeb();
    }).catch(function () {});
  }

  function renderWeb() {
    var api = webConfig.mode === "api";
    document.querySelectorAll("#webModeSeg .seg-item").forEach(function (b) {
      setClass(b, "selected", b.dataset.mode === webConfig.mode);
    });
    var fields = document.getElementById("webApiFields");
    if (fields) setClass(fields, "hidden", !api);
    // 搜索策略只有千问的 enable_search 用得上。
    var sg = document.getElementById("webStrategy");
    if (sg) setClass(sg, "hidden", webConfig.style !== "qwen");
    var base = document.getElementById("webBase");
    if (base) {
      base.placeholder = webConfig.style === "custom"
        ? "服务地址，如 https://your-proxy.example.com"
        : "接口地址（留空用服务商默认）";
    }
    var hint = document.getElementById("webModeHint");
    if (!hint) return;
    if (!api) {
      hint.textContent = "由本机直接搜索（Bing RSS）并下载网页正文。";
      return;
    }
    var keyNote = webConfig.keySet ? "（已填独立 Key）" : "（未填 Key 时用模型 API Key）";
    if (webConfig.style === "qwen") {
      hint.textContent = "搜索由通义千问服务端完成（enable_search），模型回答时自己联网" + keyNote +
        "；抓取仍在本机——Chat Completions 没有抓取接口。";
    } else if (webConfig.style === "custom") {
      hint.textContent = "地址需实现 /v1/tools/search 与 /v1/tools/fetch（同 DeepSeek），搜索和抓取都在那边完成" + keyNote + "。";
    } else {
      hint.textContent = "搜索和抓取都由 DeepSeek 的 /v1/tools 完成，本机不访问目标网站" + keyNote + "。";
    }
  }

  function initModelAdmin() {
    var modal = document.getElementById("settingsModal");
    if (!modal || modal.dataset.admin === "1") return;
    modal.dataset.admin = "1";
    if (window.MutationObserver) {
      new MutationObserver(function () {
        try { decorateModelChecks(); } catch (e) { /* 不影响聊天 */ }
      }).observe(modal, { childList: true, subtree: true });
    }
    decorateModelChecks();
  }

  function boot() {
    document.addEventListener("aaim:turn-done", function () { setTimeout(scan, 30); });
    scan();
    try { restoreTranscript(); } catch (e) { /* 恢复失败不影响新对话 */ }
    var list = document.getElementById("msgList");
    if (list && window.MutationObserver) {
      new MutationObserver(scan).observe(list, {
        // childList/subtree only. Watching class attributes made the observer
        // fire on this script's own writes, which is how a stray classList call
        // turned into a loop that never yielded.
        childList: true, subtree: true,
      });
    }
    // The elapsed counter, and "did the turn just end?", have to be answered
    // even when no mutation fires — the stop button lives outside #msgList.
    setInterval(function () {
      refreshStatus();
      try { maybeAutoContinue(); } catch (e) { /* never break the chat */ }
      try { attachRunningTurn(); } catch (e) { /* never break the chat */ }
      try { syncLanInbox(); } catch (e) { /* never break the chat */ }
    }, 1000);
    try {
      initModelAdmin(); initWebSettings(); initTextSelection();
      initEnterNewline(); initModalBackdropGuard(); initSidebarSwipe();
      initTopbarCleanup();
    } catch (e) { /* 不影响聊天 */ }
    // A background WebView throttles timers, so messages sent from the floating
    // window during that time are not picked up. Sync the moment we are visible
    // again — otherwise continuing the conversation here loses that context.
    document.addEventListener("visibilitychange", function () {
      if (!document.hidden) {
      }
    });
    window.addEventListener("focus", function () {
    });
    window.addEventListener("load", scan);
    // Loading a conversation from history replaces the whole list.
    document.addEventListener("click", function () { setTimeout(scan, 0); }, true);
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", boot);
  } else {
    boot();
  }
})();

/* 厂商预设 + 接口地址 + 模型：桌面版放在 API Key 同一页。 */
(function () {
  "use strict";
  var providers = [];
  var providersLoaded = false;

  function id(x) { return document.getElementById(x); }

  function fillModelOptions(p) {
    var dl = id("providerModels");
    if (!dl) return;
    dl.innerHTML = "";
    ((p && p.models) || []).forEach(function (m) {
      var o = document.createElement("option");
      o.value = m;
      dl.appendChild(o);
    });
  }

  function renderProviderNote(p) {
    var el = id("providerNote");
    if (!el) return;
    if (!p) {
      el.textContent = "自定义：自己填写接口地址和模型名。";
      return;
    }
    var caps = [];
    if (p.tools) caps.push("工具");
    if (p.vision) caps.push("视觉");
    if (p.reasoning) caps.push("可调思考");
    if (p.search) caps.push("厂商联网");
    el.textContent = (p.note || "") + (caps.length ? " 能力：" + caps.join(" / ") : "");
  }

  function applyProvider(pid, fillFields) {
    var p = null;
    for (var i = 0; i < providers.length; i++) {
      if (providers[i].id === pid) { p = providers[i]; break; }
    }
    var b = id("baseUrlInput");
    var m = id("modelInput");
    if (p && fillFields) {
      if (b) b.value = p.base_url || "";
      if (m) m.value = (p.models && p.models[0]) || "";
    }
    fillModelOptions(p);
    renderProviderNote(p);
  }

  function loadConfigFields() {
    fetch("/api/config", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        var b = id("baseUrlInput");
        var m = id("modelInput");
        var s = id("providerPreset");
        if (b && !b.value) b.value = d.base_url || "";
        if (m && !m.value) m.value = d.model || "";
        var pid = d.provider || d.provider_effective || "";
        if (s) s.value = pid;
        fillCtxWindow(d);
        applyProvider(pid, false);
      })
      .catch(function () { });
  }

  /**
   * 最大上下文输入框。
   * 用户填了（context_window > 0）就原样显示；没填就把自动判断出来的值
   * 写进占位提示，让用户知道"现在按多少在算"，不用去猜。
   */
  function fillCtxWindow(d) {
    var inp = id("ctxWindowInput");
    var note = id("ctxWindowNote");
    var user = Number(d && d.context_window) || 0;
    var eff = Number(d && d.context_window_effective) || 0;
    if (inp && !inp._touched) inp.value = user > 0 ? String(user) : "";
    if (note) {
      var base = "压缩什么时候启动就按这个值算。名字猜出来的窗口常常和服务商实际给的不一样："
        + "猜大了压缩不触发、请求被拒；猜小了动不动就压缩。知道真实上限就自己填。";
      if (user > 0) {
        note.textContent = "当前按你填的 " + user.toLocaleString() + " token 计算。留空则改回自动判断。";
      } else if (eff > 0) {
        note.textContent = "未填写，按模型名自动判断为 " + eff.toLocaleString() + " token。"
          + "若服务商实际给的不是这个数，请直接填真实上限。";
      } else {
        note.textContent = base;
      }
    }
  }

  var ctxInp = id("ctxWindowInput");
  if (ctxInp) ctxInp.addEventListener("input", function () { ctxInp._touched = true; });

  function loadProviders() {
    if (providersLoaded) { loadConfigFields(); return; }
    fetch("/api/providers", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        providers = (d && d.providers) || [];
        var s = id("providerPreset");
        if (s) {
          s.innerHTML = '<option value="">自定义 / 保持当前</option>';
          providers.forEach(function (p) {
            var o = document.createElement("option");
            o.value = p.id;
            o.textContent = p.name;
            s.appendChild(o);
          });
        }
        providersLoaded = true;
        loadConfigFields();
      })
      .catch(function () { loadConfigFields(); });
  }

  function saveBaseUrl() {
    var b = id("baseUrlInput");
    var m = id("modelInput");
    var s = id("providerPreset");
    var msg = id("modelsMsg") || id("saveMsg");
    if (!b) return;
    var url = (b.value || "").trim();
    if (!url) { if (msg) msg.textContent = "请填写接口地址"; return; }
    var model = m ? (m.value || "").trim() : "";
    if (!model) { if (msg) msg.textContent = "请填写模型名"; return; }
    var body = { base_url: url, provider: s ? (s.value || "") : "", model: model };
    // 最大上下文：留空 = 0 = 交回自动判断。
    // 注意要显式发 0，否则用户清空输入框后服务端会保留旧值，改不回去。
    var cw = id("ctxWindowInput");
    if (cw) {
      var raw = String(cw.value || "").replace(/[^0-9]/g, "");
      var v = raw ? parseInt(raw, 10) : 0;
      // 超出合理范围时明确拒绝，不要静默当成"自动"——用户会以为设置生效了。
      if (raw && !(v >= 1000 && v <= 20000000)) {
        if (msg) msg.textContent = "最大上下文需在 1,000 ~ 20,000,000 之间；留空表示自动判断";
        else if (typeof toast === "function") toast("最大上下文需在 1,000 ~ 20,000,000 之间");
        return;
      }
      body.context_window = raw ? v : 0;
    }
    fetch("/api/config", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body)
    }).then(function (r) { return r.json(); }).then(function (d) {
      if (!d || !d.ok) throw new Error((d && d.error) || "保存失败");
      // persistConfig 只回传界面偏好，不会再用旧 base_url 覆盖这里。
      if (model && window.aaimSetModel) { try { window.aaimSetModel(model); } catch (e) { } }
      if (msg) msg.textContent = "厂商配置已保存";
      // 保存后重新读一遍：输入框和提示要反映服务端真正生效的值
      // （尤其"留空 = 自动判断"这种情况，得让用户看到自动判断成了多少）
      if (ctxInp) ctxInp._touched = false;
      fetch("/api/config", { cache: "no-store" })
        .then(function (r) { return r.json(); }).then(fillCtxWindow).catch(function () { });
    }).catch(function (e) {
      if (msg) msg.textContent = "保存失败" + (e && e.message ? "：" + e.message : "");
    });
  }

  document.addEventListener("click", function (e) {
    var t = e.target;
    if (t && t.closest && t.closest('#settingsNav [data-tab="api"]')) loadProviders();
  });
  document.addEventListener("aaim:keys-tab", loadProviders);
  var b = id("baseUrlSave");
  if (b) b.addEventListener("click", saveBaseUrl);
  var s = id("providerPreset");
  if (s) s.addEventListener("change", function () { applyProvider(s.value, true); });
  var base = id("baseUrlInput");
  if (base) base.addEventListener("input", function () {
    var sel = id("providerPreset");
    if (sel) sel.value = "";
    renderProviderNote(null);
  });
})();
