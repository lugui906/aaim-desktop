const os = require('os');
const path = require('path');
const fs = require('fs');

function homeDir() {
  return os.homedir();
}

function linuxInstallRoot() {
  return process.env.AAIM_INSTALL_DIR || path.join(homeDir(), '.local', 'share', 'aaim');
}

function linuxLauncher() {
  return path.join(linuxInstallRoot(), 'opt', 'aaim', 'aaim');
}

function windowsCandidates() {
  const local = process.env.LOCALAPPDATA || path.join(homeDir(), 'AppData', 'Local');
  const pf = process.env.ProgramFiles || 'C:\\Program Files';
  const pf86 = process.env['ProgramFiles(x86)'] || 'C:\\Program Files (x86)';
  return [
    process.env.AAIM_EXE,
    path.join(local, 'Programs', 'Aaim', 'Aaim.exe'),
    path.join(local, 'Programs', 'Aaim', 'aaim.exe'),
    path.join(pf, 'Aaim', 'Aaim.exe'),
    path.join(pf86, 'Aaim', 'Aaim.exe'),
  ].filter(Boolean);
}

function existingExecutable() {
  if (process.platform === 'win32') {
    for (const p of windowsCandidates()) {
      if (p && fs.existsSync(p)) return p;
    }
    return null;
  }
  if (process.platform === 'linux') {
    if (fs.existsSync('/opt/aaim/aaim')) return '/opt/aaim/aaim';
    if (fs.existsSync(linuxLauncher())) return linuxLauncher();
  }
  return null;
}

module.exports = {
  homeDir,
  linuxInstallRoot,
  linuxLauncher,
  windowsCandidates,
  existingExecutable,
};
