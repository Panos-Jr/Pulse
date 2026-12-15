// End-to-end check: launches the real app on a virtual display and drives it like a user.
import { _electron as electron } from 'playwright-core';
import fs from 'node:fs';
const DATA = '/tmp/ptest/data'; const SHOTS = '/tmp/shots';
fs.rmSync(DATA, { recursive: true, force: true }); fs.mkdirSync(DATA, { recursive: true });
fs.writeFileSync(`${DATA}/library.json`, JSON.stringify({ settings: { musicDir: '/tmp/ptest/music', closeToTray: false } }));
const log = (...a) => console.log('•', ...a);
const app = await electron.launch({ args: ['.', '--no-sandbox'], env: { ...process.env, PULSE_USER_DATA: DATA } });
const errors = [];
const win = await app.firstWindow();
win.on('console', (m) => { if (m.type() === 'error') errors.push(m.text()); });
win.on('pageerror', (e) => errors.push(`PAGEERROR ${e.message}`));
await win.waitForSelector('.row', { timeout: 20000 });
await win.waitForTimeout(1500);
const shot = (n, w = win) => w.screenshot({ path: `${SHOTS}/${n}.png` });
const P = (fn, arg) => win.evaluate(fn, arg);

log('library rows:', await win.locator('.row').count());
await shot('01-library');

// play the song that has a .lrc
await win.locator('.row', { hasText: 'Neon Skyline' }).dblclick();
await win.waitForTimeout(2500);
const play = await P(() => { const p = window.__pulse.player; const d = new Uint8Array(1024); p.analyser?.getByteFrequencyData(d); return { t: p.audio.currentTime, paused: p.audio.paused, energy: d.reduce((a, b) => a + b, 0), err: p.error, title: p.track?.title }; });
log('playing:', JSON.stringify(play));
await P(() => window.__pulse.player.seek(14));
await win.waitForTimeout(1200);
log('after seek to 14s:', await P(() => window.__pulse.player.audio.currentTime.toFixed(1)));
log('lyrics lines loaded:', await P(() => window.__pulse.A.lyrics.lines.length));
await win.keyboard.press('l');
await win.waitForTimeout(1500);
log('active lyric line:', await win.locator('.lyrics p.on').textContent().catch(() => null));
await shot('02-nowplaying');
await win.keyboard.press('Escape');

// import a folder (as drag & drop / picker would)
const added = await P(() => window.pulse.call('import:paths', ['/tmp/ptest/import']));
await win.waitForTimeout(800);
const imported = await P(() => window.__pulse.A.lib.tracks.filter((t) => t.origin === 'import').map((t) => `${t.title} | ${t.artist} | art:${!!t.art}`));
log('imported:', added.length, JSON.stringify(imported));

// playlist
await P(async () => { const ids = window.__pulse.A.lib.tracks.slice(0, 3).map((t) => t.id); const p = await window.pulse.call('playlist:create', 'Road Trip', ids); return p.id; });
await win.waitForTimeout(500);
await win.locator('.nav', { hasText: 'Road Trip' }).click();
await win.waitForTimeout(600);
log('playlist rows:', await win.locator('.row').count());
await shot('03-playlist');

// context menu
await win.locator('.row').first().click({ button: 'right' });
await win.waitForTimeout(300);
await shot('04-context-menu');
await win.keyboard.press('Escape');

// EQ popover
await win.locator('button[title^="Equalizer"]').click();
await win.waitForTimeout(400);
await shot('05-eq');
await win.keyboard.press('Escape');

// command palette
await win.keyboard.press('Control+K');
await win.keyboard.type('glass');
await win.waitForTimeout(400);
await shot('06-palette');
await win.keyboard.press('Escape');

// online search (SoundCloud — YouTube rate-limits this test machine)
await win.locator('.nav', { hasText: 'Search online' }).click();
await win.locator('.chip', { hasText: 'SoundCloud' }).click();
await win.locator('.paste-box input').fill('lofi hip hop beat free download');
await win.keyboard.press('Enter');
await win.waitForSelector('.hit', { timeout: 90000 }).catch(() => {});
log('search hits:', await win.locator('.hit').count(), '| engine:', await P(() => window.pulse.call('app:info').then((i) => i.engine)));
await shot('07-search');

// download one result
const btn = win.locator('.hit button', { hasText: 'Download' }).first();
const label = await win.locator('.hit').first().locator('.ellipsis').first().textContent();
await btn.click();
log('downloading:', label);
await win.locator('.nav', { hasText: 'Downloads' }).click();
await win.waitForTimeout(1500);
await shot('08-downloading');
const final = await win.waitForFunction(() => { const d = window.__pulse.A.downloads[0]; return d && ['done', 'failed'].includes(d.state) && d; }, null, { timeout: 180000 }).then((h) => h.jsonValue()).catch(() => null);
log('download result:', final && `${final.state} — ${final.status} ${final.error || ''}`);
await win.waitForTimeout(4000);
log('music folder:', fs.readdirSync('/tmp/ptest/music').join(' | '));

// mini player + desktop lyrics
await win.locator('.nav', { hasText: 'Library' }).click();
await P(() => window.__pulse.player.playList([window.__pulse.A.lib.tracks.find((t) => t.title === 'Neon Skyline').id]));
await win.waitForTimeout(1500);
await P(() => window.pulse.call('win:overlay', true));
await win.waitForTimeout(2500);
for (const w of app.windows()) { const u = w.url(); if (u.includes('overlay')) await shot('10-overlay', w); }
await P(() => window.pulse.call('win:mini', true));
await win.waitForTimeout(2000);
for (const w of app.windows()) { const u = w.url(); if (u.includes('mini')) await shot('11-mini', w); }
await P(() => window.pulse.call('win:mini', false));
await win.waitForTimeout(800);
await win.locator('.nav', { hasText: 'Insights' }).click(); await win.waitForTimeout(500); await shot('12-insights');
await win.locator('.nav', { hasText: 'Settings' }).click(); await win.waitForTimeout(500); await shot('13-settings');
await win.locator('.nav', { hasText: 'Library' }).click(); await win.waitForTimeout(500); await shot('14-library-after');

log('lrc files:', fs.readdirSync('/tmp/ptest/music').filter((f) => f.endsWith('.lrc')).join(' | '));
log('console errors:', errors.length ? errors.join('\n   ') : 'none');
await app.close();
