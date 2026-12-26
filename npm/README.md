# Aaim npm 安装器

> 文档导航见 [`../README.md`](../README.md)；变更记录见 [`../CHANGELOG.md`](../CHANGELOG.md)。

Aaim 是一个本地运行的桌面 AI Agent：可以用命令行、文件、网页、Office 和屏幕控制完成任务，
也支持本地插件、长期记忆、历史会话和成本控制。

这个 npm 包**不是纯 JS 实现**，而是 Aaim 桌面版的下载器 + 启动器：

- **Linux**：安装时把随包 `.deb` 解包到用户目录，不需要 sudo；
- **Windows**：不静默安装 MSI，避免 UAC / 杀软不可控，按提示执行 `aaim install --msi <url>`。

## 安装

要求 Node.js 16+。

```bash
npm install -g aaim
```

安装完成后：

```bash
aaim                 # 打开 Aaim
aaim --no-browser    # 只启动服务
aaim --doctor        # 检查运行环境
aaim --version       # 查看版本
```

Linux 上如果没有把 `~/.local/bin` 放进 `PATH`：

```bash
export PATH="$HOME/.local/bin:$PATH"
```

可以把这一行加进 `~/.bashrc` 或 `~/.zshrc`。

## Linux 安装位置

默认：

```text
~/.local/share/aaim/opt/aaim/       解包后的 Aaim（含自带 JRE）
~/.local/share/aaim/opt/aaim/aaim   启动器
~/.local/bin/aaim                   命令软链接
```

可通过环境变量改变安装根目录：

```bash
AAIM_INSTALL_DIR="$HOME/Applications/aaim" npm install -g aaim
```

不执行自动解包：

```bash
AAIM_SKIP_POSTINSTALL=1 npm install -g aaim
```

之后手动安装：

```bash
aaim install
```

`aaim install` 使用系统里的 `dpkg-deb` 解包；Ubuntu / Debian 默认自带。
如果系统没有 `dpkg-deb`，请改用发行版包管理器安装 `.deb`。

## Windows

npm 只负责下载和拉起安装器，不做静默安装：

```powershell
aaim install --msi https://example.com/aaim-<版本>-x64.msi
```

也可以直接使用官方 MSI 或便携包。安装后 Windows 版通常位于：

```text
%LOCALAPPDATA%\Programs\Aaim\
```

配置和用户数据在：

```text
%USERPROFILE%\.aaim\
```

## 常用命令

```text
aaim                     打开 Aaim
aaim install              Linux：解包随包 deb 并创建命令
aaim install --msi URL    Windows：下载并启动 MSI 安装
aaim doctor               显示安装位置和平台信息
aaim uninstall            Linux：删除用户目录安装与命令
aaim --version            查看版本
```

## 升级

```bash
npm update -g aaim
```

npm 包升级会重新解包随包的 Aaim 版本；`~/.aaim` 下的配置、历史、记忆和插件保留。

## 卸载

```bash
aaim uninstall
npm uninstall -g aaim
```

`aaim uninstall` 只删除 npm 解包安装的目录和 `~/.local/bin/aaim`，
**不会删除** `~/.aaim` 中的用户数据。

## 和系统 deb 的关系

- 用 `apt install ./aaim_<version>_amd64.deb` 安装的是系统级版本，位置在 `/opt/aaim`；
- 用 npm 安装的是用户级版本，位置在 `~/.local/share/aaim`，不需要 sudo；
- 启动时会优先使用 `/opt/aaim/aaim`，其次才是 npm 的用户目录版本；
- 两者共用 `~/.aaim` 配置和历史。

如果同时装了两个版本，建议只保留一个，避免版本不一致。

## 常见问题

| 现象 | 处理 |
|---|---|
| `aaim: command not found` | 把 `~/.local/bin` 加入 PATH，或执行 `hash -r` |
| `dpkg-deb 解包失败` | 确认系统有 `dpkg-deb`；或改用 `.deb` 安装 |
| Windows 安装被 UAC 拦截 | 在弹出的安装器中确认；npm 不会绕过 UAC |
| 启动后端口被占用 | 关闭已有 Aaim 进程，或查看 `~/.aaim/server.log` |
| 想查看版本 | `aaim --version` 或 `npm ls -g aaim` |
| 升级后仍是旧版本 | 执行 `npm update -g aaim`，再运行 `aaim --version` |

## 数据目录

```text
~/.aaim/config.json       配置
~/.aaim/history/          历史对话（index.json + sessions/<id>.json）
~/.aaim/memory.md         长期记忆
~/.aaim/plugins/          本地插件
~/.aaim/server.log        服务日志
```

卸载 npm 包不会自动删除这些数据。
