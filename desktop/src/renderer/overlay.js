// Floating, transparent, always-on-top karaoke line. The current line fills with colour as it's sung.
const $ = (id) => document.getElementById(id);
let s = null; let at = 0; let lastText = null; let fs = 34;
window.pulse.call('overlay:state').then((o) => { fs = o.fontSize || 34; document.documentElement.style.setProperty('--fs', `${fs}px`); document.body.classList.toggle('unlocked', !o.locked); });
const setFs = (d) => { fs = Math.max(18, Math.min(72, fs + d)); document.documentElement.style.setProperty('--fs', `${fs}px`); window.pulse.call('overlay:state').then((o) => window.pulse.call('settings:set', { overlay: { ...o, visible: undefined, fontSize: fs } })); };
$('smaller').onclick = () => setFs(-4); $('bigger').onclick = () => setFs(4);
$('lock').onclick = () => window.pulse.call('overlay:lock', true);
$('close').onclick = () => window.pulse.call('win:overlay', false);
window.pulse.on('overlay:locked', (l) => document.body.classList.toggle('unlocked', !l));
window.pulse.on('player:state', (st) => {
  s = st; at = performance.now();
  if (st.accent) document.documentElement.style.setProperty('--accent', st.accent);
  const text = st.hasSynced ? (st.line || '♪') : st.title ? `${st.title} — ${st.artist}` : 'Pulse';
  if (text !== lastText) {
    lastText = text;
    $('base').textContent = text; $('fill').textContent = text;
    $('line').classList.remove('fade'); void $('line').offsetWidth; $('line').classList.add('fade');
  }
  $('next').textContent = st.hasSynced ? st.next || '' : st.title ? 'No synced lyrics for this song' : '';
});
(function tick() {
  if (s?.hasSynced && s.lineEnd > s.lineStart) {
    const pos = s.position + (s.playing ? performance.now() - at : 0);
    const p = Math.max(0, Math.min(1, (pos - s.lineStart) / (s.lineEnd - s.lineStart)));
    $('fill').style.width = `${$('base').offsetWidth * p}px`;
  } else $('fill').style.width = '0px';
  requestAnimationFrame(tick);
})();
