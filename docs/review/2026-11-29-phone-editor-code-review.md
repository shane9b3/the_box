# Code review: M6 phone channel editor (`d8725b32..b4ea3e2c`)

Reviewer: code reviewer (Opus), 2026-11-29, branch `phone-editor`. Read-only: no code changed, Gradle not run. Line
numbers are from the committed versions (`git show b4ea3e2c:<path>`). Checked against `docs/design/m6-phone-editor.md`,
`docs/decisions/2026-11-29-phone-editor.md`, the design review (B1–B5, S1–S17) and `CLAUDE.md`.

## Verdict: **approve with fixes**: 1 blocker, 13 should-fixes

Every design-review blocker and should-fix is in the code, not just in the text, and each has a real test behind it:
B1 `LEAVE_KEEP`, B2 3 sub-resources with an inline wordmark, B3 HMAC handles with GONE for locked-out targets, B4 rid
dedupe and the outcome classes, B5 the identity-checked graceful stop, and S1–S17. The data layer is the strongest
part. I found no data-loss path in:
- the 6→7 migration;
- the refresh guards (`custom = 0` on the unseen scan and both purges);
- `CreateGroup`, `DeleteGroups`, `PlaceChannels` and `PlaceGroups`;
- backup export and restore of custom groups;
- the `resolveKeys` rebinding. Every TV call site keeps `dropLockedOut = false`, `?1` is bound but unused there, and
  `CHUNK + 2 < 999`.

The defects are in the phone page's write logic, in two parental leaks on the wire, and in gaps in the tests.

---

## Blocker

### K1. A deferred place sends a reorder for whatever list is open by then
`data/src/main/assets/phone/editor.js:753-772`. `commitPlace(from, to)` handles an anchor row whose page is not loaded.
It loads that page and polls every 150 ms for up to 6 s. Then it calls `commitPlace(from, to)` again with the same
logical indexes against the current `S.view`, `S.groupKey` and `isGroups()`.
- **Scenario A.** In group A (300 channels), use ⋯ › Move to bottom on row 5. The last page is not loaded. Within the
  wait, tap ← Groups and open group B. The page sends `placeChannels{g: B, keys:[row 5 of B]}`, so an unrelated
  channel of B moves to the bottom. If the groups list is open instead, it sends `placeGroups` with group row 5:
  a group the user never touched is reordered.
- **Scenario B (no navigation).** A TV refresh is running, so pages come back `stale:true` and the list is marked dirty.
  `maybeReopen` gates only on writes, drag and scroll, so a soft reopen lands during the wait. The indexes shift and
  a different row is placed.
- **Scenario C.** `evict()` (`editor.js:385-391`) protects only visible pages. If the dragged row's page is evicted
  mid-drag, `rowAt(from)` is `undefined` at drop and line 756 drops the move silently.

The first two cases write an edit the user never made, to user data.

**Fix.** At drag start or menu time, capture `key = row.k`, `S.gen`, `S.snap` and the op kind. When the wait ends,
abort with a toast if `S.gen` or `S.snap` changed. Re-find `from` by key (`C.findKey`) before sending. Also block
reopens while a place is waiting, and protect the dragged row's page in `evict`.

---

## Should-fix

### Parental / security

**K2. `mv` names locked groups to the phone.** `PhoneEditorJson.kt:53` sends `mv = EditorChannelRow.movedFrom`. That
value is `COALESCE(gp0.custom_name, g0.name)` of the provider group (`ChannelEditorRepositoryImpl.kt:900`), with no
access filter.
- Scenario: a PIN is set and the TV is unlocked. On the TV the owner moves a channel out of the locked "XXX Adult"
  group into "Movies". The phone (LOCKED_AUTO) lists that channel with `mv:"XXX Adult"`, the name of a group the
  phone may not list.
- Fix: under the phone's access, leave out `mv` when the provider group is locked out. Either add a
  `lockedOutGroups(pid)` lookup per page, or add a `LOCKED_OUT`-style column for g0 to `ROW_SELECT`. Test in
  `PhoneOriginTest`.

**K3. Find's `lockedOut` count is a name oracle for locked channels.** `EditorQueries.channelList`
(`EditorQueries.kt:201-224`) counts locked-out rows that match the list, and `channelsOpen`
(`PhoneEditorApi.kt:322`) returns that count for `list=find` as well.
- Scenario: a PIN is set and the phone is a child's. `find?q=play` → `lockedOut:1`, `q=playb` → 1, `q=playc` → 0.
  One open per character spells out the locked channel's name. The page even shows "1 locked channels are not
  shown".
- Fix: under PHONE answer `lockedOut: 0` for `find` (and for `all` if the note is not wanted there). Keep the count
  only for a group view, where the design's note row belongs.

### Phone write semantics (B4 in practice)

**K4. A rollback restores another list's view.** `editor-core.js:419-427` (`env.restore(entry.pre)`) together with
`editor.js:189` (`S.view = snap`). Only the playlist switch waits for pending writes (`editor.js:1172`). Group open,
back, tab, search and filter (`editor.js:650-712`) do not.
- Scenario: in group "Sports", toggle hide on a channel and tap ← Groups at once. The write answers 409
  `refused`/`busy`/`storage` or 429 `too_fast`. Rollback puts the cloned Sports channel view into `S.view` while
  `S.kind = 'groups'` and `S.snap` is the groups snapshot. Channel rows render as group rows, and `loadPage` ingests
  group rows into the channel view. Only `gone`/`snapshot_gone`/`playlist_changed` set dirty (`:217`), so this
  stays wrong until the next version bump. Later queued entries also re-run their `apply` on the wrong list.
- Fix: stamp each lane entry with `S.gen` and `S.snap`. On a rollback whose stamp differs, skip `restore`, set dirty
  and reopen.

**K5. One write the server never processed makes every later reopen cost three opens.** `editor.js:282-290` and
`editor-core.js:519-522`.
- `lane.sent()` counts writes the server never ran: 503 `slow` from the `ready` wait (`PhoneEditorApi.kt:159`, which
  answers before the rid is registered), 404 `no_playlist` (classed unknown, `editor-core.js:344`), and a socket
  dropped at the per-address cap.
- `wd - wdBase` then stays below `sent` forever. After two drops the answer is accepted and `drops` resets, but
  `wdBase` is never re-based. Every later reopen is dropped twice (2 × 700 ms, retries that bypass the gate), so each
  one costs 3 opens. During a TV refresh this reaches the server's 60/min `throttleOpen` and 429s come back, which S5
  was meant to prevent.
- Fix: when an answer is accepted after drops, set `S.wdBase = b.wd - lane.sent()`. Class 404 as "did not land".

**K6. A failed body read leaks a read slot and can stop the poll.** `fetchJson` (`editor.js:68-78`) catches only a
`fetch()` rejection. `r.text()` can also reject: the abort timer fires after the headers, or the connection resets
mid-body.
- When that rejects, the promise rejects. In `run()` (`:98-109`) `rq.active--` is skipped, so after two such failures
  every GET waits forever (skeleton list, empty Move sheet). In `poll()` (`:1196-1220`) the trailing `.then` never
  runs, so version and ended detection stop until a visibility change.
- Fix: add a catch on `r.text()` that resolves `{status:0}`, and clear the timer on both paths.

**K7. A list whose group is gone retries forever with a false text.** A group open for a deleted, purged or newly
locked-out group answers 409 `gone` (`PhoneEditorApi.kt:307`). `readError` (`editor.js:163-182`, `277-279`) shows
"The list has been reloaded; try again" and re-runs the same open every 3 s.
- Scenario: the TV owner sets a PIN while the phone is viewing an 18+ group. The phone loops on about 20 opens a
  minute and never leaves.
- The mock answers 200 `listLocked:true` instead (`mock-server.mjs:172-173`), which is why this was not caught.
- Fix: on `gone` from a group open, call `leaveGroup()` and show the `gone` text.

**K8. A playlist switch gets 429.** The server runs `POST /api/ed/playlist` through `read()`
(`PhoneEditorApi.kt:405`), which takes one of the 2 read permits. A timed-out read keeps its permit until it really
ends (`:393`). The page sends the switch outside its own 2-slot queue (`editor.js:1175`).
- Scenario: switch the playlist while two page loads are in flight, or within 8 s of a 503 `slow`. The switch answers
  429 `too_fast`, the page shows "Too many changes at once", and the switch fails.
- Fix: run the switch outside the read semaphore on the server (it is a single cheap `playlists()` call). Or retry a
  429 on it silently.

**K9. Fast scrolling at 50,000 rows queues stale page loads ahead of the visible page.** `editor.js:82-97`, `343-348`
and `380-381`. Queued GETs are never pruned within a generation, and their priority is fixed when they are queued.
- Scenario: a fling across about 2,000 rows queues about 30 pages ahead of the destination page. With 2 reads at a
  time, the destination shows skeletons for 1.5 s or more, and the server does about 30 useless reads.
- Fix: in `pumpReads`, drop tasks whose page is no longer in `neededPages(visibleRange)` (resolve -1 and clear
  `S.loading[p]`), and compute the priority when a task is dequeued.

### Server / TV

**K10. The S8 fall-back keys on the old lineup.** `GuideStateMachineImpl.kt:2077-2084` tests
`lineup?.source ?: requestedSource`. After it moves to All, `lineup` still holds the old group until the All lineup
arrives.
- Scenario: the phone hides the group the guide shows. The prefs change fires the lineup, sources and row-content
  flows. Every Sources emission before the All lineup lands repeats `applySource(All)`, which means another lineup
  load and another persisted source write.
- With "locked in guide: hide" and a relock in that window, the block at `:2088-2092` moves to All again with no focus
  row, which wipes the tuned-row focus S8 set.
- Fix: test `requestedSource ?: lineup?.source`, and skip when the requested source is already `All(pid)`. Add a test:
  Sources emitted twice before the lineup → one lineup load.

### Tests (S16 items with no real test behind them)

**K11. B1's MainActivity wiring is untested.** `PhoneSetupHostTest.backWhilePairedKeepsTheSession` passes
`editorPaired = true` by hand. Nothing checks how MainActivity (`MainActivity.kt:172-189`) computes `editorPaired`, or
that it maps `LEAVE_KEEP` to false.
- Scenario: invert or drop `editorPaired` there. BACK then gives `LEAVE`, `close()` ends the session, and every test
  is still green. That is B1 again.
- Fix: move the effect mapping into a pure function and test it, or drive the host test through
  `vm.act(BACK, …, vm.editorLive.value)` and assert still PAIRED with zero stops.

**K12. S4 and S15 have no regression tests.**
- S4: nothing pushes `LanServerState`s that differ only in `lastRequestAtMs` and `expiresAtMs` (which `publish()`
  changes every poll) and asserts that `editorChip`, `editorLive` and `ChannelsPagesImpl.invalidations` emit at most
  once. If someone drops the `distinctUntilChanged`, the root recomposes every second and nothing fails.
- S15: the fake backup flow in `PhoneSetupHostTest.kt:35-39` discards `attach`, so an `attach(CHANNEL_EDITOR)`
  regression would wipe `outDir` and nothing would fail.
- Fix: one view-model test per item: 10 such states → 1 emission; an editor `open()` → no `attach`.

**K13. The page and the real server are never tested against each other.** The JS tests run against
`mock-server.mjs` only. The mock differs from `PhoneEditorApi` in the ways below, and K5 and K7 are direct results.
- Fix: correct the mock in these places, or add a contract test that replays the mock's fixtures through
  `PhoneEditorApi` and diffs status, code and fields.

---

## Nits
- `LanPhoneLink.kt:280-283`. The delayed graceful stop tests `session === s` and only then calls `stopNow()` without
  holding the lock, on the app scope rather than `PhoneLinkImpl`'s serial lane. A `start()` that runs between the
  check and the call is killed. The window is microseconds; to close it, add `stopNow(expected: PairingSession?)`
  that re-checks under `lock`.
- `PhoneEditorApi.kt:200-203` and `:472-474`. Writes drained or skipped after `close()`/`ending()` go through `finish`,
  so their 410s are counted in `wd` and kept under their rid, against the KDoc at `:66`. This is harmless because
  the session is over.
- `PhoneEditorApi.kt:413`. A 413 carries the code `bad_request`, so the page cannot tell "too large" from "malformed".
- `PhoneEditorHandles`. At 60,000 entries, each holding a 22-character handle, an `Entry` and a stable key of up to
  120 characters, the map is about 15–20 MB, not the ≈6 MB the design estimates. Measure it on the Fire TV Stick 4K,
  or keep a 16-byte key per entry and look the stable key up by row id.
- `ChannelEditorRepositoryImpl.kt:~625`. CreateGroup's "the playlist already has a custom order" probe counts
  `group_prefs` rows of purged groups. A merge restore of old prefs then makes the next create freeze the provider
  order (S7). Join to a non-missing `channel_group`.
- `editor.js:379`. `physicalOf` can return `{row}` for an inserted row, and `Math.max(0, obj)` is then NaN, so the
  sort priorities become NaN.
- `editor.js:1209-1210`. A TV-side playlist change found by the poll calls `openList(false)` mid-drag, and `endDrag`
  then commits the old indexes. Cancel the drag in `openList` (this is related to K1).
- `editor.js:286` and `:181`. The stale-drop and `readError` retries bypass `reopenGate` and `S.recent`.
- `editor.js:666`. Android back (popstate) with a sheet open leaves the sheet over the Groups list.
- `editor.js:1118`. The 5,000-groups hint also shows at exactly 5,000 groups.
- `MainActivity.kt:185`. "Phone editing stopped" uses `android.widget.Toast`, not `ToastView`, so it skips the
  design-px and token rules.
- `AppRoot.kt:518-526`. The chip is composed after the PIN pad and draws over the modal. Compose it before.
- `PhoneEditorChip.kt:36`. `lastPhoneWriteAtMs` has no use since the FULL-window cut, and it recomposes the chip on
  every write.

## Mock server vs real server (`tools/phone-tests/mock-server.mjs` vs `PhoneEditorApi`)
1. **Rid order and dedupe.** The mock checks `pl` before the rid and stores the rid only after sleep and apply
   (`:298-312`), so a resend while the original runs executes twice. The real server dedupes first and waits on the
   same deferred (`:427-430`).
2. **`wd` counting.** The mock counts and stores 400s and every `/__mock/fail` code, `too_fast` and
   `playlist_changed` included. The real server does not count or keep 400, 404, 429 or `playlist_changed`
   (`:444-449`).
3. **Unknown anchor handles.** The mock treats them as `undefined` and places the row at the end; the real server
   answers 409 `gone`.
4. **Missing limits.** The mock has no token bucket, no 2-read semaphore, no 8 s read 503, no `ready` 503, no 405s,
   and no serial lane or `queue_full`. Its writes interleave.
5. **503 `slow`.** The mock answers it after applying and storing the write. The real server answers while the write is
   still queued or running, so the "unknown, then lands later" path is never exercised against the mock.
6. **`/api/ed/playlist`.** The mock needs no `rid` and does not bump `version`. The real server answers 400 without a
   valid rid, and `version++`.
7. **Group open of a locked or absent group.** The mock answers 200 `listLocked:true`; the real server answers 409
   `gone` (this is K7).
8. **Channel `h` / `hch`.** The mock sets `h = hidden || ruleHidden`. The real `h` is `EditorChannelRow.hidden`
   (unverified whether that includes rule-hidden rows).
9. **`createGroup` position.** The mock always puts the new group first; the real server follows S7.
10. **Paging parameters.** The mock clamps bad values; the real server answers 400 for a missing `from`, an oversized
    `n` or a non-handle `keep`.
11. **401/403 bodies.** The mock sends JSON; the real server sends text/plain. The page tolerates both.
12. **`deleteGroups` of a group with locked members.** The mock answers `gone`; the real server answers
    `refused_locked_members`.
13. **`ad`.** The mock omits it when false; the real server always sends it.

## Unverified suspicions
- If `EditorChannelRow.hidden` excludes rule-hidden rows, a rule-hidden channel shows its switch as "Shown" on the
  phone. This depends on the mock-vs-real difference in item 8, and the derivation at
  `ChannelEditorRepositoryImpl.kt:871` was not traced.
- `EditorPerfTest.phoneEditorBudgetsAt50k` makes the 25 ms prefs-signature JVM proxy a hard assertion, which may flake
  on CI runners.
- `GroupAdminDao.groups` (`GroupAdminDao.kt:28`) orders by `sort_index` with no id tie-break. A merge restore could
  leave two custom groups on one index there. No caller was traced.
- `read()` (`PhoneEditorApi.kt:396-398`) maps any `CancellationException` from the deferred to 410 `ended`. A
  `CancellationException` thrown from inside the repository would then look like the end of the session to the
  phone. No such throw site was found.

## Verified sound (beyond the design review's list)
- `PairingSession` S1: once paired, only `Auth.OK` from the paired IP moves `lastRequestAtMs`, pairing attempts do not,
  and `noteActivity` is called only on a landed write or a playlist switch. The absolute cap counts from the first
  pairing.
- `/api/download/*` is `onlyFor(BACKUP_DOWNLOAD, LOGS_DOWNLOAD)`. `/api/upload` already refuses CHANNEL_EDITOR by its
  `kind` check. Carried offers are deleted on an editor start.
- Handles are per session (a fresh secret per `PhoneEditorApi`), checked against the playlist, cleared on a switch and
  LRU-evicted to `gone`. A handle from before a PIN was set still resolves, but the repository's PHONE rules then
  answer GONE for a locked-out target.
- Reads run as `scope.async(io)`, with the worker waiting on `await` (cancellable) and the permit released on
  completion. The write lane has one consumer and drains on `close()`. The change and parental collectors are
  cancelled on `close()`, and `restartCollector` is a no-op once ended. No collector outlives the session.
- Logs carry the op name (whitelisted by `toWrite`), counts, statuses and exception class names only: no keys, names
  or URLs.
- The phone JS: no `innerHTML`, `insertAdjacentHTML` or style attributes; every name goes through `textContent`. Each
  page stays within its 3-sub-resource budget, and every old `app.html`/`pair.html` id survives. The pointer-event
  drag sets `touch-action:none`, uses capture, and handles cancel and lost capture.
- TV: the chip is a sibling with no `graphicsLayer`, clip or blur, and it is absent over FULL playback. ON_STOP stops
  at once. Other purposes still stop when their screen leaves. There is no `backupFlow.attach` for CHANNEL_EDITOR.
