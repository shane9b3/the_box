import test from 'node:test';
import assert from 'node:assert/strict';
import { core, viewOf, keys } from './helpers.mjs';

test('ingest fills pages and reports them loaded only when complete', () => {
  const v = core.newView(60);
  v.count = 130;
  core.ingest(v, 0, Array.from({ length: 60 }, (_, i) => ({ k: 'k' + i })));
  assert.ok(core.pageLoaded(v, 0));
  assert.ok(!core.pageLoaded(v, 1));
  core.ingest(v, 120, Array.from({ length: 10 }, (_, i) => ({ k: 'k' + (120 + i) })));
  assert.ok(core.pageLoaded(v, 2));   // last page is short
  core.ingest(v, 60, Array.from({ length: 30 }, (_, i) => ({ k: 'k' + (60 + i) })));
  assert.ok(!core.pageLoaded(v, 1));  // half a page
  core.ingest(v, 90, Array.from({ length: 30 }, (_, i) => ({ k: 'k' + (90 + i) })));
  assert.ok(core.pageLoaded(v, 1));
  assert.equal(core.rowAt(v, 125).k, 'k125');
  assert.equal(core.rowAt(core.newView(), 3), undefined);
});

test('move op = a real splice, across and within pages, with logical/physical inverse', () => {
  const n = 150;
  for (const [from, to] of [[3, 130], [130, 3], [10, 11], [11, 10], [0, 149], [149, 0], [59, 60]]) {
    const v = viewOf(n);
    core.moveRow(v, from, to);
    const arr = Array.from({ length: n }, (_, i) => 'k' + i);
    const [x] = arr.splice(from, 1); arr.splice(to, 0, x);
    assert.deepEqual(keys(v), arr, `move ${from}->${to}`);
    for (let p = 0; p < n; p++) assert.equal(core.logicalOf(v.ops, p, 0), arr.indexOf('k' + p));
  }
});

test('stacked move, remove and insert ops keep matching a plain array model', () => {
  const v = viewOf(100);
  const model = Array.from({ length: 100 }, (_, i) => 'k' + i);
  const mv = (f, t) => { core.moveRow(v, f, t); const [x] = model.splice(f, 1); model.splice(t, 0, x); };
  mv(5, 90); mv(90, 2); mv(0, 99);
  assert.equal(core.removeKeys(v, ['k20', 'k21', 'k77']), 3);
  for (const k of ['k20', 'k21', 'k77']) model.splice(model.indexOf(k), 1);
  core.insertRow(v, 0, { k: 'new', n: 'New' });
  model.unshift('new');
  mv(50, 3);
  assert.equal(v.count, model.length);
  assert.deepEqual(keys(v), model);
  assert.equal(core.findKey(v, 'new'), model.indexOf('new'));
  assert.equal(core.findKey(v, 'k20'), -1);
});

test('neededPages maps logical rows through the ops to snapshot pages', () => {
  const v = viewOf(180);
  core.moveRow(v, 5, 170);
  assert.deepEqual(core.neededPages(v, 168, 172), [0, 2]);    // logical 170 is snapshot row 5 (page 0), its neighbours are page 2
});

test('applyHide flips, counts, skips rule-hidden rows, and can drop rows the filter excludes', () => {
  const v = viewOf(10); v.hidden = 0;
  core.patchRows(v, ['k3'], (r) => { r.rh = true; });
  assert.equal(core.applyHide(v, { keys: ['k1', 'k2', 'k3'] }, true, false), 2);
  assert.equal(v.hidden, 2);
  assert.equal(core.rowAt(v, 3).h, false);        // rule hidden: untouched
  assert.equal(core.applyHide(v, { keys: ['k1'] }, false, true), 1);   // filter "hidden": row leaves
  assert.equal(v.count, 9);
  assert.equal(v.hidden, 1);
  assert.equal(core.rowAt(v, 1).k, 'k2');
});

test('applyHide all-in-group honours except', () => {
  const v = viewOf(6);
  assert.equal(core.applyHide(v, { all: true, except: ['k0', 'k5'] }, true, false), 4);
  assert.deepEqual(keys(v).map((k, i) => core.rowAt(v, i).h), [false, true, true, true, true, false]);
});

test('applyRename and applyMove', () => {
  const v = viewOf(4);
  core.applyRename(v, 'k1', '  Cinema  ');
  assert.equal(core.rowAt(v, 1).n, 'Cinema');
  assert.equal(core.rowAt(v, 1).ren, true);
  core.applyRename(v, 'k1', '');
  assert.equal(core.rowAt(v, 1).n, 'Row 1');
  assert.equal(core.rowAt(v, 1).ren, false);
  core.applyMove(v, { keys: ['k0', 'k2'] }, 'News', false);
  assert.equal(core.rowAt(v, 2).g, 'News');
  core.applyMove(v, { keys: ['k0', 'k2'] }, 'News', true);
  assert.deepEqual(keys(v), ['k1', 'k3']);
});

test('applyPlace uses the key when the index went stale', () => {
  const v = viewOf(10);
  core.moveRow(v, 0, 9);                       // k0 now last
  assert.ok(core.applyPlace(v, 'k4', 3, 0));    // index 3 is k4? after the move logical 3 is k4
  assert.equal(core.rowAt(v, 0).k, 'k4');
  assert.ok(core.applyPlace(v, 'k8', 0, 1));    // stale index: found by key
  assert.equal(core.rowAt(v, 1).k, 'k8');
});

test('cloneView isolates later patches (rollback copy)', () => {
  const v = viewOf(5);
  const snap = core.cloneView(v);
  core.applyHide(v, { keys: ['k0'] }, true, true);
  core.moveRow(v, 0, 2);
  assert.equal(snap.count, 5);
  assert.equal(core.rowAt(snap, 0).h, false);
  assert.deepEqual(keys(snap), ['k0', 'k1', 'k2', 'k3', 'k4']);
  assert.notDeepEqual(keys(v), keys(snap));
});
