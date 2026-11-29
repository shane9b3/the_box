package app.thebox.core.setup.lan

import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The paired-time clocks of a CHANNEL_EDITOR session (docs/design/m6-phone-editor.md §5.6, review S1, §10.1
 * `PairingSessionEditorTest`): 4 h from the first pairing, 20 min without the paired phone's authorised requests, 60 min
 * without a landed write; nobody else keeps it alive. Sessions without `pairedMaxMs` keep today's rules.
 */
class PairingSessionEditorTest {
    private val now = AtomicLong(1_000_000L)
    private var counter = 0
    private val phone = "192.168.1.50"
    private val other = "192.168.1.77"
    private val min = 60_000L

    private fun editor() = PairingSession(
        { now.get() }, { b -> for (i in b.indices) b[i] = (counter++ * 41 + i).toByte() },
        idleMs = LanLimits.EDITOR_IDLE_MS, pairedMaxMs = LanLimits.EDITOR_MAX_MS, activityIdleMs = LanLimits.EDITOR_ACTIVITY_IDLE_MS,
    )

    private fun plain() = PairingSession({ now.get() }, { b -> for (i in b.indices) b[i] = (counter++ * 41 + i).toByte() })

    private fun pair(s: PairingSession, ip: String = phone) = assertIs<PairingSession.PairResult.Paired>(s.pairWithToken(s.token, ip)).cookie

    /** The paired phone polls (and writes, so the activity clock stays fresh) every [stepMs] for [totalMs]. */
    private fun keepAlive(s: PairingSession, cookie: String, totalMs: Long, stepMs: Long = 5 * min, write: Boolean = true) {
        var t = 0L
        while (t < totalMs) {
            now.addAndGet(stepMs)
            t += stepMs
            assertEquals(PairingSession.Auth.OK, s.authorize(cookie, phone))
            if (write) s.noteActivity()
            if (s.checkExpiry() != null) return
        }
    }

    @Test
    fun theCapIsFourHoursFromTheFirstPairingAndARePairKeepsIt() {
        val s = editor()
        val first = pair(s)
        val pairedAt = s.pairedAtMs
        keepAlive(s, first, 2 * 60 * min)
        val second = pair(s) // a same-IP re-pair two hours in
        assertEquals(pairedAt, s.pairedAtMs)
        keepAlive(s, second, 2 * 60 * min - 5 * min)
        assertNull(s.checkExpiry(), "3 h 55 min in, still alive")
        now.addAndGet(5 * min)
        assertEquals(LanFailure.EXPIRED, s.checkExpiry())
    }

    @Test
    fun twentyMinutesWithoutThePairedPhoneEndsIt() {
        val s = editor()
        val c = pair(s)
        now.addAndGet(19 * min)
        assertNull(s.checkExpiry())
        assertEquals(PairingSession.Auth.OK, s.authorize(c, phone))
        now.addAndGet(19 * min)
        assertNull(s.checkExpiry())
        now.addAndGet(LanLimits.EDITOR_IDLE_MS - 19 * min)
        assertEquals(LanFailure.EXPIRED, s.checkExpiry())
    }

    @Test
    fun anotherHostCannotKeepItAlive() {
        val s = editor()
        val c = pair(s)
        // 25 min of requests from another IP (with and without the stolen cookie) and pairing attempts.
        repeat(25) { i ->
            now.addAndGet(min)
            s.authorize(c, other)
            s.authorize(null, other)
            s.pairWithCode("000000", other)
            s.pairWithToken(s.token, other)
            if (i == 19) assertEquals(LanFailure.EXPIRED, s.checkExpiry(), "expired at 20 min") else if (i < 19) assertNull(s.checkExpiry())
        }
    }

    @Test
    fun pairingAttemptsAndUnauthorisedRequestsFromThePhoneDoNotRefreshIt() {
        val s = editor()
        pair(s)
        val last = s.lastRequestAtMs
        now.addAndGet(10 * min)
        s.pairWithCode("000000", phone)
        s.authorize(null, phone) // the cookie got lost: NO_SESSION
        s.pairWithToken("AAAAAAAAAAAAAAAAAAAAAA", phone)
        assertEquals(last, s.lastRequestAtMs)
    }

    @Test
    fun sixtyMinutesWithoutAWriteEndsItWhilePollsContinue() {
        val s = editor()
        val c = pair(s)
        keepAlive(s, c, 59 * min, stepMs = min, write = false)
        assertNull(s.checkExpiry())
        now.addAndGet(min)
        assertEquals(PairingSession.Auth.OK, s.authorize(c, phone))
        assertEquals(LanFailure.EXPIRED, s.checkExpiry())
    }

    @Test
    fun aWriteRestartsTheActivityClock() {
        val s = editor()
        val c = pair(s)
        keepAlive(s, c, 50 * min, stepMs = min, write = false)
        s.noteActivity()
        keepAlive(s, c, 50 * min, stepMs = min, write = false)
        assertNull(s.checkExpiry(), "100 min in, 50 since the write")
        assertEquals(now.get() - 50 * min + LanLimits.EDITOR_ACTIVITY_IDLE_MS, s.expiresAtMs)
    }

    @Test
    fun expiresAtIsTheEarliestDeadline() {
        val s = editor()
        val t0 = now.get()
        assertEquals(minOf(t0 + LanLimits.PAIR_MAX_MS, t0 + LanLimits.EDITOR_IDLE_MS), s.expiresAtMs, "before pairing")
        pair(s)
        assertEquals(t0 + LanLimits.EDITOR_IDLE_MS, s.expiresAtMs)
        s.end(null)
        assertNull(s.expiresAtMs)
    }

    @Test
    fun beforePairingAndForOtherPurposesTheRulesAreUnchanged() {
        // An unpaired editor session: the 30 min pre-pair cap applies, any request counts.
        val e = editor()
        repeat(29) { now.addAndGet(min); e.authorize(null, other) }
        assertNull(e.checkExpiry())
        now.addAndGet(min)
        assertEquals(LanFailure.EXPIRED, e.checkExpiry())
        // A paired SETUP session: any request still refreshes it, and the absolute cap stays from the start.
        val s = plain()
        pair(s)
        val before = s.lastRequestAtMs
        now.addAndGet(min)
        s.authorize(null, other)
        assertEquals(now.get(), s.lastRequestAtMs)
        assertEquals(before!! + min, s.lastRequestAtMs)
        repeat(28) { now.addAndGet(min); s.authorize(null, phone) }
        now.addAndGet(min)
        assertEquals(LanFailure.EXPIRED, s.checkExpiry(), "PAIR_MAX_MS from the start, paired or not")
    }
}
