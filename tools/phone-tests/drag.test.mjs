import test from 'node:test';
import assert from 'node:assert/strict';
import { core } from './helpers.mjs';

const H = 64;

test('dropIndex follows the centre of the lifted row and clamps', () => {
  // row grabbed 20 px below its top; pointer at content y 330
  assert.equal(core.dropIndex(330, 20, H, 10), Math.floor((330 - 20 + 32) / 64)); // 5
  assert.equal(core.dropIndex(-500, 20, H, 10), 0);
  assert.equal(core.dropIndex(99999, 20, H, 10), 9);
  assert.equal(core.dropIndex(100, 0, H, 1), 0);
  assert.equal(core.dropIndex(100, 0, H, 0), 0);
  // exactly half a row down: still the same slot until past the middle
  assert.equal(core.dropIndex(31, 0, H, 10), 0);
  assert.equal(core.dropIndex(32, 0, H, 10), 1);
});

test('displayIndex shifts the rows between from and to', () => {
  // drag row 2 down to slot 5: rows 3,4,5 move up by one
  const down = [0, 1, 2, 3, 4, 5, 6].map((j) => core.displayIndex(j, 2, 5));
  assert.deepEqual(down, [0, 1, 2, 2, 3, 4, 6]);
  // drag row 5 up to slot 2: rows 2,3,4 move down by one
  const up = [0, 1, 2, 3, 4, 5, 6].map((j) => core.displayIndex(j, 5, 2));
  assert.deepEqual(up, [0, 1, 3, 4, 5, 5, 6]);
  assert.equal(core.displayIndex(3, 3, 3), 3);
});

test('displayIndex agrees with a real splice for every other row', () => {
  const n = 9;
  for (let from = 0; from < n; from++) for (let to = 0; to < n; to++) {
    const arr = [...Array(n).keys()];
    const [x] = arr.splice(from, 1); arr.splice(to, 0, x);
    for (let j = 0; j < n; j++) if (j !== from) assert.equal(arr.indexOf(j), core.displayIndex(j, from, to), `from ${from} to ${to} j ${j}`);
  }
});

test('anchors: neighbours in the list without the dragged row', () => {
  const A = ['a', 'b', 'c', 'd', 'e'];
  const keyAt = (i) => A[i];
  assert.deepEqual(core.anchors(keyAt, 1, 3, 5), { after: 'd', before: 'e', missing: [] });   // b -> a c d [b] e
  assert.deepEqual(core.anchors(keyAt, 3, 1, 5), { after: 'a', before: 'b', missing: [] });   // d -> a [d] b c e
  assert.deepEqual(core.anchors(keyAt, 3, 0, 5), { after: null, before: 'a', missing: [] });
  assert.deepEqual(core.anchors(keyAt, 1, 4, 5), { after: 'e', before: null, missing: [] });
  assert.deepEqual(core.anchors(keyAt, 0, 1, 2), { after: 'b', before: null, missing: [] });
});

test('anchors agree with a real splice for every from/to', () => {
  const n = 8;
  const A = [...Array(n).keys()].map((i) => 'k' + i);
  for (let from = 0; from < n; from++) for (let to = 0; to < n; to++) {
    if (from === to) continue;
    const arr = A.slice(); const [x] = arr.splice(from, 1); arr.splice(to, 0, x);
    const a = core.anchors((i) => A[i], from, to, n);
    assert.equal(a.after, to > 0 ? arr[to - 1] : null, `from ${from} to ${to}`);
    assert.equal(a.before, to < n - 1 ? arr[to + 1] : null, `from ${from} to ${to}`);
  }
});

test('anchors reports unloaded neighbours instead of guessing', () => {
  const r = core.anchors((i) => (i === 60 ? undefined : 'k' + i), 0, 60, 200);
  assert.deepEqual(r.missing, [60]);   // after = B[59] = A[60] (the dragged row is above it)
});

test('autoScrollSpeed is zero in the middle, signed and growing at the edges', () => {
  assert.equal(core.autoScrollSpeed(300, 100, 700), 0);
  assert.equal(core.autoScrollSpeed(100, 100, 700), -18);
  assert.equal(core.autoScrollSpeed(100 + 28, 100, 700), -9);
  assert.equal(core.autoScrollSpeed(700, 100, 700), 18);
  assert.equal(core.autoScrollSpeed(700 - 28, 100, 700), 9);
  assert.equal(core.autoScrollSpeed(50, 100, 700), -18);   // finger above the list
  assert.equal(core.autoScrollSpeed(900, 100, 700), 18);
});

test('menuTarget builds the same slots as dragging', () => {
  assert.equal(core.menuTarget('up', 3, 10), 2);
  assert.equal(core.menuTarget('up', 0, 10), null);
  assert.equal(core.menuTarget('down', 9, 10), null);
  assert.equal(core.menuTarget('top', 4, 10), 0);
  assert.equal(core.menuTarget('bottom', 4, 10), 9);
  assert.equal(core.menuTarget('position', 4, 10, 5), null);
  assert.equal(core.menuTarget('position', 4, 10, 99), 9);
  assert.equal(core.menuTarget('position', 4, 10, 1), 0);
});
