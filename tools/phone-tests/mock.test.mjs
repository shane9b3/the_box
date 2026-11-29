// The mock server answers as PhoneEditorApi does (review K13): run against a spawned mock on a free port.
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import path from 'node:path';
import net from 'node:net';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));

function freePort() {
  return new Promise((resolve) => { const s = net.createServer(); s.listen(0, () => { const p = s.address().port; s.close(() => resolve(p)); }); });
}

let proc, base;
test.before(async () => {
  const port = await freePort();
  proc = spawn(process.execPath, [path.join(here, 'mock-server.mjs'), '--port', String(port), '--rows', '600', '--groups', '20', '--latency', '5'], { stdio: ['ignore', 'pipe', 'inherit'] });
  await new Promise((resolve) => proc.stdout.once('data', resolve));
  base = `http://127.0.0.1:${port}`;
});
test.after(() => { if (proc) proc.kill(); });

const H = { Cookie: 'tb=1', 'X-TheBox': '1', 'Content-Type': 'application/json' };
async function req(p, body, method) {
  const r = await fetch(base + p, { method: method || (body ? 'POST' : 'GET'), headers: H, body: body ? JSON.stringify(body) : undefined });
  const t = await r.text();
  let b = {};
  try { b = JSON.parse(t); } catch (e) { b = { text: t }; }
  return { status: r.status, body: b, type: r.headers.get('content-type') };
}
const mock = (p) => fetch(base + '/__mock/' + p).then((r) => r.text());
const state = () => fetch(base + '/__mock/state').then((r) => r.json());
let ridN = 0;
const rid = () => ('r' + String(++ridN)).padEnd(16, 'x');

async function fresh() { await mock('reset'); }
async function someChannels(g) {
  const o = await req('/api/ed/channels/open?list=group&g=' + encodeURIComponent(g || 'g:news'));
  assert.equal(o.status, 200);
  return o.body.rows;
}

test('group open of a locked or absent group answers 409 gone (item 7, K7)', async () => {
  await fresh();
  assert.equal((await req('/api/ed/channels/open?list=group&g=g:nope')).status, 409);
  assert.equal((await req('/api/ed/channels/open?list=group&g=g:kids')).status, 200);
  await mock('pin?on=1');
  const r = await req('/api/ed/channels/open?list=group&g=g:kids');
  assert.equal(r.status, 409);
  assert.equal(r.body.error, 'gone');
  await mock('pin?on=0');
});

test('a resend while the original still runs waits on it and runs once (item 1)', async () => {
  await fresh();
  const rows = await someChannels();
  const w = { pl: 1, rid: rid(), op: 'hideChannels', keys: [rows[1].k], hidden: true };
  await mock('slow?n=1&apply=1&ms=400');
  const first = await req('/api/ed/write', w);
  assert.equal(first.status, 503);                      // answered while still queued
  const again = await req('/api/ed/write', w);          // same rid: waits on the same pending write
  assert.equal(again.status, 200);
  assert.equal(again.body.changed, 1);
  assert.equal((await state()).writesDone, 1);
  const third = await req('/api/ed/write', w);
  assert.equal(third.body.changed, 1);                  // the stored answer, not a second run
  assert.equal((await state()).writesDone, 1);
});

test('wd counts 200 and 409 only; 400, 429, playlist_changed and a ready 503 are not counted or kept (item 2, K5)', async () => {
  await fresh();
  const rows = await someChannels();
  const k = rows[2].k;
  assert.equal((await req('/api/ed/write', { pl: 1, rid: rid(), op: 'hideChannels', keys: [], hidden: true })).status, 400);
  assert.equal((await req('/api/ed/write', { pl: 2, rid: rid(), op: 'hideChannels', keys: [k], hidden: true })).body.error, 'playlist_changed');
  await mock('fail?code=too_fast&n=1');
  const r429 = rid();
  assert.equal((await req('/api/ed/write', { pl: 1, rid: r429, op: 'hideChannels', keys: [k], hidden: true })).status, 429);
  await mock('ready?n=1');
  const r503 = rid();
  assert.equal((await req('/api/ed/write', { pl: 1, rid: r503, op: 'hideChannels', keys: [k], hidden: true })).status, 503);
  assert.equal((await state()).writesDone, 0);
  // Their rids were forgotten: a resend runs.
  assert.equal((await req('/api/ed/write', { pl: 1, rid: r503, op: 'hideChannels', keys: [k], hidden: true })).status, 200);
  assert.equal((await state()).writesDone, 1);
  const gone = await req('/api/ed/write', { pl: 1, rid: rid(), op: 'hideChannels', keys: ['A'.repeat(22)], hidden: true });
  assert.equal(gone.status, 409);
  assert.equal(gone.body.error, 'gone');
  assert.equal((await state()).writesDone, 2);
});

test('an unknown anchor handle answers 409 gone, never a place at the end (item 3)', async () => {
  await fresh();
  const rows = await someChannels();
  const r = await req('/api/ed/write', { pl: 1, rid: rid(), op: 'placeChannels', g: 'g:news', keys: [rows[0].k], after: 'B'.repeat(22) });
  assert.equal(r.status, 409);
  assert.equal(r.body.error, 'gone');
});

test('/api/ed/playlist needs a rid and bumps the version (item 6)', async () => {
  await fresh();
  assert.equal((await req('/api/ed/playlist', { id: 2 })).status, 400);
  const v0 = (await state()).version;
  const r = await req('/api/ed/playlist', { id: 2, rid: rid() });
  assert.equal(r.status, 200);
  assert.equal(r.body.current, 2);
  assert.equal((await state()).version, v0 + 1);
  assert.equal((await req('/api/ed/playlist', { id: 99, rid: rid() })).status, 404);
});

test('paging parameters are checked, not clamped; 405 for a wrong method (item 10)', async () => {
  await fresh();
  const o = await req('/api/ed/groups/open');
  assert.equal((await req('/api/ed/groups/rows?snap=' + o.body.snap)).status, 400);            // no from
  assert.equal((await req('/api/ed/groups/rows?snap=' + o.body.snap + '&from=0&n=61')).status, 400);
  assert.equal((await req('/api/ed/groups/rows?snap=' + o.body.snap + '&from=0&n=60')).status, 200);
  assert.equal((await req('/api/ed/channels/open?list=all&keep=nothandle')).status, 400);
  assert.equal((await req('/api/ed/groups/open', null, 'DELETE')).status, 405);
  assert.equal(typeof o.body.rows[0].ad, 'boolean');                                            // item 13
});

test('401 and 403 are text/plain as PhoneApi sends them (item 11)', async () => {
  const r = await fetch(base + '/api/ed/groups/open');
  assert.equal(r.status, 401);
  assert.match(r.headers.get('content-type'), /text\/plain/);
  const f = await fetch(base + '/api/ed/write', { method: 'POST', headers: { Cookie: 'tb=1' }, body: '{}' });
  assert.equal(f.status, 403);
  assert.match(f.headers.get('content-type'), /text\/plain/);
});

test('optional limits: token bucket and the 2-read semaphore answer 429 too_fast (item 4)', async () => {
  await fresh();
  const rows = await someChannels();
  await mock('limits?bucket=1');
  const codes = [];
  for (let i = 0; i < 12; i++) codes.push((await req('/api/ed/write', { pl: 1, rid: rid(), op: 'hideChannels', keys: [rows[i % 5].k], hidden: i % 2 === 0 })).status);
  await mock('limits?bucket=0');
  assert.equal(codes.filter((c) => c === 200).length, 10);
  assert.equal(codes.filter((c) => c === 429).length, 2);
  await mock('limits?reads=1&readTimeout=300');
  await mock('readslow?n=2&ms=600');
  const slow = await Promise.all([req('/api/ed/groups/open'), req('/api/ed/groups/open')]);
  assert.deepEqual(slow.map((r) => r.status), [503, 503]);   // past the read timeout
  const busy = await req('/api/ed/groups/open');              // both permits still held by the slow reads
  assert.equal(busy.status, 429);
  await new Promise((r) => setTimeout(r, 450));
  assert.equal((await req('/api/ed/groups/open')).status, 200);
  await mock('limits?reads=0&readTimeout=8000');
});

test('deleteGroups of a group with a locked member answers refused_locked_members (item 12)', async () => {
  await fresh();
  const c = await req('/api/ed/write', { pl: 1, rid: rid(), op: 'createGroup', name: 'Mine' });
  const adult = await someChannels('g:kids');   // groups[3] (key g:kids) is the locked 'Adult Zone'
  await req('/api/ed/write', { pl: 1, rid: rid(), op: 'moveChannels', keys: [adult[0].k], to: c.body.key });
  await mock('pin?on=1');
  const d = await req('/api/ed/write', { pl: 1, rid: rid(), op: 'deleteGroups', keys: [c.body.key] });
  await mock('pin?on=0');
  assert.equal(d.status, 409);
  assert.equal(d.body.error, 'refused_locked_members');
});
