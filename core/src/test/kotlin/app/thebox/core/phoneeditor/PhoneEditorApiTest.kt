package app.thebox.core.phoneeditor

import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteOrigin
import app.thebox.core.editor.WriteResult
import app.thebox.core.parental.ParentalAccess
import app.thebox.core.settings.PhonePurpose
import app.thebox.core.setup.lan.BodySource
import app.thebox.core.setup.lan.HttpRequest
import app.thebox.core.setup.lan.HttpResponse
import app.thebox.core.setup.lan.LanLimits
import app.thebox.core.setup.lan.PairingSession
import app.thebox.core.setup.lan.PhoneApi
import app.thebox.core.setup.lan.awaitValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `/api/ed/` endpoints (docs/design/m6-phone-editor.md §5.2–§5.5, §10.1 `PhoneEditorApiTest`) through [PhoneApi] — the same gate
 * the LAN server runs — over [FakePhoneEditorRepository].
 */
class PhoneEditorApiTest {
    private val tvIp = "192.168.1.20"
    private val phoneIp = "192.168.1.34"
    private val hostPort = "$tvIp:${LanLimits.PHONE_PORT_PREFERRED}"
    private val now = AtomicLong(5_000_000L)
    private val counter = AtomicInteger(0)
    private val rigs = ArrayList<Rig>()
    private val ridSeq = AtomicInteger(0)

    @AfterTest
    fun tearDown() {
        rigs.forEach { it.close() }
    }

    private inner class Rig(
        val env: FakePhoneEditorEnvironment = FakePhoneEditorEnvironment(),
        purpose: PhonePurpose = PhonePurpose.CHANNEL_EDITOR,
        readTimeoutMs: Long = 3_000,
        writeWaitMs: Long = 3_000,
        versionDebounceMs: Long = 20,
        withEditor: Boolean = true,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = PairingSession({ now.get() }, { b -> val n = counter.incrementAndGet(); for (i in b.indices) b[i] = (n * 37 + i).toByte() })
        val writes = AtomicInteger(0)
        val spool: File = Files.createTempDirectory("phone-ed").toFile()
        val editor = if (withEditor) {
            PhoneEditorApi(
                env, session, 7, scope, { writes.incrementAndGet() }, Dispatchers.IO, { now.get() },
                readTimeoutMs = readTimeoutMs, writeWaitMs = writeWaitMs, versionDebounceMs = versionDebounceMs,
            )
        } else {
            null
        }
        val api = PhoneApi(session, purpose, hostPort, { name -> "<$name>".encodeToByteArray() }, spool, onSubmission = {}, editor = editor)
        val cookie: String = assertIs<PairingSession.PairResult.Paired>(session.pairWithToken(session.token, phoneIp)).cookie
        val bodies: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            rigs += this
        }

        val repo get() = env.repo

        fun get(path: String, query: Map<String, String> = emptyMap(), ip: String = phoneIp, cookie: String? = this.cookie): Res =
            send(HttpRequest("GET", path, query, headers(cookie, post = false), ip, null))

        fun post(path: String, body: String, ip: String = phoneIp, cookie: String? = this.cookie, xTheBox: Boolean = true): Res =
            send(HttpRequest("POST", path, emptyMap(), headers(cookie, post = xTheBox), ip, Body(body.encodeToByteArray())))

        private fun headers(cookie: String?, post: Boolean) = buildMap {
            put("host", hostPort)
            if (post) put("x-thebox", "1")
            if (cookie != null) put("cookie", "tb=$cookie")
        }

        private fun send(r: HttpRequest): Res = Res(api.handle(r)).also { res -> bodies += res.text }

        fun write(op: String, fields: JsonObject.() -> Map<String, kotlinx.serialization.json.JsonElement> = { emptyMap() }, rid: String = rid(), pl: Long = 7): Res =
            post("/api/ed/write", writeBody(op, rid, pl, fields))

        fun groupsOpen(hidden: Boolean = false, keep: String? = null) =
            get("/api/ed/groups/open", buildMap { put("hidden", if (hidden) "1" else "0"); keep?.let { put("keep", it) } })

        fun channelsOpen(list: String = "all", g: String? = null, q: String? = null, f: String? = null, keep: String? = null) =
            get("/api/ed/channels/open", buildMap { put("list", list); g?.let { put("g", it) }; q?.let { put("q", it) }; f?.let { put("f", it) }; keep?.let { put("keep", it) } })

        /** The handles of the first [n] rows of All, paging as the phone does. */
        fun handles(n: Int, list: String = "all", g: String? = null): List<String> {
            val open = channelsOpen(list, g)
            assertEquals(200, open.status, open.text)
            val snap = open.json["snap"]!!.jsonPrimitive.content
            val out = ArrayList<String>()
            open.json["rows"]!!.jsonArray.forEach { out += it.jsonObject["k"]!!.jsonPrimitive.content }
            while (out.size < n) {
                val page = get("/api/ed/channels/rows", mapOf("snap" to snap, "from" to out.size.toString(), "n" to "100"))
                assertEquals(200, page.status, page.text)
                val rows = page.json["rows"]!!.jsonArray
                if (rows.isEmpty()) break
                rows.forEach { out += it.jsonObject["k"]!!.jsonPrimitive.content }
            }
            return out.take(n)
        }

        fun close() {
            editor?.close()
            scope.cancel()
            spool.deleteRecursively()
        }
    }

    private class Body(val bytes: ByteArray) : BodySource {
        override val length: Long = bytes.size.toLong()
        override fun copyTo(sink: OutputStream, max: Long): Long {
            ByteArrayInputStream(bytes).copyTo(sink)
            return length
        }
    }

    class Res(val r: HttpResponse) {
        val status get() = r.status
        val text: String = r.body?.decodeToString().orEmpty()
        val json: JsonObject by lazy { Json.parseToJsonElement(text).jsonObject }
        val error: String? get() = (json["error"] as? JsonPrimitive)?.content
    }

    private fun rid(): String = "rid" + ridSeq.incrementAndGet().toString().padStart(13, '0')

    private fun writeBody(op: String, rid: String, pl: Long, fields: JsonObject.() -> Map<String, kotlinx.serialization.json.JsonElement>): String =
        buildJsonObject {
            put("pl", pl)
            put("rid", rid)
            put("op", op)
            JsonObject(emptyMap()).fields().forEach { (k, v) -> put(k, v) }
        }.toString()

    private fun strs(vararg s: String) = JsonArray(s.map(::JsonPrimitive))
    private fun strs(s: List<String>) = JsonArray(s.map(::JsonPrimitive))

    /** Two provider groups and a custom one; Xtream-style keys. */
    private fun basic(env: FakePhoneEditorEnvironment = FakePhoneEditorEnvironment()): FakePhoneEditorEnvironment {
        val r = env.repo
        r.group("xcat:1", "News")
        r.group("xcat:2", "Sports")
        r.group("xcat:3", "Adult", adult = true)
        for (i in 1..5) r.channel("xc:$i", "News $i", "xcat:1")
        for (i in 6..9) r.channel("xc:$i", "Sport $i", "xcat:2")
        r.channel("xc:10", "Late", "xcat:3")
        return env
    }

    // ---------------------------------------------------------------------------------------------- gate

    @Test
    fun theGateIsPairingThePurposeTheAddressAndTheHeader() {
        val rig = Rig(basic())
        assertEquals(401, rig.get("/api/ed/groups/open", cookie = null).status)
        assertEquals(403, rig.get("/api/ed/groups/open", ip = "192.168.1.77").status)
        assertEquals(403, rig.post("/api/ed/write", "{}", xTheBox = false).status)
        assertEquals(200, rig.groupsOpen().status)
        for (p in PhonePurpose.entries - PhonePurpose.CHANNEL_EDITOR) {
            val other = Rig(basic(), purpose = p)
            assertEquals(409, other.get("/api/ed/groups/open").status, "purpose $p")
            assertEquals(409, other.get("/editor.js").status, "purpose $p")
            assertEquals("<app.html>", other.get("/app").text, "purpose $p keeps its page")
        }
        assertEquals("<editor.html>", rig.get("/app").text)
        assertEquals(200, rig.get("/editor.js").status)
        assertEquals(200, rig.get("/editor-core.js").status)
        // No handler wired: 503 not_ready.
        val bare = Rig(basic(), withEditor = false)
        assertEquals(503, bare.get("/api/ed/groups/open").status)
        assertEquals(PhoneEditorWire.E_NOT_READY, bare.get("/api/ed/groups/open").error)
    }

    @Test
    fun downloadsAreRefusedInAnEditorSession() {
        val rig = Rig(basic())
        assertEquals(409, rig.get("/api/download/TheBox-backup.thebox").status) // S15
        assertEquals(409, rig.post("/api/passphrase", "{\"passphrase\":\"x\"}").status)
    }

    // ---------------------------------------------------------------------------------------------- lists

    @Test
    fun groupsOpenPagesAndNamesLeaveOutLockedOutGroups() {
        val env = basic()
        env.repo.group("xcat:4", "Private", locked = true)
        env.repo.channel("xc:11", "Secret", "xcat:4")
        val rig = Rig(env)
        // No PIN: nothing is locked out; the adult group carries the 18+ chip.
        val open = rig.groupsOpen()
        assertEquals(200, open.status, open.text)
        assertEquals(4, open.json["count"]!!.jsonPrimitive.int)
        val adult = open.json["rows"]!!.jsonArray.map { it.jsonObject }.first { it["k"]!!.jsonPrimitive.content == "xcat:3" }
        assertEquals(true, adult["ad"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, open.json["pinSet"]!!.jsonPrimitive.content.toBoolean())
        // A PIN set: the locked and the adult (auto-lock) groups are gone from open and names, and no 18+ chip.
        env.pin(set = true, unlocked = true)
        val locked = rig.groupsOpen()
        val keys = locked.json["rows"]!!.jsonArray.map { it.jsonObject["k"]!!.jsonPrimitive.content }
        assertEquals(listOf("xcat:1", "xcat:2"), keys)
        assertTrue(locked.json["rows"]!!.jsonArray.all { it.jsonObject["ad"]!!.jsonPrimitive.content == "false" })
        assertEquals(true, locked.json["pinSet"]!!.jsonPrimitive.content.toBoolean())
        val names = rig.get("/api/ed/groups/names")
        assertEquals(2, names.json["count"]!!.jsonPrimitive.int)
        assertFalse("Private" in names.text || "Adult" in names.text, names.text)
        // A locked-out group's channels open as gone, exactly like an absent group (B3).
        assertEquals(PhoneEditorWire.E_GONE, rig.channelsOpen("group", g = "xcat:4").error)
        assertEquals(PhoneEditorWire.E_GONE, rig.channelsOpen("group", g = "xcat:99").error)
        // Paging through the group snapshot.
        val snap = locked.json["snap"]!!.jsonPrimitive.content
        val page = rig.get("/api/ed/groups/rows", mapOf("snap" to snap, "from" to "1", "n" to "5"))
        assertEquals(listOf("xcat:2"), page.json["rows"]!!.jsonArray.map { it.jsonObject["k"]!!.jsonPrimitive.content })
    }

    /** Code review 2026-11-29 K2: `mv` never names a provider group the phone may not list. */
    @Test
    fun aChannelMovedOutOfALockedGroupDoesNotNameIt() {
        val env = basic()
        env.repo.group("xcat:4", "Private", locked = true)
        env.repo.channel("xc:11", "Secret", "xcat:4").group = "xcat:1" // moved on the TV into News
        env.repo.ch("xc:6").group = "xcat:1" // and an unlocked one
        val rig = Rig(env)
        fun mvOf(name: String, res: Res) = res.json["rows"]!!.jsonArray.map { it.jsonObject }
            .first { it["n"]!!.jsonPrimitive.content == name }["mv"]?.jsonPrimitive?.content
        // No PIN: nothing is locked out, the name shows.
        assertEquals("Private", mvOf("Secret", rig.channelsOpen("group", g = "xcat:1")))
        // A PIN set (the TV unlocked): still "moved", but the locked group's name stays on the TV.
        env.pin(set = true, unlocked = true)
        for (open in listOf(rig.channelsOpen("group", g = "xcat:1"), rig.channelsOpen())) {
            assertEquals(200, open.status, open.text)
            assertEquals("", mvOf("Secret", open), "moved, no name")
            assertEquals("Sports", mvOf("Sport 6", open), "an unlocked group keeps its name")
            assertFalse("Private" in open.text, open.text)
        }
        // And on a later page too.
        val snap = rig.channelsOpen().json["snap"]!!.jsonPrimitive.content
        val page = rig.get("/api/ed/channels/rows", mapOf("snap" to snap, "from" to "0"))
        assertEquals("", mvOf("Secret", page))
    }

    /** Code review 2026-11-29 K3: the locked-out count is a group view's note only, never a name oracle. */
    @Test
    fun lockedOutIsCountedInGroupViewsOnly() {
        val env = basic()
        env.repo.channel("xc:12", "Playboy", "xcat:1", locked = true)
        env.pin(set = true)
        val rig = Rig(env)
        fun lockedOut(r: Res): Int { assertEquals(200, r.status, r.text); return r.json["lockedOut"]!!.jsonPrimitive.int }
        assertEquals(1, lockedOut(rig.channelsOpen("group", g = "xcat:1")), "the group's note row")
        for (q in listOf("P", "Pl", "Play", "Playb", "Playc", "News")) assertEquals(0, lockedOut(rig.channelsOpen("find", q = q)), "find $q")
        assertEquals(0, lockedOut(rig.channelsOpen()), "All")
        assertEquals(0, lockedOut(rig.channelsOpen(f = "hidden")), "All, hidden")
    }

    @Test
    fun hiddenGroupsAreListedOnlyWhenAsked() {
        val env = basic()
        env.repo.groups.first { it.key == "xcat:2" }.hidden = true
        val rig = Rig(env)
        assertEquals(2, rig.groupsOpen().json["count"]!!.jsonPrimitive.int)
        val all = rig.groupsOpen(hidden = true)
        assertEquals(3, all.json["count"]!!.jsonPrimitive.int)
        assertEquals(1, all.json["hiddenCount"]!!.jsonPrimitive.int)
        assertEquals(1, rig.groupsOpen(hidden = true, keep = "xcat:2").json["keepIndex"]!!.jsonPrimitive.int)
        assertEquals(-1, rig.groupsOpen(keep = "xcat:2").json["keepIndex"]!!.jsonPrimitive.int, "a hidden group is not in the shown list")
    }

    @Test
    fun channelsOpenKeepsTheRowAndPagesFromItsPage() {
        val env = FakePhoneEditorEnvironment()
        env.repo.group("xcat:1", "News")
        for (i in 1..150) env.repo.channel("xc:$i", "Ch $i", "xcat:1")
        val rig = Rig(env)
        val hs = rig.handles(130)
        val keep = hs[125]
        val open = rig.channelsOpen("group", g = "xcat:1", keep = keep)
        assertEquals(200, open.status, open.text)
        assertEquals(125, open.json["keepIndex"]!!.jsonPrimitive.int)
        assertEquals(120, open.json["from"]!!.jsonPrimitive.int)
        assertEquals(30, open.json["rows"]!!.jsonArray.size)
        assertEquals("News", open.json["rows"]!!.jsonArray[0].jsonObject["g"]!!.jsonPrimitive.content)
        // Find needs a query of 1..100 characters.
        assertEquals(400, rig.channelsOpen("find", q = "").status)
        assertEquals(400, rig.channelsOpen("find", q = "x".repeat(101)).status)
        assertEquals(1, rig.channelsOpen("find", q = "Ch 150").json["count"]!!.jsonPrimitive.int)
        assertEquals(400, rig.channelsOpen("bogus").status)
        assertEquals(400, rig.channelsOpen(f = "maybe").status)
    }

    @Test
    fun snapshotsAreAnLruOfFourAndPagesSayStale() {
        val rig = Rig(basic())
        val first = rig.channelsOpen().json["snap"]!!.jsonPrimitive.content
        assertEquals(200, rig.get("/api/ed/channels/rows", mapOf("snap" to first, "from" to "0")).status)
        assertFalse(rig.get("/api/ed/channels/rows", mapOf("snap" to first, "from" to "0")).json["stale"]!!.jsonPrimitive.content.toBoolean())
        // The library changes on the TV: the version moves (debounced) and the snapshot is stale.
        val v0 = rig.editor!!.stateJson()["version"]!!.jsonPrimitive.long
        rig.repo.changesFlow.tryEmit(Unit)
        awaitValue { rig.editor.stateJson()["version"]!!.jsonPrimitive.long.takeIf { it > v0 } }
        val stale = rig.get("/api/ed/channels/rows", mapOf("snap" to first, "from" to "0"))
        assertTrue(stale.json["stale"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(stale.json["version"]!!.jsonPrimitive.long > v0)
        repeat(LanLimits.EDITOR_SNAPSHOTS_MAX) { rig.groupsOpen() }
        val gone = rig.get("/api/ed/channels/rows", mapOf("snap" to first, "from" to "0"))
        assertEquals(409, gone.status)
        assertEquals(PhoneEditorWire.E_SNAPSHOT_GONE, gone.error)
        assertEquals(PhoneEditorWire.E_SNAPSHOT_GONE, rig.get("/api/ed/groups/rows", mapOf("snap" to "s999", "from" to "0")).error)
    }

    @Test
    fun aPinSetMidSessionDropsTheSnapshotsAndBumpsTheVersion() {
        val env = basic()
        val rig = Rig(env)
        val snap = rig.channelsOpen().json["snap"]!!.jsonPrimitive.content
        val v0 = rig.editor!!.stateJson()["version"]!!.jsonPrimitive.long
        env.pin(set = true)
        env.parentalFlow.tryEmit(Unit)
        awaitValue { rig.editor.stateJson()["version"]!!.jsonPrimitive.long.takeIf { it > v0 } }
        assertEquals(PhoneEditorWire.E_SNAPSHOT_GONE, rig.get("/api/ed/channels/rows", mapOf("snap" to snap, "from" to "0")).error)
        assertEquals(true, rig.editor.stateJson()["pinSet"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun capsAnswer400Or413() {
        val rig = Rig(basic())
        val snap = rig.channelsOpen().json["snap"]!!.jsonPrimitive.content
        val gsnap = rig.groupsOpen().json["snap"]!!.jsonPrimitive.content
        assertEquals(400, rig.get("/api/ed/channels/rows", mapOf("snap" to snap, "from" to "0", "n" to "101")).status)
        assertEquals(400, rig.get("/api/ed/channels/rows", mapOf("snap" to snap, "from" to "-1")).status)
        assertEquals(400, rig.get("/api/ed/channels/rows", mapOf("snap" to snap)).status)
        assertEquals(400, rig.get("/api/ed/groups/rows", mapOf("snap" to gsnap, "from" to "0", "n" to "61")).status)
        assertEquals(400, rig.get("/api/ed/groups/names", mapOf("n" to "501")).status)
        val fake = "A".repeat(PhoneEditorWire.HANDLE_CHARS)
        assertEquals(400, rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(List(501) { fake.dropLast(3) + it.toString().padStart(3, '0') })) }).status)
        assertEquals(400, rig.write("placeChannels", { mapOf("g" to JsonPrimitive("xcat:1"), "keys" to strs(List(101) { fake.dropLast(3) + it.toString().padStart(3, '0') })) }).status)
        assertEquals(400, rig.write("placeGroups", { mapOf("keys" to strs(List(101) { "xcat:$it" })) }).status)
        assertEquals(400, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(List(501) { "xcat:$it" })) }).status)
        assertEquals(400, rig.write("deleteGroups", { mapOf("keys" to strs(List(51) { "u:$it" })) }).status)
        val long = rig.write("createGroup", { mapOf("name" to JsonPrimitive("x".repeat(81))) })
        assertEquals(400, long.status)
        assertEquals(PhoneEditorWire.E_BAD_NAME, long.error)
        assertEquals(PhoneEditorWire.E_BAD_NAME, rig.write("createGroup", { mapOf("name" to JsonPrimitive(" ‮ ")) }).error)
        assertEquals(400, rig.write("frobnicate").status)
        assertEquals(400, rig.post("/api/ed/write", "{\"pl\":7,\"rid\":\"short\",\"op\":\"hideGroups\"}").status)
        // Neither or both forms of a channel target.
        assertEquals(400, rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true)) }).status)
        val big = "{\"pl\":7,\"rid\":\"${rid()}\",\"op\":\"hideGroups\",\"pad\":\"" + "x".repeat(LanLimits.EDITOR_BODY_MAX) + "\"}"
        assertEquals(413, rig.post("/api/ed/write", big).status)
        assertEquals(0, rig.repo.writes.size, "nothing ran")
    }

    @Test
    fun aWriteForAnotherPlaylistIsRefused() {
        val rig = Rig(basic())
        val r = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }, pl = 8)
        assertEquals(409, r.status)
        assertEquals(PhoneEditorWire.E_PLAYLIST_CHANGED, r.error)
        assertEquals(0, rig.repo.writes.size)
    }

    // ---------------------------------------------------------------------------------------------- handles (B3)

    @Test
    fun m3uKeysNeverReachTheWireAnd500SelectedFitTheBody() {
        val env = FakePhoneEditorEnvironment()
        env.repo.group("g:news", "News")
        // 120-character tvg: keys, plus url:/ng: keys and a logo on every row.
        for (i in 0 until 600) {
            val key = when (i % 3) {
                0 -> ("tvg:channel$i.provider.example|" + "a very long normalised channel name ").padEnd(120, 'x').take(120)
                1 -> "url:play/TOKEN$i/$i.ts?x=$i".padEnd(120, 'y')
                else -> "ng:name $i|news".padEnd(120, 'z')
            }
            env.repo.channel(key, "Channel $i", "g:news")
        }
        val rig = Rig(env)
        val handles = rig.handles(500)
        assertEquals(500, handles.size)
        assertTrue(handles.all(PhoneEditorWire::isHandle))
        val body = writeBody("hideChannels", rid(), 7) { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(handles)) }
        assertTrue(body.encodeToByteArray().size <= LanLimits.EDITOR_BODY_MAX, "500 handles fit in ${body.length} bytes")
        val r = rig.post("/api/ed/write", body)
        assertEquals(200, r.status, r.text)
        assertEquals(500, r.json["changed"]!!.jsonPrimitive.int)
        val call = rig.repo.writes.single()
        val keys = (assertIs<EditorWrite.HideChannels>(call.write).target as ChannelTarget.Keys).keys
        assertEquals(env.repo.channels.take(500).map { it.key }.toSet(), keys, "the handles resolve to the right stable keys")
        // No answer carries a stable key, a logo or an id.
        for (b in rig.bodies) {
            for (bad in listOf("url:", "tvg:", "ng:", "xc:", "logo", "\"id\"", "http://")) assertFalse(bad in b, "$bad in $b")
        }
    }

    @Test
    fun anUnknownOrMalformedHandleIsGoneOrBad() {
        val rig = Rig(basic())
        rig.handles(3)
        val unknown = PhoneEditorWire.handle(ByteArray(32), 7, "xc:1") // another secret: never emitted by this session
        val r = rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(unknown)) })
        assertEquals(409, r.status)
        assertEquals(PhoneEditorWire.E_GONE, r.error)
        assertEquals(400, rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xc:1")) }).status)
        assertEquals(0, rig.repo.writes.size)
    }

    @Test
    fun lockedOutDestinationsAndAnchorsAreGoneNeverRefused() {
        val env = basic()
        env.repo.group("xcat:4", "Private", locked = true)
        env.repo.channel("xc:11", "Secret", "xcat:4")
        env.pin(set = true)
        val rig = Rig(env)
        val hs = rig.handles(2, "group", "xcat:1")
        val move = rig.write("moveChannels", { mapOf("to" to JsonPrimitive("xcat:4"), "keys" to strs(hs)) })
        assertEquals(PhoneEditorWire.E_GONE, move.error)
        val place = rig.write("placeChannels", { mapOf("g" to JsonPrimitive("xcat:4"), "keys" to strs(hs)) })
        assertEquals(PhoneEditorWire.E_GONE, place.error)
        val anchor = rig.write("placeGroups", { mapOf("keys" to strs("xcat:1"), "after" to JsonPrimitive("xcat:4")) })
        assertEquals(PhoneEditorWire.E_GONE, anchor.error)
        // The locked channel was never shown, so it has no handle either.
        assertFalse("Secret" in rig.bodies.joinToString())
        assertTrue(rig.bodies.none { PhoneEditorWire.E_REFUSED in it })
    }

    // ---------------------------------------------------------------------------------------------- writes

    @Test
    fun writesRunWithThePhoneAccessAndOrigin() {
        val env = basic()
        val rig = Rig(env)
        val hs = rig.handles(2, "group", "xcat:1")
        assertEquals(200, rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(hs)) }).status)
        env.pin(set = true, unlocked = true) // the TV is unlocked: the phone still acts locked
        assertEquals(200, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:2")) }).status)
        env.pin(set = true, unlocked = false, autoLock = false)
        assertEquals(200, rig.write("renameGroup", { mapOf("key" to JsonPrimitive("xcat:2"), "name" to JsonPrimitive("Sport")) }).status)
        val calls = rig.repo.writes
        assertEquals(listOf(ParentalAccess.FILTERED_NO_PIN, ParentalAccess.LOCKED_AUTO, ParentalAccess.LOCKED_MANUAL_ONLY), calls.map { it.access })
        assertTrue(calls.all { it.origin == WriteOrigin.PHONE })
        assertEquals(3, rig.writes.get(), "onWrite after each landed write")
        assertNotNull(rig.session.lastActivityAtMs)
    }

    @Test
    fun everyOpMapsToItsEditorWrite() {
        val env = basic()
        env.repo.group("u:aaaaaaaaaaaaaaaa", "Picks", custom = true)
        val rig = Rig(env)
        val hs = rig.handles(3, "group", "xcat:1")
        val ok = listOf(
            rig.write("moveChannels", { mapOf("to" to JsonPrimitive("u:aaaaaaaaaaaaaaaa"), "keys" to strs(hs[0])) }),
            rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(false), "allInGroup" to buildJsonObject { put("g", "xcat:1"); put("f", "shown"); put("except", strs(hs[1])) }) }),
            rig.write("placeChannels", { mapOf("g" to JsonPrimitive("xcat:1"), "keys" to strs(hs[2]), "before" to JsonPrimitive(hs[1])) }),
            rig.write("renameChannel", { mapOf("key" to JsonPrimitive(hs[1]), "name" to JsonPrimitive("  BBC​  One ")) }),
            rig.write("placeGroups", { mapOf("keys" to strs("xcat:2"), "after" to JsonPrimitive("xcat:3")) }),
            rig.write("renameGroup", { mapOf("key" to JsonPrimitive("xcat:1"), "name" to JsonNull) }),
            rig.write("createGroup", { mapOf("name" to JsonPrimitive("Sports picks"), "before" to JsonPrimitive("xcat:2")) }),
            rig.write("deleteGroups", { mapOf("keys" to strs("u:aaaaaaaaaaaaaaaa")) }),
        )
        ok.forEach { assertEquals(200, it.status, it.text) }
        val w = rig.repo.writes.map { it.write }
        assertEquals(EditorWrite.MoveChannels(7, ChannelTarget.Keys(setOf("xc:1")), "u:aaaaaaaaaaaaaaaa"), w[0])
        assertEquals(EditorWrite.HideChannels(7, ChannelTarget.AllOf(EditorList.Group("xcat:1"), EditorFilter.SHOWN, setOf("xc:2")), false), w[1])
        assertEquals(EditorWrite.PlaceChannels(7, "xcat:1", listOf("xc:3"), null, "xc:2"), w[2])
        assertEquals(EditorWrite.RenameChannel(7, "xc:2", "BBC One"), w[3])
        assertEquals(EditorWrite.PlaceGroups(7, listOf("xcat:2"), "xcat:3", null), w[4])
        assertEquals(EditorWrite.RenameGroup(7, "xcat:1", null), w[5])
        val create = assertIs<EditorWrite.CreateGroup>(w[6])
        assertEquals(EditorWrite.CreateGroup(7, env.minted.single(), "Sports picks", "xcat:2"), create)
        assertEquals(env.minted.single(), ok[6].json["key"]!!.jsonPrimitive.content)
        assertEquals(EditorWrite.DeleteGroups(7, setOf("u:aaaaaaaaaaaaaaaa")), w[7])
    }

    @Test
    fun resultsMapToStatusesAndCodes() {
        val rig = Rig(basic())
        fun hideGroup(): Res = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) })
        val cases = listOf(
            WriteResult.Failed(WriteFailure.GONE) to PhoneEditorWire.E_GONE,
            WriteResult.Failed(WriteFailure.REFUSED) to PhoneEditorWire.E_REFUSED,
            WriteResult.Failed(WriteFailure.STORAGE) to PhoneEditorWire.E_STORAGE,
            WriteResult.Failed(WriteFailure.BUSY) to PhoneEditorWire.E_BUSY,
        )
        for ((result, code) in cases) {
            rig.repo.nextResult = result
            val r = hideGroup()
            assertEquals(409, r.status)
            assertEquals(code, r.error)
        }
        assertEquals(0, rig.writes.get(), "nothing landed")
        assertNull(rig.session.lastActivityAtMs, "a refused write is not activity")
        rig.repo.nextResult = WriteResult.Failed(WriteFailure.REFUSED)
        val del = rig.write("deleteGroups", { mapOf("keys" to strs("u:aaaaaaaaaaaaaaaa")) })
        assertEquals(PhoneEditorWire.E_REFUSED_LOCKED_MEMBERS, del.error)
        rig.repo.nextResult = WriteResult.Done(3, skippedByRule = 1, ruleHidden = "Sports")
        val done = hideGroup()
        assertEquals(200, done.status)
        assertEquals(true, done.json["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(3, done.json["changed"]!!.jsonPrimitive.int)
        assertEquals(1, done.json["skippedByRule"]!!.jsonPrimitive.int)
        assertEquals("Sports", done.json["ruleHidden"]!!.jsonPrimitive.content)
        // Every answer carries version and pinSet.
        for (b in rig.bodies) {
            val o = Json.parseToJsonElement(b).jsonObject
            assertTrue("version" in o && "pinSet" in o, b)
        }
    }

    @Test
    fun aCreateGroupKeyClashIsRetriedOnceWithANewKey() {
        val env = basic()
        val rig = Rig(env)
        rig.repo.nextResult = WriteResult.Failed(WriteFailure.STORAGE)
        val r = rig.write("createGroup", { mapOf("name" to JsonPrimitive("Picks")) })
        assertEquals(200, r.status, r.text)
        assertEquals(2, env.minted.size)
        assertEquals(env.minted[1], r.json["key"]!!.jsonPrimitive.content)
        assertEquals(env.minted.map { k -> EditorWrite.CreateGroup(7, k, "Picks", null) }, rig.repo.writes.map { it.write })
    }

    // ---------------------------------------------------------------------------------------------- idempotency (B4)

    @Test
    fun theSameRidRunsOnceAlsoWhileStillQueued() {
        val env = basic()
        val rig = Rig(env)
        val gate = CountDownLatch(1)
        rig.repo.writeGate = gate
        val rid = rid()
        val answers = Collections.synchronizedList(ArrayList<Res>())
        val first = thread { answers += rig.write("createGroup", { mapOf("name" to JsonPrimitive("Picks")) }, rid = rid) }
        awaitValue { rig.repo.writesStarted.get().takeIf { it == 1 } }
        val again = thread { answers += rig.write("createGroup", { mapOf("name" to JsonPrimitive("Picks")) }, rid = rid) }
        Thread.sleep(100)
        gate.countDown()
        first.join(5_000); again.join(5_000)
        assertEquals(2, answers.size)
        assertEquals(answers[0].text, answers[1].text)
        assertEquals(1, rig.repo.writes.size, "one CreateGroup")
        assertEquals(1, env.minted.size)
        // And once more after it finished: the stored answer, not a second run.
        val third = rig.write("createGroup", { mapOf("name" to JsonPrimitive("Picks")) }, rid = rid)
        assertEquals(answers[0].text, third.text)
        assertEquals(1, rig.repo.writes.size)
        assertEquals(1, rig.editor!!.processedWrites, "duplicates are not counted")
    }

    @Test
    fun wdCountsProcessedWritesOnly() {
        val rig = Rig(basic())
        fun wd() = rig.groupsOpen().json["wd"]!!.jsonPrimitive.int
        assertEquals(0, wd())
        val hide = { rid: String -> rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }, rid = rid) }
        assertEquals(200, hide(rid()).status)
        assertEquals(1, wd())
        rig.repo.nextResult = WriteResult.Failed(WriteFailure.GONE)
        assertEquals(409, hide(rid()).status)
        assertEquals(2, wd(), "a 409 gone was processed")
        val unknown = PhoneEditorWire.handle(ByteArray(32), 7, "xc:1")
        assertEquals(PhoneEditorWire.E_GONE, rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(unknown)) }).error)
        assertEquals(3, wd(), "an unknown handle answers gone and counts")
        // Not counted: 400, playlist_changed, 429; and their rid is not kept (a resend runs).
        assertEquals(400, rig.write("frobnicate").status)
        val again = rid()
        assertEquals(PhoneEditorWire.E_PLAYLIST_CHANGED, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }, rid = again, pl = 8).error)
        assertEquals(3, wd())
        assertEquals(200, hide(again).status, "the same rid runs once it is valid")
        assertEquals(4, wd())
        assertEquals(PhoneEditorWire.E_BAD_NAME, rig.write("renameGroup", { mapOf("key" to JsonPrimitive("u:aaaaaaaaaaaaaaaa")) }).error)
        assertEquals(PhoneEditorWire.E_BAD_NAME, rig.write("renameChannel", { mapOf("key" to JsonPrimitive(rig.handles(1).single()), "name" to JsonPrimitive(" ")) }).error)
        assertEquals(4, wd())
    }

    @Test
    fun theLaneRunsInOrderAndRefusesWhenFull() {
        val rig = Rig(basic())
        val gate = CountDownLatch(1)
        rig.repo.writeGate = gate
        val names = (1..6).map { "G$it" }
        val answers = Collections.synchronizedMap(HashMap<String, Res>())
        val threads = ArrayList<Thread>()
        for (n in names.take(5)) {
            threads += thread { answers[n] = rig.write("renameGroup", { mapOf("key" to JsonPrimitive("xcat:1"), "name" to JsonPrimitive(n)) }) }
            // One running (held at the gate) and then four queued, in this order.
            if (n == "G1") awaitValue { rig.repo.writesStarted.get().takeIf { it == 1 } } else Thread.sleep(60)
        }
        val full = rig.write("renameGroup", { mapOf("key" to JsonPrimitive("xcat:1"), "name" to JsonPrimitive("G6")) })
        assertEquals(429, full.status)
        assertEquals(PhoneEditorWire.E_QUEUE_FULL, full.error)
        gate.countDown()
        threads.forEach { it.join(5_000) }
        assertTrue(answers.values.all { it.status == 200 })
        assertEquals(names.take(5), rig.repo.writes.map { (it.write as EditorWrite.RenameGroup).name })
    }

    @Test
    fun theTokenBucketAllowsABurstOfTen() {
        val rig = Rig(basic())
        repeat(LanLimits.EDITOR_WRITE_BURST) {
            assertEquals(200, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }).status)
        }
        val r = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) })
        assertEquals(429, r.status)
        assertEquals(PhoneEditorWire.E_TOO_FAST, r.error)
        now.addAndGet(LanLimits.EDITOR_WRITE_REFILL_MS)
        assertEquals(200, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }).status)
    }

    @Test
    fun aSlowWriteAnswers503AndStillLands() {
        val rig = Rig(basic(), writeWaitMs = 150)
        rig.repo.writeDelayMs = 600
        val rid = rid()
        val r = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }, rid = rid)
        assertEquals(503, r.status)
        assertEquals(PhoneEditorWire.E_SLOW, r.error)
        awaitValue { rig.repo.writes.size.takeIf { it == 1 } }
        awaitValue { rig.editor!!.processedWrites.takeIf { it == 1 } }
        assertTrue(rig.repo.groups.first { it.key == "xcat:1" }.hidden)
        // The phone resends the unknown outcome with the same rid: the stored 200, no second run.
        val resent = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }, rid = rid)
        assertEquals(200, resent.status)
        assertEquals(1, rig.repo.writes.size)
    }

    @Test
    fun aSlowReadAnswers503WhileItFinishesInTheBackground() {
        val rig = Rig(basic(), readTimeoutMs = 150)
        rig.repo.readDelayMs = 600
        val before = rig.repo.readsCompleted.get()
        val t0 = System.nanoTime()
        val r = rig.channelsOpen()
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(503, r.status)
        assertEquals(PhoneEditorWire.E_SLOW, r.error)
        assertTrue(tookMs < 550, "answered at the timeout, not when the read ended ($tookMs ms)")
        awaitValue { rig.repo.readsCompleted.get().takeIf { it > before } }
    }

    /** (Fix pass 2026-11-29, review "unverified suspicions" 4) A CancellationException inside a live read or write is not an end. */
    @Test
    fun aCancellationInsideALiveSessionIsNotTheEnd() {
        val rig = Rig(basic())
        rig.groupsOpen() // ready
        rig.repo.readThrows = kotlinx.coroutines.CancellationException("inner")
        val r = rig.get("/api/ed/groups/names")
        assertEquals(503, r.status, r.text)
        assertEquals(PhoneEditorWire.E_SLOW, r.error)
        assertEquals(200, rig.get("/api/ed/groups/names").status)
        rig.repo.writeThrows = kotlinx.coroutines.CancellationException("inner")
        val w = rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) })
        assertEquals(409, w.status, w.text)
        assertEquals(PhoneEditorWire.E_STORAGE, w.error)
        assertEquals(200, rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }).status, "the lane still runs")
    }

    @Test
    fun atMostTwoReadsRunAtOnce() {
        val rig = Rig(basic())
        rig.repo.readDelayMs = 400
        val ts = (1..2).map { thread { rig.get("/api/ed/groups/names") } }
        Thread.sleep(100)
        val third = rig.get("/api/ed/groups/names")
        assertEquals(429, third.status)
        assertEquals(PhoneEditorWire.E_TOO_FAST, third.error)
        ts.forEach { it.join(3_000) }
        rig.repo.readDelayMs = 0
        awaitValue { rig.get("/api/ed/groups/names").status.takeIf { it == 200 } } // the permits come back
    }

    @Test
    fun listOpensAreLimitedPerMinute() {
        val rig = Rig(basic())
        repeat(LanLimits.EDITOR_OPENS_PER_MIN) { assertEquals(200, rig.groupsOpen().status) }
        assertEquals(PhoneEditorWire.E_TOO_FAST, rig.channelsOpen().error)
        now.addAndGet(60_000)
        assertEquals(200, rig.channelsOpen().status)
    }

    // ---------------------------------------------------------------------------------------------- playlists, end

    @Test
    fun playlistsAndSwitching() {
        val env = basic()
        env.playlistList = listOf(PhonePlaylist(7, "Provider A", 10), PhonePlaylist(8, "Provider B", 0))
        val rig = Rig(env)
        val list = rig.get("/api/ed/playlists")
        assertEquals(7, list.json["current"]!!.jsonPrimitive.int)
        assertEquals(listOf("Provider A", "Provider B"), list.json["playlists"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals(setOf("id", "name", "live"), list.json["playlists"]!!.jsonArray[0].jsonObject.keys)
        val h = rig.handles(1).single()
        assertEquals(404, rig.post("/api/ed/playlist", "{\"id\":9,\"rid\":\"${rid()}\"}").status)
        assertEquals(400, rig.post("/api/ed/playlist", "{\"id\":8}").status)
        val sw = rig.post("/api/ed/playlist", "{\"id\":8,\"rid\":\"${rid()}\"}")
        assertEquals(200, sw.status, sw.text)
        assertEquals(8, sw.json["current"]!!.jsonPrimitive.int)
        assertEquals(8L, rig.editor!!.stateJson()["playlistId"]!!.jsonPrimitive.long)
        assertNotNull(rig.session.lastActivityAtMs, "a switch is activity")
        // The old playlist's handles are gone with it.
        val r = rig.write("hideChannels", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs(h)) }, pl = 8)
        assertEquals(PhoneEditorWire.E_GONE, r.error)
    }

    /** Code review 2026-11-29 K8: page loads in flight (or a read past its 503) never make a switch answer 429. */
    @Test
    fun aPlaylistSwitchIsNotBehindTheReadPermits() {
        val env = basic()
        env.playlistList = listOf(PhonePlaylist(7, "Provider A", 10), PhonePlaylist(8, "Provider B", 0))
        val rig = Rig(env, readTimeoutMs = 150)
        rig.get("/api/ed/playlists") // ready
        rig.repo.readDelayMs = 800
        // Both read permits held: one read in flight, one past its 503 still running in the background.
        val inFlight = thread { rig.get("/api/ed/groups/names") }
        assertEquals(503, rig.get("/api/ed/groups/names").status)
        assertEquals(PhoneEditorWire.E_TOO_FAST, rig.get("/api/ed/groups/names").error, "the read permits are taken")
        val sw = rig.post("/api/ed/playlist", "{\"id\":8,\"rid\":\"${rid()}\"}")
        assertEquals(200, sw.status, sw.text)
        assertEquals(8L, rig.editor!!.stateJson()["playlistId"]!!.jsonPrimitive.long)
        inFlight.join(3_000)
    }

    @Test
    fun anUnknownStartPlaylistFallsBackToTheFirstAndNoneAnswersNoPlaylist() {
        val env = basic()
        env.playlistList = listOf(PhonePlaylist(3, "Only", 1))
        val rig = Rig(env) // asks for 7
        assertEquals(3, rig.get("/api/ed/playlists").json["current"]!!.jsonPrimitive.int)
        val none = Rig(basic(FakePhoneEditorEnvironment(playlistList = emptyList())))
        assertEquals(404, none.groupsOpen().status)
        assertEquals(PhoneEditorWire.E_NO_PLAYLIST, none.groupsOpen().error)
    }

    @Test
    fun endingAnswers410WithWhyAndCloseAnswersQueuedWrites410() {
        val rig = Rig(basic())
        val gate = CountDownLatch(1)
        rig.repo.writeGate = gate
        val running = Collections.synchronizedList(ArrayList<Res>())
        val t1 = thread { running += rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:1")) }) }
        awaitValue { rig.repo.writesStarted.get().takeIf { it == 1 } }
        val queued = Collections.synchronizedList(ArrayList<Res>())
        val t2 = thread { queued += rig.write("hideGroups", { mapOf("hidden" to JsonPrimitive(true), "keys" to strs("xcat:2")) }) }
        Thread.sleep(100)
        rig.editor!!.close()
        t2.join(3_000)
        assertEquals(410, queued.single().status, "a queued write answers 410")
        gate.countDown()
        t1.join(3_000)
        assertEquals(200, running.single().status, "the running write finishes")
        assertEquals(1, rig.repo.writes.size)

        val other = Rig(basic())
        other.editor!!.ending(PhoneEditorWire.WHY_STOPPED_ON_TV)
        val r = other.groupsOpen()
        assertEquals(410, r.status)
        assertEquals(PhoneEditorWire.E_ENDED, r.error)
        assertEquals(PhoneEditorWire.WHY_STOPPED_ON_TV, r.json["why"]!!.jsonPrimitive.content)
    }

    @Test
    fun stateJsonCarriesVersionPlaylistAndPin() {
        val rig = Rig(basic())
        rig.groupsOpen() // ready
        val s = rig.editor!!.stateJson()
        assertEquals(setOf("version", "playlistId", "pinSet"), s.keys)
        assertEquals(7L, s["playlistId"]!!.jsonPrimitive.long)
        val state = rig.get("/api/state")
        assertEquals(200, state.status)
        assertEquals(s["playlistId"], state.json["editor"]!!.jsonObject["playlistId"])
        // A page fetch or a poll is not activity (S1).
        assertNull(rig.session.lastActivityAtMs)
    }
}
