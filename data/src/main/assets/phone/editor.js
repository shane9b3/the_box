/* The Box phone channel editor: DOM, request queue, state, drag, sheets (docs/design/m6-phone-editor.md section 7).
 * CSP: no innerHTML, no style attributes; positions only through CSSOM (el.style.x = ...). Logic lives in editor-core.js. */
(function () {
  'use strict';
  var C = window.TBCore;
  var $ = function (id) { return document.getElementById(id); };
  var ROW_H = C.ROW_H;
  var PS = C.PAGE;

  var list = $('list');
  var spacer = $('spacer');

  // ---- state ------------------------------------------------------------------------------------------------------
  var S = {
    pl: null, playlists: [], pinSet: false, version: 0, seenVersion: null,
    tab: 'groups', groupKey: null, groupName: '', groupCustom: false, query: '', filter: 'all', showHidden: false,
    view: C.newView(PS), snap: null, gen: 0, opening: true, loading: {}, lockedOut: 0, listLocked: false,
    sel: C.newSel(), drag: null, wdBase: null, drops: 0, dirty: false, changing: false,
    lastReopenMs: 0, recent: [], lastScrollMs: 0, ended: false, netFails: 0, groupPushed: false, kind: 'groups',
    placing: null   // a place waiting for its anchors' pages (review K1)
  };
  var byIndex = {};     // logical row index -> pooled node
  var free = [];        // pooled nodes not bound to a row
  var timers = { poll: null, reopen: null, toast: null, search: null, retry: null };
  var rafPending = false;
  var sheetState = null;
  var pendingOpener = null;

  // ---- text -------------------------------------------------------------------------------------------------------
  var T = {
    groupHidden: 'Hidden “{n}”. Turn on Show hidden groups to see it again.',
    emptyGroups: 'No groups to show. Turn on Show hidden groups, or tap New group to make your own.',
    emptyAll: 'No channels in this playlist yet. Refresh or add a playlist on the TV first.',
    emptyFilter: 'No {f} channels in this group. Change the filter above to see the others.',
    moving: 'Saving the new group…',
    loading: 'Loading…'
  };

  // ---- small helpers ----------------------------------------------------------------------------------------------
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined && text !== null) e.textContent = text;
    return e;
  }
  function enc(s) { return encodeURIComponent(s); }
  function randomBytes(n) {
    var b = new Uint8Array(n);
    if (window.crypto && window.crypto.getRandomValues) window.crypto.getRandomValues(b);
    else for (var i = 0; i < n; i++) b[i] = Math.floor(Math.random() * 256);
    return b;
  }
  function curKind() {
    if (S.query) return 'find';
    if (S.tab === 'all') return 'all';
    return S.groupKey ? 'group' : 'groups';
  }
  function isGroups() { return S.kind === 'groups'; }
  function hasGrip() { return S.kind === 'groups' || S.kind === 'group'; }
  function rowAt(i) { return C.rowAt(S.view, i); }
  function reduceMotion() { return window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches; }

  // ---- network: one request queue (review B2: poll + 2 reads + 1 write = 4 sockets) -------------------------------
  /** Never rejects and never waits past timeoutMs (review K6): a failed body read is a network error, status 0. */
  var fetchDeps = {
    fetch: function (u, i) { return window.fetch(u, i); },
    setTimeout: function (f, ms) { return window.setTimeout(f, ms); },
    clearTimeout: function (t) { window.clearTimeout(t); },
    AbortController: window.AbortController
  };
  function fetchJson(url, init, timeoutMs) {
    init = init || {};
    init.credentials = 'same-origin';
    init.cache = 'no-store';
    return C.fetchJsonWith(fetchDeps, url, init, timeoutMs);
  }

  var rq = { active: 0, queue: [] };
  /**
   * GET through the queue (max 2 at once). opts.gen: dropped unsent when the list generation moved on. opts.page: a
   * page load, dropped unsent when the visible range no longer needs it and prioritised when it is dequeued (K9).
   */
  function get(url, opts) {
    opts = opts || {};
    return new Promise(function (resolve) {
      rq.queue.push({ url: url, prio: opts.prio || 0, gen: opts.gen, page: opts.page, resolve: resolve });
      pumpReads();
    });
  }
  /** What the read queue keeps and prefers right now: the visible range's pages and the pinned ones. */
  function readCtx() {
    var ctx = { gen: S.gen, need: null, pinned: {}, center: 0 };
    pinnedPages().forEach(function (p) { ctx.pinned[p] = true; });
    if (S.opening || !S.snap) return ctx;
    var r = visibleRange();
    ctx.need = {};
    if (r[1] >= r[0]) C.neededPages(S.view, r[0], r[1]).forEach(function (p) { ctx.need[p] = true; });
    ctx.center = C.centerPage(S.view, Math.floor((list.scrollTop + list.clientHeight / 2) / ROW_H));
    return ctx;
  }
  function pumpReads() {
    while (rq.active < 2 && rq.queue.length) {
      var pick = C.nextRead(rq.queue, readCtx());
      pick.dropped.forEach(function (t) { t.resolve({ status: -1, body: {} }); });
      if (!pick.task) break;
      rq.active++;
      run(pick.task);
    }
  }
  function run(t) {
    var released = false;
    function release(res) {
      if (released) return;
      released = true;
      rq.active--;
      try { t.resolve(res); } finally { pumpReads(); }
    }
    fetchJson(t.url, {}, 12000).then(function (res) {
      if (res.status !== 0) return res;
      return new Promise(function (r) { setTimeout(r, 300); }).then(function () {   // one retry on a network error
        return fetchJson(t.url, {}, 12000);
      });
    }).then(release, function () { release({ status: 0, body: {} }); });
  }

  function meta(body) {
    if (typeof body.pinSet === 'boolean' && body.pinSet !== S.pinSet) { S.pinSet = body.pinSet; renderNote(); }
    if (typeof body.version === 'number' && body.version > S.version) S.version = body.version;
  }

  // ---- toast, banner, ended ---------------------------------------------------------------------------------------
  function toast(text, kind) {
    var t = $('toast');
    t.textContent = text;
    t.className = 'toast' + (kind === 'err' ? ' err' : '');
    t.hidden = false;
    clearTimeout(timers.toast);
    timers.toast = setTimeout(function () { t.hidden = true; }, kind === 'err' ? 10000 : 5000);
  }
  $('toast').addEventListener('click', function () { $('toast').hidden = true; });

  function banner(text) {
    var b = $('banner');
    b.textContent = text || '';
    b.hidden = !text;
  }

  function setDot(state) {
    var d = $('dot');
    d.className = 'dot' + (state === 'ok' ? '' : state === 'warn' ? ' warn' : ' bad');
    d.setAttribute('aria-label', state === 'ok' ? 'Connected to your TV' : state === 'warn' ? 'Not reaching your TV' : 'Editing has ended');
  }

  function endSession(code, why) {
    if (S.ended) return;
    S.ended = true;
    clearTimeout(timers.poll); clearTimeout(timers.reopen); clearTimeout(timers.retry);
    endDrag(true);
    dropPlacing();
    closeSheet();
    lane.reset();
    setDot('bad');
    var e = $('ended');
    e.style.top = document.querySelector('.hdr').offsetHeight + 'px';
    $('ended-t').textContent = C.errorText(code === 'forbidden' ? 'forbidden' : 'ended', { why: why });
    $('ended-b').hidden = true;
    e.hidden = false;
  }

  function showBlocking(text, retry) {
    var e = $('ended');
    e.style.top = document.querySelector('.hdr').offsetHeight + 'px';
    $('ended-t').textContent = text;
    $('ended-b').hidden = !retry;
    $('ended-b').onclick = function () { e.hidden = true; retry(); };
    e.hidden = false;
  }

  /** A failed read: reason and next step, and what to do about it. retry() runs again later when it makes sense. */
  function readError(res, retry) {
    var b = res.body || {};
    if (res.status === -1) return;
    if (res.status === 401 || res.status === 410) { endSession('ended', b.why); return; }
    if (res.status === 403) { endSession('forbidden'); return; }
    if (res.status === 0) {
      S.netFails++;
      if (S.netFails >= 3) { banner(C.errorText('network')); setDot('warn'); }
    } else if (res.status === 429) {
      // too_fast on an open: silent, retried below
    } else if (res.status === 503 && b.error !== 'not_ready') {
      banner(C.text('load_fail'));
    } else if (b.error === 'no_playlist') {
      showBlocking(C.errorText('no_playlist'));
      return;
    } else {
      banner(C.errorText(b.error || 'bad_request', { pinSet: S.pinSet }));
    }
    if (retry) retryLater(retry, 3000);
  }

  /** An automatic retry (an open's error retry, a stale-open reissue): never sooner than [ms], always within the open budget. */
  function retryLater(fn, ms) {
    clearTimeout(timers.retry);
    timers.retry = setTimeout(fn, Math.max(ms, C.openBudgetWait(S.recent, Date.now())));
  }

  // ---- write lane (optimistic updates; outcomes per review B4) ----------------------------------------------------
  var lane = C.createLane({
    rid: function () { return C.newRid(randomBytes); },
    pl: function () { return S.pl; },
    snapshot: function () { return C.cloneView(S.view); },
    restore: function (snap) { S.view = snap; scheduleRender(); },
    send: function (body) {
      return fetchJson('/api/ed/write', {
        method: 'POST', headers: { 'X-TheBox': '1', 'Content-Type': 'application/json' }, body: JSON.stringify(body)
      }, 14000).then(function (res) {
        if (res.status === 0) throw new Error('network');
        meta(res.body);
        return res;
      });
    },
    later: function (fn, ms) { setTimeout(fn, ms); },
    onEvent: onLaneEvent,
    // K4: a rollback restores its copy only into the list it was taken from; any other list is reopened instead.
    stamp: function () { return S.gen + '|' + S.snap; },
    stale: function () { S.dirty = true; }
  });

  function onLaneEvent(ev) {
    if (ev.type === 'landed') {
      S.dirty = true;
      S.netFails = 0;
      var r = ev.resp || {};
      var spec = ev.entry.spec;
      if (spec.tmpKey && r.key) C.patchRows(S.view, [spec.tmpKey], function (row) { row.k = r.key; });
      if (typeof r.ruleHidden === 'string' && r.ruleHidden) toast(C.errorText('rule_hidden', { pattern: r.ruleHidden }), 'err');
      else if (r.skippedByRule > 0) toast(C.text('rule_skipped', { n: C.plural(r.skippedByRule, 'channel is', 'channels are') }));
      if (spec.onLanded) spec.onLanded(r);
      scheduleRender();
    } else if (ev.type === 'rejected') {
      if (ev.code === 'forbidden') { endSession('forbidden'); return; }
      toast(C.errorText(ev.code, { pinSet: S.pinSet }), 'err');
      if (ev.code === 'gone' || ev.code === 'snapshot_gone' || ev.code === 'playlist_changed') S.dirty = true;
      if (ev.code === 'playlist_changed') loadPlaylists(true);
      scheduleRender();
    } else if (ev.type === 'unknown') {
      toast(C.errorText('slow', { pinSet: S.pinSet }));
      S.dirty = true;
    } else if (ev.type === 'ended') {
      endSession('ended', ev.why);
    }
    renderChrome();
    if (ev.type === 'idle' || ev.type === 'landed' || ev.type === 'unknown') maybeReopen();
  }

  /** Queue a write. spec = {op, fields, apply, tmpKey?, onLanded?}. */
  function write(spec) {
    if (S.ended) return null;
    var e = lane.submit(spec);
    if (!e) { toast(C.errorText('queue_full'), 'err'); return null; }
    scheduleRender();
    return e;
  }

  // ---- open / pages / reopen --------------------------------------------------------------------------------------
  function listUrl(kind, keep) {
    var k = keep ? '&keep=' + enc(keep) : '';
    if (kind === 'groups') return '/api/ed/groups/open?hidden=' + (S.showHidden ? 1 : 0) + k;
    var u = '/api/ed/channels/open?list=' + kind + '&f=' + S.filter;
    if (kind === 'group') u += '&g=' + enc(S.groupKey);
    if (kind === 'find') u += '&q=' + enc(S.query);
    return u + k;
  }

  /** Drops every pooled row node: a new list must not leave the old one's nodes drawn under or after it. */
  function resetNodes() {
    Object.keys(byIndex).forEach(function (k) { if (byIndex[k].parentNode) byIndex[k].parentNode.removeChild(byIndex[k]); });
    free.forEach(function (n) { if (n.parentNode) n.parentNode.removeChild(n); });
    byIndex = {}; free = [];
  }

  function skeletonView() {
    var v = C.newView(PS);
    v.count = Math.ceil(Math.max(list.clientHeight, 400) / ROW_H) + 1;
    v.pcount = 0;
    return v;
  }

  /** Opens the current list. soft = a reopen after a version change or write: keeps the scroll position. */
  function openList(soft, keepKey, keepOffset) {
    if (S.ended || S.pl === null) return;
    // A new list ends a drag and a waiting place: their indexes belong to the old list (K1, review nit). A soft
    // reopen never starts during either (reopenGate), and if one answers anyway the captured snapshot no longer matches.
    if (!soft && S.drag) { var dn = S.drag.name; endDrag(true); toast(C.text('place_moved', { name: dn }), 'err'); }
    if (!soft && S.placing) abortPlace(S.placing, 'moved');
    var gen = ++S.gen;
    var kind = curKind();
    clearTimeout(timers.retry);
    S.loading = {};
    noteOpen();
    if (!soft) {
      S.kind = kind;
      S.opening = true;
      S.snap = null;
      S.view = skeletonView();
      resetNodes();
      list.scrollTop = 0;
      renderChrome();
      scheduleRender();
    }
    var url = listUrl(kind, soft ? keepKey : null);
    // A retry goes through the open budget; a soft one through the whole reopen gate (no drag, place or write
    // under way, 2 s apart), so automatic opens stay far below the TV's 60 a minute (S5, K5).
    function again() {
      if (soft) { S.dirty = true; maybeReopen(); } else openList(false);
    }
    get(url, { prio: 0, gen: gen }).then(function (res) {
      if (gen !== S.gen) return;
      var b = res.body || {};
      if (res.status !== 200) {
        if (C.openFailure(kind, res.status, b.error) === 'leave_group') {
          // K7: the group was deleted, purged or newly locked out on the TV. Leave it once; never loop on it.
          meta(b);
          toast(C.errorText('group_gone'), 'err');
          backToGroups();
          return;
        }
        readError(res, function () { again(); });
        return;
      }
      meta(b);
      if (S.wdBase !== null && C.staleOpen(b.wd, S.wdBase, lane.sent(), S.drops)) {
        S.drops++;
        S.dirty = true;
        if (soft) maybeReopen(); else retryLater(again, 700);
        return;
      }
      S.wdBase = C.openBase(b.wd, S.wdBase, lane.sent(), S.drops >= 2);
      S.drops = 0;
      banner('');
      S.netFails = 0;
      setDot('ok');
      var v = C.newView(PS);
      v.count = b.count || 0;
      v.pcount = v.count;
      v.hidden = kind === 'groups' ? (b.hiddenCount || 0) : (b.hidden || 0);
      C.ingest(v, b.from || 0, b.rows || []);
      S.view = v;
      S.kind = kind;
      S.snap = b.snap;
      S.loading = {};          // page loads of the old snapshot are ignored when they answer
      S.opening = false;
      S.dirty = false;
      S.lockedOut = b.lockedOut || 0;
      S.listLocked = !!b.listLocked;
      S.seenVersion = typeof b.version === 'number' ? b.version : S.version;
      resetNodes();
      var top = 0;
      if (soft) {
        top = typeof b.keepIndex === 'number' && b.keepIndex >= 0 ? b.keepIndex * ROW_H + (keepOffset || 0) : list.scrollTop;
      } else if (typeof b.keepIndex === 'number' && b.keepIndex >= 0) {
        top = b.keepIndex * ROW_H;
      }
      list.scrollTop = Math.max(0, Math.min(top, Math.max(0, v.count * ROW_H - list.clientHeight)));
      renderChrome();
      scheduleRender();
    });
  }

  /** Every open sent counts against the page's open budget (S5, K5): reopens and retries wait for it. */
  function noteOpen() {
    var now = Date.now();
    S.recent = S.recent.filter(function (t) { return now - t < 60000; });
    S.recent.push(now);
  }

  function reopen() {
    var i = Math.floor(list.scrollTop / ROW_H);
    var row = S.snap ? rowAt(i) : null;
    var keep = row && row.k && String(row.k).indexOf('tmp:') !== 0 ? row.k : null;
    S.lastReopenMs = Date.now();
    openList(true, keep, list.scrollTop - i * ROW_H);
  }

  function maybeReopen() {
    if (S.ended || S.opening || !S.snap || S.changing) return;
    if (!S.dirty && S.version === S.seenVersion) return;
    var g = C.reopenGate({
      now: Date.now(), lastReopenMs: S.lastReopenMs, recent: S.recent, writesPending: lane.pending(),
      dragging: !!S.drag, placing: !!S.placing, lastScrollMs: S.lastScrollMs
    });
    clearTimeout(timers.reopen);
    if (g.ok) reopen();
    else timers.reopen = setTimeout(maybeReopen, Math.max(100, g.wait));
  }

  function loadPage(p) {
    if (S.loading[p]) return;
    var loading = S.loading;
    loading[p] = true;
    var gen = S.gen;
    var snap = S.snap;
    var base = S.kind === 'groups' ? '/api/ed/groups/rows' : '/api/ed/channels/rows';
    get(base + '?snap=' + enc(snap) + '&from=' + (p * PS) + '&n=' + PS, { gen: gen, page: p }).then(function (res) {
      delete loading[p];
      // Rows of another generation or snapshot never go into this view (a soft reopen answered in between).
      if (gen !== S.gen || snap !== S.snap) return;
      var b = res.body || {};
      if (res.status === 200) {
        meta(b);
        C.ingest(S.view, b.from, b.rows || []);
        if (b.stale) S.dirty = true;
        (b.rows || []).forEach(function (r) { if (r === null) S.dirty = true; });
        evict();
        scheduleRender();
        maybeReopen();
      } else if (res.status === 409 && b.error === 'snapshot_gone') {
        S.dirty = true;
        maybeReopen();
      } else if (res.status !== -1) {
        readError(res, null);
        setTimeout(scheduleRender, 3000);   // its own timer: an open's pending retry (timers.retry) is never cancelled
      }
    });
  }

  function visibleRange() {
    return C.virtualRange(list.scrollTop, list.clientHeight, ROW_H, S.view.count, 8);
  }

  function ensurePages() {
    if (S.opening || !S.snap) return;
    var r = visibleRange();
    if (r[1] < r[0]) return;
    C.neededPages(S.view, r[0], r[1]).forEach(function (p) {
      if (!C.pageLoaded(S.view, p)) loadPage(p);
    });
  }

  /** Pages that must stay loaded and keep their place in the read queue: the dragged row's, a waiting place's (K1). */
  function pinnedPages() {
    var out = [];
    if (S.drag && S.drag.page >= 0) out.push(S.drag.page);
    if (S.placing) {
      var i = C.findKey(S.view, S.placing.key);
      var own = i >= 0 ? C.physicalPage(S.view, i) : -1;
      if (own >= 0) out.push(own);
      (S.placing.pages || []).forEach(function (p) { out.push(p); });
    }
    return out;
  }

  function evict() {
    var r = visibleRange();
    var protect = r[1] >= r[0] ? C.neededPages(S.view, r[0], r[1]) : [];
    var center = protect.length ? protect[Math.floor(protect.length / 2)] : 0;
    Object.keys(S.loading).forEach(function (p) { protect.push(Number(p)); });
    pinnedPages().forEach(function (p) { protect.push(p); });
    C.evictPages(C.loadedPages(S.view), protect, center, C.MAX_PAGES).forEach(function (p) { C.dropPage(S.view, p); });
  }

  // ---- render -----------------------------------------------------------------------------------------------------
  function scheduleRender() {
    if (rafPending) return;
    rafPending = true;
    window.requestAnimationFrame(render);
  }

  function makeNode() {
    var li = el('div', 'li');
    li.setAttribute('role', 'listitem');
    var grip = el('button', 'grip');
    grip.type = 'button';
    var chk = el('button', 'chk');
    chk.type = 'button';
    chk.setAttribute('role', 'checkbox');
    var rb = el('div', 'rb');
    var rn = el('span', 'rn');
    rn.appendChild(el('span', 't'));
    rn.appendChild(el('span', 'chips'));
    rb.appendChild(rn);
    rb.appendChild(el('span', 'rs'));
    var sw = el('button', 'sw');
    sw.type = 'button';
    sw.setAttribute('role', 'switch');
    sw.appendChild(el('span', 'swt'));
    var more = el('button', 'more', '⋯');
    more.type = 'button';
    more.setAttribute('aria-haspopup', 'dialog');
    var sk = el('div', 'sk skbars');
    sk.appendChild(el('div', 'skbar'));
    sk.appendChild(el('div', 'skbar'));
    [grip, chk, rb, sw, more, sk].forEach(function (c) { li.appendChild(c); });
    li._p = { grip: grip, chk: chk, rb: rb, t: rn.firstChild, chips: rn.lastChild, rs: rb.lastChild, sw: sw, swt: sw.firstChild, more: more };
    return li;
  }

  function chip(text, cls) { return el('span', 'chip' + (cls ? ' ' + cls : ''), text); }

  function fillNode(node, i) {
    var row = rowAt(i);
    var count = S.view.count;
    var sel = S.sel.on;
    var checked = false;
    var sig;
    if (row && sel) checked = C.selChecked(S.sel, row.k);
    if (row) sig = [S.kind, i, count, row.k, row.n, row.h ? 1 : 0, row.rh ? 1 : 0, row.ren ? 1 : 0, row.g, row.mv, row.ch, row.hch, row.cu ? 1 : 0, row.ad ? 1 : 0, sel ? 1 : 0, checked ? 1 : 0].join('\u0001');
    else sig = row === null ? 'gone' + i : 'skel' + i;
    if (node._sig === sig) return;
    node._sig = sig;
    var p = node._p;
    node.setAttribute('aria-posinset', String(i + 1));
    node.setAttribute('aria-setsize', String(count));
    if (row === undefined) {
      node.className = 'li skel';
      node.setAttribute('aria-busy', 'true');
      return;
    }
    node.removeAttribute('aria-busy');
    if (row === null) {
      node.className = 'li';
      p.t.textContent = 'No longer in this list';
      p.chips.textContent = '';
      p.rs.textContent = 'It was removed on the TV. The list reloads in a moment.';
      p.sw.hidden = true; p.more.hidden = true; p.grip.hidden = true;
      p.rb.removeAttribute('role'); p.rb.removeAttribute('tabindex');
      return;
    }
    p.sw.hidden = false; p.more.hidden = false; p.grip.hidden = false;
    node.className = 'li' + (row.h ? ' off' : '') + (checked ? ' sel' : '');
    p.t.textContent = row.n;
    p.chips.textContent = '';
    if (isGroups()) {
      if (row.cu) p.chips.appendChild(chip('Custom', 'acc'));
      if (row.ad) p.chips.appendChild(chip('18+', 'warn'));
      if (row.h) p.chips.appendChild(chip('Hidden'));
      p.rs.textContent = C.groupSub(row);
    } else {
      if (row.h) p.chips.appendChild(chip('Hidden'));
      if (S.kind === 'group') p.rs.textContent = row.mv ? 'from ' + row.mv : row.mv === '' ? 'Moved' : (row.ren && row.pn ? 'Provider name: ' + row.pn : '');
      else p.rs.textContent = (row.g || '') + (row.ren && row.pn ? ' · was ' + row.pn : '');
    }
    p.grip.setAttribute('aria-label', 'Move ' + row.n);
    p.more.setAttribute('aria-label', 'More actions for ' + row.n);
    p.sw.setAttribute('aria-label', 'Show ' + row.n);
    p.sw.setAttribute('aria-checked', row.h ? 'false' : 'true');
    p.sw.setAttribute('aria-disabled', row.rh ? 'true' : 'false');
    p.swt.className = 'swt' + (row.h ? '' : ' on');
    p.chk.setAttribute('aria-checked', checked ? 'true' : 'false');
    p.chk.setAttribute('aria-label', 'Select ' + row.n);
    if (sel) {
      p.rb.setAttribute('role', 'button'); p.rb.setAttribute('tabindex', '0');
      p.rb.setAttribute('aria-label', (checked ? 'Unselect ' : 'Select ') + row.n);
    } else if (isGroups()) {
      p.rb.setAttribute('role', 'button'); p.rb.setAttribute('tabindex', '0');
      p.rb.setAttribute('aria-label', 'Open ' + row.n);
    } else {
      p.rb.removeAttribute('role'); p.rb.removeAttribute('tabindex'); p.rb.removeAttribute('aria-label');
    }
  }

  function place(node, y) { node.style.transform = 'translateY(' + y + 'px)'; }

  function render() {
    rafPending = false;
    var count = S.view.count;
    var d = S.drag;
    spacer.style.height = (count * ROW_H) + 'px';
    var rng = C.virtualRange(list.scrollTop, list.clientHeight, ROW_H, count, 8);
    var first = rng[0];
    var last = rng[1];
    Object.keys(byIndex).forEach(function (k) {
      var i = Number(k);
      if (i < first || i > last || i >= count || (d && i === d.from)) {
        var n = byIndex[k];
        n.style.display = 'none';
        free.push(n);
        delete byIndex[k];
      }
    });
    for (var i = first; i <= last; i++) {
      if (d && i === d.from) continue;
      var node = byIndex[i];
      if (!node) {
        node = free.pop();
        if (!node) { node = makeNode(); spacer.appendChild(node); }
        node.style.display = '';
        node._sig = null;
        byIndex[i] = node;
      }
      fillNode(node, i);
      place(node, (d ? C.displayIndex(i, d.from, d.to) : i) * ROW_H);
    }
    if (d) place(d.node, d.y);
    list.classList.toggle('selmode', S.sel.on);
    list.classList.toggle('nogrip', !hasGrip());
    renderEmpty();
    ensurePages();   // also while dragging: the dragged row's page is pinned, so loading cannot evict it
  }

  function renderEmpty() {
    var e = $('empty');
    var text = '';
    if (!S.opening && S.snap && S.view.count === 0) {
      if (S.listLocked) text = C.errorText('refused', { pinSet: true });
      else if (S.kind === 'groups') text = T.emptyGroups;
      else if (S.kind === 'find') text = C.text('no_match', { q: S.query });
      else if (S.kind === 'all') text = T.emptyAll;
      else text = S.filter === 'all' ? C.text('empty_group') : T.emptyFilter.replace('{f}', S.filter);
    }
    e.textContent = text;
    e.hidden = !text;
  }

  function renderNote() {
    var n = $('note');
    var text = S.pinSet && S.lockedOut > 0 && S.kind !== 'groups' ? C.text('locked_note', { n: S.lockedOut }) : '';
    n.textContent = text;
    n.hidden = !text;
  }

  function renderChrome() {
    var k = S.kind;
    $('t-groups').setAttribute('aria-selected', S.tab === 'groups' ? 'true' : 'false');
    $('t-all').setAttribute('aria-selected', S.tab === 'all' ? 'true' : 'false');
    $('b-back').hidden = k !== 'group';
    $('b-title').hidden = k !== 'group';
    $('b-title').textContent = S.groupName;
    $('b-hidl').hidden = k !== 'groups';
    $('b-new').hidden = k !== 'groups';
    $('b-flt').hidden = k === 'groups';
    $('b-sel').hidden = k === 'groups' || S.sel.on;
    $('b-grow').hidden = k === 'group';
    $('b-flt').value = S.filter;
    $('b-hid').checked = S.showHidden;
    $('b-hidt').textContent = 'Show hidden groups' + (S.view.hidden > 0 && k === 'groups' ? ' (' + S.view.hidden + ')' : '');
    $('b-hid').parentNode.querySelector('.swt').className = 'swt' + (S.showHidden ? ' on' : '');
    list.setAttribute('aria-label', k === 'groups' ? 'Groups' : k === 'group' ? S.groupName : k === 'find' ? 'Search results' : 'All channels');
    renderNote();
    renderSelbar();
  }

  function renderSelbar() {
    var on = S.sel.on && S.kind !== 'groups';
    $('selbar').hidden = !on;
    if (!on) return;
    var n = C.selCount(S.sel, S.view.count);
    $('sel-n').textContent = n + ' selected';
    ['s-hide', 's-show', 's-move'].forEach(function (id) { $(id).disabled = n === 0; });
    $('s-all').hidden = S.kind !== 'group';
  }

  list.addEventListener('scroll', function () {
    S.lastScrollMs = Date.now();
    if (S.drag) updateDrag(); else scheduleRender();   // a wheel or second finger scroll during a drag moves the slot
  }, { passive: true });
  window.addEventListener('resize', scheduleRender);

  // ---- row events (delegated) -------------------------------------------------------------------------------------
  function nodeOf(target) { return target.closest ? target.closest('.li') : null; }
  function indexOfNode(node) {
    var found = -1;
    Object.keys(byIndex).forEach(function (k) { if (byIndex[k] === node) found = Number(k); });
    return found;
  }

  list.addEventListener('click', function (e) {
    var node = nodeOf(e.target);
    if (!node) return;
    var i = indexOfNode(node);
    if (i < 0) return;
    var row = rowAt(i);
    if (!row) return;
    if (String(row.k).indexOf('tmp:') === 0) { toast('The new group is still being saved. Try again in a moment.'); return; }
    var t = e.target;
    if (t.closest('.sw')) toggleHide(i, row);
    else if (t.closest('.more')) openRowMenu(i, row, t.closest('.more'));
    else if (t.closest('.chk')) toggleSel(row);
    else if (t.closest('.rb')) {
      if (S.sel.on) toggleSel(row);
      else if (isGroups()) openGroup(row);
    }
  });

  list.addEventListener('keydown', function (e) {
    if ((e.key === 'Enter' || e.key === ' ') && e.target.classList && e.target.classList.contains('rb') && e.target.getAttribute('role') === 'button') {
      e.preventDefault();
      e.target.click();
    }
  });

  list.addEventListener('contextmenu', function (e) { if (e.target.closest && e.target.closest('.grip')) e.preventDefault(); });

  function toggleSel(row) {
    var r = C.selToggle(S.sel, row.k);
    if (r.over) toast(C.text('too_many'), 'err');
    renderSelbar();
    scheduleRender();
  }

  function toggleHide(i, row) {
    if (row.rh) { toast(row.rp ? C.text('rule_row', { pattern: row.rp }) : C.text('rule_row_generic')); return; }
    var hidden = !row.h;
    var key = row.k;
    var name = row.n;
    if (isGroups()) {
      var drop = hidden && !S.showHidden;
      write({
        op: 'hideGroups', fields: { keys: [key], hidden: hidden },
        apply: function () { C.applyHide(S.view, { keys: [key] }, hidden, drop); }
      });
      if (drop) toast(T.groupHidden.replace('{n}', name));
    } else {
      var drop2 = (hidden && S.filter === 'shown') || (!hidden && S.filter === 'hidden');
      write({
        op: 'hideChannels', fields: { keys: [key], hidden: hidden },
        apply: function () { C.applyHide(S.view, { keys: [key] }, hidden, drop2); }
      });
    }
  }

  function openGroup(row) {
    if (S.groupPushed === false) { try { history.pushState({ g: 1 }, ''); S.groupPushed = true; } catch (e) { /* no history */ } }
    S.groupKey = row.k; S.groupName = row.n; S.groupCustom = !!row.cu;
    S.filter = 'all';
    exitSelect();
    openList(false);
  }

  function leaveGroup() {
    if (!S.groupKey) return;
    S.groupKey = null; S.groupName = '';
    S.filter = 'all';
    exitSelect();
    openList(false);
  }

  window.addEventListener('popstate', function () {
    S.groupPushed = false;
    if (S.groupKey && !S.query) { closeSheet(true); pendingOpener = null; leaveGroup(); }
  });
  /** Back to the Groups list the way Android back does it (one history entry per opened group). */
  function backToGroups() {
    if (S.groupPushed) history.back(); else leaveGroup();
  }
  $('b-back').addEventListener('click', backToGroups);

  // ---- toolbar, tabs, search ----------------------------------------------------------------------------------------
  function exitSelect() { S.sel = C.newSel(); renderSelbar(); }

  function setTab(tab) {
    if (S.tab === tab && !S.query && !S.groupKey) return;
    S.tab = tab;
    S.groupKey = null; S.groupName = '';
    S.query = ''; $('q').value = '';
    S.filter = 'all';
    exitSelect();
    openList(false);
  }
  $('t-groups').addEventListener('click', function () { setTab('groups'); });
  $('t-all').addEventListener('click', function () { setTab('all'); });
  ['t-groups', 't-all'].forEach(function (id) {
    $(id).addEventListener('keydown', function (e) {
      if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') { var o = id === 't-groups' ? 't-all' : 't-groups'; $(o).focus(); $(o).click(); }
    });
  });

  $('q').addEventListener('input', function () {
    clearTimeout(timers.search);
    timers.search = setTimeout(function () {
      var q = $('q').value.trim();
      if (q === S.query) return;
      S.query = q;
      S.filter = 'all';
      exitSelect();
      openList(false);
    }, 250);
  });
  $('q').addEventListener('keydown', function (e) { if (e.key === 'Enter') $('q').blur(); });

  $('b-flt').addEventListener('change', function () {
    S.filter = $('b-flt').value;
    exitSelect();
    openList(false);
  });
  $('b-hid').addEventListener('change', function () {
    S.showHidden = $('b-hid').checked;
    openList(false);
  });
  $('b-sel').addEventListener('click', function () { S.sel = C.newSel(); S.sel.on = true; $('b-sel').hidden = true; renderSelbar(); scheduleRender(); });
  $('s-done').addEventListener('click', function () { exitSelect(); renderChrome(); scheduleRender(); });
  $('s-all').addEventListener('click', function () { C.selectAllInGroup(S.sel); renderSelbar(); scheduleRender(); });
  $('s-hide').addEventListener('click', function () { bulkHide(true); });
  $('s-show').addEventListener('click', function () { bulkHide(false); });
  $('s-move').addEventListener('click', function () {
    if (nothingSelected()) return;
    var target = snapshotTarget();
    openMoveSheet(function (destKey, destName) { moveTarget(target, destKey, destName); exitSelect(); renderChrome(); });
  });
  $('b-new').addEventListener('click', function () { promptNewGroup(null); });

  function snapshotTarget() {
    return { fields: C.selTarget(S.sel, { g: S.groupKey, f: S.filter }), patch: C.selPatchTarget(S.sel) };
  }

  /** Integration 2026-11-29: an empty explicit selection is never sent (the TV answers 400 to `keys: []`). */
  function nothingSelected() {
    if (C.selCount(S.sel, S.view.count) > 0) return false;
    toast('Tick at least one channel first.');
    return true;
  }

  function bulkHide(hidden) {
    if (nothingSelected()) return;
    var t = snapshotTarget();
    var drop = (hidden && S.filter === 'shown') || (!hidden && S.filter === 'hidden');
    var fields = Object.assign({}, t.fields, { hidden: hidden });
    var e = write({ op: 'hideChannels', fields: fields, apply: function () { C.applyHide(S.view, t.patch, hidden, drop); } });
    if (e) { exitSelect(); renderChrome(); }
  }

  /** Moves [target] ({fields, patch}) into group [destKey]. */
  function moveTarget(target, destKey, destName) {
    var leave = S.kind === 'group' && destKey !== S.groupKey;
    if (S.kind === 'group' && destKey === S.groupKey) { toast('Those channels are already in “' + destName + '”.'); return; }
    write({
      op: 'moveChannels', fields: Object.assign({}, target.fields, { to: destKey }),
      apply: function () { C.applyMove(S.view, target.patch, destName, leave); }
    });
  }

  // ---- placing (drag and menu) -------------------------------------------------------------------------------------
  /**
   * What a place is made on (review K1): the row's key and the list as the user saw it when the drag started or the
   * menu opened. Nothing is ever sent by a remembered index.
   */
  function placeCap(row) {
    return { key: row.k, name: row.n, gen: S.gen, snap: S.snap, count: S.view.count, kind: S.kind, g: S.groupKey, pages: [] };
  }

  var PLACE_WAIT_MS = 15000;

  /** Moves the row [cap.key] to slot [to] once its anchors' pages are loaded. announce = say where it went. */
  function commitPlace(cap, to, announce) {
    if (S.placing) { toast(C.text('place_busy')); scheduleRender(); return; }
    cap.to = to;
    cap.announce = announce;
    cap.deadline = Date.now() + PLACE_WAIT_MS;
    stepPlace(cap);
  }

  function stepPlace(cap) {
    cap.timer = 0;
    var why = C.placeCheck(cap, { gen: S.gen, snap: S.snap, count: S.view.count, ended: S.ended });
    if (why) { abortPlace(cap, why); return; }
    var plan = C.placePlan(S.view, cap.key, cap.to);
    if (plan.status === 'missing') {
      if (Date.now() > cap.deadline) { abortPlace(cap, 'wait'); return; }
      if (!S.placing) { S.placing = cap; toast('Saving the new order…'); }
      cap.pages = plan.pages;
      plan.pages.forEach(function (p) { loadPage(p); });
      cap.timer = setTimeout(function () { stepPlace(cap); }, 150);
      return;
    }
    S.placing = null;
    if (plan.status === 'ok') {
      var fields = plan.fields;
      var op = 'placeChannels';
      if (cap.kind === 'groups') op = 'placeGroups'; else fields.g = cap.g;
      var from = plan.from;
      var to = cap.to;
      var key = cap.key;
      var e = write({ op: op, fields: fields, apply: function () { C.applyPlace(S.view, key, from, to); } });
      if (e && cap.announce) toast('Moved “' + cap.name + '” to position ' + (to + 1) + ' of ' + cap.count + '.');
    } else if (plan.status === 'tmp') {
      toast('The new group is still being saved. Try again in a moment.');
    } else if (plan.status === 'gone') {
      toast(C.errorText('gone'), 'err');
      S.dirty = true;
    }
    scheduleRender();
    maybeReopen();
  }

  /** Ends a waiting place without sending it: the row stays (snaps back) where it was, with the reason. */
  function abortPlace(cap, why) {
    if (cap.timer) clearTimeout(cap.timer);
    cap.timer = 0;
    if (S.placing === cap) S.placing = null;
    if (why === 'ended') return;
    toast(C.text(why === 'wait' ? 'place_wait' : 'place_moved', { name: cap.name }), 'err');
    scheduleRender();
    if (why === 'wait') maybeReopen();
  }

  function dropPlacing() { if (S.placing) abortPlace(S.placing, 'ended'); }

  // ---- drag (grip only; pointer events) ---------------------------------------------------------------------------
  list.addEventListener('pointerdown', function (e) {
    var grip = e.target.closest ? e.target.closest('.grip') : null;
    if (!grip || S.drag || S.sel.on || !hasGrip()) return;
    if (e.button !== undefined && e.button > 0) return;
    if (e.isPrimary === false) return;
    if (S.placing) { e.preventDefault(); toast(C.text('place_busy')); return; }
    var node = nodeOf(grip);
    var i = indexOfNode(node);
    var row = i >= 0 ? rowAt(i) : null;
    if (!row) return;
    e.preventDefault();
    var lr = list.getBoundingClientRect();
    var contentY = e.clientY - lr.top + list.scrollTop;
    var d = {
      from: i, to: i, node: node, grip: grip, pid: e.pointerId, count: S.view.count,
      grabOffset: contentY - i * ROW_H, y: i * ROW_H, clientY: e.clientY, raf: 0,
      // K1: the key and the list it was lifted from; its page is pinned (never evicted, loaded first) until the drop.
      cap: placeCap(row), name: row.n, page: C.physicalPage(S.view, i)
    };
    S.drag = d;
    delete byIndex[i];
    node.classList.add('lifted');
    list.classList.add('dragging');
    try { grip.setPointerCapture(e.pointerId); } catch (err) { /* the pointer is already gone */ }
    // On window, not the grip: captured events bubble there, and a drag whose capture failed still gets its up.
    window.addEventListener('pointermove', onDragMove);
    window.addEventListener('pointerup', onDragUp);
    window.addEventListener('pointercancel', onDragCancel);
    grip.addEventListener('lostpointercapture', onDragCancel);
    if (navigator.vibrate) { try { navigator.vibrate(10); } catch (err) { /* not allowed */ } }
    d.raf = window.requestAnimationFrame(dragFrame);
    updateDrag();
  });

  function updateDrag() {
    var d = S.drag;
    if (!d) return;
    var lr = list.getBoundingClientRect();
    var contentY = d.clientY - lr.top + list.scrollTop;
    d.to = C.dropIndex(contentY, d.grabOffset, ROW_H, d.count);
    d.y = Math.max(0, Math.min((d.count - 1) * ROW_H, contentY - d.grabOffset));
    scheduleRender();
  }

  function dragFrame() {
    var d = S.drag;
    if (!d) return;
    d.raf = 0;
    var lr = list.getBoundingClientRect();
    var v = C.autoScrollSpeed(d.clientY, lr.top, lr.bottom);
    if (v !== 0) {
      var before = list.scrollTop;
      list.scrollTop = before + v;
      if (list.scrollTop !== before) updateDrag();
    }
    d.raf = window.requestAnimationFrame(dragFrame);
  }

  function onDragMove(e) {
    var d = S.drag;
    if (!d || e.pointerId !== d.pid) return;
    d.clientY = e.clientY;
    updateDrag();
  }
  function onDragUp(e) { var d = S.drag; if (d && e.pointerId === d.pid) endDrag(false); }
  function onDragCancel(e) { var d = S.drag; if (d && (!e || e.pointerId === undefined || e.pointerId === d.pid)) endDrag(true); }

  /** Every exit of a drag comes here: up, cancel, lost capture, a list change, the page hidden, the session ended. */
  function endDrag(cancel) {
    var d = S.drag;
    if (!d) return;
    S.drag = null;
    window.cancelAnimationFrame(d.raf);
    d.raf = 0;
    window.removeEventListener('pointermove', onDragMove);
    window.removeEventListener('pointerup', onDragUp);
    window.removeEventListener('pointercancel', onDragCancel);
    d.grip.removeEventListener('lostpointercapture', onDragCancel);
    try { d.grip.releasePointerCapture(d.pid); } catch (err) { /* already released */ }
    d.node.classList.remove('lifted');
    list.classList.remove('dragging');
    d.node.style.display = 'none';
    free.push(d.node);
    if (!cancel && d.to !== d.from) commitPlace(d.cap, d.to, true);
    scheduleRender();
    if (cancel) maybeReopen();   // a reopen held back by the drag may run now
  }

  // A drag never outlives the page being shown: no pointerup may arrive once the phone locks or switches apps.
  document.addEventListener('visibilitychange', function () { if (document.visibilityState === 'hidden') endDrag(true); });
  window.addEventListener('pagehide', function () { endDrag(true); });

  // ---- sheets ------------------------------------------------------------------------------------------------------
  function focusables(root) {
    return Array.prototype.filter.call(root.querySelectorAll('button, input, select, [tabindex="0"]'), function (n) { return !n.disabled && !n.hidden; });
  }

  /** Opens the bottom sheet. build(body, close) fills the body; actions = [{label, cls, run}]. */
  function openSheet(title, build, actions, firstFocus) {
    closeSheet(true);
    var scrim = $('scrim');
    sheetState = { opener: pendingOpener || document.activeElement };
    pendingOpener = null;
    $('sh-title').textContent = title;
    var body = $('sh-body');
    body.textContent = '';
    var act = $('sh-act');
    act.textContent = '';
    (actions || []).forEach(function (a) {
      var b = el('button', 'ed-b' + (a.cls ? ' ' + a.cls : ''), a.label);
      b.type = 'button';
      b.addEventListener('click', function () { a.run(); });
      act.appendChild(b);
    });
    build(body);
    scrim.hidden = false;
    ['tabs', 'bar', 'list', 'selbar'].forEach(function (id) { $(id).setAttribute('aria-hidden', 'true'); });
    var f = (firstFocus && firstFocus()) || focusables(body)[0] || focusables(act)[0];
    if (f) f.focus();
  }

  function closeSheet(keepFocus) {
    var scrim = $('scrim');
    if (scrim.hidden) return;
    scrim.hidden = true;
    ['tabs', 'bar', 'list', 'selbar'].forEach(function (id) { $(id).removeAttribute('aria-hidden'); });
    var o = sheetState && sheetState.opener;
    sheetState = null;
    if (keepFocus) { pendingOpener = o; return; }
    pendingOpener = null;
    if (o && document.body.contains(o) && o.focus) o.focus();
  }

  $('scrim').addEventListener('click', function (e) { if (e.target === $('scrim')) closeSheet(); });
  $('scrim').addEventListener('keydown', function (e) {
    if (e.key === 'Escape') { e.preventDefault(); closeSheet(); return; }
    if (e.key !== 'Tab') return;
    var f = focusables($('sheet'));
    if (!f.length) return;
    var first = f[0];
    var last = f[f.length - 1];
    if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
    else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
  });

  function cancelAction() { return { label: 'Cancel', run: function () { closeSheet(); } }; }

  function menuItem(body, label, sub, cls, run) {
    var b = el('button', 'mi' + (cls ? ' ' + cls : ''));
    b.type = 'button';
    var t = el('span', null);
    t.appendChild(document.createTextNode(label));
    if (sub) t.appendChild(el('span', 'sub', sub));
    b.appendChild(t);
    b.addEventListener('click', function () {
      closeSheet(true);
      run();
      if ($('scrim').hidden) { var o = pendingOpener; pendingOpener = null; if (o && document.body.contains(o)) o.focus(); }
    });
    body.appendChild(b);
    return b;
  }

  /** A one-field dialog. check(value) returns an error text (the sheet stays) or null; onOk(value) runs when it passes. */
  function promptSheet(o) {
    openSheet(o.title, function (body) {
      var form = el('form');
      var lab = el('label', null, o.label);
      lab.setAttribute('for', 'p-in');
      var input = el('input');
      input.id = 'p-in';
      input.type = o.number ? 'number' : 'text';
      if (o.number) { input.inputMode = 'numeric'; input.min = '1'; input.max = String(o.max); }
      else { input.maxLength = C.NAME_MAX; input.autocomplete = 'off'; input.spellcheck = false; }
      input.value = o.value || '';
      var msg = el('p', 'hint', o.hint || '');
      msg.id = 'p-msg';
      msg.setAttribute('role', 'status');
      input.setAttribute('aria-describedby', 'p-msg');
      form.appendChild(lab); form.appendChild(input); form.appendChild(msg);
      form.addEventListener('submit', function (e) { e.preventDefault(); submit(); });
      input.addEventListener('input', function () {
        var w = o.warn ? o.warn(input.value) : '';
        msg.textContent = w || o.hint || '';
        msg.className = 'hint' + (w ? ' warn' : '');
      });
      function submit() {
        var err = o.check ? o.check(input.value) : null;
        if (err) { msg.textContent = err; msg.className = 'hint warn'; input.focus(); return; }
        closeSheet();
        o.onOk(input.value);
      }
      body.appendChild(form);
      sheetState.submit = submit;
      sheetState.input = input;
    }, [cancelAction(), { label: o.okLabel || 'Save', cls: 'pri', run: function () { sheetState.submit(); } }],
    function () { return sheetState.input; });
    var inp = sheetState && sheetState.input;
    if (inp && inp.select) inp.select();
  }

  function confirmSheet(title, message, okLabel, danger, onOk) {
    openSheet(title, function (body) { body.appendChild(el('p', null, message)); },
      [cancelAction(), { label: okLabel, cls: danger ? 'danger' : 'pri', run: function () { closeSheet(); onOk(); } }]);
  }

  // ---- row menu, rename, delete, new group, move sheet -------------------------------------------------------------
  function openRowMenu(i, row) {
    var count = S.view.count;
    var kind = S.kind;
    var cap = placeCap(row);   // K1: the list as shown when the menu opened
    openSheet(row.n, function (body) {
      menuItem(body, 'Rename…', row.ren && row.pn ? 'Provider name: ' + row.pn : null, null, function () { promptRename(row); });
      if (kind !== 'groups') menuItem(body, 'Move to group…', null, null, function () {
        var key = row.k;
        var target = { fields: { keys: [key] }, patch: { keys: [key] } };
        openMoveSheet(function (destKey, destName) { moveTarget(target, destKey, destName); });
      });
      if (hasGrip()) {
        var opts = [['up', 'Move up'], ['down', 'Move down'], ['top', 'Move to top'], ['bottom', 'Move to bottom']];
        opts.forEach(function (o) {
          var to = C.menuTarget(o[0], i, count);
          if (to !== null) menuItem(body, o[1], null, null, function () { commitPlace(cap, to, true); });
        });
        if (count > 1) menuItem(body, 'Move to position…', null, null, function () { promptPosition(i, row, cap); });
      }
      if (kind === 'groups' && row.cu) menuItem(body, 'Delete group', null, 'danger', function () { confirmDelete(row); });
    }, [cancelAction()]);
  }

  function promptRename(row) {
    var group = isGroups();
    var customGroup = group && row.cu;
    promptSheet({
      title: 'Rename',
      label: group ? 'Group name' : 'Channel name',
      value: row.n,
      hint: customGroup ? '' : 'Leave empty to use the provider’s name.',
      warn: group ? function (v) { return nameWarn(v, row.k); } : null,
      check: customGroup ? function (v) { return v.trim() ? null : C.errorText('bad_name'); } : null,
      onOk: function (v) {
        var name = v.trim();
        var key = row.k;
        var fields = { key: key };
        if (name) fields.name = name;
        write({
          op: group ? 'renameGroup' : 'renameChannel', fields: fields,
          apply: function () { C.applyRename(S.view, key, name); }
        });
      }
    });
  }

  function loadedGroupRows() {
    var out = [];
    if (S.kind === 'groups') C.eachRow(S.view, function (r) { out.push(r); });
    return out;
  }

  function nameWarn(v, exceptKey) {
    var rows = S.names ? S.names : loadedGroupRows();
    return C.dupName(rows, v, exceptKey) ? C.text('dup_group', { name: v.trim() }) : '';
  }

  function promptNewGroup(after) {
    promptSheet({
      title: 'New group',
      label: 'Group name',
      hint: 'It appears at the top of your groups.',
      warn: function (v) { return nameWarn(v, null); },
      check: function (v) { return v.trim() ? null : C.errorText('bad_name'); },
      okLabel: 'Create',
      onOk: function (v) { createGroup(v.trim(), after); }
    });
  }

  function createGroup(name, after) {
    var tmp = 'tmp:' + C.newRid(randomBytes);
    write({
      op: 'createGroup', fields: { name: name }, tmpKey: tmp,
      apply: function () {
        if (S.kind === 'groups' && S.snap) C.insertRow(S.view, 0, { k: tmp, n: name, pn: name, cu: true, ch: 0, hch: 0, h: false });
        S.names = null;
      },
      onLanded: function (resp) { if (after && resp.key) after(resp.key, name); }
    });
  }

  function confirmDelete(row) {
    confirmSheet('Delete group', C.text('delete_group', { name: row.n, n: row.ch || 0 }), 'Delete', true, function () {
      var key = row.k;
      write({ op: 'deleteGroups', fields: { keys: [key] }, apply: function () { C.removeKeys(S.view, [key]); S.names = null; } });
    });
  }

  function promptPosition(i, row, cap) {
    var count = cap.count;
    promptSheet({
      title: 'Move to position', label: 'Position (1 to ' + count + ')', value: String(i + 1), number: true, max: count,
      okLabel: 'Move',
      check: function (v) { var n = Math.round(Number(v)); return n >= 1 && n <= count ? null : 'Enter a position from 1 to ' + count + '.'; },
      onOk: function (v) {
        var to = C.menuTarget('position', i, count, Number(v));
        if (to !== null) commitPlace(cap, to, true);
      }
    });
  }

  function loadNames(done) {
    var out = [];
    (function next(from) {
      get('/api/ed/groups/names?from=' + from + '&n=500', {}).then(function (res) {
        if (res.status !== 200) { done(null, res); return; }
        meta(res.body);
        var rows = res.body.rows || [];
        out = out.concat(rows);
        if (rows.length >= 500 && out.length < (res.body.count || 0) && out.length < 5000) next(from + rows.length);
        else done(out, null, res.body.count || out.length);
      });
    })(0);
  }

  function openMoveSheet(onPick) {
    var rows = null;
    var total = 0;
    var listEl;
    var search;
    function paint() {
      listEl.textContent = '';
      if (!rows) { listEl.appendChild(el('p', 'hint', T.loading)); return; }
      var q = search.value.trim().toLowerCase();
      var shown = 0;
      var more = false;
      rows.forEach(function (g) {
        if (S.kind === 'group' && g.k === S.groupKey) return;
        if (q && String(g.n).toLowerCase().indexOf(q) < 0) return;
        if (shown >= 100) { more = true; return; }
        shown++;
        var b = menuItem(listEl, g.n, (g.cu ? 'Custom' : '') + (g.cu && g.h ? ' · ' : '') + (g.h ? 'Hidden' : ''), null, function () { onPick(g.k, g.n); });
        b.setAttribute('aria-label', g.n + (g.cu ? ', custom group' : '') + (g.h ? ', hidden' : ''));
      });
      if (!shown) listEl.appendChild(el('p', 'hint', q ? 'No group matches “' + search.value.trim() + '”. Check the spelling or clear the search.' : 'No other groups yet. Use New group… to make one.'));
      if (more) listEl.appendChild(el('p', 'hint', 'Showing the first 100. Type to narrow the list.'));
      if (total >= 5000) listEl.appendChild(el('p', 'hint', C.text('groups_cap')));
    }
    openSheet('Move to group', function (body) {
      search = el('input');
      search.type = 'search';
      search.placeholder = 'Find a group';
      search.setAttribute('aria-label', 'Find a group');
      search.autocomplete = 'off';
      search.addEventListener('input', paint);
      body.appendChild(search);
      menuItem(body, 'New group…', null, 'acc', function () { promptNewGroup(onPick); });
      listEl = el('div');
      body.appendChild(listEl);
      paint();
    }, [cancelAction()], function () { return search; });
    loadNames(function (out, err, count) {
      if (!out) { if (err && err.status !== -1) readError(err, null); closeSheet(); return; }
      S.names = out;
      rows = out;
      total = count || out.length;
      if (listEl && document.body.contains(listEl)) paint();
    });
  }

  // ---- playlists, polling, boot -------------------------------------------------------------------------------------
  function fillPlaylists() {
    var sel = $('pl');
    sel.textContent = '';
    S.playlists.forEach(function (p) {
      var o = el('option', null, p.name + ' (' + p.live + ')');
      o.value = String(p.id);
      sel.appendChild(o);
    });
    if (S.pl !== null) sel.value = String(S.pl);
    sel.hidden = S.playlists.length < 2;
  }

  function loadPlaylists(reopenAfter) {
    get('/api/ed/playlists', {}).then(function (res) {
      var b = res.body || {};
      if (res.status === 503 && b.error === 'not_ready') { showBlocking(C.errorText('not_ready'), function () { loadPlaylists(reopenAfter); }); return; }
      if (res.status !== 200) { readError(res, function () { loadPlaylists(reopenAfter); }); return; }
      meta(b);
      S.playlists = b.playlists || [];
      if (!S.playlists.length) { showBlocking(C.errorText('no_playlist')); return; }
      S.pl = b.current !== undefined && b.current !== null ? b.current : S.playlists[0].id;
      fillPlaylists();
      if (reopenAfter || S.opening) openList(false);
    });
  }

  $('pl').addEventListener('change', function () {
    var id = Number($('pl').value);
    if (id === S.pl) return;
    if (lane.pending() > 0) { toast('Wait for the TV to finish saving, then switch playlists.', 'err'); $('pl').value = String(S.pl); return; }
    S.changing = true;
    var rid = C.newRid(randomBytes);
    var tries = 0;
    function send() {
      return fetchJson('/api/ed/playlist', {
        method: 'POST', headers: { 'X-TheBox': '1', 'Content-Type': 'application/json' }, body: JSON.stringify({ id: id, rid: rid })
      }, 14000).then(function (res) {
        // K8: the TV runs the switch as a read; a 429 there only means its 2 read slots were busy. Retry quietly.
        if (res.status === 429 && ++tries < 4 && !S.ended) {
          return new Promise(function (r) { setTimeout(r, 1000 * tries); }).then(send);
        }
        return res;
      });
    }
    send().then(function (res) {
      S.changing = false;
      if (res.status === 200) {
        meta(res.body);
        S.pl = id; S.tab = 'groups'; S.groupKey = null; S.groupName = ''; S.query = ''; $('q').value = ''; S.filter = 'all';
        S.wdBase = null; S.drops = 0; S.names = null; lane.reset(); exitSelect();
        openList(false);
      } else {
        $('pl').value = String(S.pl);
        if (res.status === 401 || res.status === 410) endSession('ended', res.body.why);
        else if (res.status === 403) endSession('forbidden');
        else toast(res.status === 0 ? C.errorText('network') : C.errorText(res.body.error || 'bad_request', { pinSet: S.pinSet }), 'err');
      }
    });
  });

  function poll() {
    timers.poll = null;
    if (S.ended || document.visibilityState === 'hidden') return;
    fetchJson('/api/state', {}, 8000).then(function (res) {
      if (res.status === 401 || res.status === 410) { endSession('ended', res.body.why); return; }
      if (res.status === 403) { endSession('forbidden'); return; }
      if (res.status === 200) {
        S.netFails = 0;
        setDot('ok');
        if ($('banner').textContent === C.errorText('network')) banner('');
        var b = res.body;
        if (b.purpose && b.purpose !== 'CHANNEL_EDITOR') { window.location.replace('/app'); return; }
        var ed = b.editor;
        if (ed) {
          if (typeof ed.pinSet === 'boolean' && ed.pinSet !== S.pinSet) { S.pinSet = ed.pinSet; renderNote(); }
          if (typeof ed.version === 'number') S.version = ed.version;
          if (ed.playlistId !== undefined && ed.playlistId !== null && S.pl !== null && ed.playlistId !== S.pl && !S.changing) {
            S.pl = ed.playlistId; fillPlaylists(); openList(false);
          }
          maybeReopen();
        }
      } else {
        S.netFails++;
        if (S.netFails >= 3) { banner(C.errorText('network')); setDot('warn'); }
      }
    }).then(null, function () { /* K6: a throw above must not stop the poll */ }).then(function () {
      if (!S.ended && !timers.poll && document.visibilityState !== 'hidden') timers.poll = setTimeout(poll, 1000);
    });
  }

  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState === 'visible' && !S.ended && !timers.poll) poll();
  });

  setDot('ok');
  S.view = skeletonView();
  scheduleRender();
  loadPlaylists(true);
  poll();
})();
