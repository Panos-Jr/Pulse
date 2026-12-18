const $ = (id) => document.getElementById(id);
const PLAY = 'M8 5.14v13.72a1 1 0 0 0 1.52.85l10.29-6.86a1 1 0 0 0 0-1.7L9.52 4.29A1 1 0 0 0 8 5.14z';
const PAUSE = 'M7 5h3a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1zm7 0h3a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z';
let state = null; let lastArt = null; let at = 0;
document.querySelectorAll('[data-c]').forEach((b) => b.addEventListener('click', () => window.pulse.command(b.dataset.c)));
$('expand').onclick = () => window.pulse.command('expand');
$('art').onclick = () => window.pulse.command('expand');   // the artwork opens the full player too
$('bar').onclick = (e) => { if (!state?.duration) return; const r = e.currentTarget.getBoundingClientRect(); window.pulse.command({ seek: (e.clientX - r.left) / r.width * state.duration }); };
// volume: slider, mute button, or the mouse wheel anywhere on the controls
const VOL_ON = 'M3 9v6h4l5 5V4L7 9H3zm13.5 3A4.5 4.5 0 0 0 14 8v8a4.47 4.47 0 0 0 2.5-4z';
const VOL_OFF = 'M16.5 12A4.5 4.5 0 0 0 14 8v2.18l2.45 2.45c.03-.2.05-.41.05-.63zM19 12c0 .94-.2 1.82-.54 2.64l1.51 1.51A8.8 8.8 0 0 0 21 12c0-4.28-2.99-7.86-7-8.77v2.06c2.89.86 5 3.54 5 6.71zM4.27 3 3 4.27 7.73 9H3v6h4l5 5v-6.73l4.25 4.25c-.67.52-1.42.93-2.25 1.18v2.06a8.99 8.99 0 0 0 3.69-1.81L19.73 21 21 19.73l-9-9L4.27 3zM12 4 9.91 6.09 12 8.18V4z';
let dragging = false;
const showVol = (v) => { $('vol').value = v; $('vol').style.setProperty('--p', `${v * 100}%`); $('volicon').setAttribute('d', v > 0 ? VOL_ON : VOL_OFF); };
$('vol').addEventListener('input', (e) => { dragging = true; showVol(+e.target.value); window.pulse.command({ volume: +e.target.value }); });
$('vol').addEventListener('change', () => { dragging = false; });
$('mute').onclick = () => window.pulse.command('mute');
document.querySelector('.controls').addEventListener('wheel', (e) => {
  e.preventDefault();
  const v = Math.max(0, Math.min(1, (state?.volume ?? +$('vol').value) + (e.deltaY < 0 ? 0.05 : -0.05)));
  showVol(v); window.pulse.command({ volume: v });
}, { passive: false });
window.addEventListener('keydown', (e) => { if (e.key === ' ') { e.preventDefault(); window.pulse.command('toggle'); } });
window.pulse.on('player:state', (s) => {
  state = s; at = performance.now();
  $('t').textContent = s.title || 'Nothing playing'; $('a').textContent = s.artist || '';
  $('line').textContent = s.line || '';
  $('pp').setAttribute('d', s.playing ? PAUSE : PLAY);
  $('like').classList.toggle('on', !!s.liked);
  if (s.volume != null && !dragging) showVol(s.volume);
  if (s.accent) document.documentElement.style.setProperty('--accent', s.accent);
  if (s.art !== lastArt) {
    lastArt = s.art;
    $('art').innerHTML = s.art ? `<img src="${s.art}">` : '';
    $('bg').style.backgroundImage = s.art ? `url("${s.art}")` : '';
  }
});
(function tick() {
  if (state?.duration) {
    const p = state.position + (state.playing ? performance.now() - at : 0);
    $('prog').style.width = `${Math.min(100, p / state.duration * 100)}%`;
  }
  requestAnimationFrame(tick);
})();
