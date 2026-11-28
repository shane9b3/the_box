# CHL hub live screen: design review of `m6-chl-hub.md` §15 (2026-11-28)

Reviewer: independent design review (Opus), read-only. Checked against the three live captures
(`core/src/testFixtures/resources/sports/chl/hub/gc-gamesummary-{live-ohl-29246,live-goals-ohl-29248,int-ohl-29241}.json`),
the README beside them, and the code at v0.1.24 in this worktree. No network, emulator or adb.

**Verdict: go, once the changes below are made.** The data path (one `gamesummary` read, the existing loop, gate and
back-off) is sound. The fixture facts quoted in §15.1–§15.3 are right. The two lead rulings and two defects in the score
and box-score hand-over need text changes before WP-A and WP-B start.

## What was verified and holds

- **§15.1 values.** Every number in the table and the worked examples matches the fixtures. That covers `meta.status/final/started/period/game_clock/pending_final`,
  `totalShots` vs `totalShotsOn` (29248: 8–11 vs 1–2), PP 0/1–1/1 and 0/2–0/1, FO 1/5–4/5, 11/18–7/18 and 6/16–10/16, PIM, hits 0–0,
  `goals` **null** in 29246 and 29241, three rows in 29248, `game_winning "1"` on Hayes (goal 3, `power_play "1"`), periods
  keyed "1" only, `mvps [null,null,null]`, `attendance ""`, the venues, and the goalie stints and lineup goalies. `meta.shootout` is "0" and
  `shootoutDetail` is `[]` in all three. The Goals-sheet lines for 29248 (running score, assists) are right.
- **Classifier.** With `feedPeriod`, `parseClock` ("00:16:43" → 1003 s) and `running = false`,
  `HockeyTechMapper.classify` (`HockeyTechMapper.kt:343-401`) gives LIVE for 29246 and 29248, and INTERMISSION for 29241 (period 1, r = 0).
  Status 4/5 and `final` stay FINAL. `effectivePhase` (`DetailPollPolicy.kt:41-45`) returns the board's phase when the ranks tie, so the
  board does decide between LIVE and a break, as §15.1 says.
- **Cadence.** The `nextAt` maths (`DetailPollPolicy.kt:88-122`) gives `lastOk + 60 s` live and `lastOk + 120 s` in a break with the proposed
  `breakMs`. A break → play change reaches the repository through `SportsViewModel.followPhase` (`:928-941`, which fires on any phase change),
  so the "read at once" claim holds. Pre-game → live goes through `lagging()` and the 15 s floor (≤ 15 s, then 3 tries, then 60 s), as stated.
- **Zero with the hub closed.** `onLeft` (`SportsViewModel.kt:418-431`, called from `SportsScreen.kt:160`), `stopFetching` and `onCleared`
  all call `show(null)`, and `step()` cancels in flight. Background, screen off, Sports off and offline go through `DetailGate`. A card change
  cancels the old game's call (`applyShow`). With the hub closed, nothing polls a game that is not shown.
- **Budget.** About 1/min in play and 0.5/min in breaks, so about 115 for a full game, is what the loop produces (but see B4 for one leak).
- **Rules.** Text stays ≥ 22 design px (slots 24, summary 24, caption 22). The new strings give a reason and a next step. Nothing is persisted.
  The log line is `"{league} chl-detail → state"` only (`ChlDetailSource.logState`), and keys are registered with Redact. `DetailCadence.breakMs`
  is appended and defaulted to null, so NHL and NFL `intervalMs` are unchanged.

## Blocking findings

### B1. Ruling 1's four live slots do not fit, and the panel is hard-wired to three

- **Code:** `HubPanelModel.slots` is `List(3)` (`HubPanel.kt:178`, KDoc "always has three entries"), and `SportsScreen.kt:170` holds
  `List(3) { FocusRequester() }`. `HubSlotsRow` indexes `requesters[i]` (`HubPanel.kt:1207`), so a fourth slot throws.
- **Width:** the slots are content-sized (24 px SemiBold, pad 28 and gap 16 at Default; pad 20 and gap 12 at Largest). I measured them with
  the shipped `instrument_sans_semibold.ttf` advance widths:

  | Live set | Default | Largest | Inner width |
  |---|---|---|---|
  | + Follow · Channels (2) · Goals (3) · Box score | 729 | 742 | 664 |
  | Following ✓ · Channels (12) · Goals (10) · Box score | 785 | 812 | 664 |
  | Following ✓ · Watch · Goals (3) · Box score | 695 | 704 | 664 |
  | Following ✓ · Channels (12) · Box score (three slots) | 598 | 621 | 664 |

- **Required:** the lead re-rules on a three-slot live set. Making room for a fourth slot means changing `HubPanel.kt`, `SportsScreen.kt` and the
  slot metrics shared with NHL and NFL, which puts their goldens at risk. Recommended: **Follow/Retry · Channels · Box score** while live.
  - The panel's "Latest goal" line and the box score's line score and skater G/A carry the scoring.
  - Goals (n) comes back at the final, as it is today.
  - Alternative: Follow · Channels · Goals (n), with a "Box score" row appended to the CHL Goals sheet (a new `ScoringRow` kind; `GoalsSheet.kt`
    gains a branch). Either way, §15.2 Slots, §15.0 L2, §15.3, §15.7 tests and goldens, and §15.9 step 2 change.
- **Also update:** `slotSetKey`. A set that changes shape between live and final with focus in the panel must re-freeze, or the frozen live set
  survives into the final. Today it does survive, and with Box score in the live set that is harmless.

### B2. Ruling 1: the live box score needs a different repository contract from what §15.4 writes

§15.4 says live answers carry `box = null` and that `box()` stays unchanged. Under ruling 1 these must become:

1. **`ChlDetailSource`.** A single `summary(id)` path for LIVE, INTERMISSION and FINAL (today's `final(id)`), always with `box = Fetch.Ok(...)`.
   A live-hinted read that comes back status 4 is then also complete. Under §15.4's split it would cache a FINAL detail with no box, and the
   first Box score open would force a second read.
2. **`GameDetailRepositoryImpl.box()`** (`:461`). Allow LIVE and INTERMISSION for the CHL, and keep SCHEDULED, PRE and POSTPONED refused.
3. **The slot must remember the phase it was parsed at.** `boxFresh` (`:483-489`) returns true for any slot once the phase is FINAL. Between the
   board turning FINAL and the first final read, it would serve the **last live box** as the final's: the last goal and the final shots missing,
   and nothing replaces it while the sheet is open. Required: a slot from a non-FINAL parse never answers a FINAL request. Wait for, or force,
   the final read; the in-flight or next read already covers that.
4. **Refresh while the sheet is open.** `openBoxScore` (`SportsViewModel.kt:759-768`) is one-shot. Required, and WP-B needs the file:
   - while a CHL Box score sheet is open on a game in play, the view model re-asks `boxScore(id)` on each new `DetailState.Ready.fetchedAtMono`
     for that game;
   - that answer comes from the slot, with no request;
   - the sheet keeps its tab and focused row across the update. `BoxScoreSheet.kt:102` rebuilds its requesters when `rows.size` changes, for
     example when a second goalie gets seconds, which drops focus;
   - the sheet shows the shared "Stats from …" note when the detail is stale or failing.
   - Gate this on the CHL, or on "in play", so NHL and NFL behaviour and pixels do not move. Their box scores are final-only.
5. **Line score total.** `hockeyLineScore` (`BoxScoreSheet.kt:262-278`) uses the board's score for the T column. Live, the board is usually one
   read ahead, so "1st 1 · T 2" can appear. While not FINAL, the total must be the sum of the periods (the detail's own figure).
6. **What the live box shows** (spell it out in §15.3):
   - the line score for the periods played so far only (29248: 1st 1–2, shots 8–11; no "–" padding for later periods);
   - skaters as at the final (TOI column hidden; no league sends it);
   - goalies with `seconds > 0`: 29248 has Cholette SA 11 SV 9 TOI 16:05, and Camputaro SA 8 SV 7 TOI 16:05;
   - no "in net" marker (ruling 2).
   - C0 must add the live fixtures' expected `BoxScore`s to `ChlHubFixtures` so WP-B can build on them.

### B3. L6 (the detail's score in the headline) can make the score go backwards

- **Code:** `buildPanel` takes the detail's score when `ready.fetchedAtMono > card.anchorMono` (`SportsViewModel.kt:1062-1066`). The anchor is
  the overlay answer's receive time (`HockeyTechScoreSource.withOverlay`, ≤ 30 s, Firebase).
- **Body age:** the detail's body can be up to `max-age=60` old when it arrives. `HockeyTechHttp` does not read `Age`, and the source passes
  `ageS = 0`.
- **The failure:**
  1. a goal reaches the overlay at t = 5 (1–3);
  2. a detail received at t = 20 carries a cached body from t = −30 (1–2) and wins on receive time, so the headline drops to 1–3 → 1–2;
  3. it goes back to 1–3 at the next overlay.

  The followed game's score bug shows 1–3 throughout.
- **Required:** keep `ChlHubUi.detailCarriesScore = false` live (drop L6 and mapper rule 4). This is the simplest option and the board is the
  fresher source. If L6 is kept, the source must read `Age`, the rule must compare `receivedMono − Age` against the anchor, and a test must
  prove the headline never goes down. In §15.2, state that Goals (n), the Latest goal line and the box can trail the headline by one read.

### B4. The 4 h cap does not cover the Box score path

The cap lives only in `policyNextAt`. `boxFresh` and `isStale` still use `intervalMs` (60 s), so on a stuck game:

- every Box score open more than 60 s after the last read forces a read;
- the "Stats from" note shows permanently.

Required: put the cap inside `DetailPollPolicy` itself, as an effective interval (for example `intervalMs` takes `startUtcMs` and the clock, or a
`capped` fact). Policy, freshness and staleness then agree. Alternatively, `boxFresh` answers from the slot whenever no read is due yet
(`policyNextAt > now`). Add a test: on a stuck game, opening the sheet repeatedly makes no extra request.

## Non-blocking findings

1. **Shootout line fit.** "Shootout in progress. The QMJHL posts the result at the final." measures 674 px at Default and 809 at Largest, which
   is more than 664. It wraps and takes the Periods line. Shorten it (for example "Shootout in progress."), or give it a one-line fit rule and a test.
2. **The body is final before the board.** The panel's `live(g)` and `c.final` read the board's phase. For up to 30 s the live layout can show a
   FINAL detail: GWG tags in the Goals sheet, stars present. Either treat `d.fetchedPhase == FINAL` as final in `ChlHubUi`, or say it is accepted.
3. **`started` input.** Rule 1 should also pass `started = meta.flag("started")` (the mapper passes `false` today, `ChlDetailMapper.kt:446`), so an
   unverified status 3 mid-game reads as LIVE, as the board treats it.
4. **`max-age=60` is measured on finals only** (§1 table). Say in O1 that it is unverified for live bodies, and that faster reads may or may not
   return a newer body.
5. **Clock chip vs stats.** The pill (≤ 30 s) and the stats (≤ 60 s plus body age) visibly disagree after a period change: the pill reads "2nd 19:12"
   while the Periods line shows the 1st only. This is acceptable, but the stale note appears only at 2× the interval; say so in §15.2.
6. **`ChlHubRealMapperTest` (WP-B) runs the real mapper**, so any live cases in it depend on WP-A's rules 1–4. Move those cases to integration,
   or keep WP-B on `ChlHubFixtures` only.
7. **Tests to add to §15.7:**
   - WP-A: a live read in flight when the board turns FINAL (at most one extra read; the box comes from the final parse); a live-hinted read
     that returns status 4 (a FINAL detail with a box); the live box answered from the slot with no request; a live slot never answers FINAL;
     the B4 stuck-game test.
   - View-model level (WP-B): leaving the screen or tuning from the panel → `onLeft` → zero detail requests; an open live Box score refreshes
     from the slot and keeps focus.
8. **Ruling 2 (goalies in net and the PP marker are out).** No panel change is needed; §15 already leaves them out. Mark O8 and O10 closed by the
   ruling, and keep L4. The live box's goalie lines (ruling 1) are allowed, and they carry no in-net marker.
9. **Shots fallback.** Switching between the board's Shots fallback (failure with nothing cached) and the detail's SOG can make the row step
   backwards once. This is minor; it can be accepted.

## Work split

- After the changes, WP-A and WP-B still share no file, but WP-B gains `SportsViewModel.kt` (B2.4) and `BoxScoreSheet.kt` (B2.5 and the focus
  fix). WP-A keeps `ChlDetailSource.kt` and `GameDetailRepositoryImpl.kt` (B2.1–B2.3 and B4).
- If B4 is done in the policy, `DetailPollPolicy.kt` belongs to C0.
- **C0 must also freeze:**
  - the three-slot live set (B1);
  - the live `DetailAnswer.box` contract and the slot-phase rule (B2);
  - the live `BoxScore` expectations in `ChlHubFixtures`;
  - the L6 decision (B3), because `detailCarriesScore` is WP-B's and rule 4 is WP-A's.
- Commit 0 is then enough for parallel work.

## Edits to §15, in short

| § | Change |
|---|---|
| 15.0 | L2: the live slots per B1, and Box score offered live (ruling 1). L6: dropped or Age-based (B3). New: goalies in net and the PP marker are out (ruling 2). |
| 15.2 | Slots table per B1. Remove "Box score: final-only". Note what trails the headline. Fix the shootout line (N1). |
| 15.3 | Box score: offered live, with what it shows and how it refreshes (B2.4–B2.6). |
| 15.4 | Source: one `summary` path with a box. `box()` allowed live. Slot phase rule. The cap inside the policy (B4). "The box is never taken from a live parse" → "a live box never answers a FINAL request". |
| 15.5 | The body final before the board (N2). |
| 15.6 / 15.7 | The file moves above. The added tests (N7). Goldens: `chl-box-live-ohl` (29248). Remove `chl-goals-live-ohl` if Goals leaves the live set. |
| 15.9 | Step 2 per the new slot set; a step for an open live Box score refreshing; step 6 checks that the box after the final is the final's. |
| 15.10 | O8, O9 and O10 closed by the rulings. O1 notes that `max-age` was measured on finals only. |
