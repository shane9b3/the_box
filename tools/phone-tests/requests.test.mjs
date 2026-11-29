// Request plumbing: fetch that never hangs (K6), the read queue (K9), the open budget (K5) and failed opens (K7).
import test from 'node:test';
import assert from 'node:assert/strict';
import { core } from './helpers.mjs';

function deps(fetchImpl) {
  const timers = [];
  return {
    timers,
    d: {
      fetch: fetchImpl,
      setTimeout: (fn, ms) => { const t = { fn, ms, cleared: false }; timers.push(t); return t; },
      clearTimeout: (t) => { if (t) t.cleared = true; },
      AbortController: undefined
    }
  };
}
const tick = () => new Promise((r) => setImmediate(r));

test('fetchJsonWith: a body read that rejects resolves status 0 and clears the timer (K6)', async () => {
  const { d, timers } = deps(() => Promise.resolve({ status: 200, text: () => Promise.reject(new Error('reset')) }));
  const res = await core.fetchJsonWith(d, '/x', {}, 1000);
  assert.deepEqual(res, { status: 0, body: {} });
  assert.equal(timers[0].cleared, true);
});

test('fetchJsonWith: a fetch that never answers resolves status 0 at the timeout, even without AbortController', async () => {
  const { d, timers } = deps(() => new Promise(() => {}));
  const p = core.fetchJsonWith(d, '/x', {}, 1000);
  await tick();
  timers[0].fn();
  assert.deepEqual(await p, { status: 0, body: {} });
});

test('fetchJsonWith: a body that never ends also times out; a late answer is ignored', async () => {
  let finishBody;
  const { d, timers } = deps(() => Promise.resolve({ status: 200, text: () => new Promise((r) => { finishBody = r; }) }));
  const p = core.fetchJsonWith(d, '/x', {}, 1000);
  await tick(); await tick();
  timers[0].fn();
  assert.equal((await p).status, 0);
  finishBody('{"a":1}');
  await tick();
});

test('fetchJsonWith: JSON, empty and non-JSON bodies; a throwing fetch', async () => {
  const mk = (t, s) => deps(() => Promise.resolve({ status: s || 200, text: () => Promise.resolve(t) })).d;
  assert.deepEqual(await core.fetchJsonWith(mk('{"a":1}'), '/', {}, 9), { status: 200, body: { a: 1 } });
  assert.deepEqual(await core.fetchJsonWith(mk(''), '/', {}, 9), { status: 200, body: {} });
  assert.deepEqual(await core.fetchJsonWith(mk('Pair first', 401), '/', {}, 9), { status: 401, body: {} });
  assert.deepEqual(await core.fetchJsonWith(mk('null'), '/', {}, 9), { status: 200, body: {} });
  const thr = deps(() => { throw new Error('bad url'); }).d;
  assert.deepEqual(await core.fetchJsonWith(thr, '/', {}, 9), { status: 0, body: {} });
  const rej = deps(() => Promise.reject(new Error('offline'))).d;
  assert.deepEqual(await core.fetchJsonWith(rej, '/', {}, 9), { status: 0, body: {} });
});

test('nextRead: after a fling the visible page goes first and the passed-over pages are dropped (K9)', () => {
  const q = [];
  for (let p = 0; p < 30; p++) q.push({ gen: 3, page: p, id: 'p' + p });   // queued during the fling, oldest first
  const ctx = { gen: 3, need: { 33: true, 34: true }, pinned: {}, center: 33 };
  q.push({ gen: 3, page: 34, id: 'p34' });
  q.push({ gen: 3, page: 33, id: 'p33' });
  const a = core.nextRead(q, ctx);
  assert.equal(a.task.id, 'p33');
  assert.equal(a.dropped.length, 30);
  assert.equal(core.nextRead(q, ctx).task.id, 'p34');
  assert.equal(core.nextRead(q, ctx).task, null);
});

test('nextRead: other generations drop; the open and non-page reads keep their own priority; pinned pages stay', () => {
  const q = [
    { gen: 1, page: 2, id: 'old' },
    { gen: 2, page: 40, id: 'anchor' },              // a waiting place's anchor page, far from the view
    { gen: 2, page: 5, id: 'near' },
    { prio: 0, id: 'names' },
    { gen: 2, prio: 0, id: 'open' }
  ];
  const ctx = { gen: 2, need: { 5: true }, pinned: { 40: true }, center: 5 };
  const first = core.nextRead(q, ctx);
  assert.deepEqual(first.dropped.map((t) => t.id), ['old']);
  assert.equal(first.task.id, 'names');              // ties keep queue order
  assert.equal(core.nextRead(q, ctx).task.id, 'open');
  assert.equal(core.nextRead(q, ctx).task.id, 'anchor');
  assert.equal(core.nextRead(q, ctx).task.id, 'near');
  const noPrune = [{ gen: 2, page: 9, id: 'x' }];
  assert.equal(core.nextRead(noPrune, { gen: 2, need: null, center: 0 }).task.id, 'x');   // list still opening
});

test('open budget: automatic opens wait once 20 went out in 60 s, the user own ones included (K5, S5)', () => {
  const now = 1_000_000;
  assert.equal(core.openBudgetWait([], now), 0);
  const nineteen = Array.from({ length: 19 }, (_, i) => now - 50_000 + i * 1000);
  assert.equal(core.openBudgetWait(nineteen, now), 0);
  const twenty = nineteen.concat([now - 1000]);
  assert.equal(core.openBudgetWait(twenty, now), 10_000);   // the oldest leaves the window in 10 s
  const old = Array.from({ length: 40 }, () => now - 61_000);
  assert.equal(core.openBudgetWait(old, now), 0);
  const g = core.reopenGate({ now, lastReopenMs: 0, lastScrollMs: 0, recent: twenty, writesPending: 0 });
  assert.deepEqual(g, { ok: false, wait: 10_000 });
  assert.equal(core.reopenGate({ now, lastReopenMs: 0, lastScrollMs: 0, recent: [], writesPending: 0, placing: true }).ok, false);
});

test('a page that only retries within the budget can never reach the TV limit of 60 opens a minute', () => {
  // Simulate the worst case: every open fails at once and is retried as soon as the budget allows.
  const sent = [];
  for (let now = 0; now < 180_000; now += 100) if (core.openBudgetWait(sent, now) === 0) sent.push(now);
  assert.ok(sent.length > 40);
  for (const t of sent) assert.ok(sent.filter((x) => x > t - 60_000 && x <= t).length <= core.OPENS_PER_MIN);
});

test('openFailure: 409 gone on a group open leaves the group; elsewhere it retries (K7)', () => {
  assert.equal(core.openFailure('group', 409, 'gone'), 'leave_group');
  assert.equal(core.openFailure('groups', 409, 'gone'), 'retry');
  assert.equal(core.openFailure('group', 503, 'slow'), 'retry');
  assert.equal(core.openFailure('group', 429, 'too_fast'), 'retry');
  assert.equal(core.openFailure('all', 410, 'ended'), 'ended');
  assert.equal(core.openFailure('all', 401, null), 'ended');
  assert.equal(core.openFailure('all', 403, null), 'forbidden');
  assert.equal(core.openFailure('all', 404, 'no_playlist'), 'blocked');
  assert.equal(core.openFailure('all', -1, null), 'ignore');
  const t = core.errorText('group_gone');
  assert.match(t, /deleted, locked or left the playlist/);
  assert.match(t, /Pick another group/);
});
