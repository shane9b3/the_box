package app.thebox.core.phoneeditor

import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorList
import app.thebox.core.parental.ParentalAccess
import app.thebox.core.setup.lan.LanLimits
import java.util.concurrent.atomic.AtomicInteger

/**
 * A list the phone opened, kept on the TV so the phone pages through it (docs/design/m6-phone-editor.md §5.3). The
 * channel id array (≤ 400 KB at 50,000 rows) never leaves the TV; pages are built from it on demand.
 * [version] is the editor version when it was built (`stale` on a page when it moved since); [writesDone] is the
 * session's processed-write count then (`wd`, review B4).
 */
internal sealed class Snapshot(
    val id: String, val playlistId: Long, val version: Long, val writesDone: Int,
    /** The access it was built under; another access now (a PIN set mid-session) → `snapshot_gone`. */
    val access: ParentalAccess,
) {
    abstract val count: Int

    class Channels(
        id: String, playlistId: Long, version: Long, writesDone: Int, access: ParentalAccess,
        val list: EditorList, val filter: EditorFilter, val ids: LongArray,
        val hidden: Int, val lockedOut: Int, val listLocked: Boolean,
        /** A group view: the group's shown name (`C.g` when the row has none). */
        val groupName: String? = null,
    ) : Snapshot(id, playlistId, version, writesDone, access) {
        override val count: Int get() = ids.size
    }

    class Groups(
        id: String, playlistId: Long, version: Long, writesDone: Int, access: ParentalAccess,
        /** Group keys in the user's order, locked-out groups left out (and hidden ones unless asked for). */
        val keys: List<String>, val hiddenCount: Int,
    ) : Snapshot(id, playlistId, version, writesDone, access) {
        override val count: Int get() = keys.size
    }
}

/** Per session, LRU, at most [max] snapshots; ids `s1`, `s2`, … Thread-safe. */
internal class PhoneEditorSnapshots(private val max: Int = LanLimits.EDITOR_SNAPSHOTS_MAX) {
    private val seq = AtomicInteger(0)
    private val map = object : LinkedHashMap<String, Snapshot>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean = size > max
    }

    fun nextId(): String = "s" + seq.incrementAndGet()

    fun put(s: Snapshot) = synchronized(map) { map[s.id] = s }

    /** Null when unknown or evicted (the API answers 409 `snapshot_gone`). */
    fun get(id: String): Snapshot? = synchronized(map) { map[id] }

    fun clear() = synchronized(map) { map.clear() }

    val size: Int get() = synchronized(map) { map.size }
}
