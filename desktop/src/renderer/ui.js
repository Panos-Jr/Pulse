import { html, useState, useEffect, useRef, useMemo, useLayoutEffect } from '../../node_modules/htm/preact/standalone.module.js';
import { Icon } from './icons.js';
import { fmt } from './lrc.js';
import {
  A, bump, call, api, player, usePosition, viewTracks, playlist, go, openMenu, closeAll, toast, ask, playIds,
  addDownload, newPlaylist, addToPlaylist, removeTracks, toggleLike, trackMenu, findLyrics, setLyricsOffset,
  currentLineIndex, saveSettings, editTrack, EQ_PRESETS, changeArt, findMissingArt, findDuplicates,
} from './core.js';
import { EQ_FREQS } from './player.js';

const MAC = api.platform === 'darwin';
const artUrl = (t) => (t?.art ? `pulse://art/${encodeURIComponent(t.id)}?v=${t.artAt || 0}` : null);
export const Art = ({ t, size, cls = '' }) => html`<div class=${`art ${cls}`} style=${size ? `width:${size}px;height:${size}px` : ''}>
  ${artUrl(t) ? html`<img src=${artUrl(t)} loading="lazy" draggable="false" />` : html`<${Icon} n="note" />`}</div>`;
const plural = (n, w) => `${n.toLocaleString()} ${w}${n === 1 ? '' : 's'}`;
const totalTime = (list) => { const m = Math.round(list.reduce((s, t) => s + (t.durationMs || 0), 0) / 60000); return m >= 60 ? `${Math.floor(m / 60)} h ${m % 60} min` : `${m} min`; };

// ── Title bar ─────────────────────────────────────────────────
export function TitleBar() {
  const status = (A.sync.active?.length ? `Syncing with ${A.sync.active[0].device}…` : null) || A.engineStatus || A.importStatus || (A.lyricsJob && !A.lyricsJob.finished ? `Finding lyrics ${A.lyricsJob.done} / ${A.lyricsJob.total}` : null);
  return html`<div class=${`titlebar ${MAC ? 'mac' : ''}`}>
    <div class="brand"><svg width="18" height="18" viewBox="0 0 24 24"><path fill="var(--accent)" d="M2 13h3.5l2.5-7 4 14 3.2-10 2 3H22v2h-5.8l-1-1.6L12 23 8 9l-1.2 4H2z"/></svg>Pulse</div>
    <div class="grow"></div>
    ${status && html`<div class="status"><div class="spin"></div>${status}</div>`}
    <button class="iconbtn" title="Command palette (Ctrl+K)" style="-webkit-app-region:no-drag;width:30px;height:30px" onClick=${() => { A.palette = true; bump(); }}><${Icon} n="search" size="17" /></button>
    ${!MAC && html`<div class="winbtns">
      <button onClick=${() => call('win:minimize')} title="Minimize"><${Icon} n="min" size="16" /></button>
      <button onClick=${() => call('win:maximize')} title="Maximize"><${Icon} n="max" size="15" /></button>
      <button class="close" onClick=${() => call('win:close')} title="Close"><${Icon} n="close" size="17" /></button>
    </div>`}
  </div>`;
}

// ── Sidebar ───────────────────────────────────────────────────
function Nav({ name, id, icon, label, badge, over, setOver }) {
  const v = A.view;
  const droppable = name === 'playlist';
  return html`<div class=${`nav ${v.name === name && (id == null || v.id === id) ? 'on' : ''} ${droppable && over === id ? 'drop' : ''}`}
    onClick=${() => go({ name, id })}
    onDragOver=${droppable ? (e) => { if (e.dataTransfer.types.includes('application/x-pulse-tracks')) { e.preventDefault(); setOver(id); } } : null}
    onDragLeave=${droppable ? () => setOver(null) : null}
    onDrop=${droppable ? (e) => { setOver(null); const ids = JSON.parse(e.dataTransfer.getData('application/x-pulse-tracks') || '[]'); if (ids.length) addToPlaylist(id, ids); } : null}
    onContextMenu=${droppable ? (e) => openMenu(e, playlistMenu(playlist(id))) : null}>
    <${Icon} n=${icon} /><span class="ellipsis">${label}</span>${badge ? html`<span class="badge">${badge}</span>` : null}</div>`;
}

export function Sidebar() {
  const [over, setOver] = useState(null);
  const active = A.downloads.filter((d) => d.state === 'running' || d.state === 'queued').length;
  const d = { over, setOver };
  return html`<aside class="side">
    <${Nav} key="library" name="library" icon="library" label="Library" ...${d} />
    <${Nav} key="search" name="search" icon="globe" label="Search online" ...${d} />
    <${Nav} key="downloads" name="downloads" icon="download" label="Downloads" badge=${active || null} ...${d} />
    <h4 key="h1">Your music</h4>
    <${Nav} key="liked" name="liked" icon="heart" label="Liked songs" ...${d} />
    <${Nav} key="recent" name="recent" icon="clock" label="Recently added" ...${d} />
    <${Nav} key="top" name="top" icon="trend" label="Most played" ...${d} />
    <${Nav} key="insights" name="insights" icon="sparkle" label="Insights" ...${d} />
    <h4 key="h2">Playlists <button title="New playlist (Ctrl+N)" onClick=${() => newPlaylist().then((p) => p && go({ name: 'playlist', id: p.id }))}><${Icon} n="add" size="18" /></button></h4>
    <div key="pls" style="display:flex;flex-direction:column;gap:2px">
      ${A.lib.playlists.map((p) => html`<${Nav} key=${p.id} name="playlist" id=${p.id} icon="playlist" label=${p.name} ...${d} />`)}
      ${!A.lib.playlists.length && html`<div class="dim" style="font-size:12px;padding:4px 12px">Drag songs here or right-click → Add to playlist</div>`}
    </div>
    <div key="sp" class="spacer"></div>
    <${Nav} key="settings" name="settings" icon="settings" label="Settings" ...${d} />
  </aside>`;
}

export function playlistMenu(p) {
  if (!p) return [];
  return [
    { label: 'Play', icon: 'play', onClick: () => playIds(p.trackIds) },
    { label: 'Shuffle', icon: 'shuffle', onClick: () => playIds(p.trackIds, null, { shuffle: true }) },
    { label: 'Add to queue', icon: 'queue', onClick: () => player.addToQueue(p.trackIds) },
    { sep: true },
    { label: 'Rename…', icon: 'edit', onClick: async () => { const n = await ask({ type: 'prompt', title: 'Rename playlist', value: p.name, ok: 'Rename' }); if (n) call('playlist:update', p.id, { name: n }); } },
    { label: 'Export as .m3u…', icon: 'download', onClick: () => exportM3u(p) },
    { label: 'Delete playlist', icon: 'trash', danger: true, onClick: async () => { if (await ask({ type: 'confirm', title: `Delete “${p.name}”?`, text: 'The songs stay in your library.', ok: 'Delete', danger: true })) call('playlist:delete', p.id); } },
  ];
}
function exportM3u(p) {
  const lines = ['#EXTM3U', ...p.trackIds.map((id) => A.byId.get(id)).filter(Boolean).flatMap((t) => [`#EXTINF:${Math.round((t.durationMs || 0) / 1000)},${t.artist} - ${t.title}`, t.path])];
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([lines.join('\n')], { type: 'audio/x-mpegurl' }));
  a.download = `${p.name}.m3u`; a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 2000);
}

// ── Track table (virtualised: smooth with tens of thousands of songs) ──
export function TrackTable({ list, inPlaylist, numbered }) {
  const ref = useRef(); const [win, setWin] = useState({ top: 0, h: 800 });
  const [dragOver, setDragOver] = useState(null);
  const ROW = 54;
  useLayoutEffect(() => {
    const el = ref.current; if (!el) return;
    const ro = new ResizeObserver(() => setWin({ top: el.scrollTop, h: el.clientHeight }));
    ro.observe(el); return () => ro.disconnect();
  }, []);
  useEffect(() => { // keep keyboard selection visible
    const el = ref.current; if (!el || A.anchor == null) return;
    const i = list.findIndex((t) => t.id === A.anchor); if (i < 0) return;
    if (i * ROW < el.scrollTop) el.scrollTop = i * ROW;
    else if ((i + 1) * ROW > el.scrollTop + el.clientHeight) el.scrollTop = (i + 1) * ROW - el.clientHeight;
  }, [A.anchor]);
  const first = Math.max(0, Math.floor(win.top / ROW) - 8);
  const last = Math.min(list.length, Math.ceil((win.top + win.h) / ROW) + 8);
  const ids = list.map((t) => t.id);
  const cur = player.current; const playing = !player.audio.paused;

  const click = (e, t, i) => {
    if (e.shiftKey && A.anchor) {
      const a = ids.indexOf(A.anchor); const [s, f] = a < i ? [a, i] : [i, a];
      A.sel = new Set(ids.slice(s, f + 1));
    } else if (e.ctrlKey || e.metaKey) {
      A.sel.has(t.id) ? A.sel.delete(t.id) : A.sel.add(t.id); A.anchor = t.id;
    } else { A.sel = new Set([t.id]); A.anchor = t.id; }
    bump();
  };
  const ctx = (e, t) => {
    if (!A.sel.has(t.id)) { A.sel = new Set([t.id]); A.anchor = t.id; }
    const sel = ids.filter((x) => A.sel.has(x));
    openMenu(e, trackMenu(sel, { inPlaylist }));
  };
  const dragStart = (e, t) => {
    if (!A.sel.has(t.id)) { A.sel = new Set([t.id]); bump(); }
    const sel = ids.filter((x) => A.sel.has(x));
    e.dataTransfer.setData('application/x-pulse-tracks', JSON.stringify(sel));
    e.dataTransfer.effectAllowed = 'copyMove';
  };
  const drop = (e, i) => {   // reorder inside a playlist
    setDragOver(null);
    if (!inPlaylist) return;
    const moving = JSON.parse(e.dataTransfer.getData('application/x-pulse-tracks') || '[]');
    if (!moving.length) return;
    e.preventDefault();
    const target = ids[i];
    const rest = inPlaylist.trackIds.filter((x) => !moving.includes(x));
    const at = target ? rest.indexOf(target) : rest.length;
    rest.splice(at < 0 ? rest.length : at, 0, ...moving.filter((x) => inPlaylist.trackIds.includes(x)));
    call('playlist:update', inPlaylist.id, { trackIds: rest });
  };
  const sortHead = (key, label) => html`<span class=${A.sort.key === key ? 'sorted' : ''} onClick=${() => { A.sort = { key, dir: A.sort.key === key ? -A.sort.dir : (key === 'addedAt' || key === 'plays' ? -1 : 1) }; bump(); }}>${label}${A.sort.key === key ? (A.sort.dir > 0 ? ' ↑' : ' ↓') : ''}</span>`;
  return html`
    <div class="thead"><span>#</span>${numbered ? html`<span>Title</span><span>Album</span>` : html`${sortHead('title', 'Title')}${sortHead('artist', 'Artist / album')}`}<span></span>${numbered ? html`<span>Time</span>` : sortHead('durationMs', 'Time')}<span></span></div>
    <div class="scroller" ref=${ref} onScroll=${(e) => setWin({ top: e.target.scrollTop, h: e.target.clientHeight })}>
      <div style=${`height:${list.length * ROW}px;position:relative`}>
        ${list.slice(first, last).map((t, k) => {
          const i = first + k; const isCur = t.id === cur;
          return html`<div key=${t.id} class=${`row ${A.sel.has(t.id) ? 'sel' : ''} ${isCur ? 'playing' : ''} ${dragOver === i ? 'dragover' : ''}`}
            style=${`top:${i * ROW}px`} draggable="true"
            onClick=${(e) => click(e, t, i)} onDblClick=${() => playIds(ids, t.id)} onContextMenu=${(e) => ctx(e, t)}
            onDragStart=${(e) => dragStart(e, t)} onDragOver=${inPlaylist ? (e) => { e.preventDefault(); setDragOver(i); } : null}
            onDragLeave=${() => setDragOver(null)} onDrop=${(e) => drop(e, i)}>
            <span class="n">${isCur ? html`<span class=${`eq-bars ${playing ? '' : 'paused'}`}><i/><i/><i/></span>` : i + 1}</span>
            <div class="main"><${Art} t=${t} /><div style="min-width:0"><div class="t ellipsis">${t.title}</div><div class="a ellipsis">${t.artist}</div></div></div>
            <div class="a ellipsis">${t.album || (numbered ? '' : t.artist)}</div>
            <span class="ly" title=${t.synced ? 'Synced lyrics saved' : t.hasLyrics ? 'Lyrics saved' : ''}>${t.hasLyrics ? html`<${Icon} n="lyrics" size="16" />` : ''}</span>
            <span class="d">${fmt(t.durationMs)}</span>
            <button class=${`iconbtn heart ${t.liked ? 'on' : ''}`} onClick=${(e) => { e.stopPropagation(); toggleLike(t.id); }} title="Like"><${Icon} n=${t.liked ? 'heart' : 'heartO'} size="18" /></button>
          </div>`;
        })}
      </div>
    </div>`;
}

// ── Song list views (library, liked, playlists…) ──────────────
export function ListView() {
  const v = A.view; const list = viewTracks();
  const p = v.name === 'playlist' ? playlist(v.id) : null;
  const meta = {
    library: ['Library', 'All your music'], liked: ['Liked songs', 'Songs you ♥'], recent: ['Recently added', 'Newest first'],
    top: ['Most played', 'Your heavy rotation'], artist: [v.id, 'Artist'], playlist: [p?.name || 'Playlist', 'Playlist'],
  }[v.name] || ['Library', ''];
  const ids = list.map((t) => t.id);
  const covers = list.filter((t) => t.art).slice(0, 4);
  const filterRef = useRef();
  useEffect(() => { const f = () => filterRef.current?.focus(); window.addEventListener('pulse:focus-filter', f); return () => window.removeEventListener('pulse:focus-filter', f); }, []);
  const emptyText = {
    library: ['Your library is empty', 'Search online, paste a link (Ctrl+V anywhere), or drop music files and folders onto this window.'],
    liked: ['No liked songs yet', 'Tap the ♥ on any song.'], top: ['Nothing played yet', 'Your most played songs will show up here.'],
    playlist: ['This playlist is empty', 'Drag songs onto it in the sidebar, or right-click a song → Add to playlist.'],
  }[v.name] || ['Nothing here', ''];
  return html`<section class="view table-view">
    <div class="head">
      <div class=${`cover ${covers.length >= 4 ? 'grid4' : ''}`}>${covers.length >= 4 ? covers.map((t) => html`<img src=${artUrl(t)} />`) : covers[0] ? html`<img src=${artUrl(covers[0])} />` : html`<${Icon} n=${v.name === 'liked' ? 'heart' : v.name === 'playlist' ? 'playlist' : 'library'} size="54" style="color:var(--accent)" />`}</div>
      <div style="min-width:0"><div class="kicker">${meta[1]}</div><h1 class="ellipsis">${meta[0]}</h1><div class="meta">${plural(list.length, 'song')}${list.length ? ` · ${totalTime(list)}` : ''}</div></div>
    </div>
    <div class="toolbar">
      <button class="btn primary big" disabled=${!list.length} onClick=${() => playIds(ids, ids[0], { shuffle: false })}><${Icon} n="play" />Play</button>
      <button class="btn big" disabled=${!list.length} onClick=${() => playIds(ids, null, { shuffle: true })}><${Icon} n="shuffle" />Shuffle</button>
      ${p && html`<button class="iconbtn" onClick=${(e) => openMenu(e, playlistMenu(p))} title="Playlist options"><${Icon} n="more" /></button>`}
      <div class="grow"></div>
      ${A.sel.size > 1 && html`<span class="dim">${A.sel.size} selected</span><button class="btn" onClick=${(e) => openMenu(e, trackMenu(ids.filter((x) => A.sel.has(x)), { inPlaylist: p }))}>Actions</button>`}
      <label class="search"><${Icon} n="search" /><input ref=${filterRef} placeholder="Filter (Ctrl+F)" value=${A.filter} onInput=${(e) => { A.filter = e.target.value; bump(); }} /></label>
    </div>
    ${list.length ? html`<${TrackTable} list=${list} inPlaylist=${p} numbered=${!!p} />` : html`<div class="empty">
      <${Icon} n=${v.name === 'liked' ? 'heart' : 'library'} /><h2>${A.filter ? 'No matches' : emptyText[0]}</h2><div>${A.filter ? html`Nothing matches “${A.filter}”. <a class="accent" href="#" onClick=${(e) => { e.preventDefault(); A.search.q = A.filter; go({ name: 'search' }); runSearch(); }}>Search online instead →</a>` : emptyText[1]}</div>
      ${v.name === 'library' && !A.filter && html`<div style="display:flex;gap:10px;margin-top:14px"><button class="btn primary" onClick=${() => go({ name: 'search' })}><${Icon} n="globe" />Search online</button><button class="btn" onClick=${() => call('import:folder')}><${Icon} n="folder" />Import a folder</button></div>`}
    </div>`}
  </section>`;
}

// ── Online search ─────────────────────────────────────────────
export async function runSearch() {
  const s = A.search; const q = s.q.trim(); if (!q) return;
  // A pasted link goes straight to downloads
  if (/^https?:\/\//i.test(q)) { if (await addDownload(q)) { s.q = ''; bump(); } return; }
  s.loading = true; s.error = null; bump();
  const token = (s.token = Math.random());
  try { const r = await call('search', q, s.source); if (s.token === token) { s.results = r; s.done = true; } }
  catch (e) { if (s.token === token) s.error = String(e.message || e).replace(/^Error invoking remote method '[^']+': (Error: )?/, ''); }
  if (s.token === token) { s.loading = false; bump(); }
}
export function SearchView() {
  const s = A.search; const inputRef = useRef();
  useEffect(() => { inputRef.current?.focus(); }, []);
  const jobs = new Map(A.downloads.map((d) => [d.url, d]));
  return html`<section class="view">
    <div class="head"><div style="min-width:0"><div class="kicker">YouTube · SoundCloud · Spotify links</div><h1>Search online</h1></div></div>
    <div class="paste-box">
      <input ref=${inputRef} placeholder="Search for a song or artist, or paste any link…" value=${s.q} onInput=${(e) => { s.q = e.target.value; bump(); }} onKeyDown=${(e) => e.key === 'Enter' && runSearch()} />
      <button class="btn primary big" onClick=${runSearch}>${/^https?:/i.test(s.q.trim()) ? html`<${Icon} n="download" />Download` : html`<${Icon} n="search" />Search`}</button>
    </div>
    <div class="toolbar">
      ${['youtube', 'soundcloud'].map((src) => html`<button class=${`chip ${s.source === src ? 'on' : ''}`} onClick=${() => { s.source = src; bump(); if (s.q.trim()) runSearch(); }}>${src === 'youtube' ? 'YouTube' : 'SoundCloud'}</button>`)}
      <div class="grow"></div><span class="dim" style="font-size:12px">Tip: Ctrl+V anywhere downloads a copied link</span>
    </div>
    ${s.loading ? html`<div class="empty"><div class="spin" style="width:34px;height:34px;border-width:3px"></div></div>`
      : s.error ? html`<div class="empty"><${Icon} n="error" /><h2>Search failed</h2><div>${s.error}</div><button class="btn" style="margin-top:12px" onClick=${runSearch}>Try again</button></div>`
      : s.done && !s.results.length ? html`<div class="empty"><h2>No songs found</h2></div>`
      : !s.results.length ? html`<div class="empty"><${Icon} n="globe" /><h2>Find any song</h2><div>Results download straight into your library, with synced lyrics.</div></div>`
      : s.results.map((h) => {
          const inLib = A.byId.has(h.key); const job = jobs.get(h.url);
          const state = inLib ? 'saved' : job && ['queued', 'running'].includes(job.state) ? 'busy' : job?.state === 'failed' ? 'failed' : 'idle';
          return html`<div class=${`hit ${h.source === 'soundcloud' ? 'sc' : ''}`} key=${h.key} onDblClick=${() => inLib && playIds([h.key], h.key)}>
            <div class="art">${h.thumbnail ? html`<img src=${h.thumbnail} />` : html`<${Icon} n="note" />`}</div>
            <div style="min-width:0"><div class="ellipsis" style="font-weight:600">${h.title}</div><div class="dim ellipsis" style="font-size:13px">${[h.artist, h.durationSec ? fmt(h.durationSec * 1000) : null].filter(Boolean).join(' · ')}</div></div>
            ${state === 'saved' ? html`<button class="btn ghost" onClick=${() => playIds([h.key], h.key)}><${Icon} n="play" size="18" />Play</button>`
              : state === 'busy' ? html`<div class="btn ghost"><div class="spin"></div>${job.progress > 0 ? `${Math.round(job.progress)}%` : 'Queued'}</div>`
              : html`<button class=${`btn ${state === 'failed' ? 'danger' : ''}`} title=${job?.error || ''} onClick=${() => addDownload(h.url, [h.artist, h.title].filter(Boolean).join(' – '))}><${Icon} n=${state === 'failed' ? 'refresh' : 'download'} size="18" />${state === 'failed' ? 'Retry' : 'Download'}</button>`}
          </div>`;
        })}
  </section>`;
}

// ── Downloads ─────────────────────────────────────────────────
export function DownloadsView() {
  const [text, setText] = useState('');
  const submit = async () => { if (await addDownload(text)) setText(''); };
  const finished = A.downloads.some((d) => !['queued', 'running'].includes(d.state));
  return html`<section class="view">
    <div class="head"><div><div class="kicker">Queue</div><h1>Downloads</h1><div class="meta">Paste YouTube / YouTube Music / SoundCloud links (songs or whole playlists) or Spotify songs, playlists and albums.</div></div></div>
    <div class="paste-box">
      <input placeholder="https://…" value=${text} onInput=${(e) => setText(e.target.value)} onKeyDown=${(e) => e.key === 'Enter' && submit()} />
      <button class="btn primary big" onClick=${submit} disabled=${!text.trim()}><${Icon} n="download" />Download</button>
    </div>
    <div class="toolbar"><div class="grow"></div>${finished && html`<button class="btn ghost" onClick=${() => call('dl:clear')}>Clear finished</button>`}</div>
    ${!A.downloads.length && html`<div class="empty"><${Icon} n="download" /><h2>No downloads yet</h2><div>Playlists become Pulse playlists automatically, in their original order.</div></div>`}
    ${A.downloads.map((d) => {
      const running = d.state === 'running'; const indet = running && d.progress < 0;
      return html`<div class="dl" key=${d.id}>
        <div class="art" style=${`background:${d.state === 'failed' ? '#ff6b7a22' : d.state === 'done' ? '#6be3a122' : ''}`}><${Icon} n=${d.state === 'failed' ? 'error' : d.state === 'done' ? 'check' : 'download'} style=${`color:${d.state === 'failed' ? 'var(--danger)' : d.state === 'done' ? 'var(--ok)' : 'var(--accent)'}`} /></div>
        <div class="info">
          <div class="ellipsis" style="font-weight:600">${d.playlistName || d.label || d.url.replace(/^https?:\/\/(www\.)?/, '')}${d.from ? html` <span class="dim" style="font-weight:400;font-size:12px">· from ${d.from}</span>` : ''}</div>
          <div class="ellipsis" style=${`font-size:13px;color:${d.state === 'failed' ? 'var(--danger)' : 'var(--dim)'}`}>${d.error || d.status}</div>
          ${d.missing?.length ? html`<div class="ellipsis dim" style="font-size:12px" title=${d.missing.join('\n')}>Not found: ${d.missing.join(' · ')}</div>` : null}
          ${(running || d.state === 'queued') && html`<div class=${`bar ${indet || d.state === 'queued' ? 'indet' : ''}`}><i style=${`width:${Math.max(2, d.progress)}%`} /></div>`}
        </div>
        ${d.playlistId && d.state === 'done' && html`<button class="btn ghost" onClick=${() => go({ name: 'playlist', id: d.playlistId })}>Open playlist</button>`}
        ${(d.state === 'failed' || d.state === 'canceled') && html`<button class="btn" onClick=${() => call('dl:retry', d.id)}><${Icon} n="refresh" size="18" />Retry</button>`}
        ${(running || d.state === 'queued') && html`<button class="iconbtn" title="Cancel" onClick=${() => call('dl:cancel', d.id)}><${Icon} n="close" /></button>`}
      </div>`;
    })}
  </section>`;
}

// ── Insights ──────────────────────────────────────────────────
export function InsightsView() {
  const all = A.lib.tracks;
  const stats = useMemo(() => {
    const plays = all.reduce((s, t) => s + (t.plays || 0), 0);
    const listened = all.reduce((s, t) => s + (t.plays || 0) * (t.durationMs || 0), 0);
    const artists = new Map();
    for (const t of all) { if (!t.artist || t.artist === 'Unknown artist') continue; const a = artists.get(t.artist) || { n: 0, plays: 0 }; a.n++; a.plays += t.plays || 0; artists.set(t.artist, a); }
    const top = [...artists.entries()].sort((a, b) => b[1].plays - a[1].plays || b[1].n - a[1].n).slice(0, 8);
    const lyr = all.filter((t) => t.hasLyrics).length;
    return { plays, listened, artists: artists.size, top, lyr, synced: all.filter((t) => t.synced).length, liked: all.filter((t) => t.liked).length };
  }, [all]);
  const byPlays = stats.top.some(([, a]) => a.plays > 0);   // rank by plays once there are any, else by song count
  const val = (a) => (byPlays ? a.plays : a.n);
  const max = Math.max(1, ...stats.top.map(([, a]) => val(a)));
  const Stat = ({ v, l }) => html`<div class="card stat"><b>${v}</b><span>${l}</span></div>`;
  return html`<section class="view">
    <div class="head"><div><div class="kicker">Your listening</div><h1>Insights</h1></div></div>
    <div class="grid-cards" style="margin-bottom:18px">
      <${Stat} v=${all.length.toLocaleString()} l="songs" /><${Stat} v=${stats.artists.toLocaleString()} l="artists" />
      <${Stat} v=${totalTime(all)} l="of music" /><${Stat} v=${stats.plays.toLocaleString()} l="plays" />
      <${Stat} v=${`${Math.round(stats.listened / 3600000)} h`} l="listened in Pulse" />
      <${Stat} v=${`${all.length ? Math.round(stats.lyr / all.length * 100) : 0}%`} l=${`have lyrics (${stats.synced} synced)`} />
    </div>
    <div class="card"><h3 style="margin:0 0 14px">Top artists</h3>
      ${stats.top.map(([name, a]) => html`<div style="display:grid;grid-template-columns:180px 1fr 70px;gap:12px;align-items:center;margin:8px 0;cursor:pointer" onClick=${() => go({ name: 'artist', id: name })}>
        <span class="ellipsis" style="font-weight:600">${name}</span>
        <div class="bar" style="margin:0;height:8px"><i style=${`width:${val(a) / max * 100}%`} /></div>
        <span class="dim" style="text-align:right;font-size:12px">${byPlays ? plural(a.plays, 'play') : plural(a.n, 'song')}</span></div>`)}
      ${!stats.top.length && html`<div class="dim">Play some music and this fills up.</div>`}
    </div>
    ${all.length > stats.lyr && html`<div class="card" style="margin-top:16px;display:flex;align-items:center;gap:14px"><${Icon} n="lyrics" style="color:var(--accent)" /><div style="flex:1">${plural(all.length - stats.lyr, 'song')} without lyrics</div><button class="btn primary" onClick=${() => { call('lyrics:fetchAll', true); toast('Finding lyrics in the background'); }}>Find them all</button></div>`}
  </section>`;
}

// ── Settings ──────────────────────────────────────────────────
/** One settings line: title, optional explanation, and its control on the right. */
const Row = ({ title, sub, children }) => html`<div class="setrow"><div class="grow"><div style="font-weight:600">${title}</div>${sub && html`<div class="sub">${sub}</div>`}</div>${children}</div>`;

/** The Settings screen: library, phone sync, lyrics, sound, updates, shortcuts. */
export function SettingsView() {
  const s = A.lib.settings; const [engine, setEngine] = useState(A.info.engine);
  const Toggle = ({ k }) => html`<button class=${`switch ${s[k] ? 'on' : ''}`} onClick=${() => { call('settings:set', { [k]: !s[k] }); if (k === 'accentFromArt') setTimeout(() => import('./core.js').then((m) => player.current && m.applyAccent(player.current)), 100); }} />`;
  const update = async () => { const r = await call('engine:update'); setEngine(r?.version || engine); toast(r?.ok ? `Engine: ${r.version}` : `Update failed: ${r?.output || ''}`, r?.ok ? 'ok' : 'error'); };
  const keys = [['Space', 'Play / pause'], ['← →', 'Seek 5 s'], ['Ctrl + ← →', 'Previous / next'], ['↑ ↓', 'Volume'], ['M', 'Mute'], ['S / R', 'Shuffle / repeat'], ['L', 'Full-screen lyrics'], ['Q', 'Queue'], ['Ctrl + K', 'Command palette'], ['Ctrl + F', 'Filter songs'], ['Ctrl + N', 'New playlist'], ['Ctrl + V', 'Download a copied link'], ['Delete', 'Remove selected'], ['Ctrl + Alt + L', 'Desktop lyrics (global)'], ['Ctrl + Alt + P / ← / →', 'Play / prev / next (global)']];
  return html`<section class="view" style="max-width:880px">
    <div class="head"><div><div class="kicker">Pulse ${A.info.version || ''}</div><h1>Settings</h1></div></div>
    <h3>Library</h3>
    <${Row} title="Music folder" sub=${s.musicDir}><button class="btn" onClick=${() => call('open:musicDir')}>Open</button><button class="btn" onClick=${async () => { const d = await call('settings:chooseMusicDir'); if (d) { call('settings:set', { musicDir: d }); toast('New downloads go to the new folder'); } }}>Change…</button></${Row}>
    <${Row} title="Add music in bulk" sub="Copy files into the music folder (they appear automatically), or import from anywhere. Imported files stay where they are."><button class="btn" onClick=${() => call('import:files')}>Import files…</button><button class="btn" onClick=${() => call('import:folder')}>Import folder…</button></${Row}>
    ${s.watchFolders?.length > 0 && html`<${Row} title="Watched folders" sub="Rescanned for new music"><div style="display:flex;flex-direction:column;gap:6px;align-items:flex-end">${s.watchFolders.map((f) => html`<div style="display:flex;gap:6px;align-items:center"><span class="dim ellipsis" style="max-width:360px;font-size:12px">${f}</span><button class="iconbtn" title="Stop watching" onClick=${() => call('import:forgetFolder', f)}><${Icon} n="close" size="16" /></button></div>`)}</div></${Row}>`}
    <${Row} title="Rescan" sub="Find new files and drop songs whose files were deleted"><button class="btn" onClick=${async () => { const r = await call('import:rescan'); toast(`${r.added ? `Added ${r.added}` : 'No new songs'}${r.removed ? `, removed ${r.removed} missing` : ''}`); }}><${Icon} n="refresh" size="18" />Rescan now</button></${Row}>
    <${Row} title="Duplicates" sub="Songs that are in your library twice (also copies made by earlier versions of sync)"><button class="btn" onClick=${() => findDuplicates()}><${Icon} n="copy" size="18" />Find duplicates</button></${Row}>
    <h3 style="margin-top:28px">Sync</h3>
    <${SyncSection} />
    <h3 style="margin-top:28px">Lyrics</h3>
    <${Row} title="Find lyrics automatically" sub="For new downloads and imports (from LRCLIB, stored offline)"><${Toggle} k="autoLyrics" /></${Row}>
    <${Row} title="Save .lrc files next to songs" sub="Other players (and Pulse on your phone) can use them too"><${Toggle} k="writeLrc" /></${Row}>
    <${Row} title="Find missing lyrics now" sub="Runs in the background and retries network errors"><button class="btn" onClick=${() => { call('lyrics:fetchAll', true); toast('Finding lyrics in the background'); }}>Find all</button></${Row}>
    <h3 style="margin-top:28px">Appearance & behaviour</h3>
    <${Row} title="Accent colour from cover art" sub="The whole app tints to the song that's playing"><${Toggle} k="accentFromArt" /></${Row}>
    <${Row} title="Keep playing in the tray when closed" sub="Close button hides to the system tray"><${Toggle} k="closeToTray" /></${Row}>
    <h3 style="margin-top:28px">Updates</h3>
    <${UpdateRow} />
    <${Row} title="Check for updates automatically" sub="When Pulse starts and every few hours. Nothing installs without your click."><${Toggle} k="autoUpdate" /></${Row}>
    <h3 style="margin-top:28px">Download engine</h3>
    <${Row} title="yt-dlp" sub=${`Version ${engine || '…'} · updates itself every 12 hours`}><button class="btn" onClick=${update}><${Icon} n="refresh" size="18" />Update now</button></${Row}>
    <${Row} title="App data" sub=${A.info.userData}><button class="btn" onClick=${() => call('open:dataDir')}>Open</button></${Row}>
    <h3 style="margin-top:28px">Keyboard shortcuts</h3>
    <div class="card" style="display:grid;grid-template-columns:1fr 1fr;gap:10px 30px">${keys.map(([k, d]) => html`<div style="display:flex;justify-content:space-between;gap:10px"><span class="dim">${d}</span><span class="kbd">${k}</span></div>`)}</div>
    <p class="dim" style="margin-top:24px;font-size:12px">Downloading from YouTube, SoundCloud or Spotify may break their terms. Use it for music you have the rights to.</p>
  </section>`;
}

// ── Updates ───────────────────────────────────────────────────
const updateLabel = (u) => (u.kind === 'auto' ? 'Update & restart' : 'Download');
const startUpdate = async () => {
  const u = A.update;
  if (u.kind !== 'auto') return call('update:open');
  const r = await call('update:install');
  if (r?.error) toast(r.error, 'error');
};
function UpdateRow() {
  const u = A.update || {};
  const sub = u.status === 'available' ? `Pulse ${u.version} is available (you have ${u.current})`
    : u.status === 'checking' ? 'Checking…' : u.status === 'downloading' ? `Downloading ${Math.round((u.progress || 0) * 100)}%…`
    : u.status === 'installing' ? 'Installing… Pulse will restart' : u.status === 'error' ? u.error
    : u.status === 'current' ? `You're up to date (${u.current})` : `Version ${u.current || A.info.version}`;
  return html`<${Row} title="Pulse" sub=${sub}>
    ${u.status === 'available' ? html`<button class="btn primary" onClick=${startUpdate}><${Icon} n="download" size="18" />${updateLabel(u)}</button>`
      : html`<button class="btn" disabled=${['checking', 'downloading', 'installing'].includes(u.status)} onClick=${() => call('update:check')}><${Icon} n="refresh" size="18" />Check now</button>`}
  </${Row}>`;
}
/** A card above the player bar when a new version is out: what's new, and one click to install. */
export function UpdateCard() {
  const u = A.update;
  if (!u || !['available', 'downloading', 'installing'].includes(u.status) || A.updateDismissed === u.version) return null;
  const notes = (u.notes || '').split('\n').map((l) => l.replace(/^[-*•]\s*/, '').trim()).filter(Boolean).slice(0, 4);
  return html`<div class="updatecard">
    <div style="display:flex;align-items:center;gap:10px"><${Icon} n="sparkle" size="20" style="color:var(--accent)" />
      <b style="flex:1">Pulse ${u.version} is here</b>
      ${u.status === 'available' && html`<button class="iconbtn" title="Later" onClick=${() => { A.updateDismissed = u.version; bump(); }}><${Icon} n="close" size="16" /></button>`}</div>
    ${notes.length > 0 && html`<ul>${notes.map((n) => html`<li>${n}</li>`)}</ul>`}
    ${u.error && html`<div style="color:var(--danger, #ff7a7a);font-size:12px">${u.error}</div>`}
    ${u.status === 'available' ? html`<div style="display:flex;gap:8px;justify-content:flex-end">
        <button class="btn ghost" onClick=${() => call('open:url', 'https://github.com/Panos-Jr/Pulse/releases/latest')}>What's new</button>
        <button class="btn primary" onClick=${startUpdate}><${Icon} n="download" size="18" />${updateLabel(u)}</button></div>`
      : html`<div class="dim" style="font-size:12px">${u.status === 'installing' ? 'Installing… Pulse will restart by itself' : `Downloading ${Math.round((u.progress || 0) * 100)}%`}</div>
        <div class="bar"><i style=${`width:${Math.round((u.progress || 0) * 100)}%`}></i></div>`}
  </div>`;
}

// ── Phone sync (Settings) ─────────────────────────────────
function SyncSection() {
  const s = A.sync; const [, tick] = useState(0);
  useEffect(() => { if (!s.pairing) return; const t = setInterval(() => tick((x) => x + 1), 1000); return () => clearInterval(t); }, [!!s.pairing]);
  const left = s.pairing ? Math.max(0, Math.round((s.pairing.expires - Date.now()) / 1000)) : 0;
  const ago = (t) => { if (!t) return 'never synced'; const m = Math.round((Date.now() - t) / 60000); return m < 1 ? 'synced just now' : m < 60 ? `synced ${m} min ago` : m < 1440 ? `synced ${Math.round(m / 60)} h ago` : `synced ${new Date(t).toLocaleDateString()}`; };
  return html`
    <div class="setrow"><div class="grow"><div style="font-weight:600">Let your phones and computers sync with this one</div>
      <div class="sub">Songs, lyrics, liked songs and playlists, both ways, over your Wi-Fi (or Tailscale / ZeroTier). Nothing goes through a cloud.</div></div>
      <button class=${`switch ${s.running ? 'on' : ''}`} onClick=${() => call('sync:enable', !s.running)} /></div>
    ${s.running && html`<div class="setrow"><div class="grow"><div style="font-weight:600">${s.name}</div>
        <div class="sub">Ready on ${(s.reachable || []).length ? s.reachable.map((a) => `${a.host}:${a.port}${a.kind === 'tailscale' ? ' (Tailscale, works away from home)' : ''}`).join(' · ') : `port ${s.port} (no network found)`}</div>
        <div class="sub">Paired phones learn these at each sync and switch between them on their own. To add one by hand: Computer → Addresses on the phone. No new code needed.</div></div>
      <button class="btn primary" onClick=${() => call('sync:pair')}>${s.pairing ? 'New code' : 'Pair a phone or computer'}</button></div>`}
    ${s.pairing && left > 0 && html`<div class="card" style="display:flex;align-items:center;gap:24px;margin:10px 0">
      <div style="font:800 44px/1 ui-monospace,monospace;letter-spacing:10px;color:var(--accent);white-space:nowrap;flex:none">${s.pairing.code.slice(0, 3)} ${s.pairing.code.slice(3)}</div>
      <div class="dim">On your phone: Pulse → ⋮ → <b style="color:var(--text)">Sync with computer</b>, pick this computer and enter this code.<br/>On another computer: Settings → <b style="color:var(--text)">Connect to a computer</b>.<br/>Expires in ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}.</div></div>`}
    ${s.devices.map((d) => html`<div class="setrow" key=${d.id}><${Icon} n="sync" /><div class="grow"><div style="font-weight:600">${d.name}</div><div class="sub">${ago(d.lastSync)}</div></div>
      <button class="btn ghost" onClick=${async () => { if (await ask({ type: 'confirm', title: `Forget ${d.name}?`, text: 'It will need the pairing code again to sync.', ok: 'Forget', danger: true })) call('sync:forget', d.id); }}>Forget</button></div>`)}
    ${s.running && process_platform === 'win32' && html`<p class="dim" style="font-size:12px;margin:8px 0 0">If Windows asks, allow Pulse on private networks so your phone can reach it.</p>`}
    <${PeersSection} />`;
}

/** Other computers: this computer joins theirs like a phone (their code, then sync at start, every 30 min and on demand). */
function PeersSection() {
  const s = A.peers || { peers: [], held: [] };
  const ago = (t) => { if (!t) return 'never synced'; const m = Math.round((Date.now() - t) / 60000); return m < 1 ? 'synced just now' : m < 60 ? `synced ${m} min ago` : m < 1440 ? `synced ${Math.round(m / 60)} h ago` : `synced ${new Date(t).toLocaleDateString()}`; };
  const connect = async () => {
    const r = await ask({ type: 'peerPair', found: null });
    if (!r) return;
    const res = await call('peers:pair', r);
    if (res?.error) toast(res.error, 'error'); else toast(`Paired with ${res.name} · syncing`);
  };
  return html`
    <div class="setrow" style="margin-top:14px"><div class="grow"><div style="font-weight:600">Sync with your other computers</div>
      <div class="sub">This computer joins another Pulse computer like a phone does: songs, likes, lyrics, playlists and covers, both ways. Away from home it works through Tailscale or ZeroTier.</div></div>
      <button class="btn" onClick=${connect}><${Icon} n="desktop" size="18" />Connect to a computer</button></div>
    ${s.peers.map((p) => {
      const busy = s.busy?.id === p.id;
      return html`<div class="setrow" key=${p.id}><${Icon} n="desktop" /><div class="grow"><div style="font-weight:600">${p.name}</div>
        <div class="sub">${busy ? `${s.busy.phase}${s.busy.total ? ` · ${s.busy.done} of ${s.busy.total}` : ''}` : `${ago(p.lastSync)}${p.lastResult ? ` · ${p.lastResult}` : ''}`}</div>
        <div class="sub">${p.host}:${p.port}</div></div>
        <button class="btn" disabled=${!!s.busy} onClick=${() => call('peers:sync', p.id)}>${busy ? 'Syncing…' : 'Sync now'}</button>
        <button class="btn ghost" onClick=${async () => { if (await ask({ type: 'confirm', title: `Stop syncing with ${p.name}?`, text: 'Nothing is deleted. To sync again, pair with its code.', ok: 'Forget', danger: true })) call('peers:forget', p.id); }}>Forget</button></div>`;
    })}
    ${s.peers.length > 0 && html`<div class="setrow"><div class="grow"><div style="font-weight:600">Sync automatically</div><div class="sub">When Pulse starts and every 30 minutes</div></div>
      <button class=${`switch ${s.auto ? 'on' : ''}`} onClick=${() => call('peers:auto', !s.auto)} /></div>`}`;
}
const process_platform = api.platform;

// ── Player bar ────────────────────────────────────────────────
export function PlayerBar() {
  const t = player.track; const a = player.audio; const pos = usePosition(!!t);
  const dur = (a.duration || 0) * 1000; const [drag, setDrag] = useState(null);
  const shown = drag ?? pos; const pct = dur ? (shown / dur) * 100 : 0;
  const vol = a.volume; const s = A.lib.settings;
  return html`<footer class="playerbar">
    <div class="nowmini" onClick=${() => t && ((A.np = true), bump())} title="Open player (L)">
      ${t ? html`<${Art} t=${t} /><div style="min-width:0"><div class="t ellipsis">${t.title}</div><div class="a ellipsis">${t.artist}</div></div>
        <button class=${`iconbtn ${t.liked ? 'on' : ''}`} onClick=${(e) => { e.stopPropagation(); toggleLike(t.id); }}><${Icon} n=${t.liked ? 'heart' : 'heartO'} size="18" /></button>`
      : html`<div class="dim">Nothing playing</div>`}
    </div>
    <div class="center">
      <div class="controls">
        <button class=${`iconbtn ${player.shuffle ? 'on' : ''}`} onClick=${() => player.toggleShuffle()} title="Shuffle (S)"><${Icon} n="shuffle" size="19" /></button>
        <button class="iconbtn" style="color:var(--text)" onClick=${() => player.prev()} title="Previous"><${Icon} n="prev" size="24" /></button>
        <button class="playbtn" onClick=${() => player.toggle()} title="Play / pause (Space)"><${Icon} n=${a.paused ? 'play' : 'pause'} size="22" /></button>
        <button class="iconbtn" style="color:var(--text)" onClick=${() => player.next()} title="Next"><${Icon} n="next" size="24" /></button>
        <button class=${`iconbtn ${player.repeat !== 'off' ? 'on' : ''}`} onClick=${() => player.cycleRepeat()} title="Repeat (R)"><${Icon} n=${player.repeat === 'one' ? 'repeatOne' : 'repeat'} size="19" /></button>
      </div>
      <div class="seek"><span>${fmt(shown)}</span>
        <input type="range" class="slider" min="0" max=${dur || 1} step="100" value=${shown} style=${`--p:${pct}%`}
          onInput=${(e) => setDrag(+e.target.value)} onChange=${(e) => { player.seek(+e.target.value / 1000); setDrag(null); }} />
        <span>${fmt(dur)}</span></div>
    </div>
    <div class="right">
      ${player.sleep && html`<span class="accent" style="font-size:12px;margin-right:4px" title="Sleep timer">⏾ ${player.sleep.label}</span>`}
      <button class=${`iconbtn ${A.np ? 'on' : ''}`} onClick=${() => { A.np = !A.np; bump(); }} title="Lyrics (L)"><${Icon} n="lyrics" size="19" /></button>
      <button class=${`iconbtn ${A.queueOpen ? 'on' : ''}`} onClick=${() => { A.queueOpen = !A.queueOpen; bump(); }} title="Queue (Q)"><${Icon} n="queue" size="19" /></button>
      <button class=${`iconbtn ${s.eq?.enabled ? 'on' : ''}`} onClick=${(e) => { const r = e.currentTarget.getBoundingClientRect(); A.eqOpen = A.eqOpen ? null : { x: r.right, y: r.top }; bump(); }} title="Equalizer, speed & sleep timer"><${Icon} n="eq" size="19" /></button>
      <button class=${`iconbtn ${A.overlayVisible ? 'on' : ''}`} onClick=${() => call('win:overlay')} title="Desktop lyrics (Ctrl+Alt+L)"><${Icon} n="desktop" size="19" /></button>
      <button class="iconbtn" onClick=${() => call('win:mini', true)} title="Mini player"><${Icon} n="mini" size="19" /></button>
      <button class="iconbtn" onClick=${() => player.toggleMute()} title="Mute (M)"><${Icon} n=${vol === 0 ? 'volOff' : 'vol'} size="19" /></button>
      <input type="range" class="slider vol" min="0" max="1" step="0.01" value=${vol} style=${`--p:${vol * 100}%`} onInput=${(e) => { player.setVolume(+e.target.value); saveSettings({ volume: +e.target.value }); bump(); }} />
    </div>
  </footer>`;
}

// ── EQ / speed / sleep popover ────────────────────────────────
export function EqPopover() {
  const s = A.lib.settings; const eq = s.eq; const at = A.eqOpen;
  const set = (patch) => { const next = { ...eq, ...patch }; player.setEq(next); saveSettings({ eq: next }); bump(); };
  return html`<div class="scrim" style="background:transparent" onClick=${closeAll}>
    <div class="popover" style=${`right:${window.innerWidth - at.x}px;bottom:${window.innerHeight - at.y + 10}px;width:520px`} onClick=${(e) => e.stopPropagation()}>
      <div style="display:flex;align-items:center;gap:12px;margin-bottom:6px"><b style="flex:1;font-size:16px">Equalizer</b>
        <select value=${eq.preset} onChange=${(e) => set({ preset: e.target.value, bands: EQ_PRESETS[e.target.value] || eq.bands, enabled: true })}>
          ${[...Object.keys(EQ_PRESETS), ...(EQ_PRESETS[eq.preset] ? [] : ['Custom'])].map((p) => html`<option value=${p} selected=${p === eq.preset}>${p}</option>`)}</select>
        <button class=${`switch ${eq.enabled ? 'on' : ''}`} onClick=${() => set({ enabled: !eq.enabled })} /></div>
      <div class="eq" style=${eq.enabled ? '' : 'opacity:.45'}>
        <div class="band"><span>${eq.preamp > 0 ? '+' : ''}${eq.preamp}</span><input type="range" min="-12" max="12" step="1" value=${eq.preamp} onInput=${(e) => set({ preamp: +e.target.value, enabled: true })} /><span>Pre</span></div>
        ${EQ_FREQS.map((f, i) => html`<div class="band"><span>${eq.bands[i] > 0 ? '+' : ''}${eq.bands[i]}</span>
          <input type="range" min="-12" max="12" step="1" value=${eq.bands[i]} onInput=${(e) => { const b = [...eq.bands]; b[i] = +e.target.value; set({ bands: b, preset: 'Custom', enabled: true }); }} />
          <span>${f >= 1000 ? `${f / 1000}k` : f}</span></div>`)}
      </div>
      <div style="display:flex;gap:18px;margin-top:16px;align-items:center;flex-wrap:wrap">
        <span class="dim"><${Icon} n="speed" size="16" style="vertical-align:-3px" /> Speed</span>
        ${[0.75, 1, 1.25, 1.5].map((r) => html`<button class=${`chip ${Math.abs(player.audio.playbackRate - r) < 0.01 ? 'on' : ''}`} onClick=${() => { player.setSpeed(r); saveSettings({ speed: r }); bump(); }}>${r}×</button>`)}
      </div>
      <div style="display:flex;gap:10px;margin-top:12px;align-items:center;flex-wrap:wrap">
        <span class="dim"><${Icon} n="timer" size="16" style="vertical-align:-3px" /> Sleep</span>
        ${[[null, 'Off'], [15, '15 min'], [30, '30 min'], [60, '1 h'], ['end', 'End of song']].map(([k, l]) => html`<button class=${`chip ${(player.sleep?.label === l || (!player.sleep && k == null)) ? 'on' : ''}`} onClick=${() => { player.setSleep(k); bump(); }}>${l}</button>`)}
      </div>
    </div></div>`;
}

// ── Full-screen player with lyrics + visualizer ───────────────
export function NowPlaying() {
  const t = player.track; const a = player.audio; const pos = usePosition(true);
  const L = A.lyrics; const synced = L.lines.length > 0;
  const idx = currentLineIndex(pos);
  const box = useRef(); const canvas = useRef(); const lastUser = useRef(0);
  const [drag, setDrag] = useState(null);
  useEffect(() => {   // centre the active line, unless the user is scrolling through the lyrics
    const el = box.current; if (!el || idx < 0 || Date.now() - lastUser.current < 3000) return;
    const p = el.children[idx]; if (!p) return;
    el.scrollTo({ top: p.offsetTop - el.clientHeight * 0.38, behavior: 'smooth' });
  }, [idx, L.id]);
  useEffect(() => {   // visualizer
    const c = canvas.current; if (!c) return;
    const g = c.getContext('2d'); let raf;
    const data = new Uint8Array(1024);
    const draw = () => {
      raf = requestAnimationFrame(draw);
      const w = (c.width = c.clientWidth * devicePixelRatio); const h = (c.height = c.clientHeight * devicePixelRatio);
      if (!player.analyser) return;
      player.analyser.getByteFrequencyData(data);
      const n = 96; const bw = w / n;
      const col = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim() || '#9d8cff';
      const grad = g.createLinearGradient(0, h, 0, 0); grad.addColorStop(0, col); grad.addColorStop(1, 'transparent');
      g.fillStyle = grad;
      for (let i = 0; i < n; i++) {
        const k = Math.floor(Math.pow(i / n, 1.7) * 700) + 2;      // log-ish spread
        const v = data[k] / 255; const bh = Math.pow(v, 1.6) * h * 0.95;
        g.beginPath(); g.roundRect(i * bw + bw * 0.18, h - bh, bw * 0.64, bh, bw * 0.3); g.fill();
      }
    };
    draw(); return () => cancelAnimationFrame(raf);
  }, []);
  if (!t) return null;
  const dur = (a.duration || 0) * 1000; const shown = drag ?? pos;
  const hasAny = synced || L.plain;
  return html`<div class="np" onContextMenu=${(e) => openMenu(e, trackMenu([t.id]))}>
    ${artUrl(t) && html`<div class="bg" style=${`background-image:url("${artUrl(t)}")`} />`}<div class="shade" />
    <canvas class="viz" ref=${canvas} />
    <div class="top">
      <button class="iconbtn" style="color:#fff" onClick=${() => { A.np = false; bump(); }} title="Close (Esc)"><${Icon} n="down" size="28" /></button>
      <div class="grow" />
      ${!MAC && html`<div class="winbtns" style="height:46px"><button onClick=${() => call('win:minimize')}><${Icon} n="min" size="16" /></button><button onClick=${() => call('win:maximize')}><${Icon} n="max" size="15" /></button><button class="close" onClick=${() => call('win:close')}><${Icon} n="close" size="17" /></button></div>`}
    </div>
    <div class=${`body ${hasAny || L.loading ? '' : 'nolyrics'}`}>
      <div class="artcol">
        <div class=${`bigart ${a.paused ? 'paused' : ''}`}>${artUrl(t) ? html`<img src=${artUrl(t)} />` : html`<${Icon} n="note" size="90" />`}</div>
        <div class="titles"><h2 class="ellipsis">${t.title}</h2><p class="ellipsis" style="cursor:pointer" onClick=${() => go({ name: 'artist', id: t.artist })}>${t.artist}</p></div>
      </div>
      <div class="lyrics-wrap">
        ${synced && html`<div class="lyrics-tools" title="Nudge if the lyrics run early or late">
          <span>Sync ${L.offset > 0 ? '+' : ''}${(L.offset / 1000).toFixed(1)} s</span>
          <button class="iconbtn" onClick=${() => setLyricsOffset(L.offset - 250)} title="Lyrics earlier"><${Icon} n="minus" size="16" /></button>
          <button class="iconbtn" onClick=${() => setLyricsOffset(L.offset + 250)} title="Lyrics later"><${Icon} n="add" size="16" /></button>
          <button class="iconbtn" onClick=${() => editTrack(t.id)} title="Edit lyrics"><${Icon} n="edit" size="16" /></button></div>`}
        ${synced ? html`<div class="lyrics" ref=${box} onWheel=${() => (lastUser.current = Date.now())}>
            ${L.lines.map((l, i) => html`<p class=${i === idx ? 'on' : i < idx ? 'past' : ''} onClick=${() => { player.seek((l.t - (L.offset || 0)) / 1000); lastUser.current = 0; }}>${l.text || '♪'}</p>`)}</div>`
          : L.plain ? html`<div class="lyrics plain" ref=${box} style="padding:8vh 0">${L.plain.split('\n').map((x) => html`<p>${x || ' '}</p>`)}</div>`
          : html`<div class="nolyr"><div>${L.loading ? html`<div class="spin" style="width:28px;height:28px;margin:auto"></div>` : html`
              <${Icon} n="lyrics" size="44" style="color:#ffffff30" /><p>${t.lyricsState === 2 ? 'No lyrics found online for this song' : 'No lyrics saved yet'}</p>
              <div style="display:flex;gap:8px;justify-content:center"><button class="btn primary" onClick=${() => findLyrics(t.id)}>${t.lyricsState === 2 ? 'Try again' : 'Find lyrics'}</button><button class="btn" onClick=${() => editTrack(t.id)}>Paste lyrics…</button></div>`}</div></div>`}
      </div>
    </div>
    <div class="bottom">
      <div class="seek" style="max-width:900px;margin:0 auto;width:100%"><span>${fmt(shown)}</span>
        <input type="range" class="slider" min="0" max=${dur || 1} step="100" value=${shown} style=${`--p:${dur ? shown / dur * 100 : 0}%`} onInput=${(e) => setDrag(+e.target.value)} onChange=${(e) => { player.seek(+e.target.value / 1000); setDrag(null); }} />
        <span>${fmt(dur)}</span></div>
      <div class="controls">
        <button class=${`iconbtn ${player.shuffle ? 'on' : ''}`} style=${player.shuffle ? '' : 'color:#ffffffb0'} onClick=${() => player.toggleShuffle()}><${Icon} n="shuffle" size="22" /></button>
        <button class="iconbtn" style="color:#fff;width:48px;height:48px" onClick=${() => player.prev()}><${Icon} n="prev" size="32" /></button>
        <button class="playbtn" onClick=${() => player.toggle()}><${Icon} n=${a.paused ? 'play' : 'pause'} /></button>
        <button class="iconbtn" style="color:#fff;width:48px;height:48px" onClick=${() => player.next()}><${Icon} n="next" size="32" /></button>
        <button class=${`iconbtn ${player.repeat !== 'off' ? 'on' : ''}`} style=${player.repeat !== 'off' ? '' : 'color:#ffffffb0'} onClick=${() => player.cycleRepeat()}><${Icon} n=${player.repeat === 'one' ? 'repeatOne' : 'repeat'} size="22" /></button>
      </div>
    </div>
  </div>`;
}

// ── Queue drawer ──────────────────────────────────────────────
export function QueuePanel() {
  const q = player.queue;
  return html`<div class="queue" onClick=${(e) => e.stopPropagation()}>
    <header><h3>Queue</h3><span class="dim" style="margin-right:6px">${q.length ? `${player.index + 1} / ${q.length}` : ''}</span><button class="iconbtn" onClick=${() => { A.queueOpen = false; bump(); }}><${Icon} n="close" /></button></header>
    <div class="list">${!q.length && html`<div class="empty" style="padding:40px 10px">Queue is empty</div>`}
      ${q.map((id, i) => { const t = A.byId.get(id); if (!t) return null; return html`<div key=${`${id}-${i}`} class=${`qi ${i === player.index ? 'cur' : ''}`} style=${i < player.index ? 'opacity:.45' : ''} onClick=${() => player.jump(i)}>
        <${Art} t=${t} /><div style="min-width:0;flex:1"><div class="ellipsis" style="font-weight:600">${t.title}</div><div class="dim ellipsis" style="font-size:12px">${t.artist}</div></div>
        ${i !== player.index && html`<button class="iconbtn x" onClick=${(e) => { e.stopPropagation(); player.removeFromQueue(i); }}><${Icon} n="close" size="16" /></button>`}</div>`; })}
    </div></div>`;
}

// ── Context menu ──────────────────────────────────────────────
export function ContextMenu() {
  const m = A.menu; const ref = useRef(); const [pos, setPos] = useState({ x: m.x, y: m.y });
  useLayoutEffect(() => {
    const r = ref.current.getBoundingClientRect();
    setPos({ x: Math.min(m.x, window.innerWidth - r.width - 8), y: Math.max(8, Math.min(m.y, window.innerHeight - r.height - 8)) });
  }, [m]);
  return html`<div class="scrim" style="background:transparent;animation:none" onClick=${closeAll} onContextMenu=${(e) => { e.preventDefault(); closeAll(); }}>
    <div class="menu" ref=${ref} style=${`left:${pos.x}px;top:${pos.y}px;max-height:${window.innerHeight - 16}px;overflow:auto`} onClick=${(e) => e.stopPropagation()}>
      ${m.items.map((it) => it.sep ? html`<div class="sep" />` : it.header ? html`<div class="sub">${it.header}</div>`
        : html`<button class=${it.danger ? 'danger' : ''} onClick=${() => { closeAll(); it.onClick(); }}>${it.icon && html`<${Icon} n=${it.icon} size="18" />`}<span class="ellipsis">${it.label}</span></button>`)}
    </div></div>`;
}

// ── Dialogs ───────────────────────────────────────────────────
export function Dialog() {
  const d = A.dialog;
  const done = (v) => { A.dialog = null; bump(); d.resolve(v); };
  const [val, setVal] = useState(d.value || '');
  const [form, setForm] = useState(d.track ? { title: d.track.title, artist: d.track.artist, album: d.track.album || '', lyrics: d.lyrics || '' } : null);
  const ref = useRef();
  useEffect(() => { ref.current?.focus(); ref.current?.select?.(); }, []);
  const key = (e) => { if (e.key === 'Escape') done(null); };
  let body;
  if (d.type === 'prompt') body = html`<h3>${d.title}</h3><input ref=${ref} value=${val} onInput=${(e) => setVal(e.target.value)} onKeyDown=${(e) => e.key === 'Enter' && done(val.trim())} />
    <div class="actions"><button class="btn ghost" onClick=${() => done(null)}>Cancel</button><button class="btn primary" onClick=${() => done(val.trim())}>${d.ok || 'OK'}</button></div>`;
  else if (d.type === 'confirm') body = html`<h3>${d.title}</h3><p class="dim">${d.text}</p>
    <div class="actions"><button class="btn ghost" onClick=${() => done(false)}>Cancel</button><button ref=${ref} class=${`btn ${d.danger ? 'danger' : 'primary'}`} onClick=${() => done(true)}>${d.ok || 'OK'}</button></div>`;
  else if (d.type === 'edit') {
    const f = (k) => ({ value: form[k], onInput: (e) => setForm({ ...form, [k]: e.target.value }) });
    body = html`<h3>Edit song</h3>
      <label>Title</label><input ref=${ref} ...${f('title')} />
      <div style="display:grid;grid-template-columns:1fr 1fr;gap:12px"><div><label>Artist</label><input ...${f('artist')} /></div><div><label>Album</label><input ...${f('album')} /></div></div>
      <label>Lyrics — paste plain text, or synced LRC like <span class="kbd">[01:23.45] line</span></label><textarea spellcheck="false" ...${f('lyrics')} />
      <div class="actions"><button class="btn ghost" style="margin-right:auto" onClick=${() => { done(null); findLyrics(d.track.id); }}>Search lyrics online instead</button><button class="btn ghost" onClick=${() => done(null)}>Cancel</button><button class="btn primary" onClick=${() => done(form)}>Save</button></div>`;
  }
  else if (d.type === 'artwork') {
    body = html`<h3>Cover art</h3><p class="dim ellipsis" style="margin-top:-6px">${d.track.title} · ${d.track.artist}</p>
      ${d.results == null ? html`<div class="empty" style="padding:30px"><div class="spin" style="width:30px;height:30px;border-width:3px"></div><div>Looking on Apple Music and Deezer…</div></div>`
        : !d.results.length ? html`<div class="empty" style="padding:24px"><${Icon} n="image" /><div>${d.error || 'No covers found online for this song.'}</div><div class="dim" style="font-size:12px">Tip: fix the title and artist with “Edit info” first, then try again.</div></div>`
        : html`<div class="artgrid">${d.results.map((r) => html`<button class="artpick" onClick=${() => done(r)} title=${`${r.artist} – ${r.title}${r.album ? ` (${r.album})` : ''} · ${r.source}`}>
            <img src=${r.thumb || r.url} loading="lazy" /><span class="ellipsis">${r.album || r.title}</span><span class="dim ellipsis">${r.artist} · ${r.source}</span></button>`)}</div>`}
      <div class="actions"><button class="btn ghost" style="margin-right:auto" onClick=${() => done('file')}><${Icon} n="folder" size="18" />Choose an image file…</button><button class="btn ghost" onClick=${() => done(null)}>Cancel</button></div>`;
  }
  else if (d.type === 'held') {
    body = html`<h3>${d.title}</h3><p class="dim" style="margin-top:-6px">Remove them from this computer too? If you keep them, they go back to the other computer.</p>
      <div class="dupes" style="max-height:34vh">${d.songs.map((t) => html`<div class="duprow" style="cursor:default"><div style="flex:1;min-width:0"><div class="ellipsis">${t.title}</div><div class="dim ellipsis" style="font-size:12px">${t.artist}</div></div></div>`)}</div>
      <div class="actions"><button class="btn ghost" onClick=${() => done(null)}>Later</button><button class="btn" onClick=${() => done('keep')}>Keep & send back</button>
        <button ref=${ref} class="btn danger" onClick=${() => done('remove')}>Remove here too</button></div>`;
  }
  else if (d.type === 'peerPair') {
    if (d.found === null) { d.found = []; call('peers:discover').then((f) => { d.found = f; d.looked = true; bump(); }); }
    const f = form || { host: '', port: '47800', code: '' };
    const set = (k) => (e) => setForm({ ...f, [k]: e.target.value });
    const ready = f.host && f.port && f.code.replace(/\D/g, '').length === 6;
    body = html`<h3>Connect to a computer</h3>
      <p class="dim" style="margin-top:-6px">On the other computer: Settings → Sync → <b>Pair a phone or computer</b>. Pick it below (or type its address) and enter the code it shows.</p>
      <div class="dupes" style="max-height:26vh">${d.found.map((c) => html`<div class=${`duprow ${f.host === c.host && +f.port === c.port ? 'on' : ''}`} onClick=${() => setForm({ ...f, host: c.host, port: String(c.port) })}>
          <${Icon} n="sync" size="18" /><div style="flex:1;min-width:0"><div class="ellipsis">${c.name}</div><div class="dim" style="font-size:12px">${c.host}:${c.port}</div></div>
          ${f.host === c.host && +f.port === c.port && html`<span class="accent" style="font-size:12px">Selected</span>`}</div>`)}
        ${!d.looked ? html`<div class="dim" style="padding:6px">Looking for computers…</div>` : !d.found.length ? html`<div class="dim" style="padding:6px">None found on this network. Type the address instead (a Tailscale or ZeroTier address works too).</div>` : null}</div>
      <div style="display:grid;grid-template-columns:2fr 1fr;gap:12px"><div><label>Address</label><input value=${f.host} onInput=${set('host')} placeholder="192.168.1.20" /></div>
        <div><label>Port</label><input value=${f.port} onInput=${set('port')} /></div></div>
      <label>Code</label><input ref=${ref} value=${f.code} onInput=${set('code')} placeholder="123 456" onKeyDown=${(e) => e.key === 'Enter' && ready && done({ host: f.host.trim(), port: +f.port, code: f.code })} />
      <div class="actions"><button class="btn ghost" onClick=${() => done(null)}>Cancel</button><button class="btn primary" disabled=${!ready} onClick=${() => done({ host: f.host.trim(), port: +f.port, code: f.code })}>Connect</button></div>`;
  }
  else if (d.type === 'duplicates') {
    const flip = (id) => { if (d.remove.has(id)) d.remove.delete(id); else d.remove.add(id); bump(); };
    const n = d.remove.size;
    body = html`<h3>Duplicate songs</h3><p class="dim" style="margin-top:-6px">The best copy of each (likes, lyrics, cover) is kept. Ticked songs are removed here and on your other devices.</p>
      <div class="dupes">${d.groups.map((g) => html`<div class="dupgroup"><div class="duphead">${g.exact ? 'Same file' : 'Same song, different files'}</div>
        ${g.ids.map((id) => { const t = A.byId.get(id); if (!t) return null; return html`<div class="duprow" onClick=${() => flip(id)}>
          <input type="checkbox" checked=${d.remove.has(id)} onClick=${(e) => e.stopPropagation()} onChange=${() => flip(id)} />
          <${Art} t=${t} size="34" /><div style="flex:1;min-width:0"><div class="ellipsis">${t.title}</div><div class="dim ellipsis" style="font-size:12px">${t.artist}${t.album ? ` · ${t.album}` : ''} · ${fmt(t.durationMs)}${t.liked ? ' · ♥' : ''}${t.hasLyrics ? ' · lyrics' : ''}</div></div>
          <span class="dim" style="font-size:12px">${d.remove.has(id) ? 'Remove' : 'Keep'}</span></div>`; })}</div>`)}</div>
      <div class="actions"><button class="btn ghost" onClick=${() => done(null)}>Cancel</button><button class="btn danger" disabled=${!n} onClick=${() => done([...d.remove])}>Remove ${n} song${n === 1 ? '' : 's'}</button></div>`;
  }
  return html`<div class="scrim" onMouseDown=${(e) => e.target === e.currentTarget && done(d.type === 'confirm' ? false : null)} onKeyDown=${key}>
    <div class=${`dialog ${['edit', 'artwork', 'duplicates', 'peerPair', 'held'].includes(d.type) ? 'wide' : ''}`}>${body}</div></div>`;
}

// ── Command palette (Ctrl+K) ──────────────────────────────────
export function Palette() {
  const [q, setQ] = useState(''); const [hl, setHl] = useState(0); const ref = useRef();
  useEffect(() => ref.current?.focus(), []);
  const actions = [
    ['Play / pause', 'play', () => player.toggle(), 'Space'], ['Next song', 'next', () => player.next()], ['Previous song', 'prev', () => player.prev()],
    ['Shuffle all songs', 'shuffle', () => playIds(A.lib.tracks.map((t) => t.id), null, { shuffle: true })],
    ['Search online', 'globe', () => go({ name: 'search' })], ['Downloads', 'download', () => go({ name: 'downloads' })],
    ['Full-screen lyrics', 'lyrics', () => { A.np = true; }, 'L'], ['Desktop lyrics', 'desktop', () => call('win:overlay'), 'Ctrl+Alt+L'],
    ['Mini player', 'mini', () => call('win:mini', true)], ['New playlist', 'add', () => newPlaylist(), 'Ctrl+N'],
    ['Import folder…', 'folder', () => call('import:folder')], ['Import files…', 'import', () => call('import:files')],
    ['Find all missing lyrics', 'lyrics', () => { call('lyrics:fetchAll', true); toast('Finding lyrics in the background'); }],
    ['Find all missing artwork', 'image', () => findMissingArt()],
    ['Find duplicate songs', 'copy', () => findDuplicates()],
    ['Change cover art of this song', 'image', () => player.current && changeArt(player.current)],
    ['Open music folder', 'folder', () => call('open:musicDir')], ['Liked songs', 'heart', () => go({ name: 'liked' })],
    ['Insights', 'sparkle', () => go({ name: 'insights' })], ['Settings', 'settings', () => go({ name: 'settings' })],
    ['Sleep in 30 minutes', 'timer', () => { player.setSleep(30); toast('Sleep timer: 30 min'); }],
    ['Update download engine', 'refresh', () => call('engine:update').then((r) => toast(r?.ok ? `Engine: ${r.version}` : 'Update failed', r?.ok ? 'ok' : 'error'))],
  ].map(([label, icon, run, hint]) => ({ label, icon, run, hint }));
  const n = q.trim().toLowerCase();
  const items = useMemo(() => {
    if (/^https?:\/\//.test(q.trim())) return [{ label: `Download ${q.trim()}`, icon: 'download', run: () => addDownload(q.trim()) }];
    const acts = actions.filter((x) => !n || x.label.toLowerCase().includes(n));
    const pls = A.lib.playlists.filter((p) => n && p.name.toLowerCase().includes(n)).map((p) => ({ label: p.name, icon: 'playlist', hint: 'Playlist', run: () => go({ name: 'playlist', id: p.id }) }));
    const songs = n ? A.lib.tracks.filter((t) => `${t.title} ${t.artist}`.toLowerCase().includes(n)).slice(0, 30).map((t) => ({ track: t, run: () => playIds([t.id], t.id) })) : [];
    const web = n ? [{ label: `Search online for “${q.trim()}”`, icon: 'globe', run: () => { A.search.q = q.trim(); go({ name: 'search' }); runSearch(); } }] : [];
    return [...songs.slice(0, 8), ...pls, ...acts, ...songs.slice(8), ...web];
  }, [q, A.lib]);
  const run = (it) => { if (!it) return; A.palette = false; bump(); it.run(); bump(); };
  return html`<div class="scrim" onMouseDown=${(e) => e.target === e.currentTarget && closeAll()}>
    <div class="palette">
      <input ref=${ref} autoFocus placeholder="Play a song, run a command, paste a link…" value=${q} onInput=${(e) => { setQ(e.target.value); setHl(0); }}
        onKeyDown=${(e) => { if (e.key === 'ArrowDown') { e.preventDefault(); setHl(Math.min(hl + 1, items.length - 1)); } else if (e.key === 'ArrowUp') { e.preventDefault(); setHl(Math.max(hl - 1, 0)); } else if (e.key === 'Enter') run(items[hl]); else if (e.key === 'Escape') closeAll(); }} />
      <div class="list">${items.map((it, i) => html`<div class=${`item ${i === hl ? 'hl' : ''}`} onMouseMove=${() => setHl(i)} onClick=${() => run(it)}>
        ${it.track ? html`<${Art} t=${it.track} /><div style="min-width:0"><div class="ellipsis">${it.track.title}</div><div class="dim ellipsis" style="font-size:12px">${it.track.artist}</div></div><span class="hint">Song</span>`
          : html`<${Icon} n=${it.icon} size="18" /><span>${it.label}</span>${it.hint && html`<span class="hint">${it.hint}</span>`}`}</div>`)}
        ${!items.length && html`<div class="dim" style="padding:14px">No matches</div>`}</div>
    </div></div>`;
}

export function Toasts() {
  return html`<div class="toasts">${A.toasts.map((t) => html`<div key=${t.id} class=${`toast ${t.kind}`}><${Icon} n=${t.kind === 'error' ? 'error' : 'check'} size="18" />${t.text}</div>`)}</div>`;
}
