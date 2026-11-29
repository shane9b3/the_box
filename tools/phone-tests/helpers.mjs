import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const here = path.dirname(fileURLToPath(import.meta.url));
export const assetsDir = path.resolve(here, '../../data/src/main/assets/phone');
export const core = createRequire(import.meta.url)(path.join(assetsDir, 'editor-core.js'));

/** A view of [n] rows k0..k(n-1), all pages loaded. */
export function viewOf(n, ps = 60) {
  const v = core.newView(ps);
  v.count = n;
  const rows = [];
  for (let i = 0; i < n; i++) rows.push({ k: 'k' + i, n: 'Row ' + i, pn: 'Row ' + i, h: false });
  core.ingest(v, 0, rows);
  return v;
}

export function keys(v) {
  const out = [];
  for (let i = 0; i < v.count; i++) { const r = core.rowAt(v, i); out.push(r ? r.k : r); }
  return out;
}
