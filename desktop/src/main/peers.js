// Other computers this one syncs with (computer ↔ computer). This computer joins the other's hub like a phone:
// paired once with its 6-digit code, then synced at start, every 30 minutes and on "Sync now".
const { EventEmitter } = require('node:events');
const { SyncApi, DesktopLocal, runSync } = require('./syncClient');

const EVERY = 30 * 60 * 1000;

class Peers extends EventEmitter {
  /** crypt: {encrypt(str) → str, decrypt(str) → str} (Electron safeStorage where available), so tokens aren't stored in the clear. */
  constructor({ store, hub, crypt, removeTracks }) {
    super();
    Object.assign(this, { store, hub, crypt, removeTracks });
    this.busy = null;      // { id, phase, done, total }
    this.held = [];        // [{ peerId, from, songs: [{key, title, artist}] }]
    this.timer = null;
  }
  get peers() { return this.store.settings.syncPeers || []; }
  save(list) { this.store.setSettings({ syncPeers: list }); this.changed(); }
  update(id, patch) { this.save(this.peers.map((p) => (p.id === id ? { ...p, ...patch } : p))); }
  /** For the window: no tokens. */
  status() {
    return {
      peers: this.peers.map(({ token, ...p }) => p), busy: this.busy, held: this.held,
      auto: this.store.settings.peersAuto !== false,
    };
  }
  changed() { this.emit('status', this.status()); }

  /** Pulse computers on this network (not this one), for the "Connect to a computer" list. */
  discover(ms = 2500) {
    return new Promise((resolve) => {
      const found = new Map();
      let b;
      try {
        const { Bonjour } = require('bonjour-service');
        b = new Bonjour();
        b.find({ type: 'pulse' }, (s) => {
          const host = (s.addresses || []).find((a) => /^\d+\.\d+\.\d+\.\d+$/.test(a)) || s.referer?.address || s.host;
          if (!host || (s.name === this.hub.name && s.port === this.hub.port)) return;
          found.set(`${s.name}|${host}:${s.port}`, { name: s.name, host, port: s.port });
        });
      } catch { return resolve([]); }
      setTimeout(() => { try { b.destroy(); } catch {} resolve([...found.values()]); }, ms);
    });
  }

  /** Pairs with the computer at host:port using the code it shows, then syncs. */
  async pair({ host, port, code }) {
    const api = new SyncApi({ host, port: +port });
    const hello = await api.hello();
    if (hello.kind === 'phone') throw new Error('That is a phone sharing session. To sync with a phone, pair it from the phone.');
    const { token, name } = await api.pair(code, this.hub.name);
    const id = `pc_${Date.now().toString(36)}`;
    const others = this.peers.filter((p) => p.name !== name);   // pairing the same computer again replaces it
    this.save([...others, { id, name, host, port: +port, addresses: [], token: this.crypt.encrypt(token), pairedAt: Date.now(), lastSync: 0, lastResult: null }]);
    this.sync(id).catch(() => {});
    return { id, name };
  }
  forget(id) { this.save(this.peers.filter((p) => p.id !== id)); this.held = this.held.filter((h) => h.peerId !== id); this.changed(); }

  /** Finds the computer at one of its addresses (the last that worked first), checking it's really the one we paired with. */
  async reach(p, token) {
    const tries = [{ host: p.host, port: p.port }, ...(p.addresses || []).filter((a) => a.host !== p.host || a.port !== p.port)];
    for (const found of await this.discover(1500)) if (found.name === p.name) tries.push(found);
    for (const a of tries) {
      const api = new SyncApi({ host: a.host, port: a.port, token });
      try { await api.verify(token); return { api, at: a }; } catch (e) { if (e.status === 401) throw e; }
    }
    return null;
  }

  async sync(id) {
    if (this.busy) return { error: 'A sync is already running' };
    const p = this.peers.find((x) => x.id === id);
    if (!p) return { error: 'Unknown computer' };
    this.busy = { id, phase: `Looking for ${p.name}`, done: 0, total: 0 }; this.changed();
    try {
      const token = this.crypt.decrypt(p.token);
      const found = await this.reach(p, token);
      if (!found) { this.update(id, { lastResult: `Couldn't reach ${p.name}` }); return { error: `Couldn't reach ${p.name}` }; }
      const r = await runSync(found.api, new DesktopLocal(this.hub), {
        confirmRemovals: true,
        onProgress: (x) => { this.busy = { id, ...x }; this.changed(); },
      });
      const parts = [r.received && `${r.received} received`, r.sent && `${r.sent} sent`, r.failed && `${r.failed} failed (will retry)`].filter(Boolean);
      this.update(id, {
        host: found.at.host, port: found.at.port, name: r.computer || p.name, lastSync: Date.now(),
        addresses: (r.addresses || []).map((a) => ({ host: a.host, port: a.port })).slice(0, 8),
        lastResult: parts.join(' · ') || 'Everything was already in sync',
      });
      this.held = this.held.filter((h) => h.peerId !== id);
      if (r.held.length) {
        this.held.push({ peerId: id, from: r.computer || p.name, songs: r.held.map((t) => ({ key: t.key, title: t.title, artist: t.artist })) });
        this.emit('held', this.held.at(-1));
      }
      return r;
    } catch (e) {
      const msg = e.status === 401 ? `${p.name} no longer knows this computer. Pair again.` : e.message;
      this.update(id, { lastResult: msg });
      return { error: msg };
    } finally { this.busy = null; this.changed(); }
  }
  async syncAll() { for (const p of this.peers) await this.sync(p.id); }

  /** Songs removed on the other computer: remove them here too. */
  async removeHeld(peerId) {
    const h = this.held.find((x) => x.peerId === peerId); if (!h) return;
    const map = this.hub.byKey();
    await this.removeTracks(h.songs.map((s) => map.get(s.key)?.id).filter(Boolean));
    this.held = this.held.filter((x) => x !== h); this.changed();
  }
  /** Keep them: they count as added again, and they go back to the other computer now. */
  async keepHeld(peerId) {
    const h = this.held.find((x) => x.peerId === peerId); if (!h) return;
    const map = this.hub.byKey(); const now = Date.now();
    for (const s of h.songs) { const t = map.get(s.key); if (t) this.store.patch(t.id, { addedAt: now }); }
    this.held = this.held.filter((x) => x !== h); this.changed();
    await this.sync(peerId);
  }

  setAuto(on) { this.store.setSettings({ peersAuto: !!on }); this.schedule(); this.changed(); }
  /** At start (after a moment) and every 30 minutes, while automatic sync is on and there are computers to sync with. */
  schedule() {
    clearTimeout(this.timer); clearInterval(this.timer);
    if (this.store.settings.peersAuto === false) return;
    this.timer = setTimeout(() => {
      if (this.peers.length) this.syncAll().catch(() => {});
      this.timer = setInterval(() => { if (this.peers.length) this.syncAll().catch(() => {}); }, EVERY);
    }, 20000);
  }
}

module.exports = { Peers };
