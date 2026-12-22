'use strict';
const { contextBridge, ipcRenderer, webUtils } = require('electron');

const invoke = (ch) => (...a) => ipcRenderer.invoke(ch, ...a);
const CHANNELS = [
  'state:get', 'app:info', 'track:lyrics', 'track:update', 'track:played', 'track:reveal', 'tracks:remove',
  'playlist:create', 'playlist:update', 'playlist:delete', 'playlist:add',
  'dl:add', 'dl:list', 'dl:cancel', 'dl:retry', 'dl:clear', 'search',
  'lyrics:fetch', 'lyrics:fetchAll', 'lyrics:job', 'tracks:duplicates', 'peers:status', 'peers:discover', 'peers:pair', 'peers:sync', 'peers:forget', 'peers:removeHeld', 'peers:keepHeld', 'peers:auto', 'art:search', 'art:apply', 'art:file', 'art:findMissing',
  'update:check', 'update:install', 'update:state', 'update:open',
  'import:files', 'import:folder', 'import:paths', 'import:rescan', 'import:forgetFolder',
  'settings:set', 'settings:chooseMusicDir', 'engine:update', 'open:musicDir', 'open:dataDir', 'open:url',
  'sync:status', 'sync:enable', 'sync:pair', 'sync:forget',
  'win:minimize', 'win:maximize', 'win:close', 'win:mini', 'win:overlay', 'overlay:lock', 'overlay:state',
];
const api = Object.fromEntries(CHANNELS.map((c) => [c, invoke(c)]));

contextBridge.exposeInMainWorld('pulse', {
  call: (ch, ...a) => {
    if (!api[ch]) throw new Error(`Unknown channel ${ch}`);
    return api[ch](...a);
  },
  on: (ch, cb) => {
    const fn = (_e, payload) => cb(payload);
    ipcRenderer.on(ch, fn);
    return () => ipcRenderer.removeListener(ch, fn);
  },
  sendState: (s) => ipcRenderer.send('player:state', s),
  command: (c) => ipcRenderer.send('player:command', c),
  pathForFile: (f) => { try { return webUtils.getPathForFile(f); } catch { return null; } },
  platform: process.platform,
});
