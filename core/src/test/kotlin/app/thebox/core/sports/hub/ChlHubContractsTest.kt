package app.thebox.core.sports.hub

import app.thebox.core.sports.Fetch
import app.thebox.core.sports.GamePhase
import app.thebox.core.sports.League
import app.thebox.core.sports.SportsConstants
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * (CHL hub commit 0, docs/design/m6-chl-hub.md §4.2, §5) The frozen contracts: the CHL cadence's numbers, the kill
 * switches (hub on since the integration, live on since the live integration), the appended members' defaults, and that the fixture fakes load and agree with the worked examples' key
 * values. `ChlDetailMapperTest` (P1) owns the mapper's behaviour.
 */
class ChlHubContractsTest {
    @Test fun theHubAndLiveAreOnSinceTheirIntegrations() {
        assertTrue(SportsConstants.CHL_HUB_ENABLED)
        assertTrue(SportsConstants.CHL_HUB_LIVE_ENABLED)
        assertEquals(setOf(League.QMJHL), SportsConstants.CHL_HITS_LEAGUES)
    }

    @Test fun theChlCadence() {
        val c = DetailCadence.CHL
        assertEquals(1_800_000L, c.preMs)
        assertEquals(60_000L, c.liveMs) // (CHL live §15.4) in play
        assertEquals(120_000L, c.breakMs) // in a break
        assertEquals(14_400_000L, c.liveMaxMs) // start + 4 h: a stuck game
        assertFalse(c.liveAligned)
        assertEquals(3_600_000L, c.finalWaitMs)
        assertNull(c.playsWaitMs)
        assertEquals(9_000_000L, c.gameLengthMs)
        assertEquals(15_000L, c.phaseChangeFloorMs)
        val none = FinalFacts(recapPosted = false, playClips = false, endedAgoMs = 10 * 60_000L)
        assertEquals(SportsConstants.HUB_DETAIL_IDLE_MS, DetailPollPolicy.intervalMs(c, GamePhase.FINAL, none))
        assertNull(DetailPollPolicy.intervalMs(c, GamePhase.FINAL, none.copy(recapPosted = true))) // the stars are in
        assertNull(DetailPollPolicy.intervalMs(c, GamePhase.FINAL, none.copy(endedAgoMs = 3_600_000L))) // ≥ 1 h
        assertNull(DetailPollPolicy.intervalMs(c, GamePhase.POSTPONED, none))
        val ok = Fetch.Ok(Unit, 1_000L, null, 0)
        val gate = DetailPollPolicy.DetailGate(sportsOn = true, awake = true, foreground = true, online = true, paused = false)
        // A board that went FINAL re-reads a pre-game detail at once, no earlier than the 15 s floor.
        assertEquals(16_000L, DetailPollPolicy.nextAt(c, gate, ok, GamePhase.FINAL, GamePhase.SCHEDULED, none, 0, null, null, false, 0L, 0.0, 2_000L))
    }

    @Test fun theAppendedMembersDefaultToTodaysBehaviour() {
        val d = ChlHubFixtures.preOhl29246().copy(attendance = null, leadersSeason = false)
        assertNull(d.attendance)
        assertFalse(Goalie("A. B", null, null, null, null).starting)
        assertTrue(BoxScore(TeamBox(emptyList(), emptyList()), TeamBox(emptyList(), emptyList())).periods.isEmpty())
        assertTrue(BoxScore(TeamBox(emptyList(), emptyList()), TeamBox(emptyList(), emptyList())).periodShots.isEmpty())
        assertFalse(DetailState.Ready(d, 0L, failing = false, stale = false).partial)
        assertFalse(ChlHubFixtures.finalOhl29239().goals.first().gameWinning)
        assertFalse(BoxScore(TeamBox(emptyList(), emptyList()), TeamBox(emptyList(), emptyList())).inPlay)
        assertFalse(ChlHubFixtures.boxOhl29239().inPlay)
        assertNull(DetailCadence.NHL.breakMs)
        assertNull(DetailCadence.NHL.liveMaxMs)
        assertNull(DetailCadence.NFL.breakMs)
        assertNull(DetailCadence.NFL.liveMaxMs)
    }

    @Test fun theFakesCarryTheWorkedExamples() {
        val pre = ChlHubFixtures.preOhl29246()
        assertEquals(Ranked(87.0 / 24, 12), pre.season!!.homeGa) // "3.63 (12th)"
        assertEquals(9, pre.season!!.homePp!!.rank) // LDN and SOO tie at 19/87: 9th, not the feed's 10th
        assertEquals(listOf("B. Cooke", "A. Jaswal"), pre.goalies!!.home.map { it.name })
        assertEquals(listOf(true, false), pre.goalies!!.away.map { it.starting }) // Haffner, Yermolenko
        assertTrue(pre.leadersSeason)
        assertEquals(SeriesFacts(2, 1, 3), ChlHubFixtures.preWhl1023348().series) // CGY leads 2–1
        val fin = ChlHubFixtures.finalOhl29239()
        assertEquals(8, fin.goals.size)
        assertEquals("Dietsch", fin.goals.single { it.gameWinning }.scorerLast)
        assertEquals(listOf("Manza", "Bowes", "Dietsch"), fin.stars.map { it.lastName })
        assertEquals(2801, fin.attendance)
        val box = ChlHubFixtures.boxOhl29239()
        assertEquals(listOf("M. Nikonovich"), box.home.goalies.map { it.name }) // one line, Bach (0 s) left out
        assertEquals("58:21", box.home.goalies.single().toi)
        assertEquals(listOf(15, 17, 6), box.periodShots.map { it.away })
        val ot = ChlHubFixtures.boxOtQmjhl32952()
        assertEquals(4, ot.periods.size)
        assertEquals(3, ot.periodShots.last().away) // Chi's 3 OT shots
    }

    // ------------------------------------------------------------------ CHL live (§15, live commit 0)

    private val none = FinalFacts(recapPosted = false, playClips = false, endedAgoMs = null)
    private val gate = DetailPollPolicy.DetailGate(sportsOn = true, awake = true, foreground = true, online = true, paused = false)

    @Test fun theChlLiveCadence() {
        val c = DetailCadence.CHL
        val hour = 3_600_000L
        assertEquals(60_000L, DetailPollPolicy.intervalMs(c, GamePhase.LIVE, none, sinceStartMs = hour))
        assertEquals(120_000L, DetailPollPolicy.intervalMs(c, GamePhase.INTERMISSION, none, sinceStartMs = hour))
        assertEquals(60_000L, DetailPollPolicy.intervalMs(c, GamePhase.LIVE, none), "no start known: no cap")
        // R4: past start + 4 h, at least every 5 min, for the poll, the staleness and (in :data) the box freshness alike.
        assertEquals(60_000L, DetailPollPolicy.intervalMs(c, GamePhase.LIVE, none, sinceStartMs = 4 * hour))
        assertEquals(SportsConstants.HUB_DETAIL_IDLE_MS, DetailPollPolicy.intervalMs(c, GamePhase.LIVE, none, sinceStartMs = 4 * hour + 1))
        assertEquals(SportsConstants.HUB_DETAIL_IDLE_MS, DetailPollPolicy.intervalMs(c, GamePhase.INTERMISSION, none, sinceStartMs = 5 * hour))
        val ok = Fetch.Ok(Unit, 1_000L, null, 0)
        assertEquals(61_000L, DetailPollPolicy.nextAt(c, gate, ok, GamePhase.LIVE, GamePhase.LIVE, none, 0, null, null, false, 0L, 0.0, 2_000L, sinceStartMs = hour))
        assertEquals(121_000L, DetailPollPolicy.nextAt(c, gate, ok, GamePhase.INTERMISSION, GamePhase.LIVE, none, 0, null, null, false, 0L, 0.0, 2_000L, sinceStartMs = hour))
        assertEquals(301_000L, DetailPollPolicy.nextAt(c, gate, ok, GamePhase.LIVE, GamePhase.LIVE, none, 0, null, null, false, 0L, 0.0, 2_000L, sinceStartMs = 5 * hour))
        // Pre-game → live: the 15 s phase-change floor, as before.
        assertEquals(16_000L, DetailPollPolicy.nextAt(c, gate, ok, GamePhase.LIVE, GamePhase.SCHEDULED, none, 0, null, null, false, 0L, 0.0, 2_000L, sinceStartMs = 0L))
        assertFalse(DetailPollPolicy.isStale(c, 0L, GamePhase.LIVE, none, 120_000L, sinceStartMs = hour))
        assertTrue(DetailPollPolicy.isStale(c, 0L, GamePhase.LIVE, none, 120_001L, sinceStartMs = hour))
        assertFalse(DetailPollPolicy.isStale(c, 0L, GamePhase.LIVE, none, 600_000L, sinceStartMs = 5 * hour), "a stuck game is not stale at 2 × 60 s")
        assertEquals(240_001L, DetailPollPolicy.staleAt(c, 0L, GamePhase.INTERMISSION, none, sinceStartMs = hour))
    }

    @Test fun theNhlAndNflIgnoreTheLiveCap() {
        for (c in listOf(DetailCadence.NHL, DetailCadence.NFL)) {
            assertEquals(c.liveMs, DetailPollPolicy.intervalMs(c, GamePhase.LIVE, none, sinceStartMs = 10 * 3_600_000L))
            assertEquals(c.liveMs, DetailPollPolicy.intervalMs(c, GamePhase.INTERMISSION, none, sinceStartMs = 10 * 3_600_000L))
        }
    }

    /**
     * The live fakes agree with the three captures on everything the current mapper already reads; the fields §15.4's
     * rules 1–5 change (phase, game-winning flag, scores, `inPlay`) are set here as the rules say, so this holds before and
     * after WP-A. WP-A's `ChlDetailMapperTest` then asserts plain equality.
     */
    @Test fun theLiveFakesMatchTheCaptures() {
        val cases = listOf(
            Triple(ChlHubFixtures.SUMMARY_LIVE_OHL_29246, ChlHubFixtures.liveOhl29246(), ChlHubFixtures.boxLiveOhl29246()),
            Triple(ChlHubFixtures.SUMMARY_LIVE_GOALS_OHL_29248, ChlHubFixtures.liveGoalsOhl29248(), ChlHubFixtures.boxLiveGoalsOhl29248()),
            Triple(ChlHubFixtures.SUMMARY_INT_OHL_29241, ChlHubFixtures.intOhl29241(), ChlHubFixtures.boxIntOhl29241()),
        )
        for ((path, detail, box) in cases) {
            val (d, b) = ChlDetailMapper.summary(detail.id, ChlHubFixtures.obj(path), ChlHubFixtures.HEADSHOT(League.OHL))!!
            val ruled = d.copy(
                fetchedPhase = detail.fetchedPhase,
                awayScore = detail.awayScore,
                homeScore = detail.homeScore,
                goals = d.goals.map { it.copy(gameWinning = false) },
            )
            assertEquals(detail, ruled, path)
            assertEquals(box, b.copy(inPlay = true), path)
        }
        val g = ChlHubFixtures.liveGoalsOhl29248()
        assertTrue(g.goals.none { it.gameWinning }, "no provisional winner live")
        assertEquals(1 to 2, g.awayScore to g.homeScore)
        assertEquals(GamePhase.INTERMISSION, ChlHubFixtures.intOhl29241().fetchedPhase)
        assertTrue(ChlHubFixtures.intOhl29241().goals.isEmpty(), "goals null is no goal")
        assertEquals(listOf("J. Cholette"), ChlHubFixtures.boxLiveGoalsOhl29248().away.goalies.map { it.name }) // Humphries 0 s out
        assertNull(ChlHubFixtures.boxLiveOhl29246().away.goalies.single().svPct) // Haffner SA 0
    }
}
