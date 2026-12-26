# 插件 UI 深度定制

Aaim 的插件可以修改界面，包括背景、配色、按钮、面板和局部布局。
实现方式有三种：CSS、`theme` 令牌、JavaScript API。

> 插件在本机以当前用户权限运行，界面脚本也能访问页面 DOM。只安装可信插件。

## 1. 声明式 UI

`plugin.json`：

```json
{
  "name": "暖色主题",
  "version": "1.0.0",
  "ui": {
    "css": "ui.css",
    "js": "ui.js",
    "html": "panel.html",
    "slot": "sidebar",
    "theme": {
      "accent": "#ff7a18",
      "bg": "#fff8f0",
      "surface": "#ffffff",
      "text": "#241b16",
      "text2": "rgba(36, 27, 22, 0.72)",
      "button_bg": "#241b16",
      "button_fg": "#ffffff",
      "radius": "14px",
      "font": "\"Noto Sans SC\", system-ui, sans-serif",
      "background": "url(https://example.com/wallpaper.jpg)"
    },
    "theme_dark": {
      "bg": "#111318",
      "surface": "#1b1e25",
      "text": "#e9edf5"
    }
  }
}
```

### 自动挂载位置 `slot`

`ui.html` 默认挂到页面底部的 `#pluginMounts`。也可以指定：

| slot | 位置 |
|---|---|
| `sidebar` | 左侧栏 |
| `topbar` | 顶部栏 |
| `chat` | 聊天主区域 |
| `messages` | 消息列表 |
| `composer` | 输入框区域 |
| `settings` | 设置弹窗内容区 |
| `body` | 页面底部挂载区 |
| 任意 CSS 选择器 | 例如 `#sidebar .side-sec` |

例子：

```json
"ui": {
  "html": "panel.html",
  "slot": "sidebar"
}
```

`panel.html` 会被插入左侧栏。侧栏是持久区域，适合放常驻面板；`messages` 会随对话重绘，
不适合放长期按钮。

## 2. 主题令牌

`theme` 会自动转换成 CSS 变量：

| JSON 键 | 影响的 CSS 变量 |
|---|---|
| `accent` | `--blue`、`--brand` |
| `button_bg` | `--btn-primary-bg` |
| `button_fg` | `--btn-primary-fg` |
| `bg` | `--bg-page` |
| `surface` | `--bg-overlay` |
| `text` | `--text`、`--text-1` |
| `text2` | `--text-2` |
| `muted` | `--muted` |
| `border` | `--border-default` |
| `radius` | `--radius` |
| `font` | `--font` |
| `mono` | `--mono` |
| `glass` | `--lg-glass` |
| `glass_strong` | `--lg-glass-strong` |
| `blur` | `--lg-blur` |
| `background` / `wallpaper` / `background_image` | 页面背景图或背景色 |

例如只改背景和主色：

```json
"theme": {
  "accent": "#e5484d",
  "bg": "#f6f2ea",
  "background": "linear-gradient(135deg, #f6f2ea, #e9eef7)"
}
```

## 3. JavaScript API

插件 JS 加载后可以直接操作页面，也可以使用 `window.AaimPlugins`。

### 事件

```js
AaimPlugins.on("turn-start", data => {
  console.log("用户发送", data.text);
});

AaimPlugins.on("tool-start", data => {
  console.log("工具开始", data.tool, data.input);
});

AaimPlugins.on("tool-end", data => {
  console.log("工具结束", data.tool, data.status);
});

AaimPlugins.on("turn-done", () => {
  console.log("回答结束");
});
```

### 挂载 HTML

```js
AaimPlugins.mount("sidebar", `
  <div class="my-card">
    <b>我的插件</b>
    <button id="my-btn">执行</button>
  </div>
`);

document.getElementById("my-btn").onclick = () => {
  AaimPlugins.toast("按钮被点击了");
};
```

`mount` 支持：

```js
AaimPlugins.mount("sidebar", html);
AaimPlugins.mount("#sidebar .side-sec", html, { position: "prepend" });
```

### 添加按钮

```js
AaimPlugins.addButton({
  slot: "composer",
  label: "总结",
  title: "总结当前对话",
  className: "primary",
  onClick: () => {
    AaimPlugins.toast("这里是插件按钮");
  }
});
```

### 注入 CSS

```js
AaimPlugins.injectCSS(`
  .my-card {
    border: 1px solid var(--border-default);
    border-radius: var(--radius);
    padding: 10px;
  }
`, "my-plugin-css");
```

### 修改变量

```js
AaimPlugins.setCSSVars({
  "--blue": "#e5484d",
  "--bg-page": "#f6f2ea",
  "--radius": "16px"
});
```

### 背景

```js
AaimPlugins.setBackground("url(https://example.com/bg.jpg)");
// 或
AaimPlugins.setBackground("linear-gradient(135deg, #fff7ed, #eef2ff)");
// 或纯色
AaimPlugins.setBackground("#f6f2ea");
```

### 查询和替换元素

```js
AaimPlugins.query("#topTitle");          // 返回 DOM
AaimPlugins.html("#welcomeSub", "你好"); // 替换内容
```

也可以直接使用原生 DOM：

```js
document.querySelectorAll(".chip").forEach(btn => {
  btn.style.borderRadius = "999px";
});
```

## 4. 推荐的深度定制方式

### 改整体配色 / 背景

优先用 `theme`；不要用 JS 全局遍历改颜色。这样暗色模式切换时更稳定。

### 加侧栏常驻面板

用 `slot: "sidebar"` + `html`，或 `AaimPlugins.mount("sidebar", ...)`。

### 在输入框旁加按钮

```js
AaimPlugins.addButton({
  slot: "composer",
  label: "格式化",
  onClick: () => AaimPlugins.toast("自定义操作")
});
```

### 改某个已有元素

```js
const title = document.getElementById("topTitle");
if (title) title.textContent = "我的 Aaim";
```

### 给所有按钮加圆角

```js
AaimPlugins.injectCSS(`
  .chip { border-radius: 999px !important; }
`, "round-buttons");
```

## 5. 生命周期与调试

- 插件 CSS/JS/HTML 在页面加载后约 350ms 自动加载；
- 在设置 → 插件里安装/启用后，会自动尝试加载；
- 停用/删除插件后，CSS/JS 已注入的内容不会自动撤销，刷新页面后彻底恢复；
- 打开开发者工具可以看 `[plugin]` 开头的错误；
- `AaimPlugins.version` 是当前插件 API 版本。

## 6. 边界

- 这是**本地 UI 扩展**，不是远程网页沙箱；插件 JS 可以访问页面数据；
- 不要加载不可信 CDN 脚本；
- 不要覆盖登录、支付、删除确认等关键流程；
- 插件导致界面异常时，先在设置里停用该插件，再刷新页面。
