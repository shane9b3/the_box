package app.thebox.core.phoneeditor

import app.thebox.core.common.BoxLog
import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupNames
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteOrigin
import app.thebox.core.editor.WriteResult
import app.thebox.core.parental.ParentalAccess
import app.thebox.core.phoneeditor.PhoneEditorJson.bool
import app.thebox.core.phoneeditor.PhoneEditorJson.common
import app.thebox.core.phoneeditor.PhoneEditorJson.has
import app.thebox.core.phoneeditor.PhoneEditorJson.long
import app.thebox.core.phoneeditor.PhoneEditorJson.str
import app.thebox.core.phoneeditor.PhoneEditorJson.strings
import app.thebox.core.phoneeditor.PhoneEditorWire as W
import app.thebox.core.setup.lan.HttpRequest
import app.thebox.core.setup.lan.HttpResponse
import app.thebox.core.setup.lan.LanLimits
import app.thebox.core.setup.lan.PairingSession
import app.thebox.core.setup.lan.PhoneApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The `/api/ed/` endpoints of one CHANNEL_EDITOR session (docs/design/m6-phone-editor.md §5.2–§5.5). [PhoneApi] has
 * already checked Host, `X-TheBox`, Origin, the paired cookie and the purpose before [handle] runs.
 *
 * - **Reads** (S2) run as `scope.async(io)` in the link's scope; the LAN worker waits at most [readTimeoutMs] and then
 *   answers 503 `slow` while the read finishes in the background. At most [LanLimits.EDITOR_READS_MAX] at a time per
 *   session (else 429 `too_fast`); list opens at most [LanLimits.EDITOR_OPENS_PER_MIN] a minute. A playlist switch has
 *   its own single permit (review K8), so page loads never make it answer 429.
 * - **Writes** go through one lane per session (a channel of [LanLimits.EDITOR_WRITE_QUEUE_MAX], one consumer):
 *   `repo.write(w, PhoneEditorAccess.of(env.parental()), WriteOrigin.PHONE)`, the access read when the write runs. The
 *   worker waits [writeWaitMs] for the answer, then 503 `slow` (the write keeps running). Token bucket: burst
 *   [LanLimits.EDITOR_WRITE_BURST], one token per [LanLimits.EDITOR_WRITE_REFILL_MS].
 * - **Idempotency** (B4): the last [LanLimits.EDITOR_RIDS_KEPT] `rid → answer` pairs. A repeated `rid` gets the stored
 *   answer (or waits on the same pending one) and never runs again. `wd` ([writesDone]) counts every unique `rid` of
 *   `POST /api/ed/write` that was processed: a 200 or a 409 (`gone`, `refused`, …; a 503 `slow` once it lands).
 *   A 400, 404, 413, 429, `playlist_changed` or 410 is not counted and not kept (a resend with that rid runs).
 *   `POST /api/ed/playlist` is not counted.
 * - **Handles** (B3): channel rows carry [PhoneEditorHandles] handles; every channel key a request carries is a handle,
 *   an unknown one answers 409 `gone`. Group keys travel as they are; locked-out groups are never listed, and a write
 *   naming one answers `gone` (the repository's PHONE rules).
 * - **Version** (S5) bumps on `repo.changes(pid).debounce(1 s)` and on `env.parentalChanges()`.
 *
 * Every JSON answer carries `version` and `pinSet`. Logs carry the op name, counts and the status only.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class PhoneEditorApi(
    private val env: PhoneEditorEnvironment,
    private val session: PairingSession,
    initialPlaylistId: Long?,
    private val scope: CoroutineScope,
    private val onWrite: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val handles: PhoneEditorHandles = PhoneEditorHandles(),
    private val readTimeoutMs: Long = LanLimits.EDITOR_READ_TIMEOUT_MS,
    private val writeWaitMs: Long = LanLimits.EDITOR_WRITE_WAIT_MS,
    private val versionDebounceMs: Long = LanLimits.EDITOR_VERSION_DEBOUNCE_MS,
) : PhoneEditorHandler {

    private class Reject(val status: Int, val code: String) : Exception(code) {
        override fun fillInStackTrace(): Throwable = this
    }

    private class RidEntry { val answer = CompletableDeferred<HttpResponse>() }

    private class Pending(val op: String, val count: Int, val write: EditorWrite, val entry: RidEntry)

    private val lock = Any()
    @Volatile private var current: Long? = initialPlaylistId
    private val ready = CompletableDeferred<Unit>()
    private val version = AtomicLong(1)
    private val writesDone = AtomicInteger(0)
    @Volatile private var ended = false
    @Volatile private var endedWhy: String? = null

    private val snapshots = PhoneEditorSnapshots()
    private val reads = Semaphore(LanLimits.EDITOR_READS_MAX)
    private val switches = Semaphore(1)
    private val lane = Channel<Pending>(LanLimits.EDITOR_WRITE_QUEUE_MAX)
    private val rids = object : LinkedHashMap<String, RidEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RidEntry>?): Boolean = size > LanLimits.EDITOR_RIDS_KEPT
    }

    // Token bucket (writes) and the open window (list opens), under [lock].
    private var tokens = LanLimits.EDITOR_WRITE_BURST.toDouble()
    private var refilledAt = clock()
    private val opens = ArrayDeque<Long>()

    private var changesJob: Job? = null
    private val parentalJob: Job
    private val laneJob: Job

    /** Processed writes of this session (`wd`). */
    val processedWrites: Int get() = writesDone.get()

    init {
        laneJob = scope.launch(io) { for (p in lane) process(p) }
        parentalJob = scope.launch(io) {
            try {
                env.parentalChanges().collect { version.incrementAndGet() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BoxLog.w(TAG, "parental feed failed: ${e.javaClass.simpleName}")
            }
        }
        scope.launch(io) {
            try {
                val ps = env.playlists()
                val pick = initialPlaylistId?.takeIf { id -> ps.any { it.id == id } } ?: ps.firstOrNull()?.id
                synchronized(lock) {
                    current = pick
                    restartCollector(pick)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BoxLog.w(TAG, "playlists failed: ${e.javaClass.simpleName}")
                synchronized(lock) { restartCollector(current) }
            } finally {
                ready.complete(Unit)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ PhoneEditorHandler

    override fun handle(request: HttpRequest): HttpResponse {
        if (ended) return endedAnswer()
        if (!ready.isCompleted && runBlocking { withTimeoutOrNull(readTimeoutMs) { ready.await() } } == null) return err(503, W.E_SLOW)
        val get = request.method == "GET" || request.method == "HEAD"
        val post = request.method == "POST"
        val q = request.query
        return try {
            when (request.path) {
                "/api/ed/playlists" -> if (get) read(block = playlists()) else err(405, W.E_BAD_REQUEST)
                "/api/ed/playlist" -> if (post) switchPlaylist(request) else err(405, W.E_BAD_REQUEST)
                "/api/ed/groups/open" -> if (get) groupsOpen(q) else err(405, W.E_BAD_REQUEST)
                "/api/ed/groups/rows" -> if (get) groupsRows(q) else err(405, W.E_BAD_REQUEST)
                "/api/ed/groups/names" -> if (get) names(q) else err(405, W.E_BAD_REQUEST)
                "/api/ed/channels/open" -> if (get) channelsOpen(q) else err(405, W.E_BAD_REQUEST)
                "/api/ed/channels/rows" -> if (get) channelsRows(q) else err(405, W.E_BAD_REQUEST)
                "/api/ed/write" -> if (post) write(request) else err(405, W.E_BAD_REQUEST)
                else -> err(404, W.E_BAD_REQUEST)
            }
        } catch (r: Reject) {
            err(r.status, r.code)
        }
    }

    override fun stateJson(): JsonObject = buildJsonObject {
        put("version", version.get())
        put("playlistId", current)
        put("pinSet", pinSet())
    }

    override fun ending(why: String) {
        endedWhy = why
        ended = true
    }

    override fun close() {
        ended = true
        synchronized(lock) {
            changesJob?.cancel()
            changesJob = null
        }
        parentalJob.cancel()
        lane.close()
        // Queued writes answer 410; the one running (if any) finishes in the consumer.
        while (true) {
            val p = lane.tryReceive().getOrNull() ?: break
            finish(p.entry, endedAnswer())
        }
    }

    // ------------------------------------------------------------------------------------------------ reads

    private fun playlists(): suspend () -> HttpResponse = {
        val ps = env.playlists().take(PLAYLISTS_MAX)
        ok {
            put("current", current)
            put("playlists", buildJsonArray { ps.forEach { p -> add(buildJsonObject { put("id", p.id); put("name", p.name); put("live", p.live) }) } })
        }
    }

    private fun groupsOpen(q: Map<String, String>): HttpResponse {
        val showHidden = when (q["hidden"]) { null, "0" -> false; "1" -> true; else -> throw Reject(400, W.E_BAD_REQUEST) }
        val keep = q["keep"]?.let(::groupKey)
        val pid = playlistOrReject()
        throttleOpen()
        return read {
            val (access, pinSet) = accessNow()
            val v = version.get()
            val wd = writesDone.get()
            val facts = env.repo.groupFacts(pid, access).filter { !it.lockedOut }
            val keys = facts.filter { showHidden || !it.hidden }.map { it.groupKey }
            val snap = Snapshot.Groups(snapshots.nextId(), pid, v, wd, access, keys, facts.count { it.hidden })
            snapshots.put(snap)
            val keepIndex = keep?.let { keys.indexOf(it) } ?: -1
            val from = pageStart(keepIndex)
            val rows = groupPage(snap, from, OPEN_PAGE, access, pinSet)
            ok(v, pinSet) {
                put("snap", snap.id)
                put("wd", wd)
                put("count", keys.size)
                put("hiddenCount", snap.hiddenCount)
                put("keepIndex", keepIndex)
                put("from", from)
                put("rows", rows)
            }
        }
    }

    private fun groupsRows(q: Map<String, String>): HttpResponse {
        val id = q["snap"] ?: throw Reject(400, W.E_BAD_REQUEST)
        val from = intParam(q, "from", 0, Int.MAX_VALUE, null)
        val n = intParam(q, "n", 1, LanLimits.EDITOR_GROUP_PAGE_MAX, LanLimits.EDITOR_GROUP_PAGE_MAX)
        playlistOrReject()
        return read {
            val (access, pinSet) = accessNow()
            val snap = snapshots.get(id) as? Snapshot.Groups
            if (snap == null || snap.playlistId != current || snap.access != access) return@read err(409, W.E_SNAPSHOT_GONE)
            val rows = groupPage(snap, from, n, access, pinSet)
            ok(pinSet = pinSet) {
                put("snap", snap.id)
                put("from", from)
                put("rows", rows)
                put("stale", snap.version != version.get())
            }
        }
    }

    private fun names(q: Map<String, String>): HttpResponse {
        val from = intParam(q, "from", 0, Int.MAX_VALUE, 0)
        val n = intParam(q, "n", 1, LanLimits.EDITOR_NAMES_PAGE_MAX, LanLimits.EDITOR_NAMES_PAGE_MAX)
        val pid = playlistOrReject()
        return read {
            val (access, pinSet) = accessNow()
            val facts = env.repo.groupFacts(pid, access).asSequence().filter { !it.lockedOut }.take(LanLimits.EDITOR_GROUPS_MAX).toList()
            ok(pinSet = pinSet) {
                put("count", facts.size)
                put(
                    "rows",
                    buildJsonArray {
                        if (from < facts.size) {
                            for (f in facts.subList(from, minOf(facts.size, from + n))) add(PhoneEditorJson.name(f.groupKey, f.name, f.custom, f.hidden))
                        }
                    },
                )
            }
        }
    }

    private fun channelsOpen(q: Map<String, String>): HttpResponse {
        val list: EditorList = when (q["list"] ?: "all") {
            "all" -> EditorList.All
            "group" -> EditorList.Group(groupKey(q["g"] ?: throw Reject(400, W.E_BAD_REQUEST)))
            "find" -> {
                val text = q["q"]?.trim().orEmpty()
                if (text.isEmpty() || text.length > LanLimits.EDITOR_QUERY_MAX) throw Reject(400, W.E_BAD_REQUEST)
                EditorList.Find(text)
            }
            else -> throw Reject(400, W.E_BAD_REQUEST)
        }
        val filter = filterParam(q["f"])
        val keep = q["keep"]?.also { if (!W.isHandle(it)) throw Reject(400, W.E_BAD_REQUEST) }
        val pid = playlistOrReject()
        throttleOpen()
        return read {
            val (access, pinSet) = accessNow()
            val v = version.get()
            val wd = writesDone.get()
            var listGroupName: String? = null
            if (list is EditorList.Group) {
                // B3: a locked-out group behaves exactly as an absent one.
                val fact = env.repo.groupFacts(pid, access).firstOrNull { it.groupKey == list.groupKey }
                if (fact == null || fact.lockedOut) return@read err(409, W.E_GONE, pinSet = pinSet)
                listGroupName = fact.name
            }
            val cl = env.repo.channels(pid, list, filter, access)
            val lockedOut = shownLockedOut(list, cl.lockedOut)
            val snap = Snapshot.Channels(snapshots.nextId(), pid, v, wd, access, list, filter, cl.ids, cl.hidden, lockedOut, cl.listLocked, listGroupName)
            snapshots.put(snap)
            val keepKey = keep?.let { handles.resolve(pid, it) }
            val keepIndex = keepKey?.let { env.repo.indexOf(cl.ids, pid, it) }?.takeIf { it in cl.ids.indices } ?: -1
            val from = pageStart(keepIndex)
            val rows = channelPage(snap, from, OPEN_PAGE)
            ok(v, pinSet) {
                put("snap", snap.id)
                put("wd", wd)
                put("count", cl.ids.size)
                put("hidden", cl.hidden)
                put("lockedOut", lockedOut)
                put("listLocked", cl.listLocked)
                put("keepIndex", keepIndex)
                put("from", from)
                put("rows", rows)
            }
        }
    }

    private fun channelsRows(q: Map<String, String>): HttpResponse {
        val id = q["snap"] ?: throw Reject(400, W.E_BAD_REQUEST)
        val from = intParam(q, "from", 0, Int.MAX_VALUE, null)
        val n = intParam(q, "n", 1, LanLimits.EDITOR_PAGE_MAX, LanLimits.EDITOR_PAGE_MAX)
        playlistOrReject()
        return read {
            val (access, pinSet) = accessNow()
            val snap = snapshots.get(id) as? Snapshot.Channels
            // A changed access (a PIN set mid-session) invalidates every snapshot: the phone reopens under the new one.
            if (snap == null || snap.playlistId != current || snap.access != access) return@read err(409, W.E_SNAPSHOT_GONE, pinSet = pinSet)
            val rows = channelPage(snap, from, n)
            ok(pinSet = pinSet) {
                put("snap", snap.id)
                put("from", from)
                put("rows", rows)
                put("stale", snap.version != version.get())
            }
        }
    }

    /**
     * (Code review 2026-11-29 K3) The `lockedOut` count the phone is told: only in a group view, the one place the
     * design's "{n} locked channels are not shown" note row explains missing rows of a group the phone can see.
     * - Find: always 0. The count follows the query, so one open per character would spell out a locked channel's name.
     * - All: always 0. All aggregates the channels of locked-out groups, which the groups list leaves out without a
     *   word; a count there would tell a locked session how big the groups it may not see are.
     */
    private fun shownLockedOut(list: EditorList, lockedOut: Int): Int = if (list is EditorList.Group) lockedOut else 0

    private suspend fun groupPage(snap: Snapshot.Groups, from: Int, n: Int, access: ParentalAccess, pinSet: Boolean): JsonArray {
        if (from >= snap.keys.size) return JsonArray(emptyList())
        val keys = snap.keys.subList(from, minOf(snap.keys.size, from + n))
        val byKey = env.repo.groupRows(snap.playlistId, keys, access).associateBy { it.groupKey }
        return buildJsonArray { for (k in keys) add(byKey[k]?.let { PhoneEditorJson.group(it, pinSet) } ?: JsonNull) }
    }

    private suspend fun channelPage(snap: Snapshot.Channels, from: Int, n: Int): JsonArray {
        if (from >= snap.ids.size) return JsonArray(emptyList())
        val to = minOf(snap.ids.size, from + n)
        // K2: under the snapshot's access, so a locked-out provider group's name never travels as `mv`.
        val rows = env.repo.channelRows(snap.ids, from, to, snap.access)
        return buildJsonArray {
            for (i in 0 until to - from) {
                val r = rows.getOrNull(i)
                add(r?.let { PhoneEditorJson.channel(it, handles.encode(snap.playlistId, it.stableKey), it.groupName ?: snap.groupName) } ?: JsonNull)
            }
        }
    }

    /**
     * Runs [block] off the LAN worker (S2): the worker waits [readTimeoutMs] and answers 503 `slow`, the read finishes in
     * the background and its answer is dropped. The read permit is held until the read really ends.
     */
    private fun read(permits: Semaphore = reads, block: suspend () -> HttpResponse): HttpResponse {
        if (!permits.tryAcquire()) return err(429, W.E_TOO_FAST)
        val d = try {
            scope.async(io) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (r: Reject) {
                    err(r.status, r.code)
                } catch (e: Exception) {
                    BoxLog.w(TAG, "read failed: ${e.javaClass.simpleName}")
                    err(503, W.E_SLOW)
                }
            }
        } catch (e: Throwable) {
            permits.release()
            throw e
        }
        d.invokeOnCompletion { permits.release() }
        return try {
            runBlocking { withTimeoutOrNull(readTimeoutMs) { d.await() } } ?: err(503, W.E_SLOW)
        } catch (e: CancellationException) {
            // The link's scope is gone: the session ended. (Fix pass 2026-11-29, review "unverified suspicions" 4) A
            // CancellationException thrown inside a live session's read is not an end: 410 would make the phone stop.
            if (ended || !scope.isActive) endedAnswer() else err(503, W.E_SLOW)
        }
    }

    private fun switchPlaylist(request: HttpRequest): HttpResponse {
        val o = PhoneEditorJson.parse(body(request)) ?: throw Reject(400, W.E_BAD_REQUEST)
        val id = o.long("id") ?: throw Reject(400, W.E_BAD_REQUEST)
        if (o.str("rid")?.let(W::isRid) != true) throw Reject(400, W.E_BAD_REQUEST)
        // K8: not behind the 2 read permits (page loads in flight or a read past its 503 still hold them): a switch is
        // one cheap `playlists()` call, on its own single permit so switches still run one at a time.
        return read(switches) {
            if (env.playlists().none { it.id == id }) return@read err(404, W.E_NO_PLAYLIST)
            synchronized(lock) {
                if (current != id) {
                    current = id
                    snapshots.clear()
                    handles.clear()
                    restartCollector(id)
                }
                version.incrementAndGet()
            }
            session.noteActivity() // S1: a playlist switch counts as activity
            BoxLog.i(TAG) { "playlist switched" }
            ok { put("current", id) }
        }
    }

    // ------------------------------------------------------------------------------------------------ writes

    private fun write(request: HttpRequest): HttpResponse {
        val o = PhoneEditorJson.parse(body(request)) ?: throw Reject(400, W.E_BAD_REQUEST)
        val rid = o.str("rid")?.takeIf(W::isRid) ?: throw Reject(400, W.E_BAD_REQUEST)
        val (entry, fresh) = synchronized(lock) {
            rids[rid]?.let { it to false } ?: RidEntry().also { rids[rid] = it }.let { it to true }
        }
        if (!fresh) return await(entry) // B4: never runs twice
        val op = o.str("op") ?: ""
        val pending = try {
            val pid = current ?: throw Reject(404, W.E_NO_PLAYLIST)
            val pl = o.long("pl") ?: throw Reject(400, W.E_BAD_REQUEST)
            if (pl != pid) throw Reject(409, W.E_PLAYLIST_CHANGED)
            val (w, count) = toWrite(op, o, pid)
            if (!takeToken()) throw Reject(429, W.E_TOO_FAST)
            Pending(op, count, w, entry)
        } catch (r: Reject) {
            BoxLog.i(TAG) { "write ${safeOp(op)} refused ${r.status} ${r.code}" }
            val answer = err(r.status, r.code)
            // `wd` (lead note, matches the page): a 409 such as `gone` is a processed write; a 400, 404, 429 or
            // `playlist_changed` is not, and is not kept under its rid either (a resend runs).
            if (r.status == 409 && r.code != W.E_PLAYLIST_CHANGED) finish(entry, answer) else drop(rid, entry, answer)
            return answer
        }
        if (ended || lane.trySend(pending).isFailure) {
            val answer = if (ended) endedAnswer() else err(429, W.E_QUEUE_FULL)
            drop(rid, entry, answer)
            return answer
        }
        return await(entry)
    }

    /** A write answered without being processed: not counted in `wd`, and its rid is forgotten. */
    private fun drop(rid: String, entry: RidEntry, answer: HttpResponse) {
        synchronized(lock) { if (rids[rid] === entry) rids.remove(rid) }
        entry.answer.complete(answer)
    }

    private fun await(entry: RidEntry): HttpResponse {
        if (entry.answer.isCompleted) return entry.answer.getCompleted()
        return try {
            runBlocking { withTimeoutOrNull(writeWaitMs) { entry.answer.await() } } ?: err(503, W.E_SLOW)
        } catch (e: CancellationException) {
            endedAnswer()
        }
    }

    /** The lane's consumer: one write at a time, the access read when it runs. */
    private suspend fun process(p: Pending) {
        if (ended) {
            finish(p.entry, endedAnswer())
            return
        }
        val access = PhoneEditorAccess.of(env.parental())
        var w = p.write
        var result = repoWrite(w, access)
        if (w is EditorWrite.CreateGroup && result == WriteResult.Failed(WriteFailure.STORAGE)) {
            // A unique-key clash of the random key (or a passing error): once more with a new key (§3.4).
            w = w.copy(groupKey = env.newGroupKey())
            result = repoWrite(w, access)
        }
        val answer = when (result) {
            is WriteResult.Done -> {
                session.noteActivity() // S1: only a landed write is activity
                runCatching(onWrite).onFailure { BoxLog.w(TAG, "onWrite failed: ${it.javaClass.simpleName}") }
                ok {
                    put("ok", true)
                    put("changed", result.changed)
                    put("skippedByRule", result.skippedByRule)
                    result.ruleHidden?.let { put("ruleHidden", it) }
                    if (w is EditorWrite.CreateGroup) put("key", w.groupKey)
                }
            }
            is WriteResult.Failed -> err(409, failureCode(w, result.reason))
        }
        BoxLog.i(TAG) { "write ${p.op} n=${p.count} -> ${answer.status}${(result as? WriteResult.Failed)?.let { " " + it.reason } ?: ""}" }
        finish(p.entry, answer)
    }

    private suspend fun repoWrite(w: EditorWrite, access: ParentalAccess): WriteResult = try {
        env.repo.write(w, access, WriteOrigin.PHONE)
    } catch (e: CancellationException) {
        // Only the lane's own cancellation ends it; one thrown inside a write must not kill the session's only consumer.
        if (!currentCoroutineContext().isActive) throw e
        BoxLog.w(TAG, "write failed: ${e.javaClass.simpleName}")
        WriteResult.Failed(WriteFailure.STORAGE)
    } catch (e: Exception) {
        BoxLog.w(TAG, "write failed: ${e.javaClass.simpleName}")
        WriteResult.Failed(WriteFailure.STORAGE)
    }

    private fun failureCode(w: EditorWrite, f: WriteFailure): String = when (f) {
        WriteFailure.GONE -> W.E_GONE
        WriteFailure.REFUSED -> if (w is EditorWrite.DeleteGroups) W.E_REFUSED_LOCKED_MEMBERS else W.E_REFUSED
        WriteFailure.STORAGE -> W.E_STORAGE
        WriteFailure.BUSY -> W.E_BUSY
    }

    private fun finish(entry: RidEntry, answer: HttpResponse) {
        if (entry.answer.complete(answer)) writesDone.incrementAndGet()
    }

    /** The op's [EditorWrite] and its target count (for the log); [Reject] on a bad body or an unknown handle. */
    private fun toWrite(op: String, o: JsonObject, pid: Long): Pair<EditorWrite, Int> = when (op) {
        "hideChannels" -> {
            val hidden = o.bool("hidden") ?: throw Reject(400, W.E_BAD_REQUEST)
            val t = target(o, pid)
            EditorWrite.HideChannels(pid, t, hidden) to t.size()
        }
        "moveChannels" -> {
            val to = groupKey(o.str("to") ?: throw Reject(400, W.E_BAD_REQUEST))
            val t = target(o, pid)
            EditorWrite.MoveChannels(pid, t, to) to t.size()
        }
        "placeChannels" -> {
            val g = groupKey(o.str("g") ?: throw Reject(400, W.E_BAD_REQUEST))
            val block = handleList(o, "keys", LanLimits.EDITOR_BLOCK_MAX, pid)
            EditorWrite.PlaceChannels(pid, g, block, optHandle(o, "after", pid), optHandle(o, "before", pid)) to block.size
        }
        "renameChannel" -> {
            val key = resolve(pid, o.str("key") ?: throw Reject(400, W.E_BAD_REQUEST))
            EditorWrite.RenameChannel(pid, key, renameTo(o)) to 1
        }
        "hideGroups" -> {
            val hidden = o.bool("hidden") ?: throw Reject(400, W.E_BAD_REQUEST)
            val keys = groupList(o, "keys", LanLimits.EDITOR_KEYS_MAX)
            EditorWrite.HideGroups(pid, GroupTarget.Keys(keys.toSet()), hidden) to keys.size
        }
        "placeGroups" -> {
            val keys = groupList(o, "keys", LanLimits.EDITOR_BLOCK_MAX)
            EditorWrite.PlaceGroups(pid, keys, o.str("after")?.let(::groupKey), o.str("before")?.let(::groupKey)) to keys.size
        }
        "renameGroup" -> {
            val key = groupKey(o.str("key") ?: throw Reject(400, W.E_BAD_REQUEST))
            // A custom group has no provider name to go back to: it always needs a name.
            val name = renameTo(o) ?: if (app.thebox.core.identity.GroupKeys.isCustom(key)) throw Reject(400, W.E_BAD_NAME) else null
            EditorWrite.RenameGroup(pid, key, name) to 1
        }
        "createGroup" -> {
            val raw = o.str("name") ?: throw Reject(400, W.E_BAD_NAME)
            val name = checkedName(raw) ?: throw Reject(400, W.E_BAD_NAME)
            EditorWrite.CreateGroup(pid, env.newGroupKey(), name, o.str("before")?.let(::groupKey)) to 1
        }
        "deleteGroups" -> {
            val keys = groupList(o, "keys", LanLimits.EDITOR_DELETE_MAX)
            EditorWrite.DeleteGroups(pid, keys.toSet()) to keys.size
        }
        else -> throw Reject(400, W.E_BAD_REQUEST)
    }

    /** `T`: `{"keys":[handle…]}`, or `{"allInGroup":{"g","f","except":[handle…]}}` (group views only). */
    private fun target(o: JsonObject, pid: Long): ChannelTarget {
        val hasKeys = o.has("keys")
        val all = o["allInGroup"]
        val hasAll = all != null && all !is JsonNull
        if (hasKeys == hasAll) throw Reject(400, W.E_BAD_REQUEST)
        if (hasKeys) return ChannelTarget.Keys(handleList(o, "keys", LanLimits.EDITOR_KEYS_MAX, pid).toSet())
        val a = all as? JsonObject ?: throw Reject(400, W.E_BAD_REQUEST)
        val g = groupKey(a.str("g") ?: throw Reject(400, W.E_BAD_REQUEST))
        val except = if (a.has("except")) handleList(a, "except", LanLimits.EDITOR_KEYS_MAX, pid, allowEmpty = true) else emptyList()
        return ChannelTarget.AllOf(EditorList.Group(g), filterParam(a.str("f")), except.toSet())
    }

    private fun ChannelTarget.size(): Int = when (this) {
        is ChannelTarget.Keys -> keys.size
        is ChannelTarget.AllOf -> -1
    }

    private fun handleList(o: JsonObject, key: String, max: Int, pid: Long, allowEmpty: Boolean = false): List<String> {
        val hs = o.strings(key, max) ?: throw Reject(400, W.E_BAD_REQUEST)
        if (hs.isEmpty() && !allowEmpty) throw Reject(400, W.E_BAD_REQUEST)
        return hs.map { resolve(pid, it) }
    }

    private fun optHandle(o: JsonObject, key: String, pid: Long): String? {
        if (!o.has(key)) return null
        return resolve(pid, o.str(key) ?: throw Reject(400, W.E_BAD_REQUEST))
    }

    /** A handle to its stable key: malformed → 400, never emitted or evicted → 409 `gone` (B3). */
    private fun resolve(pid: Long, handle: String): String {
        if (!W.isHandle(handle)) throw Reject(400, W.E_BAD_REQUEST)
        return handles.resolve(pid, handle) ?: throw Reject(409, W.E_GONE)
    }

    private fun groupList(o: JsonObject, key: String, max: Int): List<String> {
        val ks = o.strings(key, max) ?: throw Reject(400, W.E_BAD_REQUEST)
        if (ks.isEmpty()) throw Reject(400, W.E_BAD_REQUEST)
        return ks.map(::groupKey)
    }

    /**
     * Rename target: absent or JSON null = back to the provider name; a string must clean to 1…[LanLimits.EDITOR_NAME_MAX]
     * code points, else `bad_name` (as the page's mock server answers).
     */
    private fun renameTo(o: JsonObject): String? {
        if (!o.has("name")) return null
        val raw = o.str("name") ?: throw Reject(400, W.E_BAD_REQUEST)
        return checkedName(raw) ?: throw Reject(400, W.E_BAD_NAME)
    }

    private fun checkedName(raw: String): String? {
        if (raw.codePointCount(0, raw.length) > LanLimits.EDITOR_NAME_MAX) return null
        return GroupNames.clean(raw)
    }

    private fun takeToken(): Boolean = synchronized(lock) {
        val now = clock()
        val refill = (now - refilledAt).coerceAtLeast(0).toDouble() / LanLimits.EDITOR_WRITE_REFILL_MS
        tokens = minOf(LanLimits.EDITOR_WRITE_BURST.toDouble(), tokens + refill)
        refilledAt = now
        if (tokens < 1.0) return false
        tokens -= 1.0
        true
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private fun throttleOpen() = synchronized(lock) {
        val now = clock()
        while (opens.isNotEmpty() && now - opens.first() >= 60_000L) opens.removeFirst()
        if (opens.size >= LanLimits.EDITOR_OPENS_PER_MIN) throw Reject(429, W.E_TOO_FAST)
        opens.addLast(now)
    }

    private fun restartCollector(pid: Long?) {
        changesJob?.cancel()
        changesJob = if (pid == null || ended) null else scope.launch(io) {
            try {
                env.repo.changes(pid).debounce(versionDebounceMs).collect { version.incrementAndGet() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BoxLog.w(TAG, "change feed failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun playlistOrReject(): Long = current ?: throw Reject(404, W.E_NO_PLAYLIST)

    private fun accessNow(): Pair<ParentalAccess, Boolean> {
        val st = env.parental()
        return PhoneEditorAccess.of(st) to st.pinSet
    }

    private fun pinSet(): Boolean = env.parental().pinSet

    private fun groupKey(s: String): String {
        if (s.isEmpty() || s.length > GROUP_KEY_MAX) throw Reject(400, W.E_BAD_REQUEST)
        return s
    }

    private fun filterParam(f: String?): EditorFilter = when (f) {
        null, "all" -> EditorFilter.ALL
        "shown" -> EditorFilter.SHOWN
        "hidden" -> EditorFilter.HIDDEN
        else -> throw Reject(400, W.E_BAD_REQUEST)
    }

    private fun intParam(q: Map<String, String>, name: String, min: Int, max: Int, default: Int?): Int {
        val raw = q[name] ?: return default ?: throw Reject(400, W.E_BAD_REQUEST)
        val v = raw.toIntOrNull() ?: throw Reject(400, W.E_BAD_REQUEST)
        if (v < min || v > max) throw Reject(400, W.E_BAD_REQUEST)
        return v
    }

    /** The page-aligned start of [index] (-1 = not found: the first page). */
    private fun pageStart(index: Int): Int = if (index < 0) 0 else index / OPEN_PAGE * OPEN_PAGE

    private fun body(request: HttpRequest): ByteArray {
        val b = request.body ?: throw Reject(400, W.E_BAD_REQUEST)
        if (b.length > LanLimits.EDITOR_BODY_MAX) throw Reject(413, W.E_BAD_REQUEST)
        val out = ByteArrayOutputStream(b.length.toInt())
        b.copyTo(out, LanLimits.EDITOR_BODY_MAX.toLong())
        return out.toByteArray()
    }

    private fun safeOp(op: String): String = op.takeIf { it.length <= 20 && it.all(Char::isLetter) } ?: "?"

    private fun endedAnswer(): HttpResponse = respond(410, PhoneEditorJson.error(W.E_ENDED, version.get(), pinSet(), endedWhy))

    private fun err(status: Int, code: String, pinSet: Boolean = pinSet()): HttpResponse =
        respond(status, PhoneEditorJson.error(code, version.get(), pinSet))

    private inline fun ok(v: Long = version.get(), pinSet: Boolean = pinSet(), fill: JsonObjectBuilder.() -> Unit): HttpResponse =
        respond(200, buildJsonObject { fill(); common(v, pinSet) })

    private fun respond(status: Int, body: JsonObject): HttpResponse =
        HttpResponse(status, PhoneApi.securityHeaders() + ("Content-Type" to "application/json; charset=utf-8"), PhoneEditorJson.bytes(body))

    companion object {
        private const val TAG = "PhoneEditor"
        /** Rows a list open returns (the phone's page, `floor(i / 60)`). */
        const val OPEN_PAGE = 60
        const val PLAYLISTS_MAX = 50
        const val GROUP_KEY_MAX = 512

        /** The factory `:data` hands to `LanPhoneLink` (WP-B's `PhoneLinkImpl`). */
        fun factory(
            env: PhoneEditorEnvironment,
            io: CoroutineDispatcher = Dispatchers.IO,
            clock: () -> Long = System::currentTimeMillis,
        ): PhoneEditorFactory = PhoneEditorFactory { session, playlistId, scope, onWrite ->
            PhoneEditorApi(env, session, playlistId, scope, onWrite, io, clock)
        }
    }
}
