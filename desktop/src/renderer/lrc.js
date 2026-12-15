// Shared by the main window and the desktop-lyrics overlay.
const STAMP = /\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]/g;
export function parseLrc(lrc) {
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
export function activeIndex(lines, ms) {
  let lo = 0; let hi = lines.length - 1; let ans = -1;
  while (lo <= hi) { const mid = (lo + hi) >> 1; if (lines[mid].t <= ms) { ans = mid; lo = mid + 1; } else hi = mid - 1; }
  return ans;
}
export const fmt = (ms) => {
  const s = Math.max(0, Math.floor((ms || 0) / 1000));
  return s >= 3600 ? `${Math.floor(s / 3600)}:${String(Math.floor(s % 3600 / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}` : `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
};
