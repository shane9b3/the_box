package app.thebox.core.setup.lan

import app.thebox.core.phoneeditor.FakePhoneEditorEnvironment
import app.thebox.core.phoneeditor.PhoneEditorApi
import app.thebox.core.phoneeditor.PhoneEditorWire
import app.thebox.core.settings.PhonePurpose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [LanPhoneLink] for CHANNEL_EDITOR (docs/design/m6-phone-editor.md §5.6, review B5 / S15, §10.1 `LanPhoneLinkEditorTest`),
 * end to end over in-memory connections with [PhoneEditorApi] over the core fake repository.
 */
class LanPhoneLinkEditorTest {
    private val tv = "192.168.1.20"
    private val host = "$tv:${LanLimits.PHONE_PORT_PREFERRED}"
    private val now = AtomicLong(1_000_000L)
    private var counter = 0
    private val transport = FakeTransportAdapter()
    private lateinit var scope: CoroutineScope
    private lateinit var spool: File
    private lateinit var link: LanPhoneLink
    private val env = FakePhoneEditorEnvironment().apply {
        repo.group("xcat:1", "News")
        repo.channel("xc:1", "News 1", "xcat:1")
    }

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        spool = Files.createTempDirectory("phone-ed-link").toFile()
        link = LanPhoneLink(
            object : LanAddressFinder {
                override fun find() = tv
                override fun vpnActive() = false
            },
            transport, { "<$it>".toByteArray() }, spool, scope, clock = { now.get() },
            randomBytes = { b -> for (i in b.indices) b[i] = (counter++ * 37 + i).toByte() }, tickMs = 5,
            editorFactory = PhoneEditorApi.factory(env, clock = { now.get() }),
        )
    }

    @AfterTest
    fun tearDown() {
        link.stop()
        scope.cancel()
        spool.deleteRecursively()
    }

    private fun startEditor(): String {
        link.start(PhonePurpose.CHANNEL_EDITOR, PhoneContext(null, null, emptyList(), playlistId = 7))
        assertEquals(ServerPhase.WAITING, link.state.value.phase)
        val token = link.state.value.qrUrl!!.substringAfter("/s/")
        val r = transport.exchange(get("/s/$token", host))
        assertEquals("/app", r.headers["location"])
        return assertNotNull(r.cookie())
    }

    private var rids = 0
    private fun hideBody() = "{\"pl\":7,\"rid\":\"rid${(++rids).toString().padStart(13, '0')}\",\"op\":\"hideGroups\",\"keys\":[\"xcat:1\"],\"hidden\":true}"

    @Test
    fun anEditorSessionServesTheEditorAndCarriesItsStateAndFields() {
        val cookie = startEditor()
        assertEquals("<editor.html>", transport.exchange(get("/app", host, cookie)).body)
        val st = link.state.value
        assertEquals(ServerPhase.PAIRED, st.phase)
        assertEquals(PhonePurpose.CHANNEL_EDITOR, st.purpose)
        assertEquals(0, st.phoneWrites)
        assertNull(st.lastPhoneWriteAtMs)
        assertEquals(now.get() + LanLimits.EDITOR_IDLE_MS, st.expiresAtMs)
        val state = transport.exchange(get("/api/state", host, cookie))
        assertEquals(200, state.status)
        val editor = Json.parseToJsonElement(state.body).jsonObject["editor"]!!.jsonObject
        assertEquals(7L, editor["playlistId"]!!.jsonPrimitive.long)
        assertEquals(setOf("version", "playlistId", "pinSet"), editor.keys)

        now.addAndGet(1_000)
        val w = transport.exchange(post("/api/ed/write", host, hideBody(), cookie))
        assertEquals(200, w.status, w.body)
        val after = awaitValue { link.state.value.takeIf { it.phoneWrites == 1 } }
        assertEquals(now.get(), after.lastPhoneWriteAtMs)
        assertTrue(env.repo.groups.single().hidden)
        // Other purposes do not get the editor.
        link.start(PhonePurpose.SETUP)
        assertEquals(PhonePurpose.SETUP, link.state.value.purpose)
        assertEquals(0, link.state.value.phoneWrites)
    }

    @Test
    fun gracefulStopLetsThePhoneReadWhyAndNeverStopsTheNextSession() {
        val cookie = startEditor()
        link.stop(graceful = true)
        assertEquals(ServerPhase.CLOSED, link.state.value.phase, "the TV sees it closed at once")
        val st = transport.exchange(get("/api/state", host, cookie))
        assertEquals(410, st.status)
        assertTrue(PhoneEditorWire.WHY_STOPPED_ON_TV in st.body, st.body)
        val ed = transport.exchange(get("/api/ed/groups/open", host, cookie))
        assertEquals(410, ed.status)
        assertTrue(PhoneEditorWire.WHY_STOPPED_ON_TV in ed.body, ed.body)
        assertEquals(ServerPhase.CLOSED, link.state.value.phase, "requests in the grace do not reopen it on the TV")
        // B5: a backup started inside the grace is not stopped by the delayed stop.
        Thread.sleep(300)
        link.start(PhonePurpose.BACKUP_DOWNLOAD)
        assertEquals(ServerPhase.WAITING, link.state.value.phase)
        Thread.sleep(LanLimits.EDITOR_STOP_GRACE_MS + 700)
        assertEquals(ServerPhase.WAITING, link.state.value.phase)
        assertEquals(PhonePurpose.BACKUP_DOWNLOAD, link.state.value.purpose)
    }

    @Test
    fun everyOtherStopIsImmediate() {
        startEditor()
        link.stop()
        assertEquals(ServerPhase.CLOSED, link.state.value.phase)
        startEditor()
        link.stop(graceful = false)
        assertEquals(ServerPhase.CLOSED, link.state.value.phase)
        // A graceful stop of another purpose is a plain stop.
        link.start(PhonePurpose.SETUP)
        link.stop(graceful = true)
        assertEquals(ServerPhase.CLOSED, link.state.value.phase)
        link.start(PhonePurpose.SETUP)
        assertEquals(ServerPhase.WAITING, link.state.value.phase)
    }

    @Test
    fun carriedOffersAreDeletedOnAnEditorStart() {
        val out = Files.createTempDirectory("phone-out").toFile()
        try {
            val f = File(out, "TheBox-backup.thebox").apply { writeText("x") }
            link.offerDownload(f.name, f.path, "application/octet-stream") // no server yet: kept for the next start
            assertTrue(f.exists())
            val cookie = startEditor()
            assertFalse(f.exists(), "S15: an editor session never hands on a download")
            assertEquals(409, transport.exchange(get("/api/download/${f.name}", host, cookie)).status)
            assertFalse("TheBox-backup" in transport.exchange(get("/api/state", host, cookie)).body)
        } finally {
            out.deleteRecursively()
        }
    }

    @Test
    fun aPairedEditorSessionExpiresAfterTwentyIdleMinutes() {
        val cookie = startEditor()
        repeat(4) { // 40 min of polls: past the 30 min pre-pair cap, which no longer applies once paired
            now.addAndGet(10 * 60_000L)
            assertEquals(200, transport.exchange(get("/api/state", host, cookie)).status)
        }
        Thread.sleep(50)
        assertEquals(ServerPhase.PAIRED, link.state.value.phase)
        now.addAndGet(LanLimits.EDITOR_IDLE_MS)
        val failed = awaitValue { link.state.value.takeIf { it.phase == ServerPhase.FAILED } }
        assertEquals(LanFailure.EXPIRED, failed.failure)
        assertEquals(PhonePurpose.CHANNEL_EDITOR, failed.purpose)
    }
}
