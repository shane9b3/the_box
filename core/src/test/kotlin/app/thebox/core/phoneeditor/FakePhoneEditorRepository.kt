package app.thebox.core.phoneeditor

import app.thebox.core.editor.ChannelEditorRepository
import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorChannelRow
import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorGroupRow
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorMoves
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupFact
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.SelectionSummary
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteOrigin
import app.thebox.core.editor.WriteResult
import app.thebox.core.identity.GroupKeys
import app.thebox.core.parental.ParentalAccess
import app.thebox.core.parental.ParentalPolicy
import app.thebox.core.parental.ParentalState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A core-side, in-memory [ChannelEditorRepository] for the phone editor's tests (docs/design/m6-phone-editor.md §10.1).
 * It follows the PHONE rules of §3.4 closely enough for the API's contract: locked-out rows are never listed, a
 * locked-out target, destination or anchor answers GONE, the refused op kinds answer REFUSED. Reads and writes can be
 * slowed with a blocking sleep (a SQLite step cannot be cancelled either) or held on a latch. Thread-safe enough for the
 * tests (one lock).
 */
class FakePhoneEditorRepository : ChannelEditorRepository {
    class Ch(val id: Long, val key: String, var name: String, val providerGroup: String, var group: String, var hidden: Boolean = false, var locked: Boolean = false, var gone: Boolean = false)
    class Gr(val key: String, var name: String, val custom: Boolean = false, var hidden: Boolean = false, var locked: Boolean = false, val adult: Boolean = false)

    private val lock = Any()
    val groups = ArrayList<Gr>()
    val channels = ArrayList<Ch>()
    private var nextId = 1L

    data class Call(val write: EditorWrite, val access: ParentalAccess, val origin: WriteOrigin)
    val writes = CopyOnWriteArrayList<Call>()
    val changesFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    @Volatile var readDelayMs = 0L
    @Volatile var writeDelayMs = 0L
    /** When set, every write waits on it (up to 10 s) before it runs. */
    @Volatile var writeGate: CountDownLatch? = null
    /** Forces the next write's result (consumed once). */
    @Volatile var nextResult: WriteResult? = null
    /** A group-name hide rule: a created or renamed custom group whose name contains it is rule-hidden. */
    @Volatile var hideRule: String? = null
    val readsCompleted = AtomicInteger(0)
    val writesStarted = AtomicInteger(0)

    fun group(key: String, name: String = key.substringAfter(':'), custom: Boolean = false, locked: Boolean = false, adult: Boolean = false, hidden: Boolean = false) =
        synchronized(lock) { groups += Gr(key, name, custom, hidden, locked, adult) }

    fun channel(key: String, name: String, group: String, hidden: Boolean = false, locked: Boolean = false): Ch = synchronized(lock) {
        Ch(nextId++, key, name, group, group, hidden, locked).also { channels += it }
    }

    fun ch(key: String): Ch = synchronized(lock) { channels.first { it.key == key } }

    private fun locking(a: ParentalAccess) = a == ParentalAccess.LOCKED_AUTO || a == ParentalAccess.LOCKED_MANUAL_ONLY
    private fun groupOut(g: Gr?, a: ParentalAccess) = g != null && locking(a) && (g.locked || (a == ParentalAccess.LOCKED_AUTO && g.adult))
    private fun gr(key: String) = groups.firstOrNull { it.key == key }
    private fun chOut(c: Ch, a: ParentalAccess) = locking(a) && (c.locked || groupOut(gr(c.group), a))
    private fun effGroup(c: Ch) = if (gr(c.group) != null) c.group else c.providerGroup

    /** Thrown by the next read (consumed once). */
    @Volatile var readThrows: Throwable? = null
    /** Thrown by the next write (consumed once). */
    @Volatile var writeThrows: Throwable? = null

    private fun slowRead() {
        if (readDelayMs > 0) Thread.sleep(readDelayMs)
        readThrows?.let { readThrows = null; throw it }
    }

    override suspend fun playlistExists(playlistId: Long) = true

    override suspend fun groups(playlistId: Long, showHidden: Boolean, access: ParentalAccess) = synchronized(lock) {
        val gs = groups.filter { !groupOut(it, access) }
        ChannelEditorRepository.GroupList(gs.filter { showHidden || !it.hidden }.map { it.key }, gs.count { it.hidden })
    }

    override suspend fun groupRows(playlistId: Long, keys: List<String>, access: ParentalAccess): List<EditorGroupRow> {
        slowRead()
        return synchronized(lock) {
            keys.mapNotNull { k ->
                val g = gr(k) ?: return@mapNotNull null
                val members = channels.filter { !it.gone && effGroup(it) == k }
                EditorGroupRow(
                    g.key, g.name, if (g.custom) g.name else g.key.substringAfter(':'), members.size, members.count { it.hidden },
                    g.hidden, false, g.locked, g.adult, false, false, false, g.custom,
                )
            }
        }.also { readsCompleted.incrementAndGet() }
    }

    override suspend fun channels(playlistId: Long, list: EditorList, filter: EditorFilter, access: ParentalAccess): ChannelEditorRepository.ChannelList {
        slowRead()
        return synchronized(lock) {
            val inList = channels.filter { c ->
                !c.gone && when (list) {
                    EditorList.All -> true
                    is EditorList.Group -> effGroup(c) == list.groupKey
                    is EditorList.Find -> c.name.contains(list.query, ignoreCase = true)
                }
            }
            val visible = inList.filter { !chOut(it, access) }
            val shown = visible.filter { when (filter) { EditorFilter.ALL -> true; EditorFilter.SHOWN -> !it.hidden; EditorFilter.HIDDEN -> it.hidden } }
            val listLocked = list is EditorList.Group && groupOut(gr(list.groupKey), access)
            ChannelEditorRepository.ChannelList(shown.map { it.id }.toLongArray(), visible.count { it.hidden }, inList.size - visible.size, listLocked)
        }.also { readsCompleted.incrementAndGet() }
    }

    override suspend fun channelRows(ids: LongArray, from: Int, to: Int): List<EditorChannelRow?> {
        slowRead()
        return synchronized(lock) {
            (from until minOf(to, ids.size)).map { i ->
                val c = channels.firstOrNull { it.id == ids[i] }?.takeIf { !it.gone } ?: return@map null
                val g = effGroup(c)
                EditorChannelRow(
                    c.key, c.name, c.name, i + 1, null, "http://logo.example/${c.id}.png", c.hidden, false, null, c.locked, null, false,
                    if (g != c.providerGroup) gr(c.providerGroup)?.name else null, false, groupName = gr(g)?.name,
                )
            }
        }.also { readsCompleted.incrementAndGet() }
    }

    /** K2: a moved channel whose provider group is locked out under [access] keeps `movedFrom` = "". */
    override suspend fun channelRows(ids: LongArray, from: Int, to: Int, access: ParentalAccess): List<EditorChannelRow?> {
        val rows = channelRows(ids, from, to)
        return synchronized(lock) {
            rows.map { r ->
                val c = r?.let { row -> channels.firstOrNull { it.key == row.stableKey } }
                if (r?.movedFrom != null && c != null && groupOut(gr(c.providerGroup), access)) r.copy(movedFrom = "") else r
            }
        }
    }

    override suspend fun indexOf(ids: LongArray, playlistId: Long, stableKey: String): Int? = synchronized(lock) {
        val id = channels.firstOrNull { it.key == stableKey }?.id ?: return null
        ids.indexOf(id).takeIf { it >= 0 }
    }

    override suspend fun summarize(playlistId: Long, target: ChannelTarget, access: ParentalAccess) = SelectionSummary(0, 0, 0, 0, 0, 0, 0)
    override suspend fun locate(playlistId: Long, list: EditorList, filter: EditorFilter, access: ParentalAccess, number: Int): Int? = null

    override suspend fun groupFacts(playlistId: Long, access: ParentalAccess): List<GroupFact> {
        slowRead()
        return synchronized(lock) { groups.map { GroupFact(it.key, it.name, it.custom, it.hidden, groupOut(it, access)) } }
    }

    override fun changes(playlistId: Long): Flow<Unit> = changesFlow

    override suspend fun write(write: EditorWrite, access: ParentalAccess, origin: WriteOrigin): WriteResult {
        writesStarted.incrementAndGet()
        writeGate?.await(10, TimeUnit.SECONDS)
        if (writeDelayMs > 0) Thread.sleep(writeDelayMs)
        writeThrows?.let { writeThrows = null; throw it }
        writes += Call(write, access, origin)
        nextResult?.let { nextResult = null; return it }
        return synchronized(lock) { apply(write, access, origin) }
    }

    private fun targets(t: ChannelTarget, access: ParentalAccess): List<Ch> = when (t) {
        is ChannelTarget.Keys -> channels.filter { it.key in t.keys && !it.gone && !chOut(it, access) }
        is ChannelTarget.AllOf -> {
            val g = (t.list as EditorList.Group).groupKey
            channels.filter { !it.gone && effGroup(it) == g && !chOut(it, access) && it.key !in t.except }
                .filter { when (t.filter) { EditorFilter.ALL -> true; EditorFilter.SHOWN -> !it.hidden; EditorFilter.HIDDEN -> it.hidden } }
        }
    }

    private fun apply(w: EditorWrite, access: ParentalAccess, origin: WriteOrigin): WriteResult {
        val phone = origin == WriteOrigin.PHONE
        fun gone() = WriteResult.Failed(WriteFailure.GONE)
        return when (w) {
            is EditorWrite.HideChannels -> targets(w.target, access).ifEmpty { return gone() }.onEach { it.hidden = w.hidden }.let { WriteResult.Done(it.size) }
            is EditorWrite.MoveChannels -> {
                val g = gr(w.toGroupKey)
                if (g == null || groupOut(g, access)) return gone()
                targets(w.target, access).ifEmpty { return gone() }.onEach { it.group = w.toGroupKey }.let { WriteResult.Done(it.size) }
            }
            is EditorWrite.PlaceChannels -> {
                if (gr(w.groupKey) == null || groupOut(gr(w.groupKey), access)) return gone()
                val members = channels.filter { !it.gone && effGroup(it) == w.groupKey && !chOut(it, access) }
                val visible = members.map { it.key }
                val block = w.block.filter { it in visible }.ifEmpty { return gone() }
                val rest = visible - block.toSet()
                val i = EditorMoves.anchorIndex(rest, w.afterKey, w.beforeKey) ?: return gone()
                val order = EditorMoves.splice(visible, block, i)
                // Rewrite the members' slots in the global list in the new order.
                val slots = channels.indices.filter { channels[it] in members }
                val byKey = members.associateBy { it.key }
                slots.forEachIndexed { n, slot -> channels[slot] = byKey.getValue(order[n]) }
                WriteResult.Done(block.size)
            }
            is EditorWrite.RenameChannel -> {
                val c = channels.firstOrNull { it.key == w.stableKey && !it.gone && !chOut(it, access) } ?: return gone()
                c.name = w.name ?: c.key
                WriteResult.Done(1)
            }
            is EditorWrite.HideGroups -> {
                val keys = (w.target as GroupTarget.Keys).keys
                groups.filter { it.key in keys && !groupOut(it, access) }.ifEmpty { return gone() }.onEach { it.hidden = w.hidden }.let { WriteResult.Done(it.size) }
            }
            is EditorWrite.PlaceGroups -> {
                val full = groups.map { it.key }
                val block = w.block.filter { k -> gr(k)?.let { !groupOut(it, access) } == true }.ifEmpty { return gone() }
                val out = groups.filter { groupOut(it, access) }.map { it.key }.toSet()
                val rest = full - block.toSet()
                fun anchor(k: String?) = k?.let { if (it in out) "\u0000locked" else it } // a locked-out anchor is absent
                val i = EditorMoves.anchorIndex(rest, anchor(w.afterKey), anchor(w.beforeKey)) ?: return gone()
                val order = EditorMoves.splice(full, block, i)
                val byKey = groups.associateBy { it.key }
                groups.clear(); order.forEach { groups += byKey.getValue(it) }
                WriteResult.Done(block.size)
            }
            is EditorWrite.RenameGroup -> {
                val g = gr(w.groupKey)?.takeIf { !groupOut(it, access) } ?: return gone()
                if (g.custom && w.name == null) return WriteResult.Done(0)
                g.name = w.name ?: g.key.substringAfter(':')
                WriteResult.Done(1, ruleHidden = hideRule?.takeIf { g.custom && g.name.contains(it) })
            }
            is EditorWrite.CreateGroup -> {
                if (!GroupKeys.isCustom(w.groupKey)) return WriteResult.Failed(WriteFailure.REFUSED)
                if (gr(w.groupKey) != null) return WriteResult.Failed(WriteFailure.STORAGE) // unique-index clash
                val at = w.beforeKey?.let { b -> groups.indexOfFirst { it.key == b }.takeIf { it >= 0 } } ?: 0
                val rule = hideRule?.takeIf { w.name.contains(it) }
                groups.add(at, Gr(w.groupKey, w.name, custom = true, hidden = rule != null))
                WriteResult.Done(1, ruleHidden = rule)
            }
            is EditorWrite.DeleteGroups -> {
                val del = groups.filter { it.key in w.keys && it.custom && !groupOut(it, access) }.ifEmpty { return gone() }
                val keys = del.map { it.key }.toSet()
                channels.filter { it.group in keys }.forEach { it.group = it.providerGroup }
                groups.removeAll { it.key in keys }
                WriteResult.Done(del.size)
            }
            else -> if (phone) WriteResult.Failed(WriteFailure.REFUSED) else WriteResult.Done(0)
        }
    }
}

/** The app side of a session: one playlist (or more), a parental state the test sets, deterministic custom keys. */
class FakePhoneEditorEnvironment(
    override val repo: FakePhoneEditorRepository = FakePhoneEditorRepository(),
    var playlistList: List<PhonePlaylist> = listOf(PhonePlaylist(7, "Provider A", 0)),
) : PhoneEditorEnvironment {
    @Volatile var state: ParentalState = ParentalState(pinSet = false, unlocked = false, policy = ParentalPolicy(autoLockAdult = true))
    val parentalFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val keys = AtomicInteger(0)
    /** Keys handed out by [newGroupKey], in order. */
    val minted = CopyOnWriteArrayList<String>()

    override suspend fun playlists(): List<PhonePlaylist> = playlistList
    override fun parental(): ParentalState = state
    override fun parentalChanges(): Flow<Unit> = parentalFlow
    override fun newGroupKey(): String {
        val n = keys.incrementAndGet()
        return GroupKeys.newCustom { b -> for (i in b.indices) b[i] = (n * 31 + i).toByte() }.also { minted += it }
    }

    fun pin(set: Boolean, unlocked: Boolean = false, autoLock: Boolean = true) {
        state = ParentalState(pinSet = set, unlocked = unlocked, policy = ParentalPolicy(autoLockAdult = autoLock))
    }
}
