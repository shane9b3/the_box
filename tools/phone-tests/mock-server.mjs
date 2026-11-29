#!/usr/bin/env node
// Desktop stand-in for the TV's phone server: serves data/src/main/assets/phone/* and implements the editor API of
// docs/design/m6-phone-editor.md section 5.2 (handles, rid, wd, snapshots, paging, the write outcomes) over synthetic
// playlists, with the same Content-Security-Policy as PhoneApi so a page that breaks the CSP breaks here too.
//
//   node tools/phone-tests/mock-server.mjs [--port 8099] [--rows 50000] [--groups 200] [--latency 40] [--pin]
//   open http://localhost:8099/s/mock   (sets the cookie, lands on /app = editor.html)
//   open http://localhost:8099/         (pair.html, code 123456)
//   open http://localhost:8099/__mock/purpose?p=SETUP   then /app.html for the re-themed setup page
//
// Failure injection (GET): /__mock/fail?code=gone&n=1 (next n writes answered with that error, not applied)
//   /__mock/slow?n=1&apply=1 (next n writes answered 503 slow; applied when apply=1)  /__mock/net?n=2 (drop n connections)
//   /__mock/bump (a TV-side change: renames a group, bumps version)  /__mock/end?why=stopped_on_tv  /__mock/reset
//   /__mock/latency?ms=300  /__mock/pin?on=1
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const assets = path.resolve(here, '../../data/src/main/assets/phone');
const arg = (name, def) => { const i = process.argv.indexOf('--' + name); return i < 0 ? def : (process.argv[i + 1] && !process.argv[i + 1].startsWith('--') ? process.argv[i + 1] : true); };
const PORT = Number(arg('port', 8099));
const ROWS = Number(arg('rows', 50000));
const GROUPS = Number(arg('groups', 200));
let latency = Number(arg('latency', 40));
let pinSet = arg('pin', false) === true;

const CSP = "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'";
const secret = crypto.randomBytes(32);

// ---- data ------------------------------------------------------------------------------------------------------
function rng(seed) { let s = seed >>> 0; return () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 4294967296; }; }
const NAMES = ['News', 'Sports', 'Movies', 'Kids', 'Music', 'Documentary', 'Comedy', 'Local', 'Premium', 'Reality', 'Science', 'Travel', 'Cooking', 'Weather', 'Radio'];
const b32 = 'abcdefghijklmnopqrstuvwxyz234567';
function newCustomKey() { const b = crypto.randomBytes(10); let bits = '', out = ''; for (const x of b) bits += x.toString(2).padStart(8, '0'); for (let i = 0; i < 80; i += 5) out += b32[parseInt(bits.slice(i, i + 5), 2)]; return 'u:' + out; }

function makePlaylist(id, name, nRows, nGroups) {
  const r = rng(id * 7919);
  const groups = [];
  for (let g = 0; g < nGroups; g++) {
    const base = NAMES[g % NAMES.length];
    const n = g < NAMES.length ? base : `${base} ${Math.floor(g / NAMES.length) + 1}`;
    groups.push({ k: 'g:' + n.toLowerCase().replace(/\s+/g, '-'), n, pn: n, cu: false, ad: false, h: false, rh: false, ren: false, locked: false });
  }
  groups[3].ad = true; groups[3].n = groups[3].pn = 'Adult Zone'; groups[3].locked = true;
  groups[5].rh = true; groups[5].h = true; groups[5].n = groups[5].pn = 'XXX Previews';
  groups[7].h = true;
  const members = new Map(groups.map((g) => [g.k, []]));
  const ch = [];
  for (let i = 0; i < nRows; i++) {
    const gi = Math.min(nGroups - 1, Math.floor(Math.pow(r(), 1.6) * nGroups));
    const n = `Channel ${String(i + 1).padStart(5, '0')}${i % 9 === 0 ? ' HD' : ''}${i % 41 === 0 ? ' XXX' : ''}`;
    const c = { id: i, sk: `tvg:${id}-${i}|${n.toLowerCase()}`.padEnd(100, 'x'), n, pn: n, h: i % 17 === 0, rh: i % 41 === 0, rp: 'XXX', ne: i % 5 === 0, ren: false, gk: groups[gi].k, home: groups[gi].k, num: i + 1 };
    ch.push(c);
    members.get(groups[gi].k).push(i);
  }
  return { id, name, groups, members, ch, handleToId: new Map(), idToHandle: new Map() };
}
let playlists, current, version, writesDone, snaps, snapN, rids, failNext, slowNext, netDrops, endedWhy, opensWindow;
function reset() {
  playlists = [makePlaylist(1, 'Home IPTV', ROWS, GROUPS), makePlaylist(2, 'Backup list', 800, 12)];
  current = playlists[0];
  version = 1; writesDone = 0; snaps = []; snapN = 0; rids = new Map(); failNext = null; slowNext = null; netDrops = 0; endedWhy = null; opensWindow = [];
}
reset();

function handleOf(pl, c) {
  let h = pl.idToHandle.get(c.id);
  if (h) return h;
  const mac = crypto.createHmac('sha256', secret);
  const idb = Buffer.alloc(8); idb.writeBigInt64BE(BigInt(pl.id));
  mac.update(idb); mac.update(Buffer.from(c.sk, 'utf8'));
  h = mac.digest().subarray(0, 16).toString('base64url');
  pl.idToHandle.set(c.id, h); pl.handleToId.set(h, c.id);
  return h;
}
const lockedOut = (g) => pinSet && g.locked;
const visibleGroups = (pl) => pl.groups.filter((g) => !lockedOut(g));
const gname = (pl, k) => (pl.groups.find((g) => g.k === k) || {}).n;
const groupOf = (pl, k) => pl.groups.find((g) => g.k === k);

function gRow(pl, g, ord) {
  const m = pl.members.get(g.k) || [];
  const o = { k: g.k, n: g.n, pn: g.pn, cu: g.cu, ch: m.length, hch: m.filter((i) => pl.ch[i].h || pl.ch[i].rh).length, h: g.h, rh: g.rh, ren: g.ren, ord };
  if (!pinSet && g.ad) o.ad = true;
  return o;
}
function cRow(pl, c) {
  const o = { k: handleOf(pl, c), n: c.n, pn: c.pn, num: c.num, h: c.h || c.rh, rh: c.rh, ne: c.ne, ren: c.ren, g: gname(pl, c.gk) || '' };
  if (c.rh) o.rp = c.rp;
  if (c.gk !== c.home) o.mv = gname(pl, c.home) || '';
  return o;
}

// ---- helpers ---------------------------------------------------------------------------------------------------
const json = (res, status, body) => {
  const b = Buffer.from(JSON.stringify(Object.assign({}, body, { version, pinSet })));
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': b.length, 'Cache-Control': 'no-store', 'Content-Security-Policy': CSP, 'X-Content-Type-Options': 'nosniff' });
  res.end(b);
};
const err = (res, code) => {
  const status = { bad_request: 400, bad_name: 400, gone: 409, refused: 409, refused_locked_members: 409, storage: 409, busy: 409, playlist_changed: 409, snapshot_gone: 409, too_fast: 429, queue_full: 429, slow: 503, not_ready: 503, no_playlist: 404, ended: 410 }[code] || 400;
  json(res, status, { error: code });
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let bumpTimer = null;
function bump() { clearTimeout(bumpTimer); bumpTimer = setTimeout(() => { version++; }, 1000); }

function pushSnap(s) { s.id = 's' + (++snapN); s.version = version; s.wd = writesDone; snaps.push(s); while (snaps.length > 4) snaps.shift(); return s; }

function channelIds(pl, list, g, f, q) {
  let ids = [];
  if (list === 'group') ids = (pl.members.get(g) || []).slice();
  else for (const gr of visibleGroups(pl)) ids.push(...pl.members.get(gr.k));
  if (list === 'find') { const s = q.toLowerCase(); ids = ids.filter((i) => pl.ch[i].n.toLowerCase().includes(s) || (gname(pl, pl.ch[i].gk) || '').toLowerCase().includes(s)); }
  const hid = (i) => pl.ch[i].h || pl.ch[i].rh;
  const hidden = ids.filter(hid).length;
  if (f === 'shown') ids = ids.filter((i) => !hid(i));
  if (f === 'hidden') ids = ids.filter(hid);
  return { ids, hidden };
}

// ---- API -------------------------------------------------------------------------------------------------------
async function api(req, res, url, body) {
  if (endedWhy) return json(res, 410, { error: 'ended', why: endedWhy === true ? undefined : endedWhy });
  const p = url.pathname, q = url.searchParams, pl = current;
  if (p === '/api/state') {
    return json(res, 200, { purpose: purpose, tv: 'Connected', message: '', uploadMaxBytes: 268435456, editor: { version, playlistId: pl.id, pinSet } });
  }
  if (!p.startsWith('/api/ed/')) return json(res, 404, { error: 'bad_request' });
  await sleep(latency);
  if (p === '/api/ed/playlists') return json(res, 200, { current: pl.id, playlists: playlists.map((x) => ({ id: x.id, name: x.name, live: x.ch.length })) });
  if (p === '/api/ed/playlist') {
    const t = playlists.find((x) => x.id === body.id);
    if (!t) return err(res, 'no_playlist');
    if (t !== current) { current = t; snaps = []; t.handleToId.clear(); t.idToHandle.clear(); }
    return json(res, 200, { current: t.id });
  }
  if (p === '/api/ed/groups/open' || p === '/api/ed/channels/open') {
    const now = Date.now(); opensWindow = opensWindow.filter((t) => now - t < 60000);
    if (opensWindow.length >= 60) return err(res, 'too_fast');
    opensWindow.push(now);
  }
  if (p === '/api/ed/groups/open') {
    const showHidden = q.get('hidden') === '1';
    const vis = visibleGroups(pl);
    const keys = vis.filter((g) => showHidden || !g.h).map((g) => g.k);
    const hiddenCount = vis.filter((g) => g.h).length;
    const s = pushSnap({ kind: 'groups', pid: pl.id, keys });
    const keep = q.get('keep');
    const ki = keep ? keys.indexOf(keep) : -1;
    const from = Math.floor(Math.max(0, ki) / 60) * 60;
    return json(res, 200, { snap: s.id, wd: s.wd, count: keys.length, hiddenCount, keepIndex: ki, from, rows: keys.slice(from, from + 60).map((k, j) => gRow(pl, groupOf(pl, k), from + j)) });
  }
  if (p === '/api/ed/groups/rows') {
    const s = snaps.find((x) => x.id === q.get('snap'));
    if (!s || s.kind !== 'groups' || s.pid !== pl.id) return err(res, 'snapshot_gone');
    const from = Number(q.get('from')), n = q.has('n') ? Number(q.get('n')) : 60;
    if (!(n >= 1 && n <= 60) || !(from >= 0)) return err(res, 'bad_request');   // the TV answers 400 above the cap
    return json(res, 200, { snap: s.id, from, stale: s.version !== version, rows: s.keys.slice(from, from + n).map((k, j) => { const g = groupOf(pl, k); return g ? gRow(pl, g, from + j) : null; }) });
  }
  if (p === '/api/ed/groups/names') {
    const from = Number(q.get('from')) || 0, n = q.has('n') ? Number(q.get('n')) : 500;
    if (!(n >= 1 && n <= 500)) return err(res, 'bad_request');
    const vis = visibleGroups(pl);
    return json(res, 200, { count: vis.length, rows: vis.slice(from, from + n).map((g) => ({ k: g.k, n: g.n, cu: g.cu, h: g.h })) });
  }
  if (p === '/api/ed/channels/open') {
    const list = q.get('list'), g = q.get('g'), f = q.get('f') || 'all', qq = (q.get('q') || '').trim();
    if (list === 'find' && (!qq || qq.length > 100)) return err(res, 'bad_request');
    if (!['all', 'group', 'find'].includes(list)) return err(res, 'bad_request');
    if (list === 'group' && (!groupOf(pl, g))) return err(res, 'gone');
    const listLocked = list === 'group' && lockedOut(groupOf(pl, g));
    const { ids, hidden } = listLocked ? { ids: [], hidden: 0 } : channelIds(pl, list, g, f, qq);
    const lo = pl.groups.filter(lockedOut).reduce((a, x) => a + pl.members.get(x.k).length, 0);
    const s = pushSnap({ kind: 'channels', pid: pl.id, ids });
    const keep = q.get('keep');
    const kid = keep ? pl.handleToId.get(keep) : undefined;
    const ki = kid === undefined ? -1 : ids.indexOf(kid);
    const from = Math.floor(Math.max(0, ki) / 60) * 60;
    return json(res, 200, { snap: s.id, wd: s.wd, count: ids.length, hidden, lockedOut: lo, listLocked, keepIndex: ki, from, rows: ids.slice(from, from + 60).map((i) => cRow(pl, pl.ch[i])) });
  }
  if (p === '/api/ed/channels/rows') {
    const s = snaps.find((x) => x.id === q.get('snap'));
    if (!s || s.kind !== 'channels' || s.pid !== pl.id) return err(res, 'snapshot_gone');
    const from = Number(q.get('from')), n = q.has('n') ? Number(q.get('n')) : 100;
    if (!(n >= 1 && n <= 100) || !(from >= 0)) return err(res, 'bad_request');
    return json(res, 200, { snap: s.id, from, stale: s.version !== version, rows: s.ids.slice(from, from + n).map((i) => (pl.ch[i] ? cRow(pl, pl.ch[i]) : null)) });
  }
  if (p === '/api/ed/write') return write(req, res, body);
  return json(res, 404, { error: 'bad_request' });
}

// ---- writes ----------------------------------------------------------------------------------------------------
const cleanName = (s) => (typeof s === 'string' ? s.replace(/[\u0000-\u001f​-‏‪-‮⁦-⁩]/g, '').replace(/\s+/g, ' ').trim() : '');
const nameOk = (s) => { const c = cleanName(s); return c.length >= 1 && [...c].length <= 80 ? c : null; };

function anchorIndex(rest, after, before) {
  if (after != null && rest.includes(after)) return rest.indexOf(after) + 1;
  if (before != null && rest.includes(before)) return rest.indexOf(before);
  if (after == null && before == null) return rest.length;
  return null;
}

function resolveTarget(pl, b) {
  if (Array.isArray(b.keys)) {
    if (b.keys.length > 500) return 'bad_request';
    const ids = [];
    for (const h of b.keys) { if (typeof h !== 'string' || h.length !== 22) return 'bad_request'; const id = pl.handleToId.get(h); if (id === undefined) return 'gone'; ids.push(id); }
    return ids;
  }
  const a = b.allInGroup;
  if (a && typeof a.g === 'string') {
    const g = groupOf(pl, a.g);
    if (!g || lockedOut(g)) return 'gone';
    const except = new Set((a.except || []).map((h) => pl.handleToId.get(h)));
    return channelIds(pl, 'group', a.g, a.f || 'all', '').ids.filter((i) => !except.has(i));
  }
  return 'bad_request';
}

function apply(pl, b) {
  const res = { ok: true, changed: 0, skippedByRule: 0 };
  switch (b.op) {
    case 'hideChannels': {
      const ids = resolveTarget(pl, b); if (typeof ids === 'string') return ids;
      for (const i of ids) { const c = pl.ch[i]; if (c.rh) { res.skippedByRule++; continue; } if (c.h !== !!b.hidden) { c.h = !!b.hidden; res.changed++; } }
      return res;
    }
    case 'moveChannels': {
      const ids = resolveTarget(pl, b); if (typeof ids === 'string') return ids;
      const dest = groupOf(pl, b.to); if (!dest || lockedOut(dest)) return 'gone';
      for (const i of ids) {
        const c = pl.ch[i];
        if (c.gk === dest.k) continue;
        const m = pl.members.get(c.gk); m.splice(m.indexOf(i), 1);
        pl.members.get(dest.k).push(i); c.gk = dest.k; res.changed++;
      }
      return res;
    }
    case 'placeChannels': {
      const g = groupOf(pl, b.g); if (!g || lockedOut(g)) return 'gone';
      if (!Array.isArray(b.keys) || b.keys.length > 100) return 'bad_request';
      const block = []; for (const h of b.keys) { const id = pl.handleToId.get(h); if (id === undefined) return 'gone'; block.push(id); }
      const m = pl.members.get(b.g); const rest = m.filter((i) => !block.includes(i));
      const after = b.after != null ? pl.handleToId.get(b.after) : null, before = b.before != null ? pl.handleToId.get(b.before) : null;
      const at = anchorIndex(rest, after, before); if (at === null) return 'gone';
      rest.splice(at, 0, ...block); pl.members.set(b.g, rest); res.changed = block.length; return res;
    }
    case 'renameChannel': {
      const id = pl.handleToId.get(b.key); if (id === undefined) return 'gone';
      const c = pl.ch[id]; const name = b.name == null ? null : nameOk(b.name);
      if (b.name != null && !name) return 'bad_name';
      c.n = name || c.pn; c.ren = !!name; res.changed = 1; return res;
    }
    case 'hideGroups': {
      if (!Array.isArray(b.keys) || b.keys.length > 500) return 'bad_request';
      for (const k of b.keys) { const g = groupOf(pl, k); if (!g || lockedOut(g)) return 'gone'; if (g.rh) { res.skippedByRule++; continue; } if (g.h !== !!b.hidden) { g.h = !!b.hidden; res.changed++; } }
      return res;
    }
    case 'placeGroups': {
      if (!Array.isArray(b.keys) || b.keys.length > 100) return 'bad_request';
      for (const k of b.keys) { const g = groupOf(pl, k); if (!g || lockedOut(g)) return 'gone'; }
      const rest = pl.groups.filter((g) => !b.keys.includes(g.k)).map((g) => g.k);
      const at = anchorIndex(rest, b.after, b.before); if (at === null) return 'gone';
      rest.splice(at, 0, ...b.keys);
      const byKey = new Map(pl.groups.map((g) => [g.k, g]));
      pl.groups = rest.map((k) => byKey.get(k)); res.changed = b.keys.length; return res;
    }
    case 'renameGroup': {
      const g = groupOf(pl, b.key); if (!g || lockedOut(g)) return 'gone';
      const name = b.name == null ? null : nameOk(b.name);
      if ((b.name != null || g.cu) && !name) return 'bad_name';
      g.n = name || g.pn; g.ren = !!name && !g.cu; res.changed = 1;
      if (name && /xxx/i.test(name)) { g.h = true; g.rh = true; res.ruleHidden = 'XXX'; }
      return res;
    }
    case 'createGroup': {
      const name = nameOk(b.name); if (!name) return 'bad_name';
      const g = { k: newCustomKey(), n: name, pn: name, cu: true, ad: false, h: false, rh: false, ren: false, locked: false };
      if (/xxx/i.test(name)) { g.h = true; g.rh = true; res.ruleHidden = 'XXX'; }
      pl.groups.unshift(g); pl.members.set(g.k, []); res.changed = 1; res.key = g.k; return res;
    }
    case 'deleteGroups': {
      if (!Array.isArray(b.keys) || b.keys.length > 50) return 'bad_request';
      for (const k of b.keys) {
        const g = groupOf(pl, k); if (!g || !g.cu || lockedOut(g)) continue;
        for (const i of pl.members.get(k)) { const c = pl.ch[i]; c.gk = c.home; pl.members.get(c.home).push(i); }
        pl.members.delete(k); pl.groups = pl.groups.filter((x) => x.k !== k); res.changed++;
      }
      return res.changed ? res : 'gone';
    }
    default: return 'bad_request';
  }
}

async function write(req, res, b) {
  const pl = current;
  if (!b || typeof b.rid !== 'string' || !/^[A-Za-z0-9_-]{16}$/.test(b.rid)) return err(res, 'bad_request');
  if (b.pl !== pl.id) return err(res, 'playlist_changed');
  if (rids.has(b.rid)) { const r = rids.get(b.rid); return json(res, r.status, r.body); }
  if (failNext && failNext.n > 0) { failNext.n--; const code = failNext.code; writesDone++; return err(res, code); }
  const slow = slowNext && slowNext.n > 0 ? (slowNext.n--, slowNext) : null;
  await sleep(latency);
  const out = apply(pl, b);
  writesDone++;
  if (typeof out === 'string') {
    const status = { bad_request: 400, bad_name: 400 }[out] || 409;
    if (slow && !slow.apply) return err(res, 'slow');
    rids.set(b.rid, { status, body: { error: out } });
    return json(res, status, { error: out });
  }
  bump();
  rids.set(b.rid, { status: 200, body: out });
  while (rids.size > 32) rids.delete(rids.keys().next().value);
  if (slow) { if (!slow.apply) { /* applied above anyway: a real slow TV still finishes */ } return err(res, 'slow'); }
  return json(res, 200, out);
}

// ---- http ------------------------------------------------------------------------------------------------------
let purpose = 'CHANNEL_EDITOR';
const FILES = { '/': 'pair.html', '/pair.js': 'pair.js', '/app.css': 'app.css', '/app': 'editor.html', '/editor.js': 'editor.js', '/editor-core.js': 'editor-core.js', '/app.js': 'app.js', '/app.html': 'app.html', '/pair.html': 'pair.html', '/editor.html': 'editor.html' };
const TYPES = { html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8' };

function readBody(req) { return new Promise((resolve) => { const parts = []; let n = 0; req.on('data', (d) => { n += d.length; if (n <= 20000) parts.push(d); }); req.on('end', () => resolve({ text: Buffer.concat(parts).toString('utf8'), big: n > 16384 })); }); }

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://x');
  const p = url.pathname;
  if (netDrops > 0 && p.startsWith('/api/ed/')) { netDrops--; req.socket.destroy(); return; }
  if (p.startsWith('/__mock/')) {
    const q = url.searchParams;
    if (p === '/__mock/fail') failNext = { code: q.get('code') || 'gone', n: Number(q.get('n') || 1) };
    else if (p === '/__mock/slow') slowNext = { n: Number(q.get('n') || 1), apply: q.get('apply') === '1' };
    else if (p === '/__mock/net') netDrops = Number(q.get('n') || 1);
    else if (p === '/__mock/bump') { const g = current.groups.find((x) => !x.cu && !x.locked); g.n = g.n.replace(/ \(TV\)$/, '') + ' (TV)'; version++; }
    else if (p === '/__mock/end') endedWhy = q.get('why') || true;
    else if (p === '/__mock/latency') latency = Number(q.get('ms') || 0);
    else if (p === '/__mock/pin') { pinSet = q.get('on') === '1'; version++; }
    else if (p === '/__mock/purpose') purpose = q.get('p') || 'CHANNEL_EDITOR';
    else if (p === '/__mock/reset') reset();
    res.writeHead(200, { 'Content-Type': 'text/plain' }); res.end('ok\n'); return;
  }
  if (p.startsWith('/s/')) { res.writeHead(302, { Location: '/app', 'Set-Cookie': 'tb=1; Path=/; HttpOnly; SameSite=Strict' }); res.end(); return; }
  if (p === '/pair' && req.method === 'POST') {
    const b = await readBody(req);
    let code = ''; try { code = JSON.parse(b.text).code; } catch (e) { /* bad json */ }
    if (code === '123456') { res.writeHead(204, { 'Set-Cookie': 'tb=1; Path=/; HttpOnly; SameSite=Strict' }); res.end(); } else json(res, 403, { left: 7 });
    return;
  }
  if (FILES[p] && req.method === 'GET') {
    // As PhoneApi: /app is the editor page only for CHANNEL_EDITOR, app.html for every other purpose.
    const f = path.join(assets, p === '/app' && purpose !== 'CHANNEL_EDITOR' ? 'app.html' : FILES[p]);
    const buf = fs.readFileSync(f);
    res.writeHead(200, { 'Content-Type': TYPES[path.extname(f).slice(1)], 'Content-Length': buf.length, 'Cache-Control': 'no-store', 'Content-Security-Policy': CSP, 'X-Content-Type-Options': 'nosniff', 'X-Frame-Options': 'DENY' });
    res.end(buf); return;
  }
  if (p.startsWith('/api/')) {
    if (!/(^|;\s*)tb=1/.test(req.headers.cookie || '')) return json(res, 401, { error: 'unauthorized' });
    let body = null;
    if (req.method === 'POST') {
      if (req.headers['x-thebox'] !== '1') return json(res, 403, { error: 'forbidden' });
      const b = await readBody(req);
      if (b.big) return json(res, 413, { error: 'bad_request' });
      try { body = JSON.parse(b.text); } catch (e) { return err(res, 'bad_request'); }
    }
    try { await api(req, res, url, body); } catch (e) { console.error(e); if (!res.headersSent) json(res, 500, { error: 'storage' }); }
    return;
  }
  res.writeHead(404); res.end('Not found');
});
server.listen(PORT, () => console.log(`mock phone server on http://localhost:${PORT}/  (editor: /s/mock, ${ROWS} rows, ${GROUPS} groups, pin ${pinSet})`));
