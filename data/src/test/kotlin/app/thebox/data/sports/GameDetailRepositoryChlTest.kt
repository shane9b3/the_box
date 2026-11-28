package app.thebox.data.sports

import app.thebox.core.playback.MonoClock
import app.thebox.core.settings.fakes.FakeSettingsStore
import app.thebox.core.settings.state.SportsDomain
import app.thebox.core.settings.state.SportsFollowDomain
import app.thebox.core.sports.DeviceAwake
import app.thebox.core.sports.FailKind
import app.thebox.core.sports.Fetch
import app.thebox.core.sports.GameId
import app.thebox.core.sports.GamePhase
import app.thebox.core.sports.GameSnapshot
import app.thebox.core.sports.League
import app.thebox.core.sports.SportsConstants
import app.thebox.core.sports.SportsFixtures
import app.thebox.core.sports.SportsFollowDoc
import app.thebox.core.sports.SportsPrefs
import app.thebox.core.sports.hub.BoxScore
import app.thebox.core.sports.hub.ChlHubFixtures
import app.thebox.core.sports.hub.DetailCadence
import app.thebox.core.sports.hub.DetailState
import app.thebox.core.sports.hub.GameDetail
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * (CHL hub P2, docs/design/m6-chl-hub.md §4.1, §4.2, D5, D7, C0 rulings R2, R6, R9) The CHL through the repository's one
 * loop, under `runTest` with the virtual clock and a fake fetcher: with `CHL_HUB_ENABLED` off every CHL game is
 * BoardOnly without a request (as before); on, the pre-game and the final are fetched with the **effective** phase as
 * the hint, live / breaks / postponed make no request, the pre-game re-reads every 30 min, a partial answer is Ready
 * (not failing, `partial`) and re-read after 120 s, the final re-reads every 5 min while the stars are missing for at
 * most 1 h, and the box score comes from the final's answer (never a request before the final). (CHL live §15.5) With
 * `chlLive` on (tests only): 60 s in play, 120 s in a break, the 4 h cap, the live box from the slot, the slot-phase rule
 * at the final, back-off and the gate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GameDetailRepositoryChlTest {
    private class Signals : SportsSignals {
        override val foreground = MutableStateFlow(true)
        override val online = MutableStateFlow(true)
    }

    private class Awake : DeviceAwake {
        override val awake: StateFlow<Boolean> = MutableStateFlow(true)
    }

    private class FakeFetcher(private val mono: MonoClock) : DetailFetcher {
        /** (league:id, hint, mono) of every detail call. */
        val calls = ArrayList<Triple<String, GamePhase?, Long>>()
        var answer: (GameId, GamePhase?, Long) -> DetailAnswer = { id, hint, now -> chlAnswer(id, hint, now) }
        var boxCalls = 0
        /** (CHL live) Virtual time each detail call takes (a read in flight). */
        var takesMs = 0L

        override suspend fun detail(id: GameId, phaseHint: GamePhase?): DetailAnswer {
            calls += Triple("${id.league}:${id.id}", phaseHint, mono.nowMs())
            if (takesMs > 0) delay(takesMs)
            return answer(id, phaseHint, mono.nowMs())
        }

        override suspend fun boxScore(id: GameId): Fetch<BoxScore> {
            boxCalls++
            return Fetch.Failed(FailKind.HTTP_OTHER, null, mono.nowMs())
        }
    }

    private class H(val repo: GameDetailRepositoryImpl, val fetcher: FakeFetcher, val signals: Signals = Signals()) {
        val state: DetailState get() = repo.detail.value
        val ready: DetailState.Ready get() = state as DetailState.Ready
        val times: List<Long> get() = fetcher.calls.map { it.third }
        val hints: List<GamePhase?> get() = fetcher.calls.map { it.second }
    }

    private val wallBase = 1_795_813_800_000L
    private var trims = 0

    private fun TestScope.harness(chlHub: Boolean = true, chlLive: Boolean = SportsConstants.CHL_HUB_LIVE_ENABLED): H {
        val mono = MonoClock { testScheduler.currentTime }
        val signals = Signals()
        val store = FakeSettingsStore()
        store.update(SportsDomain) { SportsPrefs() }
        store.update(SportsFollowDomain) { SportsFollowDoc(pollPhaseMs = 1_500L) }
        val fetcher = FakeFetcher(mono)
        val repo = GameDetailRepositoryImpl(
            fetcher, store, Awake(), signals, backgroundScope, mono, { wallBase + testScheduler.currentTime }, Random(3),
            onTrim = { trims++ }, chlHub = chlHub, chlLive = chlLive,
        )
        runCurrent()
        return H(repo, fetcher, signals)
    }

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun ohl(phase: GamePhase, id: String = "29246", startUtcMs: Long = wallBase + 3_600_000L): GameSnapshot =
        SportsFixtures.game(id = id, phase = phase, league = League.OHL, startUtcMs = startUtcMs)

    private val dwell = SportsConstants.HUB_FETCH_DWELL_MS

    // ---------------------------------------------------------------- the switch (D7, R9)

    @Test fun switchOffEveryChlGameIsBoardOnlyWithoutARequest() = runTest {
        // The kill switch's off position, stated explicitly (the build default is on since the integration).
        assertFalse(GameDetailRepositoryImpl.detailed(League.OHL, chlHub = false))
        val h = harness(chlHub = false)
        for (p in GamePhase.entries) {
            for (l in listOf(League.OHL, League.WHL, League.QMJHL)) {
                h.repo.show(SportsFixtures.game(id = "29246", phase = p, league = l))
                settle(5_000)
                assertEquals(DetailState.BoardOnly(GameId(l, "29246")), h.state)
            }
        }
        assertTrue(h.fetcher.calls.isEmpty())
        assertEquals(FailKind.HTTP_OTHER, (h.repo.boxScore(GameId(League.QMJHL, "29246")) as Fetch.Failed).kind)
        assertEquals(0, h.fetcher.boxCalls)
    }

    @Test fun theBuildDefaultIsOnAndTheRepositoryFollowsIt() {
        assertTrue(SportsConstants.CHL_HUB_ENABLED)
        for (l in listOf(League.OHL, League.WHL, League.QMJHL)) assertTrue(GameDetailRepositoryImpl.detailed(l))
    }

    @Test fun switchOnTheLeaguesAreDetailedWithTheChlCadence() {
        for (l in listOf(League.OHL, League.WHL, League.QMJHL)) {
            assertTrue(GameDetailRepositoryImpl.detailed(l, chlHub = true))
            assertFalse(GameDetailRepositoryImpl.detailed(l, chlHub = false))
            assertEquals(DetailCadence.CHL, GameDetailRepositoryImpl.cadence(l))
        }
        assertTrue(GameDetailRepositoryImpl.detailed(League.NHL, chlHub = false))
        assertEquals(DetailCadence.NHL, GameDetailRepositoryImpl.cadence(League.NHL))
        assertEquals(DetailCadence.NFL, GameDetailRepositoryImpl.cadence(League.NFL))
    }

    // ---------------------------------------------------------------- pre-game

    @Test fun preGameIsFetchedAfterTheRestThenEveryThirtyMinutes() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.SCHEDULED))
        runCurrent()
        assertEquals(DetailState.Loading(GameId(League.OHL, "29246")), h.state)
        settle(dwell + 2 * SportsConstants.HUB_NFL_PRE_MS)
        assertEquals(listOf(dwell, dwell + SportsConstants.HUB_NFL_PRE_MS, dwell + 2 * SportsConstants.HUB_NFL_PRE_MS), h.times)
        assertEquals(listOf(GamePhase.SCHEDULED, GamePhase.SCHEDULED, GamePhase.SCHEDULED), h.hints)
        assertFalse(h.ready.failing)
        assertFalse(h.ready.partial)
        assertEquals(GamePhase.SCHEDULED, h.ready.detail.fetchedPhase)
    }

    @Test fun aPartialAnswerIsReadyNotFailingAndReReadAfterTwoMinutes() = runTest {
        val h = harness()
        var partial = true
        h.fetcher.answer = { id, hint, now -> chlAnswer(id, hint, now).copy(partial = partial) }
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        assertTrue(h.ready.partial)
        assertFalse(h.ready.failing)
        partial = false
        settle(SportsConstants.HUB_CHL_PARTIAL_RETRY_MS)
        assertEquals(listOf(dwell, dwell + SportsConstants.HUB_CHL_PARTIAL_RETRY_MS), h.times)
        assertFalse(h.ready.partial)
        // A full answer: back to the 30 min cadence.
        settle(SportsConstants.HUB_NFL_PRE_MS - 1)
        assertEquals(2, h.fetcher.calls.size)
        settle(1)
        assertEquals(3, h.fetcher.calls.size)
    }

    @Test fun partialAnswersInARowReReadFastAtMostThreeTimesThenThePreGameCadence() = runTest {
        // (Integration) A secondary read that never recovers must not re-read the whole set every 2 min for good.
        val h = harness()
        h.fetcher.answer = { id, hint, now -> chlAnswer(id, hint, now).copy(partial = true) }
        h.repo.show(ohl(GamePhase.SCHEDULED))
        settle(dwell + 3 * SportsConstants.HUB_NFL_PRE_MS)
        val p = SportsConstants.HUB_CHL_PARTIAL_RETRY_MS
        val pre = SportsConstants.HUB_NFL_PRE_MS
        assertEquals(listOf(0L, p, 2 * p, 3 * p, 3 * p + pre, 3 * p + 2 * pre).map { dwell + it }, h.times)
        assertTrue(h.ready.partial)
        assertFalse(h.ready.failing)
        // Another game starts its own count.
        h.repo.show(ohl(GamePhase.SCHEDULED, id = "29247"))
        settle(dwell + p)
        assertEquals(listOf(0L, p).map { h.times[6] + it }, h.times.drop(6))
    }

    /** (CHL hub fix pass, C1) A partial re-read keeps the goalie lines a good earlier read showed and this one lacks. */
    @Test fun aPartialReReadKeepsTheGoalieStatsOfTheEarlierGoodRead() = runTest {
        val h = harness()
        val good = ChlHubFixtures.preOhl29246()
        val stripped = good.goalies!!.let { gp -> gp.copy(home = gp.home.map { it.copy(record = null, gaa = null, svPct = null) }, away = emptyList()) }
        var partial = false
        h.fetcher.answer = { id, hint, now ->
            if (!partial) chlAnswer(id, hint, now)
            else DetailAnswer(Fetch.Ok(good.copy(id = id, goalies = stripped), now, null, 0), false, partial = true)
        }
        h.repo.show(ohl(GamePhase.SCHEDULED))
        settle(dwell)
        assertEquals(good.goalies, h.ready.detail.goalies)
        partial = true
        settle(SportsConstants.HUB_NFL_PRE_MS)
        assertEquals(2, h.fetcher.calls.size)
        assertTrue(h.ready.partial)
        assertFalse(h.ready.failing)
        assertEquals("the stats and the away list of the good read are kept", good.goalies, h.ready.detail.goalies)
        // A new answer's own values win: a goalie with stats keeps his own line.
        val newer = good.goalies!!.let { gp -> gp.copy(home = gp.home.mapIndexed { i, g -> if (i == 0) g.copy(record = "9-4-0-0") else g.copy(record = null, gaa = null, svPct = null) }) }
        h.fetcher.answer = { id, _, now -> DetailAnswer(Fetch.Ok(good.copy(id = id, goalies = newer), now, null, 0), false, partial = true) }
        settle(SportsConstants.HUB_CHL_PARTIAL_RETRY_MS)
        assertEquals(3, h.fetcher.calls.size)
        assertEquals("9-4-0-0", h.ready.detail.goalies!!.home[0].record)
        assertEquals(good.goalies!!.home[1], h.ready.detail.goalies!!.home[1])
    }

    /** (CHL hub fix pass, C4) A refused or 429 secondary read backs off; it is not re-read after 120 s. */
    @Test fun aRefusedSecondaryReadBacksOffInsteadOfThePartialReRead() = runTest {
        for (kind in listOf(FailKind.HTTP_429, FailKind.REFUSED)) {
            val h = harness()
            h.fetcher.answer = { id, hint, now ->
                chlAnswer(id, hint, now).copy(partial = true, secondaryRefused = Fetch.Failed(kind, if (kind == FailKind.HTTP_429) 900 else null, now))
            }
            h.repo.show(ohl(GamePhase.SCHEDULED, id = "2930${kind.ordinal}"))
            settle(dwell)
            assertTrue("$kind", h.ready.partial)
            assertFalse("$kind: still Ready and not failing", h.ready.failing)
            settle(SportsConstants.HUB_CHL_PARTIAL_RETRY_MS)
            assertEquals("$kind: no 120 s re-read", 1, h.fetcher.calls.size)
            settle(SportsConstants.BACKOFF_MAX_MS - SportsConstants.HUB_CHL_PARTIAL_RETRY_MS - 1)
            assertEquals("$kind: the refusal's back-off", 1, h.fetcher.calls.size)
            assertFalse(h.ready.failing)
        }
        // A secondary read that failed otherwise (a timeout) keeps the 120 s partial re-read.
        val h = harness()
        h.fetcher.answer = { id, hint, now -> chlAnswer(id, hint, now).copy(partial = true, secondaryRefused = null) }
        h.repo.show(ohl(GamePhase.SCHEDULED, id = "29299"))
        settle(dwell + SportsConstants.HUB_CHL_PARTIAL_RETRY_MS)
        assertEquals(2, h.fetcher.calls.size)
    }

    @Test fun aFailureWithNothingCachedIsFailedWithItsKindAndBacksOff() = runTest {
        val h = harness()
        h.fetcher.answer = { _, _, now -> DetailAnswer(Fetch.Failed(FailKind.REFUSED, null, now), false) }
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        assertEquals(DetailState.Failed(GameId(League.OHL, "29246"), FailKind.REFUSED), h.state)
        settle(SportsConstants.BACKOFF_MAX_MS - 1)
        assertEquals("REFUSED waits at least 300 s", 1, h.fetcher.calls.size)
    }

    // ---------------------------------------------------------------- live, breaks, postponed (D5)

    /** The live switch's off position, stated explicitly (the build default is on since the live integration, §15.13). */
    @Test fun withTheLiveSwitchOffLiveBreaksAndPostponedMakeNoRequest() = runTest {
        val h = harness(chlLive = false)
        for (p in listOf(GamePhase.LIVE, GamePhase.INTERMISSION, GamePhase.POSTPONED)) {
            h.repo.show(ohl(p, id = "9${p.ordinal}"))
            settle(SportsConstants.HUB_NFL_PRE_MS)
            assertEquals(DetailState.BoardOnly(GameId(League.OHL, "9${p.ordinal}")), h.state)
            assertEquals(FailKind.HTTP_OTHER, (h.repo.boxScore(GameId(League.OHL, "9${p.ordinal}")) as Fetch.Failed).kind)
        }
        assertTrue(h.fetcher.calls.isEmpty())
        assertEquals(0, h.fetcher.boxCalls)
    }

    @Test fun withTheLiveSwitchOffAPreGameThatGoesLiveTurnsBoardOnlyAndStopsReading() = runTest {
        val h = harness(chlLive = false)
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        assertEquals(1, h.fetcher.calls.size)
        h.repo.show(ohl(GamePhase.LIVE))
        settle(3 * SportsConstants.HUB_NFL_PRE_MS)
        assertEquals(DetailState.BoardOnly(GameId(League.OHL, "29246")), h.state)
        assertEquals(1, h.fetcher.calls.size)
    }

    @Test fun aPostponedGameIsNeverFetchedEvenAfterAPreGameRead() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.SCHEDULED))
        settle(dwell)
        h.repo.show(ohl(GamePhase.POSTPONED))
        h.repo.retry()
        settle(4 * SportsConstants.HUB_NFL_PRE_MS)
        assertEquals(DetailState.BoardOnly(GameId(League.OHL, "29246")), h.state)
        assertEquals(1, h.fetcher.calls.size)
    }

    // ---------------------------------------------------------------- the effective phase (R6)

    @Test fun theHintIsTheEffectivePhaseNotTheBoards() = runTest {
        val h = harness()
        // The board lags: still LIVE while the cached detail already saw the final.
        h.repo.show(ohl(GamePhase.FINAL, startUtcMs = wallBase - 9_000_000L))
        settle(dwell)
        assertEquals(listOf(GamePhase.FINAL), h.hints)
        h.repo.show(ohl(GamePhase.LIVE, startUtcMs = wallBase - 9_000_000L))
        h.repo.retry() // the stars are in: only a Retry reads again
        settle(1_000)
        assertTrue("effective FINAL: not BoardOnly", h.state is DetailState.Ready)
        assertEquals(listOf(GamePhase.FINAL, GamePhase.FINAL), h.hints)
    }

    @Test fun aPreGameDetailWhoseBoardTurnsFinalIsReReadAtOnceAsAFinal() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        h.repo.show(ohl(GamePhase.FINAL))
        settle(SportsConstants.HUB_NFL_REFETCH_FLOOR_MS)
        assertEquals(listOf(GamePhase.PRE, GamePhase.FINAL), h.hints)
        assertEquals(listOf(dwell, dwell + SportsConstants.HUB_NFL_REFETCH_FLOOR_MS), h.times)
        assertEquals(GamePhase.FINAL, h.ready.detail.fetchedPhase)
    }

    @Test fun theNhlKeepsTheBoardPhaseAsItsHint() = runTest {
        val h = harness()
        h.fetcher.answer = { id, _, now -> DetailAnswer(Fetch.Ok(ChlHubFixtures.finalOhl29239().copy(id = id), now, null, 0), false) }
        h.repo.show(SportsFixtures.game(id = "2026020999", phase = GamePhase.LIVE, league = League.NHL))
        settle(dwell)
        h.repo.show(SportsFixtures.game(id = "2026020999", phase = GamePhase.LIVE, league = League.NHL))
        settle(60_000)
        assertTrue(h.hints.isNotEmpty())
        assertTrue(h.hints.all { it == GamePhase.LIVE })
    }

    // ---------------------------------------------------------------- the final: the stars wait (§4.2)

    @Test fun aFinalWithoutStarsIsReReadEveryFiveMinutesForAtMostAnHour() = runTest {
        val h = harness()
        h.fetcher.answer = { id, hint, now ->
            val a = chlAnswer(id, hint, now)
            a.copy(fetch = Fetch.Ok((a.fetch as Fetch.Ok).value.copy(stars = emptyList()), now, null, 0))
        }
        // First seen final, ended now (start + 2 h 30).
        h.repo.show(ohl(GamePhase.FINAL, startUtcMs = wallBase - DetailCadence.CHL.gameLengthMs))
        settle(dwell + 2 * SportsConstants.HUB_CHL_STARS_WAIT_MS)
        val expected = listOf(dwell) + (1..11).map { dwell + it * SportsConstants.HUB_DETAIL_IDLE_MS }
        assertEquals(expected, h.times)
        assertTrue("≤ 12 reads", h.fetcher.calls.size <= 12)
        assertTrue(h.hints.all { it == GamePhase.FINAL })
    }

    @Test fun aFinalWithStarsIsReadOnce() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.FINAL, startUtcMs = wallBase - DetailCadence.CHL.gameLengthMs))
        settle(dwell + SportsConstants.HUB_CHL_STARS_WAIT_MS)
        assertEquals(1, h.fetcher.calls.size)
        assertEquals(ChlHubFixtures.finalOhl29239().stars, h.ready.detail.stars)
    }

    // ---------------------------------------------------------------- the box score (§4.1)

    @Test fun theFinalsBoxComesFromTheSameAnswerWithoutAnotherRequest() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.FINAL, startUtcMs = wallBase - DetailCadence.CHL.gameLengthMs))
        settle(dwell)
        assertEquals(1, h.fetcher.calls.size)
        val box = async { h.repo.boxScore(GameId(League.OHL, "29246")) }
        runCurrent()
        assertEquals(ChlHubFixtures.boxOhl29239(), (box.await() as Fetch.Ok).value)
        assertEquals(1, h.fetcher.calls.size)
        assertEquals(0, h.fetcher.boxCalls)
    }

    @Test fun aBoxScoreBeforeTheFinalIsNeverARequest() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        val box = async { h.repo.boxScore(GameId(League.OHL, "29246")) }
        runCurrent()
        assertEquals(FailKind.HTTP_OTHER, (box.await() as Fetch.Failed).kind)
        settle(1_000)
        assertEquals(1, h.fetcher.calls.size)
        assertEquals(0, h.fetcher.boxCalls)
    }

    // ---------------------------------------------------------------- CHL live (§15.5; on in the build since §15.13, stated in each test)

    private val liveMs = SportsConstants.HUB_CHL_LIVE_MS
    private val breakMs = SportsConstants.HUB_CHL_BREAK_MS
    private val floor = SportsConstants.HUB_NFL_REFETCH_FLOOR_MS
    private val id46 = GameId(League.OHL, "29246")

    /** Started an hour ago: well inside the 4 h cap. */
    private fun live(phase: GamePhase = GamePhase.LIVE, startUtcMs: Long = wallBase - 3_600_000L) = ohl(phase, startUtcMs = startUtcMs)

    private fun TestScope.box(h: H, id: GameId = id46): Fetch<BoxScore> {
        val b = async { h.repo.boxScore(id) }
        runCurrent()
        assertTrue("the box answer is not left waiting", b.isCompleted)
        return b.getCompleted()
    }

    @Test fun theLiveSwitchIsOnInTheBuild() {
        assertTrue(SportsConstants.CHL_HUB_LIVE_ENABLED)
    }

    @Test fun liveOnTheFirstReadOnShowThenEverySixtySeconds() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live())
        settle(dwell + 3 * liveMs)
        assertEquals(listOf(0L, liveMs, 2 * liveMs, 3 * liveMs).map { dwell + it }, h.times)
        assertTrue(h.hints.all { it == GamePhase.LIVE })
        assertEquals(ChlHubFixtures.liveGoalsOhl29248().copy(id = id46), h.ready.detail)
        assertFalse(h.ready.failing || h.ready.stale || h.ready.partial)
    }

    @Test fun inABreakEveryTwoMinutesAndAReadAtOnceWhenPlayResumes() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live(GamePhase.INTERMISSION))
        settle(dwell + 2 * breakMs)
        assertEquals(listOf(0L, breakMs, 2 * breakMs).map { dwell + it }, h.times)
        assertTrue(h.hints.all { it == GamePhase.INTERMISSION })
        assertEquals(GamePhase.INTERMISSION, h.ready.detail.fetchedPhase)
        // 90 s into the break the board says play resumed: lastOk + 60 s is past, so the read is at once.
        settle(90_000)
        assertEquals(3, h.fetcher.calls.size)
        h.repo.show(live(GamePhase.LIVE))
        runCurrent()
        assertEquals(4, h.fetcher.calls.size)
        assertEquals(dwell + 2 * breakMs + 90_000, h.times.last())
        assertEquals(GamePhase.LIVE, h.hints.last())
        settle(liveMs)
        assertEquals(dwell + 2 * breakMs + 90_000 + liveMs, h.times.last())
    }

    @Test fun preGameToLiveWithinFifteenSecondsAndThePreGameDetailIsNeverTheLiveOne() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(ohl(GamePhase.PRE, startUtcMs = wallBase + dwell + 5_000L))
        settle(dwell)
        assertEquals(listOf(GamePhase.PRE), h.hints)
        settle(5_000)
        h.repo.show(ohl(GamePhase.LIVE, startUtcMs = wallBase + dwell + 5_000L))
        runCurrent()
        // Until the live read: the cached pre-game detail stays what it is (SCHEDULED), never relabelled or merged as live.
        assertEquals(GamePhase.SCHEDULED, h.ready.detail.fetchedPhase)
        assertEquals(1, h.fetcher.calls.size)
        settle(floor - 5_000)
        assertEquals(listOf(GamePhase.PRE, GamePhase.LIVE), h.hints)
        assertEquals(dwell + floor, h.times.last())
        // The live answer is published as it came: none of the pre-game's goalies, records or leaders carried over.
        assertEquals(ChlHubFixtures.liveGoalsOhl29248().copy(id = id46), h.ready.detail)
        assertFalse(h.ready.partial)
        settle(liveMs)
        assertEquals(dwell + floor + liveMs, h.times.last())
    }

    @Test fun aLiveReadOfABodyStillAtStatusOneIsReReadAtTheFloorThenEveryMinute() = runTest {
        val h = harness(chlLive = true)
        h.fetcher.answer = { id, hint, now ->
            if (hint == GamePhase.LIVE) {
                DetailAnswer(Fetch.Ok(pre(id), now, null, 0), false, Fetch.Ok(ChlHubFixtures.boxLiveOhl29246(), now, null, 0))
            } else chlAnswer(id, hint, now)
        }
        h.repo.show(live())
        settle(dwell + 2 * floor + 2 * liveMs)
        // HUB_NFL_PHASE_LAG_TRIES answers in a row at the floor, then the live cadence.
        assertEquals(listOf(0L, floor, 2 * floor, 2 * floor + liveMs, 2 * floor + 2 * liveMs).map { dwell + it }, h.times)
        assertEquals(GamePhase.SCHEDULED, h.ready.detail.fetchedPhase)
    }

    @Test fun aStuckGameReadsEveryFiveMinutesWithNoExtraRequestForTheBoxAndNoLastingStaleNote() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live(startUtcMs = wallBase - 5 * 3_600_000L))
        settle(dwell)
        val idle = SportsConstants.HUB_DETAIL_IDLE_MS
        repeat(9) {
            settle(30_000)
            assertTrue(box(h) is Fetch.Ok)
            assertFalse("not stale at 2 x 60 s: the cap holds for the note too", h.ready.stale)
        }
        assertEquals("4.5 min of opens: no request", listOf(dwell), h.times)
        settle(3 * idle - 270_000)
        assertEquals(listOf(0L, idle, 2 * idle, 3 * idle).map { dwell + it }, h.times)
        assertEquals(0, h.fetcher.boxCalls)
    }

    @Test fun theLiveBoxComesFromTheSlotWithNoRequestWhileNoReadIsDue() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live())
        settle(dwell)
        for (i in 1..5) {
            settle(10_000)
            val b = box(h) as Fetch.Ok
            assertEquals(ChlHubFixtures.boxLiveGoalsOhl29248(), b.value)
            assertTrue(b.value.inPlay)
        }
        assertEquals(1, h.fetcher.calls.size)
        assertEquals(0, h.fetcher.boxCalls)
        // The next read (60 s) brings the next box; asked again, still no extra request.
        settle(10_000)
        assertEquals(2, h.fetcher.calls.size)
        assertTrue(box(h) is Fetch.Ok)
        assertEquals(2, h.fetcher.calls.size)
    }

    @Test fun aLiveBoxAskedBeforeTheFirstReadWaitsForItAndMakesNoSecondRequest() = runTest {
        val h = harness(chlLive = true)
        h.fetcher.takesMs = 2_000
        h.repo.show(live())
        settle(dwell)
        val b = async { h.repo.boxScore(id46) }
        runCurrent()
        assertFalse(b.isCompleted)
        settle(2_000)
        assertEquals(ChlHubFixtures.boxLiveGoalsOhl29248(), (b.await() as Fetch.Ok).value)
        assertEquals(1, h.fetcher.calls.size)
    }

    @Test fun aLiveSlotNeverAnswersAtFinalAndAtMostOneExtraReadBringsTheFinalBox() = runTest {
        // The board turns FINAL after a live read; the next read is the lag rule's, 15 s after the last.
        val h = harness(chlLive = true)
        h.repo.show(live())
        settle(dwell)
        settle(5_000)
        h.repo.show(live(GamePhase.FINAL))
        val b = async { h.repo.boxScore(id46) }
        runCurrent()
        // The box asks for a read at once (forced) rather than answering with the live box.
        settle(0)
        assertEquals(listOf(GamePhase.LIVE, GamePhase.FINAL), h.hints)
        val got = (b.await() as Fetch.Ok).value
        assertEquals(ChlHubFixtures.boxOhl29239(), got)
        assertFalse(got.inPlay)
        settle(SportsConstants.HUB_CHL_STARS_WAIT_MS)
        assertEquals("the stars are in: no further read", 2, h.fetcher.calls.size)
    }

    /**
     * (CHL live integration review) An open live Box score re-asks on each new Ready (`SportsViewModel.refreshOpenBox`).
     * With the board FINAL and a body that stays live, each lagging read is a new Ready: the re-ask must not force a read
     * of its own every time (a read loop at network speed). Only the first ask forces one; later asks join the lag rule's
     * 15 s reads, and once those are spent they are answered Failed without a request.
     */
    @Test fun anOpenLiveBoxReAskingOnEachReadyAtTheFinalNeverLoopsReads() = runTest {
        val h = harness(chlLive = true)
        h.fetcher.answer = { id, _, now -> chlAnswer(id, GamePhase.LIVE, now) } // the body never turns final
        h.repo.show(live())
        settle(dwell)
        settle(5_000)
        assertEquals(1, h.fetcher.calls.size)
        val asked = ArrayList<kotlinx.coroutines.Deferred<Fetch<BoxScore>>>()
        var seen = (h.state as DetailState.Ready).fetchedAtMono
        // The view model: a new Ready → boxScore again (its earlier ask is dropped, not cancelled).
        backgroundScope.launch {
            h.repo.detail.collect { s ->
                if (s is DetailState.Ready && s.fetchedAtMono != seen) {
                    seen = s.fetchedAtMono
                    asked += backgroundScope.async { h.repo.boxScore(id46) }
                }
            }
        }
        h.repo.show(live(GamePhase.FINAL))
        asked += backgroundScope.async { h.repo.boxScore(id46) }
        runCurrent()
        settle(10 * 60_000L)
        val after = h.fetcher.calls.size - 1
        assertTrue("reads after FINAL: $after at ${h.times}", after <= SportsConstants.HUB_NFL_PHASE_LAG_TRIES + 1)
        assertEquals("never two reads at once", h.times.size, h.times.toSet().size)
        // Every ask is answered (never left waiting), and never with a live box.
        for (a in asked) {
            assertTrue(a.isCompleted)
            val got = a.getCompleted()
            assertTrue("$got", got is Fetch.Failed || (got is Fetch.Ok && !got.value.inPlay))
        }
    }

    @Test fun aLiveReadInFlightWhenTheBoardTurnsFinalThatComesBackLiveGetsOneFinalRead15sLater() = runTest {
        val h = harness(chlLive = true)
        h.fetcher.takesMs = 3_000
        h.repo.show(live())
        settle(dwell + 1_000)
        assertEquals(1, h.fetcher.calls.size) // in flight
        h.repo.show(live(GamePhase.FINAL))
        val b = async { h.repo.boxScore(id46) }
        settle(2_000) // the live read completes (still live)
        assertFalse("a live box never answers at FINAL", b.isCompleted)
        assertEquals(1, h.fetcher.calls.size)
        settle(floor - 1)
        assertEquals(1, h.fetcher.calls.size)
        settle(1)
        assertEquals(listOf(GamePhase.LIVE, GamePhase.FINAL), h.hints)
        settle(3_000)
        assertEquals(ChlHubFixtures.boxOhl29239(), (b.await() as Fetch.Ok).value)
        settle(SportsConstants.HUB_CHL_STARS_WAIT_MS)
        assertEquals("at most one extra read", 2, h.fetcher.calls.size)
        assertEquals(ChlHubFixtures.boxOhl29239(), (box(h) as Fetch.Ok).value)
    }

    @Test fun aLiveReadInFlightWhenTheBoardTurnsFinalThatComesBackFinalIsTheFinalAnswer() = runTest {
        val h = harness(chlLive = true)
        h.fetcher.takesMs = 3_000
        h.fetcher.answer = { id, _, now -> chlAnswer(id, GamePhase.FINAL, now) } // the body is already final
        h.repo.show(live())
        settle(dwell + 1_000)
        h.repo.show(live(GamePhase.FINAL))
        val b = async { h.repo.boxScore(id46) }
        settle(2_000)
        assertEquals(ChlHubFixtures.boxOhl29239(), (b.await() as Fetch.Ok).value)
        settle(SportsConstants.HUB_CHL_STARS_WAIT_MS)
        assertEquals("no second read", listOf(GamePhase.LIVE), h.hints)
        assertEquals(GamePhase.FINAL, h.ready.detail.fetchedPhase)
    }

    @Test fun whileFailingTheLiveBoxAnswersFromTheSlotAndWithoutOneIsFailed() = runTest {
        val h = harness(chlLive = true)
        var fail = false
        h.fetcher.answer = { id, hint, now -> if (fail) DetailAnswer(Fetch.Failed(FailKind.HTTP_5XX, null, now), false) else chlAnswer(id, hint, now) }
        h.repo.show(live())
        settle(dwell)
        fail = true
        settle(liveMs)
        assertEquals(2, h.fetcher.calls.size)
        assertTrue(h.ready.failing)
        val b = box(h) as Fetch.Ok
        assertEquals(ChlHubFixtures.boxLiveGoalsOhl29248(), b.value)
        assertEquals(2, h.fetcher.calls.size)
        // Another game, failing from its first read: nothing saved, so Failed (and no forced request while backing off).
        h.repo.show(live().let { SportsFixtures.game(id = "29247", phase = GamePhase.LIVE, league = League.OHL, startUtcMs = it.startUtcMs) })
        settle(dwell)
        assertEquals(DetailState.Failed(GameId(League.OHL, "29247"), FailKind.HTTP_5XX), h.state)
        val calls = h.fetcher.calls.size
        assertEquals(FailKind.HTTP_5XX, (box(h, GameId(League.OHL, "29247")) as Fetch.Failed).kind)
        assertEquals(calls, h.fetcher.calls.size)
    }

    @Test fun aFailedReadAnswersAWaitingLiveBoxWithTheSlot() = runTest {
        val h = harness(chlLive = true)
        var fail = false
        h.fetcher.answer = { id, hint, now -> if (fail) DetailAnswer(Fetch.Failed(FailKind.IO, null, now), false) else chlAnswer(id, hint, now) }
        h.repo.show(live())
        settle(dwell)
        fail = true
        h.fetcher.takesMs = 2_000
        settle(liveMs) // the next read is in flight
        val b = async { h.repo.boxScore(id46) }
        runCurrent()
        assertFalse(b.isCompleted)
        settle(2_000)
        assertEquals(ChlHubFixtures.boxLiveGoalsOhl29248(), (b.await() as Fetch.Ok).value)
    }

    @Test fun theGateClosedOrShowNullMakesNoRequest() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live())
        settle(dwell)
        assertEquals(1, h.fetcher.calls.size)
        h.signals.foreground.value = false
        settle(10 * liveMs)
        assertEquals(1, h.fetcher.calls.size)
        assertEquals(FailKind.HTTP_OTHER, (box(h) as Fetch.Failed).kind)
        h.signals.foreground.value = true
        runCurrent()
        assertEquals("back in the foreground: the overdue read", 2, h.fetcher.calls.size)
        h.repo.show(null)
        settle(10 * liveMs)
        assertEquals(2, h.fetcher.calls.size)
        assertEquals(DetailState.None, h.state)
        assertEquals(FailKind.HTTP_OTHER, (box(h) as Fetch.Failed).kind)
        h.signals.online.value = false
        h.repo.show(live())
        settle(dwell + 10 * liveMs)
        assertEquals(2, h.fetcher.calls.size)
        assertEquals(0, h.fetcher.boxCalls)
    }

    @Test fun liveBacksOffAndHonoursRetryAfter() = runTest {
        val h = harness(chlLive = true)
        var kind: FailKind? = null
        h.fetcher.answer = { id, hint, now -> kind?.let { DetailAnswer(Fetch.Failed(it, if (it == FailKind.HTTP_429) 900 else null, now), false) } ?: chlAnswer(id, hint, now) }
        h.repo.show(live())
        settle(dwell)
        kind = FailKind.HTTP_429
        settle(liveMs)
        assertEquals(2, h.fetcher.calls.size)
        h.repo.retry() // ignored while refused
        settle(900_000 - 1)
        assertEquals("Retry-After 900 s", 2, h.fetcher.calls.size)
        kind = FailKind.REFUSED
        settle(1)
        assertEquals(3, h.fetcher.calls.size)
        settle(SportsConstants.BACKOFF_MAX_MS - 1)
        assertEquals("REFUSED waits at least 300 s", 3, h.fetcher.calls.size)
        kind = null
        settle(1)
        assertEquals(4, h.fetcher.calls.size)
        assertFalse(h.ready.failing)
        val t = h.times.last()
        settle(liveMs)
        assertEquals("back to 60 s", t + liveMs, h.times.last())
    }

    @Test fun aTransientLiveFailureBacksOffFasterThanTheCadence() = runTest {
        val h = harness(chlLive = true)
        var fail = true
        h.fetcher.answer = { id, hint, now -> if (fail) DetailAnswer(Fetch.Failed(FailKind.HTTP_5XX, null, now), false) else chlAnswer(id, hint, now) }
        h.repo.show(live())
        settle(dwell)
        assertEquals(DetailState.Failed(id46, FailKind.HTTP_5XX), h.state)
        fail = false
        settle(SportsConstants.BACKOFF_BASE_MS * 6 / 5)
        assertEquals(2, h.fetcher.calls.size)
        val gap = h.times[1] - h.times[0]
        assertTrue("$gap", gap in SportsConstants.BACKOFF_BASE_MS * 4 / 5..SportsConstants.BACKOFF_BASE_MS * 6 / 5)
        assertTrue(h.state is DetailState.Ready)
    }

    @Test fun thePostponedStayBoardOnlyWithTheLiveSwitchOn() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(ohl(GamePhase.POSTPONED))
        settle(dwell + SportsConstants.HUB_NFL_PRE_MS)
        assertEquals(DetailState.BoardOnly(id46), h.state)
        assertTrue(h.fetcher.calls.isEmpty())
        assertEquals(FailKind.HTTP_OTHER, (box(h) as Fetch.Failed).kind)
    }

    @Test fun aLiveAnswerIsNeverPartialSoThePartialReReadNeverApplies() = runTest {
        val h = harness(chlLive = true)
        h.repo.show(live(GamePhase.INTERMISSION))
        settle(dwell + breakMs - 1)
        assertEquals("no 120 s partial-style re-read before the break cadence", 1, h.fetcher.calls.size)
        assertFalse(h.ready.partial)
    }

    @Test fun theNhlIsUnaffectedByTheLiveSwitchAndTheStartCap() = runTest {
        // An NHL game 10 h past its start keeps the 30 s aligned cadence: no cap outside the CHL.
        val h = harness(chlLive = true)
        h.fetcher.answer = { id, _, now -> DetailAnswer(Fetch.Ok(ChlHubFixtures.finalOhl29239().copy(id = id, fetchedPhase = GamePhase.LIVE), now, null, 0), false) }
        h.repo.show(SportsFixtures.game(id = "2026020999", phase = GamePhase.LIVE, league = League.NHL, startUtcMs = wallBase - 10 * 3_600_000L))
        settle(dwell + 5 * SportsConstants.DAY_POLL_LIVE_MS)
        assertTrue("${h.times}", h.fetcher.calls.size >= 4)
    }

    @Test fun trimReachesTheChlSourceHook() = runTest {
        val h = harness()
        h.repo.show(ohl(GamePhase.PRE))
        settle(dwell)
        h.repo.trim()
        runCurrent()
        assertEquals(1, trims)
        assertTrue(h.state is DetailState.Ready)
    }

    companion object {
        /**
         * The fetcher's default: the fixtures' pre-game at SCHEDULED / PRE, the final (stars, box) at FINAL; (CHL live) the
         * live capture 29248 at LIVE and the break 29241 at INTERMISSION, each with its `inPlay` box.
         */
        internal fun chlAnswer(id: GameId, hint: GamePhase?, now: Long): DetailAnswer = when (hint) {
            GamePhase.FINAL -> DetailAnswer(
                Fetch.Ok(ChlHubFixtures.finalOhl29239().copy(id = id), now, null, 0),
                false,
                Fetch.Ok(ChlHubFixtures.boxOhl29239(), now, null, 0),
            )
            GamePhase.LIVE -> DetailAnswer(
                Fetch.Ok(ChlHubFixtures.liveGoalsOhl29248().copy(id = id), now, null, 0),
                false,
                Fetch.Ok(ChlHubFixtures.boxLiveGoalsOhl29248(), now, null, 0),
            )
            GamePhase.INTERMISSION -> DetailAnswer(
                Fetch.Ok(ChlHubFixtures.intOhl29241().copy(id = id), now, null, 0),
                false,
                Fetch.Ok(ChlHubFixtures.boxIntOhl29241(), now, null, 0),
            )
            else -> DetailAnswer(Fetch.Ok(pre(id), now, null, 0), false)
        }

        internal fun pre(id: GameId): GameDetail = ChlHubFixtures.preOhl29246().copy(id = id)
    }
}
