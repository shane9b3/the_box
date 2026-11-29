# M6 — Channel editor on the phone (design)

Status: **revised 2026-11-29** after the adversarial review (`docs/review/2026-11-29-phone-editor-design-review.md`,
approve with fixes) and the lead's rulings; decision note `docs/decisions/2026-11-29-phone-editor.md`. Code
references are `file:line` at `main` = `d8725b32`; "(unverified)" marks what I could not check. Changelog: §15.

Owner request (verbatim): "I would like to add the channel editor to the html phone part, where we can scan a qr and
then have the full playlist editable on a phone so it is easier to do and also watch a channel on the tv while we do
it, while changing it updates live on the app, we should be able to hide groups, add custom groups move channels to
custom or other groups, we should have a drag handle to move channel orders same for groups. i would also like the all
the htrml pages to be themed more like the app and add a logo in the upper left"

---

## 1. Summary

- New `PhonePurpose.CHANNEL_EDITOR`. The TV shows the usual QR + code; once a phone pairs, the **session outlives the QR
  screen** (scoped exception to U-S7, §5.6): the owner goes back to watching while the phone edits. ON_STOP (Home,
  standby) ends it at once; so do Stop on the TV, 20 min without the paired phone, 60 min without an edit, and 4 h.
- The phone page edits one playlist (picker when there are several): groups (show/hide, drag reorder, rename, new
  custom group, delete custom group, "show hidden groups" filter) → a group's channels (drag reorder, show/hide,
  multi-select Hide / Show / Move to group… with "New group…", select all in this group, rename), plus All channels and
  search.
- Every phone edit is one `ChannelEditorRepository.write(…, WriteOrigin.PHONE)`; the TV guide, the Groups panel and
  the TV editor already re-query on those tables (≈ 0.5–1.5 s). The phone learns about TV-side changes through a
  `version` counter on the existing 1 s `/api/state` poll. No WebSocket, no long-poll.
- **Custom groups** are `channel_group` rows with `custom = 1` and a `u:` key, so every reader sees them unchanged; the
  refresh purge skips them; backup carries a `custom_group` record.
- The wire never carries stable keys: rows are addressed by per-session HMAC **handles**; writes carry a client `rid`
  and are idempotent. Lists are server-side snapshots, paged; the phone list is a virtual list.
- Parental: with a PIN set the phone always acts as a locked session; with no PIN it uses the same access as a TV
  session without a PIN (§3.6). The phone never locks, unlocks, resets, favourites or numbers.
- All phone pages move to the app's dark look with the wordmark top-left (inline SVG); every existing element id stays.

### Non-goals (v1)
Channel logos (§7.7); PIN entry on the phone; lock, favourite, Reset, Sort, hide rules, channel numbers on the phone;
select-all in All / Find; a keyboard grip mode (the ⋯ move menu is the accessible fallback); the chip over full-screen
playback; creating or deleting custom groups on the TV editor (it shows them and can move channels into them); two
phones at once; undo; radio groups (stored as LIVE, `ChannelGroupEntity.kt:9`).

---

## 2. UX flow

### 2.1 TV
1. **Entry point.** Settings › Channels and groups: row **"Edit on your phone"** right after "Channel editor"
   (`ChannelsRows.kt:168`), value "Scan a code, then edit on your phone" / "Connected · 192.168.1.23" while live. Opens
   `SettingsRoute.PhoneSetup(purpose = CHANNEL_EDITOR, playlistId = pid)` for the playlist the page's chooser selects.
2. **QR screen, waiting** (existing layout, `PhoneSetupScreen.kt:110-134`): title "Edit channels on your phone",
   status "Waiting for your phone…", line "One phone at a time. You can keep watching while you edit."
3. **QR screen, connected** (purpose CHANNEL_EDITOR, phase PAIRED/RECEIVED): QR and code stay (the same phone can
   re-pair from the same IP, `PairingSession.kt:77-85`); the right column shows "Connected: {ip}", "Changes you make on
   the phone show on the TV straight away.", buttons **Keep watching** (focused) and **Stop phone editing**; footer
   "Editing ends after 4 hours, or after 20 minutes without the phone."
   - OK on Keep watching → `leaveToGuide()` (`SettingsPages.kt:87`); session stays.
   - **BACK → pops the page; session stays** (`LEAVE_KEEP`, §8.2).
   - OK on Stop → graceful stop (§5.6), page pops, toast "Phone editing stopped."
   - No timed auto-leave (lead default).
4. **Re-opening the row while live** shows the connected variant (no new code; the route's `playlistId` is ignored for
   a live session — the phone has its own picker).
5. **Failure texts**: existing `backup_phone_fail_*`; EXPIRED for this purpose: "Phone editing ended: the phone was
   away for 20 minutes, or 4 hours passed. Open Edit on your phone again and scan the new code."
6. **Chip** "Phone editing" (§8.3) in every mode except while the video hole is FULL and while the PhoneSetup route is
   shown. Never over full-screen playback.
7. **Another phone task** started while live replaces the session immediately (one server, `LanPhoneLink.kt:97-100`).

### 2.2 Phone
Header: inline wordmark (left, 28 px high), playlist `<select>` when ≥ 2 playlists, status dot. Tabs **Groups** ·
**All channels**; a search field above the list (≥ 1 character shows the Find list; clearing returns).

| View | Rows | Toolbar / actions |
|---|---|---|
| Groups | grip · name (+ "Custom" chip, + "18+" chip when no PIN and adult) · "123 channels · 4 hidden" · Shown/Hidden switch · ⋯ | "Show hidden groups" switch · **New group** |
| Group | grip · name (+ "from News" when moved in) · switch · ⋯ | ← back · filter All/Shown/Hidden · **Select** |
| All / Find | name · group name · switch · ⋯ (no grip) | filter · **Select** (explicit ticks only) |
| Select mode | checkbox replaces grip | Hide · Show · Move to… · (group view only) Select all · Done |

Row ⋯ menu: channel — Rename…, Move to group…, and in a group view Move up / down / to top / to bottom / to
position…; group — Rename…, Move up / down / top / bottom / position…, Delete group (custom only, confirm: "Delete
"Sports picks"? Its 12 channels go back to their original groups."). Move to group… is a bottom sheet: search field +
groups (locked-out ones never listed) with **New group…** first; past 5,000 groups: "Only the first 5,000 groups are
listed. Rename or hide the others on the TV." Creating or renaming to a name another group has shows a soft warning
"A group named "News" already exists." (non-blocking; checked against the loaded names).

Note rows (from `pinSet` in every answer, §5.2): `lockedOut > 0` with a PIN: "{n} locked channels are not shown on
your phone. Change them on the TV after entering the PIN." (Without a PIN nothing is locked out, §3.6.) Group views
only (fix pass 2026-11-29, code review K3): `channels/open` answers `lockedOut: 0` for `find` (the count follows the
query, so it would spell out a locked name one character at a time) and for `all` (it would size the locked-out groups
the groups list leaves out without a word). Rule-hidden
rows show the switch disabled; tapping says "Hidden by the hide rule "{pattern}". Change it on the TV: Settings ›
Channels and groups › Hide rules."

| Case | Text (reason + next step) |
|---|---|
| Empty group | "No channels in this group yet. Use Move to group… in another group or in All channels." |
| No match | "No channels match "{q}". Check the spelling or search a shorter part of the name." |
| No playlist | "This TV has no playlist yet. Add one on the TV first, then scan the code again." |
| `gone` | "That item changed on the TV or left the playlist. The list has been reloaded; try again." |
| `refused` (PIN set) | "Locked channels and groups can only be changed on the TV, after entering the PIN." |
| `refused` (no PIN) | "This change can only be made on the TV." |
| `refused_locked_members` | "Some channels in this group are locked. Delete it on the TV after entering the PIN, or move those channels out first." |
| `busy` | "The TV was busy saving. Try again." |
| `storage` | "The TV could not save this change. Try again; if it keeps failing, restart the app on the TV." |
| `too_fast` / `queue_full` | "Too many changes at once. Wait a moment, then try again." |
| unknown outcome (`slow`, network, timeout on a write) | "The TV is taking a while to save. The list updates when it is done." |
| `bad_name` | "Enter a group name (1 to 80 characters)." |
| `ruleHidden` on create/rename | "This name matches the hide rule "{pattern}", so the group is hidden on the TV." |
| network ×3 (polling continues) | "The TV did not answer. Check that this phone is on the same Wi-Fi as the TV, then try again." |
| `403` on any editor call | "The TV now sees this phone at a different network address. On the TV, choose Stop phone editing, then open Edit on your phone and scan the new code." |
| `410` or `401` from `/api/state` | "Editing has ended on the TV. To continue, open Settings › Channels and groups › Edit on your phone on the TV and scan the new code." |
| `410` with `why = stopped_on_tv` | "Editing was stopped on the TV. Open Edit on your phone there to start again." |

Silence alone never means "ended": the page keeps polling and shows the network text.

---

## 3. Data

### 3.1 Custom groups: schema (library.db v6 → v7)
`LibraryDatabase.VERSION = 6` (`LibraryDatabase.kt:120`); migrations at `Migrations.kt:111`. New `MIGRATION_6_7`:
```sql
ALTER TABLE channel_group ADD COLUMN custom INTEGER NOT NULL DEFAULT 0;
```
`ChannelGroupEntity` gains `@ColumnInfo(name = "custom", defaultValue = "0") val custom: Boolean = false`; KDoc:
"Refresh-owned, except `custom = 1` rows (user data, m6-phone-editor)"; `groupKey` adds `"u:<16 base32>"`. Export
`data/schemas/…/7.json`; `Migrations.ALL += MIGRATION_6_7` (renumber if another branch takes v7 first).

A custom row: `kind = 0`, `group_key = GroupKeys.newCustom(…)` = `"u:"` + base32(10 random bytes), `name` = the user's
name (`group_prefs.custom_name` stays NULL), `is_adult = 0`, `missing_since = NULL`, `custom = 1`, and (S7)
```sql
sort_index = (SELECT COALESCE(MIN(sort_index), 0) FROM channel_group WHERE playlist_id = ?1 AND kind = 0) - 1
```
— distinct and decreasing, so under provider order the newest custom group leads with no tie. `u:` cannot collide:
provider keys come only from `GroupKeys.groupKey` (`xcat:` / `g:`, `GroupKeys.kt:12-22`). Ordering, hiding and TV
locks use `group_prefs` as for any group. Membership is `channel_prefs.custom_group_key` (the v5 real move,
`ChannelDao.kt:257-260`); `GuideQueries.groupMembersSql` half 2 lists moved-in members (`GuideQueries.kt:594-597`).
Delete = members fall back (the join already falls back when `gt` is absent, `ChannelDao.kt:259`; delete also clears
the keys).

### 3.2 Readers and writers touched (all WP-B unless noted)

| Place | Change |
|---|---|
| `RoomMergeSink.updateGroups` (`RoomMergeSink.kt:234-258`) | unseen scan `… AND custom = 0` (sufficient); the `channel_prefs` clear and the `DELETE` also get `AND custom = 0` (defensive) |
| `GroupDao.groups` / `panelGroups` (`GroupDao.kt:47, 66`) | ORDER BY gains `, g.id` (S7) |
| `PlaylistSettingsRepository.groups` (`:300-310`), `SourceSetupImpl.applyGroupsReview` (`:236`) | `AND custom = 0` (the review is about provider groups) |
| `BackupRestorer.dropDanglingGroup` (`:420-428`) | the "has LIVE groups" count → `… AND custom = 0` (else a fresh restore drops moves into provider groups that arrive at first refresh) |
| `BackupRestorer.clearUserRows` (`:430`) | REPLACE also `DELETE FROM channel_group WHERE playlist_id = ? AND custom = 1` |
| `BackupExporter` / `BackupRestorer` | `custom_group` record (§3.5) |
| `RuleHiddenPass` | new `fun groupRule(conn, playlistId, name): String?` (the first enabled group-name rule pattern matching `name`, same bounded matcher), used by CreateGroup / RenameGroup(custom) (S14) |
| `ChannelEditorRepositoryImpl.groupRows` (`:89-130`) | select `g.custom` → `EditorGroupRow.custom`; custom rows: `providerName = name`, `renamed = false` |
| `GuideStateMachineImpl.onSources` (`:2062-2075`) — **WP-D** | current source a `GuideSource.Group` absent from `entries` while its playlist's `All` is present → `applySource(All(pid))` with the tuned row focused (S8) |
| unchanged (verified by the review) | effective join, `groupKeys`, panel counts, `TuneGuardImpl`, `GroupAdminDao`, `buildSources` (a 0-channel group is skipped, `GuideLibraryImpl.kt:102-103`: an empty custom group joins the TV Groups panel with its first channel) |

TV editor (WP-D): a "Custom" chip on custom rows. Hide, Lock, Rename (custom → `channel_group.name`), Reorder, Sort,
Reset (clears `group_prefs`; the name stays) and Move to group (the picker comes from `groupKeys`) keep working.
Known v1 quirk (N3): while the TV editor is in move mode, a phone reorder of the same list makes the TV's commit use a
stale `toIndex` (`ChannelEditorMachineImpl.kt:778-782`); harmless; v1.1 moves the TV to anchor writes too.

### 3.3 Contracts (commit 0)
```kotlin
// core/editor/ChannelEditorContracts.kt
data class EditorGroupRow(/* existing fields */ …, val custom: Boolean = false)
enum class WriteOrigin { TV, PHONE }
/** A non-missing LIVE group in the user's order; [lockedOut] = not listed under the access asked for. */
data class GroupFact(val groupKey: String, val name: String, val custom: Boolean, val hidden: Boolean, val lockedOut: Boolean)
sealed interface EditorWrite {
    // … existing cases unchanged …
    /** Custom group [groupKey] (GroupKeys.newCustom, caller-made) named [name], right before [beforeKey] (null = first). */
    data class CreateGroup(override val playlistId: Long, val groupKey: String, val name: String, val beforeKey: String? = null) : EditorWrite
    /** Deletes custom groups; members return to their provider groups. Non-custom keys are ignored. */
    data class DeleteGroups(override val playlistId: Long, val keys: Set<String>) : EditorWrite
    /** Anchor reorder in [groupKey]: [block] right after [afterKey], else right before [beforeKey], both null = end. */
    data class PlaceChannels(override val playlistId: Long, val groupKey: String, val block: List<String>, val afterKey: String?, val beforeKey: String?) : EditorWrite
    /** The same over every non-missing group (hidden and locked-out groups keep their slots). */
    data class PlaceGroups(override val playlistId: Long, val block: List<String>, val afterKey: String?, val beforeKey: String?) : EditorWrite
}
// WriteResult.Done gains `val ruleHidden: String? = null` (the matching rule pattern after Create/RenameGroup), additive.

// core/editor/ChannelEditorRepository.kt
suspend fun groupFacts(playlistId: Long, access: ParentalAccess): List<GroupFact>
suspend fun write(write: EditorWrite, access: ParentalAccess): WriteResult = write(write, access, WriteOrigin.TV)
suspend fun write(write: EditorWrite, access: ParentalAccess, origin: WriteOrigin): WriteResult

// core/editor/EditorMoves.kt — insertion index into [rest] (the list without the block); null when no anchor is in rest
fun anchorIndex(rest: List<String>, afterKey: String?, beforeKey: String?): Int?
// after present in rest → indexOf(after) + 1; else before present → indexOf(before); else both null → rest.size;
// else (named anchors all absent) → null. (N2: an absent afterKey falls back to beforeKey.)
```
Why anchors: the phone's lists leave out locked-out rows and may be stale; an anchor resolves inside the write's own
transaction. The TV keeps `ReorderChannels` / `ReorderGroups`.

### 3.4 Writes (WP-B, `ChannelEditorRepositoryImpl.run`, one `writeTransaction` each)
**PHONE rules** (`origin == PHONE`), with `locked = access in {LOCKED_AUTO, LOCKED_MANUAL_ONLY}` (a PIN is set, §3.6):
- REFUSED, always: LockChannels, LockGroups, ResetChannels, ResetGroups, Favorite, SetNumber, SortChannels, SortGroups,
  ReorderChannels, ReorderGroups (the phone uses Place*).
- Lowering refused when `locked` (whatever `refusesLowering()` says; with no PIN the TV rule applies, which is false).
- Channel Keys targets drop rows locked out under `access` (`resolveKeys(…, dropLockedOut = true)`: the Keys branch
  adds `AND NOT <LOCKED_OUT>`; rebind its parameters — today `?1` is the playlist id there, `EditorQueries.kt:213`).
- Group keys locked out under `access` are dropped from every group target; a locked-out destination, anchor or Place
  group → **GONE, never REFUSED** (B3: no lock oracle). With no PIN nothing is locked out (`accessOrdinal` = 0).
- **CreateGroup**: `GroupKeys.isCustom(groupKey)` and `GroupNames.clean(name) != null`, else REFUSED (the API checks
  first and answers 400); GONE when the playlist is gone. Insert (§3.1 values); rewrite the group order **only if**
  `beforeKey != null` or any `group_prefs.custom_sort_index` of the playlist is non-NULL: `full = groupKeys(pid)`,
  `rest = full − key`, `i = anchorIndex(rest, null, beforeKey) ?: 0`, `rewriteGroupOrder(splice(full, [key], i))`.
  Otherwise the negative `sort_index` already puts it first and the provider order stays unfrozen (S7). Then
  `p = RuleHiddenPass.groupRule(this, pid, name)`; when non-null `UPDATE channel_group SET rule_hidden = 1 …`;
  `Done(1, ruleHidden = p)`. A unique-index conflict → STORAGE (the API retries once with a new key).
- **DeleteGroups**: `keys = SELECT group_key FROM channel_group WHERE playlist_id = ?1 AND kind = 0 AND custom = 1 AND
  group_key IN (…)` minus locked-out under PHONE; empty → GONE. When lowering is refused: members =
  `SELECT stable_key FROM channel_prefs WHERE playlist_id = ?1 AND custom_group_key IN (…)`, `targetInfo(members)`;
  per member `facts = providerKey?.let { groupLockFacts(pid, it) }` and `providerKey == null` (purged provider group) →
  `lockedIn(null, false)` (S9); any `lockedNow && !lockedIn(facts)` → REFUSED (API code `refused_locked_members`).
  ```sql
  UPDATE channel_prefs SET custom_group_key = NULL, custom_sort_index = NULL, updated_at = ?2
   WHERE playlist_id = ?1 AND custom_group_key IN (…);
  DELETE FROM group_prefs   WHERE playlist_id = ?1 AND kind = 0 AND group_key IN (…);
  DELETE FROM channel_group WHERE playlist_id = ?1 AND kind = 0 AND custom = 1 AND group_key IN (…);
  ```
- **RenameGroup on a custom key**: `GroupNames.clean`; null → `Done(0)`; else `UPDATE channel_group SET name = ? …
  AND custom = 1`, `UPDATE group_prefs SET custom_name = NULL …`, rule check as CreateGroup → `Done(1, ruleHidden = p)`.
- **PlaceChannels**: group locked out → GONE. `visible = visibleKeys(pid, groupKey, access)` (`:540`), block ∩
  visible (empty → GONE), `rest = visible − block`, `i = anchorIndex(rest, after, before) ?: GONE`, then the
  ReorderChannels body (`:300-311`) factored as `reorderVisible(conn, pid, groupKey, visible, block, i)`.
- **PlaceGroups**: `full = groupKeys(pid)`, block minus locked-out, `rest = full − block`, anchors resolved in `rest`
  (anchors that are locked out are treated as absent), `rewriteGroupOrder(splice(full, block, i))`.
- **groupFacts** (N1: the `accessOrdinal` convention and the `groupLockedOut` predicate):
  ```sql
  SELECT g.group_key, COALESCE(gp.custom_name, g.name), g.custom,
         (COALESCE(gp.hidden, 0) = 1 OR g.rule_hidden = 1),
         (?2 != 0 AND COALESCE(gp.locked, CASE WHEN ?2 IN (1, 3) THEN g.is_adult ELSE 0 END, 0) != 0)
  FROM channel_group g LEFT JOIN group_prefs gp ON gp.playlist_id = g.playlist_id AND gp.kind = g.kind AND gp.group_key = g.group_key
  WHERE g.playlist_id = ?1 AND g.kind = 0 AND g.missing_since IS NULL ORDER BY <EditorQueries.GROUP_ORDER> LIMIT 5000
  ```
  `?2 = EditorQueries.accessOrdinal(access)`.

### 3.5 Backup and restore
- Commit 0: `@Serializable @SerialName("custom_group") data class CustomGroup(val playlistUid: String, val groupKey:
  String, val name: String, val sortIndex: Int) : BackupRecord`; `"custom_group"` in `KNOWN_RECORD_TYPES`
  (`BackupFormat.kt:37`). Older apps skip it (`BackupCodec.kt:132`).
- Export before the `group_pref` stream (`BackupExporter.kt:105`): `SELECT playlist_id, group_key, name, sort_index
  FROM channel_group WHERE kind = 0 AND custom = 1 ORDER BY playlist_id, id`; header count `custom_groups`.
- Restore pass 3: `INSERT INTO channel_group(playlist_id, kind, group_key, name, sort_index, is_adult, custom) VALUES
  (?, 0, ?, ?, ?, 0, 1) ON CONFLICT(playlist_id, kind, group_key) DO UPDATE SET name = excluded.name, sort_index =
  excluded.sort_index WHERE channel_group.custom = 1`; a non-`u:` key is skipped (counted as a problem).

### 3.6 Parental access of a phone session (`core/phoneeditor/PhoneEditorAccess.kt`, commit 0)
Lead ruling S10: a PIN set → always locked; no PIN → the access a TV session without a PIN has
(`ParentalState.access`, `ParentalContracts.kt:50-56`): `FILTERED_NO_PIN` when auto-lock is on (the default) or the PIN
was lost to a key reset, else `OPEN`.
```kotlin
object PhoneEditorAccess {
    fun of(state: ParentalState): ParentalAccess = when {
        state.pinSet -> if (state.policy.autoLockAdult) ParentalAccess.LOCKED_AUTO else ParentalAccess.LOCKED_MANUAL_ONLY
        else -> state.access   // FILTERED_NO_PIN or OPEN: exactly the TV's no-PIN access
    }
}
```
Safety check: with no PIN, `FILTERED_NO_PIN` maps to `accessOrdinal` 0 (`EditorQueries.kt:36-40`), the TV editor
lists 18+ groups with the amber chip (U-S11) and `refusesLowering()` is false (`ParentalSessionImpl.kt:310`): the TV
already lets anyone with the remote edit everything, so the phone exposes nothing new. The phone still cannot lock or
unlock. The access is read per request and per write *when it runs*; a change of `ParentalState.queryKey` bumps the
editor `version` (the phone reopens; a PIN set mid-session immediately hides locked rows, and their handles answer
GONE). Answers carry `pinSet` so texts never mention a PIN that does not exist.

---

## 4. "Live": what updates when (verified)

| Change → consumer | Mechanism | Latency |
|---|---|---|
| phone write → TV guide lineup | `GuideLibraryImpl.lineup` on `LINEUP_TABLES` + prefs signature (`GuideLibraryImpl.kt:118-131, 236-244`; `PREFS_SIGNATURE_SELECT` covers hidden, custom_sort_index, custom_group_key, custom_name, `GuideQueries.kt:513-517`), spaced 500 ms | ≈ 0.5–1 s |
| phone write → TV Groups panel | `sources()` on `SOURCE_TABLES` (`:78-83`) | ≈ 0.5–1 s |
| phone write → TV editor | `changes()` 300 ms debounce → `ChannelEditorEvent.Changed` (`ChannelEditorViewModel.kt:157`) | ≈ 0.3–0.8 s |
| TV edit / refresh → phone | `changes(pid).debounce(1_000)` bumps `version`; 1 s poll; throttled reopen (§7.2) | ≈ 1.5–3 s |
| phone write → phone | optimistic; confirmed by the reopen | immediate |

**The playing channel** keeps playing when hidden or moved (playback is by identity; `tunedIndex = -1`,
`GuideStateMachineImpl.kt:2125`, `:1554`). CH± from a channel that left the lineup: (unverified), WP-D checks; the
TV-editor hide has the same behaviour today. **The guide's current group** hidden, emptied or deleted from the phone:
the guide moves to the playlist's All with the tuned row focused (§3.2, S8).

---

## 5. Server

### 5.1 Where things live
- `:core` (pure JVM, fake-transport testable): `core/phoneeditor/PhoneEditorContracts.kt`, `PhoneEditorWire.kt`,
  `PhoneEditorAccess.kt` (commit 0); `PhoneEditorApi.kt`, `PhoneEditorSnapshots.kt`, `PhoneEditorJson.kt`,
  `PhoneEditorHandles.kt` (WP-A). `PhoneApi` delegates `/api/ed/*`.
- `:data`: `data/setup/PhoneEditorEnvironmentImpl.kt`; `PhoneLinkImpl` passes a `PhoneEditorFactory` (WP-B).

```kotlin
// core/phoneeditor/PhoneEditorContracts.kt (commit 0)
data class PhonePlaylist(val id: Long, val name: String, val live: Int)
interface PhoneEditorEnvironment {
    val repo: ChannelEditorRepository
    /** Every playlist: id, name, live count; never a URL or a credential. */
    suspend fun playlists(): List<PhonePlaylist>
    /** The parental state now (PhoneEditorAccess.of(it) is the access; pinSet goes on the wire). */
    fun parental(): ParentalState
    /** Emits when ParentalState.queryKey changes. */
    fun parentalChanges(): Flow<Unit>
    fun newGroupKey(): String = GroupKeys.newCustom { java.security.SecureRandom().nextBytes(it) }
}
/** The `/api/ed/` handler of one session. Thread-safe; [handle] runs on LAN worker threads. */
interface PhoneEditorHandler {
    fun handle(request: HttpRequest): HttpResponse
    /** `{"version":N,"playlistId":id,"pinSet":b}` for `/api/state`. */
    fun stateJson(): JsonObject
    /** Before a graceful TV stop: later answers are 410 `{"error":"ended","why":why}`. */
    fun ending(why: String)
    /** Cancels the collectors, answers queued writes 410; a running write finishes. */
    fun close()
}
fun interface PhoneEditorFactory {
    fun create(session: PairingSession, playlistId: Long?, scope: CoroutineScope, onWrite: () -> Unit): PhoneEditorHandler
}

// core/phoneeditor/PhoneEditorWire.kt (commit 0): the wire contract shared by WP-A and WP-C's mock server
object PhoneEditorWire {
    const val HANDLE_CHARS = 22   // base64url, no padding, of the first 16 bytes of the HMAC
    const val RID_CHARS = 16      // client-made, base64url alphabet
    /** base64url(HMAC-SHA256(secret, playlistId as 8 big-endian bytes ‖ UTF-8 stableKey)[0 until 16]). */
    fun handle(secret: ByteArray, playlistId: Long, stableKey: String): String
    fun isHandle(s: String): Boolean   // 22 chars of [A-Za-z0-9_-]
    fun isRid(s: String): Boolean      // 16 chars of [A-Za-z0-9_-]
    // error codes: "bad_request","bad_name","gone","refused","refused_locked_members","storage","busy",
    // "playlist_changed","snapshot_gone","too_fast","queue_full","slow","ended","not_ready","no_playlist"
}
```
`GroupKeys` (commit 0): `CUSTOM_PREFIX = "u:"`, `isCustom(key)`, `newCustom(random: (ByteArray) -> Unit)` (10 bytes →
16 chars RFC 4648 base32 lower-case). `GroupNames.clean(raw)` (commit 0): drop `Cc`/`Cf` characters (bidi overrides
U+202A–202E, U+2066–2069, zero-width), collapse whitespace, trim, ≤ 80 code points, null when empty.

### 5.2 Endpoints
All `/api/ed/*`: `PhoneApi.gated` + `onlyFor(CHANNEL_EDITOR)` + the existing Host / `X-TheBox` / Origin checks
(`PhoneApi.kt:102-109`). JSON bodies ≤ 16 KB (413). Every answer carries `version`, `pinSet`. Errors: `{"error":
code}` (+ `why` on 410). Writes carry `pl` (409 `playlist_changed` on mismatch) and `rid`.

**Handles (B3).** Each emitted channel row's `k` is `PhoneEditorWire.handle(sessionSecret, pid, stableKey)`
(`sessionSecret` = 32 SecureRandom bytes per session). `PhoneEditorHandles` keeps `handle → stableKey`, filled **only**
when a row is encoded (LRU, ≤ 20,000 entries); an unknown or evicted handle → `gone`. Memory (fix pass 2026-11-29,
correcting the design review's "60,000 ≈ 6 MB"): an entry is a 22-character handle, an `Entry`, a map node and a
stable key of up to 120 characters, about 130–350 B on ART (strings are UTF-16 on API 25), so 60,000 entries could
reach 15–20 MB on a Fire TV Stick. The cap is 20,000 (≈ 3–7 MB worst case): the phone addresses at most 12 pages × 60
rows plus 500 selected keys at once, so that is still about 16× headroom. Every channel key a request
carries (write keys, anchors, `except`, `keep`) is a handle. Group keys are sent as they are (they derive from names
the phone sees); a locked-out group key behaves as absent (GONE).

| Method, path | Request | 200 response | Errors / caps |
|---|---|---|---|
| GET `/api/ed/playlists` | — | `{current, playlists:[{id,name,live}]}` | ≤ 50 |
| POST `/api/ed/playlist` | `{id, rid}` | `{current}`; drops snapshots and handles, restarts the collector | 404 `no_playlist` |
| GET `/api/ed/groups/open` | `hidden=0\|1`, `keep=GROUPKEY?` | `{snap, wd, count, hiddenCount, keepIndex, from, rows:[G…]}` | 429 `too_fast` (opens ≤ 60/min) |
| GET `/api/ed/groups/rows` | `snap, from, n≤60` | `{snap, from, rows:[G\|null…], stale}` | 409 `snapshot_gone` |
| GET `/api/ed/groups/names` | `from, n≤500` | `{count, rows:[{k,n,cu,h}…]}` (fresh `groupFacts`, not locked out) | — |
| GET `/api/ed/channels/open` | `list=all\|group\|find`, `g=GROUPKEY`, `q≤100`, `f=all\|shown\|hidden`, `keep=HANDLE?` | `{snap, wd, count, hidden, lockedOut, listLocked, keepIndex, from, rows:[C…]}` | 400; 429 |
| GET `/api/ed/channels/rows` | `snap, from, n≤100` | `{snap, from, rows:[C\|null…], stale}` | 409 `snapshot_gone` |
| POST `/api/ed/write` | `{pl, rid, op, …}` | `{ok:true, changed, skippedByRule, ruleHidden?, key?}` | 400 `bad_request`/`bad_name`; 409 `gone`/`refused`/`refused_locked_members`/`storage`/`busy`/`playlist_changed`; 429 `too_fast`/`queue_full`; 503 `slow` |

`G = {k, n, pn, cu, ad, ch, hch, h, rh, ren, ord}` (group key, name, provider name, custom, adult-chip (no PIN only),
channels, hidden channels, hidden, rule-hidden, renamed, custom order); locked-out groups are never emitted.
`C = {k, n, pn, num, h, rh, rp?, ne, mv?, ren, g}` (handle, shown name, provider name, shown number (display only),
hidden (by the user or a rule, as the lists' hidden filter counts it), rule hidden, rule pattern, no-event, moved-from
name (`""` when that provider group is gone or locked out under the phone's access: still moved, never a locked
group's name; fix pass 2026-11-29, K2), renamed, effective group name). Never: stable key, logo
URL, stream URL, row id. `null` = left the library since the snapshot. `wd` = this session's processed-write count
when the snapshot was built (§7.2).

Write ops (`T` = `{"keys":[handle…≤500]}`, or in a group view only `{"allInGroup":{"g","f","except":[handle…≤500]}}`
→ `ChannelTarget.AllOf(EditorList.Group(g), f, except)`):

| `op` | Fields | EditorWrite |
|---|---|---|
| `hideChannels` | `T, hidden` | `HideChannels` |
| `moveChannels` | `T, to` (group key) | `MoveChannels` |
| `placeChannels` | `g, keys[≤100], after?, before?` | `PlaceChannels` |
| `renameChannel` | `key, name?` | `RenameChannel` |
| `hideGroups` | `keys[≤500], hidden` | `HideGroups(Keys)` |
| `placeGroups` | `keys[≤100], after?, before?` | `PlaceGroups` |
| `renameGroup` | `key, name?` | `RenameGroup` |
| `createGroup` | `name, before?` | `CreateGroup(env.newGroupKey())` → `key` |
| `deleteGroups` | `keys[≤50]` | `DeleteGroups` |

Anything else → 400. 22-character handles × 500 ≈ 13 KB, inside the 16 KB body cap even for M3U playlists whose
stable keys run to 120 characters (`StableKeyDeriverImpl.kt:31-35`).

### 5.3 Snapshots and paging
`PhoneEditorSnapshots`: per session, LRU, ≤ 4; id `"s{n}"`.
```kotlin
internal sealed class Snapshot(val id: String, val playlistId: Long, val version: Long, val writesDone: Int) {
    class Channels(…, val list: EditorList, val filter: EditorFilter, val ids: LongArray, val hidden: Int, val lockedOut: Int, val listLocked: Boolean)
    class Groups(…, val keys: List<String>, val hiddenCount: Int)
}
```
- Channels: `repo.channels(pid, list, filter, access)`; page `repo.channelRows(ids, from, from + n)`; `keep` handle →
  stable key → `repo.indexOf`. The id array (≤ 400 KB) stays on the TV.
- Groups: `facts = repo.groupFacts(pid, access)`; `keys = facts.filter { !it.lockedOut && (hidden || !it.hidden) }`;
  page `repo.groupRows(pid, keys.subList(…), access)`.
- `stale = snapshot.version != version`. Pages are built with `buildJsonObject` into one `ByteArray` (≤ 25 KB;
  `HttpResponse` takes bytes or a file, `LanContracts.kt:120`); nothing holds the whole playlist in one body.

### 5.4 Threading, write lane, idempotency
- **Reads (S2)**: `val d = scope.async(io) { … }` in the link's application scope; the worker does
  `runBlocking { withTimeoutOrNull(EDITOR_READ_TIMEOUT_MS) { d.await() } } ?: 503 slow` (the read finishes in the
  background; its result is dropped). A per-session semaphore of `EDITOR_READS_MAX = 2` (`tryAcquire`, else 429
  `too_fast`). Every handler answers well inside the 15 s watchdog (`LanHttpServerImpl.kt:144-155`).
- **Writes**: one lane per session, `Channel<Pending>(EDITOR_WRITE_QUEUE_MAX = 4)` consumed by one coroutine in the
  link scope: `repo.write(w, PhoneEditorAccess.of(env.parental()), WriteOrigin.PHONE)` (access read when it runs). The
  worker `trySend`s (full → 429 `queue_full`) and awaits the pending's `CompletableDeferred` for
  `EDITOR_WRITE_WAIT_MS = 10_000`; timeout → 503 `slow`, the write keeps running. Token bucket burst 10, refill 1/s.
- **Idempotency (B4)**: a `rid → response` LRU of 32 per session. A repeated `rid` returns the stored response without
  running again; a repeat of one still queued or running awaits the same deferred. `writesDone` counts processed
  writes (any outcome, duplicates not counted). After a `Done`: `session.noteActivity()` and `onWrite()`.

### 5.5 Sync and the socket budget
`version` bumps on `env.repo.changes(pid).debounce(1_000)` (S5) and on `env.parentalChanges()`; relaunched on `POST
/api/ed/playlist`, cancelled by `close()`. `/api/state` adds `"editor": stateJson()` (`PhoneApi.state`, `:174`).
**Budget (B2)**: 4 sockets per address, excess closed with no answer (`LanHttpServerImpl.kt:116-126`). Pages: ≤ 3
sub-resources each (§7.1). API: poll + ≤ 2 reads + 1 write = 4; `editor.js` enforces it with one request queue, and
every editor GET retries once after 300 ms on a network error before it counts toward "network ×3". No long-poll (15 s
watchdog, holds a socket); no WebSocket (`Connection: close` per request, `LanHttpServerImpl.kt:266`).

### 5.6 Lifetime (`PairingSession`, `LanPhoneLink`, `PhoneSetupViewModel`)
`PairingSession` (additive params; other purposes unchanged):
```kotlin
class PairingSession(…, private val pairedMaxMs: Long? = null, private val activityIdleMs: Long = Long.MAX_VALUE) {
    @Volatile var pairedAtMs: Long? = null; private set        // first pairing; a same-IP re-pair keeps it
    @Volatile var lastActivityAtMs: Long? = null; private set
    fun noteActivity()                                          // called only after a 200 of POST /api/ed/write or /api/ed/playlist (S1)
    val expiresAtMs: Long?                                      // earliest deadline, for the TV
}
```
With `pairedMaxMs != null`, **once paired** `lastRequestAtMs` moves only on an `Auth.OK` request from `pairedFrom`
(S1; unauthenticated requests and pairing attempts from anyone no longer refresh it). Before pairing: today's rules.
`checkExpiry()` when paired: `now − pairedAtMs ≥ pairedMaxMs` (4 h), `now − lastRequestAtMs ≥ idleMs` (20 min; the
page polls only while visible, `app.js:105`), `now − max(pairedAtMs, lastActivityAtMs) ≥ activityIdleMs` (60 min) →
EXPIRED. CHANNEL_EDITOR passes `idleMs = EDITOR_IDLE_MS`, `pairedMaxMs = EDITOR_MAX_MS`, `activityIdleMs =
EDITOR_ACTIVITY_IDLE_MS`; pre-pair cap `PAIR_MAX_MS` as today.

`LanPhoneLink` (WP-A; the constructor param is commit 0): `editorFactory: PhoneEditorFactory? = null`.
`start(CHANNEL_EDITOR, ctx)`: the session above; **carried `pendingOffers` are deleted, not handed on** (S15);
`PhoneApi(…, editor = editorFactory?.create(s, ctx?.playlistId, scope, ::publish))` (no factory → `/api/ed/*` 503
`not_ready`). **Stop (B5)**: `PhoneLink.stop(graceful: Boolean)` (commit 0, default body calls `stop()`); only the
TV's Stop phone editing passes `true`: `val s = session; api.editor?.ending("stopped_on_tv"); scope.launch {
delay(EDITOR_STOP_GRACE_MS); if (session === s) stopNow() }`. Every other path is immediate: ON_STOP,
`onActivityStop()`, `close()`, `start(other)`. `stopNow()` / `fail()` call `editor.close()`. `publish()` fills the
new `LanServerState` fields. `PhoneApi`: `/api/download/*` → `onlyFor(BACKUP_DOWNLOAD, LOGS_DOWNLOAD)` (S15).

`PhoneSetupViewModel` (activity-scoped, `MainActivity.kt:54`; WP-D):
- `open(purpose, now, browse, playlistId)`: for CHANNEL_EDITOR **no `backupFlow.attach`** (S15). Returns early when
  the same purpose is open and the phase is not FAILED/CLOSED; for CHANNEL_EDITOR the identity ignores `playlistId`
  (N4).
- `act(...)`: `LEAVE` → `close()`; `LEAVE_KEEP` → `leaveScreen()`; `STOP_EDITOR` → `stopEditor()`.
- `leaveScreen()`: paired CHANNEL_EDITOR → keep; else `close()`. `PhoneSetupHost`'s `onStopOrDispose` calls it for
  CHANNEL_EDITOR.
- `onActivityStop()` → `close()` (immediate) for any purpose; `MainActivity` registers
  `lifecycle.addObserver(LifecycleEventObserver { _, e -> if (e == ON_STOP) phone.onActivityStop() })`.
- `stopEditor()` → `phone.stop(graceful = true)`. `editorLive: StateFlow<Boolean>`; `editorChip:
  StateFlow<EditorChip?>` = `phone.state.map { … EditorChip(live, lastPhoneWriteAtMs) }.distinctUntilChanged()` (S4).
- `MainActivity.settingsKeepOn` (`:102`) also keeps the screen on while `editorLive` (N10: the idle guide may stay lit
  up to 60 min; accepted).

### 5.7 Security: a hostile LAN device
| | Before pairing | After pairing |
|---|---|---|
| Read | `/`, `/pair.js`, `/app.css` (static) | nothing (cookie bound to the paired IP, `PairingSession.kt:120-127`) |
| Pair | ≤ 30 code guesses in total, ≤ 10 per address; the 128-bit token cannot be guessed | Busy from any other IP |
| Keep the session alive | — | no: only the paired phone's authorised requests move the clocks (S1) |
| DoS | hold ≤ 4 of 6 sockets per address (existing) | same; the phone shows the network text, not "ended" |
| IP spoofing + sniffed cookie (worst case) | — | rearrange, hide, rename, move rows **it was shown**, create/delete custom groups, ≤ 4 h. Cannot: address unseen rows (handles), learn which guessed groups are locked (GONE, not REFUSED), list or touch locked-out content, lock/unlock/reset/number/favourite, read URLs, stable keys, credentials or logos, reach another purpose's endpoints or files. The chip shows; Stop ends it; TV Reset / Sort › Provider order and a backup restore undo it. |

Cross-site pages cannot POST (`X-TheBox` needs a preflight the server never grants) nor read GETs (no CORS); GETs have
no library side effects. Logs: method, path template (query excluded, `LanHttpServerImpl.kt:247-251`), status, bytes;
`PhoneEditorApi` logs op name and counts only.

---

## 6. `PhoneApi`, `LanContracts`, `LanLimits`
- `PhoneApi` (constructor param `editor: PhoneEditorHandler? = null` is commit 0; routes WP-A): `GET /app` serves
  `editor.html` when `purpose == CHANNEL_EDITOR`, else `app.html` (pairing keeps redirecting to `/app`, `:142-144`,
  `pair.js:35`); `GET /editor.js`, `/editor-core.js` gated + `onlyFor(CHANNEL_EDITOR)`; `/api/ed/*` → `editor.handle`;
  `/api/download/*` `onlyFor(BACKUP_DOWNLOAD, LOGS_DOWNLOAD)`. CSP unchanged (`:507`).
- Commit 0, `LanContracts.kt`: `PhoneContext(…, playlistId: Long? = null)`; `LanServerState(…, purpose: PhonePurpose? =
  null, phoneWrites: Int = 0, lastPhoneWriteAtMs: Long? = null, expiresAtMs: Long? = null)`;
  `PhoneLink.stop(graceful: Boolean) = stop()`.
- Commit 0, `LanLimits`: `EDITOR_IDLE_MS = 1_200_000L`, `EDITOR_ACTIVITY_IDLE_MS = 3_600_000L`, `EDITOR_MAX_MS =
  14_400_000L`, `EDITOR_STOP_GRACE_MS = 2_000L`, `EDITOR_READ_TIMEOUT_MS = 8_000L`, `EDITOR_READS_MAX = 2`,
  `EDITOR_WRITE_WAIT_MS = 10_000L`, `EDITOR_BODY_MAX = 16_384`, `EDITOR_PAGE_MAX = 100`, `EDITOR_GROUP_PAGE_MAX = 60`,
  `EDITOR_NAMES_PAGE_MAX = 500`, `EDITOR_KEYS_MAX = 500`, `EDITOR_BLOCK_MAX = 100`, `EDITOR_DELETE_MAX = 50`,
  `EDITOR_NAME_MAX = 80`, `EDITOR_QUERY_MAX = 100`, `EDITOR_SNAPSHOTS_MAX = 4`, `EDITOR_HANDLES_MAX = 20_000` (was 60,000; see §5.2 Handles),
  `EDITOR_RIDS_KEPT = 32`, `EDITOR_WRITE_QUEUE_MAX = 4`, `EDITOR_WRITE_BURST = 10`, `EDITOR_WRITE_REFILL_MS = 1_000L`,
  `EDITOR_OPENS_PER_MIN = 60`, `EDITOR_VERSION_DEBOUNCE_MS = 1_000L`, `EDITOR_GROUPS_MAX = 5_000`.

---

## 7. Phone front end (WP-C)

### 7.1 Files and page budget (`data/src/main/assets/phone/`; B2: ≤ 3 sub-resources per page)
| File | Role |
|---|---|
| `app.css` | rewritten: dark tokens (§7.6) + every existing class, minus `.brand` (N7); editor styles under `.ed` |
| `pair.html` (2: `app.css`, `pair.js`), `app.html` (2: `app.css`, `app.js`) | header `<svg class="logo" viewBox="0 0 1158 480" role="img" aria-label="The Box"><path fill="#EEF1F6" fill-rule="evenodd" d="…"/></svg>` replaces `<p class="brand">`; `<meta name="color-scheme" content="dark">`; `<link rel="icon" href="data:,">`. **No id removed or renamed.** |
| `editor.html` (3: `app.css`, `editor-core.js`, `editor.js`) | `<body class="ed">`: header, tabs, search, `#list`, sheets, toast (`role=status aria-live=polite`) |
| `editor-core.js` | pure logic, no DOM; `module.exports` under node, `window.TBCore` in the browser |
| `editor.js` | DOM, request queue, state, drag, sheets |
| `pair.js`, `app.js` | unchanged logic; `app.js` `renderState` starts with `if (s.purpose === 'CHANNEL_EDITOR') { location.replace('/app'); return; }` (S12; no TABS entry) |
The wordmark path is generated by `tools/branding/make_assets.py` (new `--phone-svg` output that prints the path) and
pasted into the three HTML files; `PhoneAssetsTest` keeps them equal to `wordmark.xml`'s `pathData`.

### 7.2 State model and outcomes (`editor.js`)
```
S = { pl, playlists, pinSet, version, seenVersion, sent /* unique rids sent */,
      view:'groups'|'group'|'all'|'find', groupKey, query, filter, showHidden,
      list:{ snap, kind, count, hidden, lockedOut, pages:Map<int,Row[]>, loading:Set<int>, dirty },
      sel:{ mode:'none'|'keys'|'allInGroup', keys:Set /* handles ≤ 500 */, except:Set },
      drag, writes:[{rid, body, rollback}] /* ≤ 4, one in flight */, lastReopenMs, reopensThisMin, lastScrollMs }
```
- Optimistic: an op patches cached rows at once and records `rollback` (copies of the touched pages). Patches:
  hide/show flip `h` (drop the row when the filter excludes it, count −1); rename `n`; move out of a group view removes
  rows; place splices when both ends' pages are loaded, else marks the pages between dirty and keeps the dragged row
  drawn at its slot; create inserts `{k:key, n, cu:true, ch:0}` at the top; delete removes the row.
- **Outcomes (B4)**: `200` landed; `400`/`409`/`429` did not land → rollback + text (`gone` / `snapshot_gone` also
  reopen); `503 slow`, a network error or a timeout = **unknown** → keep the optimistic state, show the unknown text,
  mark the list dirty, resend once with the same `rid`, reopen when the lane is idle.
- **Reopen** on `editor.version != seenVersion` or dirty, with `keep` = the top visible row's handle (group key in the
  Groups view): at most one per 2 s, ≤ 20/min, deferred while the write queue is non-empty, a drag is active, or the
  list scrolled in the last 400 ms (S5). A response with `wd < sent` is dropped and reissued after the lane drains (B4).
  `too_fast` on an open is silent (retry after 3 s). A reopen replaces pages wholesale; scrollTop = `keepIndex × ROW_H
  + offset`.

### 7.3 Virtual list (`editor-core.js` functions are the tested part)
- Layout (S17, iOS 15 supported): `html,body{height:100%;overflow:hidden}`; `body.ed` is a column flex; `#list`
  (`flex:1; overflow-y:auto; -webkit-overflow-scrolling:touch; overscroll-behavior:contain`) is the only scroller, so
  the header never moves even where `overscroll-behavior` is missing (Safari 15).
- `ROW_H = 64` CSS px; spacer `count × ROW_H` (50,000 → 3.2 M px; unverified above ~16 M px, > 250,000 rows).
- `virtualRange(scrollTop, viewportH, rowH, count, overscan = 8) → [first, last]`; a pool of `ceil(viewportH / ROW_H)
  + 16` nodes. **CSP (S12)**: positions and the spacer height are set only through CSSOM (`node.style.transform =
  'translateY(…px)'`, `spacer.style.height`); nodes are built with `createElement` + `textContent`; never `innerHTML`,
  `insertAdjacentHTML`, `setAttribute('style', …)` or a `style="` string. Rendering is rAF-throttled.
- Pages of 60 keyed `floor(i / 60)`; fetch the pages under `[first, last]` through the request queue; keep ≤ 12 pages,
  evict the farthest (`evictPages`). Unloaded rows draw a skeleton (`aria-busy`).

### 7.4 Drag (pointer events; iOS Safari 15+, Android Chrome)
- Only the grip (`<button class="grip" aria-label="Move {name}">`, 48 × 64) has `touch-action:none`; the row body
  scrolls natively. Drag starts on `pointerdown` on the grip (primary pointer), no long-press;
  `setPointerCapture`; `user-select:none` on the list while dragging; `contextmenu` prevented on the grip.
- State `{from, handle, grabOffset = pointerY − rowTop, y, to}`. The lifted row gets `.lifted` (raised flat fill) and
  `translateY(y − grabOffset)`; others take `displayIndex(j, from, to) = j − (from < j ≤ to ? 1 : 0) + (to ≤ j < from ?
  1 : 0)`.
- `pointermove`: `contentY = clientY − listRect.top + scrollTop`; `to = dropIndex(contentY, grabOffset, ROW_H, count) =
  clamp(floor((contentY − grabOffset + ROW_H/2) / ROW_H), 0, count − 1)`.
- Auto-scroll (rAF while dragging): `autoScrollSpeed(clientY, listTop, listBottom, EDGE = 56, MAX = 18)` = `MAX × (1 −
  d/EDGE)` in the edge band (negative at the top), else 0; each frame scrolls, recomputes `to`, renders.
- `pointerup`: `to == from` → cancel; else `anchors(keyAt, from, to, count)` over `B[k] = A[k < from ? k : k+1]`:
  `after = B[to−1]` (none at 0), `before = B[to]` (none at the end); fetch an anchor's page first when not loaded; send
  `placeChannels` / `placeGroups` with both.
- `pointercancel` / `lostpointercapture` → revert. `navigator.vibrate(10)` on lift where present.
- Grips exist in the Groups view and in group views under any filter; not in All / Find. **Accessible fallback**: the
  ⋯ menu's Move up / down / to top / to bottom / to position… (1…count) build the same anchors; result announced
  ("Moved to position 5 of 40."). No keyboard grip mode.

### 7.5 Selection
Explicit ticks (handles, ≤ 500; the 501st tick shows "Select up to 500, or use Select all in a group") in every view;
**Select all** only in a group view → `allInGroup` with `except`.

### 7.6 Theme tokens (`app.css :root`, shared)
```css
:root{color-scheme:dark;
 --bg:#07090D;--canvas:#0A0D13;--fg:#EEF1F6;--fg2:rgba(238,241,246,.72);--fg3:rgba(238,241,246,.58);
 --card:rgba(255,255,255,.05);--card-hi:rgba(255,255,255,.08);--line:rgba(255,255,255,.08);--line2:rgba(255,255,255,.16);
 --field:rgba(255,255,255,.06);--accent:#5CA8F2;--accent-text:#B6D4F7;--on-accent:#0A0D13;
 --live:#FF4D5E;--warn:#FFB547;--ok:#6BD49A;--r-card:16px;--r-btn:14px;--r-chip:8px;--r-pill:999px;--row:64px;--tap:48px}
```
`body{background:var(--canvas);color:var(--fg)}`; primary button `--fg` fill with `--canvas` text (the TV's "Watch now"),
secondary `--card-hi` + `--line2`; `.msg.err` text `--live` on `rgba(255,77,94,.10)`; `:focus-visible{outline:3px solid
var(--accent);outline-offset:2px}`; system font stack; inputs and buttons ≥ 48 px. Contrast on `#0A0D13` (WCAG,
alpha composited; AA ≥ 4.5): fg 17.2, fg2 9.0, fg3 6.2, accent 7.7, live 6.0, warn 11.1, ok 10.7; `#0A0D13` on
`#5CA8F2` 7.7. `@media (prefers-reduced-motion: reduce)` drops row/sheet transitions (the drag still tracks the finger).

### 7.7 Channel logos: not in v1
CSP `img-src 'self' data:` blocks remote logos; allowing `http:` leaks use to provider hosts; proxying costs sockets
under the 4-per-address cap and some panel logo URLs carry the login. v1.1 candidate: the TV's cached thumbnail only,
one at a time, lazy, inside the §5.5 budget.

---

## 8. TV UI (WP-D)

### 8.1 Route and Settings row
Commit 0: `SettingsRoute.PhoneSetup(firstRun, purpose, browse, playlistId: Long? = null)`; `SettingsScreen`'s and
`AppRoot`'s `phone` / `settingsPhone` lambda becomes `(@Composable (SettingsRoute.PhoneSetup) -> Unit)?` (MainActivity
passes `route.purpose, route.browse` as today). WP-D: `PhoneSetupHost(vm, purpose, …, browse, playlistId)`.
`ChannelsRows.PHONE_EDITOR = RowId("channels.phone_editor")` + `RowSpec`; `ChannelsPages.section(…, phoneEditorFrom:
String? = null)` adds the row after EDITOR (label `CHANNELS_PHONE_EDITOR`, value `_VALUE` or `_VALUE_LIVE(ip)`,
`RowKind.Link(PhoneSetup(purpose = CHANNEL_EDITOR, playlistId = pid))`). `ChannelsPagesImpl`
(`ChannelsPagesImpl.kt:166`) injects `PhoneLink` and bumps its version only on `distinctUntilChanged { phase,
pairedFrom }` (S4). `SettingsMachineImpl.parentOf` (`:1166`): CHANNEL_EDITOR → `Section(CHANNELS)`.

### 8.2 QR screen and keys (B1)
`PhoneScreenModel.act(s, action, typeOnTvShown, editorPaired: Boolean = false)` (param commit 0). While
`editorPaired`: BACK → `LEAVE_KEEP`; ↑/↓ toggle `editorFocus` (0 Keep watching, 1 Stop); SELECT → `KEEP_WATCHING` /
`STOP_EDITOR`; `large` and the type-on-TV row inert. MainActivity (`:162-169`) passes `editorPaired =
route.purpose == CHANNEL_EDITOR && phone.editorLive.value` and handles: `LEAVE_KEEP` → `false` (the settings machine
pops); `KEEP_WATCHING` → `link.leaveToGuide(); true`; `STOP_EDITOR` → `phone.stopEditor(); link.pop(); toast; true`.
`PhoneSetupScreen`: `titleOf(CHANNEL_EDITOR)`, waiting and connected variants (§2.1), buttons drawn like the "Type on
the TV instead" box (`:139-146`).

### 8.3 Chip
`ui/setup/PhoneEditorChip.kt`: `@Composable fun PhoneEditorChip(chip: StateFlow<EditorChip?>, holeFull: Boolean,
phoneRoute: Boolean)` collects the flow inside itself (no per-second recomposition of `AppRoot`, S4); drawn when
`chip.live && !holeFull && !phoneRoute`. `AppRoot` param `phoneChip: (@Composable () -> Unit)? = null`, placed in the
key-sink `Box` after the toast slot — a sibling after `HoleChrome`, never an ancestor of `VideoLayer`
(`AppRoot.kt:186-201`; `RootTreeRuleTest`). Geometry (design px): top 12, right 64, height 36, pill; flat fill
`#0A0D13` at .88 alpha, 1 px white .14 border, 10 px accent dot, sans 20/600 — no blur, shadow or `graphicsLayer`.
Check the slot against the header clock (top 56).

### 8.4 Strings (commit 0, `ui/src/main/res/values/strings_phone_editor.xml`)
`phone_editor_title` "Edit channels on your phone" · `phone_editor_waiting` "Waiting for your phone…" ·
`phone_editor_waiting_hint` "One phone at a time. You can keep watching while you edit." · `phone_editor_connected`
"Connected: %1$s" · `phone_editor_live_body` "Changes you make on the phone show on the TV straight away." ·
`phone_editor_keep_watching` "Keep watching" · `phone_editor_stop` "Stop phone editing" · `phone_editor_limits`
"Editing ends after 4 hours, or after 20 minutes without the phone." · `phone_editor_expired` (§2.1 item 5) ·
`phone_editor_chip` "Phone editing" · `phone_editor_stopped` "Phone editing stopped." · `editor_group_custom`
"Custom". BackupText (`strings_backup.xml`): `CHANNELS_PHONE_EDITOR` "Edit on your phone", `_VALUE` "Scan a code, then
edit on your phone", `_VALUE_LIVE` "Connected · %1$s".

---

## 9. Release gates (`docs/00-master-plan.md` §6)
- **Guide scroll** P90 < 16.7 ms with the chip shown and the phone writing every 2 s (Fire TV Stick 4K).
- **Soak**: a 4 h phone session (scripted writes every 10 s) inside the 12 h soak; no heap growth; socket count stable.
- **Zap time**: re-measured once with a session live.
- New **Phone edit latency**: phone write → TV guide row change P90 ≤ 1.5 s at 50,000 channels / 2,000 groups with
  ≥ 40,000 materialised `channel_prefs` rows; channels page P90 ≤ 300 ms; record main- and io-thread time per write.
  If one prefs-signature scan is > 25 ms on the Fire TV Stick 4K, share it (one `prefsSignatureFlow` in `GuideQueries`,
  `shareIn(appScope, WhileSubscribed(5_000), replay = 1)`) before release (S13; WP-B).
- **Cold load**: the editor page loads 10 times in a row with no missing asset on iOS Safari and Android Chrome.

---

## 10. Tests
Every WP ends with `./gradlew :core:test :app:assembleDebug` (smoke) and `./gradlew lintAll`.

### 10.1 `:core` (WP-A; `FakeLanTransport`, core-side fake repository, fake clock)
- `PairingSessionEditorTest`: 4 h from first pairing (re-pair keeps it); 20 min idle; requests from another IP for
  25 min → EXPIRED at 20 (S1); pairing attempts do not refresh a paired session; 60 min without a 200 write → EXPIRED
  while polls continue; page fetches do not count as activity; other purposes unchanged.
- `PhoneEditorApiTest`: 401 before pairing, 409 for other purposes, 403 other IP, `X-TheBox` 403; caps (n, keys,
  block, delete, name, q, 413); `pl` mismatch; snapshot LRU → `snapshot_gone`; `stale`; **M3U fixture with 120-char
  `tvg:` keys, 500 selected → 200; unknown handle → `gone`; no row JSON contains `url:`/`tvg:`/`ng:`/`xc:` or a
  `logo`/`id` field** (B3); locked-out groups absent from `open`/`names`; locked-out destination/anchor → `gone`
  (never `refused`); **same `rid` twice → one `CreateGroup`; repeat while queued → same answer** (B4); lane order,
  `queue_full`, `too_fast`; 10 s wait → 503 and the write lands; slow read → 503 at 8 s while the read completes in
  the background (S2); read semaphore; `WriteResult` → status mapping; access = `PhoneEditorAccess.of`, origin PHONE;
  `pinSet` on answers; `ending()` → 410 `why`; `close()` → queued 410; `/api/download` 409 for CHANNEL_EDITOR (S15).
- `LanPhoneLinkEditorTest`: graceful stop then `start(BACKUP_DOWNLOAD)` within 1 s → backup still WAITING after 3 s
  (B5); `stop()` / ON_STOP path → CLOSED synchronously; carried offers deleted on an editor start (S15); state fields;
  `/api/state` carries `editor`.
- `PhoneEditorJsonTest`, `PhoneEditorHandlesTest` (LRU, per-session secret), `PhoneEditorWireTest` (commit 0: handle
  vector, `isHandle`, `isRid`), `GroupKeysCustomTest`, `GroupNamesTest` (commit 0), `EditorMovesAnchorTest` (commit 0,
  incl. N2), `PhoneEditorAccessTest` (commit 0: PIN set locked/unlocked × auto-lock; no PIN → `state.access`),
  `BackupCodec` round trip of `custom_group` and skip by a reader without it.
- `PhoneScreenModelTest` (WP-D): BACK while paired → `LEAVE_KEEP`; focus; effects; unpaired unchanged.
- `GuideStateMachineTest` (WP-D): current group vanishes from Sources → All with the tuned row focused (S8).

### 10.2 `:data` (WP-B; Robolectric + `TestDb`)
- `Migration6To7Test` (+ `LibraryDatabaseMigrationTest`, 7.json); `MigrationOnDeviceTest` (androidTest).
- `CustomGroupWritesTest`: create (key; first under provider order with no order rewrite; with a custom order → index
  0 by rewrite; `before` anchor; decreasing `sort_index`), rename (custom → `channel_group.name`; null no-op), delete
  (members home, `custom_sort_index` cleared, prefs and row gone, provider keys ignored), delete refused for a locked
  member incl. one whose provider group is purged (S9), moved-in members listed by the guide lineup and the editor.
- `CustomGroupOrderTest`: three custom groups after Sort › Provider order → same order in `GroupDao.groups`,
  `panelGroups`, `groupKeys` (S7).
- `CustomGroupRuleTest`: create/rename matching a group-name rule → `rule_hidden = 1`, `Done.ruleHidden` (S14).
- `CustomGroupRefreshTest`: refreshes of an M3U **and** an Xtream playlist past the grace never set `missing_since`
  on a custom group; moves and order kept; a provider purge still clears its own moves.
- `PlaceWritesTest`: after/before/end; N2 fallback; anchor missing → GONE; hidden and locked members keep slots.
- `PhoneOriginTest`: every refused op kind; Keys with a locked-out key drops it; locked-out destination / anchor /
  group target → GONE; lowering refused with the TV unlocked and a PIN set; with no PIN, the TV rules apply.
- `GroupFactsTest` (order, hidden, lockedOut per access, 5,000 cap); `ProviderGroupJoinGuardTest` green.
- `BackupCustomGroupTest` extended: export order, `sortIndex` round trip, merge creates the group and keeps moves,
  replace removes local custom groups not in the file, fresh playlist keeps moves into provider groups.
- `EditorPerfTest`: 50,000 / 2,000: `groupFacts` ≤ 20 ms, `PlaceChannels` in a 5,000-channel group ≤ 150 ms.

### 10.3 Phone assets and JS (WP-C)
- `data/src/test/.../setup/PhoneAssetsTest.kt`: every routed asset exists; ≤ 3 `src`/`href` sub-resources per HTML
  (B2); no `<script>` without `src`, no `<style>`, no `style=` / `on…=` in HTML; no `.innerHTML`,
  `insertAdjacentHTML`, `setAttribute('style'`, `style="` in any `.js` (S12); every `$('id')` / `getElementById('id')`
  in each `.js` exists in its HTML; the inline wordmark path equals `wordmark.xml`'s `pathData`.
- `tools/phone-tests/*.test.mjs` (`node --test tools/phone-tests`, node ≥ 18, no packages): `virtualRange`,
  `dropIndex`, `displayIndex`, `anchors`, `autoScrollSpeed`, `evictPages`, optimistic patches; **`optimistic.test`:
  503 keeps state, 409 rolls back, a stale reopen (`wd < sent`) is dropped, same `rid` on resend** (B4); reopen
  throttle (S5); selection payloads; error code → text table complete incl. `pinSet` split (S10) and 403 (S6).
  CI: one step `node --test tools/phone-tests` in `.github/workflows/android.yml`.
- `tools/phone-tests/mock-server.mjs`: the §5.2 API (handles, `rid`, `wd`) over 50,000 synthetic rows.

### 10.4 Instrumented / device
- `PhoneSetupHostTest` (WP-D): paired → leaving keeps the session; **BACK while paired → still PAIRED** (B1); unpaired
  → stops; ON_STOP stops; re-entry after FAILED restarts. `PhoneEditorChipTest`, `RootTreeRuleTest`,
  `ChannelsPagesTest`.
- Device I-PE-1…7 (API 30 emulator + Fire TV Stick 4K; fakepanel `--synthetic`, cap raised to 60,000 by WP-B): pair
  from iOS Safari and Android Chrome; cold load ×10 each; drag across a page boundary with auto-scroll; hide the
  guide's current group while a channel plays (guide moves to All); create a group and move 3 channels in; TV editor
  rename → phone within 3 s; Home → phone shows ended; 4 h cap with the debug clock offset.

---

## 11. Work packages

| WP | Agent | Files owned | Tests |
|---|---|---|---|
| **0** | lead | §11.1 | the commit-0 unit tests in §10.1 |
| **A** core API + lifetime | Opus | `core/phoneeditor/{PhoneEditorApi,PhoneEditorSnapshots,PhoneEditorJson,PhoneEditorHandles}.kt`; `core/setup/lan/{PhoneApi,PairingSession,LanPhoneLink}.kt`; tests under `core/src/test/.../setup/lan/` and `.../phoneeditor/` incl. a core fake repository | §10.1 except `PhoneScreenModelTest`, `GuideStateMachineTest` |
| **B** data + custom groups | Opus | `data/db/{Migrations,LibraryDatabase}.kt`, `data/db/entity/ChannelGroupEntity.kt`, `data/db/dao/GroupDao.kt`, `data/schemas/…/7.json`; `data/repo/RoomMergeSink.kt`; `data/rules/RuleHiddenPass.kt`; `data/editor/{ChannelEditorRepositoryImpl,EditorQueries}.kt`; `data/guide/GuideQueries.kt` (only if the S13 share is needed); `data/backup/{BackupExporter,BackupRestorer}.kt`; `data/setup/{PlaylistSettingsRepository,SourceSetupImpl}.kt` (guards); `data/setup/{PhoneEditorEnvironmentImpl,PhoneLinkImpl}.kt` + DI module; `tools/fakepanel/` cap; data tests; `app/src/androidTest/.../MigrationOnDeviceTest.kt` | §10.2 |
| **C** phone pages + theme | Sonnet (virtual list, drag and outcome rules reviewed by Opus) | `data/src/main/assets/phone/*`; `tools/branding/make_assets.py`; `tools/phone-tests/*`; `data/src/test/.../setup/PhoneAssetsTest.kt`; the CI step in `.github/workflows/android.yml` | §10.3 |
| **D** TV UI | Sonnet | `ui/backup/PhoneSetupViewModel.kt`; `ui/setup/{PhoneSetupScreen,PhoneEditorChip}.kt`; `core/setup/lan/PhoneScreenModel.kt`; `ui/root/AppRoot.kt` (chip param + slot); `ui/settings/SettingsScreen.kt` (beyond commit 0); `app/MainActivity.kt`; `core/settings/tree/ChannelsRows.kt`; `data/rules/ChannelsPagesImpl.kt`; `core/settings/state/SettingsMachineImpl.kt` (`parentOf` only); `core/guide/state/GuideStateMachineImpl.kt` (`onSources`, S8); `ui/editor/ChannelEditorScreen.kt` (Custom chip); `ui/src/test/.../editor/FakeEditorRepository.kt`; strings beyond commit 0; ui/app/core tests listed | `PhoneScreenModelTest`, `PhoneSetupHostTest`, `PhoneEditorChipTest`, `RootTreeRuleTest`, `ChannelsPagesTest`, `GuideStateMachineTest` (S8) |

Order: commit 0 → A, B, C, D in parallel (C against `mock-server.mjs`; D against fakes) → lead integration on the
emulator (I-PE-1…7) → code review (Opus) → fix pass → §9 gates → decision note updated with the implementation record.

### 11.1 Commit 0 (lead): contracts only, no behaviour
1. `PhonePurpose.CHANNEL_EDITOR` (`SettingsContracts.kt:74`); `SettingsRoute.PhoneSetup.playlistId: Long? = null`;
   the phone lambda in `SettingsScreen` / `AppRoot` / `MainActivity` takes the `SettingsRoute.PhoneSetup` (same
   behaviour); `PhoneSetupScreen.titleOf(CHANNEL_EDITOR)` → `phone_editor_title`.
2. `LanContracts.kt`: `PhoneContext.playlistId`; the four `LanServerState` fields; `PhoneLink.stop(graceful: Boolean)
   = stop()`.
3. `LanLimits.EDITOR_*` (§6).
4. `LanPhoneLink(…, editorFactory: PhoneEditorFactory? = null)` and `PhoneApi(…, editor: PhoneEditorHandler? = null)`:
   stored, unused.
5. `PhoneScreenEffect.LEAVE_KEEP, KEEP_WATCHING, STOP_EDITOR`; `PhoneScreenState.editorFocus: Int = 0`;
   `PhoneScreenModel.act(…, editorPaired: Boolean = false)` (ignored); MainActivity branches: `LEAVE_KEEP` → `false`,
   the other two → `true` (no-ops).
6. `ChannelEditorContracts.kt`: `EditorGroupRow.custom`, `WriteOrigin`, `GroupFact`, the four `EditorWrite` cases,
   `WriteResult.Done.ruleHidden: String? = null`.
7. `ChannelEditorRepository`: `groupFacts`, `write(…, origin)`, the 2-arg default. `ChannelEditorRepositoryImpl`:
   its `write` becomes the 3-arg override (origin ignored); the four new cases → `Failed(REFUSED)`; `groupFacts` →
   `emptyList()`. `FakeEditorRepository` implements both.
8. `EditorMoves.anchorIndex`; `GroupKeys.CUSTOM_PREFIX / isCustom / newCustom`; `core/editor/GroupNames.clean` — pure,
   with tests.
9. `core/phoneeditor/PhoneEditorContracts.kt`, `PhoneEditorWire.kt` (handle/rid format, error codes),
   `PhoneEditorAccess.kt` — with tests.
10. `BackupRecord.CustomGroup(playlistUid, groupKey, name, sortIndex)`; `KNOWN_RECORD_TYPES += "custom_group"`;
    `BackupRestorer` pass 3 ignores it until WP-B.
11. `BackupText.CHANNELS_PHONE_EDITOR, CHANNELS_PHONE_EDITOR_VALUE, CHANNELS_PHONE_EDITOR_VALUE_LIVE` (+
    `BackupTextsImpl` mapping, `strings_backup.xml`); `strings_phone_editor.xml` (§8.4).

---

## 12. Owner questions (lead defaults, owner may reverse)
1. New group at the top. 2. No auto-leave after pairing (Keep watching focused). 3. Create/delete custom groups on
the phone only in v1; the TV shows them and can move channels into them. 4. Limits 4 h / 20 min away / 60 min without
an edit (S1 definitions). 5. No logos in v1. 6. With a PIN set, locked groups and channels are not on the phone even
while the TV is unlocked; without a PIN the phone shows what the TV editor shows.

## 13. Objections (first version; reviewer and lead rulings in brackets)
1. `write` needs an origin (accepted; plus GONE for locked-out targets). 2. Anchor writes (accepted, plus N2).
3. No streaming writer (accepted). 4. Two idle clocks (accepted with S1). 5. No TV editor hint (accepted).
6. Route field: **lead ruling: a dedicated `playlistId` field** (overrides the reviewer's acceptance of `browse`).
7. U-S7 exception (accepted conditional on B5, S1, S15).

## 14. Review response
All five blockers and S1–S17 adopted with the reviewer's fixes, re-checked against the code (B1 `PhoneScreenModel.kt:25`
+ `PhoneSetupViewModel.kt:93`; B2 `LanHttpServerImpl.kt:119-129`; B3 `StableKeyDeriverImpl.kt:31-35`; B5
`LanPhoneLink.kt:165-188`; S1 `PairingSession.kt:78,88,121`; S7 `GroupDao.kt:47,66`; S8
`GuideStateMachineImpl.kt:2066-2074`; S15 `BackupPagesImpl.kt:443-456`, `PhoneApi.kt:126`). Points refined, not
rejected:
- **B3 handle length**: the review says "`[0..16)`" and "22-character handles"; I define 16 HMAC bytes →
  22 base64url characters (`PhoneEditorWire.HANDLE_CHARS`).
- **S1 scope**: the restriction applies once paired; before pairing the existing pre-pair rules stay (the QR screen's
  30 min cap and per-request idle), so pairing behaviour of every purpose is unchanged.
- **S3**: resolved by the scope cut (no SetNumber on the phone; PHONE refuses SetNumber in the repository).
- **S10**: replaced by the lead's no-PIN ruling (§3.6); I checked it is safe (the TV editor already lists and edits
  18+ groups without a PIN; `refusesLowering()` is false then).
- **N4**: kept in spirit with the dedicated `playlistId` field (the identity check ignores it for CHANNEL_EDITOR).
- **N8 / chip**: per the lead, never over full-screen playback at all, which supersedes the 5 s windows.

## 15. Revision 2026-11-29
- B1 `LEAVE_KEEP` and `editorPaired`; B2 ≤ 3 sub-resources, inline wordmark, data-URI favicon, no `/logo.svg`,
  `/icon.svg`, `editor.css`; B3 HMAC handles, GONE for locked-out; B4 outcome classes, `rid` dedupe, `wd` stale-reopen
  check; B5 `stop(graceful)` with session identity.
- S1 paired-only clocks, activity = 200 writes; S2 async reads + semaphore; S3 via cut; S4 chip flow; S5 1 s server
  debounce + phone throttle; S6 ended only on 410/401, 403 text; S7 decreasing `sort_index`, conditional order
  rewrite, `GroupDao` `g.id`; S8 guide falls back to All; S9 purged provider group; S10 no-PIN access (lead); S11
  commit 0 complete; S12 CSSOM-only JS, app.js guard; S13 gate + optional shared signature; S14 rule check on
  create/rename; S15 no backup plumbing, offers deleted, download `onlyFor`; S16 tests; S17 body-no-scroll layout,
  iOS 15 kept.
- Nits N1–N10 adopted (N4 via `playlistId`, N8 via the lead's chip ruling).
- Scope cuts: no SetNumber, select-all in group views only, no keyboard grip mode, no chip over FULL.
- Route: dedicated `SettingsRoute.PhoneSetup.playlistId`.
