#!/usr/bin/env node
const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const { existingExecutable, linuxLauncher, linuxInstallRoot } = require('../lib/paths');
const PKG_VERSION = require('../package.json').version;

function vendorDeb() {
  const dir = path.join(__dirname, '..', 'vendor');
  const expected = path.join(dir, 'aaim_' + PKG_VERSION + '_amd64.deb');
  if (fs.existsSync(expected)) return expected;
  try {
    const files = fs.readdirSync(dir).filter(f => /^aaim_.*_amd64\.deb$/.test(f)).sort();
    if (files.length) return path.join(dir, files[files.length - 1]);
  } catch (e) { }
  return null;
}

function usage() {
  console.log(`Aaim  ${PKG_VERSION}

桌面 AI Agent 的安装器 / 启动器。

用法:
  aaim                    打开 Aaim
  aaim install            Linux: 解包随包 deb 到 ~/.local/share/aaim
  aaim install --msi URL  Windows: 下载并启动 MSI 安装
  aaim doctor             显示平台、版本和安装位置
  aaim uninstall          Linux: 删除用户目录安装（保留 ~/.aaim 数据）
  aaim --version          查看版本

文档: https://www.npmjs.com/package/aaim
`);
}

function launch() {
  const exe = existingExecutable();
  if (!exe) {
    console.error('[aaim] 未找到已安装的 Aaim。Linux 先运行 `aaim install`；Windows 请先安装 MSI。');
    process.exit(1);
  }
  const args = process.argv.slice(2);
  const child = cp.spawn(exe, args, { detached: true, stdio: 'ignore' });
  child.unref();
  console.log('[aaim] 已启动: ' + exe);
}

function linuxInstall() {
  if (process.platform !== 'linux') {
    console.error('该命令只适用于 Linux');
    process.exit(1);
  }
  const deb = vendorDeb();
  if (!deb || !fs.existsSync(deb)) {
    console.error('找不到随包 deb；请重新安装 npm 包，或改用系统 .deb 安装。');
    process.exit(1);
  }
  const root = linuxInstallRoot();
  fs.mkdirSync(root, { recursive: true });
  const r = cp.spawnSync('dpkg-deb', ['-x', deb, root], { stdio: 'inherit' });
  if (r.status !== 0) process.exit(r.status || 1);
  const launcher = linuxLauncher();
  try { fs.chmodSync(launcher, 0o755); } catch (e) {}
  const binDir = path.join(require('os').homedir(), '.local', 'bin');
  fs.mkdirSync(binDir, { recursive: true });
  fs.writeFileSync(path.join(binDir, 'aaim'), '#!/bin/sh\nexec "' + launcher + '" "$@"\n', { mode: 0o755 });
  console.log('[aaim] 安装完成: ' + launcher);
  console.log('[aaim] 确保 ~/.local/bin 在 PATH: export PATH="$HOME/.local/bin:$PATH"');
}

function installMsi(url) {
  if (process.platform !== 'win32') {
    console.error('--msi 只在 Windows 上使用');
    process.exit(1);
  }
  if (!url) {
    console.error('用法: aaim install --msi <url>');
    process.exit(1);
  }
  const out = path.join(require('os').tmpdir(), 'aaim-setup.msi');
  console.log('[aaim] 下载 ' + url);
  const ps = `$ProgressPreference='SilentlyContinue'; Invoke-WebRequest -Uri '${url}' -OutFile '${out}'; Start-Process msiexec.exe -ArgumentList '/i','${out}' -Wait`;
  const r = cp.spawnSync('powershell.exe', ['-NoProfile', '-Command', ps], { stdio: 'inherit' });
  process.exit(r.status || 0);
}

const cmd = process.argv[2];
if (!cmd || cmd === 'open' || cmd === 'start') launch();
else if (cmd === 'install') {
  if (process.argv[3] === '--msi') installMsi(process.argv[4]);
  else linuxInstall();
} else if (cmd === 'doctor') {
  console.log('version:', PKG_VERSION);
  console.log('platform:', process.platform, process.arch);
  console.log('installed:', existingExecutable() || '(未安装)');
  console.log('linux root:', linuxInstallRoot());
  console.log('linux launcher:', linuxLauncher());
} else if (cmd === 'uninstall') {
  if (process.platform !== 'linux') { console.error('只支持 Linux 自解包安装'); process.exit(1); }
  fs.rmSync(linuxInstallRoot(), { recursive: true, force: true });
  try { fs.unlinkSync(path.join(require('os').homedir(), '.local', 'bin', 'aaim')); } catch (e) {}
  console.log('[aaim] 已删除用户目录安装。');
} else if (cmd === '--version' || cmd === '-v') {
  console.log(PKG_VERSION);
} else {
  usage();
}
