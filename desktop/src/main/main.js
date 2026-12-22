'use strict';
const {
  app, BrowserWindow, ipcMain, protocol, Tray, Menu, nativeImage, dialog, shell, screen, globalShortcut,
} = require('electron');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { Readable } = require('node:stream');
const P = require('./parse');
const { Store, norm } = require('./store');
const S = require('./syncCore');
const { Peers } = require('./peers');
const { Engine } = require('./engine');
const { Lyrics } = require('./lyrics');
const { Artwork } = require('./artwork');
const { Updater } = require('./updater');
const { Importer } = require('./importer');
const { Downloader, search } = require('./downloader');
const { SyncServer } = require('./sync');

protocol.registerSchemesAsPrivileged([{
  scheme: 'pulse',
  privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true },
}]);

if (process.env.PULSE_USER_DATA) app.setPath('userData', process.env.PULSE_USER_DATA);   // used by tests
if (!app.requestSingleInstanceLock()) app.quit();

const MAC = process.platform === 'darwin';
const R = (...p) => path.join(__dirname, '..', ...p);
const ICON = path.join(__dirname, '..', '..', 'build', 'icon.png');
let store, engine, lyrics, artwork, importer, downloader, sync, updater, peers;
let main = null; let mini = null; let overlay = null; let tray = null;
let quitting = false;
let player = { title: '', artist: '', playing: false, line: '', next: '' };

// ── Broadcast to every window ─────────────────────────────────
const windows = () => [main, mini, overlay].filter((w) => w && !w.isDestroyed());
const send = (ch, payload) => windows().forEach((w) => w.webContents.send(ch, payload));
let stateTimer = null;
const pushState = () => { clearTimeout(stateTimer); stateTimer = setTimeout(() => send('state', store.publicState()), 120); };

// ── Media + art over pulse:// (range requests so seeking works, CORS so the visualizer can read audio)
async function serveFile(file, req) {
  let st; try { st = await fsp.stat(file); } catch { return new Response('Not found', { status: 404 }); }
  const size = st.size;
  const headers = { 'Content-Type': P.mime(P.ext(file)), 'Accept-Ranges': 'bytes', 'Access-Control-Allow-Origin': '*' };
  const range = /bytes=(\d*)-(\d*)/.exec(req.headers.get('range') || '');
  if (range && (range[1] || range[2])) {
    let start = range[1] ? +range[1] : Math.max(0, size - +range[2]);
    const end = range[1] && range[2] ? Math.min(+range[2], size - 1) : size - 1;
    if (start >= size) return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${size}` } });
    return new Response(Readable.toWeb(fs.createReadStream(file, { start, end })), {
      status: 206, headers: { ...headers, 'Content-Range': `bytes ${start}-${end}/${size}`, 'Content-Length': String(end - start + 1) },
    });
  }
  return new Response(Readable.toWeb(fs.createReadStream(file)), { status: 200, headers: { ...headers, 'Content-Length': String(size) } });
}
function handleProtocol(req) {
  const u = new URL(req.url);
  const id = decodeURIComponent(u.pathname.slice(1));
  const t = store.track(id);
  if (u.hostname === 'media' && t?.path) return serveFile(t.path, req);
  if (u.hostname === 'art' && t?.art) return serveFile(t.art, req);
  return new Response('Not found', { status: 404 });
}

// ── Windows ──────────────────────────────────────────────────
function webPrefs() {
  return { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, sandbox: true, backgroundThrottling: false };
}
function createMain() {
  const s = store.settings.window;
  main = new BrowserWindow({
    width: 1280, height: 820, minWidth: 940, minHeight: 620, ...(s.bounds || {}),
    show: false, backgroundColor: '#0b0b0f', title: 'Pulse', icon: ICON,
    frame: MAC, titleBarStyle: MAC ? 'hiddenInset' : undefined, trafficLightPosition: { x: 16, y: 18 },
    webPreferences: webPrefs(),
  });
  if (s.maximized) main.maximize();
  main.loadFile(R('renderer', 'index.html'));
  main.once('ready-to-show', () => { if (!process.argv.includes('--hidden')) main.show(); });
  const saveBounds = () => { if (!main.isMaximized() && !main.isMinimized()) store.setSettings({ window: { bounds: main.getBounds(), maximized: false } }); };
  main.on('resize', saveBounds); main.on('move', saveBounds);
  main.on('maximize', () => { store.setSettings({ window: { ...store.settings.window, maximized: true } }); send('win:maximized', true); });
  main.on('unmaximize', () => { store.setSettings({ window: { ...store.settings.window, maximized: false } }); send('win:maximized', false); });
  main.on('close', (e) => {
    if (!quitting && store.settings.closeToTray && tray) { e.preventDefault(); main.hide(); }
  });
  main.on('closed', () => { main = null; if (!quitting) app.quit(); });
  main.webContents.setWindowOpenHandler(({ url }) => { if (/^https?:/.test(url)) shell.openExternal(url); return { action: 'deny' }; });
}

function toggleMini(force) {
  const show = force ?? !(mini && mini.isVisible());
  if (show) {
    if (!mini) {
      const wa = screen.getPrimaryDisplay().workArea;
      const b = store.settings.mini.bounds || { x: wa.x + wa.width - 380, y: wa.y + wa.height - 150, width: 360, height: 118 };
      mini = new BrowserWindow({
        ...b, width: 360, height: 118, frame: false, resizable: false, alwaysOnTop: true, skipTaskbar: false,
        maximizable: false, fullscreenable: false, backgroundColor: '#15151c', title: 'Pulse mini', icon: ICON, show: false,
        webPreferences: webPrefs(),
      });
      mini.loadFile(R('renderer', 'mini.html'));
      mini.once('ready-to-show', () => mini.show());
      mini.on('moved', () => store.setSettings({ mini: { bounds: mini.getBounds() } }));
      mini.on('closed', () => { mini = null; });
    } else mini.show();
    main?.hide();
  } else {
    mini?.close();
    main?.show(); main?.focus();
  }
  updateTray();
}

function toggleOverlay(force) {
  const show = force ?? !(overlay && overlay.isVisible());
  if (show && !overlay) {
    const wa = screen.getPrimaryDisplay().workArea;
    const b = store.settings.overlay.bounds || { x: wa.x + Math.round(wa.width / 2 - 450), y: wa.y + wa.height - 200, width: 900, height: 170 };
    overlay = new BrowserWindow({
      ...b, frame: false, transparent: true, alwaysOnTop: true, skipTaskbar: true, resizable: true, hasShadow: false,
      focusable: true, backgroundColor: '#00000000', title: 'Pulse lyrics', show: false, webPreferences: webPrefs(),
    });
    overlay.setAlwaysOnTop(true, 'screen-saver');
    overlay.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
    overlay.loadFile(R('renderer', 'overlay.html'));
    overlay.once('ready-to-show', () => { overlay.showInactive(); applyOverlayLock(); });
    const save = () => store.setSettings({ overlay: { ...store.settings.overlay, bounds: overlay.getBounds() } });
    overlay.on('moved', save); overlay.on('resized', save);
    overlay.on('closed', () => { overlay = null; updateTray(); send('overlay:visible', false); });
  } else if (!show) overlay?.close();
  send('overlay:visible', show);
  updateTray();
}
function applyOverlayLock() {
  if (!overlay) return;
  const locked = store.settings.overlay.locked;
  overlay.setIgnoreMouseEvents(locked, { forward: true });   // locked = clicks go through to what's behind
  overlay.webContents.send('overlay:locked', locked);
}

// ── Tray ─────────────────────────────────────────────────────
function createTray() {
  try {
    const img = nativeImage.createFromPath(path.join(__dirname, '..', '..', 'build', MAC ? 'trayTemplate.png' : 'tray.png'));
    tray = new Tray(img.isEmpty() ? nativeImage.createFromPath(ICON).resize({ width: 18, height: 18 }) : img);
    tray.setToolTip('Pulse');
    tray.on('click', () => { if (mini?.isVisible()) return; main?.isVisible() && main.isFocused() ? main.hide() : (main?.show(), main?.focus()); });
    updateTray();
  } catch { tray = null; }
}
function updateTray() {
  if (!tray) return;
  const cmd = (c) => () => main?.webContents.send('player:command', c);
  const now = player.title ? `${player.title}${player.artist ? ` — ${player.artist}` : ''}` : 'Nothing playing';
  tray.setToolTip(`Pulse · ${now}`);
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: now.length > 48 ? `${now.slice(0, 47)}…` : now, enabled: false },
    { type: 'separator' },
    { label: player.playing ? 'Pause' : 'Play', click: cmd('toggle') },
    { label: 'Next', click: cmd('next') },
    { label: 'Previous', click: cmd('prev') },
    { type: 'separator' },
    { label: 'Show Pulse', click: () => { toggleMini(false); } },
    { label: 'Mini player', type: 'checkbox', checked: !!mini?.isVisible(), click: () => toggleMini() },
    { label: 'Desktop lyrics', type: 'checkbox', checked: !!overlay?.isVisible(), click: () => toggleOverlay() },
    { label: 'Lock desktop lyrics', type: 'checkbox', checked: store.settings.overlay.locked, enabled: !!overlay,
      click: (i) => { store.setSettings({ overlay: { ...store.settings.overlay, locked: i.checked } }); applyOverlayLock(); } },
    { type: 'separator' },
    { label: 'Quit Pulse', click: () => { quitting = true; app.quit(); } },
  ]));
}

// ── IPC ──────────────────────────────────────────────────────
const AUDIO_FILTER = [{ name: 'Audio', extensions: ['mp3', 'm4a', 'aac', 'opus', 'ogg', 'flac', 'wav', 'webm', 'weba', 'mka', 'aiff'] }];
/**
 * Removes songs. Files in the Pulse folder go to the trash; imported files stay where they are but are
 * remembered so a rescan doesn't bring them back. record: also remember the removal so other devices
 * remove the song too and don't send it back (off when the removal itself came from another device).
 */
async function removeTracks(ids, { record = true } = {}) {
  const gone = ids.map((id) => store.track(id)).filter(Boolean);
  const ident = record && sync ? gone.map((t) => ({ key: sync.keyOf(t), hash: sync.hashOf(t) })) : [];
  const ignored = new Set(store.data.ignoredPaths || []);
  for (const t of gone) {
    if (t.art) fsp.rm(t.art, { force: true }).catch(() => {});
    if (t.path && inMusicDir(t.path)) {
      await shell.trashItem(t.path).catch(() => fsp.rm(t.path, { force: true }).catch(() => {}));
      fsp.rm(t.path.replace(/\.[^.\\/]+$/, '.lrc'), { force: true }).catch(() => {});
    } else if (t.path) ignored.add(norm(t.path));
  }
  store.data.ignoredPaths = [...ignored].slice(-20000);
  store.remove(gone.map((t) => t.id));
  if (ident.length) {
    // a copy of the same file may still be here (a duplicate you removed): then nothing is removed elsewhere
    const left = sync.byKey(); const hashes = sync.hashes;
    const at = Date.now();
    const add = ident.filter(({ key, hash }) => key && !left.has(key) && !(hash && hashes.has(hash))).map(({ key }) => ({ key, at }));
    if (add.length) { store.data.removedSongs = S.mergeRemoved(store.data.removedSongs || [], add); store.save(); }
  }
}

/** Groups of songs that are the same: identical files, or same title + artist + length (within 2 s). Best copy first. */
function findDuplicates() {
  if (!sync) return [];
  const score = (t) => (t.liked ? 8 : 0) + (t.lyricsSynced ? 4 : t.lyricsPlain ? 2 : 0) + (t.art ? 2 : 0) + (t.album ? 1 : 0)
    + Math.min(t.plays || 0, 50) / 100 - (/\s(\(\d+\)|\d)\s*$/.test(t.title || '') ? 3 : 0);
  // "Faint (1)", "Higher 2": copy suffixes. Only grouped when the artist and length match too, and you confirm.
  const clean = (x) => String(x || '').toLowerCase().replace(/\s(\(\d+\)|\d)\s*$/, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  const tracks = Object.values(store.tracks).filter((t) => t.path && fs.existsSync(t.path));
  // union-find over "same file" and "same title + artist + length"
  const parent = new Map(tracks.map((t) => [t.id, t.id]));
  const root = (x) => { while (parent.get(x) !== x) x = parent.get(x); return x; };
  const join = (a, b) => parent.set(root(a), root(b));
  const byHash = new Map(); const byName = new Map();
  for (const t of tracks) {
    const h = sync.hashOf(t);
    if (h) { if (byHash.has(h)) join(t.id, byHash.get(h)); else byHash.set(h, t.id); }
    const k = `${clean(t.title)}|${clean(t.artist)}`;
    const same = (byName.get(k) || []).find((o) => Math.abs((store.track(o).durationMs || 0) - (t.durationMs || 0)) <= 2000);
    if (same) join(t.id, same);
    byName.set(k, [...(byName.get(k) || []), t.id]);
  }
  const groups = new Map();
  for (const t of tracks) { const r = root(t.id); groups.set(r, [...(groups.get(r) || []), t]); }
  return [...groups.values()].filter((g) => g.length > 1).map((g) => ({
    exact: new Set(g.map((t) => sync.hashOf(t))).size === 1,
    ids: g.sort((a, b) => score(b) - score(a)).map((t) => t.id),
  }));
}

const inMusicDir = (p) => norm(path.resolve(p)).startsWith(norm(path.resolve(store.settings.musicDir)));

function ipc() {
  const h = (ch, fn) => ipcMain.handle(ch, (_e, ...a) => fn(...a));
  h('state:get', () => store.publicState());
  h('app:info', async () => ({ version: app.getVersion(), platform: process.platform, userData: app.getPath('userData'), engine: await engine.getVersion().catch(() => null) }));

  // tracks
  h('track:lyrics', (id) => { const t = store.track(id); return t ? { synced: t.lyricsSynced || null, plain: t.lyricsPlain || null, offset: t.lyricsOffsetMs || 0, state: t.lyricsState } : null; });
  h('track:update', (id, patch) => {
    const ok = ['title', 'artist', 'album', 'liked', 'lyricsOffsetMs', 'lyricsSynced', 'lyricsPlain'];
    const clean = Object.fromEntries(Object.entries(patch).filter(([k]) => ok.includes(k)));
    if ('lyricsSynced' in clean || 'lyricsPlain' in clean) clean.lyricsState = clean.lyricsSynced || clean.lyricsPlain ? 1 : 0;
    if ('liked' in clean) clean.likedAt = Date.now();   // change stamps: phone sync keeps the newest
    if ('lyricsSynced' in clean || 'lyricsPlain' in clean || 'lyricsOffsetMs' in clean) clean.lyricsAt = Date.now();
    const t = store.patch(id, clean);
    if (clean.lyricsSynced) lyrics.writeLrc(id);
    return !!t;
  });
  h('track:played', (id) => { const t = store.track(id); if (t) store.patch(id, { plays: (t.plays || 0) + 1, lastPlayed: Date.now() }); });
  h('track:reveal', (id) => { const t = store.track(id); if (t?.path) shell.showItemInFolder(t.path); });
  h('tracks:remove', (ids) => removeTracks(ids));
  h('tracks:duplicates', () => findDuplicates());
  // playlists
  h('playlist:create', (name, ids) => store.createPlaylist(name || 'New playlist', ids || []));
  h('playlist:update', (id, patch) => !!store.updatePlaylist(id, { ...(patch.name != null && { name: patch.name }), ...(patch.trackIds && { trackIds: patch.trackIds }) }));
  h('playlist:delete', (id) => store.deletePlaylist(id));
  h('playlist:add', (id, ids) => store.addToPlaylist(id, ids));

  // downloads + search
  h('dl:add', (text, opts) => downloader.add(text, opts));
  h('dl:list', () => downloader.publicJobs());
  h('dl:cancel', (id) => downloader.cancel(id));
  h('dl:retry', (id) => downloader.retry(id));
  h('dl:clear', () => downloader.clearFinished());
  h('search', (q, source) => search(engine, q, source));

  // lyrics
  h('lyrics:fetch', (id) => lyrics.fetch(id));
  h('art:search', (id) => artwork.search(id));
  h('art:apply', (id, url) => artwork.apply(id, url));
  h('art:file', async (id) => {
    const r = await dialog.showOpenDialog(main, { title: 'Choose cover art', properties: ['openFile'], filters: [{ name: 'Images', extensions: ['jpg', 'jpeg', 'png', 'webp'] }] });
    return r.canceled ? false : artwork.fromFile(id, r.filePaths[0]);
  });
  h('update:check', () => updater.check());
  h('update:install', () => updater.install());
  h('update:state', () => updater.state);
  h('update:open', () => shell.openExternal(updater.state.downloadUrl || 'https://github.com/Panos-Jr/Pulse/releases/latest'));
  h('art:findMissing', () => { artwork.findMissing().catch(() => {}); return true; });
  h('lyrics:fetchAll', (all) => { lyrics.fetchMany({ all }).catch(() => {}); return true; });
  h('lyrics:job', () => lyrics.job && { ...lyrics.job });

  // import
  h('import:files', async () => {
    const r = await dialog.showOpenDialog(main, { properties: ['openFile', 'multiSelections'], filters: AUDIO_FILTER });
    return r.canceled ? [] : importer.importPaths(r.filePaths);
  });
  h('import:folder', async () => {
    const r = await dialog.showOpenDialog(main, { properties: ['openDirectory', 'multiSelections'] });
    return r.canceled ? [] : importer.importPaths(r.filePaths);
  });
  h('import:paths', (paths) => importer.importPaths(paths));
  h('import:rescan', () => importer.rescan());
  h('import:forgetFolder', (f) => store.setSettings({ watchFolders: store.settings.watchFolders.filter((x) => x !== f) }));

  // settings + engine
  h('settings:set', (patch) => {
    const before = store.settings.musicDir;
    store.setSettings(patch);
    if (patch.musicDir && patch.musicDir !== before) { importer.watch(); importer.rescan({ quiet: true }); }
    if (patch.overlay) applyOverlayLock();
    if (patch.autoUpdate === true) updater.schedule();
    if (patch.autoUpdate === false) clearInterval(updater.timer);
    updateTray();
    return store.settings;
  });
  h('settings:chooseMusicDir', async () => {
    const r = await dialog.showOpenDialog(main, { properties: ['openDirectory', 'createDirectory'], defaultPath: store.settings.musicDir });
    return r.canceled ? null : r.filePaths[0];
  });
  h('engine:update', () => engine.update({ force: true }));
  h('open:musicDir', () => { fs.mkdirSync(store.settings.musicDir, { recursive: true }); return shell.openPath(store.settings.musicDir); });
  h('open:dataDir', () => shell.openPath(app.getPath('userData')));
  h('open:url', (u) => /^https?:/.test(u) && shell.openExternal(u));

  // phone sync
  h('sync:status', () => sync.status());
  h('sync:enable', async (on) => {
    store.setSettings({ syncEnabled: !!on });
    if (on) await sync.start().catch((e) => send('toast', { text: `Sync: ${e.message}`, kind: 'error' })); else await sync.stop();
    return sync.status();
  });
  h('sync:pair', async () => { if (!sync.server) { store.setSettings({ syncEnabled: true }); await sync.start(); } sync.startPairing(); return sync.status(); });
  h('sync:forget', (id) => { sync.forget(id); return sync.status(); });

  // other computers (this computer joins theirs like a phone)
  h('peers:status', () => peers.status());
  h('peers:discover', () => peers.discover());
  h('peers:pair', async (a) => { try { return await peers.pair(a); } catch (e) { return { error: e.message } } });
  h('peers:sync', (id) => (id ? peers.sync(id) : peers.syncAll()));
  h('peers:forget', (id) => peers.forget(id));
  h('peers:removeHeld', (id) => peers.removeHeld(id));
  h('peers:keepHeld', (id) => peers.keepHeld(id));
  h('peers:auto', (on) => peers.setAuto(on));

  // windows
  h('win:minimize', () => BrowserWindow.getFocusedWindow()?.minimize());
  h('win:maximize', () => { if (main) main.isMaximized() ? main.unmaximize() : main.maximize(); });
  h('win:close', () => main?.close());
  h('win:mini', (v) => toggleMini(v));
  h('win:overlay', (v) => toggleOverlay(v));
  h('overlay:lock', (locked) => { store.setSettings({ overlay: { ...store.settings.overlay, locked } }); applyOverlayLock(); updateTray(); });
  h('overlay:state', () => ({ visible: !!overlay?.isVisible(), ...store.settings.overlay }));

  // player relay: the main window is the player; mini/overlay/tray send commands and receive state
  ipcMain.on('player:state', (_e, s) => {
    const changed = s.title !== player.title || s.playing !== player.playing;
    player = s;
    mini?.webContents.send('player:state', s);
    overlay?.webContents.send('player:state', s);
    if (changed) updateTray();
  });
  ipcMain.on('player:command', (_e, c) => {
    if (c === 'expand') return toggleMini(false);
    main?.webContents.send('player:command', c);
  });
}

// ── Lifecycle ────────────────────────────────────────────────
app.on('second-instance', () => { if (mini?.isVisible()) return; main?.show(); main?.focus(); });
app.on('before-quit', () => { quitting = true; try { store.flush(); } catch {} });
app.on('window-all-closed', () => { if (!MAC) app.quit(); });
app.on('activate', () => { main ? main.show() : createMain(); });
app.on('will-quit', () => globalShortcut.unregisterAll());

app.whenReady().then(() => {
  const userData = app.getPath('userData');
  const artDir = path.join(userData, 'art');
  fs.mkdirSync(artDir, { recursive: true });
  store = new Store(path.join(userData, 'library.json'));
  engine = new Engine(store);
  lyrics = new Lyrics(store);
  artwork = new Artwork(store, artDir);
  importer = new Importer(store, artDir);
  downloader = new Downloader({ store, engine, lyrics, artDir });
  sync = new SyncServer({
    store, artDir, tmpDir: path.join(userData, 'incoming'), version: app.getVersion(),
    remote: { add: (t, o) => downloader.add(t, o), jobs: () => downloader.publicJobs(), search: (q, s) => search(engine, q, s) },
    remove: removeTracks,
  });
  sync.on('status', (s) => send('sync:status', s));
  sync.on('paired', (name) => send('toast', { text: `Paired with ${name}`, kind: 'ok' }));
  sync.on('synced', (r) => send('toast', { text: `Synced with ${r.device}`, kind: 'ok' }));
  sync.on('received', (id) => { if (store.settings.autoLyrics && store.track(id)?.lyricsState === 0) setTimeout(() => lyrics.fetchMany({ ids: [id] }).catch(() => {}), 4000); });
  if (store.settings.syncEnabled) sync.start().catch(() => {});
  // tokens of other computers: encrypted with the OS keychain where Electron can (safeStorage)
  const { safeStorage } = require('electron');
  const canCrypt = () => { try { return safeStorage.isEncryptionAvailable(); } catch { return false; } };
  const crypt = {
    encrypt: (t) => (canCrypt() ? `enc:${safeStorage.encryptString(t).toString('base64')}` : t),
    decrypt: (t) => (t.startsWith('enc:') ? safeStorage.decryptString(Buffer.from(t.slice(4), 'base64')) : t),
  };
  peers = new Peers({ store, hub: sync, crypt, removeTracks });
  peers.on('status', (s) => send('peers', s));
  peers.on('held', (h) => send('peers:held', h));
  if (!process.env.PULSE_USER_DATA) peers.schedule();   // not in tests

  protocol.handle('pulse', handleProtocol);
  store.on('change', pushState);
  downloader.on('jobs', (j) => send('downloads', j));
  downloader.on('finished', (j) => send('toast', { text: `${j.playlistName || j.label || 'Download'}: ${j.status}`, kind: 'ok' }));
  engine.on('status', (s) => send('engine:status', s));
  importer.on('status', (s) => send('import:status', s));
  importer.on('added', (ids) => { if (store.settings.autoLyrics) lyrics.fetchMany({ ids: ids.filter((id) => store.track(id)?.lyricsState === 0) }).catch(() => {}); });
  lyrics.on('job', (j) => send('lyrics:job', j));
  artwork.on('job', (j) => send('art:job', j));
  updater = new Updater({ version: app.getVersion(), quit: () => { quitting = true; app.quit(); } });
  updater.on('state', (st) => send('update', st));
  updater.on('open', (u) => shell.openExternal(u));
  if (store.settings.autoUpdate && app.isPackaged && !process.env.PULSE_USER_DATA) updater.schedule();

  ipc();
  createMain();
  createTray();
  importer.rescan({ quiet: true, prune: false }).then(() => importer.watch());
  engine.ready().catch((e) => send('toast', { text: `Download engine: ${e.message}`, kind: 'error' }));

  const reg = (acc, fn) => { try { globalShortcut.register(acc, fn); } catch {} };
  reg('CommandOrControl+Alt+L', () => toggleOverlay());
  reg('CommandOrControl+Alt+P', () => main?.webContents.send('player:command', 'toggle'));
  reg('CommandOrControl+Alt+Right', () => main?.webContents.send('player:command', 'next'));
  reg('CommandOrControl+Alt+Left', () => main?.webContents.send('player:command', 'prev'));
});
