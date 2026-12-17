// Audio engine: queue, shuffle/repeat, 10-band EQ, analyser (visualizer), speed, sleep timer, OS media controls.
export const EQ_FREQS = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
export const EQ_PRESETS = {
  Flat: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  'Bass boost': [6, 5, 4, 2, 0, 0, 0, 0, 0, 0],
  'Treble boost': [0, 0, 0, 0, 0, 1, 2, 4, 5, 6],
  Vocal: [-2, -2, -1, 1, 3, 4, 3, 1, 0, -1],
  Rock: [4, 3, 2, 0, -1, -1, 1, 3, 4, 4],
  Electronic: [5, 4, 1, 0, -2, 1, 0, 2, 4, 5],
  Acoustic: [3, 3, 2, 1, 1, 1, 2, 3, 2, 1],
  Loudness: [5, 4, 2, 0, -1, 0, 1, 3, 4, 5],
  'Late night': [-3, -2, -1, 0, 1, 2, 2, 1, -1, -3],
};

const shuffled = (a) => { const b = [...a]; for (let i = b.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [b[i], b[j]] = [b[j], b[i]]; } return b; };

export class Player {
  constructor({ getTrack, onPlayed }) {
    this.getTrack = getTrack; this.onPlayed = onPlayed;
    this.audio = new Audio();
    this.audio.crossOrigin = 'anonymous';
    this.audio.preload = 'auto';
    this.original = []; this.queue = []; this.index = -1;
    this.shuffle = false; this.repeat = 'off';
    this.subs = new Set(); this.sleep = null; this.counted = false; this.ctx = null;
    this.eq = { enabled: false, preamp: 0, bands: EQ_PRESETS.Flat };
    const a = this.audio;
    for (const ev of ['play', 'pause', 'loadedmetadata', 'ratechange', 'volumechange']) a.addEventListener(ev, () => this.emit());
    a.addEventListener('timeupdate', () => {
      if (!this.counted && a.currentTime > Math.min(30, (a.duration || 60) / 2)) { this.counted = true; this.onPlayed?.(this.current); }
      if (this.sleep?.at && Date.now() >= this.sleep.at) { this.fadeOutAndPause(); this.sleep = null; this.emit(); }
      this.positionState();
    });
    a.addEventListener('ended', () => this.onEnded());
    a.addEventListener('error', () => { this.error = 'Could not play this file'; this.emit(); if (this.queue.length > 1) setTimeout(() => this.next(true), 600); });
    this.setupMediaSession();
  }

  // ── Web Audio graph (lazy: needs a user gesture) ──
  graph() {
    if (this.ctx) return;
    const ctx = this.ctx = new AudioContext({ latencyHint: 'playback' });
    const src = ctx.createMediaElementSource(this.audio);
    this.pre = ctx.createGain();
    this.filters = EQ_FREQS.map((f, i) => {
      const b = ctx.createBiquadFilter();
      b.type = i === 0 ? 'lowshelf' : i === EQ_FREQS.length - 1 ? 'highshelf' : 'peaking';
      b.frequency.value = f; b.Q.value = 1.1;
      return b;
    });
    this.analyser = ctx.createAnalyser();
    this.analyser.fftSize = 2048; this.analyser.smoothingTimeConstant = 0.82;
    let node = src.connect(this.pre);
    for (const f of this.filters) node = node.connect(f);
    node.connect(this.analyser);
    this.analyser.connect(ctx.destination);
    this.applyEq();
  }
  setEq(eq) { this.eq = { ...this.eq, ...eq }; this.applyEq(); }
  applyEq() {
    if (!this.ctx) return;
    const on = this.eq.enabled;
    const t = this.ctx.currentTime;
    this.pre.gain.setTargetAtTime(on ? 10 ** (this.eq.preamp / 20) : 1, t, 0.03);
    this.filters.forEach((f, i) => f.gain.setTargetAtTime(on ? this.eq.bands[i] || 0 : 0, t, 0.03));
  }

  // ── State ──
  get current() { return this.queue[this.index] || null; }
  get track() { return this.current && this.getTrack(this.current); }
  subscribe(fn) { this.subs.add(fn); return () => this.subs.delete(fn); }
  emit() { for (const fn of this.subs) fn(this); }
  snapshot() {
    return { ids: this.original, index: Math.max(0, this.original.indexOf(this.current)), position: this.audio.currentTime || 0, shuffle: this.shuffle, repeat: this.repeat };
  }

  // ── Queue ──
  playList(ids, startId, { shuffle } = {}) {
    if (!ids.length) return;
    if (shuffle != null) this.shuffle = shuffle;
    this.original = [...ids];
    const start = startId ?? (this.shuffle ? ids[Math.floor(Math.random() * ids.length)] : ids[0]);
    this.queue = this.shuffle ? [start, ...shuffled(ids.filter((x) => x !== start))] : [...ids];
    this.index = this.queue.indexOf(start);
    this.load(true);
  }
  restore({ ids = [], index = 0, position = 0, shuffle = false, repeat = 'off' }) {
    const valid = ids.filter((id) => this.getTrack(id));
    if (!valid.length) return;
    this.shuffle = false; this.repeat = repeat; this.original = valid; this.queue = [...valid];
    this.index = Math.min(index, valid.length - 1);
    if (shuffle) this.toggleShuffle();
    this.load(false, position);
  }
  load(autoplay, position = 0) {
    const t = this.track;
    if (!t) return;
    this.error = null; this.counted = false;
    this.audio.src = `pulse://media/${encodeURIComponent(t.id)}`;
    this.audio.currentTime = position;
    if (autoplay) this.play();
    this.updateMetadata();
    this.emit();
  }
  async play() {
    this.graph();
    if (this.ctx.state === 'suspended') await this.ctx.resume();
    if (!this.audio.src && this.current) this.load(false);
    this.audio.volume = this.volume ?? this.audio.volume;
    return this.audio.play().catch(() => {});
  }
  pause() { this.audio.pause(); }
  toggle() { if (!this.current) return; this.audio.paused ? this.play() : this.pause(); }
  next(auto = false) {
    if (!this.queue.length) return;
    if (this.index < this.queue.length - 1) this.index++;
    else if (this.repeat === 'all' || !auto) this.index = 0;
    else { this.pause(); this.audio.currentTime = 0; return this.emit(); }
    this.load(true);
  }
  prev() {
    if (this.audio.currentTime > 3 || this.index <= 0) { this.audio.currentTime = 0; return; }
    this.index--; this.load(true);
  }
  jump(i) { if (i >= 0 && i < this.queue.length) { this.index = i; this.load(true); } }
  onEnded() {
    if (this.sleep?.endOfTrack) { this.sleep = null; this.audio.currentTime = 0; return this.emit(); }
    if (this.repeat === 'one') { this.audio.currentTime = 0; return this.play(); }
    this.next(true);
  }
  playNext(ids) {
    const fresh = ids.filter((x) => x !== this.current);
    if (!this.current) return this.playList(fresh, fresh[0]);
    this.queue.splice(this.index + 1, 0, ...fresh);
    const oi = this.original.indexOf(this.current);
    this.original.splice(oi + 1, 0, ...fresh);
    this.emit();
  }
  addToQueue(ids) {
    if (!this.current) return this.playList(ids, ids[0]);
    this.queue.push(...ids); this.original.push(...ids); this.emit();
  }
  removeFromQueue(i) {
    if (i === this.index) return;
    const [id] = this.queue.splice(i, 1);
    this.original.splice(this.original.indexOf(id), 1);
    if (i < this.index) this.index--;
    this.emit();
  }
  dropTrack(id) {   // library removed a song
    if (!this.queue.includes(id)) return;
    const wasCurrent = this.current === id;
    this.queue = this.queue.filter((x) => x !== id); this.original = this.original.filter((x) => x !== id);
    this.index = Math.min(this.index, this.queue.length - 1);
    if (wasCurrent) { this.audio.removeAttribute('src'); this.audio.load(); if (this.queue.length) this.load(false); }
    this.emit();
  }
  toggleShuffle() {
    this.shuffle = !this.shuffle;
    const cur = this.current;
    if (this.shuffle) this.queue = cur ? [cur, ...shuffled(this.original.filter((x) => x !== cur))] : shuffled(this.original);
    else this.queue = [...this.original];
    this.index = cur ? this.queue.indexOf(cur) : 0;
    this.emit();
  }
  cycleRepeat() { this.repeat = { off: 'all', all: 'one', one: 'off' }[this.repeat]; this.emit(); }
  seek(sec) { if (isFinite(sec)) this.audio.currentTime = Math.max(0, Math.min(sec, this.audio.duration || sec)); }
  setVolume(v) { this.volume = Math.max(0, Math.min(1, v)); this.audio.volume = this.volume; if (this.volume > 0) this.lastVol = this.volume; }
  toggleMute() { this.setVolume(this.audio.volume > 0 ? 0 : this.lastVol || 0.8); }
  setSpeed(r) { this.audio.playbackRate = r; this.audio.preservesPitch = true; }

  setSleep(kind) {
    if (!kind) this.sleep = null;
    else if (kind === 'end') this.sleep = { endOfTrack: true, label: 'End of song' };
    else this.sleep = { at: Date.now() + kind * 60000, label: `${kind} min` };
    this.emit();
  }
  fadeOutAndPause() {
    if (!this.ctx) return this.pause();
    const g = this.pre.gain; const t = this.ctx.currentTime;
    g.setTargetAtTime(0, t, 1.2);
    setTimeout(() => { this.pause(); this.applyEq(); }, 4000);
  }

  // ── OS integration: media keys, Windows media flyout, macOS Now Playing, Linux MPRIS ──
  setupMediaSession() {
    const ms = navigator.mediaSession; if (!ms) return;
    const set = (a, fn) => { try { ms.setActionHandler(a, fn); } catch {} };
    set('play', () => this.play()); set('pause', () => this.pause());
    set('nexttrack', () => this.next()); set('previoustrack', () => this.prev());
    set('seekto', (e) => this.seek(e.seekTime));
    set('seekbackward', (e) => this.seek(this.audio.currentTime - (e.seekOffset || 10)));
    set('seekforward', (e) => this.seek(this.audio.currentTime + (e.seekOffset || 10)));
  }
  updateMetadata() {
    const t = this.track; const ms = navigator.mediaSession;
    if (!t || !ms) return;
    const set = (artwork) => { if (this.current === t.id) ms.metadata = new MediaMetadata({ title: t.title, artist: t.artist, album: t.album || '', artwork }); };
    set([]);
    if (!t.art) return;
    fetch(`pulse://art/${encodeURIComponent(t.id)}?v=${t.artAt || 0}`).then((r) => r.blob()).then((b) => {
      if (this._artUrl) URL.revokeObjectURL(this._artUrl);
      this._artUrl = URL.createObjectURL(b);
      set([{ src: this._artUrl, sizes: '512x512', type: b.type || 'image/jpeg' }]);
    }).catch(() => {});
  }
  positionState() {
    const a = this.audio; const ms = navigator.mediaSession;
    if (!ms?.setPositionState || !isFinite(a.duration) || a.duration <= 0) return;
    if (Date.now() - (this._ps || 0) < 1000) return;
    this._ps = Date.now();
    try { ms.setPositionState({ duration: a.duration, position: Math.min(a.currentTime, a.duration), playbackRate: a.playbackRate || 1 }); } catch {}
  }
}
