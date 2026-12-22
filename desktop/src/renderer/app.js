import { html, render, Component } from '../../node_modules/htm/preact/standalone.module.js';
import { A, bump, call, saveSettings, askHeld, api, player, useApp, setLibrary, go, closeAll, toast, addDownload, newPlaylist, removeTracks, viewTracks, playIds } from './core.js';
import {
  TitleBar, Sidebar, ListView, SearchView, DownloadsView, InsightsView, SettingsView, PlayerBar, EqPopover, NowPlaying,
  QueuePanel, ContextMenu, Dialog, Palette, Toasts, UpdateCard,
} from './ui.js';

/** Catches a crash inside one screen so the rest of the app keeps updating; shows what broke instead. */
class Safe extends Component {
  componentDidCatch(e) { console.error(e); this.setState({ error: e?.message || String(e) }); }
  render({ children }, { error }) {
    return error ? html`<section class="view"><h2>This page hit a problem</h2><p class="dim">${error}</p>
      <button class="btn" onClick=${() => this.setState({ error: null })}>Try again</button></section>` : children;
  }
}

function App() {
  useApp();
  const v = A.view.name;
  const View = v === 'search' ? SearchView : v === 'downloads' ? DownloadsView : v === 'settings' ? SettingsView : v === 'insights' ? InsightsView : ListView;
  return html`
    <${TitleBar} /><${Sidebar} />
    <main key=${`${A.view.name}:${A.view.id || ''}`}><${Safe}><${View} /></${Safe}></main>
    <${PlayerBar} />
    ${A.np && player.track && html`<${NowPlaying} />`}
    ${A.queueOpen && html`<${QueuePanel} />`}
    ${A.eqOpen && html`<${EqPopover} />`}
    ${A.menu && html`<${ContextMenu} />`}
    ${A.palette && html`<${Palette} />`}
    ${A.dialog && html`<${Dialog} key=${A.dialog.type + (A.dialog.title || '')} />`}
    ${A.dragging && html`<div class="dropzone"><div>Drop to add<small>Music files & folders are imported · links are downloaded</small></div></div>`}
    <${UpdateCard} />
    <${Toasts} />`;
}

// ── Boot ──────────────────────────────────────────────────────
(async () => {
  const state = await call('state:get');
  setLibrary(state);
  const s = state.settings;
  player.setVolume(s.volume ?? 0.8);
  player.setSpeed(s.speed || 1);
  player.setEq(s.eq);
  player.restore(s.queue || {});              // pick up where you left off (paused)
  A.downloads = await call('dl:list');
  A.info = await call('app:info');
  A.overlayVisible = (await call('overlay:state')).visible;
  A.sync = await call('sync:status');
  A.peers = await call('peers:status');
  A.update = await call('update:state');
  render(html`<${App} />`, document.getElementById('app'));
})();

api.on('state', setLibrary);
api.on('downloads', (d) => { A.downloads = d; bump(); });
api.on('engine:status', (s) => { A.engineStatus = s; bump(); });
api.on('import:status', (s) => { A.importStatus = s; bump(); });
api.on('lyrics:job', (j) => {
  A.lyricsJob = j; bump();
  if (j.finished && j.total > 1) toast([`Lyrics: ${j.found} found`, j.notFound && `${j.notFound} not online`, j.failed && `${j.failed} failed (network)`].filter(Boolean).join(' · '));
});
api.on('art:job', (j) => {
  A.artJob = j.finished ? null : j; bump();
  if (j.finished) toast(j.total ? [`Artwork: ${j.found} found`, j.notFound && `${j.notFound} not online`, j.failed && `${j.failed} failed`].filter(Boolean).join(' · ') : 'Every song already has artwork');
});
api.on('toast', (t) => toast(t.text, t.kind));
api.on('sync:status', (s) => { A.sync = s; bump(); });
api.on('peers', (s) => { A.peers = s; bump(); });
api.on('peers:held', (h) => askHeld(h));
api.on('update', (u) => { A.update = u; bump(); });
api.on('overlay:visible', (v) => { A.overlayVisible = v; bump(); });
api.on('player:command', (c) => {
  if (c === 'toggle') player.toggle(); else if (c === 'next') player.next(); else if (c === 'prev') player.prev();
  else if (c === 'like' && player.current) call('track:update', player.current, { liked: !player.track?.liked });
  else if (c?.seek != null) player.seek(c.seek / 1000);
  else if (c === 'mute') { player.toggleMute(); saveSettings({ volume: player.audio.volume }); bump(); }
  else if (c?.volume != null) { player.setVolume(+c.volume); saveSettings({ volume: player.audio.volume }); bump(); }
});

// ── Keyboard ──────────────────────────────────────────────────
const typing = (e) => /^(INPUT|TEXTAREA|SELECT)$/.test(e.target.tagName) && e.target.type !== 'range';
window.addEventListener('keydown', (e) => {
  const mod = e.ctrlKey || e.metaKey;
  if (mod && e.key.toLowerCase() === 'k') { e.preventDefault(); A.palette = !A.palette; return bump(); }
  if (e.key === 'Escape') {
    if (A.dialog) return;
    if (A.menu || A.palette || A.eqOpen) return closeAll();
    if (A.queueOpen) { A.queueOpen = false; return bump(); }
    if (A.np) { A.np = false; return bump(); }
    if (A.sel.size) { A.sel = new Set(); return bump(); }
    return;
  }
  if (typing(e) || A.dialog || A.palette) return;
  const k = e.key;
  if (k === ' ') { e.preventDefault(); player.toggle(); }
  else if (mod && k === 'ArrowRight') player.next();
  else if (mod && k === 'ArrowLeft') player.prev();
  else if (k === 'ArrowRight') player.seek(player.audio.currentTime + 5);
  else if (k === 'ArrowLeft') player.seek(player.audio.currentTime - 5);
  else if (k === 'ArrowUp' && !A.sel.size) { e.preventDefault(); player.setVolume(player.audio.volume + 0.05); bump(); }
  else if (k === 'ArrowDown' && !A.sel.size) { e.preventDefault(); player.setVolume(player.audio.volume - 0.05); bump(); }
  else if ((k === 'ArrowUp' || k === 'ArrowDown') && A.sel.size) {   // move selection
    e.preventDefault();
    const ids = viewTracks().map((t) => t.id); const i = ids.indexOf(A.anchor);
    const j = Math.max(0, Math.min(ids.length - 1, i + (k === 'ArrowDown' ? 1 : -1)));
    A.sel = new Set([ids[j]]); A.anchor = ids[j]; bump();
  }
  else if (k === 'Enter' && A.sel.size) { const ids = viewTracks().map((t) => t.id); playIds(ids, A.anchor || [...A.sel][0]); }
  else if (mod && k.toLowerCase() === 'f') { e.preventDefault(); if (!['library', 'liked', 'recent', 'top', 'playlist', 'artist'].includes(A.view.name)) go({ name: 'library' }); setTimeout(() => window.dispatchEvent(new Event('pulse:focus-filter')), 30); }
  else if (mod && k.toLowerCase() === 'n') { e.preventDefault(); newPlaylist([...A.sel]).then((p) => p && go({ name: 'playlist', id: p.id })); }
  else if (mod && k.toLowerCase() === 'a') { e.preventDefault(); A.sel = new Set(viewTracks().map((t) => t.id)); bump(); }
  else if (mod && k === ',') go({ name: 'settings' });
  else if (k === 'Delete' || (e.metaKey && k === 'Backspace')) removeTracks([...A.sel]);
  else if (mod) return;
  else if (k.toLowerCase() === 'm') { player.toggleMute(); bump(); }
  else if (k.toLowerCase() === 's') player.toggleShuffle();
  else if (k.toLowerCase() === 'r') player.cycleRepeat();
  else if (k.toLowerCase() === 'l') { A.np = !A.np && !!player.track; bump(); }
  else if (k.toLowerCase() === 'q') { A.queueOpen = !A.queueOpen; bump(); }
  else if (k === '?') go({ name: 'settings' });
});

// ── Paste a link anywhere → download ──────────────────────────
window.addEventListener('paste', (e) => {
  if (typing(e)) return;
  const text = e.clipboardData?.getData('text') || '';
  if (/https?:\/\//.test(text)) { e.preventDefault(); addDownload(text); }
});

// ── Drag & drop: files/folders → import, links → download ─────
let depth = 0;
const external = (e) => { const t = [...(e.dataTransfer?.types || [])]; return !t.includes('application/x-pulse-tracks') && (t.includes('Files') || t.includes('text/uri-list') || t.includes('text/plain')); };
window.addEventListener('dragenter', (e) => { if (!external(e)) return; depth++; A.dragging = true; bump(); });
window.addEventListener('dragleave', (e) => { if (!external(e)) return; if (--depth <= 0) { depth = 0; A.dragging = false; bump(); } });
window.addEventListener('dragover', (e) => { if (external(e)) e.preventDefault(); });
window.addEventListener('drop', async (e) => {
  if (!external(e)) return;
  e.preventDefault(); depth = 0; A.dragging = false; bump();
  const files = [...(e.dataTransfer.files || [])].map((f) => api.pathForFile(f)).filter(Boolean);
  if (files.length) {
    const added = await call('import:paths', files);
    toast(added.length ? `Imported ${added.length} song${added.length === 1 ? '' : 's'}` : 'Nothing new to import');
    return;
  }
  const text = e.dataTransfer.getData('text/uri-list') || e.dataTransfer.getData('text/plain');
  if (/https?:\/\//.test(text)) addDownload(text.split('\n').find((l) => /^https?:/.test(l.trim())) || text);
});

window.addEventListener('contextmenu', (e) => { if (!typing(e)) e.preventDefault(); });
window.__pulse = { A, player };
