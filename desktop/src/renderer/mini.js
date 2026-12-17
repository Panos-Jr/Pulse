const $ = (id) => document.getElementById(id);
const PLAY = 'M8 5.14v13.72a1 1 0 0 0 1.52.85l10.29-6.86a1 1 0 0 0 0-1.7L9.52 4.29A1 1 0 0 0 8 5.14z';
const PAUSE = 'M7 5h3a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1zm7 0h3a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z';
let state = null; let lastArt = null; let at = 0;
document.querySelectorAll('[data-c]').forEach((b) => b.addEventListener('click', () => window.pulse.command(b.dataset.c)));
$('expand').onclick = () => window.pulse.command('expand');
$('art').onclick = () => window.pulse.command('expand');   // the artwork opens the full player too
$('bar').onclick = (e) => { if (!state?.duration) return; const r = e.currentTarget.getBoundingClientRect(); window.pulse.command({ seek: (e.clientX - r.left) / r.width * state.duration }); };
window.addEventListener('keydown', (e) => { if (e.key === ' ') { e.preventDefault(); window.pulse.command('toggle'); } });
window.pulse.on('player:state', (s) => {
  state = s; at = performance.now();
  $('t').textContent = s.title || 'Nothing playing'; $('a').textContent = s.artist || '';
  $('line').textContent = s.line || '';
  $('pp').setAttribute('d', s.playing ? PAUSE : PLAY);
  $('like').classList.toggle('on', !!s.liked);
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
