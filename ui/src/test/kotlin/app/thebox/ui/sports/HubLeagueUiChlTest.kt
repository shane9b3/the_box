package app.thebox.ui.sports

import androidx.test.core.app.ApplicationProvider
import app.thebox.core.guide.fakes.GuideFixtures
import app.thebox.core.sports.FailKind
import app.thebox.core.sports.GameClock
import app.thebox.core.sports.GamePhase
import app.thebox.core.sports.GameSnapshot
import app.thebox.core.sports.League
import app.thebox.core.sports.LeagueGroup
import app.thebox.core.sports.Market
import app.thebox.core.sports.PeriodKind
import app.thebox.core.sports.PowerPlay
import app.thebox.core.sports.Side
import app.thebox.core.sports.SportsFixtures
import app.thebox.core.sports.hub.ChannelCandidate
import app.thebox.core.sports.hub.ChlHubFixtures
import app.thebox.core.sports.hub.GameDetail
import app.thebox.core.sports.hub.MatchConfidence
import app.thebox.core.sports.hub.MatchReason
import app.thebox.core.sports.hub.Ranked
import app.thebox.ui.R
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (CHL hub P3) The six fixture games as the board would list them, with the commit-0 fakes ([ChlHubFixtures]) as their
 * details, and the panel model the view model builds. Shared by [HubLeagueUiChlTest], `ChlSheetsTest` and
 * `HubPanelFitTest`. [enabled] runs a block with `ChlHubUi.enabled` on (the build switch is still off until integration).
 */
internal object ChlHubTestKit {
    /** 2026-11-27T00:00:00Z (7:00 PM Eastern on the 26th). */
    const val START = 1_795_737_600_000L
    const val BEFORE = START - 7_200_000L
    const val AFTER = START + 4 * 3_600_000L

    private fun t(league: League, code: String, name: String, score: Int?, id: Int) =
        SportsFixtures.chlTeam(code, name, score, client = client(league), teamId = id)

    private fun client(league: League) = when (league) { League.WHL -> "whl"; League.QMJHL -> "lhjmq"; else -> "ohl" }

    private fun game(league: League, id: String, phase: GamePhase, away: app.thebox.core.sports.TeamLine, home: app.thebox.core.sports.TeamLine, finalKind: PeriodKind? = null) =
        SportsFixtures.chlGame(
            league = league, id = id, phase = phase, away = away, home = home,
            period = if (phase == GamePhase.FINAL) 3 else null, periodKind = if (phase == GamePhase.FINAL) PeriodKind.REG else null,
            clock = null, finalKind = finalKind, dayKey = "2026-11-26", startUtcMs = START,
        )

    fun preOhl(phase: GamePhase = GamePhase.SCHEDULED) = game(League.OHL, "29246", phase, t(League.OHL, "NIAG", "Niagara IceDogs", null, 20), t(League.OHL, "LDN", "London Knights", null, 14))
    fun preWhl() = game(League.WHL, "1023348", GamePhase.SCHEDULED, t(League.WHL, "CGY", "Calgary Hitmen", null, 202), t(League.WHL, "MH", "Medicine Hat Tigers", null, 206))
    fun preQmjhl() = game(League.QMJHL, "32953", GamePhase.SCHEDULED, t(League.QMJHL, "CHI", "Chicoutimi Saguenéens", null, 10), t(League.QMJHL, "NFL", "Newfoundland Regiment", null, 2))
    fun finalOhl() = game(League.OHL, "29239", GamePhase.FINAL, t(League.OHL, "OTT", "Ottawa 67's", 5, 7), t(League.OHL, "BAR", "Barrie Colts", 3, 6))
    fun finalWhl() = game(League.WHL, "1023337", GamePhase.FINAL, t(League.WHL, "RD", "Red Deer Rebels", 4, 210), t(League.WHL, "CGY", "Calgary Hitmen", 3, 202))
    fun finalQmjhl() = game(League.QMJHL, "32952", GamePhase.FINAL, t(League.QMJHL, "CHI", "Chicoutimi Saguenéens", 5, 10), t(League.QMJHL, "NFL", "Newfoundland Regiment", 4, 2), finalKind = PeriodKind.OT)
    fun liveOhl(): GameSnapshot = SportsFixtures.chlGame(
        id = "29239", away = t(League.OHL, "OTT", "Ottawa 67's", 2, 7), home = t(League.OHL, "BAR", "Barrie Colts", 2, 6), startUtcMs = START,
        clock = GameClock(622, running = true, inIntermission = false), powerPlay = PowerPlay(Side.HOME, app.thebox.core.sports.PowerPlayKind.ONE_MAN, 84),
    ).copy(extras = app.thebox.core.sports.BoardExtras(null, null, awayShots = 21, homeShots = 14))

    val channel = ChannelCandidate(
        GuideFixtures.channel(1, name = "TSN 3"), "Main", MatchConfidence.LIKELY,
        listOf(MatchReason.Broadcaster("TSN", Market.NATIONAL, "CA")), emptyList(), null,
    )
    val catchUp = channel.copy(airing = GuideFixtures.info(100, 280))

    fun model(
        g: GameSnapshot,
        d: GameDetail?,
        kind: DetailKind = if (d != null) DetailKind.READY else DetailKind.LOADING,
        failure: FailKind? = null,
        now: Long = if (g.phase == GamePhase.FINAL) AFTER else BEFORE,
        match: MatchState = MatchState.Done(listOf(if (g.phase == GamePhase.FINAL) catchUp else channel)),
    ): HubPanelModel {
        val base = HubPanelModel(g, detail = d, detailKind = kind, failure = failure, nowMs = now, match = match, imminent = g.phase != GamePhase.SCHEDULED)
        return base.copy(slots = HubSlots.default(HubSlots.Ctx(g, false, d, failure, match, false, now)))
    }

    inline fun <T> enabled(block: () -> T): T {
        val was = ChlHubUi.enabled
        ChlHubUi.enabled = true
        try { return block() } finally { ChlHubUi.enabled = was }
    }

    // ------------------------------------------------------------------ (CHL live WP-B, §15) the three live captures' boards

    /** Half an hour after the start: the live games' `nowMs`. */
    const val LIVE_NOW = START + 1_800_000L

    private fun liveGame(league: League, id: String, away: app.thebox.core.sports.TeamLine, home: app.thebox.core.sports.TeamLine, clock: GameClock, phase: GamePhase = GamePhase.LIVE, periodKind: PeriodKind = PeriodKind.REG) =
        SportsFixtures.chlGame(league = league, id = id, phase = phase, away = away, home = home, period = 1, periodKind = periodKind, clock = clock, dayKey = "2026-11-26", startUtcMs = START)

    /** OHL 29246 NIAG @ LDN, 1st 16:43 left, 0–0 (the board). */
    fun live29246() = liveGame(League.OHL, "29246", t(League.OHL, "NIAG", "Niagara IceDogs", 0, 20), t(League.OHL, "LDN", "London Knights", 0, 14), GameClock(1003, running = true, inIntermission = false))
    /** OHL 29248 OSH @ SOO, 1st 3:55 left; the board's score [a]–[h] (the capture's 1–2). */
    fun live29248(a: Int = 1, h: Int = 2) = liveGame(League.OHL, "29248", t(League.OHL, "OSH", "Oshawa Generals", a, 12), t(League.OHL, "SOO", "Soo Greyhounds", h, 16), GameClock(235, running = true, inIntermission = false))
    /** OHL 29241 NB @ BRAM in the 1st intermission, 0–0. */
    fun int29241() = liveGame(League.OHL, "29241", t(League.OHL, "NB", "North Bay Battalion", 0, 30), t(League.OHL, "BRAM", "Brampton Steelheads", 0, 31), GameClock(0, running = false, inIntermission = true), phase = GamePhase.INTERMISSION)
    /** A QMJHL game in play (CHI @ NFL, 1–2), for the Hits row. */
    fun liveQmjhl() = liveGame(League.QMJHL, "32999", t(League.QMJHL, "CHI", "Chicoutimi Saguenéens", 1, 10), t(League.QMJHL, "NFL", "Newfoundland Regiment", 2, 2), GameClock(235, running = true, inIntermission = false))
    /** A WHL game in play (CGY @ MH, 0–0). */
    fun liveWhl() = liveGame(League.WHL, "1023399", t(League.WHL, "CGY", "Calgary Hitmen", 0, 202), t(League.WHL, "MH", "Medicine Hat Tigers", 0, 206), GameClock(1003, running = true, inIntermission = false))

    /** 29248's live detail as a QMJHL body with Hits 12–9 (no QMJHL live capture yet, R7: the row only when present). */
    fun liveQmjhlDetail(): GameDetail = ChlHubFixtures.liveGoalsOhl29248().let { d ->
        d.copy(id = app.thebox.core.sports.GameId(League.QMJHL, "32999"), gameStats = d.gameStats + app.thebox.core.sports.hub.StatRow(app.thebox.core.sports.hub.StatKind.HITS, app.thebox.core.sports.hub.StatValue.Count(12), app.thebox.core.sports.hub.StatValue.Count(9)), venue = "Centre Georges-Vézina")
    }

    /** 29246's live detail as a WHL body without faceoffs (an untracked value is omitted, never shown as zero). */
    fun liveWhlDetail(): GameDetail = ChlHubFixtures.liveOhl29246().let { d ->
        d.copy(id = app.thebox.core.sports.GameId(League.WHL, "1023399"), gameStats = d.gameStats.filter { it.kind != app.thebox.core.sports.hub.StatKind.FACEOFF_PCT })
    }

    /** A live panel model: [now] half an hour in. */
    fun liveModel(g: GameSnapshot, d: GameDetail?, kind: DetailKind = if (d != null) DetailKind.READY else DetailKind.LOADING, failure: FailKind? = null, match: MatchState = MatchState.Done(listOf(channel))) =
        model(g, d, kind, failure, now = LIVE_NOW, match = match)

    /** Runs [block] with both switches on (`ChlHubUi.liveEnabled` through its test-only override). */
    inline fun <T> live(block: () -> T): T {
        val was = ChlHubUi.enabled
        val wasLive = ChlHubUi.liveEnabled
        ChlHubUi.enabled = true
        ChlHubUi.liveEnabled = true
        try { return block() } finally { ChlHubUi.liveEnabled = wasLive; ChlHubUi.enabled = was }
    }

    /**
     * (CHL live integration, §15.13) Runs [block] with the hub on and the live switch **off**: the kill switch's off
     * position, stated explicitly now that the build default is on.
     */
    inline fun <T> liveOff(block: () -> T): T {
        val was = ChlHubUi.enabled
        val wasLive = ChlHubUi.liveEnabled
        ChlHubUi.enabled = true
        ChlHubUi.liveEnabled = false
        try { return block() } finally { ChlHubUi.liveEnabled = wasLive; ChlHubUi.enabled = was }
    }
}

/**
 * (CHL hub P3, docs/design/m6-chl-hub.md §2, §8 `HubLeagueUiChlTest`) The CHL panel per phase from the commit-0 fakes:
 * rows, summary, caption and slots with the design's worked values; the final slot orders (catch-up, none, failed); the
 * postponed reason; the failure texts naming the league; live and the switched-off panel exactly as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubLeagueUiChlTest {
    private val res = ApplicationProvider.getApplicationContext<android.content.Context>().resources
    private var locale: Locale? = null
    private val k = ChlHubTestKit

    @Before fun pin() { locale = Locale.getDefault(); Locale.setDefault(Locale.US); ChlHubUi.enabled = true }
    @After fun unpin() { locale?.let { Locale.setDefault(it) }; ChlHubUi.enabled = app.thebox.core.sports.SportsConstants.CHL_HUB_ENABLED }

    private val wide: Measure = { _, _, _ -> 1f }
    private fun s(id: Int, vararg a: Any) = res.getString(id, *a)
    private fun content(m: HubPanelModel) = HubPanelContents.build(res, m, clock24 = false, factor = 1f, measure = wide, locale = Locale.US)!!
    private fun labels(m: HubPanelModel) = m.slots.map { if (it.action == null) "" else slotText(res, it) }

    @Test fun theChlRoutesToItsHubWithTheHockeyTechSource() {
        assertTrue(HubLeagues.of(LeagueGroup.CHL) === ChlHubUi)
        assertTrue(ChlHubUi.detailed)
        assertEquals(HubSource.HOCKEYTECH, ChlHubUi.source)
        assertFalse(ChlHubUi.detailCarriesScore)
        assertFalse(ChlHubUi.cardHighlights(k.finalOhl(), ChlHubFixtures.finalOhl29239(), k.AFTER))
        assertTrue(ChlHubUi.clipRefs(k.finalOhl(), ChlHubFixtures.finalOhl29239(), emptyMap(), goalsOpen = true).isEmpty())
    }

    // ------------------------------------------------------------------ pre-game (§2.1, §2.2)

    @Test fun ohlPreGameRowsCarryEveryRank() {
        val c = content(k.model(k.preOhl(), ChlHubFixtures.preOhl29246()))
        assertEquals(s(R.string.sports_hub_stats_season), c.headerCentre)
        assertEquals(listOf("Record", "Last 10", "Goals for per game", "Goals against per game", "Power play %", "Penalty kill %"), c.rows.map { it.label })
        assertEquals(listOf("10-10-3-0", "3-5-2-0", "3.09 (15th)", "4.04 (18th)", "17.0% (19th)", "70.9% (18th)"), c.rows.map { it.away })
        // LDN GA 87/24 = 3.625 → "3.63" (HALF_UP); PP 19/87 shares 9th.
        assertEquals(listOf("13-8-1-2", "4-5-0-1", "3.75 (8th)", "3.63 (12th)", "21.8% (9th)", "68.3% (20th)"), c.rows.map { it.home })
        assertEquals(listOf(null, null, Side.HOME, Side.HOME, Side.HOME, Side.AWAY), c.rows.map { it.better })
        assertNull(c.error); assertNull(c.moreSoon); assertFalse(c.loading)
        assertEquals(listOf("First meeting this season", "Points leaders · Edgar 22 · Zocco 27"), c.summary.map { it.text })
        assertEquals(listOf("Follow", "Channels (1)", "Matchup"), labels(k.model(k.preOhl(), ChlHubFixtures.preOhl29246())))
        assertTrue(k.model(k.preOhl(), ChlHubFixtures.preOhl29246()).slots[2].usable)
    }

    @Test fun whlPreGameRowsWithoutTheUncapturedRanks() {
        val c = content(k.model(k.preWhl(), ChlHubFixtures.preWhl1023348()))
        assertEquals(listOf("13-9-1-1", "5-3-1-1", "4.08", "3.58", "25.3% (5th)", "82.2% (6th)"), c.rows.map { it.away })
        assertEquals(listOf("14-6-1-2", "7-1-1-1", "4.09", "3.13", "24.6% (8th)", "82.5% (4th)"), c.rows.map { it.home })
        assertEquals(listOf("Season series · CGY leads 2–1", "Points leaders · Sanderson 31 · Ruck 33"), c.summary.map { it.text })
    }

    @Test fun qmjhlPreGameRows() {
        val c = content(k.model(k.preQmjhl(), ChlHubFixtures.preQmjhl32953()))
        assertEquals("3.64 (7th)", c.rows[2].away); assertEquals("3.36 (9th)", c.rows[3].away)
        assertEquals("3.38 (11th)", c.rows[2].home); assertEquals("3.15 (7th)", c.rows[3].home)
        // 17/80 = 0.2125: the formatter's own rounding of the 0..1 rate, pinned.
        assertEquals(HubPanelContents.pct(0.2125), c.rows[4].away)
        assertEquals(listOf("14.4%", "84.9%", "77.5%"), listOf(c.rows[4].home, c.rows[5].away, c.rows[5].home))
        assertEquals(listOf("Season series · CHI leads 1–0", "Points leaders · Lecompte 29 · Goguen 27"), c.summary.map { it.text })
    }

    @Test fun aPartialAnswerShowsTheValuesWithoutRanksAndNoError() {
        val d = ChlHubFixtures.preOhl29246()
        val s = d.season!!
        fun bare(r: Ranked?) = r?.copy(rank = null)
        val partial = d.copy(season = s.copy(awayGf = bare(s.awayGf), homeGf = bare(s.homeGf), awayPp = bare(s.awayPp), homePp = bare(s.homePp)))
        val c = content(k.model(k.preOhl(), partial))
        assertEquals("3.09", c.rows[2].away); assertEquals("21.8%", c.rows[4].home)
        assertEquals("4.04 (18th)", c.rows[3].away)
        assertNull(c.error); assertNull(c.note)
    }

    @Test fun preGameLoadingAndFailing() {
        val loading = content(k.model(k.preOhl(), null))
        assertTrue(loading.loading)
        assertEquals(6, loading.rows.size)
        assertTrue(loading.rows.all { it.away == "–" && it.home == "–" })
        assertTrue("Matchup waits for the detail", !k.model(k.preOhl(), null).slots[2].enabled)
        val refused = content(k.model(k.preOhl(), null, DetailKind.FAILED, FailKind.REFUSED))
        assertEquals(s(R.string.sports_hub_error_detail_limited_chl, "OHL"), refused.error)
        val retry = k.model(k.preWhl(), null, DetailKind.FAILED, FailKind.TIMEOUT)
        assertEquals(SlotAction.RETRY, retry.slots[0].action)
        assertEquals("Couldn't load game stats from the WHL. Trying again automatically. Select Retry to try now.", content(retry).error)
        val changed = content(k.model(k.preQmjhl(), null, DetailKind.FAILED, FailKind.BAD_BODY))
        assertEquals(s(R.string.sports_hub_error_detail_changed_chl, "QMJHL"), changed.error)
        // Frozen slots (slot 1 still Follow): Back, then OK, then Retry.
        val frozen = k.model(k.preOhl(), null, DetailKind.FAILED, FailKind.TIMEOUT).let { it.copy(slots = k.model(k.preOhl(), null).slots) }
        assertEquals(s(R.string.sports_hub_error_detail_back_chl, "OHL"), content(frozen).error)
    }

    // ------------------------------------------------------------------ final (§2.1–§2.4)

    @Test fun ohlFinalWithACatchUpAiring() {
        val m = k.model(k.finalOhl(), ChlHubFixtures.finalOhl29239())
        val c = content(m)
        assertEquals(s(R.string.sports_hub_stats_team), c.headerCentre)
        assertEquals(listOf("Shots on goal", "Power play", "Faceoff %", "Penalty minutes"), c.rows.map { it.label })
        assertEquals(listOf("38", "2/4", "53.2%", "6"), c.rows.map { it.away })
        assertEquals(listOf("21", "0/2", "46.8%", "10"), c.rows.map { it.home })
        assertEquals("fewer penalty minutes is better", Side.AWAY, c.rows[3].better)
        assertEquals(
            listOf("Game-winning goal · Dietsch (2nd) from Houben, 3rd period 10:53.", "Stars: Manza, Bowes, Dietsch"),
            c.summary.map { it.text },
        )
        assertEquals("Sadlon Arena · Attendance 2,801", (c.media as MediaSpec.Art).caption)
        assertEquals(listOf("Watch from start", "Goals (8)", "Box score"), labels(m))
        assertTrue(m.slots.all { it.usable })
        assertTrue("the catch-up airing's line", c.channelLine != null)
    }

    @Test fun whlFinalWithoutCatchUpHasGoalsFirst() {
        val m = k.model(k.finalWhl(), ChlHubFixtures.finalWhl1023337(), match = MatchState.Done(emptyList()))
        val c = content(m)
        assertEquals(listOf("Goals (7)", "Box score", ""), labels(m))
        assertEquals(0, m.firstEnabled)
        assertEquals(listOf("36", "1/2", "44.3%", "10"), c.rows.map { it.away })
        assertEquals("Game-winning goal · Hamilton (17th) from Andersen and Kuzma, 3rd period 19:25.", c.summary[0].text)
        assertEquals("Stars: Hamilton, Kuzma, Anaka", c.summary[1].text)
        assertEquals("Scotiabank Saddledome - Calgary, AB · Attendance 2,226", (c.media as MediaSpec.Art).caption)
    }

    @Test fun qmjhlOvertimeFinalHasHits() {
        val c = content(k.model(k.finalQmjhl(), ChlHubFixtures.finalOtQmjhl32952()))
        assertEquals("Hits", c.rows.last().label)
        assertEquals("2" to "10", c.rows.last().away to c.rows.last().home)
        assertEquals(5, c.rows.size)
        assertEquals("Game-winning goal · Dubé (4th) from Dufour and Hartl, OT period 4:16.", c.summary[0].text)
        assertEquals("Stars: Dubé, Lecompte, Norman", c.summary[1].text)
        assertEquals("Mary Brown's Centre · Attendance 4,852", (c.media as MediaSpec.Art).caption)
    }

    @Test fun theFinalCaptionIsTheVenueAloneWithoutAttendance() {
        val c = content(k.model(k.finalOhl(), ChlHubFixtures.finalOhl29239().copy(attendance = null)))
        assertEquals("Sadlon Arena", (c.media as MediaSpec.Art).caption)
    }

    @Test fun aFailedFinalPutsRetryAfterWatchFromStart() {
        val g = k.finalOhl()
        val withCatchUp = k.model(g, null, DetailKind.FAILED, FailKind.TIMEOUT)
        assertEquals(listOf(SlotAction.WATCH_FROM_START, SlotAction.RETRY, SlotAction.GOALS), withCatchUp.slots.map { it.action })
        val c = content(withCatchUp)
        assertEquals(s(R.string.sports_hub_error_detail_retry_chl, "OHL"), c.error)
        val none = k.model(g, null, DetailKind.FAILED, FailKind.IO, match = MatchState.Done(emptyList()))
        assertEquals(listOf(SlotAction.RETRY, SlotAction.GOALS, SlotAction.BOX_SCORE), none.slots.map { it.action })
        assertFalse("no goals yet", none.slots[1].enabled)
        assertTrue(none.slots[2].usable)
        // The board's Shots row stays while the final has no detail; the failure is then the summary.
        val boarded = g.copy(extras = app.thebox.core.sports.BoardExtras(null, null, awayShots = 38, homeShots = 21))
        val b = content(k.model(boarded, null, DetailKind.FAILED, FailKind.TIMEOUT))
        assertEquals(listOf("Shots"), b.rows.map { it.label })
        assertNull(b.error)
        assertEquals(s(R.string.sports_hub_error_detail_retry_chl, "OHL"), b.summary[0].text)
        val loading = content(k.model(boarded, null))
        assertEquals(listOf("Shots"), loading.rows.map { it.label })
        assertTrue(loading.summary.isEmpty())
    }

    // ------------------------------------------------------------------ postponed, live, switched off

    @Test fun postponedIsTheBoardStateWithAReasonLineAndNoSlots() {
        val m = k.model(k.preOhl(GamePhase.POSTPONED), null, DetailKind.LOADING, match = MatchState.Idle)
        val c = content(m)
        assertEquals(s(R.string.sports_hub_postponed_chl, "OHL"), c.summary[0].text)
        assertTrue(c.rows.isEmpty()); assertNull(c.error); assertNull(c.moreSoon)
        assertTrue(m.slots.all { it.action == null })
    }

    @Test fun withTheLiveSwitchOffLiveIsTodaysBoardPanel() = k.liveOff {
        val g = k.liveOhl()
        val on = content(k.model(g, null, DetailKind.BOARD_ONLY))
        val off = ChlHubUi.enabled.let { ChlHubUi.enabled = false; try { content(k.model(g, null, DetailKind.BOARD_ONLY)) } finally { ChlHubUi.enabled = true } }
        assertEquals(off.rows, on.rows)
        assertEquals(off.summary, on.summary)
        assertEquals(off.media, on.media)
        assertEquals(listOf("Shots", "Power play"), on.rows.map { it.label })
        assertEquals(listOf("Follow", "Channels (1)", ""), labels(k.model(g, null, DetailKind.BOARD_ONLY)))
    }

    @Test fun switchedOffEveryPhaseIsTodaysPanel() {
        ChlHubUi.enabled = false
        val fin = k.model(k.finalOhl(), null, DetailKind.BOARD_ONLY)
        assertEquals(listOf(SlotAction.WATCH_FROM_START, null, null), fin.slots.map { it.action })
        val pre = k.model(k.preOhl(), null, DetailKind.BOARD_ONLY)
        assertEquals(listOf(SlotAction.FOLLOW, SlotAction.CHANNEL, null), pre.slots.map { it.action })
        assertEquals(s(R.string.sports_hub_more_soon_chl), content(pre).moreSoon)
        assertEquals(HubSource.NONE, ChlHubUi.source)
        assertNull(ChlHubUi.boxScoreError(res, k.finalOhl()))
        assertTrue(ChlHubUi.scoringRows(res, k.finalOhl(), ChlHubFixtures.finalOhl29239(), emptyMap(), emptyList(), 0L, true).isEmpty())
    }

    // ------------------------------------------------------------------ the Goals rows and the box error (§3.2, §3.3)

    @Test fun theGoalsRowsCarryAssistsStrengthAndTheWinnerWithoutVideo() {
        val rows = ChlHubUi.scoringRows(res, k.finalOhl(), ChlHubFixtures.finalOhl29239(), emptyMap(), listOf(k.catchUp), 0L, true)
        val events = rows.filterIsInstance<ScoringRow.Event>()
        assertEquals(8, events.size)
        assertTrue(events.all { it.noVideo && it.clip == null })
        assertEquals("M. Manza (6) · PP", events[1].line1)
        assertEquals("1st 15:36 · Tied 1–1 · Bowes, Ruml", events[1].line2)
        assertEquals("S. Mogull (8)", events[4].line1)
        assertEquals("2nd 14:36 · BAR leads 3–2 · Matheson", events[4].line2)
        assertEquals("K. Dietsch (2) · Game-winning goal", events[6].line1)
        assertEquals("3rd 10:53 · OTT leads 4–3 · Houben", events[6].line2)
        assertEquals("https://headshots.test/ohl/8975.jpg", (events[6].icon as RowIcon.Headshot).url)
        assertTrue(rows.last() is ScoringRow.CatchUp)
        // Unassisted (QMJHL Arsenault, short-handed): no assists part.
        val q = ChlHubUi.scoringRows(res, k.finalQmjhl(), ChlHubFixtures.finalOtQmjhl32952(), emptyMap(), emptyList(), 0L, true).filterIsInstance<ScoringRow.Event>()
        assertEquals("L. Arsenault (13) · SH", q[0].line1)
        assertEquals("1st 6:36 · NFL leads 1–0", q[0].line2)
        assertEquals("OT 4:16 · CHI leads 5–4 · Dufour, Hartl", q.last().line2)
    }

    /** (CHL hub fix pass, UI review B3) A grey Matchup or Goals slot speaks a reason naming the league; usable slots none. */
    @Test fun greySlotsSpeakAReasonNamingTheLeague() {
        fun reasons(m: HubPanelModel) = ChlHubUi.slotReasons(res, m, m.slots)
        val loading = k.model(k.preOhl(), null)
        assertFalse(loading.slots[2].enabled)
        assertEquals(listOf(null, null, "Matchup details from the OHL are still loading. Try again in a moment."), reasons(loading))
        val failed = k.model(k.preWhl(), null, DetailKind.FAILED, FailKind.TIMEOUT)
        assertEquals("The WHL didn't send the matchup details. It tries again on its own; check back shortly.", reasons(failed)[2])
        val empty = ChlHubFixtures.preQmjhl32953().copy(leaders = emptyList(), goalies = null, recent = emptyList(), series = null)
        val none = k.model(k.preQmjhl(), empty)
        if (!none.slots[2].enabled) assertEquals("The QMJHL hasn't posted matchup details for this game yet. Check back closer to puck drop.", reasons(none)[2])
        assertEquals("a usable Matchup has no reason", listOf<String?>(null, null, null), reasons(k.model(k.preOhl(), ChlHubFixtures.preOhl29246())))
        // A final without goals yet (detail loading): Goals is grey and says so; Box score is always usable.
        val final = k.model(k.finalWhl(), null)
        val gi = final.slots.indexOfFirst { it.action == SlotAction.GOALS }
        assertFalse(final.slots[gi].enabled)
        assertEquals("Goals from the WHL are still loading. Try again in a moment.", reasons(final)[gi])
        val finalNone = k.model(k.finalWhl(), ChlHubFixtures.finalWhl1023337().copy(goals = emptyList()))
        assertEquals("The WHL lists no goals for this game.", reasons(finalNone)[finalNone.slots.indexOfFirst { it.action == SlotAction.GOALS }])
        // Spoken in the slot description: "<label>, unavailable. <reason>".
        val descs = slotDescriptions(res, loading.slots, slotReasonsOf(res, loading, null), beyondChannels = false)
        assertTrue(descs[2], descs[2].contains("Matchup details from the OHL are still loading"))
    }

    /** (CHL hub fix pass, UI review B4) The points leaders line keeps a multi-word surname and drops a suffix. */
    @Test fun thePointsLeadersSurnameKeepsAllItsWordsAndDropsASuffix() {
        assertEquals("Van Der Berg", ChlHubUi.leaderSurname("J. Van Der Berg"))
        assertEquals("Smith", ChlHubUi.leaderSurname("A. Smith Jr."))
        assertEquals("Smith", ChlHubUi.leaderSurname("A. Smith, Jr."))
        assertEquals("Smith", ChlHubUi.leaderSurname("A. Smith III"))
        assertEquals("St. Louis", ChlHubUi.leaderSurname("M. St. Louis"))
        assertEquals("Edgar", ChlHubUi.leaderSurname("R. Edgar"))
        assertEquals("a name without an initial is taken whole", "Van Der Berg", ChlHubUi.leaderSurname("Van Der Berg"))
        assertEquals("Ivy", ChlHubUi.leaderSurname("J. Ivy"))
        val d = ChlHubFixtures.preOhl29246()
        val p = d.leaders.first()
        val named = d.copy(leaders = listOf(p.copy(away = p.away!!.copy(name = "J. Van Der Berg"), home = p.home!!.copy(name = "A. Smith Jr."))))
        val line = ChlHubUi.summary(res, k.model(k.preOhl(), named), k.preOhl(), HubName("NIAG", "IceDogs"), HubName("LDN", "Knights"), wide, 1f)
            .lines.first { it.label == s(R.string.sports_hub_summary_points_leaders_season) }
        val sep = s(R.string.sports_hub_summary_sep)
        assertEquals(line.label + sep + "Van Der Berg ${p.away!!.value}" + sep + "Smith ${p.home!!.value}", line.text)
    }

    // ================================================================== (CHL live WP-B, docs/design/m6-chl-hub.md §15.3, §15.4)

    private fun live(m: () -> Unit) = k.live(m)
    private fun panelOf(g: GameSnapshot, d: GameDetail?, kind: DetailKind = if (d != null) DetailKind.READY else DetailKind.LOADING, failure: FailKind? = null) =
        k.liveModel(g, d, kind, failure)

    @Test fun live29248ShowsTeamStatsTheLatestGoalAndThePeriods() = live {
        val m = panelOf(k.live29248(), ChlHubFixtures.liveGoalsOhl29248())
        val c = content(m)
        assertEquals(s(R.string.sports_hub_stats_team), c.headerCentre)
        assertEquals(listOf("Shots on goal", "Power play", "Faceoff %", "Penalty minutes"), c.rows.map { it.label })
        assertEquals(listOf("8", "0/1", "61.1%", "2"), c.rows.map { it.away })
        assertEquals(listOf("11", "1/1", "38.9%", "2"), c.rows.map { it.home })
        assertFalse(c.loading); assertNull(c.error); assertNull(c.note); assertNull(c.moreSoon)
        assertEquals(listOf("Latest goal · Hayes (12th) from Fitzgerald and Daley Jr, 1st period 16:05.", "Periods · 1st 1–2"), c.summary.map { it.text })
        assertTrue("line 1 is one line", c.summary[0].oneLine)
        assertEquals("GFL Memorial Gardens", (c.media as MediaSpec.Art).caption)
        assertEquals(listOf("Follow", "Channels (1)", "Goals (3)"), labels(m))
        assertTrue(m.slots.all { it.usable })
        // No power-play countdown row and no goalies in net (L4, R5).
        assertFalse(c.rows.any { it.label == s(R.string.sports_hub_stat_power_play) && it.away.contains(":") })
    }

    @Test fun live29246WithoutGoalsHasThePeriodsLineAloneAndGoalsStillEnabled() = live {
        val m = panelOf(k.live29246(), ChlHubFixtures.liveOhl29246())
        val c = content(m)
        assertEquals(listOf("3", "0/0", "20.0%", "0"), c.rows.map { it.away })
        assertEquals(listOf("0", "0/0", "80.0%", "0"), c.rows.map { it.home })
        assertEquals(listOf("Periods · 1st 0–0"), c.summary.map { it.text })
        assertEquals("Canada Life Place", (c.media as MediaSpec.Art).caption)
        assertEquals(listOf("Follow", "Channels (1)", "Goals"), labels(m))
        assertEquals(SlotAction.GOALS, m.slots[2].action)
        assertTrue("Goals is enabled at 0 goals (R1)", m.slots[2].usable)
        assertEquals(listOf<String?>(null, null, null), ChlHubUi.slotReasons(res, m, m.slots))
    }

    @Test fun theIntermission29241HasTheSameRowsAndSlots() = live {
        val m = panelOf(k.int29241(), ChlHubFixtures.intOhl29241())
        val c = content(m)
        assertEquals(listOf("8", "0/2", "37.5%", "2"), c.rows.map { it.away })
        assertEquals(listOf("7", "0/1", "62.5%", "4"), c.rows.map { it.home })
        assertEquals(listOf("Periods · 1st 0–0"), c.summary.map { it.text })
        assertEquals("CAA Centre", (c.media as MediaSpec.Art).caption)
        assertEquals(listOf(SlotAction.FOLLOW, SlotAction.CHANNEL, SlotAction.GOALS), m.slots.map { it.action })
        assertTrue(m.slots[2].usable)
    }

    @Test fun theQmjhlHasHitsAndAWhlBodyWithoutFaceoffsOmitsTheRow() = live {
        val q = content(panelOf(k.liveQmjhl(), k.liveQmjhlDetail()))
        assertEquals(listOf("Shots on goal", "Power play", "Faceoff %", "Penalty minutes", "Hits"), q.rows.map { it.label })
        assertEquals("12" to "9", q.rows.last().away to q.rows.last().home)
        val w = content(panelOf(k.liveWhl(), k.liveWhlDetail()))
        assertEquals("no Faceoff % row, never 0", listOf("Shots on goal", "Power play", "Penalty minutes"), w.rows.map { it.label })
    }

    @Test fun loadingShowsTheBoardShotsOrTheBlankRows() = live {
        val blank = content(panelOf(k.live29246(), null))
        assertTrue(blank.loading)
        assertEquals(listOf("Shots on goal", "Power play", "Faceoff %", "Penalty minutes"), blank.rows.map { it.label })
        assertTrue(blank.rows.all { it.away == "–" && it.home == "–" })
        assertTrue(blank.summary.isEmpty())
        val boarded = k.live29246().copy(extras = app.thebox.core.sports.BoardExtras(null, null, awayShots = 3, homeShots = 0))
        val shots = content(panelOf(boarded, null))
        assertEquals(listOf("Shots"), shots.rows.map { it.label })
        assertTrue(shots.summary.isEmpty())
        // A pre-game detail still cached from before puck drop is no live detail: the loading form, and Goals still usable.
        val cached = panelOf(k.live29246(), ChlHubFixtures.preOhl29246())
        val cc = content(cached)
        assertTrue(cc.loading)
        assertEquals(4, cc.rows.size)
        assertTrue(cc.summary.isEmpty())
        assertTrue(cached.slots[2].usable)
        assertEquals(listOf(ScoringRow.Info(s(R.string.sports_hub_reason_goals_loading_chl, "OHL")), ScoringRow.BoxScoreLink(s(R.string.sports_hub_row_box_score_live))),
            ChlHubUi.scoringRows(res, k.live29246(), ChlHubFixtures.preOhl29246(), emptyMap(), emptyList(), 0L, true))
    }

    @Test fun aFailureWithNothingCachedSaysWhyAndPutsRetryFirst() = live {
        val m = panelOf(k.live29248(), null, DetailKind.FAILED, FailKind.TIMEOUT)
        assertEquals(listOf(SlotAction.RETRY, SlotAction.CHANNEL, SlotAction.GOALS), m.slots.map { it.action })
        assertTrue("Goals still opens the sheet, which says why", m.slots[2].usable)
        val c = content(m)
        assertTrue(c.rows.isEmpty())
        assertEquals(s(R.string.sports_hub_error_detail_retry_chl, "OHL"), c.error)
        // With the board's Shots row: the row stays and the failure is the summary.
        val boarded = k.live29248().copy(extras = app.thebox.core.sports.BoardExtras(null, null, awayShots = 8, homeShots = 11))
        val b = content(panelOf(boarded, null, DetailKind.FAILED, FailKind.TIMEOUT))
        assertEquals(listOf("Shots"), b.rows.map { it.label })
        assertNull(b.error)
        assertEquals(s(R.string.sports_hub_error_detail_retry_chl, "OHL"), b.summary[0].text)
        // Refused: the limited text, no Retry.
        val refused = panelOf(k.live29248(), null, DetailKind.FAILED, FailKind.REFUSED)
        assertEquals(SlotAction.FOLLOW, refused.slots[0].action)
        assertEquals(s(R.string.sports_hub_error_detail_limited_chl, "OHL"), content(refused).error)
        assertEquals(s(R.string.sports_hub_reason_goals_failed_chl, "OHL"), ChlHubUi.liveGoalsNote(res, k.live29248(), failed = true))
        assertEquals(s(R.string.sports_hub_reason_goals_loading_chl, "OHL"), ChlHubUi.liveGoalsNote(res, k.live29248(), failed = false))
    }

    @Test fun aFailureWithACachedLiveDetailKeepsItsRowsWithTheStatsFromNote() = live {
        val g = k.live29248()
        val d = ChlHubFixtures.liveGoalsOhl29248()
        val at = k.LIVE_NOW - 300_000L
        val base = HubPanelModel(g, detail = d, detailKind = DetailKind.READY, failing = true, statsAtMs = at, nowMs = k.LIVE_NOW, match = MatchState.Done(listOf(k.channel)), imminent = true)
        val m = base.copy(slots = HubSlots.default(HubSlots.Ctx(g, false, d, null, base.match, false, k.LIVE_NOW)))
        val c = content(m)
        assertEquals(listOf("8", "0/1", "61.1%", "2"), c.rows.map { it.away })
        assertEquals(s(R.string.sports_hub_stats_from, SportsText.startTime(at, false, Locale.US)), c.note)
        assertEquals("Periods · 1st 1–2", c.summary[1].text)
    }

    @Test fun aShootoutInProgressIsOneLineAndThePeriodsHaveNoSoColumn() = live {
        val d = ChlHubFixtures.liveGoalsOhl29248().let { it.copy(awayScore = null, homeScore = null, periods = it.periods + app.thebox.core.sports.hub.PeriodScore(app.thebox.core.sports.PeriodLabel(PeriodKind.SO, 1), 0, 0)) }
        val so = k.live29248().copy(periodKind = PeriodKind.SO)
        val c = content(panelOf(so, d))
        assertEquals(listOf(s(R.string.sports_hub_shootout_live), "Periods · 1st 1–2"), c.summary.map { it.text })
        assertTrue(c.summary[0].oneLine)
        // The body's own flag (no score: mapper rule 4) says so too while the board still reads OT.
        assertEquals(s(R.string.sports_hub_shootout_live), content(panelOf(k.live29248(), d)).summary[0].text)
        // (Integration) A body with no score and no periods at all says nothing about a shootout.
        val bare = d.copy(periods = emptyList(), goals = emptyList())
        assertTrue(content(panelOf(k.live29248(), bare)).summary.none { it.text == s(R.string.sports_hub_shootout_live) })
    }

    @Test fun theLatestGoalTakesTheFirstFormThatFitsAndIsSpokenInFull() = live {
        val hayes = ChlHubFixtures.liveGoalsOhl29248().goals.last()
        val full = "Latest goal · Hayes (12th) from Fitzgerald and Daley Jr, 1st period 16:05."
        assertEquals(full, ChlHubUi.latestGoalLine(res, hayes, wide).text)
        // A line that only fits without "goal" and the ordinal: the short assisted form, spoken as the sentence.
        val narrow: Measure = { t, _, _ -> if (t.contains("period")) 1000f else 10f }
        val short = ChlHubUi.latestGoalLine(res, hayes, narrow)
        assertEquals("Latest · Hayes (12) from Fitzgerald and Daley Jr, 1st 16:05", short.text)
        assertEquals(full, short.desc)
        val tiny: Measure = { t, _, _ -> if (t.contains("from") || t.contains("period")) 1000f else 10f }
        assertEquals("Latest · Hayes (12), 1st 16:05", ChlHubUi.latestGoalLine(res, hayes, tiny).text)
    }

    @Test fun theHeadlineIsThePairWithMoreGoalsBothWaysAndTheBoardsOnATie() = live {
        assertEquals("detail ahead", 1 to 3, ChlHubUi.liveHeadline(1, 2, 1, 3, detailNewer = false))
        assertEquals("board ahead: a cached body never moves it back", 1 to 3, ChlHubUi.liveHeadline(1, 3, 1, 2, detailNewer = true))
        assertEquals("equal totals: the board's", 1 to 2, ChlHubUi.liveHeadline(1, 2, 2, 1, detailNewer = true))
        assertEquals("no detail pair: the board's", 1 to 2, ChlHubUi.liveHeadline(1, 2, null, null, detailNewer = true))
        assertEquals("no board pair: the detail's", 0 to 1, ChlHubUi.liveHeadline(null, null, 0, 1, detailNewer = false))
        // The NHL keeps the receive-time rule; the NFL detail carries no score.
        assertEquals(1 to 3, NhlHubUi.liveHeadline(1, 2, 1, 3, detailNewer = true))
        assertEquals(1 to 2, NhlHubUi.liveHeadline(1, 2, 1, 3, detailNewer = false))
        assertEquals("the NHL's newer detail wins even when lower", 1 to 2, NhlHubUi.liveHeadline(1, 3, 1, 2, detailNewer = true))
        assertEquals(3 to 7, NflHubUi.liveHeadline(3, 7, 10, 7, detailNewer = true))
    }

    @Test fun withTheLiveSwitchOffTheHeadlineIsTheBoards() = k.liveOff {
        assertEquals(1 to 2, ChlHubUi.liveHeadline(1, 2, 1, 3, detailNewer = true))
    }

    @Test fun theLiveGoalsSheetHasNoGameWinningTagAndEndsWithTheBoxScoreRow() = live {
        // The feed's provisional flag is ignored even when a body still carries it (L5).
        val d = ChlHubFixtures.liveGoalsOhl29248().let { it.copy(goals = it.goals.mapIndexed { i, g -> if (i == 2) g.copy(gameWinning = true) else g }) }
        val rows = ChlHubUi.scoringRows(res, k.live29248(), d, emptyMap(), listOf(k.catchUp), 0L, true)
        val events = rows.filterIsInstance<ScoringRow.Event>()
        assertEquals(listOf("A. Milojevic (4)", "H. Franssen (5)", "T. Hayes (12) · PP"), events.map { it.line1 })
        assertEquals(
            listOf("1st 2:27 · SOO leads 1–0 · Kaczynski, Licastro", "1st 9:31 · Tied 1–1 · Timmerman, Costello", "1st 16:05 · SOO leads 2–1 · Fitzgerald, Daley Jr"),
            events.map { it.line2 },
        )
        assertTrue(events.all { it.noVideo })
        assertEquals("no catch-up rows live", ScoringRow.BoxScoreLink("Box score so far"), rows.last())
        assertEquals(4, rows.size)
        assertTrue(rows.last().focusable)
        assertEquals("live: focus on the latest goal", 2, scoringInitialRow(rows, null, final = false))
        // No goal yet: the line, then the box row (which takes focus).
        val none = ChlHubUi.scoringRows(res, k.live29246(), ChlHubFixtures.liveOhl29246(), emptyMap(), emptyList(), 0L, true)
        assertEquals(listOf(ScoringRow.Info("No goals yet. Goals show here as the OHL posts them."), ScoringRow.BoxScoreLink("Box score so far")), none)
        assertEquals(1, scoringInitialRow(none, null, final = false))
        // No detail at all: the sheet's note says why; the box row is still there.
        assertEquals(listOf(ScoringRow.BoxScoreLink("Box score so far")), ChlHubUi.scoringRows(res, k.live29248(), null, emptyMap(), emptyList(), 0L, true))
    }

    @Test fun aFinalDetailOnALiveBoardIsDrawnAsTheFinal() = live {
        val g = k.liveOhl() // 29239 still live on the board
        val m = panelOf(g, ChlHubFixtures.finalOhl29239())
        val c = content(m)
        assertEquals(listOf("38", "2/4", "53.2%", "6"), c.rows.map { it.away })
        assertEquals(listOf("Game-winning goal · Dietsch (2nd) from Houben, 3rd period 10:53.", "Stars: Manza, Bowes, Dietsch"), c.summary.map { it.text })
        assertEquals("Sadlon Arena · Attendance 2,801", (c.media as MediaSpec.Art).caption)
        // The slots stay the live set until the board turns final.
        assertEquals(listOf("Follow", "Channels (1)", "Goals (8)"), labels(m))
        // The Goals sheet: the final's rows with the game-winning tag, no box row.
        val rows = ChlHubUi.scoringRows(res, g, ChlHubFixtures.finalOhl29239(), emptyMap(), listOf(k.catchUp), 0L, true)
        assertEquals("K. Dietsch (2) · Game-winning goal", rows.filterIsInstance<ScoringRow.Event>()[6].line1)
        assertFalse(rows.any { it is ScoringRow.BoxScoreLink || it is ScoringRow.CatchUp })
    }

    @Test fun theFinalSlotsAndRowsAreUnchangedWithTheLiveSwitchOn() {
        val off = content(k.model(k.finalOhl(), ChlHubFixtures.finalOhl29239()))
        val offLabels = labels(k.model(k.finalOhl(), ChlHubFixtures.finalOhl29239()))
        live {
            val m = k.model(k.finalOhl(), ChlHubFixtures.finalOhl29239())
            val on = content(m)
            assertEquals(off.rows, on.rows)
            assertEquals(off.summary, on.summary)
            assertEquals(off.media, on.media)
            assertEquals(offLabels, labels(m))
            assertEquals(listOf("Watch from start", "Goals (8)", "Box score"), labels(m))
            assertTrue(ChlHubUi.refreezeOnPhaseChange)
        }
        k.liveOff { assertFalse("off: the set is kept for the visit, as before", ChlHubUi.refreezeOnPhaseChange) }
    }

    @Test fun withTheLiveSwitchOffALiveDetailStillShowsTodaysBoardPanel() = k.liveOff {
        val g = k.live29248().copy(extras = app.thebox.core.sports.BoardExtras(null, null, awayShots = 8, homeShots = 11))
        val withDetail = k.liveModel(g, ChlHubFixtures.liveGoalsOhl29248())
        val c = content(withDetail)
        val boardOnly = content(k.liveModel(g, null, DetailKind.BOARD_ONLY))
        assertEquals(boardOnly.rows, c.rows)
        assertEquals(boardOnly.summary, c.summary)
        assertEquals(listOf("Shots"), c.rows.map { it.label })
        assertTrue(c.summary.isEmpty())
        assertEquals(listOf("Follow", "Channels (1)", ""), labels(withDetail))
        assertNull(ChlHubUi.liveGoalsNote(res, g, failed = false))
        assertFalse(ChlHubUi.scoringRows(res, g, ChlHubFixtures.liveGoalsOhl29248(), emptyMap(), emptyList(), 0L, true).any { it is ScoringRow.BoxScoreLink })
    }

    @Test fun theBoxErrorNamesTheLeague() {
        assertEquals("Couldn't load the box score from the WHL. Select Retry, or press Back to close.", ChlHubUi.boxScoreError(res, k.finalWhl()))
        assertNull("the NHL keeps its own words", NhlHubUi.boxScoreError(res, SportsFixtures.game()))
    }
}
