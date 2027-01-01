/* ================= 随机渐变背景由宿主 GTK 窗口提供（网页停用背景） ================= */

const $ = (sel) => document.querySelector(sel);

let config = { engine: "chat", aim_model: "", sidebar_open: true, ai_apps_collapsed: false, pinned_apps: [], bg_style: "color" };
let messages = [];
let generating = false;
let controller = null;
/* 每个对话各自一条运行中的回合：切换对话不会中断，后台继续跑。
   key = String(convId)，value = { id, messages, title, titleFetched, controller, el, ... } */
const activeRuns = new Map();
function runKeyOf(id) { return String(id); }
function runOf(id) { return activeRuns.get(runKeyOf(id)); }
/* 当前对话自己的回合。切换对话后状态栏必须跟着切，不能显示别的对话的“正在操作”。 */
function currentRun() { return runOf(convId); }
window.AaimCurrentRun = currentRun;
function chatSid(id) {
    const base = (typeof AAIM_UI_SESSION !== "undefined" && AAIM_UI_SESSION) ? AAIM_UI_SESSION : "ui";
    return base + ":" + id;
}
let multiMode = false;
let selectedMsgs = new Set();       // 消息多选
let selectedHistory = new Set();    // 历史多选
let apps = [];
let attachedFiles = [];             // [{name, path}]
let sysApps = [];

const ENGINE_NAMES = { chat: "通用对话", key: "AI助手", scr: "桌面控制", auto: "自动化", schedule: "日程" };
/* Android WebView 的 UA 带 Android（也会注入 window.ChinAI3）。
   Android 后端只有一个全局回合，不能像桌面版那样并行跑多个对话。 */
const IS_ANDROID = /Android/i.test(navigator.userAgent) || !!window.ChinAI3;
// Android 原生 AudioRecord 桥；桌面没有这个对象。
const ANDROID_MIC = (IS_ANDROID && window.AaimAndroidMic) ? window.AaimAndroidMic : null;

/* ================= 控件：元素 ================= */
const msgList = $("#msgList");
const modeSwitch = $("#modeSwitch");
const callBtn = $("#callBtn");
const callMuteBtn = $("#callMuteBtn");
const callStopBtn = $("#callStopBtn");
const modeMenu = $("#modeMenu");
const welcome = $("#welcome");
const input = $("#input");
const sendBtn = $("#sendBtn");
const stopBtn = $("#stopBtn");
const attachBtn = $("#attachBtn");
const fileBar = $("#fileBar");
const fileChips = $("#fileChips");
const modelSelect = $("#modelSelect");
const modelChip = $("#modelChip");
const modelStatus = $("#modelStatus");
const historyList = $("#historyList");
const hDelBtn = $("#hDelBtn");
const hClearBtn = $("#hClearBtn");
const hSearch = $("#hSearch");
const appList = $("#appList");
const appSec = $("#appSec");
const sidebar = $("#sidebar");
const batchBar = $("#batchBar");
const selCount = $("#selCount");
const settingsModal = $("#settingsModal");
const sysAppList = $("#sysAppList");
const appPinList = $("#appPinList");
const saveMsg = $("#saveMsg");
const toastEl = $("#toast");

/* ================= 工具 ================= */
const esc = (s) => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
// 取路径文件名，兼容 Windows(\) 与 POSIX(/)
const baseName = (p) => { const a = String(p || "").split(/[\\/]/); return a[a.length - 1] || ""; };

/* ================= 图标（SVG，替代表情） ================= */
const UI_ICONS = { "💬": "message", "🖥️": "monitor", "🤖": "bot", "🗓️": "calendar", "⏰": "clock", "🎤": "mic", "💼": "briefcase" };
function ic(name) { return `<svg class="icon" aria-hidden="true"><use href="#i-${name}"></use></svg>`; }
function appIcon(icon) {
    const name = UI_ICONS[icon] || icon;
    if (/^[a-z0-9-]+$/.test(name)) return ic(name);
    const d = document.createElement("span"); d.textContent = icon; return d.outerHTML;
}
function openModal(id) {
    const m = document.getElementById(id);
    if (!m) return;
    if (m._t) { clearTimeout(m._t); m._t = null; }
    m.classList.remove("closing");
    m.classList.remove("hidden");
    void m.offsetWidth;
    m.classList.add("open");
}
function closeModal(id) {
    const m = document.getElementById(id);
    if (!m) return;
    m.classList.add("closing");
    m.classList.remove("open");
    m._t = setTimeout(() => { m.classList.add("hidden"); m.classList.remove("closing"); }, 220);
}


/* 滚动跟随用「粘性」状态：一旦跟随就一直是 true，直到用户自己往上滑。
   以前每次渲染都按"距底部 <80px"判断——流式输出一次长高上百像素，
   判断立刻变 false，跟随就此中断，看起来就是"不会自动跟随"。 */
let followBottom = true;
let lastAutoScroll = 0;

function nearBottom() { return msgList.scrollHeight - msgList.scrollTop - msgList.clientHeight < 80; }

function updateJumpBtn() {
    const b = document.getElementById("jumpBottom");
    if (!b) return;
    // 欢迎页/空对话没有可回到底部的内容，按钮必须隐藏。
    b.classList.toggle("hidden", followBottom || messages.length === 0);
}

function scrollBottom() {
    followBottom = true;
    lastAutoScroll = Date.now();
    // #msgList 设了 scroll-behavior: smooth。历史会话一次插入几百条消息时，
    // scrollTop=scrollHeight 会变成"慢慢滚"，页面同时还在长高，最后经常停在
    // 半路，看起来就是"切换对话不自动到最新，还得点回到底部"。
    // 程序化到底必须瞬时完成；用户点按钮也是同一路径。
    const prev = msgList.style.scrollBehavior;
    msgList.style.scrollBehavior = "auto";
    msgList.scrollTop = msgList.scrollHeight;
    msgList.style.scrollBehavior = prev;
    updateJumpBtn();
}

/** 输入框高度会随附件/排队/多行输入变化，回到底部按钮必须跟着抬高，不能写死 96px。 */
function syncJumpOffset() {
    const bar = document.getElementById("inputBar");
    const area = document.getElementById("chatArea");
    if (!bar || !area) return;
    const h = Math.round(bar.getBoundingClientRect().height);
    area.style.setProperty("--inputbar-h", (h > 0 ? h : 96) + "px");
}

/* 用户自己滚动：暂停跟随并浮出"回到底部"。程序滚动靠 lastAutoScroll 排除。 */
function initScrollFollow() {
    const btn = document.getElementById("jumpBottom");
    let touchActive = false;
    msgList.addEventListener("scroll", () => {
        if (Date.now() - lastAutoScroll < 150) return;   // 这是我们自己滚的
        if (touchActive) { followBottom = false; updateJumpBtn(); return; }
        followBottom = nearBottom();
        updateJumpBtn();
    }, { passive: true });
    // 往上滑就立刻暂停，不用等滚出底部 80px。
    // 手机上如果等到 !nearBottom() 才停，流式输出会在用户刚往上拖时
    // 又把视图拽回底部，表现就是"只能跟着最新，翻不了上面的"。
    msgList.addEventListener("wheel", (e) => {
        if (e.deltaY < 0) { followBottom = false; updateJumpBtn(); }
    }, { passive: true });
    let touchY = 0;
    msgList.addEventListener("touchstart", (e) => {
        touchActive = true;
        if (e.touches && e.touches.length === 1) touchY = e.touches[0].clientY;
    }, { passive: true });
    msgList.addEventListener("touchmove", (e) => {
        if (!e.touches || e.touches.length !== 1) return;
        const dy = e.touches[0].clientY - touchY;
        // 手指向下拖 = 内容向上翻，立刻停止跟随；反向也停止，交给 scroll 判断是否回到底部。
        if (Math.abs(dy) > 2) { followBottom = false; updateJumpBtn(); }
    }, { passive: true });
    const endTouch = () => {
        touchActive = false;
        followBottom = nearBottom();
        updateJumpBtn();
    };
    msgList.addEventListener("touchend", endTouch, { passive: true });
    msgList.addEventListener("touchcancel", endTouch, { passive: true });
    if (btn) btn.addEventListener("click", () => scrollBottom());
    syncJumpOffset();
    try {
        if (window.ResizeObserver) new ResizeObserver(syncJumpOffset).observe(document.getElementById("inputBar"));
    } catch (e) { }
    window.addEventListener("resize", syncJumpOffset, { passive: true });
    updateJumpBtn();
}

function toast(text, ms = 2200) {
    toastEl.textContent = text;
    toastEl.classList.remove("hidden");
    toastEl.classList.remove("pop");
    void toastEl.offsetWidth;
    toastEl.classList.add("pop");
    clearTimeout(toastEl._t);
    toastEl._t = setTimeout(() => toastEl.classList.add("hidden"), ms);
}

/* 欢迎页 / 消息区 切换 */
function syncEmpty() {
    const empty = messages.length === 0;
    welcome.classList.toggle("hidden", !empty);
    msgList.classList.toggle("hidden", empty);
    try { updateJumpBtn(); } catch (e) { }
    // 没有对话时整块（欢迎语 + 输入框）垂直居中，输入框就落在半屏高度。
    const area = document.getElementById("chatArea");
    if (area) area.classList.toggle("chat-empty", empty);
}

async function api(url, opts = {}) {
    const res = await fetch(url, Object.assign({ headers: { "Content-Type": "application/json" } }, opts));
    if (!res.ok) throw new Error(res.statusText);
    return res.json();
}

/* ================= Markdown 渲染（轻量） ================= */
function extractMath(src, math) {
    const out = [];
    let fence = false;
    for (const line of src.split("\n")) {
        if (/^```/.test(line)) {
            fence = !fence;
            out.push(line);
            continue;
        }
        if (fence) { out.push(line); continue; }
        const parts = line.split(/(`[^`]*`)/g);
        for (let i = 0; i < parts.length; i++) {
            if (i % 2 === 1) continue; // 行内代码里的 $ 不当公式
            parts[i] = parts[i]
                .replace(/\$\$([^$]+?)\$\$/g, (_m, tex) => {
                    const k = math.length;
                    math.push({ tex: tex.trim(), display: true });
                    return "@@AIMMATH" + k + "@@";
                })
                .replace(/(?<!\\)\$(?!\s)([^$\n]+?)(?<!\s)\$/g, (_m, tex) => {
                    const k = math.length;
                    math.push({ tex: tex.trim(), display: false });
                    return "@@AIMMATH" + k + "@@";
                });
        }
        out.push(parts.join(""));
    }
    return out.join("\n");
}

function restoreMath(html, math) {
    if (!math.length) return html;
    return html.replace(/@@AIMMATH(\d+)@@/g, (m, n) => {
        const item = math[Number(n)];
        if (!item) return m;
        try {
            if (window.katex && window.katex.renderToString) {
                return window.katex.renderToString(item.tex, {
                    displayMode: item.display,
                    throwOnError: false,
                    strict: false,
                    trust: false,
                });
            }
        } catch (e) { }
        return '<span class="math-fallback">' + esc(item.tex) + '</span>';
    });
}

function visualDoc(raw) {
    const script = '<script>(function(){function r(){try{parent.postMessage({aaimVisualHeight:Math.ceil(document.documentElement.scrollHeight)},"*")}catch(e){}}addEventListener("load",function(){setTimeout(r,250)});setTimeout(r,600);setInterval(r,1200);})();<\/script>';
    if (/<\/body>/i.test(raw)) return raw.replace(/<\/body>/i, script + "</body>");
    return raw + script;
}

// 任务状态标记只给心跳/历史用，不在界面上显示（避免「AIM_TASK_DONE」「AAIM-TASK-DOWN」露给用户）。
function stripTaskMarkers(s) {
    return String(s == null ? "" : s)
        .replace(/^[ \t]*A+IM[-_ ]?TASK[-_ ]?(?:DONE|PENDING|DOWN|UP)\b[^\n]*(?:\r?\n)?/gim, "")
        .replace(/(?:^|\n)[ \t]*AIM_TASK_(?:DONE|PENDING)[ \t]*$/gim, "");
}
// 图片附件的展示净化：把「文件名（/绝对路径.png）」整行替换成只保留图片路径，
// 再由 linkifyImages 渲染成图片；模型收到的原文（含文件名/路径）不变。
function stripImageFileNotes(s) {
    var IMG = '(?:png|jpe?g|webp|gif|bmp)';
    var re = new RegExp('(?:^|\\n)[ \\t]*[^\\n（）()]+[（(]\\s*(\\/[^\\n（）()]+\\.' + IMG + ')\\s*[）)]', 'gi');
    return String(s == null ? '' : s).replace(re, function (m, p) { return '\n' + p; }).replace(/^\n+/, '');
}
function renderMarkdown(text) {
    text = stripTaskMarkers(text);
    const math = [];
    const src = extractMath(String(text).replace(/\r/g, "").replace(/^\n+/, ""), math);
    const lines = src.split("\n");
    const html = [];
    let i = 0;
    let listType = null;
    // 离开列表的分支必须真正输出 </ul></ol>。
    // 早先这些分支只把 listType 置空却不闭合标签，列表在输出里一直开着：
    // 后面每遇到一段新列表就再开一层 <ul>，正文随之逐段右移（排版越来越靠右）。
    const closeList = () => { if (listType) { html.push(`</${listType}>`); listType = null; } };
    const isListLine = (s) => /^\s*(?:[-*]|\d+[.)])\s+/.test(s);
    while (i < lines.length) {
        let line = lines[i];
        if (line.trim() === "") {
            // Markdown 允许列表项之间有空行（loose list）。以前这里直接 closeList，
            // 每个序号都被渲染成新 <ol>，浏览器于是全显示 1.；空行后的列表要接着算。
            if (listType) {
                let j = i + 1;
                while (j < lines.length && lines[j].trim() === "") j++;
                if (j < lines.length && isListLine(lines[j])) { i = j; continue; }
            }
            closeList(); i++; continue;
        }

        const fence = line.match(/^```(\S*)/);
        if (fence) {
            const lang = (fence[1] || "").toLowerCase();
            const code = [];
            let closed = false;
            i++;
            while (i < lines.length) {
                if (/^```/.test(lines[i])) { closed = true; i++; break; }
                code.push(lines[i]); i++;
            }
            closeList();
            const raw = code.join("\n");
            // AI 生成的可视化：sandbox iframe 直接渲染，不污染聊天 DOM。
            // 约定 ```aaim-html；普通 ```html 需要带 <!-- aaim-visual --> 标记才渲染，
            // 避免把“HTML 代码示例”误当成页面执行。
            const visual = lang === "aaim-html" || lang === "html-visual" ||
                (lang === "html" && raw.includes("<!-- aaim-visual -->"));
            if (visual) {
                if (!closed) {
                    html.push('<div class="html-visual html-visual-loading"><div class="html-visual-bar"><span>正在生成可视化…</span></div></div>');
                } else {
                    html.push('<div class="html-visual"><div class="html-visual-bar"><span class="html-visual-title">可视化</span>' +
                        '<span class="html-visual-actions">' +
                        '<button type="button" class="html-visual-copy">复制 HTML</button>' +
                        '<button type="button" class="html-visual-download">下载 HTML</button>' +
                        (IS_ANDROID ? '' : '<button type="button" class="html-visual-image">存为图片</button>') +
                        '<button type="button" class="html-visual-open">全屏</button>' +
                        '</span></div>' +
                        '<iframe sandbox="allow-scripts" referrerpolicy="no-referrer" loading="lazy" srcdoc="' +
                        esc(visualDoc(raw)) + '"></iframe></div>');
                }
                continue;
            }
            html.push(`<pre><span class="lang">${esc(lang || "code")}</span><code>${esc(raw)}</code></pre>`);
            continue;
        }

        const table = line.trim().startsWith("|");
        if (table) {
            const rows = [];
            while (i < lines.length && lines[i].trim().startsWith("|")) {
                rows.push(lines[i].trim().replace(/^\||\|$/g, "").split("|").map(c => c.trim()));
                i++;
            }
            const header = rows[0] || [];
            // 过滤分隔行：|---|---| 去掉首尾竖线后是 "---|---"，split 得 ['---','---']，
            // 长度是 2，原来的 `r.length === 1 && /^[-:]+$/` 判断漏掉了它，
            // 于是分隔行被当成数据行渲染出来（表格里出现一行 ---）。
            const isSep = (r) => r.length > 0 && r.every(c => /^:?-{2,}:?$/.test(c) || /^:?-:?$/.test(c));
            const body = rows.slice(1).filter(r => !isSep(r));
            closeList();
            html.push('<div class="table-wrap"><table><thead><tr>' + header.map(c => `<th>${inline(c)}</th>`).join("") + "</tr></thead><tbody>" +
                body.map(r => `<tr>${r.map(c => `<td>${inline(c)}</td>`).join("")}</tr>`).join("") + "</tbody></table></div>");
            continue;
        }

        const srcHead = line.match(/^\s*#{1,4}\s*(来源|参考资料|Sources)\s*$/i);
        if (srcHead) {
            closeList();
            i++;
            const items = [];
            while (i < lines.length) {
                const nx = lines[i];
                if (nx.trim() === "") {
                    let j = i + 1;
                    while (j < lines.length && lines[j].trim() === "") j++;
                    if (j >= lines.length || /^\s*#{1,4}\s+/.test(lines[j]) ||
                        !/^\s*(?:\d+[.)]|[-*])\s+/.test(lines[j])) break;
                    i = j;
                    continue;
                }
                if (/^\s*#{1,4}\s+/.test(nx)) break;
                const m = nx.match(/^\s*(?:\d+[.)]|[-*])\s+(.*)$/);
                if (!m) break;
                items.push(m[1]);
                i++;
            }
            html.push('<details class="sources"><summary>来源 · ' + items.length + ' 条</summary>' +
                (items.length ? '<ol>' + items.map(x => '<li>' + inline(x) + '</li>').join("") + '</ol>' : '') +
                '</details>');
            continue;
        }

        const h = line.match(/^\s*(#{1,4})\s*(.+)$/);
        if (h) { closeList(); html.push(`<h${h[1].length}>${inline(h[2])}</h${h[1].length}>`); i++; continue; }

        if (/^>\s?/.test(line)) {
            closeList();
            // 多行引用合并成一个 blockquote（每行一个会让引用被切成好几块）
            const q = [line.replace(/^>\s?/, "")];
            i++;
            while (i < lines.length && /^>\s?/.test(lines[i])) {
                q.push(lines[i].replace(/^>\s?/, ""));
                i++;
            }
            html.push(`<blockquote>${q.map(inline).join("<br>")}</blockquote>`);
            continue;
        }

        if (/^\s*[-*]\s+/.test(line)) {
            if (listType === "ol") closeList();   // ul/ol 切换必须先闭合，否则照样漏标签
            if (listType !== "ul") { html.push("<ul>"); listType = "ul"; }
            const um = line.match(/^(\s*)[-*]\s+(.*)$/);
            const indent = Math.min(8, Math.floor((um ? um[1].length : 0) / 2));
            const pad = indent ? ` style="margin-left:${indent * 18}px"` : "";
            html.push(`<li${pad}>${inline(um ? um[2] : line)}</li>`);
            i++; continue;
        }
        if (/^\s*\d+[.)]\s+/.test(line)) {
            if (listType === "ul") closeList();   // 同上
            if (listType !== "ol") { html.push("<ol>"); listType = "ol"; }
            const om = line.match(/^(\s*)\d+[.)]\s+(.*)$/);
            const indent = Math.min(8, Math.floor((om ? om[1].length : 0) / 2));
            const pad = indent ? ` style="margin-left:${indent * 18}px"` : "";
            html.push(`<li${pad}>${inline(om ? om[2] : line)}</li>`);
            i++; continue;
        }
        closeList();

        if (/^(-{3,}|\*{3,}|\*{3,})$/.test(line.trim())) { html.push("<hr>"); i++; continue; }

        // 连续普通行要**合并成一个段落**，不能每行一个 <p>。
        // 以前逐行 push <p>，模型换行写的长句被切成一句一段，
        // 段间全是大间距，看起来又碎又松——这是"排版不好看"的主因。
        const para = [line];
        i++;
        while (i < lines.length) {
            const nx = lines[i];
            if (nx.trim() === "") break;
            // 遇到任何块级语法就停，交给外层处理
            if (/^```/.test(nx) || nx.trim().startsWith("|") ||
                /^\s*#{1,4}\s+/.test(nx) || /^>\s?/.test(nx) ||
                /^\s*[-*]\s+/.test(nx) || /^\s*\d+[.)]\s+/.test(nx) ||
                /^(-{3,}|\*{3,})$/.test(nx.trim())) break;
            para.push(nx);
            i++;
        }
        html.push(`<p>${para.map(inline).join("<br>")}</p>`);
    }
    closeList();
    return restoreMath(html.join(""), math);
}

function inline(t) {
    let s = esc(t);
    s = s.replace(/`([^`]+)`/g, "<code>$1</code>");
    s = s.replace(/\*\*([^*]+)\*\*/g, "<b>$1</b>");
    s = s.replace(/__([^_]+)__/g, "<b>$1</b>");
    s = s.replace(/~~([^~]+)~~/g, "<s>$1</s>");
    s = s.replace(/(^|[^*])\*([^*]+)\*(?!\*)/g, "$1<i>$2</i>");
    s = s.replace(/\[([^\]]+)\]\((https?:[^)\s]+)\)/g, '<a href="$2" target="_blank">$1</a>');
    return s;
}

/* ================= 消息 ================= */
let favSet = new Set();          // 已收藏消息的 key
let favItems = [];               // 收藏列表

function favKey(role, content) {
    const s = role + "" + content;
    let h = 5381;
    for (let i = 0; i < s.length; i++) h = ((h * 33) ^ s.charCodeAt(i)) >>> 0;
    return h.toString(16);
}

function msgEl(role, content, skipBody = false) {
    const el = document.createElement("div");
    el.className = `msg ${role}`;
    el.dataset.role = role;
    el.dataset.raw = content;
    el.dataset.fkey = favKey(role, content);
    const who = document.createElement("div");
    who.className = "who";
    who.textContent = role === "user" ? "你" : (ENGINE_NAMES[config.engine] || "Aaim");
    let thinking = null;
    if (role === "assistant") {
        thinking = document.createElement("div");
        thinking.className = "thinking hidden";
        thinking.innerHTML = '<span class="spin"></span>正在操作…';
    }
    const body = document.createElement("div");
    body.className = "body";
    if (!skipBody) {
        const shown = role === "user" ? stripImageFileNotes(content) : content;
        body.innerHTML = renderMarkdown(shown);
        linkifyImages(body);
    }
    if (thinking) el.append(who, thinking, body);
    else el.append(who, body);

    const act = document.createElement("div");
    act.className = "act-row";
    if (role === "assistant") {
        // 朗读（TTS）已按需求移除
        act.appendChild(actBtn(ic("rotate"), () => retry(el), false, "重试"));
        act.appendChild(actBtn(ic("volume"), () => {
            try { window.AaimSpeak && window.AaimSpeak(el.dataset.raw); } catch (e) { }
        }, false, "朗读"));
    }
    if (role !== "system") {
        const fb = actBtn(ic("star"), () => toggleFav(el), false, "收藏");
        fb.classList.add("fav");
        if (favSet.has(el.dataset.fkey)) { fb.classList.add("on"); fb.title = "已收藏"; }
        act.appendChild(fb);
    }
    act.appendChild(actBtn(ic("copy"), () => copyText(stripAimJson(el.dataset.raw || "")), false, "复制"));
    act.appendChild(actBtn(ic("trash"), () => delMsg(el), true, "删除"));
    el.appendChild(act);
    el.addEventListener("click", (e) => {
        if (e.target.closest(".act-btn")) return;
        if (multiMode) toggleSelect(el);
    });
    return el;
}

function actBtn(html, fn, danger, title) {
    const b = document.createElement("button");
    b.className = `act-btn${danger ? " danger" : ""}`;
    b.innerHTML = html;
    if (title) b.title = title;
    b.addEventListener("click", (e) => { e.stopPropagation(); fn(); });
    return b;
}

function addMessage(role, content) {
    const el = msgEl(role, content);
    msgList.appendChild(el);
    scrollBottom();
    return el;
}

// 每 200ms 刷一次"运行中"卡片的秒数。服务端在长命令期间一个字都不推，
// 只靠流式 chunk 驱动的话秒数会卡住不动。
//
// 注意这里的**硬闸门**：秒表只在对话进行中（generating=true）才有意义。
// 以前没有这个判断，只要某张卡片因为任何原因留下了 .running（历史里存着
// running:true、key 映射失败导致节点没被更新、等等），这个 200ms 定时器
// 就会**永远**给它走秒——对话早结束了数字还在涨，也就是「一直在计时」。
setInterval(() => {
    if (!generating) {
        // 不在生成中：把所有"运行中"状态就地收尾，一个都不许继续走。
        // 顺便把标签从「运行中 x.xs」改成「名字 · 最终耗时」，否则定时器停了、
        // 文字还停在那里写"运行中"，看着像没结束。
        document.querySelectorAll(".tool-box.running").forEach(n => {
            if (n.classList.contains("generating")) return;
            const t0 = Number(n.dataset.t0 || 0);
            const lab = n.querySelector(".step-label");
            if (lab && t0) {
                lab.textContent = toolLabel(n.dataset.tool) + " · " + fmtSec(Math.max(1, Date.now() - t0));
            }
            n.classList.remove("running");
            delete n.dataset.t0;
        });
        document.querySelectorAll(".phase-box.running").forEach(n => {
            n.classList.remove("running");
            delete n.dataset.t0;
        });
        document.querySelectorAll(".think-box.streaming").forEach(n => {
            // 只使用段里记录的真实 ms；不要再拿 dataset.t0 现算。
            // 历史/崩溃恢复里的 t0 可能是几小时前的，现算就会变成 540m。
            const seg = n._seg;
            const ms = seg && Number.isFinite(seg.ms) ? seg.ms : 0;
            const lab = n.querySelector(".step-label");
            if (lab) lab.textContent = "思考";
            n.classList.remove("streaming");
            delete n.dataset.t0;
        });
        return;
    }
    const nodes = document.querySelectorAll(".tool-box.running:not(.generating)");
    for (let i = 0; i < nodes.length; i++) {
        const n = nodes[i];
        const t0 = Number(n.dataset.t0 || 0);
        if (!t0) continue;
        const lab = n.querySelector(".step-label");
        if (lab) lab.textContent = toolLabel(n.dataset.tool) + " · 运行中 " + fmtSec(Math.max(1, Date.now() - t0));
    }
    // 等模型的占位：模型在算，但界面得动
    const ty = document.querySelectorAll(".think-box.streaming");
    for (let i = 0; i < ty.length; i++) {
        const n = ty[i];
        const lab = n.querySelector(".step-label");
        const t0 = Number(n.dataset.t0 || 0);
        if (lab) lab.textContent = "思考中";
    }

    const ph = document.querySelectorAll(".phase-box.running");
    for (let i = 0; i < ph.length; i++) {
        const n = ph[i];
        const t0 = Number(n.dataset.t0 || 0);
        if (!t0) continue;
        const lab = n.querySelector(".step-label");
        if (lab) lab.textContent = "思考中";
    }
}, 200);

// 发给模型的历史：assistant 的 tool_calls 和 tool 结果必须成对还原。
// 只传正文的话，模型跨轮看不到自己调过什么、拿到了什么（这就是"历史丢工具记录"）。
function stripThinkPlaceholders(s) {
    return String(s || "")
        .replace(/（历史思考已省略）/g, "")
        .replace(/（历史消息未记录思考内容）/g, "")
        .replace(/^\s*\n+/, "");
}

function apiMessages(list) {
    const out = [];
    (list || []).forEach((m, mi) => {
        const segs = Array.isArray(m.segs) ? m.segs : [];
        if (m.role !== "assistant") { out.push({ role: m.role, content: m.content || "" }); return; }
        // 按 think 分段还原模型原始的多步结构（每步 assistant(tool_calls) + 紧随的 tool 结果），
        // 不要把一个回合的所有工具调用合并成同一条 assistant 消息；这样历史回放布局与生成时一致，
        // 跨回合也能尽量复用前缀缓存。
        const steps = [];
        const newStep = () => ({ think: [], tools: [], text: [] });
        let cur = null;
        segs.forEach((s) => {
            if (!s) return;
            if (s.type === "think") {
                if (cur && (cur.tools.length || cur.text.length)) { steps.push(cur); cur = null; }
                if (!cur) cur = newStep();
                if (s.content) cur.think.push(s.content);
            } else if (s.type === "tool" && s.tool && s.tool !== "nameConversation") {
                if (!cur) cur = newStep();
                cur.tools.push(s);
            } else if (s.type === "text") {
                if (cur && cur.tools.length) { steps.push(cur); cur = newStep(); }
                if (!cur) cur = newStep();
                cur.text.push(s.content || "");
            }
        });
        if (cur) steps.push(cur);
        const fallbackText = m.content || "";
        if (!steps.length) {
            out.push({ role: "assistant", content: fallbackText });
            return;
        }
        if (!steps.some(st => st.tools.length)) {
            const text = steps.map(st => st.text.join("\n\n")).filter(Boolean).join("\n\n") || fallbackText;
            const reasoning = stripThinkPlaceholders(steps.flatMap(st => st.think).filter(Boolean).join("\n"));
            const a = { role: "assistant", content: text };
            if (reasoning) a.reasoning_content = reasoning;
            out.push(a);
            return;
        }
        let toolSeq = 0;
        steps.forEach((st) => {
            const text = st.text.join("\n\n");
            const reasoning = stripThinkPlaceholders(st.think.filter(Boolean).join("\n"));
            if (!st.tools.length) {
                if (!text && !reasoning) return;
                const a = { role: "assistant", content: text };
                if (reasoning) a.reasoning_content = reasoning;
                out.push(a);
                return;
            }
            const calls = [];
            const results = [];
            st.tools.forEach((s) => {
                const id = s.id || ("call_hist_" + mi + "_" + toolSeq);
                toolSeq++;
                let args = "{}";
                try { args = typeof s.input === "string" ? s.input : JSON.stringify(s.input || {}); } catch (e) { args = "{}"; }
                calls.push({ id: id, type: "function", function: { name: s.tool, arguments: args } });
                results.push({ role: "tool", tool_call_id: id, content: String(s.output == null ? "" : s.output) });
            });
            const a = { role: "assistant", content: text, tool_calls: calls };
            if (reasoning) a.reasoning_content = reasoning;
            out.push(a);
            out.push(...results);
        });
    });
    return out;
}
/** 清掉历史里残留的协议 JSON 行（旧版本把它当正文存进了 content / segs）。 */
/**
 * 历史正文净化：把不该出现在正文里的东西清掉。
 *
 * 三类要清：
 *  1. 协议 JSON 行（{"aim_...}）——以前漏解析会掉进正文；
 *  2. 早期版本用纯文本 emit 的运行状态（「（已停止）」「（上下文占用已达 49%…）」等），
 *     它们曾被存进 history.json，每次重开会话都重放一遍，是用户抱怨的噪音主体；
 *  3. 心跳留下的空白行/行首空格（每 2 秒一个空格，flushText 只去尾部空白，行首全留下）。
 *
 * 只在**展示和上传**时清，不动磁盘上的历史文件——用户可能还要查原始记录。
 */
const LEGACY_NOTICE_RE = [
    /^[\s\u3000]*（已停止）[\s\u3000]*$/,
    /^[\s\u3000]*（上下文占用已达[^）]*）[\s\u3000]*$/,
    /^[\s\u3000]*（当前模型不接受图片[^）]*）[\s\u3000]*$/,
    /^[\s\u3000]*（\s*已中断[^）]*）[\s\u3000]*$/
];

function stripLegacyNotices(line) {
    const s = String(line || "").replace(/^[\s\u3000]+/, "").replace(/[\s\u3000]+$/, "");
    if (s === "") return "";                       // 纯空白行（心跳残留）直接丢
    for (const re of LEGACY_NOTICE_RE) if (re.test(s)) return "";
    return s;
}

// 旧版/异常流可能把协议 JSON 拼在正文同一行；先拆成独立行，
// 避免 {"aim_...} 被当成答案显示或写进历史。
function normalizeAimJsonLines(text) {
    return String(text || "").replace(/([^\n])\s*(\{"aim_)/g, "$1\n$2");
}

function stripAimJson(text) {
    if (!text) return "";
    const lines = normalizeAimJsonLines(text).split("\n");
    // JSON 行和空白行都要过，所以不能再用 indexOf 快速返回：
    // 那些只有空格的正文里没有协议 JSON，但照样要清。
    const out = [];
    for (const l of lines) {
        if (l.trim().startsWith('{"aim_')) continue;
        const s = stripLegacyNotices(l);
        if (s === "") continue;
        out.push(s);
    }
    return out.join("\n");
}

function parseSegments(all) {
    // 按时间顺序解析 AIM 输出：思考(aim_think) / 工具(aim_tool) / 普通文本。
    const lines = normalizeAimJsonLines(all).split("\n");
    const segs = [];
    let usage = null;
    let buf = [];
    // 一个 think 块结束后，下一条非空 aim_think 必须开新块；
    // 否则中间的 phase 被丢掉后，新思考会被拼进上一个块，造成“全部计到第一个”。
    let thinkClosed = false;
    // 本次解析中，仍在流式生成参数的工具卡片（gen_id -> tool 段）
    const genSegs = new Map();
    // 等模型的占位（aim_phase）必须**就地在位**插入，不能攒到末尾再 push：
    // 攒到末尾的话它永远排在所有内容后面，位置和真实时间线对不上。
    // 一旦来了真实内容，把"尾部那个占位"丢掉即可——每次解析都是全量重来，
    // 所以结果确定，不会重复堆占位。
    const dropTrailingPhase = () => {
        while (segs.length && segs[segs.length - 1].type === "phase") segs.pop();
    };
    const flushText = () => {
        if (!buf.length) return;
        const s = buf.join("\n").replace(/\s+$/, "");
        buf = [];
        if (s === "") return;
        dropTrailingPhase();
        segs.push({ type: "text", content: s });
    };
    /** 最近的一个思考块（不一定是最后一段：中间可能夹着占位）。 */
    const lastThink = () => {
        for (let k = segs.length - 1; k >= 0; k--) {
            if (segs[k].type === "think") return segs[k];
        }
        return null;
    };
    for (let i = 0; i < lines.length; i++) {
        const t = lines[i].trim();
        const isLast = i === lines.length - 1;
        // 凡是 {"aim_ 开头的协议行都由这里消费，绝不落到正文。
        // 以前只列了四个具体 key，多一个 aim_tool_start 就漏成正文里的原始 JSON。
        if (t.startsWith('{"aim_')) {
            try {
                const o = JSON.parse(t);
                if (o && typeof o.aim_think === "string") {
                    // 等模型的 phase 和真正的思考块要用同一个起点；
                    // 否则 phase 先数 2 秒，思考块又从 0 开始，看起来像“重置”。
                    const lastPhase = segs.length && segs[segs.length - 1].type === "phase"
                        ? segs[segs.length - 1] : null;
                    const phaseT0 = lastPhase && lastPhase.t0 ? lastPhase.t0 : 0;
                    flushText();
                    dropTrailingPhase();
                    const ms = typeof o.ms === "number" ? o.ms : 0;
                    // 流式思考结束时服务端补一条空文本 + 时长，只累加时间，不新增空块。
                    // 这里要"向前找最近的 think"：只看最后一段的话，中间一旦夹了
                    // 别的段（占位/正文），时长就丢了，思考块永远停不下来。
                    if (o.aim_think === "") {
                        const t = lastThink();
                        if (t) {
                            // 结束事件只应生效一次；用 max 而不是加法，
                            // 避免重复 end 事件把思考时长累计成两倍。
                            const elapsed = t.t0 ? Math.max(0, Date.now() - t.t0) : 0;
                            t.ms = Math.max(t.ms || 0, ms, elapsed);
                            t.ended = true;
                            if (o.open === true) t.forceOpen = true;
                        }
                        thinkClosed = true;
                        continue;
                    }
                    const last = segs[segs.length - 1];
                    if (last && last.type === "think" && !thinkClosed) {
                        // Android 的思考是逐 token 推的（stream=true），必须首尾相接；
                        // 用 \n\n 拼会变成一行一个词。桌面整段思考没有 stream 标记。
                        if (o.stream === true) last.content += o.aim_think;
                        else last.content += (last.content ? "\n\n" : "") + o.aim_think;
                        if (o.open === true) last.forceOpen = true;
                        // 流式 chunk 通常 ms=0；如果接口带了累计时长，取最大值，
                        // 绝不相加，否则一个思考块会被计成两次。
                        last.ms = Math.max(last.ms || 0, ms);
                        if (ms > 0 || o.end === true) last.ended = true;
                        if (typeof o.ts === "number" && !last.t0) last.t0 = o.ts;
                    } else {
                        segs.push({
                            type: "think", content: o.aim_think, ms: ms,
                            t0: phaseT0 || (typeof o.ts === "number" ? o.ts : 0),
                            ended: o.end === true,
                            forceOpen: o.open === true,
                        });
                        thinkClosed = false;
                    }
                    continue;
                }
                if (o && typeof o.aim_title === "string") {
                    flushText();
                    if (!titleFetched && o.aim_title.trim()) {
                        convTitle = o.aim_title.trim().slice(0, 20);
                        titleFetched = true;
                        try { updateTopTitle(); } catch (e) { }
                    }
                    continue;
                }
                if (o && o.aim_suggest && typeof o.aim_suggest === "object") {
                    flushText();
                    dropTrailingPhase();
                    const sg = o.aim_suggest;
                    segs.push({
                        type: "suggest",
                        label: String(sg.label || "继续").slice(0, 20),
                        message: String(sg.message || ""),
                        ts: typeof sg.ts === "number" ? sg.ts : Date.now(),
                    });
                    continue;
                }
                if (o && o.aim_plugin_progress && typeof o.aim_plugin_progress === "object") {
                    // Better-chat 等插件的检索/思考进度：只做过程展示，不写入历史。
                    flushText();
                    dropTrailingPhase();
                    const pr = o.aim_plugin_progress;
                    segs.push({ type: "progress", text: String(pr.text || ""), tool: String(pr.tool || "") });
                    continue;
                }
                if (o && o.aim_phase && typeof o.aim_phase === "object") {
                    // 模型还在算：先给一个会走秒的占位，别让界面干等。
                    // 就地插入，位置就是它真实出现的位置。
                    flushText();
                    dropTrailingPhase();
                    const pts = typeof o.aim_phase.ts === "number" ? o.aim_phase.ts : Date.now();
                    segs.push({ type: "phase", t0: pts });
                    thinkClosed = true;
                    continue;
                }
                if (o && o.aim_tool_gen && typeof o.aim_tool_gen === "object") {
                    dropTrailingPhase();
                    flushText();
                    const g = o.aim_tool_gen;
                    const gid = String(g.id || ("idx-" + (g.index ?? 0)));
                    let gs = genSegs.get(gid);
                    if (!gs) {
                        gs = {
                            type: "tool", key: "gen:" + gid, id: "gen:" + gid,
                            genId: gid, tool: String(g.tool || ""), input: {},
                            output: "", status: "running", running: true,
                            generating: true, genRaw: "", t0: Date.now(), ms: 0,
                        };
                        genSegs.set(gid, gs);
                        segs.push(gs);
                    }
                    if (g.tool) gs.tool = String(g.tool);
                    if (typeof g.delta === "string") gs.genRaw += g.delta;
                    continue;
                }
                if (o && o.aim_tool_start && typeof o.aim_tool_start === "object") {
                    dropTrailingPhase();
                    // 工具"开始执行"：先建卡片，界面才能立刻显示命令和秒表。
                    // 长命令（编译/下载）不能等跑完才出现。
                    flushText();
                    const st = o.aim_tool_start;
                    if (st.tool === "nameConversation") continue;
                    try { window.AaimPlugins && window.AaimPlugins.emit("tool-start", st); } catch (e) { }
                    let hitGen = null;
                    const gid = st.gen_id != null ? String(st.gen_id) : "";
                    if (gid && genSegs.has(gid)) hitGen = genSegs.get(gid);
                    if (!hitGen) {
                        for (let k = segs.length - 1; k >= 0; k--) {
                            const c = segs[k];
                            if (c.type === "tool" && c.generating && c.tool === st.tool) { hitGen = c; break; }
                        }
                    }
                    if (hitGen) {
                        if (hitGen.genId) genSegs.delete(hitGen.genId);
                        hitGen.id = st.id;
                        hitGen.tool = st.tool;
                        hitGen.input = st.input;
                        hitGen.output = "";
                        hitGen.status = "running";
                        hitGen.running = true;
                        hitGen.generating = false;
                        hitGen.t0 = typeof st.ts === "number" ? st.ts : hitGen.t0;
                        hitGen.ms = 0;
                        delete hitGen.genRaw;
                        delete hitGen.genId;
                    } else {
                        segs.push({
                            type: "tool", key: "tool:" + (st.id || (st.tool + "@" + Date.now())),
                            id: st.id, tool: st.tool, input: st.input,
                            output: "", status: "running", running: true,
                            t0: typeof st.ts === "number" ? st.ts : Date.now(), ms: 0
                        });
                    }
                    continue;
                }
                if (o && o.aim_tool && typeof o.aim_tool === "object") {
                    const tc = o.aim_tool;
                    if (tc.tool === "nameConversation") continue; // 隐藏命名工具
                    try { window.AaimPlugins && window.AaimPlugins.emit("tool-end", tc); } catch (e) { }
                    flushText();
                    dropTrailingPhase();
                    // 优先填回同一 id 的"运行中"卡片，避免同一工具出现两条
                    let hit = null;
                    for (let k = segs.length - 1; k >= 0; k--) {
                        const c = segs[k];
                        if (c.type === "tool" && c.running && !c.generating && tc.id && c.id === tc.id) { hit = c; break; }
                    }
                    if (hit) {
                        hit.output = tc.output; hit.status = tc.status;
                        hit.ms = tc.ms || (hit.t0 ? Date.now() - hit.t0 : 0);
                        hit.running = false;
                    } else {
                        segs.push({ type: "tool", id: tc.id, tool: tc.tool, input: tc.input, output: tc.output, status: tc.status, running: false, ms: tc.ms || 0 });
                    }
                    continue;
                }
                if (o && o.aim_usage && typeof o.aim_usage === "object") {
                    // usage 是"这一轮结束的统计"，它前面必须先把正文断段：
                    // 不 flushText 的话，usage 前后的正文会被 join 成同一个 text 段，
                    // 时间线位置全乱（只有这一个事件原来漏了 flush）。
                    flushText();
                    dropTrailingPhase();
                    // 合并而不是覆盖：后端每轮都发一次 ctx/ctx_limit，
                    // 但接口没返回 usage 时不会带 in/out——直接赋值会把上一轮
                    // 已经显示出来的输入/输出token抹掉，看起来像"数字跳回空白"。
                    usage = Object.assign({}, usage || {}, o.aim_usage);
                    continue;
                }
                if (o && o.aim_notice && typeof o.aim_notice === "object") {
                    // 运行状态（已停止/已压缩/警告/出错）不走正文：
                    // 以前这些是 emit 出来的纯文本，会存进历史、每次重新打开都重放一遍。
                    // 现在是结构化事件，只在本轮界面上显示一行，不落正文。
                    flushText();
                    dropTrailingPhase();
                    const nt = o.aim_notice;
                    segs.push({
                        type: "notice",
                        kind: String(nt.kind || "info"),
                        content: String(nt.text || ""),
                        ts: typeof nt.ts === "number" ? nt.ts : 0
                    });
                    continue;
                }
                if (o && o.aim_ping) continue;   // 心跳保活，界面什么都不做
            } catch (e) {
                if (isLast) continue; // 单行 JSON 尚未收全，等下一块
            }
            continue;   // 协议行没命中任何已知 key：丢掉，不进正文
        }
        buf.push(lines[i]);
    }
    flushText();
    return { segs: segs, usage: usage };
}

/**
 * 网络层错误翻译。
 * WebKit 里 fetch 失败只给一句 "Load failed"，用户完全不知道发生了什么——
 * 实际上绝大多数情况是后端在重启（我升级 jar 时就会这样），刷新一下即可。
 */
function netErrorText(e) {
    const m = String((e && e.message) || e || "");
    const netLike = (e && (e.name === "TypeError" || e.name === "NetworkError")) ||
        /load failed|failed to fetch|networkerror|network error|fetch failed/i.test(m);
    if (!netLike) return m || "未知错误";
    return "连接后端失败（服务可能刚重启）。\n\n" +
        "· 先刷新页面（Ctrl+Shift+R）再重发这条消息\n" +
        "· 还不行就看 设置 → 日志，最近几行会写明原因";
}

/**
 * 出错的提示追加在时间线末尾，而不是把整条消息替换掉。
 * 以前用 updateMsg() 直接重写 .body，一次 Load failed 就把
 * 前面已经跑过的工具卡片和思考全抹了——恰恰是最需要看的时候没了。
 */
function appendErrorBlock(el, text) {
    const body = el.querySelector(".body");
    if (!body) { updateMsg(el, text, true); return; }
    body.classList.add("timeline");
    let box = el._errBox;
    if (!box) {
        box = document.createElement("div");
        box.className = "err-block";
        el._errBox = box;
        body.appendChild(box);
    }
    box.innerHTML = renderMarkdown(text);
    try { scrollBottom(); } catch (e) { }
}

/** 把前端侧的失败也记进同一份日志，排查时不用猜是哪一端断的。 */
function reportClientError(msg, where) {
    try {
        fetch("/api/logs/client", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ msg: String(msg || ""), where: where || "" }),
        }).catch(() => { });
    } catch (e) { }
}

function icSpan(name) {
    const s = document.createElement("span");
    s.className = "seg-ic";
    s.innerHTML = ic(name);
    return s;
}

function chevSpan() {
    const s = document.createElement("span");
    s.className = "chev";
    s.innerHTML = ic("chevron");
    return s;
}

function toolLabel(name) {
    const map = {
        shell: "Shell", bash: "Bash", execute: "Execute", read: "Read", write: "Write",
        edit: "Edit", multiedit: "MultiEdit", patch: "Patch", grep: "Grep", glob: "Glob",
        list: "List", webfetch: "WebFetch", websearch: "WebSearch", task: "Task",
        todowrite: "TodoWrite", todoread: "TodoRead", delete: "Delete", move: "Move",
        spawnagent: "单发子 agent（已停用）", spawnagents: "同时派出子 agent", askagent: "子 agent 协作",
        listagents: "查看子 agent", closeagent: "结束子 agent", wakelater: "安排唤醒"
    };
    const key = String(name || "").toLowerCase();
    if (map[key]) return map[key];
    const pretty = key.replace(/[-_]+/g, " ").replace(/\b\w/g, c => c.toUpperCase());
    return pretty || "工具";
}

function fmtSec(ms) {
    if (ms === 0) return "0ms";
    if (!ms || ms < 0) return "";
    // 一秒以下显示毫秒：以前 300ms 会显示成 "0.0s"，看着像计时坏了
    if (ms < 1000) return Math.round(ms) + "ms";
    if (ms < 10000) return (ms / 1000).toFixed(1) + "s";
    if (ms < 60000) return Math.round(ms / 1000) + "s";
    const total = Math.floor(ms / 1000);
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const sec = total % 60;
    if (h) return h + "h" + (m ? " " + m + "m" : "") + (sec ? " " + sec + "s" : "");
    return m + "m" + (sec ? " " + sec + "s" : "");
}
function genToolKind(tool) {
    const t = String(tool || "").toLowerCase();
    if (t === "sh" || t === "shell") return "command";
    if (["writefile", "write", "appendfile", "editfile", "edit", "patch",
         "editdocument", "writedocument", "savedocument", "makepptx"].includes(t)) return "file";
    return "";
}
function genStatusText(tool) {
    return genToolKind(tool) === "command" ? "正在生成命令" : "正在生成文件";
}
/** 从流式尚未闭合的工具参数 JSON 里尽力取出某个字符串字段。 */
function partialJsonString(raw, keys) {
    const text = String(raw || "");
    for (const key of keys) {
        const re = new RegExp('"' + key + '"\\s*:\\s*"');
        const m = re.exec(text);
        if (!m) continue;
        let i = m.index + m[0].length;
        let out = "";
        while (i < text.length) {
            const c = text[i];
            if (c === '"') break;
            if (c.charCodeAt(0) === 92) {
                if (i + 1 >= text.length) break;
                const n = text[i + 1];
                if (n === "n") out += "\n";
                else if (n === "r") out += "\r";
                else if (n === "t") out += "\t";
                else if (n === "b") out += "\b";
                else if (n === "f") out += "\f";
                else if (n === "u") {
                    if (i + 6 > text.length) break;
                    const h = text.slice(i + 2, i + 6);
                    if (!/^[0-9a-fA-F]{4}$/.test(h)) { out += n; i += 2; continue; }
                    out += String.fromCharCode(parseInt(h, 16));
                    i += 6; continue;
                } else out += n;
                i += 2;
            } else {
                out += c;
                i++;
            }
        }
        return out;
    }
    return null;
}
function genPathText(s) {
    const p = partialJsonString(s && s.genRaw, ["path", "file"]);
    if (!p) return "";
    return String(p).split(/[\\/]/).pop() || String(p);
}
function genPreviewText(s) {
    const raw = String((s && s.genRaw) || "");
    const kind = genToolKind(s && s.tool);
    if (kind === "command") {
        const cmd = partialJsonString(raw, ["command", "cmd", "script"]);
        return cmd != null ? ("$ " + cmd) : "正在生成命令…";
    }
    const path = partialJsonString(raw, ["path", "file"]);
    let content = partialJsonString(raw, ["content"]);
    if (content === null) content = partialJsonString(raw, ["new_string"]);
    if (content === null) content = partialJsonString(raw, ["newString"]);
    if (content === null) content = partialJsonString(raw, ["patch_text"]);
    if (content === null) content = partialJsonString(raw, ["patchText"]);
    if (content === null) content = partialJsonString(raw, ["old_string"]);
    let out = "";
    if (path) out += "文件：" + path + "\n";
    if (content != null) out += content;
    else if (!out) out = "正在生成…";
    if (!out && raw) out = raw;
    if (out.length > 30000) {
        out = "…（前面已省略 " + (out.length - 30000) + " 字）\n" + out.slice(-30000);
    }
    return out || "正在生成…";
}
function fillGenPreview(n, s) {
    if (!n || !n.open) return;
    const pre = n.querySelector(".gen-preview");
    if (!pre) return;
    const txt = genPreviewText(s);
    if (pre._genRaw !== txt) {
        const stick = pre._stick !== false;
        pre.textContent = txt;
        pre._genRaw = txt;
        if (stick) pre.scrollTop = pre.scrollHeight;
    }
}
function stepLabelText(s) {
    if (s.type === "tool" && s.generating) {
        const base = genStatusText(s.tool);
        const p = genPathText(s);
        return p ? base + " · " + p : base;
    }
    const name = s.type === "phase" ? "思考中"
        : s.type === "think" ? "思考" : toolLabel(s.tool);
    // 思考过程不显示计时；工具卡片仍保留运行时长。
    if (s.type === "think" || s.type === "phase") return name;
    if (s.running) return name + " · 运行中 " + fmtSec(Math.max(1, Date.now() - (s.t0 || Date.now())));
    return s.ms ? name + " · " + fmtSec(s.ms) : name;
}
function stepLabel(s) {
    const el = document.createElement("span");
    el.className = "step-label";
    el.textContent = stepLabelText(s);
    return el;
}

function fmtTok(n) {
    n = n || 0;
    if (n >= 1e6) return (n / 1e6).toFixed(1) + "M";
    if (n >= 1e3) return (n / 1e3).toFixed(1) + "K";
    return String(n);
}
/** 价格显示小数位数（设置中心可调 0–8，默认 4）。 */
function priceDecimals() {
    let d = Number(config && config.price_decimals);
    if (!Number.isFinite(d)) d = 4;
    return Math.max(0, Math.min(8, Math.round(d)));
}
function fmtCny(n) {
    n = Number(n);
    if (!isFinite(n) || n <= 0) return "0";
    return n.toFixed(priceDecimals());
}
function costCurrency() {
    return String((config && config.cost_currency) || "CNY").toUpperCase() === "USD" ? "USD" : "CNY";
}
function usdRate() {
    const r = Number(config && config.usd_cny_rate);
    return Number.isFinite(r) && r >= 1 && r <= 20 ? r : 7.2;
}
function fmtCost(cny) {
    const n = Number(cny);
    const dec = priceDecimals();
    if (!isFinite(n) || n <= 0) return (costCurrency() === "USD" ? "$" : "¥") + (0).toFixed(dec);
    return costCurrency() === "USD" ? "$" + (n / usdRate()).toFixed(dec) : "¥" + n.toFixed(dec);
}
function costBoth(cny) {
    const n = Number(cny) || 0, dec = priceDecimals();
    return "≈¥" + n.toFixed(dec) + " / ≈$" + (n / usdRate()).toFixed(dec);
}

// i18n.js 加载失败或旧缓存时兜底，避免「Can't find variable: t」导致读取会话失败。
if (typeof window.t !== "function") {
    window.t = function (key) {
        var d = window.AAIM_I18N && window.AAIM_I18N.zh;
        return (d && d[key]) || key;
    };
}
function usageHtml(s) {
    const chip = (icon, main, sub, tip) =>
        `<span class="usage-chip" title="${esc(tip)}" data-tip="${esc(tip)}">` +
        ic(icon) + `<b>${main}</b>` + (sub ? `<i>${sub}</i>` : "") + `</span>`;
    const chips = [];
    if (s.ms) chips.push(chip("clock", fmtSec(s.ms), "", t("usage.elapsed") + " " + fmtSec(s.ms)));
    if (s.ctx) {
        const lim = s.ctx_limit || s.ctx_window || 0;
        const pct = lim ? (s.ctx / lim * 100).toFixed(1) : "";
        const tip = "上下文 " + fmtTok(s.ctx) + (lim ? " / " + fmtTok(lim) + " (" + pct + "%)" : "") +
            (s.estimated ? "（本地估算）" : "") +
            (s.peak_ctx && s.peak_ctx > s.ctx ? "；峰值 " + fmtTok(s.peak_ctx) : "") +
            (s.calls ? "；本轮调用 " + s.calls + " 次" : "");
        chips.push(chip("cpu", fmtTok(s.ctx), pct ? pct + "%" : "", tip));
    }
    const outTotal = (s.out_total != null ? Number(s.out_total) : (s.out != null ? Number(s.out) : null));
    const tokTip = "输入 " + fmtTok(s.in || 0) + "；" +
        (outTotal != null ? "总输出 " + fmtTok(outTotal) + "（本轮累计）" : "") +
        (s.out != null && outTotal != null && Number(s.out) !== outTotal ? "；末次输出 " + fmtTok(s.out) : "") +
        (s.session_out != null ? "；会话累计输出 " + fmtTok(s.session_out) : "") +
        (s.reason ? "；末次思考 " + fmtTok(s.reason) : "");
    if (s.in || outTotal != null || s.calls) {
        chips.push(chip("message",
            (s.calls ? s.calls + "次" : "") + (s.in ? " " + fmtTok(s.in) : "") + (outTotal != null ? "/" + fmtTok(outTotal) : ""),
            "", tokTip));
    }
    if (s.cache_r) {
        const hr = (s.hit_rate != null && isFinite(Number(s.hit_rate))) ? Number(s.hit_rate).toFixed(1) + "%" : "";
        const src = s.cache_source === "estimate" ? "（本地估算）" : "（厂商真实返回）";
        const tip = "缓存命中 " + fmtTok(s.cache_r) + " / " + fmtTok(s.in || s.cache_r) +
            (hr ? "（" + hr + "）" : "") + src;
        chips.push(chip("layers", hr || fmtTok(s.cache_r), "缓存", tip));
    }
    if (s.session_cny != null || s.turn_cny != null || s.cost) {
        const cny = s.session_cny != null ? Number(s.session_cny)
            : s.turn_cny != null ? Number(s.turn_cny) : Number(s.cost);
        const val = "≈" + fmtCost(cny);
        const tip = t("usage.cost") + " " + costBoth(cny) +
            (s.turn_cny != null ? "；本轮 " + costBoth(s.turn_cny) : "") +
            "；汇率 1 USD = " + usdRate() + " CNY；按 DeepSeek 官方价与真实缓存命中计算";
        chips.push(chip("chart", val, "", tip));
    }
    return '<div class="usage-line">' + chips.join("") + '</div>';
}
/**
 * 存历史前过滤掉「只对本轮有意义」的段。
 * notice 是运行状态（已停止/已压缩…），重开会话再显示一遍就是噪音；
 * phase 是「等模型」的占位，更不该留。
 */
function segsForStore(segs) {
    // 存历史前把「运行中」状态收掉：
    // 历史里的卡片是已结束的过去式，绝不能带着 running:true 落盘，
    // 否则下次打开这条会话，200ms 定时器会给它一直走秒。
    return (segs || [])
        .filter(s => s && s.type !== "notice" && s.type !== "phase" && s.type !== "progress" && !(s.type === "tool" && s.generating))
        .map(s => {
            if (!s) return s;
            let c = s;
            if (s.running || (s.type === "think" && s.ended === false)) {
                c = Object.assign({}, s);
                c.running = false;
                if (c.type === "tool" && !c.output) c.output = "（已中断，没有拿到结果）";
                if (c.type === "think") {
                    c.ended = true;
                    // 没有真实结束时长就记 0（未知），不要把开始 t0 连同历史存下去。
                    c.ms = Number.isFinite(c.ms) && c.ms > 0 ? c.ms : 0;
                }
            }
            return c;
        });
}

function plainNotice(text) {
    // notice 用 textContent 显示，模型写来的 **粗体** 和 `反引号` 会原样露出。
    // 这里只去掉这两类标记，不做完整 Markdown 渲染（状态提示只需要一行字）。
    return String(text || "").replace(/\*\*/g, "").replace(/`/g, "").trim();
}

function clipArg(v, n) {
    n = n || 240;
    let s = typeof v === "string" ? v : JSON.stringify(v);
    s = s == null ? "" : String(s);
    s = s.replace(/\s+/g, " ").trim();
    return s.length > n ? s.slice(0, n) + "…" : s;
}
function toolInputRows(tool, input) {
    const out = [], seen = new Set();
    const labels = {
        path: "路径", file: "文件", command: "命令", cmd: "命令", script: "脚本",
        url: "网址", query: "查询", q: "查询", text: "内容", content: "内容",
        title: "标题", app: "应用", selector: "选择器", timeout_sec: "超时",
        pid: "进程", window_id: "窗口", tree_format: "树格式",
        old_string: "原内容", new_string: "新内容", index: "步骤", status: "状态",
        evidence: "证据", steps: "步骤"}; 
    const add = (k, v) => {
        if (v === undefined || v === null || v === "") return;
        seen.add(k);
        out.push([labels[k] || k, v]);
    };
    const t = String(tool || "");
    if (t === "sh") {
        add("command", input.command || input.cmd || input.script);
        add("timeout_sec", input.timeout_sec);
    } else if (t === "webSearch") {
        add("query", input.query || input.q); add("count", input.count);
    } else if (t === "fetchUrl" || t === "browserOpen") {
        add("url", input.url); add("query", input.query);
    } else if (t === "browserClick" || t === "browserType") {
        add("selector", input.selector); add("text", input.text);
    } else if (t === "cuaCall") {
        add("tool", input.tool); add("args", input.args);
    } else if (t === "cuaSnapshot") {
        add("pid", input.pid); add("window_id", input.window_id); add("tree_format", input.tree_format);
    } else if (/^(readFile|writeFile|editFile|appendFile|renameFile|copyFile|readDocument|editDocument)$/.test(t)) {
        add("path", input.path || input.file); add("old_string", input.old_string);
        add("new_string", input.new_string); add("content", input.content);
    } else if (t === "remember" || t === "recall") {
        add("content", input.content); add("query", input.query);
    } else if (t === "planSet" || t === "planUpdate") {
        add("title", input.title); add("steps", input.steps); add("index", input.index);
        add("status", input.status); add("evidence", input.evidence);
    }
    Object.keys(input || {}).forEach(k => { if (!seen.has(k)) add(k, input[k]); });
    return out;
}
/** 工具参数用"键 → 值"的可读卡片展示，不再直接把整坨 JSON 摊开。 */
function renderToolInput(s, box) {
    const input = s.input && typeof s.input === "object" ? s.input : {};
    if (!Object.keys(input).length) return;
    const rows = toolInputRows(s.tool, input);
    if (!rows.length) return;
    const wrap = document.createElement("div");
    wrap.className = "tool-args" + (s.tool === "sh" ? " tool-sh" : "");
    rows.forEach(([k, v]) => {
        const row = document.createElement("div");
        row.className = "tool-arg";
        const key = document.createElement("span");
        key.className = "tool-arg-key";
        key.textContent = k;
        const val = document.createElement("span");
        val.className = "tool-arg-val";
        const text = typeof v === "string" ? v : JSON.stringify(v, null, 2);
        if (String(text).includes("\n") || String(text).length > 220) {
            const pre = document.createElement("pre");
            pre.className = "tool-arg-pre";
            pre.textContent = (k === "命令") ? ("sh " + text) : String(text).slice(0, 2000);
            val.appendChild(pre);
        } else {
            val.textContent = (k === "命令") ? ("sh " + text) : text;
        }
        row.append(key, val);
        wrap.appendChild(row);
    });
    box.appendChild(wrap);
    // 真要复制原始参数时再展开，避免一上来就满屏 JSON。
    const raw = document.createElement("details");
    raw.className = "tool-raw-details";
    const sum = document.createElement("summary");
    sum.textContent = "原始参数";
    const pre = document.createElement("pre");
    pre.className = "tool-raw";
    pre.textContent = JSON.stringify(input, null, 2);
    raw.append(sum, pre);
    box.appendChild(raw);
}

function ansiToHtml(text) {
    const raw = String(text == null ? "" : text);
    const re = /\x1b\[([0-9;]*)m/g;
    const color = {
        30: "ansi-black", 31: "ansi-red", 32: "ansi-green", 33: "ansi-yellow",
        34: "ansi-blue", 35: "ansi-magenta", 36: "ansi-cyan", 37: "ansi-white",
        90: "ansi-bright-black", 91: "ansi-bright-red", 92: "ansi-bright-green",
        93: "ansi-bright-yellow", 94: "ansi-bright-blue", 95: "ansi-bright-magenta",
        96: "ansi-bright-cyan", 97: "ansi-bright-white",
    };
    let out = "";
    let last = 0;
    let classes = [];
    const flush = (end) => {
        out += esc(raw.slice(last, end));
        last = end;
    };
    const open = () => {
        if (!classes.length) return "";
        return '<span class="' + classes.join(" ") + '">';
    };
    let m;
    while ((m = re.exec(raw))) {
        flush(m.index);
        if (classes.length) out += "</span>";
        classes = [];
        const codes = (m[1] || "0").split(";").filter(Boolean).map(Number);
        for (const c of codes) {
            if (c === 0) classes = [];
            else if (c === 1) classes.push("ansi-bold");
            else if (c === 2) classes.push("ansi-dim");
            else if (c === 3) classes.push("ansi-italic");
            else if (c === 4) classes.push("ansi-underline");
            else if (color[c]) classes.push(color[c]);
        }
        out += open();
        last = re.lastIndex;
    }
    flush(raw.length);
    if (classes.length) out += "</span>";
    return out;
}

function prettyToolOutput(text) {
    const t = String(text == null ? "" : text);
    const s = t.trim();
    if (s.startsWith("{") || s.startsWith("[")) {
        try { return JSON.stringify(JSON.parse(s), null, 2); } catch (e) { }
    }
    return t;
}

function toolPreviewLines(text, n) {
    const clean = String(text == null ? "" : text)
        .replace(/\x1b\[[0-9;]*m/g, "")
        .replace(/\r\n?/g, "\n");
    const lines = clean.split("\n");
    const head = lines.slice(0, n);
    if (lines.length > n) head.push("…");
    return head.join("\n");
}

function toolText(s) {
    const input = s && s.input && typeof s.input === "object" ? s.input : {};
    return input.command || input.cmd || input.script || "";
}

function shPreviewEl(s) {
    const wrap = document.createElement("div");
    wrap.className = "sh-preview";
    const cmd = document.createElement("div");
    cmd.className = "sh-preview-cmd";
    cmd.textContent = "$ " + toolPreviewLines(toolText(s), 2);
    const out = document.createElement("div");
    out.className = "sh-preview-out";
    out.textContent = toolPreviewLines(s.running ? "执行中…" : (s.output || "(无输出)"), 5);
    wrap.append(cmd, out);
    return wrap;
}

function updateShPreview(n, s) {
    const cmd = n.querySelector(".sh-preview-cmd");
    const out = n.querySelector(".sh-preview-out");
    if (cmd) cmd.textContent = "$ " + toolPreviewLines(toolText(s), 2);
    if (out) out.textContent = toolPreviewLines(s.running ? "执行中…" : (s.output || "(无输出)"), 5);
}

function fillToolBody(s, b) {
    renderToolInput(s, b);
    const op = document.createElement("pre");
    op.className = "tool-output";
    op.innerHTML = ansiToHtml(s.running ? "（执行中…）" : prettyToolOutput(s.output || "(无输出)"));
    b.appendChild(op);
    if (s.tool === "generateImage" && !s.running) {
        const m = String(s.output || "").match(/((?:\/[A-Za-z0-9_.\-]+)+\.(?:png|jpe?g|webp|gif|bmp))/i);
        if (m) {
            const img = document.createElement("img");
            img.className = "msg-image";
            img.src = "/api/file?path=" + encodeURIComponent(m[1]);
            img.alt = "生成图片";
            img.dataset.path = m[1];
            img.addEventListener("click", () => { try { openImagePreview(m[1], "生成图片"); } catch (e) { } });
            b.appendChild(img);
        }
    }
}

function segEl(s, lazy = false) {
    if (s.type === "usage") {
        const div = document.createElement("div");
        div.className = "usage";
        div.innerHTML = usageHtml(s);
        return div;
    }
    if (s.type === "think") {
        const d = document.createElement("details");
        const thinkStreaming = s.ended === false ||
            (s.ended === undefined && !s.ms && s.ms !== 0);
        d.className = "step think-box" + (thinkStreaming ? " streaming" : "");
        // 是否展开完全跟随「思考过程展开/折叠」设置；用户手动点开后不会被流式更新抢回去。
        d.open = s.forceOpen === true || !!config.expand_steps;
        d.addEventListener("toggle", () => { d._userToggled = true; });
        const sum = document.createElement("summary");
        sum.append(icSpan("brain"), stepLabel(s), chevSpan());
        const b = document.createElement("div");
        b.className = "think-body step-body";
        b._stick = true;
        b.addEventListener("scroll", () => {
            b._stick = (b.scrollHeight - b.scrollTop - b.clientHeight) < 28;
        });
        const fillThink = () => {
            if (b._filled) return;
            b._filled = true;
            b.textContent = s.content;
            if (thinkStreaming) {
                d.dataset.t0 = String(s.t0 || Date.now());
                b.scrollTop = b.scrollHeight;
            }
        };
        if (!lazy || d.open) fillThink();
        else d.addEventListener("toggle", () => { if (d.open) fillThink(); });
        d.append(sum, b);
        return d;
    }
    if (s.type === "suggest") {
        const box = document.createElement("div");
        box.className = "next-actions";
        const lab = document.createElement("span");
        lab.className = "next-actions-label";
        lab.textContent = "下一步";
        const row = document.createElement("div");
        row.className = "next-action-row";
        const b = document.createElement("button");
        b.type = "button";
        b.className = "chip next-action";
        b.textContent = s.label || "继续";
        b.dataset.message = s.message || "";
        row.appendChild(b);
        box.append(lab, row);
        return box;
    }
    if (s.type === "progress") {
        const div = document.createElement("div");
        div.className = "step progress-step";
        div.append(icSpan("search"), document.createTextNode(s.text || ""));
        return div;
    }
    if (s.type === "phase") {
        // 等模型时的占位：一行会走秒的「思考中 · 3.4s」，不做成可折叠块
        const div = document.createElement("div");
        div.className = "step phase-box running";
        div.dataset.t0 = String(s.t0 || Date.now());
        div.append(icSpan("brain"), stepLabel(s));
        return div;
    }
    if (s.type === "tool") {
        const generating = !!s.generating;
        const d = document.createElement("details");
        d.className = "step tool-box" + (s.tool === "sh" ? " sh-box" : "") +
            (generating ? " gen-box generating" : "") + (s.running ? " running" : "");
        // 生成中的卡片默认折叠，用户点哪一个才展开哪一个；执行卡片仍按设置。
        d.open = generating ? false : !!config.expand_tools;
        d._seg = s;
        // 计时靠 dataset 里的 t0/tool 本地刷新，不需要服务端再推数据
        if (s.running) { d.dataset.t0 = String(s.t0 || Date.now()); d.dataset.tool = s.tool || ""; }
        const sum = document.createElement("summary");
        const sp = icSpan("settings");
        if (generating) sp.classList.add("gen-spin");
        sum.append(sp, stepLabel(s), chevSpan());
        if (!generating && s.tool === "sh") sum.appendChild(shPreviewEl(s));
        const b = document.createElement("div");
        b.className = "tool-body step-body" + (generating ? " gen-body" : "");
        if (generating) {
            d._wasGen = true;
            const pre = document.createElement("pre");
            pre.className = "gen-preview";
            pre._stick = true;
            pre.addEventListener("scroll", () => {
                pre._stick = (pre.scrollHeight - pre.scrollTop - pre.clientHeight) < 28;
            });
            b.appendChild(pre);
            d._fillGen = () => fillGenPreview(d, d._seg || s);
            d.addEventListener("toggle", () => { if (d.open) d._fillGen(); });
        } else if (lazy && !d.open) {
            // 历史里大量收起的工具卡片：等到用户真正展开再生成参数/输出 DOM，
            // 否则一次载入上百张卡片会创建上万个隐藏节点，点开对话要卡好几秒。
            let filled = false;
            const fill = () => {
                if (filled) return;
                filled = true;
                fillToolBody(s, b);
            };
            d._lazyFill = fill;
            d.addEventListener("toggle", () => { if (d.open) fill(); });
        } else {
            fillToolBody(s, b);
        }
        d.append(sum, b);
        return d;
    }
    if (s.type === "notice") {
        // 一行紧凑的状态提示，不是正文，不进历史。
        const div = document.createElement("div");
        const kind = s.kind || "info";
        div.className = "notice notice-" + kind;
        const icon = kind === "error" ? "alert" : kind === "stop" ? "square" : "activity";
        div.append(icSpan(icon));
        const t = document.createElement("span");
        t.className = "notice-text";
        t.textContent = plainNotice(s.content || "");
        div.appendChild(t);
        return div;
    }
    const div = document.createElement("div");
    div.className = "seg-text";
    div.innerHTML = renderMarkdown(s.content || "");
    return div;
}

/**
 * 把还标着"运行中"的步骤收尾。
 * 请求断开、后端重启、用户点停止时，服务端不会再发结束事件，
 * 卡片就会永远走秒——用户看到的就是"一直在记"。
 */
function finalizeRunning(el, interrupted) {
    let segs = el._segs || [];
    let changed = false;
    const now = Date.now();
    // 工具参数还在生成就中断的卡片没有执行结果，结束时不留在时间线里。
    if (segs.some(s => s && s.type === "tool" && s.generating)) {
        segs = segs.filter(s => !(s && s.type === "tool" && s.generating));
        el._segs = segs;
        changed = true;
    }
    segs.forEach(s => {
        if (s && s.running) {
            s.running = false;
            s.ms = s.t0 ? Math.max(1, now - s.t0) : 0;
            if (interrupted && s.type === "tool" && !s.output) s.output = "（已中断，没有拿到结果）";
            changed = true;
        }
        // 思考块如果还挂着 streaming，回合已经结束就必须收尾；
        // 没有 ms 就记为 0（未知），避免下次打开时拿陈旧 t0 算出几百分钟。
        if (s && s.type === "think" && s.ended === false) {
            s.ended = true;
            s.ms = Number.isFinite(s.ms) && s.ms > 0 ? s.ms : 0;
            changed = true;
        }
    });
    // phase 只是"等模型"的占位，turn 结束后就没有意义了
    if (segs.some(s => s && s.type === "phase")) {
        el._segs = segs.filter(s => !(s && s.type === "phase"));
        changed = true;
    }
    if (changed) renderStream(el, el._segs || [], el._usage, true);
}

/**
 * 给一个段生成稳定的 DOM key。
 *
 * 这里**不能**用数组下标：parseSegments 每次都重新解析整段累积文本，
 * 而段的个数和顺序在流式期间会变——最典型的是 `phase`（等模型占位）
 * 一出现真实思考内容就被丢掉，后面每个段的下标全体左移。
 * 按下标对应的话，第 i 个 DOM 节点会被当成第 i 个段来更新，
 * 于是思考内容被写进 phase 占位（找 .think-body 找不到，内容永远不显示），
 * 秒数也画到别的卡片上——这就是「秒数完全乱套」的根因。
 *
 * think / text / phase 这类只用「同类型里第几个」做键：它们只会追加或
 * 就地增长，序号在流式过程中稳定；工具段有服务端给的 id，直接用 id。
 */
function segKey(s, ord) {
    if (s.type === "tool") return s.key || ("tool:" + (s.id || (s.tool + "@" + (s.t0 || 0))));
    if (s.type === "usage") return "usage";
    return s.type + "#" + ord;
}

function artifactPaths(segs) {
    // 产物只认 AI 在最终回答末尾写的「产物：」段；不再从工具输出里乱抓路径。
    const answer = (segs || []).filter(s => s.type === "text")
        .map(s => s.content || "").join("\n");
    const idx = Math.max(answer.lastIndexOf("产物："), answer.lastIndexOf("产物:"));
    if (idx < 0) return [];
    const tail = answer.slice(idx + 3);
    const paths = new Set();
    const re = /(?:\/(?:home|Users|root|opt|tmp|var|mnt|media|srv|data|private)\/[^\s"'<>，。；：)）\]`]+)|(?:[A-Za-z]:\\[^\s"'<>，。；：)）\]`]+)/g;
    let m;
    while ((m = re.exec(tail))) {
        let p = m[0].replace(/[.,;:，。；：）)\]]+$/, "");
        if (!p || p.includes("/api/") || p.includes("://")) continue;
        paths.add(p);
        if (paths.size >= 40) break;
    }
    return [...paths];
}

function renderArtifacts(el, segs) {
    const body = el.querySelector(".body");
    if (!body) return;
    let box = el.querySelector(".artifact-box");
    const paths = artifactPaths(segs);
    if (!paths.length) { if (box) box.remove(); return; }
    if (!box) {
        box = document.createElement("div");
        box.className = "artifact-box";
        body.appendChild(box);
    }
    box.innerHTML = '<div class="artifact-title">产物</div>' + paths.map(p => {
        const name = p.split(/[\\/]/).pop() || p;
        return '<button type="button" class="artifact-item" data-path="' + esc(p) + '" title="' + esc(p) + '">' +
            '<span class="artifact-name">' + esc(name) + '</span>' +
            '<span class="artifact-path">' + esc(p) + '</span></button>';
    }).join("");
}

async function openPath(path) {
    if (!path) return;
    // Android 的系统选择器本身就能保证 MIME/软件正确；桌面端交给 Agent 判断。
    if (IS_ANDROID && window.ChinAI3 && ChinAI3.openFile) {
        try {
            const r = ChinAI3.openFile(path);
            if (r) return;
        } catch (e) { }
    }
    const name = String(path).split(/[\\/]/).pop() || path;
    const prompt = [
        `打开产物文件：${path}`,
        `文件名：${name}`,
        "要求：先判断文件类型和扩展名，选择正确软件；",
        "优先调用 openArtifact 一次；失败最多再用两条命令；",
        "打开后确认对应窗口/进程；不要修改文件，不要做无关操作。",
    ].join("\n");
    try {
        send({ reuse: prompt, forceAgent: true, keepInput: true }).catch(e => {
            toast("打开失败：" + (e && e.message ? e.message : "未知错误"));
        });
    } catch (e) {
        toast("打开失败：" + (e && e.message ? e.message : "未知错误"));
    }
}

document.addEventListener("click", (e) => {
    const b = e.target && e.target.closest ? e.target.closest(".artifact-item") : null;
    if (!b) return;
    e.preventDefault();
    openPath(b.dataset.path || "");
});

function renderStream(el, segs, usage, done, opts) {
    // 增量渲染：只追加/更新，保留 <details> 的展开状态。
    const lazy = !!(opts && opts.lazy);
    el._segs = segs;
    el._usage = usage;
    const body = el.querySelector(".body");
    body.classList.add("timeline");
    const stick = followBottom;
    if (!el._nodes) { el._nodes = new Map(); body.innerHTML = ""; }
    const nodes = el._nodes;              // key -> DOM 节点

    const ord = {};                        // 每类段各自的序号
    const alive = new Set();               // 本次仍存在的 key

    for (let i = 0; i < segs.length; i++) {
        const s = segs[i];
        ord[s.type] = (ord[s.type] || 0) + 1;
        const key = segKey(s, ord[s.type]);
        alive.add(key);
        let n = nodes.get(key);
        if (!n) {
            n = segEl(s, lazy);
            n._type = s.type;
            if (s.type === "text") n._raw = s.content;
            nodes.set(key, n);
            body.appendChild(n);
        } else if (s.type === "think") {
            const tb = n.querySelector(".think-body");
            const ended = s.ended !== false;
            if (tb && tb.textContent !== s.content) {
                const stick = tb._stick !== false;
                tb.textContent = s.content;
                if (stick) tb.scrollTop = tb.scrollHeight;
            }
            const lab = n.querySelector(".step-label");
            if (lab) { const v = stepLabelText(s); if (lab.textContent !== v) lab.textContent = v; }
            n.classList.toggle("streaming", !ended);
            n._seg = s;
            if (s.t0 && n.dataset.t0 !== String(s.t0)) n.dataset.t0 = String(s.t0);
            else if (!ended && !n.dataset.t0) n.dataset.t0 = String(Date.now());
            // 生成结束：没被用户手动点过的话，回落到设置里的默认状态
            if (ended && !n._userToggled && !s.forceOpen && n.open !== !!config.expand_steps) {
                n.open = !!config.expand_steps;
            }
        } else if (s.type === "tool") {
            n._seg = s;
            const lab = n.querySelector(".step-label");
            if (lab) { const v = stepLabelText(s); if (lab.textContent !== v) lab.textContent = v; }
            const icn = n.querySelector(".seg-ic");
            if (s.generating) {
                n.classList.add("generating", "gen-box");
                n.classList.toggle("running", true);
                if (icn) icn.classList.add("gen-spin");
                n.dataset.t0 = String(s.t0 || Date.now());
                n.dataset.tool = s.tool || "";
                fillGenPreview(n, s);
            } else {
                if (n._wasGen) {
                    if (icn) icn.classList.remove("gen-spin");
                    const b = n.querySelector(".tool-body");
                    if (b) {
                        b.classList.remove("gen-body");
                        b.innerHTML = "";
                        fillToolBody(s, b);
                    }
                    if (s.tool === "sh") {
                        const sum = n.querySelector("summary");
                        if (sum && !sum.querySelector(".sh-preview")) sum.appendChild(shPreviewEl(s));
                    }
                    n._wasGen = false;
                    n._fillGen = null;
                }
                n.classList.remove("generating", "gen-box");
                // 跑完后把"执行中…"换成真实输出，保留 <details> 展开状态
                const op = n.querySelector(".tool-output");
                const ov = s.running ? "（执行中…）" : prettyToolOutput(s.output || "(无输出)");
                if (op && op._ansi !== ov) { op.innerHTML = ansiToHtml(ov); op._ansi = ov; }
                if (s.tool === "sh") updateShPreview(n, s);
                n.classList.toggle("running", !!s.running);
                if (s.running) { n.dataset.t0 = String(s.t0 || Date.now()); n.dataset.tool = s.tool || ""; }
                else { delete n.dataset.t0; }
            }
        } else if (s.type === "phase") {
            // 占位块必须跟着 seg 的 t0 更新。
            // 以前没有这个分支：节点被复用，dataset.t0 永远停在第一次的时间，
            // 于是第一个「思考中」一直往上累加（18s、几十秒都停不下来）。
            if (s.t0 && n.dataset.t0 !== String(s.t0)) n.dataset.t0 = String(s.t0);
            const lab = n.querySelector(".step-label");
            if (lab) {
                const v = "思考中";
                if (lab.textContent !== v) lab.textContent = v;
            }
        } else if (s.type === "usage") {
            const html = usageHtml(s);
            if (n._raw !== html) { n.innerHTML = html; n._raw = html; }
        } else if (s.type === "text") {
            if (n._raw !== s.content) { n.innerHTML = renderMarkdown(s.content || ""); n._raw = s.content; }
        }
        // 顺序对齐：段的位置变了就把节点挪过去（appendChild/insertBefore 会移动已有节点）
        const want = body.children[i];
        if (want !== n) body.insertBefore(n, want || null);
    }

    // 已经不存在于这次解析结果的段，把节点摘掉
    for (const [k, n] of Array.from(nodes)) {
        if (!alive.has(k)) { n.remove(); nodes.delete(k); }
    }

    if (usage) {
        let u = el._usageEl;
        if (!u) { u = document.createElement("div"); u.className = "usage"; el._usageEl = u; }
        const html = usageHtml(usage);
        if (u._raw !== html) { u.innerHTML = html; u._raw = html; }
        body.appendChild(u);
    } else if (el._usageEl) {
        el._usageEl.remove();
        el._usageEl = null;
    }
    const answer = segs.filter(s => s.type === "text").map(s => s.content).join("\n\n");
    el.dataset.raw = answer;
    const th = el.querySelector(".thinking");
    if (th) th.classList.toggle("hidden", done || segs.length > 0);
    renderArtifacts(el, segs);
    if (stick) scrollBottom();
}

function updateMsg(el, raw, done = false) {
    el.dataset.raw = stripTaskMarkers(raw);
    const body = el.querySelector(".body");
    if (body) {
        body.innerHTML = renderMarkdown(raw);
        linkifyImages(body);
    }
    const th = el.querySelector(".thinking");
    if (th) th.classList.toggle("hidden", !(raw === "" && !done));
    scrollBottom();
}

function delMsg(el) {
    const idx = [...msgList.children].indexOf(el);
    if (idx >= 0) {
        rememberDeletedMsg(messages[idx]);
        messages.splice(idx, 1);
    }
    selectedMsgs.delete(el);
    el.remove();
    refreshSelectUI();
    syncEmpty();
    if (messages.length) updateHistorySave(false, runOf(convId) || null);
}

function copyText(t) {
    const done = () => toast("已复制");
    const fallback = () => {
        try {
            const ta = document.createElement("textarea");
            ta.value = t;
            ta.style.position = "fixed";
            ta.style.opacity = "0";
            document.body.appendChild(ta);
            ta.select();
            document.execCommand("copy");
            document.body.removeChild(ta);
            done();
        } catch (e) { toast("复制失败"); }
    };
    // 优先走本地后端（WebKit 下 navigator.clipboard 常被拒），失败再退回浏览器剪贴板
    (async () => {
        try {
            const r = await fetch("/api/clipboard/set", {
                method: "POST", headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ text: t })
            });
            const d = await r.json();
            if (d && d.ok) { done(); return; }
        } catch (e) { }
        if (navigator.clipboard && navigator.clipboard.writeText) {
            navigator.clipboard.writeText(t).then(done, fallback);
        } else {
            fallback();
        }
    })();
}
window.__chinaiCopyText = copyText;

function retry(el) {
    if (messages.length) rememberDeletedMsg(messages[messages.length - 1]);
    messages.pop();
    el.remove();
    if (!messages.length) return;
    const lastUser = [...messages].reverse().find(m => m.role === "user");
    if (lastUser) send({ reuse: lastUser.content, addUser: false, keepInput: true });
}

/* ================= 多选（消息） ================= */
function toggleSelect(el) {
    if (selectedMsgs.has(el)) { selectedMsgs.delete(el); el.classList.remove("selected"); }
    else { selectedMsgs.add(el); el.classList.add("selected"); }
    refreshSelectUI();
}
function refreshSelectUI() {
    batchBar.classList.toggle("hidden", selectedMsgs.size === 0);
    selCount.textContent = selectedMsgs.size;
}
function batchDelete() {
    for (const el of [...selectedMsgs]) {
        const idx = [...msgList.children].indexOf(el);
        if (idx >= 0) {
            rememberDeletedMsg(messages[idx]);
            messages.splice(idx, 1);
        }
        el.remove();
    }
    selectedMsgs.clear();
    refreshSelectUI();
    syncEmpty();
    if (messages.length) updateHistorySave(false, runOf(convId) || null);
}
function batchCopy() {
    const text = [...selectedMsgs].map(el => stripAimJson(el.dataset.raw || "")).join("\n\n");
    copyText(text);
    selectedMsgs.clear();
    [...msgList.children].forEach(el => el.classList.remove("selected"));
    refreshSelectUI();
}

/* ================= 发送 / 流式 ================= */
async function nameConversationIfNew(ctx, ready) {
    const c = ctx || { id: convId, messages, title: convTitle, titleFetched };
    if (c.titleFetched || c.title) return;
    c.titleFetched = true;
    const firstUser = (c.messages || []).find(m => m.role === "user");
    if (!firstUser) { c.titleFetched = false; return; }
    try {
        // 立刻发起命名，和正文流并行；不阻塞发送。
        const d = await api("/api/title", { method: "POST", body: JSON.stringify({ text: firstUser.content }) });
        if (!d || !d.title) { c.titleFetched = false; return; }
        // 先等首条消息落盘完成，再改标题，避免保存和重命名乱序互相覆盖。
        if (ready) { try { await ready; } catch (e) { } }
        if (c.deleted) return; // 对话已被删除时不重建、不重命名
        c.title = d.title;
        // 只改标题，不把整段 messages 重传一遍。
        if (c.id != null) {
            const r = await api("/api/history/" + encodeURIComponent(c.id) + "/rename", {
                method: "POST", body: JSON.stringify({ title: d.title }),
            }).catch(() => null);
            if (!r || !r.ok) updateHistorySave(false, c);
        } else {
            updateHistorySave(false, c);
        }
        // 只有这个对话正开着时才改顶栏；后台对话命名不能把当前页标题改掉。
        if (String(c.id) === String(convId)) {
            convTitle = d.title;
            titleFetched = true;
            try { updateTopTitle(); } catch (e) { }
        }
        try { refreshHistory(); } catch (e) { }
    } catch (e) {
        c.titleFetched = false; // 失败保留默认标题，流结束后还能再试
    }
}

async function send(opt = {}) {
    let text = opt.reuse || input.value.trim();
    const forceAgent = !!opt.forceAgent;
    const filesAtStart = opt.files || attachedFiles;
    // Chat 模式遇到明确的“去操作”请求时，本轮自动交给 Agent；普通问答仍走 Chat。
    const myKey = runKeyOf(convId);
    // 同一个对话还在跑：排队；**别的**对话在跑不影响这里，直接并行发。
    if (activeRuns.has(myKey)) {
        if (opt.fromQueue) return;
        if (!text && !filesAtStart.length) { toast("当前对话还在运行；输入内容后会排队发送"); return; }
        enqueueSend(text, filesAtStart);
        if (!opt.keepInput) { input.value = ""; autosize(); }
        attachedFiles = [];
        renderFileChips();
        syncEmpty();
        return;
    }
    // Android 后端只有一个回合：别的对话还在跑时，这里只排队，不并行发。
    if (IS_ANDROID && activeRuns.size > 0) {
        if (!text && !filesAtStart.length) return;
        enqueueSend(text, filesAtStart);
        if (!opt.keepInput) { input.value = ""; autosize(); }
        attachedFiles = [];
        renderFileChips();
        return;
    }
    // 空闲时如果有积压的队列，先让队列走：否则用户随手发一条空消息
    // 就会让「上一条该自动发的」继续卡着（下面几个 return 都不经过 finally）。
    if (getSendQueue().length) { flushSendQueue(); return; }
    const turnStart = messages.length;
    let turnCommitted = false;
    const hasFiles = filesAtStart.length > 0;
    // 隐藏注入不阻塞发送：输入框空着但带了上下文时也允许直接发
    let hasInject = false;
    try {
        const st = await api(`/api/inject/status?since=${injectSeq}&_=${Date.now()}`);
        hasInject = !!(st && st.pending);
    } catch (e) { }
    if (!text && !hasFiles && !hasInject) return;
    // 功能#1：开启时，把活动上下文拼接进消息（不改输入框）
    if (ctxShareOn) {
        try {
            const withCtx = await appendCtxToMessage(text);
            if (withCtx && withCtx !== text) text = withCtx;
        } catch (e) {}
    }
    // 界面上下文（tine tree）：点 🌐 读取一次，下条消息自动前置给 AI
    try {
        const tk = await api("/api/ctx-tine/peek", { method: "POST" }).catch(() => null);
        if (tk && tk.ok && tk.text) {
            text = "【界面上下文（当前窗口控件树，供参考）】\n" + tk.text.slice(0, 3000) + "\n\n" + text;
        }
    } catch (e) {}
    if (!opt.keepInput) {
        input.value = "";
        autosize();
    }

    const files = filesAtStart;
    // 文件信息并入同一条 user 消息，避免引擎只取"最后一条user"时丢失文本
    let userText = text;
    if (files.length) {
        const note = files.map(f => `${f.name}（${f.path}）`).join("\n");
        userText = text ? (text + "\n\n" + note) : note;
    }
    if (opt.addUser !== false) {
        addMessage("user", userText);
        messages.push({ role: "user", content: userText });
    }
    try {
        window.AaimPlugins && window.AaimPlugins.emit("turn-start", { text: userText });
    } catch (e) { }
    // 只有普通发送才清空输入框上的附件；队列重放用的是 opt.files，
    // 此时用户在等待期间新加的文件必须留给下一条。
    if (!opt.files) {
        attachedFiles = [];
        renderFileChips();
    }
    // 注入已被后端 take 走，本地标记同步清掉
    if (hasInject) { injectSeq = 0; renderInject({ pending: false }); }
    syncEmpty();

    const el = addMessage("assistant", "");
    const thinking = el.querySelector(".thinking");
    if (thinking) thinking.classList.remove("hidden");

    /* 这个回合属于哪个对话：所有写入都用 run.*，切换对话后全局
       messages / convId 会变，但后台这一轮仍然写回自己的记录。 */
    const run = {
        id: convId,
        messages,
        title: convTitle,
        titleFetched: titleFetched,
        rev: convRev,
        controller: new AbortController(),
        el,
        startedAt: Date.now(),
        stopping: false,
        streamTimeout: false,
    };
    activeRuns.set(myKey, run);
    syncRunUI();
    let lastRichDraftAt = 0;
    // 先把用户消息落盘：历史列表能立刻看到这条对话，并显示运行中转圈。
    const firstSave = updateHistorySave(true, run);
    refreshHistory();
    // 新对话第一条消息发出后立刻异步命名，不等待整轮回答结束。
    nameConversationIfNew(run, firstSave);

    // 流式连接假死兜底：后端每 2 秒发一次 aim_ping，正常长任务不会触发。
    // 以前 reader.read() 卡住时 finally 永远不跑，generating 一直是 true，
    // 思考/工具/总耗时就全部停不下来。
    let lastStreamAt = Date.now();
    const idleTimer = setInterval(() => {
        if (Date.now() - lastStreamAt > 60000) {
            run.streamTimeout = true;
            try { run.controller.abort(); } catch (e) { }
        }
    }, 5000);

    try {
        const res = await fetch("/api/chat", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
                messages: apiMessages(run.messages),
                model: currentModel(),
                engine: config.engine,
                mode: (forceAgent || !chatModeOn()) ? "agent" : "chat",
                files: files.map(f => f.path),
                /* 服务端用 id 写崩溃恢复草稿；即使页面/电脑崩了也能找回这一轮。 */
                id: run.id,
                title: historyTitle(run),
                /* 每个对话一个 sid：同一窗口里并行跑多个对话时，服务端按它隔离回合。
                   以前只按窗口隔离，所以一个窗口同时只能跑一个对话。 */
                sid: chatSid(run.id),
                /* 语音通话：服务端据此把回答压短、关掉深度推理。 */
                voice: !!opt.voice,
            }),
            signal: run.controller.signal,
        });
        if (!res.ok || !res.body) throw new Error("请求失败");
        const reader = res.body.getReader();
        const dec = new TextDecoder();
        let all = "", segs = [], usage = null;
        let lastPaintAt = 0;
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            lastStreamAt = Date.now();
            all += dec.decode(value, { stream: true });
            // 50ms 合帧：模型可能每几毫秒吐一个小 chunk。每个 chunk 都重解析
            // 整段 Markdown 会不停重建 DOM，长回答时代码块闪烁、滚动发抖。
            const now = Date.now();
            if (now - lastPaintAt >= 50) {
                ({ segs, usage } = parseSegments(all));
                renderStream(el, segs, usage, false);
                lastPaintAt = now;
            }
            if (Date.now() - lastRichDraftAt > 1500) {
                lastRichDraftAt = Date.now();
                saveRichDraft(run, el, segs, usage);
            }
        }
        ({ segs, usage } = parseSegments(all));
        renderStream(el, segs, usage, true);
        finalizeRunning(el, false);
        run.messages.push({ role: "assistant", content: el.dataset.raw || "", segs: segsForStore(segs), usage: usage });
        turnCommitted = true;
        if (!run.deleted) {
            updateHistorySave(false, run);
            nameConversationIfNew(run);
        }
    } catch (e) {
        try { finalizeRunning(el, true); } catch (err) { }
        if (e.name !== "AbortError") {
            const friendly = netErrorText(e);
            appendErrorBlock(el, friendly);
            // 网络层失败（Load failed）多半是后端重启/挂掉，记一条便于排查
            if (friendly !== e.message) reportClientError(e.message, "chat");
        } else {
            if (run.streamTimeout) {
                appendErrorBlock(el, "连接超时：超过 60 秒没有收到后端数据，已停止计时。");
            } else {
                // 手动按停：保留已生成的思考/工具/正文时间线，并记入历史
                if ((el._segs || []).length || el._usage) renderStream(el, el._segs || [], el._usage, true);
                else renderStream(el, [{ type: "notice", kind: "stop", content: "（已停止）" }], null, true);
            }
            const partial = el.dataset.raw || "";
            if (!turnCommitted && partial) {
                const rec = { role: "assistant", content: partial, segs: segsForStore(el._segs || []), usage: el._usage || null };
                let idx = -1;
                for (let i = run.messages.length - 1; i >= turnStart; i--) {
                    if (run.messages[i] && run.messages[i].role === "assistant") { idx = i; break; }
                }
                if (idx >= 0) run.messages[idx] = rec;
                else run.messages.push(rec);
            }
            if (!run.deleted && run.messages.length) updateHistorySave(true, run);
        }
    } finally {
        clearInterval(idleTimer);
        activeRuns.delete(myKey);
        // 只有当前打开的就是这个对话时才动界面；后台结束不能清掉别的对话的状态。
        if (String(run.id) === String(convId)) {
            // 切换回来过的话，messages 是历史里的数组；把后台回合的完整消息
            // 收回来，否则紧接着发下一条会丢上一轮回答的上下文。
            if (messages !== run.messages) messages = run.messages;
            syncRunUI();
            // 让 UI 层在“正在生成”变 false 之后再跑一次 scan/折叠：
            // 流式最后一次 DOM 变更可能发生在 stop 按钮隐藏之前，那时还折叠不了。
            try { document.dispatchEvent(new Event("aaim:turn-done")); } catch (e) { }
            try { flushSendQueue(); } catch (e) { }
        } else if (!runOf(convId) && getSendQueue().length) {
            // Android（单回合）会在别的对话运行时把消息排进当前对话；
            // 后台回合结束后，当前对话空闲就把队列接着发出去。
            try { flushSendQueue(); } catch (e) { }
        }
        refreshHistory();
    }
}

/** 按「当前对话」同步发送/停止按钮与 generating 标记。 */
function syncRunUI() {
    const run = runOf(convId);
    generating = !!run;
    controller = run ? run.controller : null;
    if (sendBtn) sendBtn.classList.remove("hidden");
    if (stopBtn) stopBtn.classList.toggle("hidden", !run);
    setQueueMode(!!run);
    renderSendQueue();
}

async function stop() {
    const run = runOf(convId);
    if (!run) return;
    run.stopping = true;
    if (stopBtn) stopBtn.classList.add("hidden");
    setQueueMode(false);
    if (run.controller) { try { run.controller.abort(); } catch (e) { } }
    /* 只停这个对话的回合：并行运行时不能把别的对话一起停掉 */
    try {
        await fetch("/api/stop", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ sid: chatSid(run.id) }),
        });
    } catch (e) { }
    try { flushSendQueue(); } catch (e) { }
}
// 显式暴露给通话逻辑：window.stop 是浏览器原生的“停止加载”，
// 不能再靠同名全局函数去调 Agent 的停止。
window.AaimStop = stop;

/* ================= 朗读 TTS（已移除） ================= */

/* ================= 文件上传 ================= */
function renderFileChips() {
    fileChips.innerHTML = "";
    attachedFiles.forEach((f, i) => {
        const c = document.createElement("span");
        c.className = "file-chip";
        const n = document.createElement("span");
        n.className = "n"; n.textContent = f.name;
        const nm = f.path || f.name || "";
        const isImg = /\.(png|jpe?g|webp|gif|bmp)$/i.test(nm);
        if (isImg) {
            const im = document.createElement("img");
            im.className = "chip-thumb";
            im.alt = "";
            im.src = "/api/file?path=" + encodeURIComponent(f.path || "");
            im.addEventListener("click", () => openImagePreview(f.path, f.name));
            c.appendChild(im);
        } else {
            // 非图片附件给一个类型徽标（参考页 .attach .a .artico）。
            // 以前只有图片有缩略图，md/pdf/zip 就是一串文字，
            // 一排附件里分不出哪个是哪种文件。
            const badge = document.createElement("span");
            badge.className = "chip-kind";
            const ext = (nm.split(".").pop() || "").toLowerCase();
            badge.textContent = ext.slice(0, 4).toUpperCase() || "FILE";
            c.appendChild(badge);
        }
        const x = document.createElement("button");
        x.className = "x"; x.textContent = "\u00d7";   // × 删除按钮
        x.addEventListener("click", () => {
            attachedFiles.splice(i, 1);
            renderFileChips();
        });
        if (isImg) { c.title = f.name || "图片"; c.append(x); }
        else c.append(n, x);
        fileChips.appendChild(c);
    });
    fileBar.classList.toggle("hidden", attachedFiles.length === 0);
}


/* ================= 图片预览 / 裁剪 / 圈画 ================= */
let imageEdit = { path: "", name: "", img: null, mode: "view", rect: null, drawing: false };
function openImagePreview(path, name) {
    if (!path) return;
    const modal = document.getElementById("imagePreviewModal");
    const canvas = document.getElementById("imagePreviewCanvas");
    if (!modal || !canvas) return;
    modal.classList.remove("hidden");
    imageEdit.path = path;
    imageEdit.name = name || (path.split("/").pop() || "image.jpg");
    imageEdit.mode = "view";
    imageEdit.rect = null;
    const apply = document.getElementById("imagePreviewApply");
    if (apply) apply.classList.add("hidden");
    const img = new Image();
    img.onload = () => {
        const max = 1200;
        const scale = Math.min(1, max / Math.max(img.width, img.height));
        canvas.width = Math.max(1, Math.round(img.width * scale));
        canvas.height = Math.max(1, Math.round(img.height * scale));
        const ctx = canvas.getContext("2d");
        ctx.clearRect(0, 0, canvas.width, canvas.height);
        ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
        imageEdit.img = img;
    };
    img.src = "/api/file?path=" + encodeURIComponent(path) + "&t=" + Date.now();
}
function closeImagePreview() {
    const modal = document.getElementById("imagePreviewModal");
    if (modal) modal.classList.add("hidden");
}
function imageEditMode(mode) {
    imageEdit.mode = mode;
    imageEdit.rect = null;
    const apply = document.getElementById("imagePreviewApply");
    if (apply) apply.classList.remove("hidden");
    const canvas = document.getElementById("imagePreviewCanvas");
    if (!canvas || !imageEdit.img) return;
    const ctx = canvas.getContext("2d");
    ctx.drawImage(imageEdit.img, 0, 0, canvas.width, canvas.height);
}
function installImageEditor() {
    const canvas = document.getElementById("imagePreviewCanvas");
    if (!canvas || canvas._bound) return;
    canvas._bound = true;
    const pos = (e) => {
        const r = canvas.getBoundingClientRect();
        return { x: (e.clientX - r.left) * canvas.width / r.width, y: (e.clientY - r.top) * canvas.height / r.height };
    };
    canvas.addEventListener("pointerdown", (e) => {
        if (imageEdit.mode === "view") return;
        const p = pos(e);
        imageEdit.drawing = true;
        if (imageEdit.mode === "crop") imageEdit.rect = { x: p.x, y: p.y, w: 0, h: 0 };
    });
    canvas.addEventListener("pointermove", (e) => {
        if (!imageEdit.drawing || !imageEdit.img) return;
        const p = pos(e), ctx = canvas.getContext("2d");
        if (imageEdit.mode === "crop") {
            const r = imageEdit.rect;
            r.w = p.x - r.x; r.h = p.y - r.y;
            ctx.drawImage(imageEdit.img, 0, 0, canvas.width, canvas.height);
            ctx.strokeStyle = "#007aff"; ctx.lineWidth = 2;
            ctx.strokeRect(r.x, r.y, r.w, r.h);
        } else if (imageEdit.mode === "draw") {
            const last = imageEdit.last || p;
            ctx.strokeStyle = "#ff3b30"; ctx.lineWidth = 4; ctx.lineCap = "round";
            ctx.beginPath(); ctx.moveTo(last.x, last.y); ctx.lineTo(p.x, p.y); ctx.stroke();
            imageEdit.last = p;
        }
    });
    canvas.addEventListener("pointerup", () => { imageEdit.drawing = false; imageEdit.last = null; });
    const done = document.getElementById("imagePreviewDone");
    if (done) done.addEventListener("click", closeImagePreview);
    const close = document.getElementById("imagePreviewClose");
    if (close) close.addEventListener("click", closeImagePreview);
    const crop = document.getElementById("imagePreviewCrop");
    if (crop) crop.addEventListener("click", () => imageEditMode("crop"));
    const draw = document.getElementById("imagePreviewDraw");
    if (draw) draw.addEventListener("click", () => imageEditMode("draw"));
    const retake = document.getElementById("imagePreviewRetake");
    if (retake) retake.addEventListener("click", () => {
        closeImagePreview();
        try { window.ChinAI3 && window.ChinAI3.pickCamera && window.ChinAI3.pickCamera(); }
        catch (e) { toast("无法启动相机"); }
    });
    const apply = document.getElementById("imagePreviewApply");
    if (apply) apply.addEventListener("click", async () => {
        if (!canvas) return;
        const out = document.createElement("canvas");
        const ctx = out.getContext("2d");
        if (imageEdit.mode === "crop" && imageEdit.rect) {
            const r = imageEdit.rect;
            let x = Math.min(r.x, r.x + r.w), y = Math.min(r.y, r.y + r.h);
            let w = Math.abs(r.w), h = Math.abs(r.h);
            if (w < 10 || h < 10) { toast("请拖出一个裁剪区域"); return; }
            w = Math.min(w, canvas.width - x); h = Math.min(h, canvas.height - y);
            out.width = Math.round(w); out.height = Math.round(h);
            ctx.drawImage(imageEdit.img, x * imageEdit.img.width / canvas.width,
                y * imageEdit.img.height / canvas.height, w * imageEdit.img.width / canvas.width,
                h * imageEdit.img.height / canvas.height, 0, 0, out.width, out.height);
        } else {
            out.width = canvas.width; out.height = canvas.height;
            ctx.drawImage(canvas, 0, 0);
        }
        out.toBlob(async (blob) => {
            if (!blob) return;
            const fd = new FormData();
            fd.append("files", blob, imageEdit.name.replace(/\.[^.]+$/, "") + "-edited.jpg");
            const r = await fetch("/api/upload", { method: "POST", body: fd });
            const d = await r.json();
            const f = d && d.files && d.files[0];
            if (f && typeof attachedFiles !== "undefined") {
                const i = attachedFiles.findIndex(x => x.path === imageEdit.path);
                if (i >= 0) attachedFiles[i] = { name: f.name, path: f.path };
                else attachedFiles.push({ name: f.name, path: f.path });
                if (typeof renderFileChips === "function") renderFileChips();
                openImagePreview(f.path, f.name);
                toast("已保存编辑后的图片");
            }
        }, "image/jpeg", 0.92);
    });
}
function linkifyImages(body) {
    if (!body) return;
    const re = /((?:\/[A-Za-z0-9_.\-]+)+\.(?:png|jpe?g|webp|gif|bmp))/gi;
    body.innerHTML = body.innerHTML.replace(re, (m, p) =>
        ' <img class="msg-image" src="/api/file?path=' + encodeURIComponent(p) + '" data-path="' + p + '" alt="' + p.split('/').pop() + '"> ');
    body.querySelectorAll(".msg-image").forEach(img => {
        img.addEventListener("click", () => openImagePreview(img.dataset.path, img.alt));
    });
}

function uploadFiles(fileList) {
    if (!fileList || !fileList.length) return;
    const fd = new FormData();
    for (const f of fileList) fd.append("files", f);
    fetch("/api/upload", { method: "POST", body: fd })
        .then(r => r.json())
        .then(d => {
            const items = (d && d.files) || [];
            if (d && d.ok && items.length) {
                attachedFiles.push(...items);
                renderFileChips();
                toast(`已上传 ${items.length} 个文件`);
            } else if (d && d.error) {
                toast("上传失败: " + d.error);
            } else {
                toast("上传失败（服务器未返回文件）");
            }
        })
        .catch((e) => { console.error("[upload]", e); toast("上传失败: " + (e && e.message || "网络错误")); });
}

function pasteClipboardImage(silent) {
    fetch("/api/paste-image", { method: "POST" })
        .then(r => r.json())
        .then(d => {
            if (d && d.ok && d.path) {
                attachedFiles.push({ name: d.name || d.path.split("/").pop(), path: d.path });
                renderFileChips();
                toast("已从剪贴板附加截图");
            } else if (!silent) {
                toast((d && d.error) ? ("粘贴图片失败: " + d.error) : "剪贴板里没有图片");
            }
        })
        .catch((e) => { console.error("[paste-image]", e); if (!silent) toast("读取剪贴板图片失败"); });
}

async function pickFiles() {
    // 桌面版优先调用系统文件选择器：拿到的**原路径**直接发给 AI，
    // 不再复制到 ~/.aaim/uploads（粘贴/拖拽的图片仍走上传）。
    try {
        const d = await api("/api/pick-files", { method: "POST" });
        if (d && d.ok && Array.isArray(d.files) && d.files.length) {
            d.files.forEach(f => {
                if (f && f.path) attachedFiles.push({ name: f.name || baseName(f.path), path: f.path });
            });
            renderFileChips();
            return;
        }
        if (d && d.canceled) return;
    } catch (e) { /* 老版本后端/浏览器预览：退回 <input type=file> */ }

    const inp = document.createElement("input");
    inp.type = "file";
    inp.multiple = true;
    inp.style.display = "none";
    document.body.appendChild(inp);   // WebKit 需在 DOM 中才能稳定弹出选择器
    inp.onchange = () => {
        if (inp.files.length) uploadFiles(inp.files);
        document.body.removeChild(inp);
    };
    inp.oncancel = () => { document.body.removeChild(inp); };
    inp.click();
}

/* ================= 历史 ================= */
let historyCache = [];
let convTitle = "";
let titleFetched = false;
let historyMulti = false;

/* 会话/消息稳定 id。
 * 参考 OpenCode：会话与消息都由稳定 id 标识，服务端按 id 合并，客户端重试是幂等的。
 * 以前每次 newChat 都用 Date.now()，同一毫秒/重复点击/多标签页可能撞 id 或产生
 * 两条完全一样的会话；这里用 毫秒*1000 + 进程内随机盐/计数，并保持在 JS 安全整数内。 */
let _convIdSeq = Math.floor(Math.random() * 900) + 1;
function nextConvId() {
    _convIdSeq = (_convIdSeq % 999) + 1;
    return Date.now() * 1000 + _convIdSeq;
}
function newMsgMid() {
    try {
        if (window.crypto && crypto.randomUUID) return "m_" + crypto.randomUUID().replace(/-/g, "").slice(0, 22);
    } catch (e) { }
    return "m_" + Date.now().toString(36) + Math.random().toString(36).slice(2, 12);
}
let convId = nextConvId();
let convRev = 0;
/** 每个会话待同步的消息删除（mid）。删除必须显式告诉服务端，旧快照/重试不能抹掉新消息。 */
const deletedHistoryMids = new Map();

function ensureMsgId(m) {
    if (m && typeof m === "object" && !m.mid) m.mid = newMsgMid();
    return m;
}
function ensureMsgIds(msgs) {
    (msgs || []).forEach(ensureMsgId);
}
function rememberDeletedMsg(m) {
    if (!m) return;
    ensureMsgId(m);
    const k = String(convId);
    let set = deletedHistoryMids.get(k);
    if (!set) { set = new Set(); deletedHistoryMids.set(k, set); }
    if (m.mid) set.add(m.mid);
}
function deletedMidsFor(id) {
    const set = deletedHistoryMids.get(String(id));
    return set ? [...set] : [];
}
function consumeDeletedMids(id, sent) {
    const k = String(id);
    const set = deletedHistoryMids.get(k);
    if (!set || !Array.isArray(sent) || !sent.length) return;
    sent.forEach(x => set.delete(x));
    if (!set.size) deletedHistoryMids.delete(k);
}

const historySaveTimers = new Map();
/** 流式过程中把当前 assistant 的结构化消息（含 segs/usage）写进崩溃草稿。 */
function saveRichDraft(run, el, segs, usage) {
    if (!run || run.id == null) return;
    const lastUser = [...(run.messages || [])].reverse().find(m => m && m.role === "user");
    if (!lastUser) return;
    const content = el && el.dataset ? (el.dataset.raw || "") : "";
    const cleanSegs = segsForStore(segs || []);
    if (!content && !cleanSegs.length) return;
    api("/api/history/draft", {
        method: "POST",
        body: JSON.stringify({
            id: run.id,
            title: historyTitle(run),
            user: lastUser.content || "",
            assistant: { role: "assistant", content, segs: cleanSegs, usage: usage || null },
        }),
    }).catch(() => { });
}

function historySaveBody(c, partial) {
    const msgs = c.messages || messages;
    ensureMsgIds(msgs);
    const rev = (typeof c.rev === "number") ? c.rev
        : (String(c.id) === String(convId) ? convRev : 0);
    const deleted = deletedMidsFor(c.id);
    return JSON.stringify({
        id: c.id,
        title: historyTitle(c),
        messages: msgs,
        rev: rev,
        deleted_mids: deleted,
        partial: !!partial,
    });
}

function updateHistorySave(partial = false, ctx = null) {
    const c = ctx || { id: convId, messages, title: convTitle, rev: convRev };
    const msgs = c.messages || messages;
    if (!msgs.length) return Promise.resolve();
    // 同一会话的保存合并；正文真正变化后尽快落盘（30ms），避免关窗口前最后一轮消失。
    // 服务端按消息 mid 合并 + rev 只增不减，即使请求乱序/重试也不会拿旧快照覆盖新回答。
    const key = String(c.id == null ? "new" : c.id);
    const old = historySaveTimers.get(key);
    if (old) {
        clearTimeout(old.timer);
        old.resolve();
    }
    return new Promise((resolve) => {
        const entry = { c, partial, resolve };
        entry.timer = setTimeout(() => {
            if (historySaveTimers.get(key) === entry) historySaveTimers.delete(key);
            let body = "";
            try { body = historySaveBody(c, partial); } catch (e) { resolve(); return; }
            const sentDeleted = deletedMidsFor(c.id);
            entry.body = body;
            historySavePending.set(key, entry);
            api("/api/history/add", { method: "POST", body })
                .then((d) => {
                    if (d && d.ok) {
                        if (c.id == null && d.id != null) c.id = d.id;
                        const nr = Number(d.rev);
                        if (Number.isFinite(nr)) {
                            c.rev = Math.max(Number(c.rev) || 0, nr);
                            if (String(c.id) === String(convId)) convRev = Math.max(convRev, nr);
                        }
                        consumeDeletedMids(c.id, sentDeleted);
                    }
                })
                .catch(() => { })
                .finally(() => {
                    if (historySavePending.get(key) === entry) historySavePending.delete(key);
                    try { refreshHistory(); } catch (e) { }
                    resolve();
                });
        }, 30);
        historySaveTimers.set(key, entry);
    });
}

/** 页面关闭/隐藏时把还没发出的保存用 beacon 发出去（服务端幂等合并）。 */
const historySavePending = new Map();
function flushHistorySavesOnHide() {
    const entries = [];
    for (const [key, e] of [...historySaveTimers]) {
        clearTimeout(e.timer);
        historySaveTimers.delete(key);
        try { e.body = historySaveBody(e.c, e.partial); } catch (err) { }
        e.resolve && e.resolve();
        if (e.body) entries.push(e);
    }
    for (const e of historySavePending.values()) {
        // 已在途的请求可能随页面销毁而中断；beacon 重发一次，靠服务端合并去重。
        if (e.body) entries.push(e);
    }
    for (const e of entries) {
        try {
            if (navigator.sendBeacon) {
                navigator.sendBeacon("/api/history/add", new Blob([e.body], { type: "application/json" }));
            } else {
                fetch("/api/history/add", { method: "POST", body: e.body, keepalive: true }).catch(() => { });
            }
        } catch (err) { }
    }
}
window.addEventListener("pagehide", flushHistorySavesOnHide);
document.addEventListener("visibilitychange", function () {
    if (document.visibilityState === "hidden") flushHistorySavesOnHide();
});
/**
 * 顶栏标题：显示当前会话名，没取名时显示「新对话」。
 *
 * 参考页把会话标题放在顶栏正中偏左（#topTitle），品牌放侧栏顶部。
 * 以前 aaim 顶栏写死一个 "Aaim"，用户滚在长对话里看不出自己在哪个会话。
 */
function updateTopTitle() {
    const el = document.getElementById("topTitle");
    if (!el) return;
    const t = (typeof convTitle === "string" && convTitle.trim()) ? convTitle.trim() : "新对话";
    if (el.textContent !== t) el.textContent = t;
    el.title = t;
}

function historyTitle(ctx) {
    const c = ctx || { messages, title: convTitle };
    if (c.title) return c.title;
    const msgs = c.messages || messages;
    const u = msgs.find(m => m.role === "user");
    return u ? u.content.slice(0, 40) : "对话";
}

function histGroup(timeStr) {
    const m = /(\d{4})-(\d{1,2})-(\d{1,2})[ T](\d{1,2}):(\d{2}):(\d{2})/.exec(timeStr || "");
    if (!m) return "以前";
    const d = new Date(+m[1], +m[2] - 1, +m[3]);
    const now = new Date();
    const dayMs = 86400000;
    const startOf = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
    const today0 = startOf(now);
    const rec0 = startOf(d);
    if (rec0 >= today0) return "今天";
    if (rec0 === today0 - dayMs) return "昨天";
    const dow = (now.getDay() + 6) % 7;          // 周一为 0
    const week0 = today0 - dow * dayMs;
    if (rec0 >= week0) return "这周";
    return "以前";
}

async function refreshHistory() {
    // 只拉摘要：列表只需要标题和时间。
    // 以前这里拉整包（含所有正文和 segs），history.json 长到 8 MB 时
    // 每说完一轮就传输+解析 8 MB，内存和延迟都吃在这上面。
    // 搜索也交给服务端：正文躺在服务端，没必要先搬到浏览器再过滤。
    const q = hSearch ? (hSearch.value || "").trim() : "";
    try {
        historyCache = await api("/api/history" + (q ? "?q=" + encodeURIComponent(q) : ""));
    } catch (e) { historyCache = []; }
    const list = historyCache;
    historyList.innerHTML = "";
    if (!list.length) {
        historyList.innerHTML = `<div class="empty">${q ? "无匹配记录" : "暂无记录"}</div>`;
        return;
    }
    const order = ["置顶", "今天", "昨天", "这周", "以前"];
    const buckets = { "置顶": [], "今天": [], "昨天": [], "这周": [], "以前": [] };
    list.forEach(r => { buckets[r.pinned ? "置顶" : histGroup(r.time)].push(r); });
    // 组内按时间倒序。后端已经把"刚聊过的"移到最前，这里是兜底：
    // 历史文件里旧记录的顺序是乱的，不排一下就还是老样子。
    const tkey = (r) => String(r.time || "");
    order.forEach(name => buckets[name].sort((x, y) => tkey(y).localeCompare(tkey(x))));
    order.forEach(name => {
        const items = buckets[name];
        if (!items.length) return;
        const h = document.createElement("div");
        h.className = "h-group";
        h.textContent = name;
        historyList.appendChild(h);
        items.forEach(r => {
            const b = document.createElement("div");
            b.className = "h-item" + (r.pinned ? " pinned" : "") + (activeRuns.has(String(r.id)) ? " running" : "");
            b.dataset.id = r.id;
            b.tabIndex = 0;
            b.setAttribute("role", "button");
            b.title = r.title;
            const t = document.createElement("div");
            t.className = "t";
            if (r.pinned) {
                const pin = document.createElement("span");
                pin.className = "h-pin";
                pin.innerHTML = ic("pin");
                t.appendChild(pin);
            }
            t.appendChild(document.createTextNode(r.title));
            const m = document.createElement("div");
            m.className = "m"; m.textContent = r.time;
            const act = document.createElement("button");
            act.type = "button";
            act.className = "h-item-more";
            act.title = "重命名 / 置顶";
            act.innerHTML = ic("more");
            act.addEventListener("click", (e) => {
                e.stopPropagation();
                openHistoryItemMenu(act, r, b);
            });
            b.append(t, m, act);
            if (activeRuns.has(String(r.id))) {
                const sp = document.createElement("span");
                sp.className = "h-spin";
                sp.title = "正在运行";
                b.appendChild(sp);
            }
            b.addEventListener("click", () => {
                if (historyMulti) {
                    if (selectedHistory.has(r.id)) { selectedHistory.delete(r.id); b.classList.remove("selected"); }
                    else { selectedHistory.add(r.id); b.classList.add("selected"); }
                    updateHSel();
                } else {
                    openHistoryRecord(r);
                }
            });
            b.addEventListener("keydown", (e) => {
                if (e.key === "Enter" || e.key === " ") { e.preventDefault(); b.click(); }
            });
            historyList.appendChild(b);
        });
    });
}

/* 历史条目的小菜单：重命名 / 置顶 / 删除。 */
function openHistoryItemMenu(anchor, r, itemEl) {
    document.querySelectorAll(".h-item-menu").forEach(m => m.remove());
    const menu = document.createElement("div");
    menu.className = "h-item-menu";
    const mk = (label, icon, danger, fn) => {
        const bt = document.createElement("button");
        bt.type = "button";
        bt.className = "h-item-menu-btn" + (danger ? " danger" : "");
        bt.innerHTML = ic(icon) + "<span>" + label + "</span>";
        bt.addEventListener("click", (e) => { e.stopPropagation(); menu.remove(); fn(); });
        return bt;
    };
    menu.appendChild(mk("重命名", "pen", false, () => renameHistory(r)));
    menu.appendChild(mk(r.pinned ? "取消置顶" : "置顶", r.pinned ? "pin-off" : "pin", false, () => pinHistory(r)));
    menu.appendChild(mk("删除", "trash", true, () => deleteHistoryOne(r, itemEl)));
    document.body.appendChild(menu);
    const rect = anchor.getBoundingClientRect();
    const w = 148;
    menu.style.left = Math.max(8, Math.min(rect.right - w, window.innerWidth - w - 8)) + "px";
    menu.style.top = Math.min(rect.bottom + 4, window.innerHeight - menu.offsetHeight - 8) + "px";
    const close = (e) => {
        if (!menu.contains(e.target)) { menu.remove(); document.removeEventListener("mousedown", close); }
    };
    setTimeout(() => document.addEventListener("mousedown", close), 0);
}

async function renameHistory(r) {
    const name = window.prompt("重命名对话", r.title || "");
    if (name === null) return;
    const title = name.trim().slice(0, 40);
    if (!title) return;
    try {
        const d = await api(`/api/history/${encodeURIComponent(r.id)}/rename`, {
            method: "POST", body: JSON.stringify({ title }),
        });
        if (d && d.ok) {
            const run = runOf(r.id);
            if (run) run.title = title;
            if (String(convId) === String(r.id)) {
                convTitle = title;
                try { updateTopTitle(); } catch (e) { }
            }
            await refreshHistory();
            toast("已重命名");
        } else toast("重命名失败");
    } catch (e) { toast("重命名失败"); }
}

async function pinHistory(r) {
    try {
        const d = await api(`/api/history/${encodeURIComponent(r.id)}/pin`, {
            method: "POST", body: JSON.stringify({ pinned: !r.pinned }),
        });
        if (d && d.ok) {
            await refreshHistory();
            toast(r.pinned ? "已取消置顶" : "已置顶");
        } else toast("操作失败");
    } catch (e) { toast("操作失败"); }
}

async function deleteHistoryOne(r, itemEl) {
    if (!window.confirm(`删除对话「${r.title || "未命名"}」？`)) return;
    try {
        abandonRun(r.id);
        await api("/api/history/" + encodeURIComponent(r.id), { method: "DELETE" });
        if (String(convId) === String(r.id)) {
            // 删除的是当前打开的对话：回到空白新对话
            convId = nextConvId(); convRev = 0; convTitle = ""; titleFetched = false;
            messages = []; msgList.innerHTML = ""; syncEmpty(); updateTopTitle(); syncRunUI();
        }
        await refreshHistory();
        toast("已删除");
    } catch (e) { toast("删除失败"); }
}

/**
 * 点历史条目：列表里只有摘要（id/标题/时间/条数），正文要按 id 现拉。
 *
 * 这样列表刷新是几十 KB，而读一条 8 MB 的会话只在用户真的点开时才发生。
 */
/** 搜索结果点进去：按 id 拉完整记录，再定位到命中的那条消息。 */
async function openHistoryRecordAt(row, idx) {
    const id = row && row.id;
    if (id === undefined || id === null) return;
    try {
        const d = await api("/api/history/" + encodeURIComponent(id));
        if (d && d.ok && d.record && Array.isArray(d.record.messages)) {
            loadHistory(d.record, typeof idx === "number" && idx >= 0 ? idx : undefined);
        } else {
            toast((d && d.error) || "读取会话失败");
        }
    } catch (e) {
        toast("读取会话失败：" + ((e && e.message) || e));
    }
}

async function openHistoryRecord(row) {
    // 已经是完整记录（老数据/刚保存的），直接用
    if (Array.isArray(row && row.messages)) {
        loadHistory(row);
        return;
    }
    const id = row && row.id;
    if (id === undefined || id === null) return;
    try {
        const d = await api("/api/history/" + encodeURIComponent(id));
        if (d && d.ok && d.record && Array.isArray(d.record.messages)) {
            loadHistory(d.record);
            return;
        }
        toast((d && d.error) || "读取会话失败");
    } catch (e) {
        toast("读取会话失败：" + ((e && e.message) || e));
    }
}

function loadHistory(r, jumpIdx) {
    if (window.innerWidth <= 760) {
        config.sidebar_open = false;
        try { updateSidebar(); } catch (e) { }
    }
    if (r.id !== undefined && r.id !== null) convId = r.id;
    convRev = Number(r.rev) || 0;
    if (r.title) convTitle = r.title;
    try { updateTopTitle(); } catch (e) { }
    titleFetched = true;
    messages = (r.messages || []).map(m => {
        const o = { role: m.role, content: stripAimJson(m.content || "") };
        o.mid = m.mid || newMsgMid();
        if (Array.isArray(m.segs)) {
            // 旧数据把协议 JSON 当 text 段落存了，这里一并清掉；
            // 早先版本还会把 notice/phase 段存进历史，同样过滤。
            // 另外**清掉 running**：历史里的是已经结束的卡片，带着 running:true
            // 重放会让秒表永远走（"对话结束了还在计时"就是这么来的）。
            o.segs = m.segs
                .filter(s => !(s && (s.type === "notice" || s.type === "phase" || s.type === "progress")))
                .map(s => {
                    if (!s) return s;
                    let c = s;
                    if (s.running) {
                        c = Object.assign({}, s, { running: false });
                        if (c.type === "tool" && !c.output) c.output = "（已中断，没有拿到结果）";
                    }
                    if (c.type === "think") {
                        // 清掉旧历史里回显的「（历史思考已省略）」占位文字，避免界面出现空白思考卡片。
                        const cleanThink = stripThinkPlaceholders(c.content);
                        if (!cleanThink) return null;
                        // 历史里的思考块已经结束。旧数据可能缺 ended/ms，只剩一个很久以前的
                        // t0；如果继续用 Date.now()-t0 计秒，就会出现「思考 · 540m」这种
                        // 跨夜假时长。历史一律收尾，没有 ms 就不显示时长（0 表示未知）。
                        const ms = Number(c.ms);
                        c = Object.assign({}, c, {
                            content: cleanThink,
                            ended: true,
                            ms: Number.isFinite(ms) && ms > 0 ? ms : 0,
                            t0: 0,
                        });
                    }
                    if (c.type === "text") c = Object.assign({}, c, { content: stripAimJson(c.content) });
                    return c;
                })
                .filter(s => !!s && !(s.type === "text" && !s.content));
        }
        if (m.usage) o.usage = m.usage;
        return o;
    });
    // 批量重放历史时先关掉跟随：否则 renderStream 每插一条消息都会读一次
    // scrollHeight 并滚动，几百条消息会把主线程拖慢。渲染完再一次性钉底。
    followBottom = false;
    msgList.innerHTML = "";
    const frag = document.createDocumentFragment();
    messages.forEach(m => {
        const timeline = m.role === "assistant" && ((Array.isArray(m.segs) && m.segs.length) || m.usage);
        const el = msgEl(m.role, m.content, timeline);
        // 先离线建好整条消息再一次性挂进页面：否则每插入一个段都要重新布局。
        if (timeline) renderStream(el, m.segs || [], m.usage || null, true, { lazy: true });
        frag.appendChild(el);
    });
    msgList.appendChild(frag);
    // 这个对话还在后台跑：把它正在流式的回答节点接回来，继续显示。
    const liveRun = runOf(convId);
    if (liveRun && liveRun.el && liveRun.el.parentNode !== msgList) {
        msgList.appendChild(liveRun.el);
    }
    syncRunUI();
    followBottom = true;
    syncEmpty();
    if (multiMode) exitMultiMode();
    syncJumpOffset();
    const jumpTarget = (typeof jumpIdx === "number") ? msgList.children[jumpIdx] : null;
    if (jumpTarget) {
        followBottom = false;
        updateJumpBtn();
        jumpTarget.scrollIntoView({ block: "center" });
        jumpTarget.classList.add("flash");
        setTimeout(() => jumpTarget.classList.remove("flash"), 1800);
    } else {
        // 历史记录可能有几 MB，Markdown/代码块/图片会把高度继续撑大。
        // 只滚一次会停在半路；下一帧和稍后再各钉一次底部。
        scrollBottom();
        const pinned = String(convId);
        const settle = () => {
            if (String(convId) !== pinned || !followBottom) return;
            scrollBottom();
        };
        requestAnimationFrame(() => { settle(); requestAnimationFrame(settle); });
        setTimeout(settle, 120);
    }
    // 自动延续对应的 AIM 会话
    if (r.session) {
        api("/api/conversation/switch-session", { method: "POST", body: JSON.stringify({ session: r.session }) })
            .catch(() => { });
    }
    // 这个对话如果排过队、且现在已经空闲，切回来时继续把队列发出去。
    setTimeout(() => {
        try {
            if (!generating && getSendQueue().length) flushSendQueue();
        } catch (e) { }
    }, 320);
}

function updateHSel() {
    hDelBtn.classList.toggle("hidden", selectedHistory.size === 0);
}

/* 删掉正在运行的对话时，先把它中止并标记 deleted，
   否则回合结束时的保存会把刚删掉的记录又写回来。 */
function abandonRun(id) {
    const run = runOf(id);
    if (!run) return;
    run.deleted = true;
    try { run.controller.abort(); } catch (e) { }
    activeRuns.delete(runKeyOf(id));
    if (String(id) === String(convId)) syncRunUI();
}

async function hBatchDelete() {
    if (!selectedHistory.size) return;
    const ids = [...selectedHistory];
    ids.forEach(abandonRun);
    await api("/api/history/delete", { method: "POST", body: JSON.stringify({ ids }) });
    selectedHistory.clear();
    updateHSel();
    refreshHistory();
}

async function hClear() {
    if (!confirm("确认清空全部历史记录？")) return;
    [...activeRuns.keys()].forEach(k => abandonRun(k));
    await api("/api/history/clear", { method: "POST" });
    selectedHistory.clear();
    updateHSel();
    refreshHistory();
}

function enterHistoryMulti() {
    historyMulti = true;
    // 用户要求：进入删除模式不要默认全选（曾因误点一次删掉全部历史）。
    selectedHistory.clear();
    historyList.querySelectorAll(".h-item").forEach(b => b.classList.remove("selected"));
    updateHSel();
}
function exitHistoryMulti() {
    historyMulti = false;
    selectedHistory.clear();
    updateHSel();
    historyList.querySelectorAll(".h-item").forEach(b => b.classList.remove("selected"));
}

function exitMultiMode() {
    multiMode = false;
    selectedMsgs.clear();
    [...msgList.children].forEach(el => el.classList.remove("selected"));
    refreshSelectUI();
}
function toggleMultiMode() {
    if (multiMode) { exitMultiMode(); toast("已退出多选"); }
    else { multiMode = true; toast("多选模式：点击消息选择，底栏可复制/删除"); }
}
function toggleHistoryMulti() {
    if (historyMulti) exitHistoryMulti();
    else { enterHistoryMulti(); toast("多选模式：点击历史记录选择"); }
}
// 提供给原生右键菜单（chindshell.CTX_MENU_JS）调用
window.__chinaiToggleMulti = toggleMultiMode;
window.__chinaiToggleHistoryMulti = toggleHistoryMulti;
window.__chinaiMultiOn = () => multiMode;

function newChat() {
    updateHistorySave();
    convTitle = ""; titleFetched = false;
    try { updateTopTitle(); } catch (e) { }
    convId = nextConvId(); convRev = 0;
    attachedFiles = [];
    renderFileChips();
    messages = [];
    msgList.innerHTML = "";
    if (multiMode) exitMultiMode();
    if (historyMulti) exitHistoryMulti();
    syncEmpty();
    syncRunUI();
    fetch("/api/reset", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ engine: config.engine }) }).catch(() => { });
    input.focus();
}

/* ================= 消息历史搜索 ================= */
function highlight(text, q) {
    const s = String(text);
    if (!q) return esc(s);
    const i = s.toLowerCase().indexOf(q.toLowerCase());
    if (i < 0) return esc(s.slice(0, 160));
    const from = Math.max(0, i - 50);
    const pre = (from ? "…" : "") + s.slice(from, i);
    const hit = s.slice(i, i + q.length);
    const post = s.slice(i + q.length, i + q.length + 110) + ((i + q.length + 110 < s.length) ? "…" : "");
    return `${esc(pre)}<mark>${esc(hit)}</mark>${esc(post)}`;
}

async function searchRun(q) {
    const box = $("#searchResults");
    q = (q || "").trim();
    if (!q) { box.innerHTML = '<div class="empty">输入关键词开始搜索</div>'; return; }
    // 正文留在服务端：只取命中的几十条片段，不把整包历史搬到浏览器
    let raw = [];
    try {
        const d = await api("/api/history/search?q=" + encodeURIComponent(q) + "&limit=120");
        raw = (d && d.hits) || [];
    } catch (e) { raw = []; }
    const hits = raw.map(h => ({
        r: { id: h.id, title: h.title, time: h.time },
        i: h.index, role: h.role, content: h.content
    }));
    if (!hits.length) { box.innerHTML = '<div class="empty">未找到匹配的消息</div>'; return; }
    box.innerHTML = "";
    hits.forEach(h => {
        const row = document.createElement("button");
        row.className = "sr-item";
        const who = h.role === "user" ? "你" : (ENGINE_NAMES[config.engine] || "AI");
        row.innerHTML = `<div class="sr-head"><span class="sr-role ${h.role}">${esc(who)}</span>` +
            `<span class="sr-title">${esc(h.r.title || "对话")}</span>` +
            `<span class="sr-time">${esc(h.r.time || "")}</span></div>` +
            `<div class="sr-snip">${highlight(h.content, q)}</div>`;
        row.addEventListener("click", async () => {
            closeModal("searchModal");
            await openHistoryRecordAt(h.r, h.i);
        });
        box.appendChild(row);
    });
}

function openSearch() {
    openModal("searchModal");
    const si = $("#searchInput");
    si.value = "";
    searchRun("");
    setTimeout(() => si.focus(), 60);
}
function initSearch() {
    const sb = $("#searchBtn");
    if (sb) sb.addEventListener("click", openSearch);
    const hsb = $("#hSearchBtn");
    if (hsb) hsb.addEventListener("click", openSearch);
    $("#searchClose").addEventListener("click", () => closeModal("searchModal"));
    $("#searchModal").addEventListener("click", (e) => { if (e.target === $("#searchModal")) closeModal("searchModal"); });
    let t = null;
    $("#searchInput").addEventListener("input", (e) => {
        clearTimeout(t);
        const v = e.target.value;
        t = setTimeout(() => searchRun(v), 180);
    });
    $("#searchInput").addEventListener("keydown", (e) => {
        if (e.key === "Enter") { e.preventDefault(); searchRun(e.target.value); }
    });
    if (hSearch) {
        let t2 = null;
        hSearch.addEventListener("input", () => {
            clearTimeout(t2);
            t2 = setTimeout(refreshHistory, 160);
        });
    }
    document.addEventListener("keydown", (e) => {
        if ((e.ctrlKey || e.metaKey) && e.key === "f") { e.preventDefault(); openSearch(); }
    });
}

/* ================= 收藏 ================= */
async function locateFav(it) {
    await refreshHistory();
    const liveIdx = [...msgList.children].findIndex(el => el.dataset.fkey === it.id);
    if (liveIdx >= 0) {
        const el = msgList.children[liveIdx];
        closeModal("favModal");
        el.scrollIntoView({ block: "center" });
        el.classList.add("flash");
        setTimeout(() => el.classList.remove("flash"), 1800);
        toast("已定位到当前对话中的消息");
        return;
    }
    // 列表里只有摘要，正文要按 id 现拉（收藏项记着 conv id）
    const convId = it.conv;
    if (convId === undefined || convId === null) {
        toast("这条收藏没有关联对话");
        return;
    }
    let rec = null;
    try {
        const d = await api("/api/history/" + encodeURIComponent(convId));
        if (d && d.ok && d.record && Array.isArray(d.record.messages)) rec = d.record;
    } catch (e) { rec = null; }
    if (!rec) { toast("未找到该收藏对应的对话（可能已被删除）"); return; }
    const i = rec.messages.findIndex(m => favKey(m.role, m.content) === it.id);
    closeModal("favModal");
    loadHistory(rec, i >= 0 ? i : undefined);
}

function renderFavList() {
    const box = $("#favList");
    if (!box) return;
    if (!favItems.length) { box.innerHTML = '<div class="empty">暂无收藏</div>'; return; }
    box.innerHTML = "";
    favItems.forEach(it => {
        const row = document.createElement("div");
        row.className = "fav-item";
        const who = it.role === "user" ? "你" : (ENGINE_NAMES[config.engine] || "AI");
        row.innerHTML = `<div class="fav-head"><span class="sr-role ${esc(it.role || "assistant")}">${esc(who)}</span>` +
            `<span class="sr-title">${esc(it.title || "对话")}</span>` +
            `<span class="sr-time">${esc(it.time || "")}</span></div>` +
            `<div class="fav-text">${esc(it.content || "")}</div>` +
            `<div class="fav-ops"><button class="chip small" data-op="copy">${ic("copy")}复制</button>` +
            `<button class="chip small" data-op="jump">${ic("arrow-right")}定位对话</button>` +
            `<button class="chip small danger" data-op="del">${ic("trash")}取消收藏</button></div>`;
        row.querySelector('[data-op="copy"]').addEventListener("click", () => copyText(it.content || ""));
        row.querySelector('[data-op="jump"]').addEventListener("click", () => locateFav(it));
        row.querySelector('[data-op="del"]').addEventListener("click", async () => {
            await api("/api/favorites/delete", { method: "POST", body: JSON.stringify({ ids: [it.id] }) });
            favSet.delete(it.id);
            loadFavorites();
            toast("已取消收藏");
        });
        box.appendChild(row);
    });
}

async function loadFavorites() {
    try { favItems = await api("/api/favorites"); } catch (e) { favItems = []; }
    if (!Array.isArray(favItems)) favItems = [];
    favSet = new Set(favItems.map(x => String(x.id)));
    document.querySelectorAll(".msg .act-btn.fav").forEach(b => {
        const el = b.closest(".msg");
        const on = el && favSet.has(el.dataset.fkey);
        b.classList.toggle("on", !!on);
        b.title = on ? "已收藏" : "收藏";
    });
    renderFavList();
}

async function toggleFav(el) {
    const key = el.dataset.fkey;
    const on = favSet.has(key);
    if (on) {
        favSet.delete(key);
        await api("/api/favorites/delete", { method: "POST", body: JSON.stringify({ ids: [key] }) }).catch(() => { });
        toast("已取消收藏");
    } else {
        favSet.add(key);
        await api("/api/favorites", {
            method: "POST",
            body: JSON.stringify({
                id: key,
                role: el.dataset.role,
                content: stripAimJson(el.dataset.raw || ""),
                title: historyTitle(),
                conv: convId,
            }),
        }).catch(() => { });
        toast("已收藏");
    }
    const b = el.querySelector(".act-btn.fav");
    if (b) { b.classList.toggle("on", !on); b.title = on ? "收藏" : "已收藏"; }
    loadFavorites();
}

function initFav() {
    $("#favBtn").addEventListener("click", () => { openModal("favModal"); loadFavorites(); });
    $("#favClose").addEventListener("click", () => closeModal("favModal"));
    $("#favRefresh").addEventListener("click", loadFavorites);
    $("#favModal").addEventListener("click", (e) => { if (e.target === $("#favModal")) closeModal("favModal"); });
    $("#favCopyAll").addEventListener("click", () => {
        if (!favItems.length) { toast("暂无收藏"); return; }
        copyText(favItems.map(x => x.content || "").join("\n\n---\n\n"));
    });
    $("#favClear").addEventListener("click", async () => {
        if (!favItems.length) { toast("暂无收藏"); return; }
        if (!confirm("确认清空全部收藏？")) return;
        await api("/api/favorites/delete", { method: "POST", body: JSON.stringify({ ids: favItems.map(x => String(x.id)) }) });
        favSet.clear();
        favItems = [];
        renderFavList();
        document.querySelectorAll(".msg .act-btn.fav").forEach(b => {
            b.classList.remove("on");
            b.title = "收藏";
        });
        toast("已清空收藏");
    });
}

/* ================= 外部小功能注入（ALT+S / 右击 / 划词）================
   外部小功能把「原本的提示词」投递给后端；这里只轮询可见标记，
   提示词原文永远不进前端消息数组，用户气泡里只有自己输入的文字。 */
const injectBar = $("#injectBar");
const injectMark = $("#injectMark");
const injectHint = $("#injectHint");
let injectSeq = 0;

function renderInject(d) {
    if (!injectBar) return;
    const show = !!(d && d.pending);
    injectBar.classList.toggle("hidden", !show);
    if (!show) return;
    injectMark.textContent = d.label || "已带入上下文";
    if (d.count > 0) {
        injectHint.textContent = `已附加 ${d.count} 个附件（${d.files.join("、")}）`;
    } else {
        injectHint.textContent = "已带入上下文，直接输入你的问题即可";
    }
}

async function pollInject() {
    try {
        const d = await api(`/api/inject/status?since=${injectSeq}&_=${Date.now()}`);
        if (!d) return;
        injectSeq = d.seq;
        renderInject(d);
        if (d.changed && d.pending) {
            // 静默切到目标引擎（不弹确认框、不丢当前对话），再把光标放进输入框
            if (d.target && d.target !== config.engine) switchEngineSilent(d.target);
            if (!generating) input.focus();
        }
    } catch (e) { /* 后端未就绪时忽略 */ }
}

async function clearInject() {
    try { await api("/api/inject/clear", { method: "POST" }); } catch (e) { }
    injectSeq = 0;
    pollInject();
    toast("已丢弃带入的上下文");
}

if (injectBar) {
    const x = $("#injectClear");
    if (x) x.addEventListener("click", clearInject);
    setInterval(pollInject, 900);
}

/* ================= AI 应用 / 引擎 ================= */
async function loadApps() {
    try {
        const d = await api("/api/apps");
        apps = d.apps || [];
    } catch (e) { apps = []; }
    renderApps();
}

function isPinned(id) {
    return !Array.isArray(config.pinned_apps) || config.pinned_apps.length === 0 || config.pinned_apps.includes(id);
}

function renderApps() {
    if (!appList) return;
    appList.innerHTML = "";
    if (!apps.length) return;
    const list = apps.filter(a => isPinned(a.id) || a.active);
    list.forEach(a => {
        const b = document.createElement("div");
        b.className = `app-item${a.active && a.type === "engine" ? " selected" : ""}`;
        b.dataset.id = a.id;
        b.title = a.desc ? `${a.name} — ${a.desc}` : a.name;

        const ai = document.createElement("span");
        ai.className = "ai"; ai.innerHTML = appIcon(a.icon);

        const n = document.createElement("span");
        n.className = "n";
        const t = document.createElement("span");
        t.className = "t"; t.textContent = a.name;
        const d = document.createElement("span");
        d.className = "d"; d.textContent = a.desc;
        n.append(t, d);

        const pin = document.createElement("button");
        const on = isPinned(a.id);
        pin.className = "pin"; pin.innerHTML = ic(on ? "pin" : "pin-off");
        pin.title = on ? "从侧栏取消固定" : "固定到侧栏";
        pin.addEventListener("click", (e) => { e.stopPropagation(); setAppPinned(a.id, !on); });

        if (a.type === "engine") {
            const open = document.createElement("button");
            open.className = "open"; open.innerHTML = ic("external");
            open.title = "打开完整应用";
            open.addEventListener("click", (e) => { e.stopPropagation(); launchApp(a.id); });
            b.append(ai, n, pin, open);
            b.addEventListener("click", () => setEngine(a.id));
        } else if (a.type === "embed") {
            const open = document.createElement("button");
            open.className = "open"; open.innerHTML = ic("external");
            open.title = "在新窗口打开";
            open.addEventListener("click", (e) => { e.stopPropagation(); launchApp(a.id); });
            b.append(ai, n, pin, open);
            b.addEventListener("click", () => openEmbed());
        } else {
            b.append(ai, n, pin);
            b.addEventListener("click", () => launchApp(a.id));
        }
        appList.appendChild(b);
    });
}

/* AI 应用固定 / 取消固定（侧栏可见性） */
function setAppPinned(id, pinned) {
    let list = (Array.isArray(config.pinned_apps) && config.pinned_apps.length)
        ? config.pinned_apps.slice()
        : apps.map(a => a.id);
    if (pinned) { if (!list.includes(id)) list.push(id); }
    else { list = list.filter(x => x !== id); }
    config.pinned_apps = list;
    persistConfig();
    renderApps();
    renderAppPinList();
    const app = apps.find(a => a.id === id);
    toast(`${pinned ? "已固定" : "已取消固定"}${app ? "：" + app.name : ""}`);
}
window.__chinaiPinApp = setAppPinned;
window.__chinaiIsPinned = isPinned;

function renderAppPinList() {
    if (!appPinList) return;
    appPinList.innerHTML = "";
    if (!apps.length) { appPinList.innerHTML = '<div class="sysapp-empty">暂无 AI 应用</div>'; return; }
    apps.forEach(a => {
        const row = document.createElement("div");
        row.className = "sysapp-item";
        row.title = a.desc ? `${a.name} — ${a.desc}` : a.name;
        const n = document.createElement("div");
        n.className = "n";
        const t = document.createElement("div");
        t.className = "t"; t.textContent = a.name;
        const d = document.createElement("div");
        d.className = "d"; d.textContent = a.desc || "";
        n.append(t, d);
        const on = isPinned(a.id);
        const btn = document.createElement("button");
        btn.className = "pin-toggle" + (on ? " on" : "");
        btn.innerHTML = ic(on ? "pin" : "pin-off") + (on ? "已固定" : "固定");
        btn.title = on ? "点击取消固定" : "点击固定到侧栏";
        btn.addEventListener("click", () => setAppPinned(a.id, !on));
        row.append(n, btn);
        appPinList.appendChild(row);
    });
}

async function launchApp(id) {
    try {
        const d = await api("/api/launch", { method: "POST", body: JSON.stringify({ app: id }) });
        toast(d.ok ? `已启动 ${d.name}` : `启动失败: ${d.error}`);
    } catch (e) {
        toast(`启动失败: ${e.message}`);
    }
}

/* 内嵌网页（纯聊天）：交给主窗口的 Gtk.Stack 切换 */
async function openEmbed() {
    try {
        await api("/api/embed", { method: "POST", body: JSON.stringify({ action: "open" }) });
    } catch (e) {
        toast(`内嵌失败: ${e.message}`);
    }
}

/* 静默切换引擎：外部注入触发用。不弹确认、不清空当前对话，只换后端并高亮侧栏。 */
function switchEngineSilent(id) {
    if (id === config.engine) return;
    config.engine = id;
    persistConfig();
    apps.forEach(a => { a.active = (a.id === id); });
    renderApps();
    toast(`已切换到 ${ENGINE_NAMES[id] || "通用对话"}`);
}

function setEngine(id) {
    if (id === config.engine) return;
    if (messages.length) {
        if (!confirm("切换引擎将开启新对话，当前对话会保存到历史记录，继续？")) return;
        updateHistorySave();
    }
    config.engine = id;
    persistConfig();
    convId = nextConvId(); convRev = 0;
    convTitle = ""; titleFetched = false;
    try { updateTopTitle(); } catch (e) { }
    attachedFiles = [];
    renderFileChips();
    messages = [];
    msgList.innerHTML = "";
    if (multiMode) exitMultiMode();
    if (historyMulti) exitHistoryMulti();
    syncEmpty();
    syncRunUI();
    fetch("/api/reset", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ engine: id }) }).catch(() => { });
    apps.forEach(a => { a.active = (a.id === id); });
    renderApps();
    refreshHistory();
    toast(`已切换到 ${ENGINE_NAMES[id] || "通用对话"}`);
    input.focus();
}


/* ================= 模式：对话（BetterChat） / Agent ================= */


function chatModeOn() { return config.chat_mode === true; }

function applyModeSwitch() {
    const on = chatModeOn();
    if (modeSwitch) {
        modeSwitch.classList.toggle("on", on);
        modeSwitch.title = on ? "当前：对话模式（点击切换）" : "当前：Agent 模式（点击切换）";
        modeSwitch.setAttribute("aria-label", modeSwitch.title);
        const u = modeSwitch.querySelector("use");
        if (u) u.setAttribute("href", on ? "#i-message" : "#i-bot");
    }
    if (modeMenu) {
        modeMenu.querySelectorAll(".mode-item").forEach(b => {
            b.classList.toggle("selected", (b.dataset.mode === "chat") === on);
        });
    }
    if (callBtn) callBtn.classList.remove("hidden");
    if (input) input.placeholder = on ? "问点什么…" : "给 Aaim 一个任务…";
}

function closeModeMenu() {
    if (!modeMenu) return;
    modeMenu.classList.add("hidden");
    if (modeSwitch) modeSwitch.setAttribute("aria-expanded", "false");
}

function toggleModeMenu() {
    if (!modeMenu) return;
    const open = modeMenu.classList.contains("hidden");
    if (open && modeSwitch) {
        // 用 fixed + 视口坐标，避开侧栏的 overflow 裁剪。
        const r = modeSwitch.getBoundingClientRect();
        const w = 168;
        let left = r.left;
        if (left + w > window.innerWidth - 8) left = Math.max(8, window.innerWidth - w - 8);
        let top = r.bottom + 5;
        const h = 92;
        if (top + h > window.innerHeight - 8) top = Math.max(8, r.top - h - 5);
        modeMenu.style.left = left + "px";
        modeMenu.style.top = top + "px";
    }
    modeMenu.classList.toggle("hidden", !open);
    if (modeSwitch) modeSwitch.setAttribute("aria-expanded", open ? "true" : "false");
}

/* 热切换：不确认、不清空对话，从下一条消息起生效。 */
function setChatMode(on) {
    if (chatModeOn() === !!on) return;
    config.chat_mode = !!on;
    persistConfig();
    applyModeSwitch();
    toast((on ? "已切换到对话模式" : "已切换到 Agent 模式") +
        (generating ? "，下一轮生效" : ""));
}

if (modeSwitch) {
    modeSwitch.addEventListener("click", (e) => {
        e.stopPropagation();
        toggleModeMenu();
    });
}
if (modeMenu) {
    modeMenu.querySelectorAll(".mode-item").forEach(b => {
        b.addEventListener("click", (e) => {
            e.stopPropagation();
            setChatMode(b.dataset.mode === "chat");
            closeModeMenu();
        });
    });
}
document.addEventListener("click", (e) => {
    if (modeMenu && !modeMenu.classList.contains("hidden") &&
        !(e.target && e.target.closest && e.target.closest(".mode-wrap"))) closeModeMenu();
});
document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") closeModeMenu();
});
window.addEventListener("resize", closeModeMenu);
window.addEventListener("scroll", closeModeMenu, true);

function updateSidebar() {
    const open = !!config.sidebar_open;
    /*
     * ⚠ 不能用 classList.toggle("hidden")：
     *   全局有 `.hidden { display: none !important }`，
     *   而 grid 里一旦侧栏 display:none，它就**不再是 grid item**，
     *   后面的 #chatArea 会前移掉进第一列（列宽 0）→ 整块内容消失。
     *   实测就是这个 bug：收起侧栏后欢迎页和输入框全没了。
     * 现在改成：侧栏始终是 grid item（占第一列，宽度由 grid 压到 0），
     *   只用 data-side 切列宽 + 让侧栏自身不可交互。
     */
    const layout = document.getElementById("layout");
    if (layout) layout.dataset.side = open ? "open" : "hidden";
    const narrow = window.innerWidth <= 760;
    sidebar.classList.toggle("collapsed", !open);
    // 窄屏下侧栏是浮层抽屉：由顶栏按钮控制 mobile-open，
    // 不再依赖 grid 列宽，这样系统分屏（半屏宽）也能正常开关。
    sidebar.classList.toggle("mobile-open", narrow && open);
    sidebar.setAttribute("aria-hidden", open ? "false" : "true");
    $("#sidebarToggle").innerHTML = ic("menu");
}
let wasNarrowViewport = window.innerWidth <= 760;
window.addEventListener("resize", () => {
    const narrow = window.innerWidth <= 760;
    // 从宽屏拖成半屏时自动收起侧栏，别让抽屉一上来就盖住内容。
    if (narrow && !wasNarrowViewport) config.sidebar_open = false;
    wasNarrowViewport = narrow;
    try { updateSidebar(); } catch (e) { }
});

function toggleSidebar() {
    config.sidebar_open = !config.sidebar_open;
    persistConfig();
    updateSidebar();
}

function updateAppSec() {
    if (!appSec) return;
    appSec.classList.toggle("collapsed", !!config.ai_apps_collapsed);
}

function toggleAppSec() {
    config.ai_apps_collapsed = !config.ai_apps_collapsed;
    persistConfig();
    updateAppSec();
}

/* ================= 模型 ================= */
function currentModel() {
    if (modelSelect.options.length) return modelSelect.value;
    return config.aim_model;
}

async function loadModels(opts = {}) {
    const silent = opts.silent || false;
    if (modelStatus && !silent) modelStatus.textContent = "检测中…";
    try {
        const d = await api("/api/models");
        const models = d.models || [];
        // 读取“上次记住的选择”必须在清空 <select> 之前：
        // 清空后 select.value 会回退成列表第一项，自动检测就会把用户选的模型覆盖掉。
        const saved = config.aim_model;
        modelSelect.innerHTML = "";
        if (!models.length) {
            const o = document.createElement("option");
            o.value = saved; o.textContent = saved;
            modelSelect.appendChild(o);
            if (modelStatus) modelStatus.textContent = "未检测到模型，使用上次选择";
        } else {
            models.forEach(m => {
                const o = document.createElement("option");
                o.value = m; o.textContent = m;
                modelSelect.appendChild(o);
            });
            // 保存的模型本次没检测到也保留它，避免被静默切换到列表第一项。
            if (saved && !models.includes(saved)) {
                const o = document.createElement("option");
                o.value = saved; o.textContent = saved + "（未检测到）";
                modelSelect.appendChild(o);
            }
            if (saved) modelSelect.value = saved;
            if (modelStatus) modelStatus.textContent = `已检测到 ${models.length} 个模型 · aim`;
        }
        // 自动检测只刷新列表，不写回 config：用户保存的模型不应被检测结果改变。
        updateModelChip();
    } catch (e) {
        if (modelStatus) modelStatus.textContent = "检测失败";
    }
}

function saveCurrentModel() {
    config.aim_model = modelSelect.value;
    persistConfig();
    updateModelChip();
}
modelSelect.addEventListener("change", () => {
    // 选模型时同时切换对应账户，不能只改 model 字段而沿用旧 Key。
    if (modelSelect.value) switchAimModel(modelSelect.value); else saveCurrentModel();
});

function updateModelChip() {
    modelChip.innerHTML = ic("cpu") + " " + currentModel();
    modelChip.title = `当前模型：${currentModel()}\n点击在设置中切换`;
}

/* ================= 配置 / 设置弹窗 ================= */
function persistConfig() {
    // 只回传界面偏好。base_url / api_key 由各自的输入框保存，
    // 如果把整个 config 回传，旧的 base_url 会在下次改背景/模型时把新值覆盖掉。
    const keys = [
        "aim_model", "sidebar_open", "expand_steps", "expand_tools", "auto_collapse",
        "ctx_minutes", "ctx_share", "memory_interval", "bg_style", "pinned_apps",
        "web_mode", "stream", "voice_realtime",
        "costlab_enabled", "costlab_cache", "costlab_prune", "costlab_reconstruct",
        "costlab_budget", "costlab_idle", "costlab_sub_budget", "costlab_reconstruct_tokens",
        "costlab_compress_tokens", "costlab_compress_target_tokens",
        "linux_virtual_desktop", "better_chat_enabled", "chat_mode", "tts_engine", "balance_stop", "max_tokens", "price_decimals",
        "cost_currency", "usd_cny_rate", "ui_lang",
    ];
    const body = {};
    keys.forEach(k => { if (config[k] !== undefined) body[k] = config[k]; });
    return fetch("/api/config", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }).catch(() => { });
}

/* ================= 背景风格（黑白 / 彩色） ================= */
function applyBg() {
    const mono = config.bg_style === "mono";
    document.documentElement.classList.toggle("bg-mono", mono);
    try { localStorage.setItem("chinai_bg_style", mono ? "mono" : "color"); } catch (e) { }
    const lab = document.getElementById("bgToggleLabel");
    if (lab) lab.textContent = mono ? "背景：黑白" : "背景：彩色";
    document.querySelectorAll("#bgSeg .seg-item").forEach(b =>
        b.classList.toggle("selected", b.dataset.bg === (mono ? "mono" : "color")));
}
function setBg(style) {
    config.bg_style = style === "mono" ? "mono" : "color";
    persistConfig();
    applyBg();
}

/* ================= 主题（跟随系统 / 亮色 / 暗色） ================= */
const THEME_KEY = "aaim_theme";
const FONT_KEY = "aaim_answer_font";

function themeMode() {
    try {
        const m = localStorage.getItem(THEME_KEY);
        return (m === "light" || m === "dark") ? m : "auto";
    } catch (e) { return "auto"; }
}
function resolveTheme(mode) {
    if (mode === "light" || mode === "dark") return mode;
    try {
        return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
    } catch (e) { return "light"; }
}
function applyTheme(mode) {
    if (mode !== "light" && mode !== "dark") mode = "auto";
    try { localStorage.setItem(THEME_KEY, mode); } catch (e) { }
    const dark = resolveTheme(mode) === "dark";
    document.documentElement.dataset.theme = dark ? "dark" : "light";
    document.documentElement.style.colorScheme = dark ? "dark" : "light";
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", dark ? "#101216" : "#eef1f7");
    document.querySelectorAll("#themeSeg .seg-item").forEach(b =>
        b.classList.toggle("selected", b.dataset.themeMode === mode));
    if (typeof syncTaskbarTheme === "function") syncTaskbarTheme();
}
function answerFont() {
    try {
        const s = localStorage.getItem(FONT_KEY);
        if (s === "small" || s === "large" || s === "xlarge") return s;
    } catch (e) { }
    return "normal";
}
function applyAnswerFont(size) {
    if (!["small", "normal", "large", "xlarge"].includes(size)) size = "normal";
    try { localStorage.setItem(FONT_KEY, size); } catch (e) { }
    document.documentElement.dataset.font = size;
    document.querySelectorAll("#fontSeg .seg-item").forEach(b =>
        b.classList.toggle("selected", b.dataset.font === size));
}
/* 跟随系统时，系统主题切换要实时生效 */
try {
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    const onScheme = () => { if (themeMode() === "auto") applyTheme("auto"); else syncTaskbarTheme(); };
    if (mq.addEventListener) mq.addEventListener("change", onScheme);
    else if (mq.addListener) mq.addListener(onScheme);
} catch (e) { }

/* ================= 开机自启 ================= */
async function loadAutoStart() {
    try {
        const d = await api("/api/autostart");
        applyAutoStart(!!d.enabled);
        applyAutoStartOpen(d.open_window !== false);
    } catch (e) {
        applyAutoStart(false);
    }
}

function applyAutoStart(on) {
    const el = document.getElementById("autoStartSeg");
    if (el) el.checked = !!on;
}

function applyAutoStartOpen(on) {
    const el = document.getElementById("autoStartWindowSeg");
    if (el) el.checked = !!on;
}


async function setAutoStart(on) {
    try {
        const d = await api("/api/autostart", {
            method: "POST",
            body: JSON.stringify({ enabled: !!on }),
        });
        if (d && d.ok) {
            applyAutoStart(!!d.enabled);
            applyAutoStartOpen(d.open_window !== false);
            toast(d.message || (on ? "已开启开机自启" : "已关闭开机自启"));
        } else {
            toast("设置失败" + (d && d.error ? "：" + d.error : ""));
            applyAutoStart(!on);
        }
    } catch (e) {
        toast("设置失败：" + ((e && e.message) || e));
        applyAutoStart(!on);
    }
}

document.getElementById("autoStartSeg")?.addEventListener("change", e => setAutoStart(e.target.checked));
async function setAutoStartOpen(on) {
    try {
        const d = await api("/api/autostart", {
            method: "POST",
            body: JSON.stringify({ open_window: !!on }),
        });
        if (d && d.ok) {
            applyAutoStart(!!d.enabled);
            applyAutoStartOpen(d.open_window !== false);
            toast(on ? "开机启动时打开窗口" : "开机启动只驻留托盘");
        } else {
            toast("设置失败" + (d && d.error ? "：" + d.error : ""));
            applyAutoStartOpen(!on);
        }
    } catch (e) {
        toast("设置失败：" + ((e && e.message) || e));
        applyAutoStartOpen(!on);
    }
}
document.getElementById("autoStartWindowSeg")?.addEventListener("change", e => setAutoStartOpen(e.target.checked));

/* ============ 折叠步骤（思考过程 / 工具调用）的默认展开 ============ */
/* 两个开关各管一类，互不影响：
     expand_steps -> .think-box（思考过程）
     expand_tools -> .tool-box（工具调用，执行中也遵循）            */
function applyStream() {
    const on = config.stream !== false;
    const el = document.getElementById("streamSeg");
    if (el) el.checked = !!on;
    applyQuickToggles();
}
function setStream(on) {
    config.stream = !!on;
    persistConfig();
    applyStream();
}
document.getElementById("streamSeg")?.addEventListener("change", e => setStream(e.target.checked));

function applyBetterChat() {
    const on = config.better_chat_enabled !== false;
    const el = document.getElementById("betterChatSeg");
    if (el) el.checked = !!on;
    applyQuickToggles();
}
function setBetterChat(on) {
    config.better_chat_enabled = !!on;
    persistConfig();
    applyBetterChat();
}
document.getElementById("betterChatSeg")?.addEventListener("change", e => setBetterChat(e.target.checked));

function applyTtsEngine() {
    const engine = config.tts_engine === "deepseek" ? "deepseek" : "system";
    document.querySelectorAll("#ttsEngineSeg .seg-item").forEach(b =>
        b.classList.toggle("selected", b.dataset.engine === engine));
}
function setTtsEngine(engine) {
    config.tts_engine = engine === "deepseek" ? "deepseek" : "system";
    persistConfig();
    applyTtsEngine();
}
document.querySelectorAll("#ttsEngineSeg .seg-item").forEach(b => {
    b.addEventListener("click", () => setTtsEngine(b.dataset.engine));
});

function applyLinuxDesktop() {
    const on = config.linux_virtual_desktop !== false;
    const el = document.getElementById("linuxDesktopSeg");
    if (el) el.checked = !!on;
    applyQuickToggles();
}
function setLinuxVirtualDesktop(on) {
    config.linux_virtual_desktop = !!on;
    persistConfig();
    applyLinuxDesktop();
}
document.getElementById("linuxDesktopSeg")?.addEventListener("change", e => setLinuxVirtualDesktop(e.target.checked));

/* 账户余额停止线：0 或留空表示关闭；只接受非负数字。 */
function applyBalanceStop() {
    const inp = $("#balanceStopInput");
    if (!inp) return;
    const v = Number(config.balance_stop);
    inp.value = Number.isFinite(v) && v > 0 ? String(v) : "";
}
function collectBalanceStop() {
    const inp = $("#balanceStopInput");
    if (!inp) return true;
    const raw = String(inp.value || "").trim().replace(",", ".");
    const v = raw ? Number(raw) : 0;
    if (!Number.isFinite(v) || v < 0) {
        const m = $("#saveMsg");
        if (m) m.textContent = "余额停止线必须是非负数字";
        return false;
    }
    config.balance_stop = v > 0 ? v : 0;
    return true;
}
/* ================= 成本实验面板 ================= */
function labFlagOn(key, dflt) {
    return config[key] === undefined ? dflt : !!config[key];
}
const costUsdEl = document.getElementById("costCurrencyUsd");
if (costUsdEl) costUsdEl.addEventListener("change", () => {
    config.cost_currency = costUsdEl.checked ? "USD" : "CNY";
    persistConfig();
    try { refreshLabStats(); } catch (e) { }
    try { renderMsgList(); } catch (e) { }
    toast(costUsdEl.checked ? "已切换美元显示（USD）" : "已切换人民币显示（CNY）");
});
const usdRateEl = document.getElementById("usdRate");
if (usdRateEl) usdRateEl.addEventListener("change", () => {
    let r = parseFloat(usdRateEl.value);
    if (!Number.isFinite(r)) r = 7.2;
    r = Math.max(1, Math.min(20, r));
    usdRateEl.value = String(r);
    config.usd_cny_rate = r;
    persistConfig();
    try { refreshLabStats(); } catch (e) { }
    try { renderMsgList(); } catch (e) { }
    toast("汇率：1 USD = " + r + " CNY");
});
function renderUnlimitedBadge() {
    const on = !!(config && config.unlimited_mode);
    const b = document.getElementById("unlimitedBadge");
    if (b) b.classList.toggle("hidden", !on);
    const sw = document.getElementById("unlimitedModeSeg");
    if (sw) sw.checked = on;
}
const unlimitedModeSeg = document.getElementById("unlimitedModeSeg");
if (unlimitedModeSeg) unlimitedModeSeg.addEventListener("change", async () => {
    if (unlimitedModeSeg.checked) {
        // 必须先点击责任声明，不能直接勾选生效。
        unlimitedModeSeg.checked = false;
        openModal("unlimitedModal");
    } else {
        try {
            const d = await api("/api/unlimited/consent", { method: "POST", body: JSON.stringify({ agree: false }) });
            config.unlimited_mode = false;
            renderUnlimitedBadge();
            toast("已关闭无限模式");
        } catch (e) { unlimitedModeSeg.checked = true; toast("关闭失败：" + ((e && e.message) || e)); }
    }
});
(function initUnlimitedModal() {
    const close = () => { try { closeModal("unlimitedModal"); } catch (e) { } renderUnlimitedBadge(); };
    const c = document.getElementById("unlimitedCancel"); if (c) c.addEventListener("click", close);
    const x = document.getElementById("unlimitedClose"); if (x) x.addEventListener("click", close);
    const a = document.getElementById("unlimitedAgree");
    if (a) a.addEventListener("click", async () => {
        try {
            const d = await api("/api/unlimited/consent", { method: "POST", body: JSON.stringify({ agree: true }) });
            if (d && d.ok === false) { toast(d.error || "开启失败"); return; }
            config.unlimited_mode = true;
            config.unlimited_consent_at = (d && d.consent_at) || "";
            close();
            toast("无限模式已开启（已同意责任声明）");
        } catch (e) { toast("开启失败：" + ((e && e.message) || e)); }
    });
})();
function fillRelayThinkHint() {
    const el = document.getElementById("relayThinkHint");
    if (el) el.classList.toggle("hidden", config.relay_thinking_supported !== false);
}
function fillTaskbarIcon() {
    const setting = (config && config.taskbar_icon) || "auto";
    let dark = false;
    try { dark = resolveTheme(themeMode()) === "dark"; } catch (e) { }
    const design = setting === "auto" ? (dark ? "v1" : "v2") : setting;
    const effective = design + "-" + (dark ? "dark" : "light");
    document.querySelectorAll(".taskbar-icon-card").forEach(b => {
        const on = b.dataset.icon === setting;
        b.classList.toggle("selected", on);
        b.setAttribute("aria-pressed", String(on));
        b.querySelectorAll(".taskbar-icon-mode").forEach(m =>
            m.classList.toggle("active", on && m.dataset.mode === (dark ? "dark" : "light")));
    });
    const fav = document.querySelector('link[rel="icon"]');
    if (fav) fav.href = "/api/icon/png?v=" + encodeURIComponent(effective);
}
async function syncTaskbarTheme() {
    try {
        const dark = resolveTheme(themeMode()) === "dark";
        const d = await api("/api/icon/theme", { method: "POST", body: JSON.stringify({ dark: dark }) });
        if (d && d.version) config.taskbar_icon_effective = d.version;
        fillTaskbarIcon();
    } catch (e) { }
}
(function bindTaskbarIconUi() {
    document.querySelectorAll(".taskbar-icon-card").forEach(b =>
        b.addEventListener("click", async () => {
            try {
                const d = await api("/api/icon", { method: "POST", body: JSON.stringify({ version: b.dataset.icon }) });
                if (d && d.ok === false) { toast(d.error || "切换失败"); return; }
                config.taskbar_icon = (d && d.setting) || b.dataset.icon;
                if (d && d.version) config.taskbar_icon_effective = d.version;
                fillTaskbarIcon();
                toast((typeof t === "function" ? t("taskbar.saved") : "") || "任务栏图标已切换");
            } catch (e) { toast("切换失败：" + ((e && e.message) || e)); }
        }));
})();
function fillImageGen() {
    const base = document.getElementById("imageGenBaseInput");
    if (base && document.activeElement !== base) base.value = config.image_gen_base || "";
    const model = document.getElementById("imageGenModelInput");
    if (model && document.activeElement !== model) model.value = config.image_gen_model || "";
    const size = document.getElementById("imageGenSizeInput");
    if (size && document.activeElement !== size) size.value = config.image_gen_size || "";
    const key = document.getElementById("imageGenKeyInput");
    if (key) {
        key.value = "";
        key.placeholder = config.image_gen_key_set ? "已设置生图 API Key（留空保持不变）" : "生图 API Key（留空=沿用模型 Key）";
    }
    const state = document.getElementById("imageGenState");
    if (state) state.textContent = config.image_gen_key_set ? "Key：已单独设置" : "Key：沿用模型 Key";
}
(function bindImageGenUi() {
    const save = document.getElementById("imageGenSave");
    if (save) save.addEventListener("click", async () => {
        const body = {
            image_gen_base: (($("#imageGenBaseInput") || {}).value || "").trim(),
            image_gen_model: (($("#imageGenModelInput") || {}).value || "").trim(),
            image_gen_size: (($("#imageGenSizeInput") || {}).value || "").trim(),
        };
        const kv = (($("#imageGenKeyInput") || {}).value || "").trim();
        if (kv) body.image_gen_key = kv;
        try {
            const d = await api("/api/config", { method: "POST", body: JSON.stringify(body) });
            if (d && d.ok === false) { toast(d.error || "保存失败"); return; }
            try { config = Object.assign(config, await api("/api/config")); } catch (e) { }
            fillImageGen();
            toast("生图配置已保存");
        } catch (e) { toast("保存失败：" + ((e && e.message) || e)); }
    });
    const clear = document.getElementById("imageGenKeyClear");
    if (clear) clear.addEventListener("click", async () => {
        try {
            await api("/api/config", { method: "POST", body: JSON.stringify({ image_gen_key: "" }) });
            try { config = Object.assign(config, await api("/api/config")); } catch (e) { }
            fillImageGen();
            toast("已清除生图 API Key");
        } catch (e) { toast("清除失败：" + ((e && e.message) || e)); }
    });
    const test = document.getElementById("imageGenTestBtn");
    if (test) test.addEventListener("click", async () => {
        const state = document.getElementById("imageGenTestState");
        const box = document.getElementById("imageGenPreview");
        const prompt = (($("#imageGenTestPrompt") || {}).value || "").trim() || "一只在阳光下打盹的橘猫，高清写实";
        const size = (($("#imageGenSizeInput") || {}).value || "").trim();
        test.disabled = true;
        if (state) state.textContent = "正在生成图片，请稍候…";
        if (box) box.innerHTML = "";
        try {
            const d = await api("/api/image/generate", { method: "POST", body: JSON.stringify({ prompt: prompt, size: size }) });
            if (d && d.ok && d.path) {
                if (state) state.textContent = "已生成：" + d.path;
                if (box) {
                    const img = document.createElement("img");
                    img.className = "msg-image";
                    img.src = "/api/file?path=" + encodeURIComponent(d.path);
                    img.alt = "生成图片";
                    img.addEventListener("click", () => { try { openImagePreview(d.path, "生成图片"); } catch (e) { } });
                    box.appendChild(img);
                }
                toast("生图成功");
            } else {
                const msg = (d && (d.message || d.error)) || "生成失败";
                if (state) state.textContent = "生成失败：" + msg;
                toast("生图失败：" + msg);
            }
        } catch (e) {
            if (state) state.textContent = "生成失败：" + ((e && e.message) || e);
            toast("生图失败");
        } finally {
            test.disabled = false;
        }
    });
})();
function fillToolApi() {
    const m = document.getElementById("webModeSel"); if (m) m.value = config.web_mode || "api";
    const st = document.getElementById("webApiStyleSel"); if (st) st.value = config.web_api_style || "deepseek";
    const b = document.getElementById("webApiBaseInput");
    if (b && document.activeElement !== b) b.value = config.web_api_base || "";
    const k = document.getElementById("webApiKeyInput");
    if (k) {
        k.value = "";
        k.placeholder = config.web_api_key_set
            ? ((typeof t === "function" ? t("toolapi.keySet") : "") || "已设置工具 API Key（留空保持不变）")
            : ((typeof t === "function" ? t("toolapi.key") : "") || "工具 API Key（留空=沿用模型 Key）");
    }
    const state = document.getElementById("toolApiState");
    if (state) state.textContent = config.web_api_key_set ? "Key：已单独设置" : "Key：沿用模型 Key";
}
const toolApiSaveBtn = document.getElementById("toolApiSave");
if (toolApiSaveBtn) toolApiSaveBtn.addEventListener("click", async () => {
    const body = {
        web_mode: ($("#webModeSel") ? $("#webModeSel").value : "api"),
        web_api_style: ($("#webApiStyleSel") ? $("#webApiStyleSel").value : "deepseek"),
        web_api_base: ($("#webApiBaseInput") ? $("#webApiBaseInput").value.trim() : ""),
    };
    const kv = $("#webApiKeyInput") ? $("#webApiKeyInput").value.trim() : "";
    if (kv) body.web_api_key = kv;
    try {
        await api("/api/config", { method: "POST", body: JSON.stringify(body) });
        try { config = Object.assign(config, await api("/api/config")); } catch (e) { }
        fillToolApi();
        toast("工具 API 已保存");
    } catch (e) { toast("保存失败：" + ((e && e.message) || e)); }
});
const toolApiClearBtn = document.getElementById("toolApiKeyClear");
if (toolApiClearBtn) toolApiClearBtn.addEventListener("click", async () => {
    try {
        await api("/api/config", { method: "POST", body: JSON.stringify({ web_api_key: "" }) });
        try { config = Object.assign(config, await api("/api/config")); } catch (e) { }
        fillToolApi();
        toast("已清除工具 API Key（改为沿用模型 Key）");
    } catch (e) { toast("清除失败：" + ((e && e.message) || e)); }
});
function fillFeatureModels() {
    const fm = (config && config.feature_models) || {};
    const follow = ((typeof t === "function" ? t("feat.follow") : "") || "跟随主模型") + " (" + (config.model || "") + ")";
    document.querySelectorAll(".feature-model-input").forEach(inp => {
        const k = inp.dataset.feature || "";
        inp.value = fm[k] || "";
        inp.placeholder = follow;
    });
}
const featureModelsSaveBtn = document.getElementById("featureModelsSave");
if (featureModelsSaveBtn) featureModelsSaveBtn.addEventListener("click", async () => {
    const fm = {};
    document.querySelectorAll(".feature-model-input").forEach(inp => {
        const k = inp.dataset.feature || "";
        const v = String(inp.value || "").trim();
        if (k && v) fm[k] = v;
    });
    try {
        await api("/api/config", { method: "POST", body: JSON.stringify({ feature_models: fm }) });
        try { config = Object.assign(config, await api("/api/config")); } catch (e) { }
        fillFeatureModels();
        toast("功能模型已保存");
    } catch (e) { toast("保存失败：" + ((e && e.message) || e)); }
});
const uiLangEl = document.getElementById("uiLang");
if (uiLangEl) {
    uiLangEl.value = (typeof uiLang === "function") ? uiLang() : "zh";
    uiLangEl.addEventListener("change", () => {
        config.ui_lang = uiLangEl.value;
        persistConfig();
        try { applyI18n(); } catch (e) { }
    try { syncTaskbarTheme(); } catch (e) { }
        try { refreshLabStats(); } catch (e) { }
        try { fillToolApi(); fillImageGen(); fillFeatureModels(); fillTaskbarIcon(); fillRelayThinkHint(); } catch (e) { }
        toast("界面语言 / Language: " + uiLangEl.value);
    });
}
const priceDecimalsEl = document.getElementById("priceDecimals");
if (priceDecimalsEl) priceDecimalsEl.addEventListener("change", () => {
    let d = parseInt(priceDecimalsEl.value, 10);
    if (!Number.isFinite(d)) d = 4;
    d = Math.max(0, Math.min(8, d));
    priceDecimalsEl.value = String(d);
    config.price_decimals = d;
    persistConfig();
    try { refreshLabStats(); } catch (e) { }
    toast("价格小数位数：" + d);
});
const maxTokensKEl = document.getElementById("maxTokensK");
if (maxTokensKEl) maxTokensKEl.addEventListener("change", () => {
    const k = parseInt(maxTokensKEl.value, 10);
    if (Number.isFinite(k) && k >= 1) {
        const kk = Math.min(k, 393);
        config.max_tokens = kk * 1000;
        persistConfig();
        toast("最大输出：" + kk + "K token");
    }
});
function applyLab() {
    const pairs = [
        ["#labEnabledSeg", "costlab_enabled", true],
        ["#labCacheSeg", "costlab_cache", true],
        ["#labPruneSeg", "costlab_prune", true],
        ["#labReconstructSeg", "costlab_reconstruct", true],
    ];
    pairs.forEach(([sel, key, dflt]) => {
        const on = labFlagOn(key, dflt);
        const own = document.getElementById(sel.replace(/^#/, ""));
        const box = own && own.matches && own.matches('input[type="checkbox"]')
            ? own : document.querySelector(sel + ' input[type="checkbox"]');
        if (box) { box.checked = on; return; }
        document.querySelectorAll(sel + " .seg-item").forEach(b =>
            b.classList.toggle("selected", (b.dataset.on === "1") === on));
    });
    const b = document.getElementById("labBudget");
    if (b) b.value = String(config.costlab_budget ?? 0);
    const i = document.getElementById("labIdle");
    if (i) i.value = String(config.costlab_idle ?? 30);
    const s = document.getElementById("labSubBudget");
    if (s) s.value = String(config.costlab_sub_budget || 2400000);
    const r = document.getElementById("labRecon");
    if (r) r.value = String(config.costlab_reconstruct_tokens ?? 6000000);
    const ct = document.getElementById("labCompressTokens");
    if (ct) ct.value = String(config.costlab_compress_tokens ?? 4500000);
    const ctt = document.getElementById("labCompressTargetTokens");
    if (ctt) ctt.value = String(config.costlab_compress_target_tokens ?? 28000);
    const mt = document.getElementById("maxTokensK");
    if (mt) mt.value = String(Math.max(1, Math.round((Number(config.max_tokens) || 32768) / 1000)));
    const pd = document.getElementById("priceDecimals");
    if (pd) pd.value = String(priceDecimals());
    const cu = document.getElementById("costCurrencyUsd");
    if (cu) cu.checked = costCurrency() === "USD";
    const ur = document.getElementById("usdRate");
    if (ur) ur.value = String(usdRate());
}
function setLabFlag(key, on) {
    config[key] = !!on;
    Promise.resolve(persistConfig()).finally(() => { try { refreshCostStatus(); } catch (e) { } });
    applyLab();
}
[
    ["#labEnabledSeg", "costlab_enabled"],
    ["#labCacheSeg", "costlab_cache"],
    ["#labPruneSeg", "costlab_prune"],
    ["#labReconstructSeg", "costlab_reconstruct"],
].forEach(([sel, key]) => {
    const own = document.getElementById(sel.replace(/^#/, ""));
    const box = own && own.matches && own.matches('input[type="checkbox"]')
        ? own : document.querySelector(sel + ' input[type="checkbox"]');
    if (box) {
        box.addEventListener("change", () => setLabFlag(key, box.checked));
        return;
    }
    document.querySelectorAll(sel + " .seg-item").forEach(b => {
        b.addEventListener("click", () => setLabFlag(key, b.dataset.on === "1"));
    });
});
async function refreshLabStats() {
    const box = document.getElementById("labStats");
    if (!box) return;
    try {
        const sid = (typeof chatSid === "function") ? chatSid(convId) : "";
        const d = await api("/api/costlab?sid=" + encodeURIComponent(sid));
        box.textContent =
            `模型调用     ${d.calls} 次\n` +
            `输入 token   ${Number(d.input).toLocaleString()}\n` +
            `输出 token   ${Number(d.output).toLocaleString()}\n` +
            `缓存前缀     ${Number(d.anchor).toLocaleString()} token\n` +
            `缓冲修剪节省 ${Number(d.pruned).toLocaleString()} token\n` +
            `摘要压缩节省 ${Number(d.summary_saved).toLocaleString()} token\n` +
            `子 Agent     ${d.sub_calls} 次 / ${Number(d.sub_tokens).toLocaleString()} token\n` +
            `计费时段     ${d.price_window || (d.peak ? "高峰" : "空闲")}（北京时间）\n` +
            (d.price_input != null
                ? `官方单价     ${d.price_currency || "CNY"} / 1M：输入 ${d.price_input} · 缓存命中 ${d.price_cached} · 输出 ${d.price_output}（${d.price_source || ""}）\n`
                : "") +
            (d.price_input_usd != null
                ? `折合美元     / 1M：输入 $${d.price_input_usd} · 缓存命中 $${d.price_cached_usd} · 输出 $${d.price_output_usd}\n`
                : "") +
            (d.input > 0
                ? `缓存命中     ${Number(d.input_cached || 0).toLocaleString()} / ${Number(d.input).toLocaleString()} token（${d.hit_rate || "0.0"}%）\n`
                : "") +
            `成本单位     实际 ${d.cost_units} / 未优化 ${d.naive_units}\n` +
            (Number(d.search_calls || 0) > 0
                ? `搜索 API     ${d.search_calls} 次（¥${Number(d.search_cny || 0).toFixed(priceDecimals())}，文本/图片同价 ¥5/千次）\n`
                : "") +
            `显示货币     ${costCurrency()}（1 USD = ${Number(d.usd_rate || usdRate())} CNY）\n` +
            (costCurrency() === "USD"
                ? `美元估算     本次 ≈$${(Number(d.cost_cny || 0) / Number(d.usd_rate || usdRate())).toFixed(priceDecimals())}（≈¥${Number(d.cost_cny || 0).toFixed(priceDecimals())}）\n`
                : `人民币       本次 ≈¥${Number(d.cost_cny || 0).toFixed(priceDecimals())}（≈$${(Number(d.cost_cny || 0) / Number(d.usd_rate || usdRate())).toFixed(priceDecimals())}）\n`) +
            `估算节省     ${d.saved_pct}%`;
    } catch (e) {
        box.textContent = "读取失败：" + ((e && e.message) || e);
    }
}
function collectLab() {
    const mtEl = document.getElementById("maxTokensK");
    if (mtEl && String(mtEl.value || "").trim() !== "") {
        const k = parseInt(mtEl.value, 10);
        if (Number.isFinite(k) && k >= 1) config.max_tokens = Math.min(k, 393) >= 393 ? 393216 : Math.min(k, 393) * 1000;
    }
    const num = (id, def) => {
        const v = parseInt((document.getElementById(id) || {}).value, 10);
        return Number.isFinite(v) && v >= 0 ? v : def;
    };
    config.costlab_budget = num("labBudget", 0);
    config.costlab_idle = num("labIdle", 30);
    config.costlab_sub_budget = num("labSubBudget", 2400000);
    config.costlab_reconstruct_tokens = num("labRecon", 6000000);
    const pdEl = document.getElementById("priceDecimals");
    if (pdEl && String(pdEl.value || "").trim() !== "") {
        let d = parseInt(pdEl.value, 10);
        if (!Number.isFinite(d)) d = 4;
        d = Math.max(0, Math.min(8, d));
        pdEl.value = String(d);
        config.price_decimals = d;
    }
    const cu = document.getElementById("costCurrencyUsd");
    if (cu) config.cost_currency = cu.checked ? "USD" : "CNY";
    const ur = document.getElementById("usdRate");
    if (ur && String(ur.value || "").trim() !== "") {
        let r = parseFloat(ur.value);
        if (Number.isFinite(r)) { r = Math.max(1, Math.min(20, r)); ur.value = String(r); config.usd_cny_rate = r; }
    }
    const compressOff = String((document.getElementById("labCompressTokens") || {}).value || "")
        .trim().toLowerCase();
    config.costlab_compress_tokens = ["-1", "∞", "无限", "关闭", "off"].includes(compressOff)
        ? -1 : num("labCompressTokens", 4500000);
    config.costlab_compress_target_tokens = num("labCompressTargetTokens", 28000);
    // 账本触发必须高于摘要触发，否则账本会抢在摘要前面，违背“账本水平>摘要”。
    if (config.costlab_reconstruct_tokens > 0 && config.costlab_compress_tokens > 0 &&
        config.costlab_reconstruct_tokens <= config.costlab_compress_tokens) {
        toast("账本触发必须高于摘要触发，已自动调到摘要线 + 10K");
        config.costlab_reconstruct_tokens = config.costlab_compress_tokens + 10000;
        const r = document.getElementById("labRecon");
        if (r) r.value = String(config.costlab_reconstruct_tokens);
    }
}
const labSave = document.getElementById("labSave");
if (labSave) labSave.addEventListener("click", () => {
    collectLab();
    persistConfig();
    applyLab();
    toast("实验配置已应用");
    refreshLabStats();
});
const labReset = document.getElementById("labReset");
if (labReset) labReset.addEventListener("click", async () => {
    try {
        await api("/api/costlab/reset", {
            method: "POST",
            body: JSON.stringify({}),
        });
        await refreshLabStats();
        toast("实验统计已重置");
    } catch (e) { toast("重置失败"); }
});
document.addEventListener("aaim:turn-done", () => {
    const sw = document.getElementById("setTabLab");
    if (sw && !sw.classList.contains("hidden")) refreshLabStats();
});


/* ================= 省钱模式状态（仅设置页显示） ================= */
function paintCostStatus(ok, known, subOn) {
    const line = document.getElementById("costStatusLine");
    if (!line) return;
    if (!known) {
        line.textContent = "省钱模式当前状态：无法读取";
    } else if (!ok) {
        line.textContent = "省钱模式当前状态：已关闭";
    } else if (typeof subOn === "number" && subOn < 3) {
        line.textContent = "省钱模式当前状态：已开启（" + subOn + "/3 项优化生效）";
    } else {
        line.textContent = "省钱模式当前状态：已开启并生效";
    }
    line.classList.toggle("on", !!ok && known);
    line.classList.toggle("off", !ok || !known);
}
async function refreshCostStatus() {
    try {
        const res = await fetch("/api/config", { cache: "no-store" });
        if (!res.ok) { paintCostStatus(false, false, 0); return; }
        const c = await res.json();
        const on = c && c.costlab_enabled === true;
        const subOn = (c.costlab_cache !== false ? 1 : 0) +
            (c.costlab_prune !== false ? 1 : 0) +
            (c.costlab_reconstruct !== false ? 1 : 0);
        paintCostStatus(on, true, subOn);
    } catch (e) {
        paintCostStatus(false, false, 0);
    }
}
(function initCostStatus() {
    refreshCostStatus();
    setInterval(refreshCostStatus, 30000);
})();

function applyStepOpen() {
    const pairs = [
        ["thinkSeg", !!config.expand_steps],
        ["toolSeg", !!config.expand_tools],
    ];
    pairs.forEach(([id, open]) => {
        const el = document.getElementById(id);
        if (el) el.checked = !!open;
    });
}

/** 切换后立刻作用到已经渲染出来的步骤块，不用重新加载对话。 */
function setStepOpen(kind, open) {
    const isThink = kind === "think";
    config[isThink ? "expand_steps" : "expand_tools"] = !!open;
    persistConfig();
    applyStepOpen();
    msgList.querySelectorAll(isThink ? ".think-box" : ".tool-box")
        .forEach(d => { d.open = !!open; });
}

// 兼容旧调用点
function applyThinkOpen() { applyStepOpen(); }

/* ================= 日志（设置 → 日志） ================= */
async function loadLogs() {
    const view = document.getElementById("logView");
    const pathEl = document.getElementById("logPath");
    if (!view) return;
    try {
        const d = await api("/api/logs?n=200");
        if (pathEl) pathEl.textContent = d.path || "";
        const lines = d.lines || [];
        if (!lines.length) { view.textContent = "（还没有日志）"; return; }
        view.textContent = lines.map(fmtLogLine).join("\n");
        view.scrollTop = view.scrollHeight;
    } catch (e) {
        view.textContent = "读取日志失败：" + ((e && e.message) || e);
    }
}

/** 把 JSONL 压成一行好读的文本：时间 级别 事件 关键字段。 */
function fmtLogLine(raw) {
    try {
        const o = JSON.parse(raw);
        const skip = { t: 1, ts: 1, level: 1, event: 1 };
        const kv = Object.keys(o).filter(k => !skip[k])
            .map(k => k + "=" + String(o[k]).slice(0, 160)).join("  ");
        return (o.t || "") + "  " + (o.level || "") + "  " + (o.event || "") + (kv ? "  " + kv : "");
    } catch (e) {
        return raw;
    }
}


function openSettings(tab) {
    saveMsg.textContent = "";
    openModal("settingsModal");
    setSettingsTab(tab || lastSettingsTab || "model");
    loadModels({ silent: true });
    applyBg();
    applyTheme(themeMode());
    applyAnswerFont(answerFont());
    applyBalanceStop();
    applyStream();
    applyBetterChat();
    applyTtsEngine();
    applyLinuxDesktop();
    applyLab();
    applyStepOpen();
    try { refreshLabStats(); } catch (e) { }
    try { refreshCostStatus(); } catch (e) { }
    try { loadAutoStart(); } catch (e) { }
}

/** 设置中心：左侧分类 → 右侧单页，不再有二级菜单和重复快捷开关。 */
let lastSettingsTab = "common";

const SETTINGS_PAGES = {
    common: ["setTabCommon"],
    model: ["setTabModel"],
    api: ["setTabApi"],
    look: ["setTabLook"],
    cost: ["setTabLab"],
    auto: ["setTabAuto"],
    plugins: ["setTabPlugins"],
    resources: ["setTabResources"],
    apps: ["setTabApps"],
};

function applyQuickToggles() {
    const set = (id, on) => { const el = document.getElementById(id); if (el) el.checked = !!on; };
    set("quickStream", config.stream !== false);
    set("quickBetterChat", config.better_chat_enabled !== false);
    set("quickVirtualDesk", config.linux_virtual_desktop !== false);
}

function bindQuickToggles() {
    const bind = (id, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener("change", () => fn(!!el.checked));
    };
    bind("quickStream", setStream);
    bind("quickBetterChat", setBetterChat);
    bind("quickVirtualDesk", setLinuxVirtualDesktop);
}
bindQuickToggles();
document.querySelectorAll(".settings-jump").forEach(b =>
    b.addEventListener("click", () => setSettingsTab(b.dataset.jump)));
installImageEditor();

const settingsSearch = document.getElementById("settingsSearch");

function applySettingsSearch() {
    const panels = Array.from(document.querySelectorAll("#settingsContent > *"))
        .filter(el => el.id && el.id.startsWith("setTab"));
    let empty = document.getElementById("settingsSearchEmpty");
    if (!empty) {
        empty = document.createElement("div");
        empty.id = "settingsSearchEmpty";
        empty.className = "settings-search-empty hidden";
        empty.textContent = "没有找到匹配的设置";
        const box = document.getElementById("settingsContent");
        if (box) box.appendChild(empty);
    }
    const q = (settingsSearch ? settingsSearch.value : "").trim().toLowerCase();
    const navItems = document.querySelectorAll("#settingsNav .settings-nav-item");
    if (!q) {
        navItems.forEach(b => {
            const on = b.dataset.tab === (lastSettingsTab || "common");
            b.classList.toggle("selected", on);
            b.setAttribute("aria-selected", String(on));
        });
        const visible = new Set(SETTINGS_PAGES[lastSettingsTab || "common"] || SETTINGS_PAGES.common);
        panels.forEach(el => el.classList.toggle("hidden", !visible.has(el.id)));
        empty.classList.add("hidden");
        return;
    }
    navItems.forEach(b => { b.classList.remove("selected"); b.setAttribute("aria-selected", "false"); });
    let any = false;
    panels.forEach(el => {
        const hay = ((el.textContent || "") + " " + Array.from(el.querySelectorAll("input,select,textarea,button"))
            .map(c => [c.id, c.name, c.placeholder, c.getAttribute("aria-label")].filter(Boolean).join(" "))
            .join(" ")).toLowerCase();
        const hit = hay.includes(q);
        el.classList.toggle("hidden", !hit);
        if (hit) any = true;
    });
    empty.classList.toggle("hidden", any);
    const box = document.getElementById("settingsContent");
    if (box) box.scrollTop = 0;
}

if (settingsSearch) {
    settingsSearch.addEventListener("input", applySettingsSearch);
    settingsSearch.addEventListener("search", applySettingsSearch);
    settingsSearch.addEventListener("keydown", (e) => {
        if (e.key === "Escape" && settingsSearch.value) {
            settingsSearch.value = "";
            applySettingsSearch();
        }
    });
}

function setSettingsTab(tab) {
    if (!SETTINGS_PAGES[tab]) tab = "common";
    lastSettingsTab = tab;
    if (settingsSearch && settingsSearch.value) settingsSearch.value = "";
    document.querySelectorAll("#settingsNav .settings-nav-item").forEach(b => {
        const on = b.dataset.tab === tab;
        b.classList.toggle("selected", on);
        b.setAttribute("aria-selected", String(on));
    });
    const visible = new Set(SETTINGS_PAGES[tab]);
    document.querySelectorAll("#settingsContent > *").forEach(el => {
        if (!el.id || !el.id.startsWith("setTab")) return;
        el.classList.toggle("hidden", !visible.has(el.id));
    });
    const empty = document.getElementById("settingsSearchEmpty");
    if (empty) empty.classList.add("hidden");
    const content = document.getElementById("settingsContent");
    if (content) content.scrollTop = 0;
    applyQuickToggles();
    try { fillToolApi(); fillImageGen(); fillTaskbarIcon(); fillRelayThinkHint(); } catch (e) { }
    try { fillFeatureModels(); } catch (e) { }
    try { fillFeatureModels(); } catch (e) { }
    if (tab === "api") {
        try { loadAimKeys(); } catch (e) { }
        try { document.dispatchEvent(new CustomEvent("aaim:keys-tab")); } catch (e) { }
    } else if (tab === "model") {
        try { loadAimModels(); } catch (e) { }
    } else if (tab === "cost") {
        try { applyLab(); } catch (e) { }
    } else if (tab === "auto") {
        try { loadAutoTab(); } catch (e) { }
    } else if (tab === "plugins") {
        try { loadPlugins(); } catch (e) { }
    } else if (tab === "resources") {
        try { loadResources(); } catch (e) { }
    } else if (tab === "apps") {
    }
}
function closeSettings() {
    closeModal("settingsModal");
}

async function saveSettings() {
    if (!collectBalanceStop()) return;
    collectLab();
    saveCurrentModel();
    await persistConfig();
    // 用服务端落盘后的值回写界面，避免输入值被旧的内存 config 覆盖回去。
    try { config = Object.assign(config, await api("/api/config")); applyLab(); } catch (e) { }
    closeSettings();
    toast("设置已保存");
}

async function loadSysApps() {
    if (!sysAppList) return;
    try {
        const d = await api("/api/system-ai-apps");
        sysApps = d.apps || [];
    } catch (e) { sysApps = []; }
    sysAppList.innerHTML = "";
    if (!sysApps.length) {
        sysAppList.innerHTML = '<div class="sysapp-empty">未发现带 AI 的应用</div>';
        return;
    }
    sysApps.forEach(a => {
        const row = document.createElement("div");
        row.className = "sysapp-item";
        const n = document.createElement("div");
        n.className = "n";
        const t = document.createElement("div");
        t.className = "t"; t.textContent = a.name;
        const d = document.createElement("div");
        d.className = "d"; d.textContent = a.comment || a.file;
        n.append(t, d);
        const b = document.createElement("button");
        b.className = "open"; b.textContent = "打开";
        b.addEventListener("click", () => launchSysApp(a));
        row.append(n, b);
        sysAppList.appendChild(row);
    });
}

async function launchSysApp(a) {
    try {
        const d = await api("/api/launch-sys", { method: "POST", body: JSON.stringify({ cmd: a.cmd }) });
        toast(d.ok ? `已启动 ${a.name}` : `启动失败: ${d.error}`);
    } catch (e) {
        toast(`启动失败: ${e.message}`);
    }
}

/* ================= 模型管理 / API Key ================= */
// 模型/密钥操作的状态提示：modelsModal 已并入设置，提示统一写到设置的页脚
function modelsMsg(t) {
    const m = $("#modelsMsg") || $("#saveMsg");
    if (m) m.textContent = t || "";
}

// 模型管理 / API Key 已经并入「设置」的分页里，这里只做兼容跳转。
function openModels() { openSettings("api"); }
function closeModels() { closeSettings(); }
function setModelsTab(tab) { setSettingsTab(tab === "keys" ? "api" : "model"); }

function applyModelChoice(model) {
    config.aim_model = model;
    persistConfig();
    const opt = [...modelSelect.options].find(o => o.value === model);
    if (opt) modelSelect.value = model;
    updateModelChip();
}
// 供桌面设置页保存“模型输入框”后同步页面状态，避免下一次改背景时把旧模型写回去。
window.aaimSetModel = function (model) {
    const m = String(model || "").trim();
    if (m) applyModelChoice(m);
};

async function loadAimModels() {
    const box = $("#aimModelList");
    if (!box) return;
    box.innerHTML = '<div class="empty">加载中…</div>';
    try {
        const d = await api("/api/aim/models");
        const models = d.models || [];
        const current = d.current || currentModel();
        if (!models.length) {
            box.innerHTML = '<div class="empty">未检测到模型' + (d.error ? '：' + esc(d.error) : '') + '</div>';
            return;
        }
        box.innerHTML = "";
        models.forEach(m => {
            const row = document.createElement("div");
            row.className = "model-item" + (m === current ? " selected" : "");
            const n = document.createElement("span");
            n.className = "n"; n.textContent = m;
            const b = document.createElement("button");
            b.className = "chip small";
            b.textContent = m === current ? "当前" : "使用";
            b.disabled = (m === current);
            b.addEventListener("click", () => switchAimModel(m));
            row.append(n, b);
            box.appendChild(row);
        });
    } catch (e) {
        box.innerHTML = '<div class="empty">加载失败</div>';
    }
}

async function switchAimModel(model) {
    modelsMsg("切换中…");
    try {
        const d = await api("/api/aim/model/switch", { method: "POST", body: JSON.stringify({ model }) });
        if (!d.ok) { modelsMsg("切换失败: " + (d.error || "")); return; }
        applyModelChoice(model);
        modelsMsg(d.msg || ("已切换到 " + model));
        loadAimModels();
    } catch (e) {
        modelsMsg("切换失败: " + e.message);
    }
}

async function loadAimKeys() {
    const box = $("#aimKeyList");
    if (!box) return;
    box.innerHTML = '<div class="empty">加载中…</div>';
    try {
        const d = await api("/api/aim/apikeys");
        renderAimKeys(d.keys || []);
    } catch (e) {
        box.innerHTML = '<div class="empty">加载失败</div>';
    }
}

function renderAimKeys(keys) {
    const box = $("#aimKeyList");
    if (!box) return;
    if (!keys.length) { box.innerHTML = '<div class="empty">暂无模型账户</div>'; return; }
    box.innerHTML = "";
    keys.forEach(k => {
        const row = document.createElement("div");
        row.className = "model-item" + (k.active ? " selected" : "");
        const n = document.createElement("span");
        n.className = "n";
        const title = k.label || k.provider || "账户";
        const sub = [k.model, k.masked].filter(Boolean).join(" · ");
        n.innerHTML = `<b>${esc(title)}</b><span class="muted" style="display:block;font-size:11px;margin-top:2px;">${esc(sub)}</span>`;
        const use = document.createElement("button");
        use.className = "chip small";
        use.textContent = k.active ? "当前" : "使用";
        use.disabled = !!k.active;
        use.addEventListener("click", () => switchAimAccount(k.id, k.model));
        const b = document.createElement("button");
        b.className = "chip small danger"; b.textContent = "删除";
        b.addEventListener("click", () => removeAimKey(k.id, title));
        const ops = document.createElement("span");
        ops.style.display = "inline-flex"; ops.style.gap = "4px";
        ops.append(use, b);
        row.append(n, ops);
        box.appendChild(row);
    });
}

async function switchAimAccount(id, model) {
    modelsMsg("切换中…");
    try {
        const d = await api("/api/aim/model/switch", { method: "POST", body: JSON.stringify({ id, model }) });
        if (!d.ok) { modelsMsg("切换失败：" + (d.error || "")); return; }
        if (model) applyModelChoice(model);
        await Promise.all([loadAimKeys(), loadAimModels(), loadModels({ silent: true })]);
        modelsMsg("已切换账户");
    } catch (e) { modelsMsg("切换失败：" + e.message); }
}

async function addAimKey() {
    // 一个账户 = 一套厂商/接口/模型/Key；不再覆盖上一个 Key。
    const label = ($("#keyProvider").value || "").trim();
    const provider = ($("#providerPreset") ? $("#providerPreset").value : (config.provider || "")).trim();
    const baseUrl = ($("#baseUrlInput").value || "").trim();
    const model = ($("#modelInput").value || "").trim();
    const key = ($("#keyValue").value || "").trim();
    if (!baseUrl) { modelsMsg("请填写接口地址"); return; }
    if (!model) { modelsMsg("请填写模型名"); return; }
    if (!key) { modelsMsg("请填写 API Key"); return; }
    modelsMsg("保存中…");
    try {
        const d = await api("/api/aim/account", {
            method: "POST",
            body: JSON.stringify({ label, provider, base_url: baseUrl, model, api_key: key, activate: true }),
        });
        if (!d.ok) { modelsMsg("保存失败：" + (d.error || "")); return; }
        $("#keyValue").value = "";
        config.base_url = baseUrl;
        config.aim_model = model;
        applyModelChoice(model);
        if (d.accounts) renderAimKeys(d.accounts);
        else await loadAimKeys();
        await loadAimModels();
        modelsMsg("模型账户已保存并切换");
    } catch (e) {
        modelsMsg("保存失败：" + e.message);
    }
}

async function removeAimKey(id, label) {
    if (!id) return;
    if (!confirm(`删除模型账户「${label || id}」？`)) return;
    try {
        const d = await api("/api/aim/account/" + encodeURIComponent(id), { method: "DELETE" });
        if (!d.ok) { modelsMsg("删除失败：" + (d.error || "")); return; }
        renderAimKeys(d.accounts || []);
        modelsMsg("账户已删除");
        await loadAimModels();
    } catch (e) {
        modelsMsg("删除失败：" + e.message);
    }
}

async function refreshQuota() {
    const btn = $("#quotaBtn");
    const msg = $("#quotaMsg");
    const box = $("#quotaItems");
    if (!btn || !box) return;
    btn.disabled = true;
    if (msg) msg.textContent = "查询中…";
    box.innerHTML = '<div class="empty">查询中…</div>';
    try {
        const d = await api("/api/quota");
        if (msg) msg.textContent = d.message || "";
        const items = d.items || [];
        if (!items.length) {
            box.innerHTML = `<div class="empty">${esc(d.message || "没有取到额度")}</div>`;
            return;
        }
        box.innerHTML = "";
        items.forEach(it => {
            const row = document.createElement("div");
            row.className = "model-item";
            const n = document.createElement("span");
            n.className = "n";
            n.innerHTML = `<b>${esc(it.label)}</b> <span class="muted">${esc(it.value)}</span>`;
            row.appendChild(n);
            box.appendChild(row);
        });
    } catch (e) {
        if (msg) msg.textContent = "查询失败";
        box.innerHTML = `<div class="empty">查询失败：${esc(e.message || e)}</div>`;
    } finally {
        btn.disabled = false;
    }
}

/* ================= 技能 / MCP ================= */
let resourceCache = { skills: [], mcp: [] };
let mcpStatusCache = { servers: [], tools: [], lastError: "" };

async function loadResources() {
    const sk = $("#skillList"), mc = $("#mcpList");
    if (sk) sk.innerHTML = '<div class="empty">加载中…</div>';
    if (mc) mc.innerHTML = '<div class="empty">加载中…</div>';
    try {
        const [d, ms] = await Promise.all([
            api("/api/resources"),
            api("/api/mcp/status").catch(() => null),
        ]);
        resourceCache = { skills: d.skills || [], mcp: d.mcp || [] };
        mcpStatusCache = ms || { servers: [], tools: [], lastError: "" };
        renderResources();
    } catch (e) {
        if (sk) sk.innerHTML = '<div class="empty">加载失败</div>';
        if (mc) mc.innerHTML = '<div class="empty">加载失败</div>';
    }
}

function renderResources() {
    const sk = $("#skillList"), mc = $("#mcpList");
    if (sk) {
        sk.innerHTML = "";
        if (!resourceCache.skills.length) sk.innerHTML = '<div class="empty">暂无 Skill</div>';
        resourceCache.skills.forEach(item => {
            const row = document.createElement("div");
            row.className = "model-item";
            const n = document.createElement("span"); n.className = "n";
            n.innerHTML = `<b>${esc(item.name)}</b><span class="muted" style="display:block;font-size:11px;">${esc(item.description || "")}</span>`;
            const b = document.createElement("button"); b.className = "chip small danger"; b.textContent = "删除";
            b.addEventListener("click", () => removeResource("skill", item.name));
            row.append(n, b); sk.appendChild(row);
        });
    }
    if (mc) {
        mc.innerHTML = "";
        if (!resourceCache.mcp.length) mc.innerHTML = '<div class="empty">暂无 MCP 服务器</div>';
        resourceCache.mcp.forEach(item => {
            const row = document.createElement("div");
            row.className = "model-item";
            const n = document.createElement("span"); n.className = "n";
            const st = (mcpStatusCache.servers || []).find(s => s.name === item.name);
            let conn = "";
            if (st) {
                conn = st.connected
                    ? `　<span style="color:var(--green,#16a34a);">已连接 · ${st.tools || 0} 个工具</span>`
                    : `　<span style="color:var(--red,#dc2626);">未连接${st.error ? "：" + esc(String(st.error).slice(0, 60)) : ""}</span>`;
            }
            n.innerHTML = `<b>${esc(item.name)}</b>${conn}<span class="muted" style="display:block;font-size:11px;">${esc(item.command || "")} ${esc(item.args || "")}</span>`;
            const b = document.createElement("button"); b.className = "chip small danger"; b.textContent = "删除";
            b.addEventListener("click", () => removeResource("mcp", item.name));
            row.append(n, b); mc.appendChild(row);
        });
    }
}

async function removeResource(kind, name) {
    if (!confirm(`删除 ${kind === "skill" ? "Skill" : "MCP"}「${name}」？`)) return;
    try {
        const d = await api(kind === "skill" ? "/api/skill/delete" : "/api/mcp/delete", {
            method: "POST", body: JSON.stringify(kind === "skill" ? { name } : { name }),
        });
        toast((d && d.message) || "已删除");
        await loadResources();
    } catch (e) { toast("删除失败：" + e.message); }
}

document.addEventListener("click", async (e) => {
    const t = e.target;
    if (t && t.id === "mcpReloadBtn") {
        try {
            toast("正在重新连接 MCP…");
            const d = await api("/api/mcp/reload", { method: "POST" });
            toast((d && d.message) ? String(d.message).split("\n")[0] : "MCP 已刷新");
            await loadResources();
        } catch (err) { toast("重连失败：" + err.message); }
    }
    if (t && t.id === "skillInstallBtn") {
        const path = ($("#skillPathInput").value || "").trim();
        if (!path) { toast("请填写 Skill 文件夹路径"); return; }
        try {
            const d = await api("/api/skill/install", { method: "POST", body: JSON.stringify({ path }) });
            toast((d && d.message) || "已安装");
            $("#skillPathInput").value = "";
            await loadResources();
        } catch (err) { toast("安装失败：" + err.message); }
    }
    if (t && t.id === "mcpAddBtn") {
        const body = {
            name: ($("#mcpNameInput").value || "").trim(),
            command: ($("#mcpCommandInput").value || "").trim(),
            args: ($("#mcpArgsInput").value || "").trim(),
        };
        if (!body.name || !body.command) { toast("请填写 MCP 名称和命令"); return; }
        try {
            const d = await api("/api/mcp", { method: "POST", body: JSON.stringify(body) });
            toast((d && d.message) || "已保存");
            ["#mcpNameInput", "#mcpCommandInput", "#mcpArgsInput"].forEach(x => { const el = $(x); if (el) el.value = ""; });
            await loadResources();
        } catch (err) { toast("保存失败：" + err.message); }
    }
});

/* ================= 自动化 / 通道 / 常驻服务 ================= */
async function loadAutoTab() {
    try {
        const [hb, ch, svc, runs] = await Promise.all([
            api("/api/heartbeat"),
            api("/api/channels/status"),
            api("/api/service"),
            api("/api/automation/runs?limit=10"),
        ]);
        fillHeartbeat(hb);
        fillChannels(ch);
        fillService(svc);
        renderAutoRuns((runs && runs.runs) || []);
    } catch (e) {
        const el = document.getElementById("hbStatus");
        if (el) el.textContent = "加载失败：" + (e.message || e);
    }
}

let hbScratchRev = 0;
let hbLastServerScratch = "";
let hbDirty = false;
document.addEventListener("input", e => {
    if (e.target && e.target.id && e.target.id.startsWith("hb") && e.target.id !== "hbEnabled") hbDirty = true;
});
document.addEventListener("change", e => {
    if (e.target && e.target.id && e.target.id.startsWith("hb") && e.target.id !== "hbEnabled") hbDirty = true;
});
// 开关即生效：勾选「启用心跳巡检」立即落盘，避免自动刷新把未保存的勾选还原成关闭。
document.addEventListener("change", async e => {
    if (!e.target || e.target.id !== "hbEnabled") return;
    const on = !!e.target.checked;
    try {
        const d = await api("/api/heartbeat", { method: "POST", body: JSON.stringify({ enabled: on }) });
        if (d.ok === false) {
            e.target.checked = !on;
            toast(d.error || "心跳开关保存失败");
        } else {
            toast(on ? "心跳已启用" : "心跳已关闭");
            const st = document.getElementById("hbStatus"), s = d.status || {};
            if (st) st.textContent = (s.lastRunAt ? ("上次运行：" + s.lastRunAt) : "尚未运行") +
                (s.outside_active_hours ? " · 当前不在活跃时段" : "");
        }
    } catch (err) { e.target.checked = !on; toast("心跳开关失败：" + err.message); }
});
function fillHeartbeat(hb, force = false) {
    hb = hb || {};
    const edit = force || !hbDirty; // 用户正在填表时，后台刷新不覆盖未保存的输入
    const en = document.getElementById("hbEnabled"); if (en && edit) en.checked = !!hb.enabled;
    const iv = document.getElementById("hbInterval"); if (iv && edit) iv.value = Number(hb.interval_sec) || 1800;
    const pr = document.getElementById("hbPrompt"); if (pr && edit) pr.value = hb.prompt || "";
    const dl = document.getElementById("hbDeliver"); if (dl && edit) dl.value = (hb.deliver || []).join(",");
    const sc = document.getElementById("hbScratch"); if (sc && edit) sc.value = hb.scratch == null ? "" : String(hb.scratch);
    if (edit) {
        hbScratchRev = Number(hb.scratch_revision) || 0;
        hbLastServerScratch = hb.scratch == null ? "" : String(hb.scratch);
        const revEl = document.getElementById("hbScratchRev"); if (revEl) revEl.textContent = "rev " + hbScratchRev;
    }
    const skip = document.getElementById("hbSkipEmpty"); if (skip && edit) skip.checked = !!hb.skip_if_scratch_empty;
    const idle = document.getElementById("hbIdleOnly"); if (idle && edit) idle.checked = !!hb.idle_only;
    const setv = (id, v) => { const el = document.getElementById(id); if (el && edit) el.value = v == null ? "" : v; };
    const ah = hb.active_hours || null;
    setv("hbActiveStart", ah ? ah.start : ""); setv("hbActiveEnd", ah ? ah.end : ""); setv("hbActiveTz", ah ? (ah.timezone || "") : "");
    const pc = hb.pacing || null;
    setv("hbPacingMin", pc ? (pc.min || "") : ""); setv("hbPacingMax", pc ? (pc.max || "") : "");
    const oc = document.getElementById("hbOutcome");
    if (oc) {
        const lo = hb.last_outcome;
        oc.textContent = lo ? ("上次结果：" + (lo.outcome || "") + " · " + String(lo.summary || "").slice(0, 60)) : "";
    }
    const st = document.getElementById("hbStatus");
    if (st) {
        let txt = hb.lastRunAt ? ("上次运行：" + hb.lastRunAt) : "尚未运行";
        if (hb.exists === false) txt = "心跳任务已被删除（不会再自动重建）";
        else if (hb.outside_active_hours) txt += " · 当前不在活跃时段";
        st.textContent = txt;
    }
}

function fillChannels(ch) {
    ch = ch || {};
    const t = (ch.config && ch.config.telegram) || {};
    const w = (ch.config && ch.config.webhook) || {};
    const setv = (id, v) => { const el = document.getElementById(id); if (el) el.value = v == null ? "" : v; };
    const setc = (id, v) => { const el = document.getElementById(id); if (el) el.checked = !!v; };
    setc("tgEnabled", t.enabled); setv("tgToken", t.token || ""); setv("tgApiBase", t.api_base || "");
    const ids = t.allowed_chat_ids || [];
    setv("tgAllowed", ids.map(x => String(x)).join(","));
    setv("tgDefault", t.default_chat || "");
    setc("whEnabled", w.enabled); setv("whUrl", w.url || "");
    const wc = (ch.config && ch.config.wechat) || {};
    const wm = (ch.config && ch.config.wecom) || {};
    const sy = (ch.config && ch.config.system) || {};
    setc("wcEnabled", wc.enabled);
    setv("wcMode", wc.mode || "gewechat");
    setv("wcApiBase", wc.api_base || ""); setv("wcToken", wc.token || ""); setv("wcAppId", wc.app_id || "");
    setv("wcSendUrl", wc.send_url || ""); setv("wcSendSecret", wc.send_secret || "");
    setv("wcAllowed", (wc.allowed_wxids || []).join(","));
    setv("wcDefault", wc.default_wxid || ""); setv("wcInboundSecret", wc.inbound_secret || "");
    setc("wecomEnabled", wm.enabled); setv("wecomWebhook", wm.webhook || "");
    setc("sysEnabled", sy.enabled !== false);
    const st = document.getElementById("chStatus");
    if (st) st.textContent = "Telegram：" + (ch.telegram_running ? "轮询中" : "未运行") +
        (ch.telegram_error ? "（" + ch.telegram_error + "）" : "") +
        "　默认投递：" + ((ch.default_targets || []).join(", ") || "未配置");
}

function fillService(svc) {
    svc = svc || {};
    const el = document.getElementById("svcStatus");
    if (!el) return;
    if (!svc.supported) { el.textContent = svc.note || "当前系统不支持常驻服务"; return; }
    el.textContent = (svc.installed ? "已安装" : "未安装") +
        (svc.enabled ? " · 已启用" : "") +
        (svc.active ? " · 运行中（PID " + (svc.main_pid || "?") + "）" : " · 未运行") +
        "　启用后在终端运行 aaim --install-service 可立即接管当前实例";
}

function renderAutoRuns(runs) {
    window._autoRuns = runs || [];
    const box = document.getElementById("autoRuns"); if (!box) return;
    box.innerHTML = "";
    if (!runs.length) { box.innerHTML = '<div class="empty">暂无运行记录</div>'; return; }
    runs.forEach((r, i) => {
        const row = document.createElement("div"); row.className = "model-item auto-run-row";
        const n = document.createElement("span"); n.className = "n"; n.style.flex = "1"; n.style.minWidth = "0";
        const st = r.status || "";
        const body = (st === "error" || st === "skipped" ? (r.error || r.summary || "") : (r.answer || r.outcomeSummary || r.summary || (st === "silent" ? "(静默)" : ""))) || "";
        const kind = r.kind === "heartbeat" ? "心跳" : (r.kind === "telegram" ? "Telegram" : "自动化");
        const canRun = st !== "silent" && st !== "error" && st !== "skipped" && String(body).trim().length > 0 && String(body).trim() !== "(静默)";
        n.innerHTML = `<div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">` +
            `<span style="flex:1;min-width:120px;"><b>${esc(r.title || kind)}</b> <span class="muted">${esc(kind)} · ${esc(st)} · ${esc(r.time || "")} · ${esc(String(r.ms || 0))}ms</span></span>` +
            (canRun ? `<button type="button" class="chip auto-run-exec" data-run-idx="${i}">${esc(t("auto.exec"))}</button>` : "") +
            `</div>` +
            (body ? `<details class="auto-run-details" style="margin-top:4px;"><summary class="muted" style="cursor:pointer;font-size:11px;">${esc(t("auto.viewFull"))}</summary>` +
                `<pre class="log-view auto-run-full" style="white-space:pre-wrap;max-height:360px;overflow:auto;margin-top:4px;">${esc(String(body))}</pre></details>` : "");
        row.appendChild(n); box.appendChild(row);
    });
}

// 点击「立即执行」：把心跳/自动化给出的完整结果作为新对话任务，直接用 Agent 模式跑起来。
document.addEventListener("click", (e) => {
    const btn = e.target && e.target.closest ? e.target.closest(".auto-run-exec") : null;
    if (!btn) return;
    const idx = Number(btn.dataset.runIdx || -1);
    const r = (window._autoRuns || [])[idx];
    if (!r) return;
    const st = r.status || "";
    if (st === "silent" || st === "skipped") { toast("该次运行没有可执行的结果"); return; }
    const body = (st === "error" ? (r.error || r.summary || "") : (r.answer || r.outcomeSummary || r.summary || "")) || "";
    if (!String(body).trim()) { toast("没有可执行的结果"); return; }
    const prompt = "以下是心跳/自动化巡检给出的结果与待办，请立即逐项开始执行其中需要处理的事项（需要用户确认的操作先说明，完成后汇报结果）：\n\n" + String(body).trim();
    try { closeSettings(); } catch (err) { }
    try { newChat(); } catch (err) { }
    send({ reuse: prompt, forceAgent: true }).catch(() => { });
});

document.addEventListener("click", async (e) => {
    const t = e.target;
    if (!t || !t.id) return;
    if (t.id === "hbSave") {
        try {
            const aStart = $("#hbActiveStart").value.trim(), aEnd = $("#hbActiveEnd").value.trim();
            const pMin = $("#hbPacingMin").value.trim(), pMax = $("#hbPacingMax").value.trim();
            const d = await api("/api/heartbeat", {
                method: "POST",
                body: JSON.stringify({
                    enabled: $("#hbEnabled").checked,
                    interval_sec: Number($("#hbInterval").value) || 1800,
                    prompt: $("#hbPrompt").value || "",
                    deliver: $("#hbDeliver").value.trim(),
                    scratch: $("#hbScratch").value,
                    scratch_revision: hbScratchRev,
                    skip_if_scratch_empty: $("#hbSkipEmpty").checked,
                    idle_only: $("#hbIdleOnly").checked,
                    active_hours_start: aStart,
                    active_hours_end: aEnd,
                    active_hours_timezone: $("#hbActiveTz").value.trim(),
                    clear_active_hours: !aStart && !aEnd,
                    pacing_min: pMin,
                    pacing_max: pMax,
                    clear_pacing: !pMin && !pMax,
                }),
            });
            if (d.status) fillHeartbeat(d.status, true);
            if (d.ok === false) {
                const msg = d.error || "保存失败";
                if (/版本冲突/.test(msg) && d.status) {
                    // 后台心跳刚写入了新留言：同步 revision；若用户未改留言则一并刷新，避免反复冲突。
                    hbScratchRev = Number(d.status.scratch_revision) || hbScratchRev;
                    const sc = $("#hbScratch");
                    const serverScratch = d.status.scratch == null ? "" : String(d.status.scratch);
                    if (sc && sc.value === hbLastServerScratch) sc.value = serverScratch;
                    hbLastServerScratch = serverScratch;
                    const revEl = document.getElementById("hbScratchRev");
                    if (revEl) revEl.textContent = "rev " + hbScratchRev;
                    toast("心跳留言刚被后台更新，已同步版本号，请再点一次保存");
                } else toast(msg);
            } else { hbDirty = false; toast("心跳设置已保存"); }
        } catch (err) { toast("保存失败：" + err.message); }
    } else if (t.id === "hbRun") {
        try {
            const d = await api("/api/heartbeat/run", { method: "POST" });
            toast(d.ok ? "已触发巡检" : "未触发（检查活跃时段/任务是否存在）");
            setTimeout(loadAutoTab, 1800);
        } catch (err) { toast("触发失败：" + err.message); }
    } else if (t.id === "chSave") {
        try {
            const allowed = String($("#tgAllowed").value || "").split(/[,，\s]+/).filter(Boolean);
            await api("/api/channels/config", {
                method: "POST",
                body: JSON.stringify({
                    telegram: {
                        enabled: $("#tgEnabled").checked,
                        token: $("#tgToken").value.trim(),
                        api_base: $("#tgApiBase").value.trim(),
                        allowed_chat_ids: allowed,
                        default_chat: $("#tgDefault").value.trim(),
                    },
                    webhook: { enabled: $("#whEnabled").checked, url: $("#whUrl").value.trim() },
                    wechat: {
                        enabled: $("#wcEnabled").checked,
                        mode: $("#wcMode").value,
                        api_base: $("#wcApiBase").value.trim(),
                        token: $("#wcToken").value.trim(),
                        app_id: $("#wcAppId").value.trim(),
                        send_url: $("#wcSendUrl").value.trim(),
                        send_secret: $("#wcSendSecret").value.trim(),
                        allowed_wxids: String($("#wcAllowed").value || "").split(/[,，\s]+/).filter(Boolean),
                        default_wxid: $("#wcDefault").value.trim(),
                        inbound_secret: $("#wcInboundSecret").value.trim(),
                    },
                    wecom: { enabled: $("#wecomEnabled").checked, webhook: $("#wecomWebhook").value.trim() },
                    system: { enabled: $("#sysEnabled").checked },
                }),
            });
            toast("通道设置已保存");
            await loadAutoTab();
        } catch (err) { toast("保存失败：" + err.message); }
    } else if (t.id === "chTest") {
        const msg = $("#chMsg"); if (msg) msg.textContent = "发送中…";
        try {
            const d = await api("/api/channels/test", { method: "POST", body: "{}" });
            const ok = d.ok ? "测试消息已发送" : (d.message || "发送失败");
            if (msg) msg.textContent = ok;
            toast(ok);
        } catch (err) { if (msg) msg.textContent = "发送失败：" + err.message; }
    } else if (t.id === "svcInstall") {
        try {
            const d = await api("/api/service/install", { method: "POST" });
            toast(d.ok ? (d.note || "已启用常驻服务") : ("失败：" + (d.error || "未知错误")));
            await loadAutoTab();
        } catch (err) { toast("操作失败：" + err.message); }
    } else if (t.id === "svcUninstall") {
        if (!confirm("停用常驻服务？若当前正由服务运行，界面会断开。")) return;
        try {
            const d = await api("/api/service/uninstall", { method: "POST" });
            toast(d.message || (d.ok ? "已停用" : "失败"));
            await loadAutoTab();
        } catch (err) { toast("操作失败：" + err.message); }
    } else if (t.id === "trSearchBtn") {
        const q = ($("#trQuery").value || "").trim();
        const box = $("#trResults"); if (!box) return;
        if (!q) { box.innerHTML = '<div class="empty">请输入关键词</div>'; return; }
        box.innerHTML = '<div class="empty">搜索中…</div>';
        try {
            const d = await api("/api/transcripts/search?q=" + encodeURIComponent(q) + "&limit=12");
            const ms = d.matches || [];
            if (!ms.length) { box.innerHTML = '<div class="empty">没有找到匹配记录</div>'; return; }
            box.innerHTML = "";
            ms.forEach(m => {
                const row = document.createElement("div"); row.className = "model-item";
                const n = document.createElement("span"); n.className = "n";
                const kindLabel = m.kind === "transcript" ? (m.runKind || "转录") : (m.kind === "memory" ? "记忆" : "历史会话");
                n.innerHTML = `<b>${esc(m.title || m.id || "")}</b> <span class="muted">${esc(kindLabel)} · ${esc(m.time || "")}</span>` +
                    `<span class="muted" style="display:block;font-size:11px;">${esc(String(m.snippet || "").slice(0, 220))}</span>`;
                row.appendChild(n); box.appendChild(row);
            });
        } catch (err) { box.innerHTML = '<div class="empty">搜索失败</div>'; }
    }
});

/* ================= 插件 ================= */
let pluginCache = { dir: "", plugins: [] };

function renderPluginList() {
    const box = $("#pluginList");
    if (!box) return;
    const list = pluginCache.plugins || [];
    if (!list.length) {
        box.innerHTML = '<div class="empty">还没有插件。可以点「安装示例」或把插件文件夹放进插件目录。</div>';
        return;
    }
    box.innerHTML = "";
    list.forEach(p => {
        const row = document.createElement("div");
        row.className = "model-item";
        row.style.alignItems = "flex-start";

        const n = document.createElement("span");
        n.className = "n";
        n.style.lineHeight = "1.55";
        const tools = (p.tools || []).map(t => `<code>${esc(t.exposed || t.name)}</code>`).join(" ");
        n.innerHTML = `<b>${esc(p.name || p.id)}</b> ` +
            `<span class="muted">${esc(p.version || "")}</span> ` +
            `<span class="muted">${p.enabled ? "启用" : "停用"}</span>` +
            (p.description ? `<br><span class="muted">${esc(p.description)}</span>` : "") +
            (p.error ? `<br><span style="color:#e57373">${esc(p.error)}</span>` : "") +
            (tools ? `<br><span class="muted" style="font-size:11px;">工具：${tools}</span>` : "");

        const btns = document.createElement("span");
        btns.style.display = "flex";
        btns.style.gap = "4px";
        const toggle = document.createElement("button");
        toggle.className = "chip small";
        toggle.textContent = p.enabled ? "停用" : "启用";
        toggle.addEventListener("click", async () => {
            await pluginPost("/api/plugins/toggle", { id: p.id, enabled: !p.enabled });
        });
        const del = document.createElement("button");
        del.className = "chip small danger";
        del.textContent = "删除";
        del.addEventListener("click", async () => {
            if (!confirm(`删除插件「${p.name || p.id}」？`)) return;
            await pluginPost("/api/plugins/delete", { id: p.id });
        });
        btns.append(toggle, del);
        row.append(n, btns);
        box.appendChild(row);
    });
}

async function loadPlugins() {
    const box = $("#pluginList");
    if (box) box.innerHTML = '<div class="empty">加载中…</div>';
    try {
        const d = await api("/api/plugins");
        pluginCache = { dir: d.dir || "", plugins: d.plugins || [] };
        const dir = $("#pluginDir");
        if (dir) dir.value = pluginCache.dir;
        renderPluginList();
    } catch (e) {
        if (box) box.innerHTML = `<div class="empty">加载失败：${esc(e.message || e)}</div>`;
    }
}

async function pluginPost(path, body) {
    try {
        const d = await api(path, { method: "POST", body: JSON.stringify(body || {}) });
        if (d.plugins) {
            pluginCache.plugins = d.plugins;
            renderPluginList();
            setTimeout(() => { try { loadPluginUi(); } catch (e) { } }, 100);
        }
        if (d.message) toast(d.message);
        else if (d.ok === false) toast("操作失败");
        return d;
    } catch (e) {
        toast("操作失败：" + ((e && e.message) || e));
    }
}

const pluginReload = document.getElementById("pluginReload");
if (pluginReload) pluginReload.addEventListener("click", async () => {
    await pluginPost("/api/plugins/reload", {});
    toast("插件已重新加载");
});
const pluginExample = document.getElementById("pluginExample");
if (pluginExample) pluginExample.addEventListener("click", async () => {
    await pluginPost("/api/plugins/example", {});
});
const pluginOpenDir = document.getElementById("pluginOpenDir");
if (pluginOpenDir) pluginOpenDir.addEventListener("click", async () => {
    await pluginPost("/api/plugins/open-dir", {});
});
const pluginInstallBtn = document.getElementById("pluginInstallBtn");
if (pluginInstallBtn) pluginInstallBtn.addEventListener("click", async () => {
    const path = ($("#pluginInstallPath").value || "").trim();
    if (!path) { toast("请填写插件文件夹路径"); return; }
    const d = await pluginPost("/api/plugins/install", { path });
    if (d && d.ok) { $("#pluginInstallPath").value = ""; }
});

/* ================= 输入框 ================= */
function autosize() {
    input.style.height = "auto";
    input.style.height = Math.min(input.scrollHeight, 180) + "px";
}
input.addEventListener("input", autosize);
// 输入框聚焦时让背后的极光极缓慢流动
input.addEventListener("focus", () => document.body.classList.add("aurora-flow"));
input.addEventListener("blur", () => document.body.classList.remove("aurora-flow"));
// 粘贴图片/文件 -> 作为附件上传（粘贴纯文本则按默认处理，不拦截）
input.addEventListener("paste", (e) => {
    const cd = e.clipboardData;
    if (!cd) return;
    // 优先取剪贴板里的文件（含截图/图片/复制文件）
    let files = [];
    if (cd.files && cd.files.length) {
        files = Array.from(cd.files);
    } else if (cd.items && cd.items.length) {
        for (const it of cd.items) {
            if (it.kind === "file") {
                const f = it.getAsFile();
                if (f) files.push(f);
            }
        }
    }
    if (files.length) {
        e.preventDefault();   // 阻止把文件路径/二进制粘进文本框
        uploadFiles(files);
        toast(`已从剪贴板取到 ${files.length} 个文件`);
        return;
    }
    // WebKitGTK 的 paste 事件常常拿不到系统截图（GNOME 截图只把 PNG 放进剪贴板，
    // 也不暴露为 File）。这里只在“明确是图片”时阻止默认；文本、复制的文件等一律
    // 放任默认粘贴，避免误伤，同时后台静默探测剪贴板图片。
    let types = [];
    try { types = cd.types ? Array.from(cd.types) : []; } catch (_) {}
    const hasImage = types.some(t => /^image\//i.test(t));
    const hasTextType = types.some(t => /^text\//i.test(t));
    if (hasImage) e.preventDefault();
    if (hasImage || !hasTextType) pasteClipboardImage(!hasImage);
});
input.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !(e.ctrlKey || e.metaKey)) {
        e.preventDefault();
        send();
    }
});
/* 全局 Esc：先关最上层弹窗/菜单；没有弹层时停止当前对话（提示行里写的「Esc 停止」）。
   以前只绑在输入框上，焦点在正文、按钮或窗口刚切回来时按 Esc 没反应；弹窗也没有 Esc 关闭。 */
document.addEventListener("keydown", (e) => {
    if (e.key !== "Escape" || e.defaultPrevented) return;
    if (document.querySelector(".shot-pick")) return; // 选区截图自己的 Esc 处理
    const modal = Array.from(document.querySelectorAll(".modal-mask, .modal-back"))
        .find(m => !m.classList.contains("hidden"));
    if (modal) {
        e.preventDefault();
        if (modal.id === "imagePreviewModal" && typeof closeImagePreview === "function") closeImagePreview();
        else if (modal.id === "settingsModal" && typeof closeSettings === "function") closeSettings();
        else closeModal(modal.id);
        return;
    }
    if (document.querySelector(".more-menu:not(.hidden), .mode-menu:not(.hidden), .h-more-menu:not(.hidden)")) return; // 菜单自己的 Esc 处理
    const itemMenu = document.querySelector(".h-item-menu");
    if (itemMenu) { itemMenu.remove(); return; }
    if (runOf(convId)) {
        e.preventDefault();
        stop();
    }
});
/* 首页推荐问题：优先用 AI 生成的，失败时保留 HTML 里的静态兜底。
   「换一批」强制刷新；否则服务端缓存 6 小时，客户端 6 小时再拉一次。 */
function suggIcon(q) {
    const s = String(q || "");
    if (/(代码|项目|程序|调试|bug|脚本)/i.test(s)) return "cpu";
    if (/(文件|文档|表格|PPT|Word|Excel|简历)/i.test(s)) return "globe";
    if (/(搜索|查一下|资料|新闻|网页|链接)/i.test(s)) return "book";
    if (/(周报|日报|写作|总结|邮件|文案|计划)/i.test(s)) return "pen";
    if (/(可视化|图表|成绩|柱状|折线|饼图|数据)/i.test(s)) return "chart";
    return "sparkle";
}
function renderSuggestions(items) {
    const box = $("#suggList");
    if (!box || !Array.isArray(items) || !items.length) return;
    const refresh = $("#suggRefresh");
    box.querySelectorAll(".sugg-chip").forEach(n => {
        if (n.id !== "suggRefresh") n.remove();
    });
    items.slice(0, 4).forEach(q => {
        const b = document.createElement("button");
        b.className = "chip sugg-chip";
        b.dataset.q = q;
        b.innerHTML = ic(suggIcon(q));
        b.appendChild(document.createTextNode(q));
        box.insertBefore(b, refresh);
    });
}
async function loadSuggestions(force) {
    try {
        const res = await fetch("/api/suggestions" + (force ? "?refresh=1" : ""));
        if (!res.ok) return;
        const d = await res.json();
        if (d && Array.isArray(d.items) && d.items.length) renderSuggestions(d.items);
    } catch (e) { /* 静态推荐兜底 */ }
}
/* 任务完成后的“下一步”按钮：点一下就把 message 发出去；点完自动收起。 */
document.addEventListener("click", (e) => {
    const b = e.target && e.target.closest ? e.target.closest(".next-action") : null;
    if (!b) return;
    e.preventDefault();
    const msg = b.dataset.message || "";
    if (!msg) return;
    const box = b.closest(".next-actions");
    if (box) { box._clicked = true; box.open = false; }
    input.value = msg;
    send();
});

(function initSuggestions() {
    const box = $("#suggList");
    if (!box) return;
    box.addEventListener("click", (e) => {
        const c = e.target.closest(".sugg-chip");
        if (!c) return;
        if (c.id === "suggRefresh") {
            toast("正在让 AI 换一批推荐…");
            loadSuggestions(true);
            return;
        }
        input.value = c.dataset.q || "";
        send();
    });
    setTimeout(() => loadSuggestions(false), 400);
    setInterval(() => loadSuggestions(false), 6 * 3600 * 1000);
})();

/* ================= 发送队列 ================= */

/*
 * 用户在上一个任务还在跑的时候也能按发送：消息进入本地队列，当前回合结束
 * （成功、失败、手动停止都算）后自动按顺序发出。
 *
 * 队列只存在页面内存里，不写后端——它属于"这一屏正在排的队"，刷新后消失。
 * 这样不会把用户已经忘了的旧草稿在下次打开时偷偷发出去。
 */
/* 排队按对话隔离：A 对话在跑时，B 对话发的消息直接并行发，
   只有往「正在跑的这个对话」里发才进入它自己的队列。 */
const sendQueues = new Map();
let queueTimer = 0;
function getSendQueue() {
    const k = runKeyOf(convId);
    if (!sendQueues.has(k)) sendQueues.set(k, []);
    return sendQueues.get(k);
}
function clearSendQueue() {
    getSendQueue().length = 0;
}

function ensureSendQueueBar() {
    const footer = document.getElementById("inputBar");
    if (!footer) return null;
    let bar = document.getElementById("sendQueueBar");
    if (bar) return bar;
    bar = document.createElement("div");
    bar.id = "sendQueueBar";
    bar.className = "send-queue hidden";
    bar.innerHTML =
        '<span class="send-queue-mark">排队</span>' +
        '<span class="send-queue-text"></span>' +
        '<button type="button" class="send-queue-clear">取消排队</button>';
    bar.querySelector(".send-queue-clear").addEventListener("click", () => {
        clearSendQueue();
        if (queueTimer) { clearTimeout(queueTimer); queueTimer = 0; }
        renderSendQueue();
        toast("已取消排队");
    });
    const card = footer.querySelector(".input-card");
    if (card) footer.insertBefore(bar, card);
    else footer.appendChild(bar);
    return bar;
}

function renderSendQueue() {
    const bar = ensureSendQueueBar();
    updateQueueMenu();
    if (!bar) return;
    const q = getSendQueue();
    bar.classList.toggle("hidden", q.length === 0);
    if (!q.length) return;
    const first = q[0] || {};
    let preview = String(first.text || "").replace(/\s+/g, " ").trim();
    if (!preview) preview = (first.files || []).map(f => f.name).join("、");
    if (preview.length > 46) preview = preview.slice(0, 45) + "…";
    const text = bar.querySelector(".send-queue-text");
    if (text) text.textContent = "下一条：" + preview + (q.length > 1 ? "（共 " + q.length + " 条）" : "");
}

/** 「更多」菜单里的排队入口：让这个功能能被找到，而不是只能靠"发着发着发现排上了"。 */
function updateQueueMenu() {
    const btn = document.getElementById("queueBtn");
    const lab = document.getElementById("queueBtnLabel");
    if (!btn || !lab) return;
    const n = getSendQueue().length;
    lab.textContent = n ? "排队发送：" + n + " 条（点击取消）" : "排队发送：空闲";
    btn.title = n
        ? "当前排了 " + n + " 条，任务结束后会自动依次发送；点击清空队列"
        : "任务正在运行时，你再发的消息会自动排队，等这一轮结束依次发送";
    btn.classList.toggle("queue-active", n > 0);
}

function enqueueSend(text, files) {
    const q = getSendQueue();
    q.push({
        text: String(text || ""),
        files: (files || []).map(f => ({ name: f.name, path: f.path })),
    });
    renderSendQueue();
    toast("已排队 " + q.length + " 条，当前任务结束后自动发送");
}

function setQueueMode(on) {
    if (!sendBtn) return;
    sendBtn.classList.toggle("queue-mode", !!on);
    sendBtn.title = on ? "排队发送（当前任务结束后自动发送）" : "发送";
}

function flushSendQueue() {
    const k = runKeyOf(convId);
    if (generating || !getSendQueue().length || queueTimer) { renderSendQueue(); return; }
    // 到点才从队列里取；先取再等的话，stop() 和 finally 双触发会把待发项吞掉。
    queueTimer = setTimeout(() => {
        queueTimer = 0;
        // 期间切了对话：这个队列留在原对话，等切回去再发
        if (String(convId) !== k) return;
        if (generating || !getSendQueue().length) { renderSendQueue(); return; }
        const item = getSendQueue().shift();
        renderSendQueue();
        send({ reuse: item.text, files: item.files, fromQueue: true, keepInput: true });
    }, 260);
}

/* ================= 实时执行计划 ================= */

/*
 * planSet / planUpdate 是阻塞工具，没法往流里写事件；这里每秒拉一次快照。
 * 计划面板放在侧栏「新对话」下面：不占聊天区，又能在任何界面一眼看到进度。
 */
let planSig = "";

/** 用户手动关掉的那个计划（用"目标 + 各步文字"做标识，状态变化不影响它）。 */
let planDismissedKey = "";
let lastPlanKey = "";

/** 计划的身份：只有目标或步骤本身变了才算"另一个计划"。 */
function planKeyOf(p) {
    return (p && p.title ? p.title : "") + "|" +
        ((p && p.steps) || []).map(x => x.text || "").join("\u0001");
}

function ensurePlanPanel() {
    const side = document.getElementById("sidebar");
    if (!side) return null;
    let panel = document.getElementById("planPanel");
    if (panel) return panel;
    panel = document.createElement("div");
    panel.id = "planPanel";
    panel.className = "plan-panel hidden";
    panel.innerHTML =
        '<div class="plan-head">' +
          '<span class="plan-title">任务拆解</span>' +
          '<span id="planCount" class="plan-count"></span>' +
          // 关闭按钮只在全部完成后出现：任务跑到一半不能顺手把它关掉
          '<button type="button" id="planClose" class="plan-close hidden" title="关闭计划面板">' +
            '<svg class="icon"><use href="#i-x"/></svg>' +
          '</button>' +
        '</div>' +
        '<div id="planGoal" class="plan-goal"></div>' +
        '<ol id="planList" class="plan-list"></ol>';
    panel.querySelector("#planClose").addEventListener("click", () => {
        // 记住"这个计划被用户关掉了"：轮询每秒都在跑，
        // 不记住的话下一秒它又回来了，关了等于没关。
        planDismissedKey = lastPlanKey;
        panel.classList.add("hidden");
    });
    const newBtn = document.getElementById("newChatBtn");
    if (newBtn && newBtn.parentNode === side) side.insertBefore(panel, newBtn.nextSibling);
    else side.appendChild(panel);
    return panel;
}

function renderPlanPanel(p) {
    const panel = ensurePlanPanel();
    if (!panel) return;
    if (!p || !p.total) {
        panel.classList.add("hidden");
        // 计划被清空（新对话/planClear）：把"已关闭"的记忆也清掉，
        // 否则下次排出同样的计划会被误判成"用户关过"。
        planDismissedKey = "";
        lastPlanKey = "";
        return;
    }
    lastPlanKey = planKeyOf(p);
    // 用户已经关掉这个计划了：保持关闭，直到出现另一个计划
    if (planDismissedKey && planDismissedKey === lastPlanKey) {
        panel.classList.add("hidden");
        return;
    }
    panel.classList.remove("hidden");
    // 全部完成且没有卡住 → 给个完成态，并把关闭按钮放出来
    const steps = p.steps || [];
    const allDone = (p.done || 0) >= p.total && !steps.some(s => s.status === "blocked");
    panel.classList.toggle("all-done", allDone);
    const closeBtn = panel.querySelector("#planClose");
    if (closeBtn) closeBtn.classList.toggle("hidden", !allDone);
    const count = panel.querySelector("#planCount");
    if (count) count.textContent = (p.done || 0) + "/" + p.total;
    const goal = panel.querySelector("#planGoal");
    if (goal) goal.textContent = p.title || "AI 正在按任务拆解执行";
    const list = panel.querySelector("#planList");
    if (!list) return;
    list.innerHTML = "";
    (p.steps || []).forEach((s, i) => {
        const li = document.createElement("li");
        li.className = "plan-step " + (s.status || "todo");
        const mark = document.createElement("span");
        mark.className = "plan-mark " + (s.status || "todo");
        mark.textContent = s.status === "done" ? "✓"
            : s.status === "doing" ? "›"
            : s.status === "blocked" ? "!"
            : "○";
        const body = document.createElement("span");
        body.className = "plan-text";
        body.textContent = (i + 1) + ". " + (s.text || "");
        const note = document.createElement("span");
        note.className = "plan-note";
        note.textContent = s.note || "";
        if (!note.textContent) note.style.display = "none";
        body.appendChild(note);
        li.append(mark, body);
        list.appendChild(li);
    });
    panel.classList.toggle("has-blocked", (p.steps || []).some(s => s.status === "blocked"));
}

async function pollPlan() {
    try {
        // 必须和 /api/chat 使用同一个会话 sid。以前这里误用了 AAIM_UI_SESSION
        // （页面实例 id），而 planSet 存的是 chatSid(convId)，两边永远对不上，
        // 所以任务列表一直为空、不显示。
        const sid = (typeof chatSid === "function") ? chatSid(convId) : "";
        const r = await fetch("/api/plan?sid=" + encodeURIComponent(sid), { cache: "no-store" });
        if (!r.ok) return;
        const p = await r.json();
        const sig = JSON.stringify({
            t: p.title || "",
            d: p.done || 0,
            n: p.total || 0,
            s: (p.steps || []).map(x => [x.text, x.status, x.note]),
        });
        if (sig === planSig) return;
        planSig = sig;
        renderPlanPanel(p);
    } catch (e) { /* 计划面板失败不影响聊天 */ }
}

/* 电脑版恢复显示执行计划（任务清单）：后端 plan 状态与轮询都保留。 */
setInterval(pollPlan, 1000);
setTimeout(pollPlan, 200);
document.addEventListener("aaim:turn-done", () => { try { pollPlan(); } catch (e) { } });

/* ================= 绑定 ================= */
sendBtn.addEventListener("click", () => send());
stopBtn.addEventListener("click", stop);
// 「更多 → 排队发送」：有积压就清空，没有就说明怎么用。
// 以前这个功能只能靠"任务跑着的时候又发了一句，发现排上了"才知道，
// 菜单里没有任何入口。
(function initQueueMenu() {
    const btn = document.getElementById("queueBtn");
    if (!btn) return;
    btn.addEventListener("click", () => {
        if (getSendQueue().length) {
            clearSendQueue();
            if (queueTimer) { clearTimeout(queueTimer); queueTimer = 0; }
            renderSendQueue();
            toast("已取消排队");
        } else {
            toast("任务运行中再发消息会自动排队；这里显示并管理队列");
        }
    });
    updateQueueMenu();
})();
attachBtn.addEventListener("click", pickFiles);
$("#newChatBtn").addEventListener("click", newChat);
$("#sidebarToggle").addEventListener("click", toggleSidebar);
if ($("#appSecToggle")) $("#appSecToggle").addEventListener("click", toggleAppSec);
$("#batchCopy").addEventListener("click", batchCopy);
$("#batchDel").addEventListener("click", batchDelete);
$("#batchCancel").addEventListener("click", exitMultiMode);
hClearBtn.addEventListener("click", hClear);
hDelBtn.addEventListener("click", hBatchDelete);
// 「切换 aim 会话」已从主界面移除（它和本机的历史记录不是一回事，容易混淆）。
// 弹窗和接口都还在，只是没有入口；这里做空值保护，免得元素不在时抛错中断后面的绑定。
const convBtnEl = $("#convBtn");
if (convBtnEl) convBtnEl.addEventListener("click", () => {
    openModal("convModal");
    loadConversations();
});
const convCloseEl = $("#convClose");
if (convCloseEl) convCloseEl.addEventListener("click", () => closeModal("convModal"));
const convCancelEl = $("#convCancel");
if (convCancelEl) convCancelEl.addEventListener("click", () => closeModal("convModal"));
const convModalEl = $("#convModal");
if (convModalEl) convModalEl.addEventListener("click", (e) => { if (e.target === convModalEl) closeModal("convModal"); });
const hMultiBtn = $("#hMultiBtn");   // 已移入右键菜单，侧栏不再有按钮
if (hMultiBtn) hMultiBtn.addEventListener("click", () => {
    if (historyMulti) exitHistoryMulti();
    else enterHistoryMulti();
});
$("#settingsBtn").addEventListener("click", () => openSettings());
$("#modelChip").addEventListener("click", () => openSettings("model"));
document.querySelectorAll("#settingsNav .settings-nav-item").forEach(b =>
    b.addEventListener("click", () => setSettingsTab(b.dataset.tab)));
$("#settingsClose").addEventListener("click", closeSettings);
settingsModal.addEventListener("click", (e) => { if (e.target === settingsModal) closeSettings(); });
$("#settingsSave").addEventListener("click", saveSettings);
$("#detectBtn").addEventListener("click", () => loadModels({ silent: false }));

/* ---------- 模型管理 / API Key 事件（已并入设置分页） ---------- */
$("#modelAddBtn").addEventListener("click", () => {
    const v = ($("#modelAddInput").value || "").trim();
    if (v) switchAimModel(v);
});
const econPresetBtn = document.getElementById("econPresetBtn");
if (econPresetBtn) econPresetBtn.addEventListener("click", async () => {
    // 省钱优先：关思考（DeepSeek 的思考按输出计费）、收紧输出上限、
    // 提前压缩并强制修剪旧工具输出。随时可再用「质量优先」切回。
    const body = {
        think_level: "off",
        deep_think: false,
        costlab_enabled: true,
        costlab_cache: true,
        costlab_prune: true,
        costlab_reconstruct: true,
        costlab_compress_tokens: 600_000,
        costlab_compress_target_tokens: 20_000,
        tool_out_chars: 600,
        strip_hist_thinking: true,
    };
    try {
        await api("/api/config", { method: "POST", body: JSON.stringify(body) });
        config = Object.assign(config, body);
        updateModelChip();
        try { applyLab(); } catch (e) { }
        toast("省钱优先已开启：关闭思考 · 8K 输出 · 更早压缩 + 旧工具输出修剪");
    } catch (e) {
        toast("切换失败：" + e.message);
    }
});
const qualityPresetBtn = document.getElementById("qualityPresetBtn");
if (qualityPresetBtn) qualityPresetBtn.addEventListener("click", async () => {
    const isDeepSeek = (config.provider || "") === "deepseek" || String(config.base_url || "").includes("deepseek");
    const body = { think_level: "high" };
    if (isDeepSeek) body.model = "deepseek-v4-pro";
    try {
        await api("/api/config", { method: "POST", body: JSON.stringify(body) });
        config = Object.assign(config, body);
        if (body.model) applyModelChoice(body.model); else updateModelChip();
        try { await loadModels({ silent: true }); } catch (e) { }
        try { await loadAimModels(); } catch (e) { }
        try { applyLab(); } catch (e) { }
        try { await refreshQuota(); } catch (e) { }
        toast(isDeepSeek
            ? "质量优先已开启：deepseek-v4-pro · 高思考 · 32K 输出"
            : "质量优先已开启：高思考 · 32K 输出");
    } catch (e) {
        toast("切换失败：" + e.message);
    }
});
$("#modelAddInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); $("#modelAddBtn").click(); }
});
$("#keyAddBtn").addEventListener("click", addAimKey);
$("#keyValue").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); addAimKey(); }
});
const quotaBtn = document.getElementById("quotaBtn");
if (quotaBtn) quotaBtn.addEventListener("click", refreshQuota);
// 顶部「API」按钮已并入设置，不再单独存在
(function () {
    const q = document.getElementById("quitBtn");
    if (!q) return;
    q.addEventListener("click", async () => {
        try { await fetch("/api/shutdown", { method: "POST" }); } catch (e) { }
        try { window.close(); } catch (e) { }
        setTimeout(() => { try { location.href = "about:blank"; } catch (e) { } }, 200);
    });
})();
document.querySelectorAll("#keyPresets .chip").forEach(b =>
    b.addEventListener("click", () => {
        const inp = $("#keyProvider"); if (inp) inp.value = b.dataset.prov || "";
        const v = $("#keyValue"); if (v) v.focus();
    }));
document.querySelectorAll("#bgSeg .seg-item").forEach(b => {
    b.addEventListener("click", () => setBg(b.dataset.bg));
});
document.querySelectorAll("#themeSeg .seg-item").forEach(b => {
    b.addEventListener("click", () => applyTheme(b.dataset.themeMode));
});
document.querySelectorAll("#fontSeg .seg-item").forEach(b => {
    b.addEventListener("click", () => applyAnswerFont(b.dataset.font));
});
const logRefreshBtn = document.getElementById("logRefresh");
if (logRefreshBtn) logRefreshBtn.addEventListener("click", loadLogs);
const logClearBtn = document.getElementById("logClear");
if (logClearBtn) logClearBtn.addEventListener("click", async () => {
    try { await api("/api/logs/clear", { method: "POST" }); } catch (e) { }
    loadLogs();
    toast("日志已清空");
});
document.getElementById("thinkSeg")?.addEventListener("change", e => setStepOpen("think", e.target.checked));
document.getElementById("toolSeg")?.addEventListener("change", e => setStepOpen("tool", e.target.checked));
const bgToggleBtn = document.getElementById("bgToggleBtn");
if (bgToggleBtn) bgToggleBtn.addEventListener("click", () => setBg(config.bg_style === "mono" ? "color" : "mono"));

/* ================= aim 会话切换 ================= */
let convMeta = {};

async function loadConversations() {
    const list = $("#convList");
    if (!list) return;
    list.innerHTML = '<div class="empty">加载中…</div>';
    try {
        const d = await api("/api/conversations");
        const convs = d.conversations || [];
        convMeta = {};
        convs.forEach(c => { convMeta[String(c.num)] = c; });
        list.innerHTML = convs.length
            ? convs.map(c => {
                const title = c.prompt || c.title || ("会话 #" + c.num);
                return `<button class="h-item" data-n="${c.num}"><div class="t">#${c.num} · ${esc(String(title))}</div><div class="m">${esc(String(c.time || ""))}</div></button>`;
            }).join('')
            : '<div class="empty">暂无会话</div>';
        list.querySelectorAll('.h-item').forEach(b => {
            b.onclick = () => switchConversation(Number(b.dataset.n));
        });
    } catch (e) {
        list.innerHTML = '<div class="empty">加载失败</div>';
    }
}

async function switchConversation(num) {
    updateHistorySave();
    try {
        const d = await api("/api/conversation/switch", {
            method: "POST",
            body: JSON.stringify({ num })
        });
        if (!d || !d.ok) { toast((d && d.error) || "切换失败"); return; }
        const meta = convMeta[String(num)] || {};
        closeModal("convModal");
        loadHistory({
            id: num,
            title: meta.prompt || meta.title || ("会话 #" + num),
            time: meta.time || "",
            rev: d.rev,
            messages: d.messages || []
        });
        toast("已切换到会话 #" + num);
    } catch (e) {
        toast("切换失败");
    }
}

function addNotice(text) {
    if (!messages.length) {
        welcome.classList.add("hidden");
        msgList.classList.remove("hidden");
    }
    msgList.appendChild(msgEl("system", text));
    msgList.scrollTop = msgList.scrollHeight;
}

/* ================= 帮助中心 ================= */
function openHelp() {
    openModal("helpModal");
}
(function initHelp() {
    const b = document.getElementById("helpBtn");
    if (b) b.addEventListener("click", openHelp);
    const c = document.getElementById("helpClose");
    if (c) c.addEventListener("click", () => closeModal("helpModal"));
    const ok = document.getElementById("helpOk");
    if (ok) ok.addEventListener("click", () => closeModal("helpModal"));
    const mask = document.getElementById("helpModal");
    if (mask) mask.addEventListener("click", (e) => { if (e.target === mask) closeModal("helpModal"); });
    // 例子点一下就填进输入框：帮助中心不是说明书，是可直接用的起点
    document.querySelectorAll(".help-ex").forEach(btn => {
        btn.addEventListener("click", () => {
            const q = btn.dataset.q || "";
            if (!q) return;
            closeModal("helpModal");
            input.value = q;
            try { autosize(); } catch (e) { }
            input.focus();
            // 选中占位部分，方便直接覆盖成具体路径
            try {
                const i = q.indexOf("：");
                input.setSelectionRange(q.length, q.length);
            } catch (e) { }
        });
    });
})();


/* 接口异常引导条（余额不足 / Key 无效 / 未配置）已按需求移除：
   这些提示条会长期停留在输入框上方，反而盖住正常内容。
   真正的报错现在只走 aim_notice 事件，在一轮对话末尾显示一行。 */
/* 强制退出/关机时，服务端把正在生成的回合写进草稿。启动后
   /api/resume 会给出这些会话；逐个打开并自动发送「继续」。
   只处理服务端记录的待续跑会话，正常刷新页面不会重复发送。 */
let autoResumeBusy = false;
async function autoResumeInterrupted() {
    if (autoResumeBusy) return;
    let ids = [];
    try {
        const d = await api("/api/resume");
        ids = (d && d.ids || []).map(String);
    } catch (e) { return; }
    if (!ids.length) return;
    autoResumeBusy = true;
    try {
        for (const id of ids) {
            try {
                const h = await api("/api/history/" + encodeURIComponent(id));
                if (!h || !h.ok || !h.record || !Array.isArray(h.record.messages)) {
                    await api("/api/resume/done", { method: "POST", body: JSON.stringify({ id }) });
                    continue;
                }
                loadHistory(h.record);
                // 让历史渲染和 convId 稳定后再发；问句完全由用户原本的未完成任务决定。
                await new Promise(r => setTimeout(r, 450));
                await send({ reuse: "继续", keepInput: true });
                await api("/api/resume/done", { method: "POST", body: JSON.stringify({ id }) });
            } catch (e) {
                // 续跑失败就保留标记，下次启动再试；不要吞掉用户原本的会话。
            }
        }
    } finally {
        autoResumeBusy = false;
    }
}

/* ================= 新版本提示 ================= */
let _updateUrl = "";
let _updateTimer = 0;
let _updateDismissed = false;

function openUpdateDownload() {
    if (!_updateUrl) return;
    api("/api/open-url", { method: "POST", body: JSON.stringify({ url: _updateUrl }) })
        .then((r) => { if (!r || !r.ok) throw new Error("open failed"); })
        .catch(() => {
            try { window.open(_updateUrl, "_blank"); } catch (e) {
                try { location.href = _updateUrl; } catch (e2) { }
            }
        });
}

function showUpdateBanner(d) {
    if (!d || !d.has_update || !d.url || _updateDismissed) return;
    _updateUrl = d.url;
    const banner = document.getElementById("updateBanner");
    const text = document.getElementById("updateBannerText");
    if (text) text.textContent = `发现新版本 ${d.latest}（当前 ${d.current}）`;
    if (banner) banner.classList.remove("hidden");
}

async function checkForUpdate() {
    clearTimeout(_updateTimer);
    try {
        const d = await api("/api/update");
        if (d && d.has_update) { showUpdateBanner(d); return; }
        if (d && d.checking) {
            _updateTimer = setTimeout(checkForUpdate, 8000);
            return;
        }
    } catch (e) { }
    _updateTimer = setTimeout(checkForUpdate, 30 * 60 * 1000);
}

(function initUpdateBanner() {
    const btn = document.getElementById("updateBannerBtn");
    const close = document.getElementById("updateBannerClose");
    if (btn) btn.addEventListener("click", openUpdateDownload);
    if (close) close.addEventListener("click", () => {
        _updateDismissed = true;
        const banner = document.getElementById("updateBanner");
        if (banner) banner.classList.add("hidden");
    });
    setTimeout(checkForUpdate, 2500);
})();

/* ================= 初始化 ================= */
(async function init() {
    try { fetch("/api/ui/hello", { method: "POST" }).catch(() => { }); } catch (e) { }
    try {
        config = Object.assign(config, await api("/api/config"));
    } catch (e) { }
    try { applyI18n(); } catch (e) { }
    try { renderUnlimitedBadge(); } catch (e) { }
    try { fillToolApi(); fillImageGen(); fillTaskbarIcon(); fillRelayThinkHint(); } catch (e) { }
    if (!config.engine) config.engine = "chat";
    // 半屏 / 窄窗口启动时侧栏默认收起，避免抽屉直接盖住正文。
    if (window.innerWidth <= 760) config.sidebar_open = false;
    // 配置未完成时不再弹引导条；顶部模型名旁边已经能看出没配好，
    // 第一次发送时后端也会通过 aim_notice 给出明确的错误。
    updateTopTitle();
    applyBg();
    applyTheme(themeMode());
    applyAnswerFont(answerFont());
    applyBalanceStop();
    applyModeSwitch();
    applyLab();
    updateSidebar();
    updateAppSec();
    await loadApps();
    await loadModels({ silent: true });
    updateModelChip();
    refreshHistory();
    syncEmpty();
    // 上次被强制退出/关机打断的任务：启动后自动回到对应会话并发送「继续」。
    setTimeout(() => { autoResumeInterrupted(); }, 900);
    input.focus();
    initSearch();
    initFav();
    loadFavorites();

    // 外部打开：?auto=1&msg=<urlencoded> → 自动开启新对话并发送该消息
    try {
        const q = new URLSearchParams(location.search);
        const msg = q.get("msg") || "";
        if (q.get("auto") === "1" && msg) {
            newChat();
            setTimeout(() => { send({ reuse: msg, keepInput: true }); }, 600);
        }
    } catch (e) { }
})();



/* =============== AI 活动记录 (功能#1/#2/#3) =============== */
let ctxShareOn = false;
let actTab = "win";

async function loadCtxState() {
    try { const d = await api("/api/activity?_=" + Date.now()); ctxShareOn = !!d.ctx_share; renderCtxBtn(); } catch (e) {}
}
function renderCtxBtn() {
    const b = document.getElementById("ctxBtn");
    if (!b) return;
    b.classList.toggle("selected", ctxShareOn);
    b.innerHTML = (ctxShareOn ? ic("radio") + "开" : ic("radio"));
    b.title = ctxShareOn ? "发送时自动附加活动上下文（点击关闭）" : "发送时自动附加活动上下文（点击开启）";
}
async function toggleCtxShare() {
    ctxShareOn = !ctxShareOn;
    renderCtxBtn();
    try { await api("/api/ctx_share", { method: "POST", body: JSON.stringify({ on: ctxShareOn }) }); toast(ctxShareOn ? "已开启：发送时自动附加活动上下文" : "已关闭活动上下文附加"); } catch (e) { ctxShareOn = !ctxShareOn; renderCtxBtn(); toast("切换失败"); }
    updateActHint();
}
async function fetchCtxText() {
    /* 发送时拼接用的上下文文本（读 /api/context，返回 {context,brief}） */
    const min = (typeof ctxMinOn === "number" && ctxMinOn > 0) ? ctxMinOn : 10;
    const d = await api("/api/context?minutes=" + min + "&_=" + Date.now());
    const brief = (d && (d.brief || d.context)) || "";
    return brief;
}

/* ---------- 发送时拼接：把活动上下文加到用户消息前 ---------- */
async function appendCtxToMessage(text) {
    let brief = "";
    try { brief = await fetchCtxText(); } catch (e) { return text; }
    if (!brief.trim()) return text;
    return "用户需要你读取以下最近活动记录辅助分析当前请求：\n" + brief + "\n\n---- 以下为用户当前请求 ----\n" + text;
}

/* ---------- 控制面板 ---------- */
function escHtml(s) {
    return String(s).replace(/&/g,"&amp;").replace(/</g,"&lt;").replace(/>/g,"&gt;").replace(/"/g,"&quot;");
}
function actOpen() { openModal("actModal"); actRefresh(); }
function actClose() { closeModal("actModal"); }
function setActTab(t) {
    actTab = t;
    document.querySelectorAll("#actModal .seg-item").forEach(x => x.classList.toggle("selected", x.dataset.tab === t));
    actRefresh();
}
function renderActStatus(st) {
    const dot = document.getElementById("actStatusDot");
    if (!dot) return;
    const live = st && st.running;
    const rc = st && st.event_count;
    dot.innerHTML = `<span class="dot ${live ? "on" : ""}"></span> ${live ? "记录中" : "未运行"} · ${rc||0} 条事件`;
    dot.title = (st && st.last_ts) ? ("最近事件: " + st.last_ts) : "";
}
function updateActHint() {
    const h = document.getElementById("actHint");
    if (h) h.textContent = ctxShareOn ? "开启中：下一条消息将自动附带窗口/文件活动记录。" : "";
    const tg = document.getElementById("ctxShareToggle");
    if (tg) { tg.textContent = ctxShareOn ? "开" : "关"; tg.classList.toggle("selected", ctxShareOn); }
}
async function actRefresh() {
    try {
        const d = await api("/api/activity?_=" + Date.now());
        ctxShareOn = !!d.ctx_share;
        renderCtxBtn(); updateActHint(); renderActStatus(d.status);
        const list = document.getElementById("actPanelList");
        if (!list) return;
        list.innerHTML = "";
        if (actTab === "win") {
            if (!d.windows || !d.windows.length) { list.innerHTML = '<div class="empty">暂无窗口记录</div>'; return; }
            d.windows.slice().reverse().forEach(w => {
                const row = document.createElement("div");
                row.style.cssText = "display:flex;gap:6px;align-items:flex-start;padding:3px 2px;border-bottom:1px solid rgba(128,128,128,.12);";
                const state = `<span class="dot ${w.state === "active" ? "on" : ""}"></span>`;
                row.innerHTML = `<span style="color:var(--text-2);flex:0 0 74px;font-size:11px;">${escHtml(w.ts||"").slice(11,19)}</span>` +
                    `<span style="flex:0 0 auto;">${state}</span>` +
                    `<span style="flex:1;">${escHtml(w.app||"")} · ${escHtml(w.title||"")}</span>`;
                list.appendChild(row);
            });
        } else {
            if (!d.files || !d.files.length) { list.innerHTML = '<div class="empty">暂无最近文件</div>'; return; }
            d.files.forEach(f => {
                const row = document.createElement("div");
                row.style.cssText = "display:flex;gap:6px;align-items:center;padding:4px 2px;border-bottom:1px solid rgba(128,128,128,.12);cursor:pointer;";
                row.title = "点击附加到会话，AI 将获得该文件路径：\n" + f.path;
                const icon = f.kind === "open" ? ic("folder") : ic("pen");
                row.innerHTML = `<span>${icon}</span><span style="flex:0 0 auto;max-width:190px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escHtml(f.name||"")}</span><span style="flex:1;color:var(--text-2);font-size:11px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escHtml(f.path||"")}</span><span class="chip small">＋ 附加</span>`;
                row.addEventListener("click", () => { attachRecentFile(f); });
                list.appendChild(row);
            });
        }
    } catch (e) {
        const list = document.getElementById("actPanelList");
        if (list) list.innerHTML = '<div class="empty">加载失败</div>';
    }
}
function attachRecentFile(f) {
    if (!f || !f.path) return;
    const base = (f.name || baseName(f.path) || "文件");
    const exists = attachedFiles.find(x => x.path === f.path);
    if (!exists) { attachedFiles.push({ name: base, path: f.path }); renderFileChips(); toast("已附加：" + base); }
    else { toast("该文件已在附加列表"); }
    actClose();
}

/* ---------- 事件绑定 ---------- */
(function initAct() {
    const ctxBtn = document.getElementById("ctxBtn");
    if (ctxBtn) ctxBtn.addEventListener("click", toggleCtxShare);
    const apb = document.getElementById("actPanelBtn");
    if (apb) apb.addEventListener("click", actOpen);
    const acl = document.getElementById("actClose");
    if (acl) acl.addEventListener("click", actClose);
    const actM = document.getElementById("actModal");
    if (actM) actM.addEventListener("click", e => { if (e.target === actM) actClose(); });
    const arf = document.getElementById("actRefresh");
    if (arf) arf.addEventListener("click", actRefresh);
    const tgs = document.getElementById("ctxShareToggle");
    if (tgs) tgs.addEventListener("click", toggleCtxShare);
    const tw = document.getElementById("actTabWin");
    if (tw) tw.addEventListener("click", () => setActTab("win"));
    const tf = document.getElementById("actTabFile");
    if (tf) tf.addEventListener("click", () => setActTab("file"));
    loadCtxState();
    // 进入聊天时若开启则提示
    setInterval(() => { if (document.getElementById("actModal") && !document.getElementById("actModal").classList.contains("hidden")) actRefresh(); }, 4000);
})();

/* =============== AI 记忆 页面 (#需求2) =============== */
let ctxMinOn = 10;           // 附加上下文时长（分钟），由 /api/memory 载入
let memUpdating = false;

function memOpen() { openModal("memModal"); memLoad(); }
function memClose() { closeModal("memModal"); }
function memFmtList(arr) { return (arr && arr.length) ? arr.join("、") : "(未记录)"; }

async function memLoad() {
    try {
        const d = await api("/api/memory?_=" + Date.now());
        ctxMinOn = Number(d.ctx_minutes) || 10;
        renderCtxMinSeg();
        renderMemInterval(d.interval);
        renderMemBody(d.memory, d.updated_at);
    } catch (e) { toast("加载记忆失败"); }
}
function renderMemInterval(iv) {
    document.querySelectorAll("#memIntervalSeg .seg-item").forEach(x =>
        x.classList.toggle("selected", x.dataset.iv === (iv || "off")));
}
function renderCtxMinSeg() {
    document.querySelectorAll("#ctxMinSeg .seg-item").forEach(x =>
        x.classList.toggle("selected", Number(x.dataset.min) === ctxMinOn));
}
function renderMemBody(m, updatedAt) {
    const el = document.getElementById("memBody");
    if (!el) return;
    // 桌面版 memory.md 是自由格式 Markdown，不是 Android 的结构化对象。
    if (typeof m === "string") {
        const text = (m || "").trim();
        el.innerHTML =
            '<div style="display:flex;align-items:center;gap:6px;color:var(--text-2);font-size:11px;margin-bottom:4px;">' +
            '<span>~/.aaim/memory.md</span><span class="spacer" style="flex:1;"></span>' +
            '<span>' + escHtml(updatedAt || "") + '</span></div>' +
            '<pre style="white-space:pre-wrap;word-break:break-word;margin:0;font:12px/1.65 var(--font, sans-serif);color:var(--text-1);">' +
            escHtml(text || "还没有记忆。点上面的按钮更新，或在对话里让 AI 记住。") + '</pre>';
        return;
    }
    m = m || {};
    const rows = [
        [ic("grid") + "用户习惯", memFmtList(m.habits)],
        [ic("briefcase") + "职业", m.profession || "(未记录)"],
        [ic("monitor") + "常用软件", memFmtList(m.common_apps)],
        [ic("pen") + "备注", m.notes || "(未记录)"],
    ];
    el.innerHTML = rows.map(([k, v]) =>
        `<div style="display:flex;gap:8px;"><span style="flex:0 0 90px;color:var(--text-2);">${k}</span><span style="flex:1;">${escHtml(v)}</span></div>`
    ).join("") +
    `<div style="border-top:1px solid rgba(128,128,128,.15);padding-top:6px;color:var(--text-2);font-size:11px;">最近更新：${escHtml(m.updated_at || "(从未更新)")}</div>`;
}
async function memUpdateNow() {
    if (memUpdating) return;
    memUpdating = true;
    const st = document.getElementById("memUpdateState");
    if (st) st.textContent = "AI 正在分析日志并更新记忆…";
    try {
        const d = await api("/api/memory/update", { method: "POST", body: JSON.stringify({ minutes: 60*24*7 }) });
        if (d.stubbed) {
            if (st) st.textContent = "模型尚未配置：请点「⋯ → 当前模型」填写接口地址、API Key 和模型名";
        } else if (d.saved) {
            if (st) st.innerHTML = ic("check") + "记忆已更新";
        } else {
            if (st) st.textContent = "更新完成（内容未变）";
        }
        memLoad();
        toast("记忆更新请求已处理");
    } catch (e) {
        if (st) st.textContent = "更新失败";
        toast("更新失败");
    }
    memUpdating = false;
}
async function memSetInterval(iv) {
    try {
        const d = await api("/api/memory/interval", { method: "POST", body: JSON.stringify({ interval: iv }) });
        if (d.ok) { renderMemInterval(iv); toast(d.interval === "off" ? "已关闭自动更新" : "自动循环更新已设为：" + d.interval); }
    } catch (e) { toast("设置失败"); }
}
async function memSetMinutes(min) {
    ctxMinOn = min;
    renderCtxMinSeg();
    try { await api("/api/config", { method: "POST", body: JSON.stringify({ ctx_minutes: min }) }); toast("附加上下文时长：" + min + " 分钟"); } catch (e) {}
}

(function initMem() {
    const mb = document.getElementById("memBtn");
    if (mb) mb.addEventListener("click", memOpen);
    const mc = document.getElementById("memClose");
    if (mc) mc.addEventListener("click", memClose);
    const mr = document.getElementById("memRefresh");
    if (mr) mr.addEventListener("click", memLoad);
    const mm = document.getElementById("memModal");
    if (mm) mm.addEventListener("click", e => { if (e.target === mm) memClose(); });
    const mu = document.getElementById("memUpdateBtn");
    if (mu) mu.addEventListener("click", memUpdateNow);
    document.querySelectorAll("#memIntervalSeg .seg-item").forEach(x =>
        x.addEventListener("click", () => memSetInterval(x.dataset.iv)));
    document.querySelectorAll("#ctxMinSeg .seg-item").forEach(x =>
        x.addEventListener("click", () => memSetMinutes(Number(x.dataset.min))));
    // 启动时载入 ctx 时长默认值
    api("/api/memory?_=" + Date.now()).then(d => {
        ctxMinOn = Number(d.ctx_minutes) || 10;
        renderCtxMinSeg();
    }).catch(() => {});
})();

/* =============== AI 日程 页面 =============== */
let schedOn=[];

function schedOpen(){ openModal("schedModal"); schedLoad(); }
function schedClose(){ closeModal("schedModal"); }
function schedEsc(s){ return String(s).replace(/&/g,"&amp;").replace(/</g,"&lt;").replace(/>/g,"&gt;"); }
async function schedLoad(){
  try{
    const d=await api("/api/schedule?_="+Date.now());
    schedOn=d.items||[];
    renderSchedList();
  }catch(e){ const l=document.getElementById("schedList"); if(l) l.innerHTML='<div class="empty">加载失败</div>'; }
}
function condLabel(c){
  c=c||{}; const w=c.when||"";
  switch(c.type){
    case "cron": return "cron: "+w;
    case "event": return "事件: "+w;
    case "proc": return "等进程结束: "+w;
    case "script": return "检测: "+w.slice(0, 30);
    case "boot": return "开机后 "+w+"s";
    case "startup": return "启动后 "+w+"s";
    case "interval": return "每 "+w;
    default: return "时间: "+w;
  }
}

/** 条件类型切换时，把输入框的占位和说明换成对应的写法。 */
const SCHED_HINTS = {
  time:     ["14:00", "每天这个时刻触发一次。"],
  interval: ["10m", "每隔这么久触发一次（30s / 10m / 2h）。"],
  cron:     ["0 14 * * *", "分 时 日 月 周，5 段。例：工作日 9 点 = 0 9 * * 1-5。"],
  event:    ["open_app:微信", "切到这个窗口时触发一次。"],
  proc:     ["ffmpeg", "这个进程跑完后触发（先等它出现，再等它消失）。"],
  script:   ["test -f /tmp/done", "定期执行这条命令，退出码 0 时触发。可写自己的检测逻辑。"],
  boot:     ["120", "系统开机后第 N 秒触发（Aaim 重启不影响）。"],
  startup:  ["60", "Aaim 自己重启后 N 秒触发。"],
};
function schedApplyHint(){
  const t = document.getElementById("schedType");
  const w = document.getElementById("schedWhen");
  const h = document.getElementById("schedWhenHint");
  if (!t) return;
  const spec = SCHED_HINTS[t.value] || SCHED_HINTS.time;
  if (w) w.placeholder = spec[0];
  if (h) h.textContent = spec[1];
}
function renderSchedList(){
  const l=document.getElementById("schedList"); if(!l) return;
  if(!schedOn.length){ l.innerHTML='<div class="empty">暂无日程</div>'; return; }
  l.innerHTML="";
  schedOn.slice().reverse().forEach(it=>{
    const row=document.createElement("div");
    row.style.cssText="border:1px solid rgba(128,128,128,.18);border-radius:6px;padding:6px;display:flex;flex-direction:column;gap:4px;";
    const done=it.status==="done";
    row.innerHTML=
      `<div style="display:flex;align-items:center;gap:6px;">
         <span style="font-weight:600;flex:1;">${schedEsc(it.title||"")}</span>
         <span style="font-size:11px;color:var(--text-2);">${done ? ic("check") + "已完成" : ic("clock") + " " + condLabel(it.condition)}</span>
       </div>
       <div style="color:var(--text-2);font-size:11px;">${schedEsc((it.task_prompt||"").slice(0,80))}</div>
       <div style="display:flex;gap:6px;align-items:center;">
         <button class="chip small sched-run" data-id="${it.id}">${ic("play")}执行</button>
         <button class="chip small sched-toggle" data-id="${it.id}">${done ? ic("rotate") + "重置" : ic("check") + "完成"}</button>
         <button class="chip small sched-del" data-id="${it.id}">${ic("x")}删除</button>
         <span style="flex:1;"></span>
         <span style="font-size:10px;color:var(--text-2);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:120px;">${schedEsc(it.result||"").slice(0,60)}</span>
       </div>`;
    row.querySelector(".sched-run").addEventListener("click",()=>schedRun(it.id));
    row.querySelector(".sched-toggle").addEventListener("click",()=>schedToggle(it.id));
    row.querySelector(".sched-del").addEventListener("click",()=>schedDel(it.id));
    l.appendChild(row);
  });
}
async function schedRun(id){
  try{ await api("/api/schedule/"+id+"/run",{method:"POST"}); toast("已触发执行"); schedLoad(); }catch(e){ toast("执行失败"); }
}
async function schedToggle(id){
  try{ await api("/api/schedule/"+id+"/toggle",{method:"POST"}); schedLoad(); }catch(e){ }
}
async function schedDel(id){
  try{ await api("/api/schedule/"+id,{method:"DELETE"}); schedLoad(); }catch(e){ }
}
function schedShowForm(show){
  const f=document.getElementById("schedForm"); if(f) f.classList.toggle("hidden",!show);
}
async function schedSave(){
  const title=document.getElementById("schedTitle").value.trim();
  const task=document.getElementById("schedTask").value.trim();
  const type=document.getElementById("schedType").value;
  const when=document.getElementById("schedWhen").value.trim();
  if(!task){ toast("请填写任务描述"); return; }
  try{
    await api("/api/schedule",{method:"POST",body:JSON.stringify({title,task_prompt:task,condition:{type,when}})});
    toast("已添加日程"); schedShowForm(false);
    ["schedTitle","schedTask","schedWhen"].forEach(id=>document.getElementById(id).value="");
    schedLoad();
  }catch(e){ toast("保存失败"); }
}
(function initSched(){
  const b=document.getElementById("schedBtn"); if(b) b.addEventListener("click",schedOpen);
  const ty=document.getElementById("schedType"); if(ty){ ty.addEventListener("change",schedApplyHint); schedApplyHint(); }
  const c=document.getElementById("schedClose"); if(c) c.addEventListener("click",schedClose);
  const m=document.getElementById("schedModal"); if(m) m.addEventListener("click",e=>{if(e.target===m)schedClose();});
  const r=document.getElementById("schedRefresh"); if(r) r.addEventListener("click",schedLoad);
  const ab=document.getElementById("schedAddBtn"); if(ab) ab.addEventListener("click",()=>{schedShowForm(true);document.getElementById("schedTitle").focus();});
  const cb=document.getElementById("schedCancel"); if(cb) cb.addEventListener("click",()=>schedShowForm(false));
  const sb=document.getElementById("schedSave"); if(sb) sb.addEventListener("click",schedSave);
})();

/* ================= 截图 / 界面上下文（复刻 key） ================= */
(function initShotCtx() {
    const shotBtn = document.getElementById("shotBtn");
    if (shotBtn) shotBtn.addEventListener("click", async () => {
        toast("正在截图…");
        try {
            const d = await api("/api/screenshot", { method: "POST" });
            if (d.ok) {
                const nm = baseName(d.path);
                attachedFiles.push({ name: nm, path: d.path });
                renderFileChips();
                addMessage("system", `已截图并作为附件：${nm}`);
                if (d.ocr) addMessage("system", "OCR 识别：\n" + d.ocr.slice(0, 1500));
                toast("截图已附加，随下条消息发送");
            } else toast("截图失败: " + (d.error || ""));
        } catch (e) { toast("截图失败"); }
    });

    const tineBtn = document.getElementById("ctxTineBtn");
    if (tineBtn) tineBtn.addEventListener("click", async () => {
        toast("读取界面上下文…");
        try {
            const d = await api("/api/ctx-tine", { method: "POST" });
            if (d.ok && d.preview) {
                addMessage("system", "已读取界面上下文（随下条消息自动前置给 AI）：\n" + d.preview + (d.len > 200 ? "…" : ""));
                toast("已读取，随下条消息发送");
            } else toast("未读取到界面内容");
        } catch (e) { toast("读取失败"); }
    });
})();

/* ================= 右键菜单拦截 ================= */
document.addEventListener("contextmenu", (e) => {
    const t = e.target;
    if (t && t.closest && t.closest("input, textarea, [contenteditable]")) return;
    e.preventDefault();
});

/* ================= 顶栏「更多」菜单 ================= */
(function initMoreMenu() {
    const btn = $("#moreBtn");
    const menu = $("#moreMenu");
    if (!btn || !menu) return;
    const close = () => { menu.classList.add("hidden"); btn.setAttribute("aria-expanded", "false"); };
    const open = () => { menu.classList.remove("hidden"); btn.setAttribute("aria-expanded", "true"); };
    btn.addEventListener("click", (e) => {
        e.stopPropagation();
        if (menu.classList.contains("hidden")) open(); else close();
    });
    menu.addEventListener("click", () => setTimeout(close, 0));
    document.addEventListener("click", (e) => {
        if (!menu.classList.contains("hidden") && !(e.target.closest && e.target.closest(".more-wrap"))) close();
    });
    document.addEventListener("keydown", (e) => { if (e.key === "Escape") close(); });
})();

/* ================= 历史记录「更多」菜单 ================= */
(function initHistMore() {
    const btn = $("#hMoreBtn");
    const menu = $("#hMoreMenu");
    if (!btn || !menu) return;
    const close = () => { menu.classList.add("hidden"); btn.setAttribute("aria-expanded", "false"); };
    const open = () => { menu.classList.remove("hidden"); btn.setAttribute("aria-expanded", "true"); };
    btn.addEventListener("click", (e) => {
        e.stopPropagation();
        if (menu.classList.contains("hidden")) open(); else close();
    });
    menu.addEventListener("click", () => setTimeout(close, 0));
    document.addEventListener("click", (e) => {
        if (!menu.classList.contains("hidden") && !(e.target.closest && e.target.closest(".h-more-wrap"))) close();
    });
    document.addEventListener("keydown", (e) => { if (e.key === "Escape") close(); });
})();

/* ============ 右键「粘贴」后端的剪贴板读取（WebKit 下 navigator.clipboard 常被拒） ============ */
window.__chinaiPaste = async function (el) {
    el = el || document.activeElement;
    if (!el || typeof el.setRangeText !== "function") el = document.getElementById("input");
    if (!el || typeof el.setRangeText !== "function") return false;
    let text = "";
    try {
        const r = await fetch("/api/clipboard/text", { method: "POST", headers: { "Content-Type": "application/json" } });
        const d = await r.json();
        if (d && d.ok && d.text) text = d.text;
    } catch (e) { /* 落入浏览器剪贴板 */ }
    if (!text) {
        try { text = await navigator.clipboard.readText(); } catch (e) { }
    }
    if (!text) { toast("剪贴板为空或无法读取"); return false; }
    const start = (el.selectionStart != null) ? el.selectionStart : (el.value || "").length;
    const end = (el.selectionEnd != null) ? el.selectionEnd : start;
    el.setRangeText(text, start, end, "end");
    if (el.focus) { try { el.focus(); } catch (e) { } }
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
    return true;
};

/* ================= 语音输入（本地 whisper · 点击开始/停止 · 懒加载不影响启动） ================= */
(function initVoice() {
    const btn = $("#micBtn");
    if (!btn) return;
    // 优先用浏览器自带的语音识别（Web Speech API），不再跑本地 whisper 模型。
    // 不支持时（旧 WebView）退回原来的后端 /api/asr 流程。
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    let recording = false, busy = false, rec = null, gotText = false;

    let recTimer = 0, recStart = 0;
    const strip = (() => {
        const bar = document.getElementById("inputBar");
        if (!bar) return null;
        let el = document.getElementById("asrStrip");
        if (!el) {
            el = document.createElement("div");
            el.id = "asrStrip";
            el.className = "asr-strip hidden";
            el.innerHTML = '<span class="asr-dot"></span><span class="asr-text"></span>' +
                '<button type="button" class="asr-stop">停止</button>';
            const card = bar.querySelector(".input-card");
            if (card) bar.insertBefore(el, card); else bar.appendChild(el);
            el.querySelector(".asr-stop").addEventListener("click", () => {
                try { btn.click(); } catch (e) { }
            });
        }
        return el;
    })();

    const stopTimer = () => { if (recTimer) { clearInterval(recTimer); recTimer = 0; } };
    const showRec = () => {
        if (!strip) return;
        recStart = Date.now();
        strip.classList.remove("hidden");
        const tick = () => {
            const sec = Math.floor((Date.now() - recStart) / 1000);
            const mm = Math.floor(sec / 60), ss = String(sec % 60).padStart(2, "0");
            const t = strip.querySelector(".asr-text");
            const interim = strip.dataset.interim || "";
            if (t) t.textContent = "正在聆听 " + mm + ":" + ss + " · " + (interim || "说话即出字");
        };
        tick();
        stopTimer();
        recTimer = setInterval(tick, 500);
    };
    const hideRec = () => {
        stopTimer();
        if (strip) { strip.classList.add("hidden"); delete strip.dataset.interim; }
    };
    const setState = (s) => {
        btn.classList.toggle("recording", s === "rec");
        btn.classList.toggle("busy", s === "busy");
        btn.title = s === "rec" ? "正在聆听…点击停止"
            : s === "busy" ? "识别中…"
            : (IS_ANDROID && SR ? "语音输入（浏览器识别，点击开始/停止）" : "语音输入（系统录音，点击开始/停止）");
        if (s === "rec") showRec(); else hideRec();
    };
    setState("idle");

    const insertText = (t) => {
        if (!t) return;
        const start = (input.selectionStart != null) ? input.selectionStart : input.value.length;
        const end = (input.selectionEnd != null) ? input.selectionEnd : start;
        input.setRangeText(t, start, end, "end");
        input.dispatchEvent(new Event("input", { bubbles: true }));
        try { autosize(); } catch (e) { }
        input.focus();
        gotText = true;
    };

    function startBrowser() {
        rec = new SR();
        rec.lang = (navigator.language || "zh-CN").toLowerCase().startsWith("zh")
            ? navigator.language : "zh-CN";
        rec.continuous = true;
        rec.interimResults = true;
        rec.onresult = (e) => {
            let interim = "";
            for (let i = e.resultIndex; i < e.results.length; i++) {
                const r = e.results[i];
                if (r.isFinal) insertText(r[0].transcript);
                else interim += r[0].transcript;
            }
            if (strip) strip.dataset.interim = interim.slice(-24);
        };
        rec.onerror = (e) => {
            const err = e && e.error;
            if (err === "not-allowed" || err === "service-not-allowed") {
                toast("浏览器未授权麦克风，请在地址栏允许后重试");
            } else if (err && err !== "aborted" && err !== "no-speech") {
                toast("语音识别失败：" + err);
            }
            recording = false; busy = false; setState("idle");
        };
        rec.onend = () => {
            if (recording) {
                // Chromium 静音或 ~60 秒后会自己结束；用户还没点停就接着听。
                try { rec.start(); return; } catch (e) { }
            }
            busy = false;
            setState("idle");
            if (gotText) { gotText = false; toast("已插入语音文本"); }
        };
        rec.start();
        recording = true;
        gotText = false;
        setState("rec");
        toast("正在聆听…再点一次结束");
    }

    async function startBackend(quiet) {
        const d = await api("/api/asr/start", { method: "POST" });
        if (!d || !d.ok) {
            if (!quiet) toast("无法开始录音: " + ((d && d.error) || "未知错误"));
            return false;
        }
        recording = true; setState("rec"); toast("正在录音…再点一次结束");
        return true;
    }
    async function stopBackend() {
        busy = true; setState("busy");
        try {
            const d = await api("/api/asr/stop", { method: "POST" });
            if (d && d.ok && d.text && d.text.trim()) {
                insertText(d.text.trim());
                toast("已插入语音文本");
            } else {
                toast((d && d.error) ? ("识别失败: " + d.error) : "未识别到语音");
            }
        } catch (e) { toast("识别失败"); }
        busy = false; setState("idle");
    }

    const AM = ANDROID_MIC;

    async function ensureAndroidMic() {
        try {
            if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
                const s = await navigator.mediaDevices.getUserMedia({ audio: true });
                s.getTracks().forEach(t => { try { t.stop(); } catch (e) { } });
            }
            return true;
        } catch (e) {
            toast("麦克风权限被拒绝，请在系统设置里允许后重试");
            return false;
        }
    }

    async function stopAndroidVoice() {
        busy = true; setState("busy");
        let path = "";
        try { path = AM.stop(); } catch (e) { path = ""; }
        if (!path) {
            toast("没有录到声音");
            busy = false; setState("idle");
            return;
        }
        try {
            const r = await fetch("/api/asr/native", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ path }),
            });
            const d = await r.json().catch(() => ({}));
            if (d && d.ok && d.text && String(d.text).trim()) {
                insertText(String(d.text).trim());
                toast("已插入语音文本");
            } else {
                toast((d && d.error) ? ("识别失败：" + d.error) : "没有识别到语音");
            }
        } catch (e) {
            toast("识别失败");
        }
        busy = false; setState("idle");
    }

    btn.addEventListener("click", async () => {
        if (busy) return;
        // Android：WebView 没有 Web Speech API，后端也没有 arecord。
        // 用原生 AudioRecord 录 WAV，再交给 /api/asr/native 走 DeepSeek。
        if (AM) {
            if (!recording) {
                const ok = await ensureAndroidMic();
                if (!ok) return;
                await new Promise(r => setTimeout(r, 120));
                let err = "";
                try { err = AM.start(); } catch (e) { err = "无法启动录音"; }
                if (err) { toast("无法开始录音：" + err); return; }
                recording = true;
                setState("rec");
                toast("正在录音…再点一次结束");
            } else {
                recording = false;
                await stopAndroidVoice();
            }
            return;
        }
        // 桌面端优先用系统录音 + 后端识别：浏览器 Web Speech API 在
        // Chromium/WebKit 上经常因为没有 Google 语音服务或麦克风权限直接报
        // not-allowed，但本机 arecord/ffmpeg 明明可用。
        if (!IS_ANDROID) {
            if (!recording) {
                try {
                    const ok = await startBackend(true);
                    if (!ok && SR) startBrowser();
                    else if (!ok) toast("无法开始录音，请检查系统麦克风");
                } catch (e) { toast("无法开始录音"); }
            } else {
                recording = false;
                await stopBackend();
            }
            return;
        }
        if (SR) {
            if (!recording) {
                try { startBrowser(); } catch (e) { toast("无法启动浏览器语音识别"); }
            } else {
                recording = false; busy = true; setState("busy");
                try { rec.stop(); } catch (e) { busy = false; setState("idle"); }
            }
            return;
        }
        // Android WebView 不支持 Web Speech API：退回后端本地识别
        if (!recording) {
            try { recording = !!(await startBackend()); } catch (e) { toast("无法开始录音"); }
        } else {
            recording = false;
            await stopBackend();
        }
    });
})();


/* ================= 语音通话（自动断句 · DeepSeek ASR / TTS） ================= */
(function initVoiceCall() {
    const btn = $("#callBtn");
    if (!btn) return;
    let recording = false, busy = false, source = "", browserRec = null, browserFinal = "", audio = null;
    let liveBubble = null, liveText = "";
    let muted = false, callActive = false, suppressSubmit = false;
    let ttsCtx = null, ttsSource = null, ttsGain = null;
    let endpointTimer = 0, endpointBusy = false, endpointAutoStop = false;
    let endpointHeard = false, endpointLastText = "", endpointLastKey = "", endpointLastChange = 0, endpointEmpty = 0;
    let endpointErrors = 0, endpointWarned = false, endpointDisabled = false;
    let listenStarting = false, audioResolve = null, speechResolve = null;
    let turnId = 0, bargeOwnerTurn = 0;
    let bargeCtx = null, bargeStream = null, bargeRec = null, bargeAnalyser = null, bargeBuf = null;
    let bargeTimer = 0, bargeActive = false, bargeSpeech = false, bargeConfirmed = false;
    let bargeChunks = [], bargeStart = 0, bargeLastVoice = 0, bargeVoiceFrames = 0;
    let bargeNoise = 0, bargeCal = 0, bargeConfirmedAt = 0, bargeDucking = false;
    let bargeDuckVolume = 1, bargeWanted = false, ttsSpeaking = false;
    let androidVadTimer = 0, androidSpeech = false, androidNoise = 0, androidCal = 0;
    let androidStart = 0, androidLastVoice = 0;

    // 设计参考常见的语音 Agent 状态机：
    //   listening → (检测到说话) → endpointing → thinking → speaking → listening
    // 断句不用浏览器麦克风，也不依赖本地 VAD：每 0.65s 把最后 3 秒丢给 ASR，
    // 文本稳定 1.6s 就认为说完了。这样噪声大、麦克风权限被拒也能用。
    const ENDPOINT_POLL_MS = 350;
    const ENDPOINT_SILENCE_MS = 350;

    function setState(s) {
        btn.classList.toggle("recording", s === "rec");
        btn.classList.toggle("busy", s === "busy");
        btn.title = s === "rec" ? "通话中：说话，停顿后自动发送；点电话挂断"
            : s === "busy" ? "正在识别 / 回答 / 朗读…"
            : "语音通话（自动识别停顿并发送）";
    }
    setState("idle");

    function showCallControls(on) {
        if (callMuteBtn) callMuteBtn.classList.toggle("hidden", !on);
        if (callStopBtn) callStopBtn.classList.toggle("hidden", !on);
        if (on) updateMuteButton();
    }

    function updateMuteButton() {
        if (!callMuteBtn) return;
        callMuteBtn.title = muted ? "取消静音" : "静音";
        const u = callMuteBtn.querySelector("use");
        if (u) u.setAttribute("href", muted ? "#i-mic-off" : "#i-mic");
        callMuteBtn.classList.toggle("on", muted);
    }

    function stopEndpointing() {
        if (endpointTimer) { clearTimeout(endpointTimer); endpointTimer = 0; }
        endpointBusy = false;
    }

    function resetEndpoint() {
        endpointHeard = false;
        endpointLastText = "";
        endpointLastKey = "";
        endpointLastChange = 0;
        endpointEmpty = 0;
        endpointErrors = 0;
    }

    function finishCall() {
        callActive = false;
        stopAndroidVad();
        if (source === "android" && recording) {
            try { ANDROID_MIC.cancel(); } catch (e) { }
            recording = false;
        }
        stopBargeMonitor(false);
        bargeOwnerTurn = 0;
        stopEndpointing();
        resetEndpoint();
        showCallControls(false);
        setState("idle");
    }

    function ensureTtsCtx() {
        try {
            const AC = window.AudioContext || window.webkitAudioContext;
            if (!AC) return null;
            if (!ttsCtx) ttsCtx = new AC();
            if (ttsCtx.state === "suspended") ttsCtx.resume().catch(() => { });
            return ttsCtx;
        } catch (e) { return null; }
    }

    function cancelAudio() {
        if (ttsSource) { try { ttsSource.stop(); } catch (e) { } ttsSource = null; }
        ttsGain = null;
        if (audio) { try { audio.pause(); audio.currentTime = 0; } catch (e) { } }
        if (audioResolve) { const r = audioResolve; audioResolve = null; r(); }
        try { speechSynthesis.cancel(); } catch (e) { }
        if (speechResolve) { const r = speechResolve; speechResolve = null; r(); }
    }

    function showLive(text) {
        const t = String(text || "").trim();
        if (!t) return;
        if (!liveBubble) {
            liveBubble = addMessage("user", t);
            liveBubble.classList.add("voice-live");
        } else {
            liveBubble.dataset.raw = t;
            const body = liveBubble.querySelector(".body");
            if (body) body.innerHTML = renderMarkdown(t);
            try { scrollBottom(); } catch (e) { }
        }
        liveText = t;
    }

    function clearLive() {
        if (liveBubble) { try { liveBubble.remove(); } catch (e) { } }
        liveBubble = null;
        liveText = "";
    }

    function buildSpeakParts(msg) {
        const segs = (msg && Array.isArray(msg.segs)) ? msg.segs : [];
        const answer = segs.filter(s => s.type === "text")
            .map(s => s.content).join("\n").trim()
            || (msg && msg.content ? String(msg.content) : "");
        // 两种模式都只读最终答案：不读思考/独白，也不读 tool 命令和输出。
        return answer ? [answer] : [];
    }

    function cleanForSpeech(text) {
        return String(text || "")
            .replace(/```[\s\S]*?```/g, "")
            .replace(/##\s*来源[\s\S]*$/m, "")
            .replace(/!\[[^\]]*\]\([^)]*\)/g, "")
            .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
            .replace(/^#{1,6}\s*/gm, "")
            .replace(/[*_`>#]/g, "")
            .replace(/https?:\/\/\S+/g, "")
            .replace(/\n{2,}/g, "\n")
            .split("\n")
            .filter(line => {
                const t = line.trim();
                if (!t) return false;
                // 工具/命令/状态行不读。语音里只保留人话。
                if (/^(?:操作过程|执行过程|工具调用|调用工具)\b/.test(t)) return false;
                if (/^(?:我)?(?:会|将|已|正在)?(?:执行|运行|调用|使用).{0,24}(?:命令|工具|脚本|接口)/.test(t)) return false;
                if (/^(?:命令|执行|运行|调用|结果|输出|耗时|步骤)\s*[:：]/.test(t)) return false;
                if (/^\d+\s*步\s*·/.test(t)) return false;
                if (/^用时\s|^上下文\s|^本次对话/.test(t)) return false;
                if (/^(?:\$|>)\s+/.test(t)) return false;
                if (/^(?:sh|bash|zsh|fish|python3?|node|npm|pnpm|yarn|git|curl|wget|cd|ls|cat|sed|awk|grep|rg|find|sudo|apt|dpkg|systemctl|docker|kubectl|ffmpeg)\b/.test(t)) return false;
                if (/^\s*[\[{].*[\]}]\s*$/.test(t)) return false;
                if (/^\/[^\s]+$/.test(t)) return false;
                return true;
            })
            .join("\n")
            .trim()
            .slice(0, 8000);
    }

    function fallbackSpeak(text) {
        return new Promise(resolve => {
            try {
                const u = new SpeechSynthesisUtterance(text);
                u.lang = "zh-CN";
                const done = () => {
                    if (speechResolve === done) speechResolve = null;
                    resolve();
                };
                speechResolve = done;
                u.onend = done;
                u.onerror = done;
                speechSynthesis.cancel();
                speechSynthesis.speak(u);
            } catch (e) { resolve(); }
        });
    }

    async function nativeSpeakFallback(text) {
        if (!IS_ANDROID) return false;
        try {
            const r = await fetch("/api/tts", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ text, native: true, voice: config.tts_voice || "stella" }),
            });
            const d = await r.json().catch(() => ({}));
            if (!d || !d.ok) return false;
            const ms = Math.min(46_000, Math.max(1_900, text.length * 170 + 500));
            await new Promise(res => setTimeout(res, ms));
            return true;
        } catch (e) {
            return false;
        }
    }

    async function speak(text) {
        const clean = cleanForSpeech(text);
        if (!clean) { try { console.warn("[tts] empty text"); } catch (e) { } return; }
        ttsSpeaking = true;
        if (chatModeOn() && callActive && !muted) startBargeMonitor();
        try {
            const r = await fetch("/api/tts", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ text: clean, voice: config.tts_voice || "stella" }),
            });
            const ct = (r.headers.get("content-type") || "").toLowerCase();
            if (ct.includes("audio")) {
                const blob = await r.blob();
                // 优先用 Web Audio：<audio> 在 WebKit/Chromium 里有时会被
                // 自动播放策略静默拦截，表现就是“有 TTS 请求但完全没声音”。
                const ctx = ensureTtsCtx();
                if (ctx) {
                    try {
                        const arr = await blob.arrayBuffer();
                        const buf = await ctx.decodeAudioData(arr);
                        const src = ctx.createBufferSource();
                        src.buffer = buf;
                        const gain = ctx.createGain();
                        gain.gain.value = muted ? 0 : 1;
                        src.connect(gain);
                        gain.connect(ctx.destination);
                        ttsGain = gain;
                        await new Promise(resolve => {
                            const done = () => {
                                if (ttsSource === src) ttsSource = null;
                                if (audioResolve === done) audioResolve = null;
                                resolve();
                            };
                            audioResolve = done;
                            ttsSource = src;
                            src.onended = done;
                            try { src.start(); } catch (e) { done(); }
                        });
                        return;
                    } catch (e) {
                        try { console.warn("[tts] WebAudio failed, fallback <audio>", e); } catch (_) { }
                    }
                }
                if (audio) { try { audio.pause(); } catch (e) { } }
                audio = new Audio(URL.createObjectURL(blob));
                audio.muted = muted;
                audio.volume = 1;
                await new Promise(resolve => {
                    const done = () => {
                        if (audioResolve === done) audioResolve = null;
                        resolve();
                    };
                    audioResolve = done;
                    audio.onended = done;
                    audio.onerror = done;
                    audio.play().catch(async () => {
                        await nativeSpeakFallback(clean);
                        done();
                    });
                });
                return;
            }
            const d = await r.json().catch(() => ({}));
            if (!d.ok) { await fallbackSpeak(clean); return; }
            if (d.system === true && !IS_ANDROID) {
                await fallbackSpeak(clean);
                return;
            }
            // Android 的 /api/tts 交给系统朗读，没有结束事件。按字数等，
            // 避免刚朗读就开麦把 TTS 自己的声音录进去。
            const ms = Math.min(46_000, Math.max(1_900, clean.length * 170 + 500));
            await new Promise(res => setTimeout(res, ms));
        } catch (e) {
            if (await nativeSpeakFallback(clean)) return;
            await fallbackSpeak(clean);
        } finally {
            ttsSpeaking = false;
            stopBargeMonitor(false);
        }
    }

    window.AaimSpeak = speak;

    async function ensureMicPermission(backendError) {
        try {
            if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
                const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
                stream.getTracks().forEach(t => { try { t.stop(); } catch (e) { } });
            }
            return true;
        } catch (e) {
            const why = (e && (e.name || e.message)) ? (e.name || e.message) : "未授权";
            const sys = backendError ? ("；系统录音：" + backendError) : "";
            toast("麦克风权限被拒绝（" + why + "）" + sys + "。请在系统/浏览器设置里允许后重试");
            return false;
        }
    }

    // ---- 插话（barge-in）----
    // 助手回答时同时开一个带回声消除的麦克风监听。检测到用户说话后先压低
    // TTS 音量做二次确认，避免把扬声器里的助手声音当成用户；确认后立刻
    // 停朗读/停当前回合，继续录用户这句话，静音 0.7s 后上传识别并发送。
    function bargeRms() {
        if (!bargeAnalyser || !bargeBuf) return 0;
        bargeAnalyser.getFloatTimeDomainData(bargeBuf);
        let s = 0;
        for (let i = 0; i < bargeBuf.length; i++) { const v = bargeBuf[i]; s += v * v; }
        return Math.sqrt(s / bargeBuf.length);
    }

    function stopBargeMonitor(grab) {
        bargeWanted = false;
        if (bargeTimer) { clearTimeout(bargeTimer); bargeTimer = 0; }
        bargeActive = false;
        const rec = bargeRec;
        const chunks = bargeChunks.slice();
        const mime = (rec && rec.mimeType) || "audio/webm";
        bargeChunks = [];
        const cleanup = () => {
            bargeRec = null; bargeAnalyser = null; bargeBuf = null;
            if (bargeStream) {
                try { bargeStream.getTracks().forEach(t => t.stop()); } catch (e) { }
            }
            bargeStream = null;
            if (bargeCtx) { try { bargeCtx.close(); } catch (e) { } }
            bargeCtx = null;
            bargeSpeech = false;
            bargeConfirmed = false;
            bargeDucking = false;
            bargeVoiceFrames = 0;
        };
        if (!grab) {
            try { if (rec && rec.state !== "inactive") rec.stop(); } catch (e) { }
            cleanup();
            return Promise.resolve(null);
        }
        return new Promise(resolve => {
            let done = false;
            const finish = () => {
                if (done) return;
                done = true;
                cleanup();
                // 必须保留所有分片：WebM 头只存在于第一片，丢掉后 ffmpeg 解不开。
                const use = chunks.map(c => c.data);
                resolve(use.length ? new Blob(use, { type: mime }) : null);
            };
            if (rec && rec.state !== "inactive") {
                rec.onstop = finish;
                try { rec.stop(); } catch (e) { finish(); }
                setTimeout(finish, 900);
            } else {
                finish();
            }
        });
    }

    async function startBargeMonitor() {
        // 只有 chat 模式的朗读阶段允许插话；生成阶段和 Agent 模式都不监听。
        if (!ttsSpeaking || !chatModeOn() || !callActive || muted || bargeActive) return false;
        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder) return false;
        bargeWanted = true;
        try {
            const stream = await navigator.mediaDevices.getUserMedia({
                audio: {
                    echoCancellation: true,
                    noiseSuppression: true,
                    autoGainControl: true,
                    channelCount: 1,
                },
            });
            if (!bargeWanted || !callActive || muted) {
                stream.getTracks().forEach(t => { try { t.stop(); } catch (e) { } });
                return false;
            }
            bargeStream = stream;
            const AC = window.AudioContext || window.webkitAudioContext;
            bargeCtx = new AC();
            try { await bargeCtx.resume(); } catch (e) { }
            const src = bargeCtx.createMediaStreamSource(stream);
            bargeAnalyser = bargeCtx.createAnalyser();
            bargeAnalyser.fftSize = 1024;
            bargeAnalyser.smoothingTimeConstant = 0.15;
            src.connect(bargeAnalyser);
            bargeBuf = new Float32Array(bargeAnalyser.fftSize);

            const types = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/webm"];
            const mime = types.find(t => {
                try { return MediaRecorder.isTypeSupported(t); } catch (e) { return false; }
            }) || "";
            bargeChunks = [];
            bargeRec = new MediaRecorder(stream, mime ? { mimeType: mime } : undefined);
            bargeRec.ondataavailable = e => {
                if (e.data && e.data.size) bargeChunks.push({ t: Date.now(), data: e.data });
            };
            bargeRec.start(200);

            bargeActive = true;
            bargeSpeech = false;
            bargeConfirmed = false;
            bargeDucking = false;
            bargeConfirmedAt = 0;
            bargeStart = Date.now();
            bargeLastVoice = 0;
            bargeVoiceFrames = 0;
            bargeNoise = 0;
            bargeCal = 0;
            bargeVadLoop();
            return true;
        } catch (e) {
            bargeWanted = false;
            return false;
        }
    }

    function bargeVadLoop() {
        if (!bargeActive) return;
        if (!ttsSpeaking || !chatModeOn()) { stopBargeMonitor(false); return; }
        const now = Date.now();
        const rms = bargeRms();
        if (now - bargeStart < 350) {
            bargeNoise += rms;
            bargeCal++;
        } else {
            const noise = Math.max(0.003, bargeCal ? bargeNoise / bargeCal : 0.006);
            // 朗读时扬声器里的 TTS 会被麦克风收到。这里把触发值大幅提高，
            // 只有用户明显提高音量说话才会确认插话；正常音量不会自我打断。
            // 打断阈值：从 1.8 倍降到 1.2 倍，比默认稍高但仍容易触发。
            const baseThr = ttsSpeaking
                ? Math.max(0.040, noise * 4.0)
                : Math.max(0.010, noise * 2.4);
            const thr = baseThr * 1.2;
            const needFrames = ttsSpeaking ? 4 : 3;
            if (!bargeSpeech) {
                if (rms > thr) {
                    bargeVoiceFrames++;
                    if (bargeVoiceFrames >= needFrames) {
                        bargeSpeech = true;
                        bargeLastVoice = now;
                        if (ttsSpeaking && audio && !audio.muted) duckForBarge(thr);
                        else confirmBarge(thr);
                    }
                } else {
                    bargeVoiceFrames = 0;
                }
            } else if (bargeConfirmed) {
                if (rms > thr * 0.85) bargeLastVoice = now;
                if (now - bargeLastVoice >= 700 || now - bargeStart > 25_000) {
                    bargeActive = false;
                    finishBarge();
                    return;
                }
            }
        }
        bargeTimer = setTimeout(bargeVadLoop, 65);
    }

    function duckForBarge(thr) {
        if (bargeDucking || !bargeActive) return;
        bargeDucking = true;
        bargeDuckVolume = ttsGain ? ttsGain.gain.value : (audio ? audio.volume : 1);
        if (ttsGain) ttsGain.gain.value = Math.min(0.12, bargeDuckVolume);
        if (audio) audio.volume = Math.min(0.12, bargeDuckVolume);
        let n = 0, high = 0;
        const measure = () => {
            if (!bargeActive) return;
            const r = bargeRms();
            n++;
            if (r > Math.max(0.0144, thr * 0.70)) high++;
            if (n >= 5) {
                if (high >= 2) {
                    confirmBarge(thr);
                } else {
                    if (ttsGain) ttsGain.gain.value = bargeDuckVolume;
                    if (audio) audio.volume = bargeDuckVolume;
                    bargeDucking = false;
                    bargeSpeech = false;
                    bargeVoiceFrames = 0;
                    if (!ttsSpeaking) {
                        stopBargeMonitor(false);
                        if (callActive) beginListening();
                    }
                }
            } else {
                setTimeout(measure, 60);
            }
        };
        setTimeout(measure, 180);
    }

    function confirmBarge(thr) {
        if (bargeConfirmed) return;
        bargeConfirmed = true;
        bargeConfirmedAt = Date.now();
        bargeLastVoice = Date.now();
        bargeOwnerTurn = turnId;
        bargeTakeover = true;
        if (ttsGain) ttsGain.gain.value = bargeDuckVolume;
        if (audio) audio.volume = bargeDuckVolume;
        cancelAudio();
        stopBargeMonitor(false);   // 丢掉插话检测用的浏览器录音
        try { if (typeof window.AaimStop === "function") window.AaimStop(); } catch (e) { }
        clearLive();
        setState("idle");
        toast("已打断，请继续说");
        // 用后端录音重新开始一轮：不依赖插话录音上传，识别结果一定会走正常发送流程。
        setTimeout(() => {
            if (callActive && !muted && !recording) beginListening();
        }, 350);
    }

    async function finishBarge() {
        const blob = await stopBargeMonitor(true);
        if (!callActive) return;
        if (!blob || blob.size < 300) {
            toast("没听清，请再说一次");
            bargeOwnerTurn = 0;
            if (callActive) beginListening();
            return;
        }
        setState("busy");
        const fd = new FormData();
        fd.append("file", blob, "barge.webm");
        let text = "";
        try {
            const r = await fetch("/api/asr/transcribe", { method: "POST", body: fd });
            const d = await r.json().catch(() => ({}));
            if (d && d.ok && d.text) text = String(d.text).trim();
            else if (d && d.error) toast("插话识别失败：" + d.error);
        } catch (e) {
            toast("插话识别失败");
        }
        if (!callActive) return;
        if (text) {
            // 插话时上一轮正在 abort；等 activeRuns 清掉再发，否则会被当成排队消息。
            const key = runKeyOf(convId);
            for (let i = 0; i < 40 && activeRuns.has(key); i++) {
                await new Promise(r => setTimeout(r, 100));
            }
            clearLive();
            await submit(text);
        } else {
            bargeOwnerTurn = 0;
            beginListening();
        }
    }

    async function submit(text) {
        const t = String(text || "").trim();
        if (!t) return;
        const myTurn = ++turnId;
        input.value = t;
        try { autosize(); } catch (e) { }
        // 生成阶段不监听插话；只有 chat 模式朗读时才开启。
        try {
            await send({ voice: true });
            const last = [...messages].reverse().find(m => m.role === "assistant" && m.content);
            if (last) {
                for (const part of buildSpeakParts(last)) {
                    if (!callActive) break;
                    await speak(part);
                }
            }
        } finally {
            if (!callActive) { await stopBargeMonitor(false); return; }
            // 这一轮已经被插话接管：新的 submit 会负责后续。
            if (myTurn === bargeOwnerTurn) return;
            // 正在插话/等用户说完：交给 barge 流程。
            if (bargeSpeech) return;
            await stopBargeMonitor(false);
            if (muted) {
                setState("idle");
            } else {
                // 等扬声器尾音散掉，避免原生麦克风刚开就录到 TTS。
                if (ANDROID_MIC) await new Promise(r => setTimeout(r, 250));
                const ok = await beginListening();
                if (!ok) finishCall();
            }
        }
    }

    async function startBrowser() {
        const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
        if (!SR) return false;
        source = "browser";
        browserFinal = "";
        const rec = new SR();
        browserRec = rec;
        rec.lang = (navigator.language || "zh-CN").toLowerCase().startsWith("zh")
            ? navigator.language : "zh-CN";
        // continuous=false：浏览器自己会在停顿后结束，正好就是自动发送。
        rec.continuous = false;
        rec.interimResults = true;
        rec.onresult = (e) => {
            let out = "";
            for (let i = e.resultIndex; i < e.results.length; i++) {
                const r = e.results[i];
                if (r.isFinal) out += r[0].transcript;
            }
            if (out) browserFinal += out;
            let interim = "";
            for (let i = e.resultIndex; i < e.results.length; i++) {
                if (!e.results[i].isFinal) interim += e.results[i][0].transcript;
            }
            showLive(browserFinal + interim);
        };
        rec.onerror = (e) => {
            if (e && e.error && e.error !== "aborted" && e.error !== "no-speech") {
                toast("语音识别失败：" + e.error);
            }
            recording = false;
            busy = false;
            setState("idle");
        };
        rec.onend = async () => {
            if (source !== "browser") return;
            browserRec = null;
            const text = browserFinal.trim();
            browserFinal = "";
            recording = false;
            clearLive();
            if (muted || suppressSubmit) {
                suppressSubmit = false;
                setState("idle");
                return;
            }
            if (!text) {
                setState("idle");
                toast("没有听到声音，继续说话或点电话挂断");
                return;
            }
            busy = true;
            setState("busy");
            try { await submit(text); } finally { busy = false; setState("idle"); }
        };
        rec.start();
        return true;
    }

    function stopAndroidVad() {
        if (androidVadTimer) { clearTimeout(androidVadTimer); androidVadTimer = 0; }
    }

    function startAndroidListening() {
        if (!ANDROID_MIC || !callActive) return false;
        if (recording) return true;
        let err = "";
        try { err = ANDROID_MIC.start(); } catch (e) { err = "无法启动录音"; }
        if (err) { toast("无法开始录音：" + err); return false; }
        source = "android";
        recording = true;
        setState("rec");
        startAndroidVad();
        toast("我在听，说完停顿会自动发送");
        return true;
    }

    function startAndroidVad() {
        stopAndroidVad();
        androidSpeech = false;
        androidNoise = 0;
        androidCal = 0;
        androidStart = Date.now();
        androidLastVoice = 0;
        const tick = () => {
            if (!recording || source !== "android" || !callActive || muted) return;
            let lv = 0;
            try { lv = Number(ANDROID_MIC.level()) || 0; } catch (e) { lv = 0; }
            const now = Date.now();
            if (now - androidStart < 350) {
                androidNoise += lv;
                androidCal++;
            } else {
                const noise = Math.max(0.003, androidCal ? androidNoise / androidCal : 0.006);
                const thr = Math.max(0.012, noise * 2.4);
                if (!androidSpeech) {
                    if (lv > thr) {
                        androidSpeech = true;
                        androidLastVoice = now;
                        toast("听到你了…");
                    }
                } else {
                    if (lv > thr * 0.85) androidLastVoice = now;
                    if (now - androidLastVoice >= 350 || now - androidStart > 30_000) {
                        stopAndroidAndSend();
                        return;
                    }
                }
            }
            androidVadTimer = setTimeout(tick, 100);
        };
        androidVadTimer = setTimeout(tick, 100);
    }

    async function stopAndroidAndSend() {
        if (!recording || source !== "android") return;
        stopAndroidVad();
        recording = false;
        setState("busy");
        let path = "";
        try { path = ANDROID_MIC.stop(); } catch (e) { path = ""; }
        if (!path) {
            toast("没有录到声音");
            const ok = await beginListening();
            if (!ok) finishCall();
            return;
        }
        try {
            const r = await fetch("/api/asr/native", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ path }),
            });
            const d = await r.json().catch(() => ({}));
            if (d && d.ok && d.text && String(d.text).trim()) {
                clearLive();
                await submit(String(d.text).trim());
            } else {
                toast("没听清：" + ((d && d.error) || "没有识别到语音"));
                const ok = await beginListening();
                if (!ok) finishCall();
            }
        } catch (e) {
            toast("语音识别失败");
            const ok = await beginListening();
            if (!ok) finishCall();
        }
    }

    async function beginListening() {
        if (!callActive) return false;
        if (recording) return true;
        if (listenStarting) return true;
        listenStarting = true;
        stopBargeMonitor(false);
        stopEndpointing();
        resetEndpoint();
        try {
            if (muted) {
                setState("idle");
                toast("已静音，点麦克风恢复");
                return true;
            }
            clearLive();
            // Android：用原生 AudioRecord + DeepSeek ASR，不依赖 WebView 的
            // Web Speech API，也不需要后端 arecord。
            if (ANDROID_MIC) {
                let allowed = false;
                try { allowed = !!ANDROID_MIC.hasPermission(); } catch (e) { }
                if (!allowed) allowed = await ensureMicPermission("");
                if (!allowed) return false;
                await new Promise(r => setTimeout(r, 120));
                return startAndroidListening();
            }
            let backendError = "";
            if (!IS_ANDROID) {
                try {
                    let d = await api("/api/asr/start", { method: "POST" });
                    // 上一次异常退出可能留下录音进程；清掉再试一次。
                    if (d && !d.ok && /已经在录音/.test(String(d.error || ""))) {
                        try { await api("/api/asr/cancel", { method: "POST" }); } catch (e) { }
                        d = await api("/api/asr/start", { method: "POST" });
                    }
                    if (d && d.ok) {
                        source = "server";
                        recording = true;
                        setState("rec");
                        startEndpointing();
                        toast("我在听，说完停顿会自动发送");
                        return true;
                    }
                    backendError = (d && d.error) ? String(d.error) : "系统录音不可用";
                } catch (e) {
                    backendError = e && e.message ? String(e.message) : "系统录音请求失败";
                }
            }
            const allowed = await ensureMicPermission(backendError);
            if (!allowed) return false;
            const ok = await startBrowser();
            if (ok) {
                source = "browser";
                recording = true;
                setState("rec");
                toast("我在听，说完会自动发送");
            }
            return !!ok;
        } catch (e) {
            return false;
        } finally {
            listenStarting = false;
        }
    }

    async function autoStop() {
        if (!recording || endpointAutoStop) return;
        endpointAutoStop = true;
        stopEndpointing();
        toast("收到，正在识别…");
        try { await stop(); } finally { endpointAutoStop = false; }
    }

    function startEndpointing() {
        stopEndpointing();
        endpointWarned = false;
        endpointDisabled = false;
        const loop = async () => {
            if (!callActive || !recording || source !== "server" || muted) return;
            if (endpointBusy) return;
            endpointBusy = true;
            try {
                const d = await api("/api/asr/peek", { method: "POST" });
                if (!callActive || !recording || source !== "server" || muted) return;
                if (d && d.supported === false) {
                    endpointDisabled = true;
                    stopEndpointing();
                    if (!endpointWarned) {
                        endpointWarned = true;
                        toast("当前接口不支持自动断句，点电话按钮结束说话");
                    }
                    return;
                }
                const text = (d && d.text ? String(d.text) : "").trim();
                if (!text) {
                    endpointEmpty++;
                    const now = Date.now();
                    if (endpointHeard && endpointEmpty >= 1 &&
                        endpointLastChange && now - endpointLastChange >= ENDPOINT_SILENCE_MS) {
                        await autoStop();
                        return;
                    }
                } else {
                    const key = text.replace(/[\s，。！？、,.!?；;：:]/g, "");
                    endpointHeard = true;
                    endpointEmpty = 0;
                    if (key && key !== endpointLastKey) {
                        endpointLastKey = key;
                        endpointLastText = text;
                        endpointLastChange = Date.now();
                        // ASR 对最后 3 秒的试探有时会只剩一个尾字，别让气泡变短。
                        if (!liveText || text.length >= liveText.length) showLive(text);
                    } else if (endpointLastChange && Date.now() - endpointLastChange >= ENDPOINT_SILENCE_MS) {
                        await autoStop();
                        return;
                    }
                }
            } catch (e) {
                endpointErrors++;
                if (endpointErrors >= 4) {
                    endpointDisabled = true;
                    stopEndpointing();
                    if (!endpointWarned) {
                        endpointWarned = true;
                        toast("自动断句接口暂时不可用，点电话按钮结束说话");
                    }
                    return;
                }
            } finally {
                endpointBusy = false;
                if (!endpointDisabled && callActive && recording && source === "server" && !muted) {
                    endpointTimer = setTimeout(loop, ENDPOINT_POLL_MS);
                }
            }
        };
        endpointTimer = setTimeout(loop, 350);
    }

    async function start() {
        ensureTtsCtx();
        clearLive();
        cancelAudio();
        await stopBargeMonitor(false);
        turnId = 0;
        bargeOwnerTurn = 0;
        callActive = true;
        muted = false;
        suppressSubmit = false;
        updateMuteButton();
        showCallControls(true);
        busy = true;
        try {
            const ok = await beginListening();
            if (!ok) {
                finishCall();
                toast("无法开始通话，请检查麦克风");
            }
        } finally {
            busy = false;
        }
    }

    async function stop() {
        stopEndpointing();
        if (!recording) return;
        if (source === "android") { await stopAndroidAndSend(); return; }
        recording = false;
        if (source === "browser") {
            setState("busy");
            try { browserRec && browserRec.stop(); } catch (e) { setState("idle"); }
            return;
        }
        setState("busy");
        try {
            if (muted) {
                try { await api("/api/asr/mute", { method: "POST", body: JSON.stringify({ muted: false }) }); } catch (e) { }
                muted = false;
                updateMuteButton();
            }
            const d = await api("/api/asr/stop", { method: "POST" });
            if (d && d.ok && d.text) {
                clearLive();
                await submit(d.text);
            } else {
                const err = (d && d.error) ? String(d.error) : "没有识别到语音";
                // 只是没听清/声音太小：继续用系统录音，别切浏览器。
                if (/没有识别|没有录到|录音太短|没听到|没有声音|没有可用的录音设备/.test(err)) {
                    toast("没听清：" + err + "。请再说一次");
                    const again = await beginListening();
                    if (!again) finishCall();
                    return;
                }
                // 只有接口/录音工具真的不可用时才回退浏览器识别。
                if (/不可用|失败|HTTP|没有录音工具|启动录音失败|没有开始录音/.test(err)) {
                    toast("语音识别接口失败：" + err + "，已切到浏览器识别");
                    const ok = await startBrowser();
                    if (ok) {
                        source = "browser";
                        recording = true;
                        setState("rec");
                        return;
                    }
                } else {
                    toast("语音识别失败：" + err);
                }
                finishCall();
            }
        } catch (e) {
            toast("语音识别失败");
            finishCall();
        } finally {
            busy = false;
            if (!recording && callActive) setState("idle");
        }
    }

    async function interruptTurn() {
        cancelAudio();
        await stopBargeMonitor(false);
        bargeOwnerTurn = 0;
        stopEndpointing();
        suppressSubmit = true;
        if (recording) {
            recording = false;
            if (source === "android") {
                stopAndroidVad();
                try { ANDROID_MIC.cancel(); } catch (e) { }
            } else if (source === "browser") {
                try { browserRec && browserRec.stop(); } catch (e) { }
            } else if (source === "server") {
                try { await api("/api/asr/cancel", { method: "POST" }); } catch (e) { }
            }
        }
        try { if (typeof window.AaimStop === "function") await window.AaimStop(); } catch (e) { }
        clearLive();
        setTimeout(() => { suppressSubmit = false; }, 700);
        if (!callActive) { finishCall(); return; }
        setState("idle");
        toast("已打断，继续说");
        setTimeout(() => {
            if (callActive && !recording && !muted) beginListening();
        }, 320);
    }

    async function hangup() {
        if (!callActive) return;
        callActive = false;
        cancelAudio();
        await stopBargeMonitor(false);
        bargeOwnerTurn = 0;
        stopEndpointing();
        suppressSubmit = true;
        if (recording) {
            recording = false;
            if (source === "android") {
                stopAndroidVad();
                try { ANDROID_MIC.cancel(); } catch (e) { }
            } else if (source === "browser") {
                try { browserRec && browserRec.stop(); } catch (e) { }
            } else if (source === "server") {
                try { await api("/api/asr/cancel", { method: "POST" }); } catch (e) { }
            }
        }
        try { if (typeof window.AaimStop === "function") await window.AaimStop(); } catch (e) { }
        clearLive();
        finishCall();
        toast("通话已结束");
    }

    async function setMuted(on) {
        muted = !!on;
        updateMuteButton();
        if (muted) stopBargeMonitor(false);
        if (ttsGain) ttsGain.gain.value = muted ? 0 : 1;
        if (audio) audio.muted = muted;
        try {
            if (muted) speechSynthesis.pause(); else speechSynthesis.resume();
        } catch (e) { }
        if (source === "server" && recording) {
            try {
                const d = await api("/api/asr/mute", {
                    method: "POST", body: JSON.stringify({ muted })
                });
                if (d && d.ok === false && d.error) toast(d.error);
            } catch (e) { }
            if (muted) {
                stopEndpointing();
                setState("idle");
            } else if (callActive) {
                setState("rec");
                startEndpointing();
            }
            return;
        }
        if (source === "android" && recording) {
            if (muted) {
                stopAndroidVad();
                try { ANDROID_MIC.cancel(); } catch (e) { }
                recording = false;
                setState("idle");
            } else if (callActive) {
                startAndroidListening();
            }
            return;
        }
        if (source === "browser" && recording) {
            if (muted) {
                suppressSubmit = true;
                try { browserRec && browserRec.stop(); } catch (e) { }
                recording = false;
                setState("idle");
            } else if (callActive) {
                suppressSubmit = false;
                const ok = await startBrowser();
                if (ok) { recording = true; setState("rec"); }
            }
            return;
        }
        if (!muted && callActive && !recording && !busy) {
            await beginListening();
        }
    }

    btn.addEventListener("click", async () => {
        if (!callActive) {
            if (busy) return;
            await start();
        } else {
            await hangup();
        }
    });
    if (callMuteBtn) callMuteBtn.addEventListener("click", () => setMuted(!muted));
    if (callStopBtn) callStopBtn.addEventListener("click", async () => {
        if (recording) await autoStop();
        else await interruptTurn();
    });
})();


/* 每个页面实例一个 session；旧页面 close 的 beacon 不能误杀新进程。 */
var AAIM_UI_SESSION = (window.crypto && crypto.randomUUID)
    ? crypto.randomUUID()
    : String(Date.now()) + "-" + Math.floor(Math.random() * 1e9);
function aaimUiHello() {
    try {
        fetch("/api/ui/hello", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ session: AAIM_UI_SESSION })
        }).catch(function () { });
    } catch (e) { }
}
aaimUiHello();

/* 刷新/关闭页面时，如果本轮还在跑，顺手让服务端停掉，避免留下孤儿任务。 */
window.addEventListener("pagehide", function () {
    try {
        if (navigator.sendBeacon) {
            // 并行对话下每个对话一个 sid：关页面时把自己窗口里所有在跑的回合都停掉，
            // 但仍不碰别的窗口。
            activeRuns.forEach(run => {
                navigator.sendBeacon("/api/stop", new Blob(
                    [JSON.stringify({ sid: chatSid(run.id) })],
                    { type: "application/json" }
                ));
            });
            // 兼容：没有 activeRuns 记录的旧回合
            if (typeof generating !== "undefined" && generating) {
                navigator.sendBeacon("/api/stop", new Blob(
                    [JSON.stringify({ sid: (typeof AAIM_UI_SESSION !== "undefined" ? AAIM_UI_SESSION : "") })],
                    { type: "application/json" }
                ));
            }
        }
        // 关闭 Edge 应用窗口时通知服务端；2.5 秒内没有 hello 就退出 Java，
        // 不再留下一个看不见的 javaw 进程。刷新时新页面会发 hello 取消。
        if (navigator.sendBeacon) {
            var body = JSON.stringify({ session: AAIM_UI_SESSION });
            navigator.sendBeacon("/api/ui/bye", new Blob([body], { type: "application/json" }));
        }
    } catch (e) { }
});

/* 选区截图：全屏图已经拍好，在应用里拖一个框，裁成 PNG 再上传。 */
function pickShotRegion(shot) {
    return new Promise((resolve) => {
        const back = document.createElement("div");
        back.className = "shot-pick";
        back.innerHTML =
            '<div class="shot-pick-tip">拖动鼠标选择区域 · 双击确认 · Esc 取消</div>' +
            '<div class="shot-pick-stage"><img class="shot-pick-img" alt="截图"><div class="shot-pick-sel"></div></div>' +
            '<div class="shot-pick-actions">' +
            '<button class="chip primary" id="shotPickUse" disabled>使用选区</button>' +
            '<button class="chip" id="shotPickFull">整张图</button>' +
            '<button class="chip" id="shotPickCancel">取消</button>' +
            '</div>';
        document.body.appendChild(back);
        const img = back.querySelector(".shot-pick-img");
        const stage = back.querySelector(".shot-pick-stage");
        const sel = back.querySelector(".shot-pick-sel");
        const use = back.querySelector("#shotPickUse");
        let rect = null, dragging = false, sx = 0, sy = 0, closed = false, ready = false;

        img.onload = () => { ready = true; };
        img.onerror = () => { toast("截图读取失败"); close(null); };
        img.src = "/api/file?path=" + encodeURIComponent(shot.path);

        const at = (e) => {
            const r = img.getBoundingClientRect();
            return {
                x: Math.max(0, Math.min(r.width, e.clientX - r.left)),
                y: Math.max(0, Math.min(r.height, e.clientY - r.top))
            };
        };
        const paint = () => {
            if (!rect) { sel.style.display = "none"; use.disabled = true; return; }
            sel.style.display = "block";
            sel.style.left = rect.x + "px";
            sel.style.top = rect.y + "px";
            sel.style.width = rect.w + "px";
            sel.style.height = rect.h + "px";
            use.disabled = rect.w < 6 || rect.h < 6;
        };
        const onDown = (e) => {
            if (e.button !== 0 || !ready) return;
            const p = at(e);
            sx = p.x; sy = p.y;
            rect = { x: p.x, y: p.y, w: 0, h: 0 };
            dragging = true;
            paint();
            e.preventDefault();
        };
        const onMove = (e) => {
            if (!dragging) return;
            const p = at(e);
            rect = {
                x: Math.min(sx, p.x), y: Math.min(sy, p.y),
                w: Math.abs(p.x - sx), h: Math.abs(p.y - sy)
            };
            paint();
            e.preventDefault();
        };
        const onUp = () => { dragging = false; };
        stage.addEventListener("mousedown", onDown);
        window.addEventListener("mousemove", onMove);
        window.addEventListener("mouseup", onUp);

        const close = (val) => {
            if (closed) return;
            closed = true;
            window.removeEventListener("mousemove", onMove);
            window.removeEventListener("mouseup", onUp);
            document.removeEventListener("keydown", onKey);
            back.remove();
            resolve(val);
        };
        const onKey = (e) => {
            if (e.key === "Escape") { e.preventDefault(); close(null); }
            else if (e.key === "Enter" && rect && !use.disabled) { e.preventDefault(); use.click(); }
        };
        document.addEventListener("keydown", onKey);

        const cropBlob = () => new Promise((res, rej) => {
            const k = img.naturalWidth / (img.clientWidth || 1);
            const x = Math.round(rect.x * k), y = Math.round(rect.y * k);
            const w = Math.max(1, Math.round(rect.w * k)), h = Math.max(1, Math.round(rect.h * k));
            const c = document.createElement("canvas");
            c.width = w; c.height = h;
            const ctx = c.getContext("2d");
            if (!ctx) return rej(new Error("画布不可用"));
            ctx.drawImage(img, x, y, w, h, 0, 0, w, h);
            if (c.toBlob) c.toBlob(b => b ? res(b) : rej(new Error("裁剪失败")), "image/png");
            else {
                try {
                    const b64 = c.toDataURL("image/png").split(",")[1];
                    const bin = atob(b64), arr = new Uint8Array(bin.length);
                    for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                    res(new Blob([arr], { type: "image/png" }));
                } catch (err) { rej(err); }
            }
        });

        use.addEventListener("click", async () => {
            if (!rect || rect.w < 6 || rect.h < 6) return;
            use.disabled = true;
            use.textContent = "处理中…";
            try {
                const blob = await cropBlob();
                const fd = new FormData();
                const name = "shot-crop-" + Date.now() + ".png";
                fd.append("file", blob, name);
                const r = await fetch("/api/upload", { method: "POST", body: fd });
                const d = await r.json();
                if (!d || !d.ok || !d.path) throw new Error((d && d.error) || "上传失败");
                close({ path: d.path, name: d.name || name });
            } catch (err) {
                use.disabled = false;
                use.textContent = "使用选区";
                toast("选区截图失败：" + (err && err.message ? err.message : err));
            }
        });
        back.querySelector("#shotPickFull").addEventListener("click", () => {
            close({ path: shot.path, name: shot.name || "screenshot.png" });
        });
        back.querySelector("#shotPickCancel").addEventListener("click", () => close(null));
        img.addEventListener("dblclick", () => { if (!use.disabled) use.click(); });
    });
}

/* 截图提问：最小化 → 截全屏 → 恢复 → 让用户选一块 → 作为附件。 */
/* 截图前的倒数：3 → 2 → 1。窗口这时还没最小化，所以倒数看得见；
   数完才最小化并截图，用户有时间把要截的界面摆好。 */
function shotCountdown(sec) {
    return new Promise((resolve) => {
        const old = document.getElementById("shotCd");
        if (old) old.remove();
        const mask = document.createElement("div");
        mask.id = "shotCd";
        mask.className = "shot-cd";
        mask.innerHTML = '<div class="shot-cd-num">' + sec + '</div>' +
            '<div class="shot-cd-tip">准备截图，请先切到要截的界面</div>' +
            '<button class="chip shot-cd-cancel">取消</button>';
        document.body.appendChild(mask);
        const num = mask.querySelector(".shot-cd-num");
        let left = sec;
        let timer = null;
        const finish = (v) => { if (timer) clearInterval(timer); mask.remove(); resolve(v); };
        mask.querySelector(".shot-cd-cancel").addEventListener("click", () => finish(false));
        const tick = () => {
            num.classList.remove("tick");
            void num.offsetWidth;   // 强制回流，重放缩放动画
            num.classList.add("tick");
        };
        tick();
        timer = setInterval(() => {
            left--;
            if (left <= 0) { finish(true); return; }
            num.textContent = String(left);
            tick();
        }, 1000);
    });
}

/**
 * 开新窗口。
 *
 * 不能直接 window.open()：WebKitGTK 6.0 里应用一连接 create 信号，
 * window.open() 就会让 WebKit 断言失败（std::optional<WindowFeatures>），
 * 整个进程 SIGABRT —— 表现就是点「新窗口」Aaim 直接闪退。
 * 所以走外壳注入的脚本消息，由 Python 侧建窗口；纯浏览器里回退到 window.open。
 */
function openNewWindow() {
    const bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.aaimWin;
    if (bridge) {
        try { bridge.postMessage("newwindow"); return; } catch (e) { }
    }
    try { window.open(location.href, "_blank"); } catch (e) { }
}

async function shotAsk() {
    const bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.aaimWin;
    const post = (m) => { try { if (bridge) bridge.postMessage(m); } catch (e) { } };
    let shot = null;
    // 先数 3 秒：窗口还没最小化，倒数是看得见的
    if (!(await shotCountdown(3))) return;
    try {
        if (bridge) post("minimize");
        else await fetch("/api/window/minimize", { method: "POST" }).catch(() => { });
        await new Promise(r => setTimeout(r, 600));
        // 这里不要全屏 OCR：等用户选完区域，chat 接口只识别选中的那块。
        shot = await api("/api/screenshot?ocr=0", { method: "POST" });
    } catch (e) {
        shot = null;
    } finally {
        if (bridge) post("restore");
        else fetch("/api/window/restore", { method: "POST" }).catch(() => { });
    }
    if (!shot || !shot.ok || !shot.path) {
        toast("截图失败" + (shot && shot.error ? "：" + shot.error : ""));
        return;
    }
    await new Promise(r => setTimeout(r, 250));
    const picked = await pickShotRegion(shot);
    if (!picked) return;
    if (!attachedFiles.some(f => f.path === picked.path)) {
        attachedFiles.push({ name: picked.name || "screenshot.png", path: picked.path });
        renderFileChips();
    }
    toast("选区已附加，输入问题后发送");
    if (input && input.focus) input.focus();
}
(function () {
    const b = document.getElementById("shotAskBtn");
    if (b) b.addEventListener("click", shotAsk);
})();

/* 选中对话正文后浮出「加入输入框」按钮：省掉复制再粘贴。
   只在 #msgList 里选中时出现，输入框自身的选区不受影响。 */
(function initSelectionToInput() {
    let btn = null;
    const hide = () => { if (btn) { btn.remove(); btn = null; } };

    function pickedInMessages() {
        const sel = window.getSelection && window.getSelection();
        if (!sel || sel.isCollapsed || !sel.rangeCount) return null;
        const text = String(sel.toString() || "").trim();
        if (!text) return null;
        let node = sel.anchorNode;
        if (node && node.nodeType === 3) node = node.parentNode;
        if (!node || !node.closest || !node.closest("#msgList")) return null;
        return text;
    }

    function addToInput(text) {
        if (!text) return;
        const cur = input.value || "";
        const sep = cur && !/\s$/.test(cur) ? "\n" : "";
        input.value = cur + sep + text;
        try { autosize(); } catch (e) { }
        input.focus();
        toast("已加入输入框");
    }

    function show(x, y, text) {
        hide();
        // 原来是单个按钮，只有「加入输入框」。复制是选中文本后最常用的动作，
        // 现在合成一个小菜单：复制 / 加入输入框。
        const wrap = document.createElement("div");
        wrap.className = "sel-menu";
        const w = 210;
        wrap.style.left = Math.max(8, Math.min(x, window.innerWidth - w)) + "px";
        wrap.style.top = Math.max(8, y - 44) + "px";

        const mk = (label, primary, fn) => {
            const b = document.createElement("button");
            b.type = "button";
            b.className = "sel-menu-btn" + (primary ? " primary" : "");
            b.textContent = label;
            // mousedown 阻止默认，否则点到按钮会把选区清掉
            b.addEventListener("mousedown", (e) => e.preventDefault());
            b.addEventListener("click", fn);
            return b;
        };

        wrap.appendChild(mk("复制", false, () => {
            const t = wrap._text;
            hide();
            try { window.getSelection().removeAllRanges(); } catch (e) { }
            copyText(t);
        }));
        wrap.appendChild(mk("＋ 加入输入框", true, () => {
            const t = wrap._text;
            hide();
            try { window.getSelection().removeAllRanges(); } catch (e) { }
            addToInput(t);
        }));

        wrap._text = text;
        btn = wrap;
        document.body.appendChild(wrap);
    }

    document.addEventListener("mouseup", (e) => {
        // 等浏览器把选区定下来
        setTimeout(() => {
            const text = pickedInMessages();
            if (!text) { hide(); return; }
            if (btn) { btn._text = text; return; }
            show(e.clientX, e.clientY, text);
        }, 10);
    });
    document.addEventListener("mousedown", (e) => {
        if (btn && !btn.contains(e.target)) hide();
    }, true);
    document.addEventListener("scroll", hide, true);
    document.addEventListener("keydown", (e) => { if (e.key === "Escape") hide(); });
})();

/* ================= 插件 UI 扩展 API ================= */
const PLUGIN_SLOTS = {
    sidebar: "#sidebar",
    topbar: "#topbar",
    chat: "#chatArea",
    messages: "#msgList",
    composer: "#inputBar",
    settings: "#settingsModal .modal-body",
    body: "body",
};
function pluginSlotEl(slot) {
    if (!slot) return null;
    const selector = PLUGIN_SLOTS[slot] || slot;
    try { return document.querySelector(selector); } catch (e) { return null; }
}

function pluginThemeCss(theme, selector) {
    if (!theme || typeof theme !== "object") return "";
    const map = {
        accent: ["--blue", "--brand"],
        button_bg: ["--btn-primary-bg"],
        button_fg: ["--btn-primary-fg"],
        bg: ["--bg-page"],
        surface: ["--bg-overlay"],
        text: ["--text", "--text-1"],
        text2: ["--text-2"],
        muted: ["--muted"],
        border: ["--border-default"],
        radius: ["--radius"],
        font: ["--font"],
        mono: ["--mono"],
        glass: ["--lg-glass"],
        glass_strong: ["--lg-glass-strong"],
        blur: ["--lg-blur"],
    };
    const decl = [];
    Object.keys(theme).forEach(k => {
        const v = theme[k];
        if (v === undefined || v === null || v === "") return;
        if (k === "background" || k === "wallpaper" || k === "background_image") {
            const sv = String(v);
            if (/url\(|gradient\(/i.test(sv)) {
                document.body.style.backgroundImage = sv;
                document.body.style.backgroundSize = "cover";
                document.body.style.backgroundPosition = "center";
                document.body.style.backgroundAttachment = "fixed";
            } else {
                decl.push(`--bg-page:${sv}`);
            }
            return;
        }
        (map[k] || []).forEach(name => decl.push(name + ":" + v));
    });
    return decl.length ? `${selector}{${decl.join(";")}}` : "";
}

function applyPluginTheme(theme, dark) {
    const css = pluginThemeCss(theme, ":root") +
        (dark ? pluginThemeCss(dark, 'html[data-theme="dark"]') : "");
    if (!css) return;
    let style = document.getElementById("pluginThemeStyle");
    if (!style) {
        style = document.createElement("style");
        style.id = "pluginThemeStyle";
        document.head.appendChild(style);
    }
    style.textContent += "\n" + css;
}

window.AaimPlugins = window.AaimPlugins || {
    version: "1.4.0",
    on(name, fn) {
        const ev = "aaim:" + name;
        const h = (e) => { try { fn(e.detail || {}); } catch (err) { console.error("[plugin]", err); } };
        document.addEventListener(ev, h);
        return () => document.removeEventListener(ev, h);
    },
    emit(name, data) {
        try { document.dispatchEvent(new CustomEvent("aaim:" + name, { detail: data || {} })); } catch (e) { }
    },
    toast(msg) { try { toast(msg); } catch (e) { } },
    api(path, opts) { return api(path, opts); },
    getConfig() { return config; },
    query(selector) { try { return document.querySelector(selector); } catch (e) { return null; } },
    html(selector, html) {
        const el = this.query(selector);
        if (el) el.innerHTML = html || "";
        return el;
    },
    mount(target, html, opts = {}) {
        const slot = opts.slot || target;
        let parent = pluginSlotEl(slot);
        const known = !!(PLUGIN_SLOTS[slot] || /^[#.\[]/.test(String(slot || "")) || slot === "body");
        if (!parent) parent = document.getElementById("pluginMounts") || document.body;
        const el = document.createElement("div");
        el.className = "plugin-ui";
        el.dataset.plugin = opts.id || (known ? "" : String(target || ""));
        el.innerHTML = html || "";
        if (opts.position === "prepend") parent.prepend(el); else parent.appendChild(el);
        return el;
    },
    addButton(opts = {}) {
        const label = opts.label || "插件按钮";
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "chip " + (opts.className || "");
        btn.textContent = label;
        if (opts.title) btn.title = opts.title;
        if (opts.onClick) btn.addEventListener("click", opts.onClick);
        const parent = pluginSlotEl(opts.slot || "composer") || document.getElementById("pluginMounts") || document.body;
        parent.appendChild(btn);
        return btn;
    },
    injectCSS(css, id) {
        if (!css) return null;
        const key = "pluginCss_" + (id || "sample");
        let style = document.getElementById(key);
        if (!style) {
            style = document.createElement("style");
            style.id = key;
            document.head.appendChild(style);
        }
        style.textContent = css;
        return style;
    },
    setCSSVars(vars) {
        if (!vars || typeof vars !== "object") return;
        Object.keys(vars).forEach(k => {
            if (vars[k] !== undefined && vars[k] !== null) {
                document.documentElement.style.setProperty(k, String(vars[k]));
            }
        });
    },
    setBackground(value) {
        if (!value) return;
        const v = String(value);
        if (/url\(|gradient\(/i.test(v)) {
            document.body.style.backgroundImage = v;
            document.body.style.backgroundSize = "cover";
            document.body.style.backgroundPosition = "center";
            document.body.style.backgroundAttachment = "fixed";
        } else {
            document.documentElement.style.setProperty("--bg-page", v);
        }
    },
    theme(theme, dark) { applyPluginTheme(theme, dark); },
};

const loadedPluginUi = new Set();
function loadPluginScript(src) {
    return new Promise((resolve) => {
        const s = document.createElement("script");
        s.src = src;
        s.onload = () => resolve(true);
        s.onerror = () => resolve(false);
        document.body.appendChild(s);
    });
}

async function loadPluginUi() {
    try {
        const d = await api("/api/plugins/ui");
        const list = (d && d.plugins) || [];
        const mounts = document.getElementById("pluginMounts");
        for (const p of list) {
            if (loadedPluginUi.has(p.id)) continue;
            loadedPluginUi.add(p.id);
            if (p.theme || p.theme_dark) applyPluginTheme(p.theme, p.theme_dark);
            if (p.css) {
                const link = document.createElement("link");
                link.rel = "stylesheet";
                link.href = p.css;
                document.head.appendChild(link);
            }
            if (p.html) {
                try {
                    const r = await fetch(p.html, { cache: "no-store" });
                    if (r.ok) {
                        const parent = pluginSlotEl(p.slot) || mounts || document.body;
                        const el = document.createElement("div");
                        el.className = "plugin-ui";
                        el.dataset.plugin = p.id || "";
                        el.innerHTML = await r.text();
                        parent.appendChild(el);
                    }
                } catch (e) { }
            }
            if (p.js) await loadPluginScript(p.js);
        }
    } catch (e) {
        console.warn("[plugin] UI 加载失败", e);
    }
}

try { initScrollFollow(); } catch (e) { /* 滚动跟随失败不影响聊天 */ }
setTimeout(loadPluginUi, 350);
/* ================= 后端重启自动重连 ================= */
// 内核被更新/重启时，页面不应该永远停在“连不上”。
// 每 4 秒探一次 /health；确认断过又恢复后自动刷新一次页面。
let _aaimServerDown = false;
let _aaimDownSince = 0;
let _aaimReloading = false;
setInterval(async () => {
    if (_aaimReloading) return;
    const ctl = new AbortController();
    // 1.5s 太紧：长任务/高负载（并行工具、大量截图渲染）时 /health 偶尔慢一点就会误判「后端挂了」，
    // 进而中止正在跑的回合并整页刷新。放宽到 6 秒，并取消"健康检查失败就 abort 对话"。
    const timer = setTimeout(() => ctl.abort(), 6000);
    try {
        const r = await fetch("/health?_=" + Date.now(), { cache: "no-store", signal: ctl.signal });
        const text = (await r.text()).trim();
        if (!r.ok || text !== "ok") throw new Error("not healthy");
        if (_aaimServerDown) {
            const downFor = Date.now() - _aaimDownSince;
            // 只有确认长时间断开（真正重启过）且当前没在生成，或断开超过 30 秒，才整页刷新。
            if (!generating || downFor > 30000) {
                _aaimReloading = true;
                try { location.reload(); } catch (e) { }
            } else {
                _aaimServerDown = false;
                _aaimDownSince = 0;
            }
        }
    } catch (e) {
        if (!_aaimServerDown) {
            _aaimServerDown = true;
            _aaimDownSince = Date.now();
        }
        // 不再因为一次 /health 超时就中止正在跑的回合；真正的断流会由 fetch 自身报错处理。
    } finally {
        clearTimeout(timer);
    }
}, 5000);


/* ================= aaim-html 可视化：复制 / 下载 / 全屏 ================= */
(function () {
    function htmlOf(card) {
        const f = card && card.querySelector("iframe");
        return f ? (f.getAttribute("srcdoc") || "") : "";
    }
    function fileName() {
        const d = new Date();
        const p = (n) => String(n).padStart(2, "0");
        return "可视化-" + d.getFullYear() + p(d.getMonth() + 1) + p(d.getDate()) +
            "-" + p(d.getHours()) + p(d.getMinutes()) + ".html";
    }
    async function copyHtml(card) {
        const html = htmlOf(card);
        if (!html) return false;
        // WebKit 下 navigator.clipboard 可能一直不 resolve；优先走本地后端。
        try {
            const ctrl = new AbortController();
            const timer = setTimeout(() => { try { ctrl.abort(); } catch (e) { } }, 1500);
            const r = await fetch("/api/clipboard/set", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ text: html }),
                signal: ctrl.signal,
            });
            clearTimeout(timer);
            const d = await r.json().catch(() => ({}));
            if (d && d.ok) return true;
        } catch (e) { }
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                const ok = await Promise.race([
                    navigator.clipboard.writeText(html).then(() => true).catch(() => false),
                    new Promise(res => setTimeout(() => res(false), 800)),
                ]);
                if (ok) return true;
            }
        } catch (e) { }
        try {
            const ta = document.createElement("textarea");
            ta.value = html;
            ta.style.position = "fixed";
            ta.style.opacity = "0";
            document.body.appendChild(ta);
            ta.focus(); ta.select();
            const ok = document.execCommand("copy");
            ta.remove();
            return !!ok;
        } catch (e) { return false; }
    }
    function downloadHtml(card) {
        const html = htmlOf(card);
        if (!html) return false;
        const name = fileName();
        // Android WebView 不一定处理 <a download>：优先走原生 MediaStore。
        if (window.ChinAI3 && ChinAI3.saveHtml) {
            try {
                const r = ChinAI3.saveHtml(name, html);
                if (typeof r === "string" && r.length) toast(r);
                return true;
            } catch (e) { }
        }
        try {
            const blob = new Blob([html], { type: "text/html;charset=utf-8" });
            const a = document.createElement("a");
            a.href = URL.createObjectURL(blob);
            a.download = name;
            document.body.appendChild(a);
            a.click();
            setTimeout(() => {
                try { URL.revokeObjectURL(a.href); } catch (e) { }
                a.remove();
            }, 1000);
            return true;
        } catch (e) { return false; }
    }
    async function saveVisualImage(card) {
        const html = htmlOf(card);
        if (!html) return false;
        const r = await fetch("/api/html-image", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ html }),
        });
        if (!r.ok) {
            let msg = "导出图片失败";
            try { const d = await r.json(); if (d && d.error) msg += "：" + d.error; } catch (e) { }
            toast(msg);
            return false;
        }
        const blob = await r.blob();
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = fileName().replace(/\.html$/, ".png");
        document.body.appendChild(a);
        a.click();
        setTimeout(() => {
            try { URL.revokeObjectURL(a.href); } catch (e) { }
            a.remove();
        }, 1000);
        return true;
    }

    function openVisual(card) {
        const src = htmlOf(card);
        if (!src) return;
        const mask = document.createElement("div");
        mask.className = "html-visual-mask";
        mask.innerHTML = '<div class="html-visual-modal">' +
            '<div class="html-visual-modal-bar"><span>可视化</span>' +
            '<span class="html-visual-actions">' +
            '<button type="button" class="html-visual-copy">复制 HTML</button>' +
            '<button type="button" class="html-visual-download">下载 HTML</button>' +
            (IS_ANDROID ? '' : '<button type="button" class="html-visual-image">存为图片</button>') +
            '<button type="button" class="html-visual-close">关闭</button>' +
            '</span></div>' +
            '<iframe sandbox="allow-scripts" referrerpolicy="no-referrer"></iframe></div>';
        const f = mask.querySelector("iframe");
        if (f) f.setAttribute("srcdoc", src);
        document.body.appendChild(mask);
        const close = () => { if (mask.parentNode) mask.parentNode.removeChild(mask); };
        const btn = mask.querySelector(".html-visual-close");
        if (btn) btn.addEventListener("click", close);
        mask.addEventListener("click", (e) => { if (e.target === mask) close(); });
    }
    window.addEventListener("message", (e) => {
        const h = e.data && e.data.aaimVisualHeight;
        if (!h) return;
        document.querySelectorAll(".html-visual iframe").forEach((f) => {
            if (f.contentWindow !== e.source) return;
            const px = Math.min(1400, Math.max(140, Number(h) + 4));
            f.style.height = px + "px";
        });
    });

    let copyBusy = false;
    document.addEventListener("click", (e) => {
        const btn = e.target && e.target.closest
            ? e.target.closest(".html-visual-open, .html-visual-copy, .html-visual-download, .html-visual-image")
            : null;
        if (!btn) return;
        const card = btn.closest(".html-visual") || btn.closest(".html-visual-modal");
        if (!card) return;
        if (btn.classList.contains("html-visual-open")) {
            openVisual(card);
        } else if (btn.classList.contains("html-visual-copy")) {
            if (copyBusy) return;
            copyBusy = true;
            btn.disabled = true;
            copyHtml(card).then((ok) => {
                toast(ok ? "已复制 HTML" : "复制失败");
            }).finally(() => {
                copyBusy = false;
                btn.disabled = false;
            });
        } else if (btn.classList.contains("html-visual-download")) {
            if (!downloadHtml(card)) toast("下载失败");
        } else if (btn.classList.contains("html-visual-image")) {
            if (copyBusy) return;
            copyBusy = true;
            btn.disabled = true;
            saveVisualImage(card).then((ok) => {
                if (ok) toast("已生成图片");
            }).catch(() => toast("导出图片失败")).finally(() => {
                copyBusy = false;
                btn.disabled = false;
            });
        }
    });
})();
