'use strict';
// Pure helpers shared by the main process. Ported from the Android app (same behaviour, same tests).

const MARK = '@@PULSE@@';
const SEP = '@@|@@';
const NOW = '@@NOW@@';

const DOWNLOAD_FIELDS = [
  'filepath', 'id', 'extractor_key', 'title', 'artists.0,artist,uploader,channel', 'track',
  'duration', 'webpage_url', 'playlist_title', 'playlist_index', 'album',
];
const SEARCH_FIELDS = ['id', 'title', 'uploader,channel,artist', 'duration', 'webpage_url,url', 'thumbnail,thumbnails.-1.url'];

const template = (fields) => MARK + fields.map((f) => `%(${f})s`).join(SEP);
const na = (s) => (s && s.trim() && s !== 'NA' ? s.trim() : null);

// ── Title cleanup ───────────────────────────────────────────
const NOISE = /\s*[(\[](?:[^)\]]*?\b(?:official|video|audio|lyrics?|visuali[sz]er|hd|hq|4k|mv|m\/v|free\s*(?:download|dl))\b[^)\]]*?)[)\]]/gi;
const CHANNEL_SUFFIX = /\s*(?:-\s*Topic|VEVO|Official)$/i;
function cleanMeta(rawTitle, uploader) {
  const t = rawTitle.replace(NOISE, '').replace(/\s+/g, ' ').trim();
  const i = dashOutsideBrackets(t);
  if (i > 0) return { title: t.slice(i + 1).trim(), artist: t.slice(0, i).trim() };
  return { title: t, artist: (uploader || '').replace(CHANNEL_SUFFIX, '').trim() };
}

// ── yt-dlp output ───────────────────────────────────────────
/** Index of the first " - " that isn't inside (…) or […], or -1. */
function dashOutsideBrackets(t) {
  let depth = 0;
  for (let i = 1; i < t.length - 1; i++) {
    const c = t[i];
    if (c === '(' || c === '[') depth++;
    else if (c === ')' || c === ']') depth = Math.max(0, depth - 1);
    else if (depth === 0 && '-–—'.includes(c) && /\s/.test(t[i - 1]) && /\s/.test(t[i + 1])) return i;
  }
  return -1;
}

function parseDownload(line) {
  if (!line.startsWith(MARK)) return null;
  const p = line.slice(MARK.length).split(SEP);
  if (p.length < DOWNLOAD_FIELDS.length) return null;
  const path = na(p[0]);
  if (!path) return null;
  const { title, artist } = cleanMeta(na(p[5]) || na(p[3]) || 'Unknown', na(p[4]) || 'Unknown artist');
  const extractor = na(p[2]) || 'Generic';
  const id = na(p[1]) || String(Math.abs(hash(path)));
  return {
    path, id, extractor, key: `${extractor}_${id}`, title, artist,
    durationMs: Math.round((parseFloat(p[6]) || 0) * 1000),
    pageUrl: na(p[7]), playlist: na(p[8]), playlistIndex: parseInt(p[9], 10) || null, album: na(p[10]),
  };
}

const SOURCES = {
  youtube: { label: 'YouTube', prefix: 'ytsearch25:', extractor: 'Youtube' },
  soundcloud: { label: 'SoundCloud', prefix: 'scsearch25:', extractor: 'Soundcloud' },
};
function parseSearch(line, source) {
  if (!line.startsWith(MARK)) return null;
  const p = line.slice(MARK.length).split(SEP);
  if (p.length < 5) return null;
  const id = na(p[0]); const url = na(p[4]);
  if (!id || !url) return null;
  const s = SOURCES[source];
  let thumb = na(p[5]);
  if (source === 'youtube') thumb = `https://i.ytimg.com/vi/${id}/mqdefault.jpg`;
  else if (thumb) thumb = thumb.replace('-original.', '-t300x300.');
  return {
    id, key: `${s.extractor}_${id}`, title: na(p[1]) || 'Untitled', artist: na(p[2]) || '',
    durationSec: Math.round(parseFloat(p[3]) || 0), url, thumbnail: thumb, source,
  };
}

const ITEM = /\[download] Downloading (?:item|video) (\d+) of (\d+)/;
const PCT = /\[download]\s+([\d.]+)%/;
const parseItem = (l) => { const m = ITEM.exec(l); return m ? [+m[1], +m[2]] : null; };
const parsePercent = (l) => { const m = PCT.exec(l); return m ? parseFloat(m[1]) : null; };

// ── Spotify ─────────────────────────────────────────────────
function decodeEntities(s) {
  return s.replace(/&#(\d+);/g, (_, d) => String.fromCharCode(+d))
    .replace(/&#x([0-9a-f]+);/gi, (_, h) => String.fromCharCode(parseInt(h, 16)))
    .replace(/&quot;/g, '"').replace(/&apos;|&#39;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}
function meta(html, key) {
  const esc = key.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const m = new RegExp(`<meta (?:property|name)="${esc}" content="([^"]*)"`).exec(html);
  return m ? decodeEntities(m[1]).trim() || null : null;
}
function parseSpotify(html) {
  const title = meta(html, 'og:title');
  if (!title) return null;
  let artist = meta(html, 'music:musician_description') || (meta(html, 'og:description') || '').split(' · ')[0] || '';
  artist = artist.split(',')[0].trim();
  return { title, artist, durationSec: parseInt(meta(html, 'music:duration'), 10) || 0 };
}

/**
 * A Spotify playlist or album from its embed page (open.spotify.com/embed/playlist/<id>): name and songs.
 * The page carries the whole album, or the first 100 songs of a playlist. Null if the page changed.
 */
function parseSpotifyList(html) {
  const m = /<script id="__NEXT_DATA__" type="application\/json">([\s\S]*?)<\/script>/.exec(html || '');
  if (!m) return null;
  let e; try { e = JSON.parse(m[1])?.props?.pageProps?.state?.data?.entity; } catch { return null; }
  if (!e || !Array.isArray(e.trackList) || !['playlist', 'album'].includes(e.type)) return null;
  const tracks = e.trackList.filter((t) => t && t.title && (t.entityType || 'track') === 'track').map((t, i) => ({
    spotifyId: String(t.uri || '').split(':').pop() || null,
    title: String(t.title).trim(),
    artist: String(t.subtitle || '').replace(/\u00a0/g, ' ').split(',')[0].trim(),
    durationSec: Math.round((+t.duration || 0) / 1000),
    index: i + 1,
  }));
  return { type: e.type, name: String(e.name || e.title || 'Spotify playlist').trim(), tracks, maybeMore: e.type === 'playlist' && tracks.length >= 100 };
}
/** {type, id} of a Spotify playlist or album link, or null. */
function spotifyList(url) {
  const m = /open\.spotify\.com\/(?:intl-[\w-]+\/)?(?:embed\/)?(playlist|album)\/([A-Za-z0-9]+)/.exec(url || '');
  return m ? { type: m[1], id: m[2] } : null;
}

// ── Errors ──────────────────────────────────────────────────
function isYoutubeBlock(raw) {
  const s = (raw || '').toLowerCase();
  return ['403', 'not a bot', 'requested format is not available', 'signature', 'challenge',
    'javascript runtime', 'po token', 'only images are available'].some((k) => s.includes(k));
}
function friendlyError(raw) {
  const s = raw || ''; const l = s.toLowerCase();
  if (l.includes('drm protected')) return "This track is DRM-protected and can't be downloaded.";
  if (l.includes('not a bot')) return 'YouTube wants a bot check from this network. Try again later or from another network.';
  if (l.includes('429') || l.includes('too many requests')) return 'Too many requests right now. Try again in a few minutes.';
  if (l.includes('403')) return 'YouTube refused the download. The engine was updated, try again shortly.';
  if (l.includes('private video') || l.includes('video unavailable')) return 'This track is unavailable or private.';
  if (l.includes('unsupported url')) return "That site or link isn't supported.";
  if (l.includes('requested format') || l.includes('no video formats')) return 'No downloadable audio was found for this link.';
  if (/unable to download webpage|failed to resolve|timed out|network is unreachable|getaddrinfo/.test(l)) return 'Network problem. Check your connection.';
  const last = s.split('\n').reverse().find((x) => x.includes('ERROR'));
  if (last) return last.replace(/^.*?ERROR:\s*(\[[^\]]+]\s*)?([\w-]+:\s*)?/, '').slice(0, 200);
  return (s.trim().split('\n').pop() || 'Download failed.').slice(0, 200);
}

// ── Lyrics (LRC) ────────────────────────────────────────────
const STAMP = /\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]/g;
function parseLrc(lrc) {
  if (!lrc) return [];
  const off = /\[offset:\s*([+-]?\d+)]/i.exec(lrc);
  const offset = off ? parseInt(off[1], 10) : 0;
  const out = [];
  for (const raw of lrc.split('\n')) {
    const stamps = [...raw.matchAll(STAMP)];
    if (!stamps.length) continue;
    const last = stamps[stamps.length - 1];
    const text = raw.slice(last.index + last[0].length).trim();
    for (const s of stamps) {
      const f = s[3] || '';
      const ms = f.length === 0 ? 0 : f.length === 1 ? +f * 100 : f.length === 2 ? +f * 10 : +f;
      out.push({ t: Math.max(0, +s[1] * 60000 + +s[2] * 1000 + ms - offset), text });
    }
  }
  return out.sort((a, b) => a.t - b.t);
}

// ── Files ───────────────────────────────────────────────────
const AUDIO_EXT = new Set(['mp3', 'm4a', 'aac', 'opus', 'ogg', 'oga', 'flac', 'wav', 'webm', 'mka', 'weba', 'aiff', 'aif']);
const ext = (n) => (n.includes('.') ? n.split('.').pop().toLowerCase() : '');
const isAudio = (n) => AUDIO_EXT.has(ext(n));
const MIME = { m4a: 'audio/mp4', aac: 'audio/aac', opus: 'audio/ogg', ogg: 'audio/ogg', oga: 'audio/ogg', mp3: 'audio/mpeg',
  flac: 'audio/flac', wav: 'audio/wav', webm: 'audio/webm', weba: 'audio/webm', mka: 'audio/x-matroska', aiff: 'audio/aiff', aif: 'audio/aiff',
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', webp: 'image/webp', gif: 'image/gif' };
const mime = (e) => MIME[e] || 'application/octet-stream';

function fileName(artist, title, e) {
  const raw = [artist, title].filter((x) => x && x.trim()).join(' - ');
  const clean = raw.replace(/[\\/:*?"<>|\u0000-\u001F]/g, '_').replace(/\s+/g, ' ').trim().replace(/\.+$/, '').slice(0, 120).trim();
  return `${clean || 'Track'}.${e}`;
}
function guessFromFileName(name) {
  const base = name.replace(/\.[^.]+$/, '').replace(/_/g, ' ').replace(/^\s*\d{1,3}\s*(?:[-.)]\s*|\s+)/, '').trim();
  return cleanMeta(base, '');
}
function hash(s) { let h = 0; for (let i = 0; i < s.length; i++) h = (Math.imul(31, h) + s.charCodeAt(i)) | 0; return h; }
const localId = (path) => {
  const p = process.platform === 'win32' || process.platform === 'darwin' ? path.toLowerCase() : path;
  return `Local_${(hash(p) >>> 0).toString(16)}${(hash([...p].reverse().join('')) >>> 0).toString(16)}`;
};

module.exports = {
  MARK, SEP, NOW, DOWNLOAD_FIELDS, SEARCH_FIELDS, SOURCES, template, cleanMeta, parseDownload, parseSearch,
  parseItem, parsePercent, parseSpotify, parseSpotifyList, spotifyList, decodeEntities, isYoutubeBlock, friendlyError, parseLrc,
  isAudio, ext, mime, fileName, guessFromFileName, localId,
};
