// 多语言回归测试：验证 i18n.js 能读取 app.js 的 `let config` 词法全局（不是 window.config）。
const fs = require('fs');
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
const expect = { zh: '常用', en: 'Common', ja: 'よく使う', fr: 'Commun', es: 'Común' };
for (const [lang, label] of Object.entries(expect)) {
  vm.runInContext(`config.ui_lang = ${JSON.stringify(lang)};`, ctx);
  const got = vm.runInContext('window.t("tab.common")', ctx);
  if (got !== label) throw new Error(`i18n fail ${lang}: got ${got}, want ${label}`);
}
console.log('i18n test: 5 languages OK');
