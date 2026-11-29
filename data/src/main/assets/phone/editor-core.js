/* The Box phone editor: pure logic, no DOM (docs/design/m6-phone-editor.md section 7). Tested by tools/phone-tests. */
(function (root, factory) {
  var api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.TBCore = api;
})(typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  var ROW_H = 64;
  var PAGE = 60;          // rows per page, groups and channels alike (the server caps pages at 60 / 100)
  var MAX_PAGES = 12;
  var KEYS_MAX = 500;
  var BLOCK_MAX = 100;
  var WRITE_QUEUE_MAX = 4;
  var EDGE = 56;
  var MAX_SCROLL = 18;
  var NAME_MAX = 80;

  // ---- virtual list ---------------------------------------------------------------------------------------------

  /** Inclusive [first, last] of the rows to draw; [0, -1] when empty. */
  function virtualRange(scrollTop, viewportH, rowH, count, overscan) {
    if (overscan === undefined || overscan === null) overscan = 8;
    if (count <= 0) return [0, -1];
    var top = Math.max(0, scrollTop);
    var first = Math.floor(top / rowH) - overscan;
    var last = Math.ceil((top + viewportH) / rowH) - 1 + overscan;
    return [Math.max(0, first), Math.min(count - 1, last)];
  }

  function poolSize(viewportH, rowH) { return Math.ceil(viewportH / rowH) + 18; }

  function pageOf(i, ps) { return Math.floor(i / (ps || PAGE)); }

  /** Farthest-first eviction: page ids to drop so at most [max] stay; pages in [protect] are never dropped. */
  function evictPages(loaded, protect, centerPage, max) {
    if (max === undefined) max = MAX_PAGES;
    if (loaded.length <= max) return [];
    var keep = {};
    (protect || []).forEach(function (p) { keep[p] = true; });
    var cands = loaded.filter(function (p) { return !keep[p]; });
    cands.sort(function (a, b) { return Math.abs(b - centerPage) - Math.abs(a - centerPage); });
    return cands.slice(0, Math.max(0, loaded.length - max));
  }

  // ---- drag -----------------------------------------------------------------------------------------------------

  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }

  /** Slot (index) the lifted row would take: its centre is what counts. */
  function dropIndex(contentY, grabOffset, rowH, count) {
    return clamp(Math.floor((contentY - grabOffset + rowH / 2) / rowH), 0, Math.max(0, count - 1));
  }

  /** Where row [j] is drawn while row [from] is dragged to slot [to]. */
  function displayIndex(j, from, to) {
    return j - (from < j && j <= to ? 1 : 0) + (to <= j && j < from ? 1 : 0);
  }

  /** Pixels per frame: negative near the top edge, positive near the bottom, 0 elsewhere. */
  function autoScrollSpeed(clientY, listTop, listBottom, edge, max) {
    if (edge === undefined) edge = EDGE;
    if (max === undefined) max = MAX_SCROLL;
    var dTop = clientY - listTop;
    var dBottom = listBottom - clientY;
    if (dTop < edge && dTop <= dBottom) return -max * (1 - clamp(dTop, 0, edge) / edge);
    if (dBottom < edge) return max * (1 - clamp(dBottom, 0, edge) / edge);
    return 0;
  }

  /**
   * Indexes (into the current list A) of the two neighbours the row will have after moving [from] to slot [to], over
   * B = A without the row: after = B[to - 1], before = B[to]. null = none (start / end of the list).
   */
  function anchorIdx(from, to, count) {
    var after = to - 1 >= 0 ? (to - 1 < from ? to - 1 : to) : null;
    var before = to <= count - 2 ? (to < from ? to : to + 1) : null;
    return { after: after, before: before };
  }

  /** The anchors' keys; [missing] lists indexes whose row is not loaded (keyAt returned undefined). */
  function anchors(keyAt, from, to, count) {
    var ix = anchorIdx(from, to, count);
    var missing = [];
    function key(i) {
      if (i === null) return null;
      var k = keyAt(i);
      if (k === undefined) { missing.push(i); return null; }
      return k;
    }
    var after = key(ix.after);
    var before = key(ix.before);
    return { after: after, before: before, missing: missing };
  }

  /** Slot for the row menu (up / down / top / bottom / position); null when nothing would change. */
  function menuTarget(action, from, count, position) {
    var to;
    if (action === 'up') to = from - 1;
    else if (action === 'down') to = from + 1;
    else if (action === 'top') to = 0;
    else if (action === 'bottom') to = count - 1;
    else if (action === 'position') to = Math.round(position) - 1;
    else return null;
    to = clamp(to, 0, count - 1);
    return to === from ? null : to;
  }

  // ---- view = server snapshot pages + local optimistic ops -------------------------------------------------------
  // view = { ps, count, hidden, pages:{p:[rows]}, have:{p:n}, ops:[{t:'mv',from,to}|{t:'rm',i}|{t:'ins',i,row}] }
  // A logical index i is what the user sees; ops map it back to the snapshot's physical index.

  function newView(ps) { return { ps: ps || PAGE, count: 0, pcount: undefined, hidden: 0, pages: {}, have: {}, ops: [] }; }

  /** Rows the snapshot itself holds (pcount, set when a list is opened); count also includes local inserts / removals. */
  function expectedInPage(view, p) {
    var n = view.pcount === undefined ? view.count : view.pcount;
    return Math.max(0, Math.min(view.ps, n - p * view.ps));
  }

  /** Rows [rows] start at physical index [from] of the snapshot. */
  function ingest(view, from, rows) {
    for (var k = 0; k < rows.length; k++) {
      var idx = from + k;
      var p = Math.floor(idx / view.ps);
      var pg = view.pages[p];
      if (!pg) { pg = view.pages[p] = new Array(view.ps); view.have[p] = 0; }
      var s = idx % view.ps;
      if (pg[s] === undefined) view.have[p]++;
      pg[s] = rows[k];
    }
  }

  function pageLoaded(view, p) { return !!view.pages[p] && view.have[p] >= expectedInPage(view, p); }

  function loadedPages(view) { return Object.keys(view.pages).map(Number); }

  function dropPage(view, p) { delete view.pages[p]; delete view.have[p]; }

  function cloneView(view) {
    var c = { ps: view.ps, count: view.count, pcount: view.pcount, hidden: view.hidden, pages: {}, have: {}, ops: [] };
    Object.keys(view.pages).forEach(function (p) {
      var src = view.pages[p];
      var dst = new Array(view.ps);
      for (var s = 0; s < view.ps; s++) if (src[s] !== undefined) dst[s] = src[s] && Object.assign({}, src[s]);
      c.pages[p] = dst;
      c.have[p] = view.have[p];
    });
    c.ops = view.ops.map(function (o) { return o.t === 'ins' ? { t: 'ins', i: o.i, row: Object.assign({}, o.row) } : Object.assign({}, o); });
    return c;
  }

  /** Logical -> physical: a number, or {row} for a locally inserted row. */
  function physicalOf(ops, i) {
    for (var k = ops.length - 1; k >= 0; k--) {
      var o = ops[k];
      if (o.t === 'mv') {
        if (i === o.to) i = o.from;
        else if (o.from < o.to && i >= o.from && i < o.to) i = i + 1;
        else if (o.to < o.from && i > o.to && i <= o.from) i = i - 1;
      } else if (o.t === 'rm') {
        if (i >= o.i) i = i + 1;
      } else if (o.t === 'ins') {
        if (i === o.i) return { row: o.row, op: k };
        if (i > o.i) i = i - 1;
      }
    }
    return i;
  }

  /** Physical (or just-inserted, from op [fromOp]) index -> logical; null when removed. */
  function logicalOf(ops, p, fromOp) {
    for (var k = fromOp || 0; k < ops.length; k++) {
      var o = ops[k];
      if (o.t === 'mv') {
        if (p === o.from) p = o.to;
        else if (o.from < o.to && p > o.from && p <= o.to) p = p - 1;
        else if (o.to < o.from && p >= o.to && p < o.from) p = p + 1;
      } else if (o.t === 'rm') {
        if (p === o.i) return null;
        if (p > o.i) p = p - 1;
      } else if (o.t === 'ins') {
        if (p >= o.i) p = p + 1;
      }
    }
    return p;
  }

  /** The row at logical index [i]: object, null (left the library), or undefined (page not loaded). */
  function rowAt(view, i) {
    var ph = physicalOf(view.ops, i);
    if (typeof ph === 'object') return ph.row;
    var pg = view.pages[Math.floor(ph / view.ps)];
    return pg ? pg[ph % view.ps] : undefined;
  }

  /** Snapshot pages the logical range [first, last] needs. */
  function neededPages(view, first, last) {
    var need = {};
    for (var i = first; i <= last; i++) {
      var ph = physicalOf(view.ops, i);
      if (typeof ph === 'number') need[Math.floor(ph / view.ps)] = true;
    }
    return Object.keys(need).map(Number).sort(function (a, b) { return a - b; });
  }

  /** Every loaded or inserted row as {row, logical}; removed rows are skipped. */
  function eachRow(view, fn) {
    Object.keys(view.pages).forEach(function (pk) {
      var p = Number(pk);
      var pg = view.pages[p];
      for (var s = 0; s < view.ps; s++) {
        var r = pg[s];
        if (r === undefined || r === null) continue;
        var l = logicalOf(view.ops, p * view.ps + s, 0);
        if (l !== null) fn(r, l);
      }
    });
    view.ops.forEach(function (o, k) {
      if (o.t !== 'ins') return;
      var l = logicalOf(view.ops, o.i, k + 1);
      if (l !== null) fn(o.row, l);
    });
  }

  function findKey(view, key) {
    var found = -1;
    eachRow(view, function (r, l) { if (r.k === key) found = l; });
    return found;
  }

  function toSet(keys) {
    if (keys && typeof keys.has === 'function') return keys;
    var s = new Set();
    (keys || []).forEach(function (k) { s.add(k); });
    return s;
  }

  /** Calls fn(row) for every loaded row whose key is in [keys]; returns how many. */
  function patchRows(view, keys, fn) {
    var set = toSet(keys);
    var n = 0;
    eachRow(view, function (r) { if (set.has(r.k)) { fn(r); n++; } });
    return n;
  }

  /** Removes the loaded rows with these keys (rm ops, highest first); returns how many. */
  function removeKeys(view, keys) {
    var set = toSet(keys);
    var at = [];
    eachRow(view, function (r, l) { if (set.has(r.k)) at.push(l); });
    at.sort(function (a, b) { return b - a; });
    at.forEach(function (l) { view.ops.push({ t: 'rm', i: l }); });
    view.count = Math.max(0, view.count - at.length);
    return at.length;
  }

  function moveRow(view, from, to) {
    if (from === to) return;
    view.ops.push({ t: 'mv', from: from, to: to });
  }

  function insertRow(view, i, row) {
    view.ops.push({ t: 'ins', i: i, row: row });
    view.count += 1;
  }

  /**
   * Show/hide patch. target = {keys:[…]} or {all:true, except:[…]} (every loaded row). Rule-hidden rows are skipped
   * (the TV owns them). [drop]: rows leave the list when they take the new state (the filter excludes them).
   */
  function applyHide(view, target, hidden, drop) {
    var except = toSet(target.except || []);
    var keys = target.all ? null : toSet(target.keys || []);
    var flipped = [];
    eachRow(view, function (r) {
      if (r.rh) return;
      if (keys ? !keys.has(r.k) : except.has(r.k)) return;
      if (!!r.h !== !!hidden) { r.h = !!hidden; flipped.push(r.k); }
    });
    view.hidden = Math.max(0, (view.hidden || 0) + (hidden ? flipped.length : -flipped.length));
    if (drop) removeKeys(view, flipped);
    return flipped.length;
  }

  function applyRename(view, key, name) {
    return patchRows(view, [key], function (r) {
      var v = (name || '').trim();
      r.ren = !!v;
      r.n = v || r.pn || r.n;
    });
  }

  /** Channels moved to group [destName]: they leave a group view, change their group label elsewhere. */
  function applyMove(view, target, destName, leave) {
    var except = toSet(target.except || []);
    var keys = target.all ? null : toSet(target.keys || []);
    var hit = [];
    eachRow(view, function (r) {
      if (keys ? !keys.has(r.k) : except.has(r.k)) return;
      r.g = destName;
      hit.push(r.k);
    });
    if (leave) removeKeys(view, hit);
    return hit.length;
  }

  /** Optimistic place: the row with [key] (at logical [from]) takes slot [to]. */
  function applyPlace(view, key, from, to) {
    if (rowAt(view, from) && rowAt(view, from).k === key) { moveRow(view, from, to); return true; }
    var at = findKey(view, key);
    if (at < 0 || at === to) return false;
    moveRow(view, at, to);
    return true;
  }

  // ---- ids, outcome, texts -----------------------------------------------------------------------------------------

  var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';

  /** A 16-character request id (base64url alphabet) from [random](n) -> bytes. */
  function newRid(random) {
    var b = random(12);
    var out = '';
    for (var i = 0; i < 12; i += 3) {
      var n = (b[i] << 16) | (b[i + 1] << 8) | b[i + 2];
      out += B64[(n >> 18) & 63] + B64[(n >> 12) & 63] + B64[(n >> 6) & 63] + B64[n & 63];
    }
    return out;
  }

  /**
   * Three outcomes of a write (review B4): landed / rejected (did not land: roll back) / unknown (keep) / ended.
   */
  function classify(status, body) {
    var code = body && body.error ? body.error : null;
    if (status === 200 && !(body && body.ok === false)) return { kind: 'landed', code: null };
    if (status === 410 || status === 401) return { kind: 'ended', code: code || 'ended' };
    if (status === 403) return { kind: 'rejected', code: 'forbidden' };
    if (status === 503 && code === 'not_ready') return { kind: 'rejected', code: 'not_ready' };
    // 404 (`no_playlist`) and 405 are answered before the write is queued: it did not land.
    if (status === 400 || status === 404 || status === 405 || status === 409 || status === 413 || status === 429) {
      return { kind: 'rejected', code: code || (status === 429 ? 'too_fast' : 'bad_request') };
    }
    return { kind: 'unknown', code: code || 'slow' };   // 503 slow, 5xx, network error, timeout: it may still land
  }

  /** The server did not count these in its processed-write counter. */
  function notProcessed(status, code) {
    return status === 400 || status === 404 || status === 405 || status === 413 || status === 429 ||
      code === 'playlist_changed' || code === 'not_ready';
  }

  var TEXT = {
    network: 'The TV did not answer. Check that this phone is on the same Wi-Fi as the TV, then try again.',
    forbidden: 'The TV now sees this phone at a different network address. On the TV, choose Stop phone editing, then open Edit on your phone and scan the new code.',
    ended: 'Editing has ended on the TV. To continue, open Settings › Channels and groups › Edit on your phone on the TV and scan the new code.',
    ended_stopped: 'Editing was stopped on the TV. Open Edit on your phone there to start again.',
    gone: 'That item changed on the TV or left the playlist. The list has been reloaded; try again.',
    snapshot_gone: 'That list was refreshed on the TV. The list has been reloaded; try again.',
    refused_pin: 'Locked channels and groups can only be changed on the TV, after entering the PIN.',
    refused: 'This change can only be made on the TV.',
    refused_locked_members: 'Some channels in this group are locked. Delete it on the TV after entering the PIN, or move those channels out first.',
    busy: 'The TV was busy saving. Try again.',
    storage: 'The TV could not save this change. Try again; if it keeps failing, restart the app on the TV.',
    too_fast: 'Too many changes at once. Wait a moment, then try again.',
    queue_full: 'Too many changes at once. Wait a moment, then try again.',
    slow: 'The TV is taking a while to save. The list updates when it is done.',
    bad_name: 'Enter a group name (1 to 80 characters).',
    bad_request: 'The TV did not understand that request. Reload this page, then try again.',
    playlist_changed: 'The TV switched to another playlist. The list has been reloaded; try again.',
    not_ready: 'The TV is not ready for editing yet. Wait a few seconds, then try again.',
    no_playlist: 'This TV has no playlist yet. Add one on the TV first, then scan the code again.',
    rule_hidden: 'This name matches the hide rule “{pattern}”, so the group is hidden on the TV.',
    rule_row_generic: 'Hidden by a hide rule. Change it on the TV: Settings \u203A Channels and groups \u203A Hide rules.',
    rule_skipped: '{n} hidden by a hide rule stay as they are. Change the rule on the TV: Settings \u203A Channels and groups \u203A Hide rules.',
    rule_row: 'Hidden by the hide rule “{pattern}”. Change it on the TV: Settings › Channels and groups › Hide rules.',
    locked_note: '{n} locked channels are not shown on your phone. Change them on the TV after entering the PIN.',
    empty_group: 'No channels in this group yet. Use Move to group… in another group or in All channels.',
    no_match: 'No channels match “{q}”. Check the spelling or search a shorter part of the name.',
    too_many: 'Select up to 500, or use Select all in a group.',
    dup_group: 'A group named “{name}” already exists.',
    groups_cap: 'Only the first 5,000 groups are listed. Rename or hide the others on the TV.',
    delete_group: 'Delete “{name}”? Its {n} channels go back to their original groups.',
    load_fail: 'The TV could not load this list. Check that this phone is on the same Wi-Fi as the TV, then try again.',
    group_gone: 'That group was deleted, locked or left the playlist on the TV, so it cannot be opened. Pick another group.',
    place_moved: 'The list changed before “{name}” could be moved, so it stayed where it was. Move it again.',
    place_wait: 'The TV did not send the rows around the new position in time, so “{name}” stayed where it was. Check the Wi-Fi, then move it again.',
    place_busy: 'The previous move is still being saved. Try again in a moment.'
  };

  /** All error codes the wire can carry (PhoneEditorWire.kt) plus the client-side ones: each must have a text. */
  var WIRE_CODES = ['bad_request', 'bad_name', 'gone', 'refused', 'refused_locked_members', 'storage', 'busy',
    'playlist_changed', 'snapshot_gone', 'too_fast', 'queue_full', 'slow', 'ended', 'not_ready', 'no_playlist',
    'forbidden', 'network'];

  function fill(t, vars) {
    return t.replace(/\{(\w+)\}/g, function (m, k) { return vars && vars[k] !== undefined ? String(vars[k]) : m; });
  }

  /** Reason and next step for an error code. ctx = {pinSet, why, pattern}. */
  function errorText(code, ctx) {
    ctx = ctx || {};
    if (code === 'refused') return ctx.pinSet ? TEXT.refused_pin : TEXT.refused;
    if (code === 'ended') return ctx.why === 'stopped_on_tv' ? TEXT.ended_stopped : TEXT.ended;
    if (code === 'rule_hidden') return fill(TEXT.rule_hidden, ctx);
    var t = TEXT[code];
    return t ? fill(t, ctx) : TEXT.bad_request;
  }

  function text(key, vars) { return fill(TEXT[key] || '', vars); }

  // ---- write lane (optimistic updates, B4) ------------------------------------------------------------------------
  // env: { rid(), pl(), snapshot(), restore(snap), send(body) -> Promise<{status, body}> (rejects on network/timeout),
  //        later(fn, ms), onEvent(ev), stamp()?, stale(entry)? }
  // stamp() names the list the optimistic patch went into (generation + snapshot, review K4): a rollback restores the
  // copy only into that same list; for any other list it calls stale(entry) (reopen) instead.
  // sent() counts the writes the server has processed or may still process (the stale-open check, B4). A write whose
  // outcome stays unknown after the resend no longer counts (review K5): it may never have reached the TV (a 503 from
  // the ready wait, a dropped socket), and if it lands after all the version bump reopens the list anyway.

  function createLane(env) {
    var q = [];
    var inflight = null;
    var sent = 0;
    var unsure = 0;
    var ended = false;

    function emit(ev) { env.onEvent(ev); }

    function stampNow() { return env.stamp ? env.stamp() : null; }

    function rollback(entry) {
      var idx = q.indexOf(entry);
      if (idx < 0) return;
      q.splice(idx, 1);
      if (entry.stamp !== stampNow()) {          // another list is open now: never restore rows into it (K4)
        if (env.stale) env.stale(entry);
        return;
      }
      env.restore(entry.pre);
      for (var k = idx; k < q.length; k++) {   // later pending edits are re-applied on the restored state
        if (q[k].stamp !== entry.stamp) continue;
        q[k].pre = env.snapshot();
        if (q[k].apply) q[k].apply();
      }
    }

    function finish(entry, ev) {
      inflight = null;
      emit(ev);
      pump();
    }

    function done(entry, res) {
      var c = classify(res.status, res.body);
      if (c.kind === 'landed') {
        q.splice(q.indexOf(entry), 1);
        finish(entry, { type: 'landed', entry: entry, resp: res.body || {} });
      } else if (c.kind === 'ended') {
        ended = true;
        q = [];
        finish(entry, { type: 'ended', code: c.code, why: res.body && res.body.why });
      } else if (c.kind === 'rejected') {
        if (notProcessed(res.status, c.code)) sent = Math.max(0, sent - 1);
        rollback(entry);
        finish(entry, { type: 'rejected', entry: entry, code: c.code, status: res.status });
      } else {
        unknown(entry, c.code);
      }
    }

    function unknown(entry, code) {
      entry.tries++;
      if (entry.tries < 2) {
        entry.state = 'resend';
        emit({ type: 'unknown', entry: entry, code: code, resending: true });
        env.later(function () { entry.state = 'queued'; inflight = null; pump(); }, 1500);
        return;
      }
      q.splice(q.indexOf(entry), 1);   // kept optimistic: the reopen will tell
      sent = Math.max(0, sent - 1);    // K5: it may never have reached the TV; it must not hold every reopen back
      unsure++;
      finish(entry, { type: 'unknown', entry: entry, code: code, resending: false });
    }

    function pump() {
      if (ended || inflight) return;
      var entry = null;
      for (var k = 0; k < q.length; k++) { if (q[k].state === 'queued') { entry = q[k]; break; } if (q[k].state === 'resend') return; }
      if (!entry) { if (!q.length) emit({ type: 'idle' }); return; }
      inflight = entry;
      entry.state = 'sent';
      var p;
      try { p = env.send(entry.body); } catch (e) { p = Promise.reject(e); }
      p.then(function (res) { done(entry, res); }, function () { unknown(entry, 'network'); });
    }

    return {
      /** spec = {op, fields, apply}; applies the optimistic patch now. null when the queue is full. */
      submit: function (spec) {
        if (ended || q.length >= WRITE_QUEUE_MAX) return null;
        var rid = env.rid();
        var body = Object.assign({ pl: env.pl(), rid: rid, op: spec.op }, spec.fields || {});
        var entry = { rid: rid, body: body, apply: spec.apply, pre: env.snapshot(), state: 'queued', tries: 0, spec: spec, stamp: stampNow() };
        if (spec.apply) spec.apply();
        q.push(entry);
        sent++;
        pump();
        return entry;
      },
      pending: function () { return q.length; },
      sent: function () { return sent; },
      unsure: function () { return unsure; },
      reset: function () { q = []; inflight = null; sent = 0; unsure = 0; ended = false; }
    };
  }

  // ---- reopen policy (S5, B4) -------------------------------------------------------------------------------------

  /**
   * May a version-triggered reopen run now? s = {now, lastReopenMs, recent:[ms], writesPending, dragging, placing,
   * lastScrollMs}. Returns {ok, wait} (wait in ms before asking again).
   */
  function reopenGate(s) {
    if (s.writesPending > 0 || s.dragging || s.placing) return { ok: false, wait: 300 };
    var sinceScroll = s.now - s.lastScrollMs;
    if (sinceScroll < 400) return { ok: false, wait: 400 - sinceScroll };
    var since = s.now - s.lastReopenMs;
    if (since < 2000) return { ok: false, wait: 2000 - since };
    var b = openBudgetWait(s.recent, s.now);
    if (b > 0) return { ok: false, wait: b };
    return { ok: true, wait: 0 };
  }

  var OPENS_PER_MIN = 20;   // the page's own budget for opens it sends by itself; the TV allows 60 (S5)

  /**
   * Milliseconds until an automatic open (a reopen, a stale-drop or error retry) fits the budget of
   * [OPENS_PER_MIN] opens in any 60 s; [recent] holds the send times of every open, the user's own included.
   */
  function openBudgetWait(recent, now) {
    var r = (recent || []).filter(function (t) { return now - t < 60000; }).sort(function (a, b) { return a - b; });
    if (r.length < OPENS_PER_MIN) return 0;
    return Math.max(1, r[r.length - OPENS_PER_MIN] + 60000 - now);
  }

  /**
   * A reopen answer older than our own writes is dropped (wd = server's processed writes when the snapshot was built).
   * wdBase = wd of the first answer this page saw; after two drops the answer is accepted anyway (a write the server
   * never processed must not block the list forever).
   */
  function staleOpen(wd, wdBase, sent, drops) {
    if (typeof wd !== 'number' || wdBase === null) return false;
    return drops < 2 && (wd - wdBase) < sent;
  }

  /**
   * The wd base after an accepted open: the first answer sets it; an answer accepted only because two were dropped
   * ([forced]) re-bases it, so a write the server never counted (a resend that never reached it) stops every later
   * reopen from being dropped twice first.
   */
  function openBase(wd, wdBase, sent, forced) {
    if (typeof wd !== 'number') return wdBase;
    // wd above base + sent: a write the page gave up on landed after all (K5); re-base so the slack does not pile up.
    if (wdBase === null || forced || wd - wdBase > sent) return wd - sent;
    return wdBase;
  }

  // ---- list opens that fail ------------------------------------------------------------------------------------
  /**
   * What the page does with a failed list open: 'ignore' (dropped unsent), 'ended', 'forbidden', 'leave_group' (409
   * `gone` on a group open: the group was deleted, purged or newly locked out; review K7), 'blocked' (no playlist),
   * or 'retry' (later, within the open budget).
   */
  function openFailure(kind, status, code) {
    if (status === -1) return 'ignore';
    if (status === 401 || status === 410) return 'ended';
    if (status === 403) return 'forbidden';
    if (kind === 'group' && status === 409 && code === 'gone') return 'leave_group';
    if (code === 'no_playlist') return 'blocked';
    return 'retry';
  }

  // ---- placing (drag and menu; review K1) -------------------------------------------------------------------------

  function isTmp(k) { return typeof k === 'string' && k.indexOf('tmp:') === 0; }

  /**
   * The list a place was asked on: cap = {gen, snap, count} as captured at drag start or when the menu opened;
   * cur = the same now, plus ended. null = still that list; else why not ('ended' / 'moved').
   */
  function placeCheck(cap, cur) {
    if (cur.ended) return 'ended';
    if (cap.gen !== cur.gen || cap.snap !== cur.snap || cap.count !== cur.count) return 'moved';
    return null;
  }

  /**
   * What placing the row [key] at slot [to] needs now. The row is looked up by key, never by a remembered index.
   * {status:'ok', from, fields:{keys, after?, before?}} | {status:'missing', from, pages} (anchor pages to load) |
   * {status:'noop'} | {status:'gone'} (the row or an anchor left the list) | {status:'tmp'} (a group not saved yet).
   */
  function placePlan(view, key, to) {
    var from = findKey(view, key);
    if (from < 0) return { status: 'gone' };
    if (to < 0 || to > view.count - 1) return { status: 'gone' };
    if (from === to) return { status: 'noop', from: from };
    var ix = anchorIdx(from, to, view.count);
    var keysOut = {};
    var missing = [];
    var gone = false;
    ['after', 'before'].forEach(function (side) {
      var i = ix[side];
      if (i === null) return;
      var r = rowAt(view, i);
      if (r === undefined) missing.push(i);
      else if (r === null) gone = true;
      else keysOut[side] = r.k;
    });
    if (gone) return { status: 'gone' };
    if (missing.length) {
      var pages = [];
      missing.forEach(function (i) {
        var ph = physicalOf(view.ops, i);
        if (typeof ph !== 'number') return;
        var p = Math.floor(ph / view.ps);
        if (pages.indexOf(p) < 0) pages.push(p);
      });
      return { status: 'missing', from: from, pages: pages };
    }
    if (isTmp(key) || isTmp(keysOut.after) || isTmp(keysOut.before)) return { status: 'tmp' };
    var fields = { keys: [key] };
    if (keysOut.after !== undefined) fields.after = keysOut.after;
    if (keysOut.before !== undefined) fields.before = keysOut.before;
    return { status: 'ok', from: from, fields: fields };
  }

  /** The snapshot page that holds the row at logical [i]; -1 for a locally inserted row. */
  function physicalPage(view, i) {
    var ph = physicalOf(view.ops, i);
    return typeof ph === 'number' ? Math.floor(ph / view.ps) : -1;
  }

  /** The snapshot page near logical [i] (an inserted row maps to its neighbours' page; review nit, was NaN). */
  function centerPage(view, i) {
    if (view.count <= 0) return 0;
    i = clamp(i, 0, view.count - 1);
    for (var d = 0; d < 4; d++) {
      var a = i - d >= 0 ? physicalPage(view, i - d) : -1;
      if (a >= 0) return a;
      var b = i + d < view.count ? physicalPage(view, i + d) : -1;
      if (b >= 0) return b;
    }
    return Math.floor(i / view.ps);
  }

  // ---- read queue (review K9) -------------------------------------------------------------------------------------

  /**
   * Picks the next GET of [queue] (mutated) and drops the ones no longer wanted. A task is {gen?, prio, page?}.
   * ctx = {gen, need: {page: true} | null (no pruning), pinned: {page: true}, center}. Dropped: another generation, or
   * a page that is neither needed by the visible range nor pinned (drag / pending place). Priority is computed now:
   * non-page tasks keep theirs (the list open is 0), pinned pages 0.5, other pages 1 + distance from the centre page.
   * Ties keep queue order. Returns {task | null, dropped: [tasks]}.
   */
  function nextRead(queue, ctx) {
    var dropped = [];
    var pinned = ctx.pinned || {};
    for (var k = queue.length - 1; k >= 0; k--) {
      var t = queue[k];
      var stale = t.gen !== undefined && t.gen !== ctx.gen;
      var unwanted = t.page !== undefined && ctx.need && !ctx.need[t.page] && !pinned[t.page];
      if (stale || unwanted) { dropped.unshift(t); queue.splice(k, 1); }
    }
    var best = -1;
    var bestP = Infinity;
    for (var j = 0; j < queue.length; j++) {
      var q = queue[j];
      var p = q.page === undefined ? q.prio : (pinned[q.page] ? 0.5 : 1 + Math.abs(q.page - (ctx.center || 0)));
      if (p < bestP) { bestP = p; best = j; }
    }
    var task = best < 0 ? null : queue.splice(best, 1)[0];
    return { task: task, dropped: dropped };
  }

  // ---- fetch (review K6) ------------------------------------------------------------------------------------------

  /**
   * fetch() + body read that never rejects and never waits past [timeoutMs]: {status, body} with status 0 for a network
   * error, a timeout or a body that failed to arrive. deps = {fetch, setTimeout, clearTimeout, AbortController?}.
   */
  function fetchJsonWith(deps, url, init, timeoutMs) {
    init = init || {};
    return new Promise(function (resolve) {
      var done = false;
      var ctl = deps.AbortController ? new deps.AbortController() : null;
      if (ctl) init.signal = ctl.signal;
      function finish(res) {
        if (done) return;
        done = true;
        deps.clearTimeout(timer);
        resolve(res);
      }
      function fail() { finish({ status: 0, body: {} }); }
      var timer = deps.setTimeout(function () {
        if (ctl) { try { ctl.abort(); } catch (e) { /* already done */ } }
        fail();                                 // also where AbortController is missing: never wait forever
      }, timeoutMs || 15000);
      var p;
      try { p = deps.fetch(url, init); } catch (e) { fail(); return; }
      Promise.resolve(p).then(function (r) {
        return Promise.resolve(r.text()).then(function (t) {
          var b = {};
          try { b = t ? JSON.parse(t) : {}; } catch (e) { b = {}; }
          if (!b || typeof b !== 'object') b = {};
          finish({ status: r.status, body: b });
        });
      }).then(null, fail);
    });
  }

  // ---- selection (7.5) --------------------------------------------------------------------------------------------
  // sel = {on, mode:'keys'|'all', keys:Set, except:Set}

  function newSel() { return { on: false, mode: 'keys', keys: new Set(), except: new Set() }; }

  /** Toggle [key]; returns {sel, over} (over = the 501st tick was refused). */
  function selToggle(sel, key, max) {
    if (max === undefined) max = KEYS_MAX;
    var set = sel.mode === 'all' ? sel.except : sel.keys;
    if (set.has(key)) { set.delete(key); return { sel: sel, over: false }; }
    if (set.size >= max) return { sel: sel, over: true };
    set.add(key);
    return { sel: sel, over: false };
  }

  function selChecked(sel, key) {
    return sel.mode === 'all' ? !sel.except.has(key) : sel.keys.has(key);
  }

  function selCount(sel, total) {
    return sel.mode === 'all' ? Math.max(0, total - sel.except.size) : sel.keys.size;
  }

  function selectAllInGroup(sel) { sel.mode = 'all'; sel.keys = new Set(); sel.except = new Set(); }

  /** Target fields of a channel write (the T of the endpoint table). ctx = {g, f}. */
  function selTarget(sel, ctx) {
    if (sel.mode === 'all') return { allInGroup: { g: ctx.g, f: ctx.f || 'all', except: Array.from(sel.except) } };
    return { keys: Array.from(sel.keys) };
  }

  /** Same target as the patch helpers take. */
  function selPatchTarget(sel) {
    return sel.mode === 'all' ? { all: true, except: Array.from(sel.except) } : { keys: Array.from(sel.keys) };
  }

  // ---- small formatters ------------------------------------------------------------------------------------------

  function plural(n, one, many) { return n + ' ' + (n === 1 ? one : many); }

  function groupSub(g) {
    var s = plural(g.ch || 0, 'channel', 'channels');
    if (g.hch) s += ' · ' + g.hch + ' hidden';
    return s;
  }

  /** Does [name] collide (case-insensitive) with one of [names] other than [exceptKey]? */
  function dupName(rows, name, exceptKey) {
    var n = (name || '').trim().toLowerCase();
    if (!n) return false;
    return rows.some(function (r) { return r && r.k !== exceptKey && String(r.n).trim().toLowerCase() === n; });
  }

  return {
    ROW_H: ROW_H, PAGE: PAGE, MAX_PAGES: MAX_PAGES, KEYS_MAX: KEYS_MAX, BLOCK_MAX: BLOCK_MAX, NAME_MAX: NAME_MAX,
    WRITE_QUEUE_MAX: WRITE_QUEUE_MAX, WIRE_CODES: WIRE_CODES,
    virtualRange: virtualRange, poolSize: poolSize, pageOf: pageOf, evictPages: evictPages,
    dropIndex: dropIndex, displayIndex: displayIndex, autoScrollSpeed: autoScrollSpeed,
    anchorIdx: anchorIdx, anchors: anchors, menuTarget: menuTarget,
    newView: newView, ingest: ingest, pageLoaded: pageLoaded, loadedPages: loadedPages, dropPage: dropPage,
    cloneView: cloneView, physicalOf: physicalOf, logicalOf: logicalOf, rowAt: rowAt, neededPages: neededPages,
    findKey: findKey, patchRows: patchRows, removeKeys: removeKeys, moveRow: moveRow, insertRow: insertRow,
    applyHide: applyHide, applyRename: applyRename, applyMove: applyMove, applyPlace: applyPlace, eachRow: eachRow,
    newRid: newRid, classify: classify, notProcessed: notProcessed, errorText: errorText, text: text,
    createLane: createLane, reopenGate: reopenGate, staleOpen: staleOpen, openBase: openBase,
    openBudgetWait: openBudgetWait, OPENS_PER_MIN: OPENS_PER_MIN, openFailure: openFailure,
    placeCheck: placeCheck, placePlan: placePlan, physicalPage: physicalPage, centerPage: centerPage,
    nextRead: nextRead, fetchJsonWith: fetchJsonWith,
    newSel: newSel, selToggle: selToggle, selChecked: selChecked, selCount: selCount, selectAllInGroup: selectAllInGroup,
    selTarget: selTarget, selPatchTarget: selPatchTarget,
    plural: plural, groupSub: groupSub, dupName: dupName
  };
});
