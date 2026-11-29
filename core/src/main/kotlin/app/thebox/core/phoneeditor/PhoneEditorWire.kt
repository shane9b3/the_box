// Contract (phone editor commit 0): docs/design/m6-phone-editor.md §5.2. Shared by WP-A (server) and WP-C (mock server).
package app.thebox.core.phoneeditor

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/**
 * The phone editor's wire format (review B3, B4): rows are addressed by per-session handles, never by stable keys;
 * every write carries a client-made request id (`rid`) so a resend is answered without running twice.
 */
object PhoneEditorWire {
    /** base64url, no padding, of the first 16 bytes of the HMAC. */
    const val HANDLE_CHARS = 22
    const val RID_CHARS = 16
    const val HANDLE_BYTES = 16

    // Error codes (`{"error": code}`); the phone owns the texts.
    const val E_BAD_REQUEST = "bad_request"
    const val E_BAD_NAME = "bad_name"
    const val E_GONE = "gone"
    const val E_REFUSED = "refused"
    const val E_REFUSED_LOCKED_MEMBERS = "refused_locked_members"
    const val E_STORAGE = "storage"
    const val E_BUSY = "busy"
    const val E_PLAYLIST_CHANGED = "playlist_changed"
    const val E_SNAPSHOT_GONE = "snapshot_gone"
    const val E_TOO_FAST = "too_fast"
    const val E_QUEUE_FULL = "queue_full"
    const val E_SLOW = "slow"
    const val E_ENDED = "ended"
    const val E_NOT_READY = "not_ready"
    const val E_NO_PLAYLIST = "no_playlist"

    /** `why` of a 410 after the TV's graceful stop. */
    const val WHY_STOPPED_ON_TV = "stopped_on_tv"

    /** base64url(HMAC-SHA256(secret, playlistId as 8 big-endian bytes ‖ UTF-8 stableKey)[0 until 16]), 22 characters. */
    fun handle(secret: ByteArray, playlistId: Long, stableKey: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val id = ByteArray(8) { i -> (playlistId ushr (56 - 8 * i)).toByte() }
        mac.update(id)
        val digest = mac.doFinal(stableKey.encodeToByteArray())
        return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(digest, 0, HANDLE_BYTES)
    }

    fun isHandle(s: String): Boolean = s.length == HANDLE_CHARS && s.all(::isUrlSafe)

    fun isRid(s: String): Boolean = s.length == RID_CHARS && s.all(::isUrlSafe)

    private fun isUrlSafe(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_'
}
