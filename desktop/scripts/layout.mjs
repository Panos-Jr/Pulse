// Layout check: opens the full-screen player at many window sizes, with and without lyrics,
// and fails if any block overlaps another or leaves the window. `xvfb-run node scripts/layout.mjs`
import { _electron as electron } from 'playwright-core';
import fs from 'node:fs';
const DATA = '/tmp/ptest/layout'; const SHOTS = process.env.SHOTS || '/tmp/shots/layout';
fs.rmSync(DATA, { recursive: true, force: true }); fs.mkdirSync(DATA, { recursive: true }); fs.mkdirSync(SHOTS, { recursive: true });
// two generated songs: one with synced lyrics, one with a very long title and none
const MUSIC = `${DATA}-music`;
fs.rmSync(MUSIC, { recursive: true, force: true }); fs.mkdirSync(MUSIC, { recursive: true });
function wav(file, secs, freq) {
  const rate = 22050, n = rate * secs, b = Buffer.alloc(44 + n * 2);
  b.write('RIFF', 0); b.writeUInt32LE(36 + n * 2, 4); b.write('WAVEfmt ', 8); b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22);
  b.writeUInt32LE(rate, 24); b.writeUInt32LE(rate * 2, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34); b.write('data', 36); b.writeUInt32LE(n * 2, 40);
  for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(Math.sin(2 * Math.PI * freq * i / rate) * 5000), 44 + i * 2);
  fs.writeFileSync(`${MUSIC}/${file}`, b);
}
wav('Aurora Lane - Neon Skyline.wav', 40, 440);
fs.writeFileSync(`${MUSIC}/Aurora Lane - Neon Skyline.lrc`, ['First line of the song', 'Second line rolls in', 'Third line, getting louder', 'Here comes the hook', 'And again, one more time', 'Fading out slowly'].map((l, i) => `[00:${String(2 + i * 4).padStart(2, '0')}.00]${l}`).join('\n'));
wav('Scandinavianz - Bicycles Lofi Hip Hop Piano Music Instrumental Beat ~ FREE [ Happy - Travel - Vlog ].wav', 30, 330);
fs.writeFileSync(`${DATA}/library.json`, JSON.stringify({ settings: { musicDir: MUSIC, closeToTray: false, autoLyrics: false } }));
const app = await electron.launch({ args: ['.', '--no-sandbox'], env: { ...process.env, PULSE_USER_DATA: DATA } });
const win = await app.firstWindow();
await win.waitForSelector('.row', { timeout: 20000 });
await win.waitForTimeout(1200);

// every screen must render without a script error (one error freezes the whole window)
const pageErrors = [];
win.on('pageerror', (e) => pageErrors.push(e.message));
for (const name of ['Search online', 'Downloads', 'Liked songs', 'Recently added', 'Most played', 'Insights', 'Settings', 'Library']) {
  await win.locator('aside, .sidebar, nav').getByText(name, { exact: true }).first().click();
  await win.waitForTimeout(400);
  if (await win.getByText('This page hit a problem').count()) pageErrors.push(await win.locator('main .dim').first().innerText());
  if (pageErrors.length) { console.log('✗ screen', name, pageErrors.join('; ')); process.exit(1); }
  console.log('✓ screen', name);
}

const SIZES = [[1920, 1080], [1917, 1020], [1536, 864], [1366, 768], [1280, 720], [1440, 600], [1024, 768], [900, 700], [800, 600], [1600, 1200]];
const BLOCKS = ['.np .bigart', '.np .titles', '.np .lyrics-wrap .nolyr > div', '.np .lyrics-wrap .lyrics', '.np .bottom .seek', '.np .bottom .controls'];
let bad = 0;
for (const song of ['Neon Skyline', 'Bicycles']) {
  await win.locator('.row', { hasText: song }).first().dblclick();
  await win.waitForTimeout(1500);
  if (!(await win.locator('.np').count())) { await win.locator('body').click({ position: { x: 5, y: 300 } }).catch(() => {}); await win.keyboard.press('l'); }
  await win.waitForSelector('.np');
  for (const [w, h] of SIZES) {
    await app.evaluate(({ BrowserWindow }, [w, h]) => { const b = BrowserWindow.getAllWindows()[0]; b.unmaximize(); b.setContentSize(w, h); }, [w, h]);
    await win.waitForTimeout(700);
    const r = await win.evaluate((sels) => sels.map((s) => { const e = document.querySelector(s); if (!e) return null; const b = e.getBoundingClientRect(); return b.width && b.height ? { s, x: b.left, y: b.top, r: b.right, b: b.bottom } : null; }).filter(Boolean), BLOCKS);
    const vw = await win.evaluate(() => [innerWidth, innerHeight]);
    const issues = [];
    for (const a of r) if (a.x < -1 || a.y < -1 || a.r > vw[0] + 1 || a.b > vw[1] + 1) issues.push(`${a.s} outside window`);
    for (let i = 0; i < r.length; i++) for (let j = i + 1; j < r.length; j++) {
      const a = r[i], b = r[j];
      // the lyrics list is meant to sit beside the art; only boxes that really intersect count
      if (a.x < b.r - 1 && b.x < a.r - 1 && a.y < b.b - 1 && b.y < a.b - 1) issues.push(`${a.s} overlaps ${b.s}`);
    }
    const tag = `${song.split(' ')[0]}-${w}x${h}`;
    if (issues.length) { bad++; console.log('✗', tag, issues.join('; ')); await win.screenshot({ path: `${SHOTS}/${tag}.png` }); }
    else { console.log('✓', tag); if (process.env.ALL) await win.screenshot({ path: `${SHOTS}/${tag}.png` }); }
  }
  await win.keyboard.press('Escape');
}
await app.close();
if (pageErrors.length) { bad++; console.log('✗ script errors:', pageErrors.join('; ')); }
console.log(bad ? `${bad} layouts broken` : 'all layouts clean');
process.exit(bad ? 1 : 0);
