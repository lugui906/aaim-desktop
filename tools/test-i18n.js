// 多语言回归测试：验证 i18n.js 能读取 app.js 的 `let config` 词法全局（不是 window.config）。
const fs = require('fs');
const assert = require('node:assert/strict');
const vm = require('vm');
const path = require('path');
const src = fs.readFileSync(path.join(__dirname, '..', 'src/main/resources/web/i18n.js'), 'utf8');
const ctx = vm.createContext({
  window: {},
  document: { documentElement: {}, querySelectorAll: () => [], getElementById: () => null, body: {} },
  NodeFilter: { SHOW_TEXT: 4 },
});
// 模拟 app.js：let config 为词法全局，不挂到 window 上
vm.runInContext('let config = { ui_lang: "zh" };', ctx);
vm.runInContext(src, ctx);
const expect = {
  zh: ['常用', '各功能模型', '对话标题生成'],
  en: ['Common', 'Per-feature models', 'Chat title'],
  ja: ['よく使う', '機能別モデル', '会話タイトル'],
  fr: ['Commun', 'Modèles par fonction', 'Titre de conversation'],
  es: ['Común', 'Modelos por función', 'Título del chat'],
};
for (const [lang, labels] of Object.entries(expect)) {
  vm.runInContext(`config.ui_lang = ${JSON.stringify(lang)};`, ctx);
  const actual = ['tab.common', 'feat.heading', 'feat.title'].map(key => ctx.window.t(key));
  assert.deepEqual(actual, labels, lang);
}
vm.runInContext('config.ui_lang = "constructor";', ctx);
assert.equal(ctx.window.uiLang(), 'zh');
assert.equal(ctx.window.t('constructor'), 'constructor');
vm.runInContext('config.ui_lang = " EN ";', ctx);
ctx.window.AAIM_I18N.zh['test.onlyZh'] = '中文回退';
ctx.window.AAIM_I18N_EXTRA.en['tab.common'] = 'Override';
assert.equal(ctx.window.t('tab.common'), 'Override');
assert.equal(ctx.window.t('test.onlyZh'), '中文回退');
assert.equal(ctx.window.t('test.missing'), 'test.missing');
console.log('i18n test: 5 languages, overrides and fallbacks OK');
