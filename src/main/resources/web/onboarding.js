/* Aaim 新手引导：介绍 + 最简配置。
 * 首次运行由后端标记文件判定（~/.aaim/onboarded），不占启动时间：
 * 页面首帧渲染完后，在空闲回调里才去查一次。 */
(function () {
    "use strict";

    var mask = null;
    var step = 0;
    var cfg = {};

    var PRESETS = {
        deepseek: { base: "https://api.deepseek.com", model: "deepseek-chat" },
        qwen: { base: "https://dashscope.aliyuncs.com/compatible-mode/v1", model: "qwen-plus" },
        openai: { base: "https://api.openai.com/v1", model: "gpt-4o-mini" },
        custom: { base: "", model: "" }
    };

    function $(id) { return document.getElementById(id); }

    function html() {
        return '' +
            '<div class="onb-card" role="dialog" aria-modal="true" aria-label="Aaim 新手引导">' +
            '  <div class="onb-head">' +
            '    <div class="onb-dots"><span data-dot="0"></span><span data-dot="1"></span><span data-dot="2"></span><span data-dot="3"></span></div>' +
            '    <button class="onb-x" id="onbClose" title="关闭">×</button>' +
            '  </div>' +

            '  <section class="onb-step" data-step="0">' +
            '    <div class="onb-logo">A</div>' +
            '    <h1>欢迎使用 Aaim</h1>' +
            '    <p class="onb-sub">一个能真正帮你操作电脑的 AI 助手。说一句要求，它自己动手。</p>' +
            '    <ul class="onb-list">' +
            '      <li><b>说人话就行</b><span>“把桌面文件按类型整理”“把这几份 Word 转成 PDF”，直接说要求。</span></li>' +
            '      <li><b>后台干活，不打扰你</b><span>操作桌面程序时默认在隐藏桌面里进行，不抢鼠标键盘；只有扫码这类必须你亲自来的时候才切到前台。</span></li>' +
            '      <li><b>数据在你自己的电脑上</b><span>配置、历史都保存在本机 ~/.aaim，不经过我们的服务器。</span></li>' +
            '    </ul>' +
            '    <div class="onb-actions"><button class="onb-btn primary" data-next>先看两种模式 →</button></div>' +
            '    <p class="onb-hint">先看模式，再填 Key，大约 1 分钟。</p>' +
            '  </section>' +

            '  <section class="onb-step hidden" data-step="1">' +
            '    <h2>先选对模式，再开始</h2>' +
            '    <p class="onb-sub">Aaim 有对话模式和 Agent 模式。点侧栏搜索旁的小图标，随时切换；不用重开对话。</p>' +
            '    <div class="onb-modes">' +
            '      <div class="onb-mode">' +
            '        <b>对话模式</b>' +
            '        <p>适合知识问答、写作、分析、看图、读文档。先思考外部信息，再直接回答；不直接操作电脑。</p>' +
            '      </div>' +
            '      <div class="onb-mode">' +
            '        <b>Agent 模式</b>' +
            '        <p>适合明确要求操作电脑：写/改/删文件、运行命令、安装或打开应用、整理桌面。会实际动手并回报过程。</p>' +
            '      </div>' +
            '    </div>' +
            '    <div class="onb-tip">' +
            '      <b>提高准确度的用法</b>' +
            '      <p>在对话模式里把实际任务说清楚，让 Chat 先把背景、资料和步骤想一遍；需要动手时，它会将已想好的内容交给 Agent 执行。通常更准确，但会多一轮思考和调用，速度更慢、成本更高。</p>' +
            '    </div>' +
            '    <p class="onb-hint">普通问答不用切 Agent；只有要真正操作电脑时才用。</p>' +
            '    <div class="onb-actions">' +
            '      <button class="onb-btn" data-prev>← 上一步</button>' +
            '      <button class="onb-btn primary" data-next>下一步：连接模型 →</button>' +
            '    </div>' +
            '  </section>' +

            '  <section class="onb-step hidden" data-step="2">' +
            '    <h2>连接一个 AI 模型</h2>' +
            '    <p class="onb-sub">选一个你常用的服务商，填入 API Key 即可。Key 只保存在本机配置文件里。</p>' +
            '    <div class="onb-presets" id="onbPresets">' +
            '      <button data-p="deepseek">DeepSeek</button>' +
            '      <button data-p="qwen">通义千问</button>' +
            '      <button data-p="openai">OpenAI</button>' +
            '      <button data-p="custom">自定义</button>' +
            '    </div>' +
            '    <label class="onb-field"><span>API 地址</span>' +
            '      <input id="onbBase" placeholder="https://api.deepseek.com" autocomplete="off" spellcheck="false"></label>' +
            '    <label class="onb-field"><span>API Key</span>' +
            '      <input id="onbKey" type="password" placeholder="sk-..." autocomplete="off"></label>' +
            '    <label class="onb-field"><span>模型名</span>' +
            '      <input id="onbModel" placeholder="deepseek-chat" autocomplete="off" spellcheck="false"></label>' +
            '    <p class="onb-err" id="onbErr"></p>' +
            '    <div class="onb-actions">' +
            '      <button class="onb-btn" data-prev>← 上一步</button>' +
            '      <button class="onb-btn primary" id="onbSave">保存并继续 →</button>' +
            '    </div>' +
            '    <p class="onb-hint"><a href="#" id="onbSkip">先跳过</a>，之后可以在右上角「设置」里配置。</p>' +
            '  </section>' +

            '  <section class="onb-step hidden" data-step="3">' +
            '    <h2>可以开始用了</h2>' +
            '    <p class="onb-sub">试着这样说（点一下会填进输入框）：</p>' +
            '    <div class="onb-examples">' +
            '      <button data-ex="帮我把桌面上的文件按类型整理到几个文件夹里">帮我把桌面上的文件按类型整理</button>' +
            '      <button data-ex="把桌面上的 Word 文档转成 PDF">把桌面上的 Word 文档转成 PDF</button>' +
            '      <button data-ex="打开记事本，在后台帮我写一份会议纪要">打开记事本，在后台写一份会议纪要</button>' +
            '    </div>' +
            '    <div class="onb-actions"><button class="onb-btn primary" id="onbDone">开始使用</button></div>' +
            '  </section>' +
            '</div>';
    }

    function setStep(n) {
        step = Math.max(0, Math.min(3, n));
        var steps = mask.querySelectorAll(".onb-step");
        for (var i = 0; i < steps.length; i++) steps[i].classList.toggle("hidden", i !== step);
        var dots = mask.querySelectorAll(".onb-dots span");
        for (var j = 0; j < dots.length; j++) dots[j].classList.toggle("on", j <= step);
        var card = mask.querySelector(".onb-card");
        if (card) card.scrollTop = 0;
    }

    function err(msg) {
        var e = $("onbErr");
        if (e) e.textContent = msg || "";
    }

    function markOnboarded() {
        // 后端写 ~/.aaim/onboarded，下次启动不再弹
        try {
            fetch("/api/onboarded", { method: "POST" }).catch(function () { });
        } catch (e) { }
    }

    function save() {
        var base = ($("onbBase") ? $("onbBase").value : "").trim();
        var key = ($("onbKey") ? $("onbKey").value : "").trim();
        var model = ($("onbModel") ? $("onbModel").value : "").trim();

        if (!/^https?:\/\//i.test(base)) { err("API 地址要以 http:// 或 https:// 开头"); return; }
        if (!model) { err("请填写模型名，例如 deepseek-chat"); return; }
        if (!key && !cfg.apikey_set) { err("请填写 API Key"); return; }
        err("");

        var body = { base_url: base, model: model };
        if (key) body.api_key = key;

        var btn = $("onbSave");
        if (btn) { btn.disabled = true; btn.textContent = "保存中…"; }

        fetch("/api/config", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(body)
        })
            .then(function () { return fetch("/api/config"); })
            .then(function (r) { return r.json(); })
            .then(function (c) {
                cfg = c || {};
                if (cfg.configured) setStep(3);
                else err(cfg.config_problem || "配置还没生效，检查一下地址、Key 和模型名");
            })
            .catch(function () { err("保存失败，请确认 Aaim 还在运行"); })
            .then(function () {
                if (btn) { btn.disabled = false; btn.textContent = "保存并继续 →"; }
            });
    }

    function fillExample(text) {
        var input = $("input");
        if (input) {
            input.value = text;
            try { input.dispatchEvent(new Event("input", { bubbles: true })); } catch (e) { }
            input.focus();
        }
        finish(false);
    }

    function finish(focusInput) {
        markOnboarded();
        if (mask) mask.classList.add("hidden");
        if (focusInput) {
            var input = $("input");
            if (input) input.focus();
        }
    }

    function open() {
        if (!mask) return;
        err("");
        mask.classList.remove("hidden");
        setStep(0);
        // 只有真正要显示时才读配置，不影响启动
        fetch("/api/config").then(function (r) { return r.json(); }).then(applyConfig).catch(function () { });
    }

    function applyConfig(c) {
        cfg = c || {};
        var base = $("onbBase"), model = $("onbModel"), key = $("onbKey");
        if (base && !base.value) base.value = cfg.base_url || "";
        if (model && !model.value) model.value = cfg.model || "";
        if (key && cfg.apikey_set) key.placeholder = "已保存过，留空表示不修改";
    }

    function bind() {
        mask.addEventListener("click", function (e) {
            var t = e.target;
            if (t === mask) { finish(false); return; }
            if (t.hasAttribute && t.hasAttribute("data-next")) { setStep(step + 1); return; }
            if (t.hasAttribute && t.hasAttribute("data-prev")) { setStep(step - 1); return; }
            if (t.id === "onbClose") { finish(false); return; }
            if (t.id === "onbSave") { save(); return; }
            if (t.id === "onbSkip") { e.preventDefault(); setStep(3); return; }
            if (t.id === "onbDone") { finish(true); return; }
            if (t.hasAttribute && t.hasAttribute("data-ex")) { fillExample(t.getAttribute("data-ex")); return; }
            if (t.hasAttribute && t.hasAttribute("data-p")) {
                var p = PRESETS[t.getAttribute("data-p")];
                if (!p) return;
                var all = mask.querySelectorAll("#onbPresets button");
                for (var i = 0; i < all.length; i++) all[i].classList.toggle("on", all[i] === t);
                if (p.base) $("onbBase").value = p.base;
                if (p.model) $("onbModel").value = p.model;
                if (t.getAttribute("data-p") === "custom") $("onbBase").focus();
                return;
            }
        });

        document.addEventListener("keydown", function (e) {
            if (e.key === "Escape" && mask && !mask.classList.contains("hidden")) finish(false);
        });
    }

    function ensureBuilt() {
        if (mask) return;
        var wrap = document.createElement("div");
        wrap.id = "onbMask";
        wrap.className = "onb-mask hidden";
        wrap.innerHTML = html();
        document.body.appendChild(wrap);
        mask = wrap;
        bind();
    }

    function checkFirstRun() {
        fetch("/api/onboarded")
            .then(function (r) { return r.json(); })
            .then(function (o) {
                if (o && o.onboarded) return;
                ensureBuilt();
                open();
            })
            .catch(function () { });
    }

    function idle(fn) {
        if (window.requestIdleCallback) window.requestIdleCallback(fn, { timeout: 2500 });
        else setTimeout(fn, 0);
    }

    function boot() {
        // 不阻塞首帧：等浏览器空闲后再查一次标记文件
        idle(checkFirstRun);
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", boot);
    } else {
        boot();
    }
})();
