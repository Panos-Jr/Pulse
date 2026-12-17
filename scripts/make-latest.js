#!/usr/bin/env node
// Writes latest.json for a release: version, notes (from CHANGELOG.md), and each file's URL, size and SHA-256.
// Every Pulse app checks https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json for updates.
//   node scripts/make-latest.js <artifacts dir> <tag>   (e.g. artifacts v1.3.0)
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

const [dir, tag] = process.argv.slice(2);
if (!dir || !tag) { console.error('usage: make-latest.js <dir> <tag>'); process.exit(2); }
const version = tag.replace(/^v/, '');
const REPO = 'https://github.com/Panos-Jr/Pulse';

// which file is which (names come from electron-builder, the Android rename step and the iOS script)
const PATTERNS = {
  'windows-setup': /^Pulse-Setup-.*\.exe$/, 'windows-zip': /-win-x64\.zip$/,
  'mac-dmg': /-universal\.dmg$/, 'mac-zip': /-universal(-mac)?\.zip$/,
  'linux-appimage': /\.AppImage$/, 'linux-deb': /\.deb$/,
  'android-arm64-v8a': /arm64-v8a\.apk$/, 'android-armeabi-v7a': /armeabi-v7a\.apk$/, 'android-x86_64': /android-x86_64\.apk$/,
  'ios-ipa': /\.ipa$/,
};

/** The "## <version>" section of CHANGELOG.md, without its heading. */
function notesFor(v) {
  const file = path.join(__dirname, '..', 'CHANGELOG.md');
  if (!fs.existsSync(file)) return '';
  const lines = fs.readFileSync(file, 'utf8').split('\n');
  const start = lines.findIndex((l) => new RegExp(`^##\\s+\\[?v?${v.replace(/\./g, '\\.')}\\]?(\\s|$)`).test(l));
  if (start < 0) return '';
  const end = lines.findIndex((l, i) => i > start && /^##\s/.test(l));
  return lines.slice(start + 1, end < 0 ? undefined : end).join('\n').trim();
}

const files = fs.readdirSync(dir).filter((f) => fs.statSync(path.join(dir, f)).isFile() && f !== 'latest.json');
const assets = {};
for (const [key, re] of Object.entries(PATTERNS)) {
  const f = files.find((n) => re.test(n));
  if (!f) continue;
  const buf = fs.readFileSync(path.join(dir, f));
  assets[key] = { name: f, url: `${REPO}/releases/download/${tag}/${encodeURIComponent(f)}`, size: buf.length, sha256: crypto.createHash('sha256').update(buf).digest('hex') };
}
const latest = { app: 'pulse', version, tag, date: new Date().toISOString(), page: `${REPO}/releases/tag/${tag}`, notes: notesFor(version), assets };
fs.writeFileSync(path.join(dir, 'latest.json'), JSON.stringify(latest, null, 2) + '\n');
console.log(`latest.json: ${version}, ${Object.keys(assets).length} files (${Object.keys(assets).join(', ')})`);
if (process.env.GITHUB_OUTPUT) fs.appendFileSync(process.env.GITHUB_OUTPUT, `notes<<__END__\n${latest.notes}\n__END__\n`);
