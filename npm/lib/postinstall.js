#!/usr/bin/env node
/*
 * npm 安装后：Linux 直接把随包的 deb 解包到 ~/.local/share/aaim，
 * 不要求 sudo；Windows 不在这里静默装 MSI（UAC/杀软不可控），
 * 只提示用户运行 `aaim install --msi <url>` 或使用官方安装包。
 */
const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const { linuxInstallRoot, linuxLauncher } = require('./paths');

function log(msg) { console.log('[aaim] ' + msg); }

function run(cmd, args) {
  return cp.spawnSync(cmd, args, { stdio: 'inherit' });
}

function linuxInstall() {
  if (process.platform !== 'linux') return;
  if (process.env.AAIM_SKIP_POSTINSTALL === '1') {
    log('跳过自动安装（AAIM_SKIP_POSTINSTALL=1）');
    return;
  }
  const version = require('../package.json').version;
  let deb = path.join(__dirname, '..', 'vendor', 'aaim_' + version + '_amd64.deb');
  if (!fs.existsSync(deb)) {
    try {
      const dir = path.join(__dirname, '..', 'vendor');
      const files = fs.readdirSync(dir).filter(f => /^aaim_.*_amd64\.deb$/.test(f)).sort();
      deb = files.length ? path.join(dir, files[files.length - 1]) : deb;
    } catch (e) { }
  }
  if (!fs.existsSync(deb)) {
    log('未找到随包 deb，跳过自动安装');
    return;
  }
  const root = linuxInstallRoot();
  fs.mkdirSync(root, { recursive: true });
  log('解包到 ' + root);
  const r = run('dpkg-deb', ['-x', deb, root]);
  if (r.status !== 0) {
    log('dpkg-deb 解包失败；请确认系统有 dpkg-deb，或手动安装 deb。');
    return;
  }
  const launcher = linuxLauncher();
  try { fs.chmodSync(launcher, 0o755); } catch (e) {}
  const binDir = path.join(require('os').homedir(), '.local', 'bin');
  fs.mkdirSync(binDir, { recursive: true });
  const shim = path.join(binDir, 'aaim');
  try {
    fs.writeFileSync(shim, '#!/bin/sh\nexec "' + launcher + '" "$@"\n', { mode: 0o755 });
    log('命令已创建: ' + shim + '（确保 ~/.local/bin 在 PATH 中）');
  } catch (e) {
    log('创建命令失败: ' + e.message);
  }
  log('安装完成，运行: aaim');
}

function windowsHint() {
  if (process.platform !== 'win32') return;
  log('Windows 端需要 MSI 安装包或便携包。');
  log('可运行: aaim install --msi <下载地址>');
}

try {
  if (process.platform === 'linux') linuxInstall();
  else windowsHint();
} catch (e) {
  console.error('[aaim] postinstall:', e.message);
  // 不让 npm install 因为可选安装失败而整体失败
  process.exit(0);
}
