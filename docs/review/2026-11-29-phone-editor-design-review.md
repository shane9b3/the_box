# Review: M6 phone channel editor (`docs/design/m6-phone-editor.md`)

Reviewer: adversarial design reviewer (Opus), 2026-11-29, against `main` = `d8725b32`. No code changed.

## Verdict: **approve with fixes**

The data model holds up. Custom groups as `channel_group` rows with `custom = 1` and a `u:` key are the right call. I
checked every reader and writer of `channel_group` (27 files) and nothing breaks beyond what the proposal lists, apart
from S7. The `u:` prefix cannot collide with provider keys (`g:` / `xcat:` only, `GroupKeys.kt:12-22`). The
`dropDanglingGroup` problem is real: it is a bug the feature would introduce, not one that exists today
(`BackupRestorer.kt:422`). Anchor writes are the right shape, and so are `WriteOrigin.PHONE` and `PhoneEditorAccess`.

The weak parts are the LAN and session plumbing and the phone's write semantics. Five blockers each need a pasteable
spec change before commit 0, and none of them needs a redesign.

---

## Blockers

### B1. BACK on the connected QR screen ends the session
**Evidence.** `PhoneScreenModel.act`: `BoxAction.BACK -> s to PhoneScreenEffect.LEAVE` (`PhoneScreenModel.kt:23`).
`PhoneSetupViewModel.act`: `if (effect == PhoneScreenEffect.LEAVE) close()` (`PhoneSetupViewModel.kt:92`), and
`close()` calls `phone.stop()`. The design says "BACK → pops the page as today; the session stays" (§2.1 item 3). It
changes only `onStopOrDispose` (§5.6) and adds the ↑/↓/OK effects (§8.2). Nothing changes the BACK path, and
`PhoneScreenModel.act` has no input that tells it a CHANNEL_EDITOR session is paired. Built as specified, the most
common key on the screen ends editing.

**Fix (paste into §8.2 and commit 0 item 8).**
> `PhoneScreenModel.act(s, action, typeOnTvShown, editorPaired: Boolean = false)`. While `editorPaired`: BACK →
> `PhoneScreenEffect.LEAVE_KEEP` (new value, commit 0); SELECT on focus 0 → `KEEP_WATCHING`, on focus 1 →
> `STOP_EDITOR`; the `large` toggle and the type-on-TV row are inert. `PhoneSetupViewModel.act` maps
> `LEAVE` → `close()` and `LEAVE_KEEP` → `leaveScreen()`. MainActivity passes
> `editorPaired = route.purpose == CHANNEL_EDITOR && phone.editorLive.value` and returns `false` for `LEAVE_KEEP` so that
> the settings machine pops the page. Test: `PhoneScreenModelTest` BACK while paired → `LEAVE_KEEP`;
> `PhoneSetupHostTest` BACK while paired → session still PAIRED.

### B2. Page loads go over the 4-sockets-per-address cap, and extra connections are dropped without a response
**Evidence.** The server sends `Connection: close` on every response (`LanHttpServerImpl.kt:21, 253`). A connection
above `perAddressMax` (min(4, 6 − 1) = 4) is closed with no reply (`LanHttpServerImpl.kt:116-126`). The design's
socket budget (§5.5) counts only API traffic. `editor.html` alone pulls `app.css`, `editor.css`, `editor-core.js`,
`editor.js`, `/logo.svg` and `/icon.svg`, which is six parallel connections, before the first `/api/state` and
`groups/open`. The re-themed `pair.html` and `app.html` go from 2 sub-resources to 4 (§7.1), right at the cap.
Chrome also opens speculative preconnect sockets, and each one holds a slot for up to the 15 s watchdog. The result is
random missing CSS or JS on first load, which is a regression on the existing pages as well.

**Fix (paste into §7.1 and §5.5).**
> Page budget: at most **3** sub-resource requests per page. The wordmark is an **inline `<svg>`** in each HTML file
> (presentation attributes `fill`/`fill-rule` only; no `style`; CSP-clean, zero requests). The favicon is
> `<link rel="icon" href="data:,">` or a data-URI SVG (`img-src data:` is allowed). `editor.css` is folded into `app.css`
> under an `.ed` scope (or `editor.html` drops `app.css`). Result: `pair.html` = 2, `app.html` = 2,
> `editor.html` = 3 (`app.css`, `editor-core.js`, `editor.js`). Every editor GET retries once after 300 ms on a
> network error before it counts toward "network ×3". `PhoneAssetsTest` asserts ≤ 3 `src`/`href` sub-resources per
> HTML and that the inline wordmark path equals `wordmark.xml`'s `pathData`. Drop the `/logo.svg` and `/icon.svg`
> routes.

### B3. Raw stable keys on the wire: the bulk ops get a 413, part of the stream URL leaks, and locked rows can be addressed by guessing
**Evidence.**
- Body cap: `EDITOR_BODY_MAX = 16_384` (§6), yet `keys[≤500]` (§5.2). M3U stable keys are
  `tvg:<id>|<normalised name>`, `url:<last two path segments>?<kept query>` or `ng:<name>|<group>`
  (`StableKeyDeriverImpl.kt:31-35`), commonly 40 to 120 characters. 500 such keys come to 25 to 60 KB, so "Select" →
  Hide or Move fails with 413 on M3U playlists. Xtream keys (`xc:<id>`) fit, which is why this is easy to miss in
  fakepanel testing.
- Privacy: `url:` keys carry the last two URL path segments plus every query parameter that is not on the
  `DROP_QUERY` list (`UrlKey.kt:12-70`). Provider path tokens such as `/play/<token>/123.ts` survive. §5.2 says
  "Never: … stream URL", but the wire sends a piece of it in clear over LAN HTTP.
- Enumeration: `xc:<stream_id>` and `xcat:<category_id>` are small integers. Under PHONE, a locked target answers
  REFUSED (`PlaceChannels` on a locked group, `MoveChannels` into a locked group; §3.4) where an absent one answers
  GONE, so a hostile client can map which guessed keys are locked.

**Fix (paste into §5.2 and §5.3; contract in commit 0 item 7).**
> The wire never carries stable keys. Each row's `k` is an opaque **handle**:
> `base64url(HMAC-SHA256(sessionSecret, playlistId ‖ stableKey))[0..16)`. `PhoneEditorApi` keeps a per-session
> `handle → stableKey` map filled **only when it encodes a row** (LRU, cap 60,000 entries ≈ 6 MB worst case; an evicted
> or unknown handle answers `gone`). Every write op, anchor and `keep=` parameter takes handles, so a phone can address
> only rows it was shown. Group keys stay as they are (they derive from names the phone already sees), but under PHONE
> every locked-out target, anchor or destination answers **GONE**, never REFUSED (REFUSED stays for the refused op
> kinds: Lock, Reset, Favorite, and a lowering delete). With 22-character handles, 500 keys ≈ 13 KB, inside 16 KB.
> Test: `PhoneEditorApiTest` covers an M3U fixture with 120-character `tvg:` keys and 500 selected → 200, an unknown
> handle → `gone`, and no row JSON containing `url:`/`tvg:`/`ng:`/`xc:`.

### B4. Rollback rules contradict "503 but the write still lands", and writes are not idempotent
**Evidence.** §5.4: on the 10 s wait, the server answers 503 `slow` "and the write still runs". §2.2 tells the user
"The list updates when it is done". §7.2 rule (3), however, says "failure → rollback", so the phone undoes an edit
the TV is about to apply, and the list stays wrong until the next version-driven reopen. A network error on a POST
(a socket dropped at the cap, B2) has the same unknown outcome. The phone then retries, and `createGroup` makes a
second group because the server mints the key (§5.2). There is also a reopen race. A reopen requested before write W2
and answered after it "replaces pages wholesale" (rule 5), so W2's optimistic state blinks back for one poll cycle.

**Fix (paste into §7.2 and §5.4).**
> Outcomes: `200` = landed; `409`/`400`/`429` = **did not land** (rollback); `503 slow`, a network error or a timeout
> on a write = **unknown** (no rollback: keep the optimistic state, show the `slow` text, mark the list dirty, reopen
> when the lane is idle). Every write carries a client `rid` (16 random base64url characters). `PhoneEditorApi`
> keeps the last 32 `rid → response` pairs per session. A repeated `rid` returns the stored response without running
> again, and a repeat of one still queued waits on the same deferred. The phone resends an unknown-outcome write once,
> with the same `rid`. Reopens carry the count of writes the phone has sent so far (`w`). A reopen response whose `w`
> is below the current count is dropped, and the reopen is reissued after the lane drains. Tests: JS
> `optimistic.test` (503 keeps state; 409 rolls back; stale reopen dropped); `PhoneEditorApiTest` (same `rid` twice →
> one `CreateGroup`).

### B5. The stop grace can kill the next session and can keep a socket bound in the background (U-S7)
**Evidence.** §5.6: "`stop()` for CHANNEL_EDITOR: `ending(…)`, then `stopNow()` after `EDITOR_STOP_GRACE_MS`
(`start()` meanwhile stops at once)". `stopNow()` acts on whatever session is current (`LanPhoneLink.kt:168-188`).
A delayed `stopNow()` therefore kills a backup or setup session started inside the 2 s window, unless it checks the
session identity the way `reportStatus` does (`if (session === s)`, `LanPhoneLink.kt:205`). In addition,
`PhoneSetupViewModel.close()` and the new `onActivityStop()` both call `phone.stop()`, so an ON_STOP would also
schedule a 2 s grace with the activity already stopped, possibly in a frozen process. That breaks U-S7, which says no
socket stays bound in the background.

**Fix (paste into §5.6).**
> `PhoneLink.stop(graceful: Boolean = false)` (additive, commit 0). Only the TV's **Stop phone editing** passes `true`.
> The graceful path captures `val s = session`, calls `api.editor.ending("stopped_on_tv")`, then
> `scope.launch { delay(EDITOR_STOP_GRACE_MS); if (session === s) stopNow() }`. Every other path is immediate: ON_STOP,
> `onActivityStop()`, `close()`, `start(other)`. Tests: `LanPhoneLinkEditorTest` graceful stop then `start(BACKUP)`
> within 1 s → the backup session is still WAITING after 3 s; ON_STOP → CLOSED synchronously.

---

## Should-fix

### S1. The idle clocks can be kept alive by any LAN host, and "activity" counts more than edits
`authorize()` and both `pair*()` calls run `noteRequest()` before any IP or cookie check (`PairingSession.kt:76, 88, 126`).
Any device that sends unauthenticated requests therefore resets the 20 min idle clock. §5.6 also defines
`noteActivity()` as "every `/api/ed/*` request", so page fetches and the reopens a TV-side refresh triggers keep the
"60 min without an edit" clock alive, which the UX text (§2.1 item 3, §12 Q4) does not promise.
**Fix.**
> When `pairedMaxMs != null` (CHANNEL_EDITOR), `lastRequestAtMs` moves only on an `Auth.OK` request from `pairedFrom`.
> `noteActivity()` is called only after a `200` from `POST /api/ed/write` or `POST /api/ed/playlist`. Test: requests
> from another IP for 25 min → EXPIRED at 20 min.

### S2. `withTimeout` inside `runBlocking` does not bound blocking database reads
The repository's reads run blocking SQLite steps inside `withContext(io)`. Cancellation cannot interrupt them, and
structured concurrency makes `withTimeout` wait for the child to finish. A slow `channels(All)` holds the worker until
the 15 s watchdog's 408 (`LanHttpServerImpl.kt:144-155`), not the promised 8 s 503.
**Fix.**
> Reads run as `val d = scope.async(io) { … }` in the link scope. The worker does
> `runBlocking { withTimeoutOrNull(EDITOR_READ_TIMEOUT_MS) { d.await() } } ?: return 503 slow`, and the read finishes
> in the background (its result is dropped). At most 2 such reads per session at a time (a semaphore; extra → 429
> `too_fast`).

### S3. A `SetNumber` clash leaks locked channel names
The clash query in `SetNumber` has no access filter (`ChannelEditorRepositoryImpl.kt:399-410`) and returns the
clashing channel's **name**, which the API puts in `clash?`. Under PHONE, sweeping numbers reveals locked channel
names.
**Fix.**
> Under PHONE, the clash lookup adds `AND NOT <LOCKED_OUT>` with the phone's access bound (via `LIST_FROM`'s joins),
> so a locked-out holder is never named. Better for v1: cut `setNumber` from the phone (see §Scope). Test in
> `PhoneOriginTest`.

### S4. `LanServerState` re-emits on every request, so the chip and AppRoot recompose every second
`LanPhoneLink` calls `publish()` after every handled request (`LanPhoneLink.kt:117`), and each publish builds a new
state with a new `lastRequestAtMs`. With the 1 s poll, `state` changes every second for as long as the session
lives. `PhoneEditorChip(state: LanServerState, …, nowMs, …)` (§8.3) passes that churn, plus a ticking clock, through
`AppRoot`. This works against the guide-scroll gate the design claims (§9: "chip recomposes only on state change").
**Fix.**
> `PhoneSetupViewModel.editorChip: StateFlow<EditorChip?>` = `phone.state.map { EditorChip(live, lastPhoneWriteAtMs) }.distinctUntilChanged()`.
> `AppRoot` takes `phoneChip: (@Composable () -> Unit)?` and the lambda collects that flow **inside** the chip. The
> chip's 5 s windows run on a `LaunchedEffect(lastPhoneWriteAtMs) { delay(5_000) }`, with no `nowMs` parameter.
> `ChannelsPagesImpl` bumps its version only on `distinctUntilChanged { phase, pairedFrom }`.

### S5. The version counter churns, and the phone's reopen storms hit the server's own 429
`changes()` is not narrowed to the playlist (`ChannelEditorRepositoryImpl.kt:228-230`) and debounces only 300 ms.
A refresh (about 40 batch commits) or any other playlist's activity bumps `version` many times. Each bump triggers a
phone reopen (rule 4), and `channels/open` is capped at 60/min (§5.2), so the phone gets a 429 during an ordinary
refresh.
**Fix.**
> Server: the version collector is `changes(pid).debounce(1_000)`. Phone: at most one reopen per 2 s, deferred while a
> drag is active **or** the list scrolled in the last 400 ms, and never more than 20/min. `too_fast` on an open is
> silent (retry after 3 s).

### S6. "Unreachable > 5 s → ended" ends sessions that are still alive; an IP change has no text
§2.2 shows "Editing has ended on the TV" after 5 s without an answer. A 10 s `slow` write, saturated sockets (B2, or a
hostile host holding 4) or a Wi-Fi blip all produce that silence. `403` (`OTHER_PHONE`, which is what the phone gets
after its address changes) is not mapped at all, and `app.js` treats 403 as the end (`app.js:107`).
**Fix.**
> Ended = `410`, or `401` from `/api/state`. Silence keeps the "network ×3" text and keeps polling. `403` on any editor
> call: "The TV now sees this phone at a different network address. On the TV, choose Stop phone editing, then open
> Edit on your phone and scan the new code."

### S7. `CreateGroup` freezes the provider group order, and `sort_index = -1` ties order differently in different queries
`CreateGroup` always runs `rewriteGroupOrder(splice(full, …))` (§3.4). That writes `custom_sort_index` for **every**
group, so from then on the provider's category reordering never shows, and the user was never told. Separately, the
"ties broken by `g.id`" claim holds only for `EditorQueries.GROUP_ORDER` (`EditorQueries.kt:77`) and
`GroupAdminDao.orderedKeys`. `GroupDao.groups` and `GroupDao.panelGroups` order by
`gp.custom_sort_index IS NULL, gp.custom_sort_index, g.sort_index` with **no** `g.id` (`GroupDao.kt:47, 66`). After
Sort › Provider order clears the custom indices (or after a restore), several custom groups at −1 sort in different
orders in the guide's Groups panel and in the editor.
**Fix (§3.1 and §3.4).**
> New custom row: `sort_index = (SELECT COALESCE(MIN(sort_index), 0) FROM channel_group WHERE playlist_id = ?1 AND kind = 0) - 1`
> (distinct and decreasing, so the newest leads under provider order with no tie). `CreateGroup` rewrites the order
> **only** when `beforeKey != null` or some group of the playlist already has a `custom_sort_index`. Otherwise the
> new negative `sort_index` already puts it first. `BackupRecord.CustomGroup` gains `sortIndex: Int` and restore
> writes it. Add `, g.id` to both `GroupDao` ORDER BYs (one-line change in WP-B).

### S8. The guide is left on a deleted or hidden group
If the guide's current source is a group the phone deletes or hides, `onSources` keeps it. Only a deleted playlist
moves the guide (`GuideStateMachineImpl.kt:2069-2074`). The lineup goes empty (`EMPTY_SOURCE`) and the label keeps the
old name (`refreshSourceLabel`, `:2667-2671`). The owner is watching while editing, so this case is now the normal
one.
**Fix.**
> In `onSources`, when the current source is a `GuideSource.Group` that is not in `entries` while its playlist's
> `All` is, call `applySource(All(pid), focusRowId = tunedRowId)`. Owner: WP-D (add `GuideStateMachineImpl.kt` to its
> file set). Test: `GuideStateMachineTest` group vanishes from Sources → All with the tuned row focused.

### S9. The `DeleteGroups` lowering check has no case for a member whose provider group is gone
For each member, §3.4 calls `groupLockFacts(pid, providerKey)`. When a moved channel's provider group was purged,
`targetInfo.providerKey` is null (`EditorQueries.kt:294`). The design does not say what happens then.
**Fix.**
> `providerKey == null` → evaluate `lockedIn(null, false)` (ungrouped: own lock only). For PHONE, a refused delete
> answers `refused_locked_members`, text: "Some channels in this group are locked. Delete it on the TV after entering
> the PIN, or move those channels out first."

### S10. The parental texts are wrong for the default no-PIN state
`ParentalPolicy.autoLockAdult` defaults to `true` (`ParentalContracts.kt:26`), so a user who never set a PIN is
FILTERED_NO_PIN, and `PhoneEditorAccess.of` gives LOCKED_AUTO. Every adult-flagged group (the name rule matches
`\badult\b`, so "Adult Swim" counts) disappears from the phone, and the text says "after entering the PIN" when no
PIN exists.
**Fix.**
> `/api/ed/*` answers carry `pinSet`. Texts: with a PIN, the current wording. Without one: "Groups marked 18+ are
> only edited on the TV (Settings › Channels and groups)." The `lockedOut` note row follows the same split.

### S11. Commit 0 leaves out contracts the WPs need to compile
- WP-B's `PhoneLinkImpl` passes `editorFactory` to `LanPhoneLink`, but that constructor parameter is WP-A's (§11).
  → Commit 0 adds `LanPhoneLink(…, editorFactory: PhoneEditorFactory? = null)` (stored, unused) and
  `PhoneApi(…, editor: PhoneEditorHandler? = null)`.
- `PhoneScreenModel.act(…, editorPaired)` and `PhoneScreenEffect.LEAVE_KEEP` (B1); `PhoneLink.stop(graceful)` (B5).
- `PhoneSetupViewModel.leaveScreen/stopEditor/onActivityStop/editorLive/editorChip` are WP-D-internal; fine as long
  as WP-D owns both sides, which it does.
- An owner for `GuideStateMachineImpl.kt` (S8) and for `GroupDao.kt` (S7, give it to WP-B).
- Commit 0 should also fix the wire: the handle format (B3) and the `rid` field (B4), so that WP-A and WP-C build
  against the same `mock-server.mjs`.

### S12. CSP rules for the JS are unstated, and the `app.js` guard crashes
The design checks `style=` only in HTML (§10.2). Under `style-src 'self'`, CSSOM writes are allowed
(`el.style.transform = …`, `el.style.height = …`). A `style` attribute is blocked, and so is one created through
`setAttribute('style', …)` or through `innerHTML` / `insertAdjacentHTML` markup. A row template string with
`style="transform:…"` would fail silently and stack every row at the top. Separately, `TABS.CHANNEL_EDITOR: []` is
not a guard: `buildTabs` ends in `selectTab(TABS[purpose][0][0])` (`app.js:135`), which throws on an empty array.
**Fix.**
> §7.3: "Row position and spacer height are set only through CSSOM (`node.style.transform`, `spacer.style.height`).
> Rows are built with `createElement` + `textContent`, never `innerHTML`." `PhoneAssetsTest` also fails on
> `setAttribute('style'`, `.innerHTML`, `insertAdjacentHTML`, `style="` in any `.js`. In `app.js`, drop the TABS
> entry and use `if (s.purpose === 'CHANNEL_EDITOR') { location.replace('/app'); return; }`.

### S13. The prefs-signature cost gets one more subscriber
Every `channel_prefs` write re-hashes the whole `PREFS_SIGNATURE_SELECT` (`GuideQueries.kt:513-533`), once per
subscriber: guide lineup, sources and row content (three `trigger()` calls, `GuideLibraryImpl.kt:236-244`), the TV
editor's `changes()`, and now the phone's version collector. Dense rewrites materialise a row for every member of
every group touched, so after a few phone reorders the scan approaches 50,000 rows, and it runs about 4 times per
phone write while video decodes.
**Fix.**
> Gate (§9): "Phone edit latency" runs with ≥ 40,000 materialised `channel_prefs` rows and measures main-thread and
> io-thread time per phone write. If one signature scan is > 25 ms on the Fire TV Stick 4K, share it: one
> `prefsSignatureFlow` in `GuideQueries`, `shareIn(appScope, WhileSubscribed(5_000), replay = 1)`, used by all
> subscribers.

### S14. A custom group that matches a hide rule disappears at the next refresh
`rule_hidden` is set "at the next pass" (§3.2). The user creates "Sports picks", fills it, and the next refresh hides
it with no feedback.
**Fix.**
> `CreateGroup` and `RenameGroup`(custom) run the group half of `RuleHiddenPass` for that row inside the write. The
> answer carries `ruleHidden: true`, and the phone shows: "This name matches the hide rule "{pattern}", so the group
> is hidden on the TV."

### S15. The backup plumbing reaches the editor session
`PhoneSetupViewModel.open` always calls `backupFlow.attach(purpose)`, which deletes `outDir` and subscribes to
submissions (`BackupPagesImpl.kt:443-456`). `LanPhoneLink.start` hands carried `pendingOffers` to any new session
(`LanPhoneLink.kt:96, 151`). `/api/download/*` and `/api/upload` are gated but not `onlyFor` (`PhoneApi.kt:126-127`).
A backup export that finished just before the editor started is therefore downloadable from the editor phone.
**Fix.**
> For CHANNEL_EDITOR: no `backupFlow.attach`. `start()` deletes carried offers instead of passing them on.
> `/api/download/*` → `onlyFor(BACKUP_DOWNLOAD, LOGS_DOWNLOAD)`.

### S16. Tests and gates are missing
Add:
- `PhoneScreenModelTest`/`PhoneSetupHostTest` for B1.
- `LanPhoneLinkEditorTest` for B5 and S1.
- The M3U 500-key body test and the handle tests (B3).
- The `rid` dedupe test (B4).
- `PhoneOriginTest` clash (S3).
- `GroupDao` order with three custom groups after Sort › Provider order (S7).
- `RuleHiddenPass` on create (S14).
- `RoomMergeSink`: a custom group never gets `missing_since` across refreshes of an M3U playlist **and** of an Xtream
  one.
- `ProviderGroupJoinGuardTest` still green with the new queries.
- The asset-count and JS-CSP checks (B2, S12).
- The smoke build and `./gradlew lintAll` at the end of each WP.
- A device check that the editor page loads cold 10 times in a row on iOS Safari and on Android Chrome with no missing
  asset.

### S17. iOS 15 has no `overscroll-behavior`
The design targets "iOS Safari 15+" (§7.4) and relies on `overscroll-behavior: contain` (§7.3), which Safari supports
from 16. On 15, a fling at the list's end scrolls the page, and the sticky header moves.
**Fix.**
> The body does not scroll: `html,body{height:100%;overflow:hidden}`, and the layout is a column flex with `#list`
> as the only scroller (`flex:1; overflow-y:auto; -webkit-overflow-scrolling:touch`). Either raise the floor to
> iOS 16, or keep 15 and accept this layout. Both work, but the doc must say which.

---

## Nits
- **N1.** `groupFacts` binds the raw `ParentalAccess.ordinal` (the `GroupDao` convention), while `groupLockedOut` and
  the list queries use `EditorQueries.accessOrdinal` (`EditorQueries.kt:36-40`). The two agree for the two phone
  accesses but disagree for FILTERED_NO_PIN. Use `accessOrdinal` and the `groupLockedOut` predicate, so that one
  repository has one convention.
- **N2.** `anchorIndex`: when `afterKey` is absent but `beforeKey` is present, fall back to `beforeKey` instead of
  answering GONE. This removes a reload when a neighbour left.
- **N3.** In TV editor move mode, if the phone reorders the same list, the TV's commit applies a stale `toIndex`
  (`ChannelEditorMachineImpl.kt:778-782`; move mode is cancelled only on a count change, `:1075`). This is harmless
  but surprising. Document it for v1. For v1.1, the TV commits through `PlaceChannels`/`PlaceGroups` too.
- **N4.** `open()` treats a different `browse` (another playlist chosen on the TV) as a new session. For
  CHANNEL_EDITOR, leave `browse` out of the identity check, since the phone has its own picker.
- **N5.** A custom group can have the same name as a provider group, so two "News" appear. Add a soft warning on the
  phone ("A group with this name already exists").
- **N6.** Update the KDoc of `ChannelGroupEntity` ("Refresh-owned") to "refresh-owned, except `custom = 1` rows
  (user data, m6-phone-editor)".
- **N7.** `.brand` is styled in `app.css:6`. Remove it along with the `<p class="brand">` swap.
- **N8.** In the chip's FULL logic ("5 s after each write and after entering FULL"), drop FULL from v1 and show the
  chip in GUIDE/SEARCH/SETTINGS only. The Settings row already shows "Connected".
- **N9.** The `GET /api/ed/groups/names` cap of 500 per page and `EDITOR_GROUPS_MAX` 5,000 are fine. Say in the
  picker what happens past 5,000 ("Search to find more groups").
- **N10.** `editorLive` keeps the screen on while the guide sits idle for up to 60 min (OLED panels). This is
  acceptable; mention it next to `settingsKeepOn`.

---

## What I verified and found sound
- The `RoomMergeSink.updateGroups` unseen scan is the only refresh path that marks groups missing, and the purge
  needs `missing_since`. The `custom = 0` guard on the scan alone is sufficient; the two extra guards are harmless.
  `begin()`'s upsert and `groupIds` map are unaffected (`RoomMergeSink.kt:89-103, 269`).
- `dropDanglingGroup`: real, and the `AND custom = 0` fix is right. The export order (`custom_group` before
  `group_pref` before `channel_pref`, `BackupExporter.kt:106-115`) is what makes restore see the group before its
  members.
- Restore while locked lowers nothing new: restores are refused under `refusesLowering()`
  (`ParentalSessionImpl.kt:306-310` KDoc).
- The effective-group join, `groupMembersSql` half 2 for a custom group (half 1 yields nothing), `ALL_ORDER`, panel
  counts, `TuneGuardImpl`, the TV editor's `groupKeys` and the Move-to picker all pick up custom rows with no reader
  change. Group-review guards (`PlaylistSettingsRepository.kt:305`, `SourceSetupImpl.kt:236`) are needed and correct.
- "Live": the lineup, sources and row content all trigger on the prefs signature (`GuideLibraryImpl.kt:218, 236-244`),
  so moves, hides, renames and numbers reach the guide. The TV editor reloads on `Changed`. Group renames reach the
  guide's source label through `refreshSourceLabel`.
- Under PHONE access, `visibleKeys` and `listSql` exclude locked-out rows, and the "keep slots" splice from
  `ReorderChannels` carries over to `PlaceChannels` correctly (`ChannelEditorRepositoryImpl.kt:299-311`). Hidden,
  missing and moved-in members keep their slots.
- `PhoneEditorAccess` never yields FILTERED_NO_PIN or OPEN, so the unlocked-TV case is closed for listing. With the
  lowering check forced on, it is closed for writes too, subject to B3's GONE mapping and S3.
- The chip as a sibling after `HoleChrome` inside the key-sink `Box` respects the root-tree rule (`AppRoot.kt`
  root-tree KDoc).

---

## Scope
- **Missed or cut without saying:** "the full playlist editable". Locked and 18+ groups never appear on the phone,
  even with the TV unlocked. This is right for safety, but the owner should hear it as a question (Q6 below), not
  find it.
- **Over-built for v1 (cut):**
  - `setNumber` on the phone. The owner did not ask for it, and it brings the S3 leak and the clash UI.
  - AllOf + `except` selection in **All** and **Find**. Keep AllOf for a group view ("select all in this group →
    Move to…" is the real merge use case); All/Find select by handles ≤ 500.
  - The FULL-mode chip timing (N8).
  - The ArrowUp/Down grip keyboard mode with its 600 ms debounce. The ⋯ Move up/down/top/bottom/position menu
    already covers accessibility.
- **Keep:** rename (cheap; group rename is part of "custom groups"), the groups `show hidden` filter, delete custom
  group.

---

## Rulings on the proposal's open questions (§12)
1. **Where a new group appears:** at the top, as the default. Implement it with S7, so that creating a group does not
   freeze the provider order.
2. **Auto-leave after pairing:** no. *Keep watching* is focused, and B1 makes BACK safe.
3. **Create/delete on the TV editor:** phone only in v1. The TV shows the "Custom" chip, and Reset on a custom group
   must keep its name (it does: the name lives in `channel_group.name`).
4. **Session limits:** 4 h cap, 20 min without the phone, and 60 min without an **edit**. Per S1, an edit is a 200 on
   a write, and the clocks count only the paired phone's authorised requests.
5. **Logos:** off in v1. A v1.1 cached-thumbnail endpoint is fine, under the B2 socket budget (one at a time, lazy).
6. **(New, for the owner):** "Locked and 18+ groups are not shown on the phone, even while the TV is unlocked; change
   them on the TV." Recommend yes.

## Rulings on the objections (§13)
1. **Origin on `write`:** accepted. Strictness in the repository is the right layer. Add B3's GONE mapping and S3.
2. **Anchor writes:** accepted (plus N2).
3. **No streaming writer:** accepted. Bounded pages meet the intent, and `LanHttpServerImpl` stays as it is.
4. **Two idle clocks:** accepted with S1's definitions.
5. **No TV editor hint:** accepted. The Settings row value and the chip suffice.
6. **`browse` reuse:** accepted (fewer files), with the KDoc in commit 0 item 1 and N4. A dedicated field is not
   worth 4 files.
7. **U-S7 exception:** accepted for CHANNEL_EDITOR only, on the condition that B5 (immediate stop on ON_STOP), S1
   (hostile hosts cannot extend the idle clock) and S15 (no backup offers in the session) land. Record it in
   `docs/decisions/2026-11-xx-phone-editor.md`, with U-S7 named as amended.
