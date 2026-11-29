import test from 'node:test';
import assert from 'node:assert/strict';
import { core } from './helpers.mjs';

test('virtualRange covers the viewport plus overscan and clamps', () => {
  assert.deepEqual(core.virtualRange(0, 640, 64, 100), [0, 17]);          // rows 0..9 visible + 8 overscan
  assert.deepEqual(core.virtualRange(6400, 640, 64, 100), [92, 99]);      // clamped at the end
  assert.deepEqual(core.virtualRange(3200, 640, 64, 100), [42, 67]);
  assert.deepEqual(core.virtualRange(-50, 640, 64, 100), [0, 17]);        // rubber-band overscroll
  assert.deepEqual(core.virtualRange(0, 640, 64, 0), [0, -1]);
  assert.deepEqual(core.virtualRange(0, 640, 64, 3), [0, 2]);
});

test('virtualRange never needs more nodes than the pool', () => {
  const vh = 700;
  const pool = core.poolSize(vh, 64);
  for (let st = 0; st < 64 * 400; st += 37) {
    const [a, b] = core.virtualRange(st, vh, 64, 50000);
    assert.ok(b - a + 1 <= pool, `st=${st} needs ${b - a + 1} > ${pool}`);
  }
});

test('50,000 rows: 3.2 M px spacer, range stays small', () => {
  const [a, b] = core.virtualRange(1_600_000, 700, 64, 50000);
  assert.equal(a, 24992);
  assert.ok(b - a < 40);
});

test('evictPages drops the farthest pages and never a protected one', () => {
  const loaded = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13];
  const out = core.evictPages(loaded, [12, 13], 12, 12);
  assert.deepEqual(out.sort((x, y) => x - y), [0, 1]);
  assert.deepEqual(core.evictPages([1, 2, 3], [], 2, 12), []);
  const all = core.evictPages([0, 1, 2], [0, 1, 2], 0, 1);
  assert.deepEqual(all, []);   // everything protected: nothing evicted
});
