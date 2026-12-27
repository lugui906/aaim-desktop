/* Aaim 多语言界面：中文 / English / 日本語 / Français / Español
 * Copyright (C) 2026 TS Soft · BSSN AI编程社 · GPL-3.0
 * 默认中文；通过 config.ui_lang 切换，静态文本按中文原值反查替换，动态文本用 t(key)。
 */
window.AAIM_I18N = {
  "zh": {
    "ui_lang": "界面语言",
    "settings": "设置", "settings.center": "设置中心", "settings.search": "搜索设置…",
    "tab.common": "常用", "tab.model": "模型", "tab.api": "接口与密钥", "tab.look": "外观",
    "tab.cost": "成本控制", "tab.auto": "自动化", "tab.plugins": "插件",
    "tab.resources": "技能与 MCP", "tab.apps": "应用",
    "new.chat": "新对话", "send": "发送", "stop": "停止",
    "input.placeholder": "给 Aaim 一个任务…",
    "thinking": "思考中", "operating": "正在操作…", "stopped": "（已停止）",
    "usage.elapsed": "用时", "usage.context": "上下文", "usage.cache": "缓存",
    "usage.calls": "调用", "usage.cost": "本次对话估算",
    "usage.input": "输入", "usage.output": "输出", "usage.total_out": "总输出",
    "usage.session_out": "会话累计输出", "usage.hit_rate": "缓存命中",
    "usage.rate": "汇率", "usage.provider_rate": "按官方价与真实缓存命中计算",
    "cost.decimals": "价格小数位数（0–8）", "cost.usd": "美元显示（USD）",
    "cost.rate": "汇率（1 USD = ? CNY）", "cost.control": "成本控制",
    "cost.cache": "缓存锚定", "cost.prune": "缓冲修剪", "cost.rebuild": "历史重建",
    "cost.currency": "显示货币", "cost.usd_est": "美元估算",
    "cost.official": "官方单价", "cost.usd_conv": "折合美元",
    "heartbeat.enable": "启用心跳巡检", "heartbeat.on": "心跳已启用",
    "heartbeat.off": "心跳已关闭", "heartbeat.saved": "心跳设置已保存",
    "notice.retry": "网络或服务暂时不可用",
    "footer.copyright": "TS Soft · BSSN AI编程社 · GPL-3.0",
  },
  "en": {
    "ui_lang": "Interface language",
    "settings": "Settings", "settings.center": "Settings Center", "settings.search": "Search settings…",
    "tab.common": "Common", "tab.model": "Model", "tab.api": "API & Keys", "tab.look": "Appearance",
    "tab.cost": "Cost Control", "tab.auto": "Automation", "tab.plugins": "Plugins",
    "tab.resources": "Skills & MCP", "tab.apps": "Apps",
    "new.chat": "New chat", "send": "Send", "stop": "Stop",
    "input.placeholder": "Give Aaim a task…",
    "thinking": "Thinking", "operating": "Working…", "stopped": "(Stopped)",
    "usage.elapsed": "Elapsed", "usage.context": "Context", "usage.cache": "Cache",
    "usage.calls": "Calls", "usage.cost": "Conversation estimate",
    "usage.input": "Input", "usage.output": "Output", "usage.total_out": "Total output",
    "usage.session_out": "Session output", "usage.hit_rate": "Cache hit",
    "usage.rate": "Rate", "usage.provider_rate": "Official pricing with real cache hits",
    "cost.decimals": "Price decimals (0–8)", "cost.usd": "Display in USD",
    "cost.rate": "Exchange rate (1 USD = ? CNY)", "cost.control": "Cost control",
    "cost.cache": "Cache anchor", "cost.prune": "Buffer pruning", "cost.rebuild": "History rebuild",
    "cost.currency": "Display currency", "cost.usd_est": "USD estimate",
    "cost.official": "Official rate", "cost.usd_conv": "USD equivalent",
    "heartbeat.enable": "Enable heartbeat", "heartbeat.on": "Heartbeat enabled",
    "heartbeat.off": "Heartbeat disabled", "heartbeat.saved": "Heartbeat settings saved",
    "notice.retry": "Network or service temporarily unavailable",
    "footer.copyright": "TS Soft · BSSN AI Programming Club · GPL-3.0",
  },
  "ja": {
    "ui_lang": "表示言語",
    "settings": "設定", "settings.center": "設定センター", "settings.search": "設定を検索…",
    "tab.common": "よく使う", "tab.model": "モデル", "tab.api": "APIとキー", "tab.look": "外観",
    "tab.cost": "コスト管理", "tab.auto": "自動化", "tab.plugins": "プラグイン",
    "tab.resources": "スキルと MCP", "tab.apps": "アプリ",
    "new.chat": "新しいチャット", "send": "送信", "stop": "停止",
    "input.placeholder": "Aaim にタスクを入力…",
    "thinking": "思考中", "operating": "実行中…", "stopped": "（停止しました）",
    "usage.elapsed": "所要時間", "usage.context": "コンテキスト", "usage.cache": "キャッシュ",
    "usage.calls": "呼び出し", "usage.cost": "会話の推定費用",
    "usage.input": "入力", "usage.output": "出力", "usage.total_out": "合計出力",
    "usage.session_out": "セッション累計出力", "usage.hit_rate": "キャッシュ命中",
    "usage.rate": "為替レート", "usage.provider_rate": "公式料金と実キャッシュ命中に基づく",
    "cost.decimals": "価格の小数桁数（0–8）", "cost.usd": "米ドル表示（USD）",
    "cost.rate": "為替レート（1 USD = ? CNY）", "cost.control": "コスト管理",
    "cost.cache": "キャッシュ固定", "cost.prune": "バッファ整理", "cost.rebuild": "履歴再構築",
    "cost.currency": "表示通貨", "cost.usd_est": "ドル換算",
    "cost.official": "公式単価", "cost.usd_conv": "ドル換算単価",
    "heartbeat.enable": "ハートビートを有効にする", "heartbeat.on": "ハートビートを有効にしました",
    "heartbeat.off": "ハートビートを無効にしました", "heartbeat.saved": "ハートビート設定を保存しました",
    "notice.retry": "ネットワークまたはサービスが一時的に利用できません",
    "footer.copyright": "TS Soft · BSSN AI Programming Club · GPL-3.0",
  },
  "fr": {
    "ui_lang": "Langue de l’interface",
    "settings": "Paramètres", "settings.center": "Centre de paramètres", "settings.search": "Rechercher…",
    "tab.common": "Commun", "tab.model": "Modèle", "tab.api": "API et clés", "tab.look": "Apparence",
    "tab.cost": "Contrôle des coûts", "tab.auto": "Automatisation", "tab.plugins": "Extensions",
    "tab.resources": "Compétences et MCP", "tab.apps": "Applications",
    "new.chat": "Nouvelle conversation", "send": "Envoyer", "stop": "Arrêter",
    "input.placeholder": "Confier une tâche à Aaim…",
    "thinking": "Réflexion", "operating": "En cours…", "stopped": "(Arrêté)",
    "usage.elapsed": "Durée", "usage.context": "Contexte", "usage.cache": "Cache",
    "usage.calls": "Appels", "usage.cost": "Estimation de la conversation",
    "usage.input": "Entrée", "usage.output": "Sortie", "usage.total_out": "Sortie totale",
    "usage.session_out": "Sortie de la session", "usage.hit_rate": "Taux de cache",
    "usage.rate": "Taux de change", "usage.provider_rate": "Tarifs officiels avec cache réel",
    "cost.decimals": "Décimales du prix (0–8)", "cost.usd": "Afficher en USD",
    "cost.rate": "Taux de change (1 USD = ? CNY)", "cost.control": "Contrôle des coûts",
    "cost.cache": "Ancrage du cache", "cost.prune": "Élagage du tampon", "cost.rebuild": "Reconstruction",
    "cost.currency": "Devise d’affichage", "cost.usd_est": "Estimation USD",
    "cost.official": "Tarif officiel", "cost.usd_conv": "Équivalent USD",
    "heartbeat.enable": "Activer le battement de cœur", "heartbeat.on": "Battement activé",
    "heartbeat.off": "Battement désactivé", "heartbeat.saved": "Paramètres enregistrés",
    "notice.retry": "Réseau ou service temporairement indisponible",
    "footer.copyright": "TS Soft · BSSN AI Programming Club · GPL-3.0",
  },
  "es": {
    "ui_lang": "Idioma de la interfaz",
    "settings": "Ajustes", "settings.center": "Centro de ajustes", "settings.search": "Buscar ajustes…",
    "tab.common": "Común", "tab.model": "Modelo", "tab.api": "API y claves", "tab.look": "Apariencia",
    "tab.cost": "Control de costos", "tab.auto": "Automatización", "tab.plugins": "Complementos",
    "tab.resources": "Habilidades y MCP", "tab.apps": "Aplicaciones",
    "new.chat": "Nueva conversación", "send": "Enviar", "stop": "Detener",
    "input.placeholder": "Dale una tarea a Aaim…",
    "thinking": "Pensando", "operating": "Trabajando…", "stopped": "(Detenido)",
    "usage.elapsed": "Tiempo", "usage.context": "Contexto", "usage.cache": "Caché",
    "usage.calls": "Llamadas", "usage.cost": "Estimación de la conversación",
    "usage.input": "Entrada", "usage.output": "Salida", "usage.total_out": "Salida total",
    "usage.session_out": "Salida de la sesión", "usage.hit_rate": "Aciertos de caché",
    "usage.rate": "Tipo de cambio", "usage.provider_rate": "Tarifas oficiales con caché real",
    "cost.decimals": "Decimales del precio (0–8)", "cost.usd": "Mostrar en USD",
    "cost.rate": "Cambio (1 USD = ? CNY)", "cost.control": "Control de costos",
    "cost.cache": "Anclaje de caché", "cost.prune": "Recorte de búfer", "cost.rebuild": "Reconstrucción",
    "cost.currency": "Moneda", "cost.usd_est": "Estimación USD",
    "cost.official": "Tarifa oficial", "cost.usd_conv": "Equivalente USD",
    "heartbeat.enable": "Activar latido", "heartbeat.on": "Latido activado",
    "heartbeat.off": "Latido desactivado", "heartbeat.saved": "Ajustes guardados",
    "notice.retry": "Red o servicio temporalmente no disponible",
    "footer.copyright": "TS Soft · BSSN AI Programming Club · GPL-3.0",
  },
};

window.uiLang = function () {
  var v = String((window.config && window.config.ui_lang) || "zh").toLowerCase();
  return window.AAIM_I18N[v] ? v : "zh";
};

window.t = function (key) {
  var lang = window.uiLang();
  return (window.AAIM_I18N[lang] && window.AAIM_I18N[lang][key]) ||
    (window.AAIM_I18N.zh && window.AAIM_I18N.zh[key]) || key;
};

window.applyI18n = function () {
  var lang = window.uiLang();
  var dict = window.AAIM_I18N[lang] || {};
  var zh = window.AAIM_I18N.zh || {};
  if (document.documentElement) document.documentElement.lang =
    ({ zh: "zh-CN", en: "en", ja: "ja", fr: "fr", es: "es" })[lang] || "zh-CN";
  document.querySelectorAll("[data-i18n]").forEach(function (el) {
    var v = dict[el.getAttribute("data-i18n")];
    if (v != null) el.textContent = v;
  });
  document.querySelectorAll("[data-i18n-ph]").forEach(function (el) {
    var v = dict[el.getAttribute("data-i18n-ph")];
    if (v != null) el.placeholder = v;
  });
  document.querySelectorAll("[data-i18n-title]").forEach(function (el) {
    var v = dict[el.getAttribute("data-i18n-title")];
    if (v != null) el.title = v;
  });
  // 静态文本反查：用中文原值定位键，切换语言时恢复原文再替换，支持来回切换。
  var rev = {};
  Object.keys(zh).forEach(function (k) { if (zh[k]) rev[zh[k]] = k; });
  var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
  var n;
  while ((n = walker.nextNode())) {
    var p = n.parentElement;
    if (!p || p.closest("[data-i18n],script,style,option")) continue;
    if (n._aaimOrig == null) n._aaimOrig = n.nodeValue;
    var orig = String(n._aaimOrig).trim();
    var key = rev[orig];
    if (key && dict[key]) n.nodeValue = n._aaimOrig.replace(orig, dict[key]);
    else n.nodeValue = n._aaimOrig;
  }
};
