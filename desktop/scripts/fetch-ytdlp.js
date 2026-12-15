// Downloads the standalone yt-dlp for each target into vendor/<os>/ so it ships inside the app
// (the app copies it to its data folder on first run, where it can update itself).
const fs = require('node:fs');
const path = require('node:path');
const TARGETS = { linux: 'yt-dlp_linux', win: 'yt-dlp.exe', mac: 'yt-dlp_macos' };
const wanted = process.argv.slice(2).length ? process.argv.slice(2) : Object.keys(TARGETS);
(async () => {
  for (const os of wanted) {
    const asset = TARGETS[os];
    const dest = path.join(__dirname, '..', 'vendor', os, asset);
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    const res = await fetch(`https://github.com/yt-dlp/yt-dlp/releases/latest/download/${asset}`);
    if (!res.ok) throw new Error(`${asset}: HTTP ${res.status}`);
    fs.writeFileSync(dest, Buffer.from(await res.arrayBuffer()));
    fs.chmodSync(dest, 0o755);
    console.log(`✓ ${os}: ${asset} (${(fs.statSync(dest).size / 1e6).toFixed(1)} MB)`);
  }
})().catch((e) => { console.error(e.message); process.exit(1); });
