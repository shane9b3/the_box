package app.thebox.core.phoneeditor

import app.thebox.core.setup.lan.LanLimits
import java.security.SecureRandom

/**
 * The per-session channel handles of the phone editor (docs/design/m6-phone-editor.md §5.2, review B3). The wire never
 * carries a stable key: each emitted channel row's `k` is [PhoneEditorWire.handle] under this session's [secret], and the
 * `handle → stable key` map is filled **only** when a row is encoded ([encode]), so a phone can address only rows it was
 * shown. LRU, at most [max] entries; an unknown or evicted handle resolves to null (the API answers `gone`).
 * Thread-safe.
 */
class PhoneEditorHandles(
    private val secret: ByteArray = newSecret(),
    private val max: Int = LanLimits.EDITOR_HANDLES_MAX,
) {
    private class Entry(val playlistId: Long, val stableKey: String)

    private val map = object : LinkedHashMap<String, Entry>(1_024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > max
    }

    /** The handle of ([playlistId], [stableKey]); registers it (and refreshes its LRU slot). */
    fun encode(playlistId: Long, stableKey: String): String {
        val h = PhoneEditorWire.handle(secret, playlistId, stableKey)
        synchronized(map) { map[h] = Entry(playlistId, stableKey) }
        return h
    }

    /** The stable key behind [handle] for [playlistId]; null when it was never emitted, was evicted, or is another playlist's. */
    fun resolve(playlistId: Long, handle: String): String? {
        if (!PhoneEditorWire.isHandle(handle)) return null
        val e = synchronized(map) { map[handle] } ?: return null
        return if (e.playlistId == playlistId) e.stableKey else null
    }

    val size: Int get() = synchronized(map) { map.size }

    /** A playlist switch drops every handle. */
    fun clear() = synchronized(map) { map.clear() }

    companion object {
        const val SECRET_BYTES = 32

        fun newSecret(): ByteArray = ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) }
    }
}
