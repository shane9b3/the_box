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
//   /__mock/slow?n=1&apply=1&ms=2500 (next n writes answered 503 slow at once; apply=1: still queued, lands ms later
//   under the same rid, as the TV's write wait; apply=0: never queued, as the TV's ready wait)
//   /__mock/net?n=2 (drop n connections)  /__mock/ready?n=1  /__mock/readslow?n=1&ms=9000  /__mock/limits?bucket=1&reads=1
//   /__mock/state (JSON: version, writesDone, ...)  [--bucket] [--read-limit] [--read-timeout 8000]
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
  // As PhoneEditorJson.group: `ad` is always sent (the 18+ chip only without a PIN).
  return { k: g.k, n: g.n, pn: g.pn, cu: g.cu, ad: !pinSet && g.ad, ch: m.length, hch: m.filter((i) => pl.ch[i].h || pl.ch[i].rh).length, h: g.h, rh: g.rh, ren: g.ren, ord };
}
function cRow(pl, c) {
  const o = { k: handleOf(pl, c), n: c.n, pn: c.pn, num: c.num, h: c.h || c.rh, rh: c.rh, ne: c.ne, ren: c.ren, g: gname(pl, c.gk) || '' };
  if (c.rh) o.rp = c.rp;
  if (c.gk !== c.home) o.mv = gname(pl, c.home) || '';
  return o;
}

// ---- helpers ---------------------------------------------------------------------------------------------------
const STATUS = { bad_request: 400, bad_name: 400, gone: 409, refused: 409, refused_locked_members: 409, storage: 409, busy: 409, playlist_changed: 409, snapshot_gone: 409, too_fast: 429, queue_full: 429, slow: 503, not_ready: 503, no_playlist: 404, ended: 410 };
const json = (res, status, body) => {
  const b = Buffer.from(JSON.stringify(Object.assign({}, body, { version, pinSet })));
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': b.length, 'Cache-Control': 'no-store', 'Content-Security-Policy': CSP, 'X-Content-Type-Options': 'nosniff' });
  res.end(b);
};
const text = (res, status, t) => { res.writeHead(status, { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' }); res.end(t); };
/** An answer: {status, body}; sent with version and pinSet added, as PhoneEditorApi does. */
const A = (status, body) => ({ status, body });
const E = (code) => A(STATUS[code] || 400, { error: code });
const ok = (body) => A(200, body);
const send = (res, a) => json(res, a.status, a.body);
const err = (res, code) => send(res, E(code));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const URLSAFE = /^[A-Za-z0-9_-]+$/;
const isHandle = (s) => typeof s === 'string' && s.length === 22 && URLSAFE.test(s);
const isRid = (s) => typeof s === 'string' && s.length === 16 && URLSAFE.test(s);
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

// ---- limits (as PhoneEditorApi / LanLimits; the optional ones are off unless switched on) -----------------------
// --bucket / /__mock/limits?bucket=1   write token bucket: burst 10, one token a second (429 too_fast)
// --read-limit / ?reads=1               at most 2 reads at once (429 too_fast); a read past --read-timeout (8000 ms)
//                                       answers 503 slow and keeps its slot until it really ends
// /__mock/ready?n=2                     the next n /api/ed/ requests answer 503 slow at once, before a write's rid is
//                                       registered (the TV's `ready` wait): such a write never runs and is not counted
// /__mock/readslow?n=1&ms=9000          the next n reads take ms longer
const limits = { bucket: arg('bucket', false) === true, reads: arg('read-limit', false) === true, readTimeout: Number(arg('read-timeout', 8000)) };
const WRITE_WAIT = 10000;
let tokens = 10, refilledAt = Date.now(), readsActive = 0, readyNext = 0, readSlow = null;
function takeToken() {
  if (!limits.bucket) return true;
  const now = Date.now();
  tokens = Math.min(10, tokens + (now - refilledAt) / 1000); refilledAt = now;
  if (tokens < 1) return false;
  tokens -= 1; return true;
}

/** A read as PhoneEditorApi.read(): a permit, the work off the worker, 503 slow past the timeout (the work goes on). */
async function read(res, fn) {
  if (limits.reads && readsActive >= 2) return err(res, 'too_fast');
  readsActive++;
  const extra = readSlow && readSlow.n > 0 ? (readSlow.n--, readSlow.ms) : 0;
  const work = (async () => { try { await sleep(latency + extra); return await fn(); } catch (e) { console.error(e); return E('slow'); } finally { readsActive--; } })();
  const a = await Promise.race([work, sleep(limits.readTimeout).then(() => null)]);
  return send(res, a || E('slow'));
}

function throttleOpen() {
  const now = Date.now(); opensWindow = opensWindow.filter((t) => now - t < 60000);
  if (opensWindow.length >= 60) return false;
  opensWindow.push(now); return true;
}

function intParam(q, name, min, max, def) {
  if (!q.has(name)) return def === undefined ? null : def;
  const v = Number(q.get(name));
  return Number.isInteger(v) && v >= min && v <= max ? v : null;
}
const filterOk = (f) => f === null || ['all', 'shown', 'hidden'].includes(f);

// ---- API -------------------------------------------------------------------------------------------------------
async function api(req, res, url, body) {
  if (endedWhy) return json(res, 410, { error: 'ended', why: endedWhy === true ? undefined : endedWhy });
  const p = url.pathname, q = url.searchParams, pl = current;
  if (p === '/api/state') {
    return json(res, 200, { purpose: purpose, tv: 'Connected', message: '', uploadMaxBytes: 268435456, editor: { version, playlistId: pl.id, pinSet } });
  }
  if (!p.startsWith('/api/ed/')) return json(res, 404, { error: 'bad_request' });
  if (readyNext > 0) { readyNext--; return err(res, 'slow'); }
  const get = req.method === 'GET' || req.method === 'HEAD', post = req.method === 'POST';
  const route = { '/api/ed/playlists': get, '/api/ed/playlist': post, '/api/ed/groups/open': get, '/api/ed/groups/rows': get, '/api/ed/groups/names': get, '/api/ed/channels/open': get, '/api/ed/channels/rows': get, '/api/ed/write': post };
  if (!(p in route)) return json(res, 404, { error: 'bad_request' });
  if (!route[p]) return json(res, 405, { error: 'bad_request' });
  if (p === '/api/ed/playlists') return read(res, () => ok({ current: pl.id, playlists: playlists.map((x) => ({ id: x.id, name: x.name, live: x.ch.length })) }));
  if (p === '/api/ed/playlist') {
    // As the TV: a valid rid is required, the switch runs as a read, and version always bumps. Not counted in wd.
    if (!body || typeof body.id !== 'number' || !isRid(body.rid)) return err(res, 'bad_request');
    return read(res, () => {
      const t = playlists.find((x) => x.id === body.id);
      if (!t) return E('no_playlist');
      if (t !== current) { current = t; snaps = []; for (const x of playlists) { x.handleToId.clear(); x.idToHandle.clear(); } }
      version++;
      return ok({ current: t.id });
    });
  }
  if (p === '/api/ed/groups/open') {
    const hp = q.get('hidden');
    if (hp !== null && hp !== '0' && hp !== '1') return err(res, 'bad_request');
    const showHidden = hp === '1';
    const keep = q.get('keep');
    if (!throttleOpen()) return err(res, 'too_fast');
    return read(res, () => {
      const vis = visibleGroups(pl);
      const keys = vis.filter((g) => showHidden || !g.h).map((g) => g.k);
      const hiddenCount = vis.filter((g) => g.h).length;
      const s = pushSnap({ kind: 'groups', pid: pl.id, keys });
      const ki = keep ? keys.indexOf(keep) : -1;
      const from = Math.floor(Math.max(0, ki) / 60) * 60;
      return ok({ snap: s.id, wd: s.wd, count: keys.length, hiddenCount, keepIndex: ki, from, rows: keys.slice(from, from + 60).map((k, j) => gRow(pl, groupOf(pl, k), from + j)) });
    });
  }
  if (p === '/api/ed/groups/rows') {
    const id = q.get('snap'), from = intParam(q, 'from', 0, 2 ** 31 - 1), n = intParam(q, 'n', 1, 60, 60);
    if (id === null || from === null || n === null) return err(res, 'bad_request');   // the TV answers 400, never clamps
    return read(res, () => {
      const s = snaps.find((x) => x.id === id);
      if (!s || s.kind !== 'groups' || s.pid !== current.id) return E('snapshot_gone');
      return ok({ snap: s.id, from, stale: s.version !== version, rows: s.keys.slice(from, from + n).map((k, j) => { const g = groupOf(pl, k); return g && !lockedOut(g) ? gRow(pl, g, from + j) : null; }) });
    });
  }
  if (p === '/api/ed/groups/names') {
    const from = intParam(q, 'from', 0, 2 ** 31 - 1, 0), n = intParam(q, 'n', 1, 500, 500);
    if (from === null || n === null) return err(res, 'bad_request');
    return read(res, () => {
      const vis = visibleGroups(pl).slice(0, 5000);
      return ok({ count: vis.length, rows: vis.slice(from, from + n).map((g) => ({ k: g.k, n: g.n, cu: g.cu, h: g.h })) });
    });
  }
  if (p === '/api/ed/channels/open') {
    const list = q.get('list') || 'all', g = q.get('g'), f = q.get('f'), qq = (q.get('q') || '').trim(), keep = q.get('keep');
    if (!['all', 'group', 'find'].includes(list) || !filterOk(f)) return err(res, 'bad_request');
    if (list === 'group' && (!g || g.length > 512)) return err(res, 'bad_request');
    if (list === 'find' && (!qq || qq.length > 100)) return err(res, 'bad_request');
    if (keep !== null && !isHandle(keep)) return err(res, 'bad_request');
    if (!throttleOpen()) return err(res, 'too_fast');
    return read(res, () => {
      // B3: a locked-out group behaves exactly as an absent one: 409 gone (review K7, mock item 7).
      if (list === 'group' && (!groupOf(pl, g) || lockedOut(groupOf(pl, g)))) return E('gone');
      const { ids, hidden } = channelIds(pl, list, g, f || 'all', qq);
      // Review K3: no locked-out count for a search (a name oracle); kept for the group and All views.
      const lo = list === 'find' ? 0 : pl.groups.filter(lockedOut).reduce((a, x) => a + pl.members.get(x.k).length, 0);
      const s = pushSnap({ kind: 'channels', pid: pl.id, ids });
      const kid = keep ? pl.handleToId.get(keep) : undefined;
      const ki = kid === undefined ? -1 : ids.indexOf(kid);
      const from = Math.floor(Math.max(0, ki) / 60) * 60;
      return ok({ snap: s.id, wd: s.wd, count: ids.length, hidden, lockedOut: lo, listLocked: false, keepIndex: ki, from, rows: ids.slice(from, from + 60).map((i) => cRow(pl, pl.ch[i])) });
    });
  }
  if (p === '/api/ed/channels/rows') {
    const id = q.get('snap'), from = intParam(q, 'from', 0, 2 ** 31 - 1), n = intParam(q, 'n', 1, 100, 100);
    if (id === null || from === null || n === null) return err(res, 'bad_request');
    return read(res, () => {
      const s = snaps.find((x) => x.id === id);
      if (!s || s.kind !== 'channels' || s.pid !== current.id) return E('snapshot_gone');
      return ok({ snap: s.id, from, stale: s.version !== version, rows: s.ids.slice(from, from + n).map((i) => (pl.ch[i] ? cRow(pl, pl.ch[i]) : null)) });
    });
  }
  return write(req, res, body);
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

const has = (o, k) => o[k] !== undefined && o[k] !== null;
const strList = (v, max) => (Array.isArray(v) && v.length <= max && v.every((x) => typeof x === 'string') ? [...new Set(v)] : null);

/**
 * PhoneEditorApi.toWrite: shape errors answer 400 (not counted, rid not kept); an unknown handle answers 409 gone (a
 * processed write: counted and kept). Returns null when the write may be queued.
 */
function validate(pl, b) {
  const handles = (v, max, allowEmpty) => {
    const hs = strList(v, max);
    if (!hs || (!hs.length && !allowEmpty)) return 'bad_request';
    for (const h of hs) { if (!isHandle(h)) return 'bad_request'; }
    for (const h of hs) { if (!pl.handleToId.has(h)) return 'gone'; }
    return null;
  };
  const groupKeyOk = (k) => typeof k === 'string' && k.length >= 1 && k.length <= 512;
  const groups = (v, max) => { const ks = strList(v, max); return ks && ks.length && ks.every(groupKeyOk) ? null : 'bad_request'; };
  const target = () => {
    const hk = has(b, 'keys'), ha = has(b, 'allInGroup');
    if (hk === ha) return 'bad_request';
    if (hk) return handles(b.keys, 500, false);
    const a = b.allInGroup;
    if (typeof a !== 'object' || !groupKeyOk(a.g) || !filterOk(a.f === undefined ? null : a.f)) return 'bad_request';
    return has(a, 'except') ? handles(a.except, 500, true) : null;
  };
  const optHandle = (k) => { if (!has(b, k)) return null; if (!isHandle(b[k])) return 'bad_request'; return pl.handleToId.has(b[k]) ? null : 'gone'; };
  const renameTo = () => { if (!has(b, 'name')) return null; if (typeof b.name !== 'string') return 'bad_request'; return [...b.name].length <= 80 && nameOk(b.name) ? null : 'bad_name'; };
  switch (b.op) {
    case 'hideChannels': return typeof b.hidden !== 'boolean' ? 'bad_request' : target();
    case 'moveChannels': return !groupKeyOk(b.to) ? 'bad_request' : target();
    case 'placeChannels': return !groupKeyOk(b.g) ? 'bad_request' : (handles(b.keys, 100, false) || optHandle('after') || optHandle('before'));
    case 'renameChannel': return !has(b, 'key') ? 'bad_request' : (optHandle('key') || renameTo());
    case 'hideGroups': return typeof b.hidden !== 'boolean' ? 'bad_request' : groups(b.keys, 500);
    case 'placeGroups': return groups(b.keys, 100);
    case 'renameGroup': {
      if (!groupKeyOk(b.key)) return 'bad_request';
      const r = renameTo(); if (r) return r;
      return !has(b, 'name') && b.key.startsWith('u:') ? 'bad_name' : null;   // a custom group always needs a name
    }
    case 'createGroup': return typeof b.name !== 'string' || [...b.name].length > 80 || !nameOk(b.name) ? 'bad_name' : null;
    case 'deleteGroups': return groups(b.keys, 50);
    default: return 'bad_request';
  }
}

function resolveTarget(pl, b) {
  if (Array.isArray(b.keys)) return b.keys.map((h) => pl.handleToId.get(h));
  const a = b.allInGroup;
  const g = groupOf(pl, a.g);
  if (!g || lockedOut(g)) return 'gone';
  const except = new Set((a.except || []).map((h) => pl.handleToId.get(h)));
  return channelIds(pl, 'group', a.g, a.f || 'all', '').ids.filter((i) => !except.has(i));
}

/** The repository's part (WriteResult): runs in the lane. A string is a 409 code. */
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
      const block = b.keys.map((h) => pl.handleToId.get(h));
      const m = pl.members.get(b.g); const rest = m.filter((i) => !block.includes(i));
      const after = has(b, 'after') ? pl.handleToId.get(b.after) : null, before = has(b, 'before') ? pl.handleToId.get(b.before) : null;
      const at = anchorIndex(rest, after, before); if (at === null) return 'gone';
      rest.splice(at, 0, ...block); pl.members.set(b.g, rest); res.changed = block.length; return res;
    }
    case 'renameChannel': {
      const c = pl.ch[pl.handleToId.get(b.key)]; const name = has(b, 'name') ? nameOk(b.name) : null;
      c.n = name || c.pn; c.ren = !!name; res.changed = 1; return res;
    }
    case 'hideGroups': {
      for (const k of b.keys) { const g = groupOf(pl, k); if (!g || lockedOut(g)) return 'gone'; if (g.rh) { res.skippedByRule++; continue; } if (g.h !== !!b.hidden) { g.h = !!b.hidden; res.changed++; } }
      return res;
    }
    case 'placeGroups': {
      for (const k of b.keys) { const g = groupOf(pl, k); if (!g || lockedOut(g)) return 'gone'; }
      for (const k of [b.after, b.before]) { if (k != null && groupOf(pl, k) && lockedOut(groupOf(pl, k))) return 'gone'; }   // B3: a locked anchor is GONE
      const rest = pl.groups.filter((g) => !b.keys.includes(g.k)).map((g) => g.k);
      const at = anchorIndex(rest, b.after, b.before); if (at === null) return 'gone';
      rest.splice(at, 0, ...b.keys);
      const byKey = new Map(pl.groups.map((g) => [g.k, g]));
      pl.groups = rest.map((k) => byKey.get(k)); res.changed = b.keys.length; return res;
    }
    case 'renameGroup': {
      const g = groupOf(pl, b.key); if (!g || lockedOut(g)) return 'gone';
      const name = has(b, 'name') ? nameOk(b.name) : null;
      g.n = name || g.pn; g.ren = !!name && !g.cu; res.changed = 1;
      if (name && /xxx/i.test(name)) { g.h = true; g.rh = true; res.ruleHidden = 'XXX'; }
      return res;
    }
    case 'createGroup': {
      const name = nameOk(b.name);
      const g = { k: newCustomKey(), n: name, pn: name, cu: true, ad: false, h: false, rh: false, ren: false, locked: false };
      if (/xxx/i.test(name)) { g.h = true; g.rh = true; res.ruleHidden = 'XXX'; }
      pl.groups.unshift(g); pl.members.set(g.k, []); res.changed = 1; res.key = g.k; return res;
    }
    case 'deleteGroups': {
      const del = b.keys.map((k) => groupOf(pl, k)).filter((g) => g && g.cu && !lockedOut(g));
      if (!del.length) return 'gone';
      // A member whose provider group is locked out cannot leave through the phone (REFUSED -> refused_locked_members).
      for (const g of del) { for (const i of pl.members.get(g.k)) { const home = groupOf(pl, pl.ch[i].home); if (home && lockedOut(home)) return 'refused_locked_members'; } }
      for (const g of del) {
        for (const i of pl.members.get(g.k)) { const c = pl.ch[i]; c.gk = c.home; pl.members.get(c.home).push(i); }
        pl.members.delete(g.k); pl.groups = pl.groups.filter((x) => x.k !== g.k); res.changed++;
      }
      return res;
    }
    default: return 'bad_request';
  }
}

// rid -> entry {p, resolve, done, answer}; one serial lane of at most 4 (PhoneEditorApi.lane).
const laneQ = [];
let laneBusy = false;
function newEntry() { let resolve; const p = new Promise((r) => { resolve = r; }); return { p, resolve, done: false, answer: null }; }
/** A processed write: counted in wd, its answer kept under its rid. */
function finish(e, a) { if (e.done) return; e.done = true; e.answer = a; writesDone++; e.resolve(a); }
/** Answered without being processed (400, 404, 429, playlist_changed, 503 before queueing): not counted, rid forgotten. */
function drop(rid, e, a) { if (rids.get(rid) === e) rids.delete(rid); if (!e.done) { e.done = true; e.answer = a; e.resolve(a); } }
async function awaitEntry(res, e) {
  if (e.done) return send(res, e.answer);
  const a = await Promise.race([e.p, sleep(WRITE_WAIT).then(() => null)]);
  return send(res, a || E('slow'));
}

async function pumpLane() {
  if (laneBusy) return;
  laneBusy = true;
  while (laneQ.length) {
    const w = laneQ.shift();
    await sleep(latency + w.delay);
    let a;
    if (endedWhy) a = A(410, { error: 'ended' });
    else if (w.pid !== current.id) a = E('gone');
    else {
      const out = apply(current, w.b);
      if (typeof out === 'string') a = E(out);
      else { bump(); a = ok(out); }
    }
    finish(w.e, a);
  }
  laneBusy = false;
}

async function write(req, res, b) {
  // Order as PhoneEditorApi.write: rid first (a resend waits on the original, even while it still runs), then pl,
  // the shape and the handles, the token bucket, the lane.
  if (!b || !isRid(b.rid)) return err(res, 'bad_request');
  const rid = b.rid;
  if (rids.has(rid)) return awaitEntry(res, rids.get(rid));
  const e = newEntry();
  rids.set(rid, e);
  while (rids.size > 32) rids.delete(rids.keys().next().value);
  const pl = current;
  let pre = typeof b.pl !== 'number' ? 'bad_request' : b.pl !== pl.id ? 'playlist_changed' : validate(pl, b);
  if (!pre && failNext && failNext.n > 0) { failNext.n--; pre = failNext.code; }
  if (!pre && !takeToken()) pre = 'too_fast';
  if (pre) {
    const a = pre === 'ended' ? A(410, { error: 'ended' }) : E(pre);
    if (a.status === 409 && pre !== 'playlist_changed') finish(e, a); else drop(rid, e, a);
    return send(res, a);
  }
  const slow = slowNext && slowNext.n > 0 ? (slowNext.n--, slowNext) : null;
  if (slow && !slow.apply) { const a = E('slow'); drop(rid, e, a); return send(res, a); }   // never queued, never runs
  if (laneQ.length >= 4) { const a = E('queue_full'); drop(rid, e, a); return send(res, a); }
  laneQ.push({ b, e, pid: pl.id, delay: slow ? slow.ms : 0 });
  pumpLane();
  if (slow) return err(res, 'slow');   // answered while still queued or running: it lands later under the same rid
  return awaitEntry(res, e);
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
    else if (p === '/__mock/slow') slowNext = { n: Number(q.get('n') || 1), apply: q.get('apply') === '1', ms: Number(q.get('ms') || 2500) };
    else if (p === '/__mock/ready') readyNext = Number(q.get('n') || 1);
    else if (p === '/__mock/readslow') readSlow = { n: Number(q.get('n') || 1), ms: Number(q.get('ms') || 9000) };
    else if (p === '/__mock/limits') { if (q.has('bucket')) limits.bucket = q.get('bucket') === '1'; if (q.has('reads')) limits.reads = q.get('reads') === '1'; if (q.has('readTimeout')) limits.readTimeout = Number(q.get('readTimeout')); }
    else if (p === '/__mock/state') { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ version, writesDone, rids: rids.size, laneQ: laneQ.length, opens: opensWindow.length, playlist: current.id })); return; }
    else if (p === '/__mock/net') netDrops = Number(q.get('n') || 1);
    else if (p === '/__mock/bump') { const g = current.groups.find((x) => !x.cu && !x.locked); g.n = g.n.replace(/ \(TV\)$/, '') + ' (TV)'; version++; }
    else if (p === '/__mock/end') endedWhy = q.get('why') || true;
    else if (p === '/__mock/latency') latency = Number(q.get('ms') || 0);
    else if (p === '/__mock/pin') { pinSet = q.get('on') === '1'; version++; }
    else if (p === '/__mock/purpose') purpose = q.get('p') || 'CHANNEL_EDITOR';
    else if (p === '/__mock/reset') { reset(); tokens = 10; readyNext = 0; readSlow = null; }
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
    if (!/(^|;\s*)tb=1/.test(req.headers.cookie || '')) return text(res, 401, 'Pair first');   // PhoneApi: text/plain
    let body = null;
    if (req.method === 'POST') {
      if (req.headers['x-thebox'] !== '1') return text(res, 403, 'Forbidden');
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
