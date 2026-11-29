// Review K1: a place is made by key on the list it was asked on, never by a remembered index on whatever list is open.
import test from 'node:test';
import assert from 'node:assert/strict';
import { core, viewOf, keys } from './helpers.mjs';

/** 300 rows, only the pages in [pages] loaded (60 a page). */
function partial(n, pages) {
  const full = viewOf(n);
  const v = core.newView(60);
  v.count = n; v.pcount = n;
  for (const p of pages) {
    const rows = [];
    for (let i = p * 60; i < Math.min(n, p * 60 + 60); i++) rows.push(core.rowAt(full, i));
    core.ingest(v, p * 60, rows);
  }
  return v;
}

test('placePlan: a far anchor whose page is not loaded is asked for, then sent by key', () => {
  const v = partial(300, [0]);
  const plan = core.placePlan(v, 'k5', 299);          // Move to bottom
  assert.equal(plan.status, 'missing');
  assert.deepEqual(plan.pages, [4]);
  core.ingest(v, 240, keys(viewOf(300)).slice(240).map((k) => ({ k, n: k })));
  const ok = core.placePlan(v, 'k5', 299);
  assert.equal(ok.status, 'ok');
  assert.equal(ok.from, 5);
  assert.deepEqual(ok.fields, { keys: ['k5'], after: 'k299' });   // the last row; no before at the end
});

test('placePlan re-finds the row by key after the indexes shifted', () => {
  const v = viewOf(20);
  core.removeKeys(v, ['k1']);                          // a row above went away: k5 is now at 4
  const plan = core.placePlan(v, 'k5', 0);
  assert.equal(plan.status, 'ok');
  assert.equal(plan.from, 4);
  assert.deepEqual(plan.fields, { keys: ['k5'], before: 'k0' });
});

test('placePlan: the row or an anchor that left the list is never placed blindly', () => {
  const v = viewOf(10);
  assert.equal(core.placePlan(v, 'nope', 3).status, 'gone');
  const w = viewOf(10);
  w.pages[0][3] = null;                                // removed on the TV (a null row)
  assert.equal(core.placePlan(w, 'k5', 4).status, 'gone');  // after = row 3 is gone: no "place at end" fallback
  assert.equal(core.placePlan(viewOf(10), 'k5', 5).status, 'noop');
  assert.equal(core.placePlan(viewOf(10), 'k5', 10).status, 'gone');
  const t = viewOf(5);
  core.insertRow(t, 0, { k: 'tmp:x', n: 'New' });
  assert.equal(core.placePlan(t, 'k2', 0).status, 'tmp');
});

test('placeCheck: another generation, snapshot or count aborts; the same list passes', () => {
  const cap = { gen: 4, snap: 's9', count: 300 };
  assert.equal(core.placeCheck(cap, { gen: 4, snap: 's9', count: 300 }), null);
  assert.equal(core.placeCheck(cap, { gen: 5, snap: 's9', count: 300 }), 'moved');   // group B opened (scenario A)
  assert.equal(core.placeCheck(cap, { gen: 4, snap: 's10', count: 300 }), 'moved');  // a soft reopen answered (scenario B)
  assert.equal(core.placeCheck(cap, { gen: 4, snap: 's9', count: 299 }), 'moved');
  assert.equal(core.placeCheck(cap, { gen: 4, snap: 's9', count: 300, ended: true }), 'ended');
});

test('scenario A end to end: wait for the anchor, the list changes meanwhile, nothing is sent', () => {
  const groupA = partial(300, [0]);
  const cap = { key: 'k5', gen: 1, snap: 'sA', count: 300 };
  assert.equal(core.placePlan(groupA, cap.key, 299).status, 'missing');
  // The user opens group B (gen 2, snap sB) whose row 5 is some other channel.
  const now = { gen: 2, snap: 'sB', count: 300 };
  assert.equal(core.placeCheck(cap, now), 'moved');    // the page aborts here; it never builds a write for B
});

test('the dragged row page and a waiting anchor page survive eviction (scenario C)', () => {
  const loaded = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13];
  const visible = [12, 13];
  const pinned = [0, 4];                               // drag started on page 0, anchor page 4
  const gone = core.evictPages(loaded, visible.concat(pinned), 12, 12);
  assert.equal(gone.length, 2);
  assert.ok(!gone.includes(0) && !gone.includes(4));
  assert.deepEqual(gone.sort((a, b) => a - b), [1, 2]);
});

test('physicalPage / centerPage never return NaN for an inserted row (review nit)', () => {
  const v = viewOf(130);
  core.insertRow(v, 0, { k: 'tmp:a', n: 'A' });
  assert.equal(core.physicalPage(v, 0), -1);
  assert.equal(core.centerPage(v, 0), 0);
  assert.equal(core.centerPage(v, 125), 2);
  assert.equal(core.centerPage(core.newView(60), 3), 0);
});
