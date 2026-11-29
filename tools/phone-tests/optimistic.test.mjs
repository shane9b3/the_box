import test from 'node:test';
import assert from 'node:assert/strict';
import { core, viewOf, keys } from './helpers.mjs';

/** A lane over a fake TV: [replies] are consumed one per send. */
function harness(replies, n = 20) {
  const h = { view: viewOf(n), sends: [], events: [], timers: [], replies: replies.slice() };
  let ridN = 0;
  h.lane = core.createLane({
    rid: () => 'rid' + String(++ridN).padStart(13, '0'),
    pl: () => 7,
    snapshot: () => core.cloneView(h.view),
    restore: (s) => { h.view = s; },
    send: (body) => {
      h.sends.push(body);
      const r = h.replies.shift();
      if (r === 'network') return Promise.reject(new Error('net'));
      return Promise.resolve(r);
    },
    later: (fn, ms) => { h.timers.push({ fn, ms }); },
    onEvent: (ev) => h.events.push(ev)
  });
  h.hide = (ks) => h.lane.submit({ op: 'hideChannels', fields: { keys: ks, hidden: true },
    apply: () => core.applyHide(h.view, { keys: ks }, true, false) });
  h.tick = () => new Promise((r) => setImmediate(r));
  return h;
}
const hiddenKeys = (h) => keys(h.view).filter((k, i) => core.rowAt(h.view, i).h);

test('200: the optimistic state stays, no rollback', async () => {
  const h = harness([{ status: 200, body: { ok: true, changed: 1 } }]);
  h.hide(['k1']);
  assert.deepEqual(hiddenKeys(h), ['k1']);
  await h.tick(); await h.tick();
  assert.deepEqual(hiddenKeys(h), ['k1']);
  assert.equal(h.events.find((e) => e.type === 'landed').resp.changed, 1);
  assert.equal(h.lane.pending(), 0);
});

test('409 rolls back and keeps the later queued edits', async () => {
  const h = harness([{ status: 409, body: { error: 'gone' } }, { status: 200, body: { ok: true } }]);
  h.hide(['k1']);
  h.hide(['k2']);                       // queued behind the first, applied optimistically too
  assert.deepEqual(hiddenKeys(h), ['k1', 'k2']);
  await h.tick(); await h.tick(); await h.tick();
  assert.deepEqual(hiddenKeys(h), ['k2']);     // k1 rolled back, k2 re-applied and landed
  const rej = h.events.find((e) => e.type === 'rejected');
  assert.equal(rej.code, 'gone');
  assert.equal(core.errorText(rej.code, {}).includes('reloaded'), true);
});

test('503 slow keeps the optimistic state and resends the SAME rid once', async () => {
  const h = harness([{ status: 503, body: { error: 'slow' } }, { status: 200, body: { ok: true, changed: 1 } }]);
  h.hide(['k1']);
  await h.tick(); await h.tick();
  assert.deepEqual(hiddenKeys(h), ['k1']);      // not rolled back
  const u = h.events.find((e) => e.type === 'unknown');
  assert.ok(u.resending);
  assert.equal(h.timers.length, 1);
  h.timers[0].fn();                              // the 1.5 s timer fires
  await h.tick(); await h.tick();
  assert.equal(h.sends.length, 2);
  assert.equal(h.sends[0].rid, h.sends[1].rid);
  assert.deepEqual(h.sends[0], h.sends[1]);
  assert.ok(h.events.some((e) => e.type === 'landed'));
  assert.deepEqual(hiddenKeys(h), ['k1']);
});

test('network error twice: state kept, entry released, caller reopens (no rollback)', async () => {
  const h = harness(['network', 'network']);
  h.hide(['k1']);
  await h.tick(); await h.tick();
  h.timers[0].fn();
  await h.tick(); await h.tick();
  assert.deepEqual(hiddenKeys(h), ['k1']);
  const last = h.events.filter((e) => e.type === 'unknown').pop();
  assert.equal(last.resending, false);
  assert.equal(h.lane.pending(), 0);
  assert.ok(h.events.some((e) => e.type === 'idle'));
});

test('resend answered 409 after an unknown first try does roll back', async () => {
  const h = harness([{ status: 503, body: { error: 'slow' } }, { status: 409, body: { error: 'gone' } }]);
  h.hide(['k1']);
  await h.tick(); await h.tick();
  h.timers[0].fn();
  await h.tick(); await h.tick();
  assert.deepEqual(hiddenKeys(h), []);
});

test('classify: three outcomes', () => {
  assert.equal(core.classify(200, { ok: true }).kind, 'landed');
  for (const [s, code] of [[400, 'bad_name'], [409, 'refused'], [409, 'storage'], [429, 'too_fast'], [403, null]]) assert.equal(core.classify(s, code ? { error: code } : {}).kind, 'rejected', s + code);
  for (const s of [503, 500, 502, 0]) assert.equal(core.classify(s, { error: 'slow' }).kind, 'unknown', String(s));
  assert.equal(core.classify(503, { error: 'not_ready' }).kind, 'rejected');
  assert.equal(core.classify(410, { error: 'ended', why: 'stopped_on_tv' }).kind, 'ended');
  assert.equal(core.classify(401, {}).kind, 'ended');
});

test('queue is capped at 4 and a 410 ends the lane', async () => {
  const h = harness([{ status: 200, body: {} }, { status: 200, body: {} }, { status: 200, body: {} }, { status: 200, body: {} }]);
  for (let i = 0; i < 4; i++) assert.ok(h.hide(['k' + i]));
  assert.equal(h.hide(['k9']), null);
  const e = harness([{ status: 410, body: { error: 'ended', why: 'stopped_on_tv' } }]);
  e.hide(['k1']);
  await e.tick(); await e.tick();
  assert.equal(e.events[0].type, 'ended');
  assert.equal(e.events[0].why, 'stopped_on_tv');
  assert.equal(e.hide(['k2']), null);
});

test('a stale reopen (wd < sent) is dropped, then accepted after two drops', () => {
  assert.equal(core.staleOpen(10, 10, 1, 0), true);      // our write has not been processed yet
  assert.equal(core.staleOpen(11, 10, 1, 0), false);
  assert.equal(core.staleOpen(10, 10, 1, 2), false);     // never block forever
  assert.equal(core.staleOpen(10, 10, 0, 0), false);
  assert.equal(core.staleOpen(undefined, 10, 3, 0), false);
  assert.equal(core.staleOpen(5, null, 3, 0), false);
});

test('a write the server never counted does not make every later reopen drop twice (integration 2026-11-29)', () => {
  // The page sent 1 write; both tries failed on the network, so the server's wd never moved (stays 7).
  let base = core.openBase(7, null, 0, false);           // first open: base 7
  assert.equal(base, 7);
  const sent = 1;
  let drops = 0;
  while (core.staleOpen(7, base, sent, drops)) drops++;  // dropped twice, then accepted
  assert.equal(drops, 2);
  base = core.openBase(7, base, sent, drops >= 2);       // forced accept re-bases
  assert.equal(core.staleOpen(7, base, sent, 0), false); // the next reopen is taken at once
  assert.equal(core.staleOpen(8, base, sent + 1, 0), false);
  assert.equal(core.staleOpen(7, base, sent + 1, 0), true); // a genuinely newer write still guards
  assert.equal(core.openBase(9, 7, 2, false), 7);        // normal accept keeps the base
  assert.equal(core.openBase(undefined, 7, 2, true), 7);
});

test('a 404 no_playlist write did not land and is not counted', async () => {
  assert.equal(core.classify(404, { error: 'no_playlist' }).kind, 'rejected');
  assert.equal(core.notProcessed(404, 'no_playlist'), true);
  const h = harness([{ status: 404, body: { error: 'no_playlist' } }]);
  h.hide(['k1']);
  await h.tick(); await h.tick();
  assert.equal(h.lane.sent(), 0);
  assert.deepEqual(hiddenKeys(h), []);
});

test('rejected before processing does not count towards the stale check', async () => {
  const h = harness([{ status: 429, body: { error: 'too_fast' } }]);
  h.hide(['k1']);
  assert.equal(h.lane.sent(), 1);
  await h.tick(); await h.tick();
  assert.equal(h.lane.sent(), 0);
  assert.deepEqual(hiddenKeys(h), []);
});

test('reopen throttle: not while writing, dragging, scrolling; 1 per 2 s; 20 per minute', () => {
  const base = { now: 100000, lastReopenMs: 0, recent: [], writesPending: 0, dragging: false, lastScrollMs: 0 };
  assert.equal(core.reopenGate(base).ok, true);
  assert.equal(core.reopenGate(Object.assign({}, base, { writesPending: 1 })).ok, false);
  assert.equal(core.reopenGate(Object.assign({}, base, { dragging: true })).ok, false);
  assert.deepEqual(core.reopenGate(Object.assign({}, base, { lastScrollMs: 99800 })), { ok: false, wait: 200 });
  assert.deepEqual(core.reopenGate(Object.assign({}, base, { lastReopenMs: 99000 })), { ok: false, wait: 1000 });
  const many = Array.from({ length: 20 }, (_, i) => 90000 + i * 100);
  const g = core.reopenGate(Object.assign({}, base, { recent: many }));
  assert.equal(g.ok, false);
  assert.equal(g.wait, 90000 + 60000 - 100000);
});

test('selection: explicit ticks cap at 500; all-in-group uses except', () => {
  const sel = core.newSel();
  for (let i = 0; i < 500; i++) assert.equal(core.selToggle(sel, 'k' + i).over, false);
  assert.equal(core.selToggle(sel, 'k500').over, true);
  assert.equal(sel.keys.size, 500);
  assert.equal(core.selToggle(sel, 'k0').over, false);   // un-tick still works
  assert.equal(sel.keys.size, 499);
  assert.deepEqual(core.selTarget(core.newSel(), { g: 'x' }), { keys: [] });

  const s2 = core.newSel();
  core.selectAllInGroup(s2);
  core.selToggle(s2, 'k3');
  assert.equal(core.selChecked(s2, 'k3'), false);
  assert.equal(core.selChecked(s2, 'k4'), true);
  assert.equal(core.selCount(s2, 40), 39);
  assert.deepEqual(core.selTarget(s2, { g: 'u:abc', f: 'shown' }), { allInGroup: { g: 'u:abc', f: 'shown', except: ['k3'] } });
  assert.deepEqual(core.selPatchTarget(s2), { all: true, except: ['k3'] });
  const body = JSON.stringify(Object.assign({ pl: 1, rid: 'r', op: 'hideChannels' }, core.selTarget(sel, {}), { hidden: true }));
  assert.ok(body.length < 16384, 'body ' + body.length);
});

test('newRid is 16 base64url characters', () => {
  const rid = core.newRid((n) => Uint8Array.from({ length: n }, (_, i) => i * 21 + 5));
  assert.match(rid, /^[A-Za-z0-9_-]{16}$/);
  const all = core.newRid((n) => new Uint8Array(n).fill(255));
  assert.equal(all, '____________'.padEnd(16, '_'));
});

test('every wire error code has a reason and a next step; PIN split; 403; 410 why', () => {
  for (const c of core.WIRE_CODES) {
    const t = core.errorText(c, { pinSet: true });
    assert.ok(t.length > 25, c);
    assert.ok(!/^Playback error/.test(t));
    assert.ok(/(try again|Wait|Check|Reload|Open|choose|Rename|reloaded|Enter|On the TV|start again|TV first|scan|after entering|move those|restart|on the TV|updates when)/i.test(t), c + ': ' + t);
  }
  assert.match(core.errorText('refused', { pinSet: true }), /PIN/);
  assert.doesNotMatch(core.errorText('refused', { pinSet: false }), /PIN/);
  assert.match(core.errorText('forbidden'), /different network address/);
  assert.match(core.errorText('ended', { why: 'stopped_on_tv' }), /stopped on the TV/);
  assert.match(core.errorText('ended', {}), /scan the new code/);
  assert.match(core.errorText('rule_hidden', { pattern: 'XXX' }), /“XXX”/);
  assert.equal(core.text('locked_note', { n: 3 }), '3 locked channels are not shown on your phone. Change them on the TV after entering the PIN.');
  assert.doesNotMatch(core.errorText('slow', { pinSet: false }), /PIN/);
});

test('formatters', () => {
  assert.equal(core.groupSub({ ch: 123, hch: 4 }), '123 channels · 4 hidden');
  assert.equal(core.groupSub({ ch: 1, hch: 0 }), '1 channel');
  assert.equal(core.dupName([{ k: 'a', n: 'News' }, null], ' news ', 'b'), true);
  assert.equal(core.dupName([{ k: 'a', n: 'News' }], 'news', 'a'), false);
});
