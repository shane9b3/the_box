// Contract (phone editor commit 0): docs/design/m6-phone-editor.md §5.1. Changes go through the lead.
package app.thebox.core.phoneeditor

import app.thebox.core.editor.ChannelEditorRepository
import app.thebox.core.identity.GroupKeys
import app.thebox.core.parental.ParentalState
import app.thebox.core.setup.lan.HttpRequest
import app.thebox.core.setup.lan.HttpResponse
import app.thebox.core.setup.lan.PairingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** A playlist as the phone sees it: id, name and live channel count. Never a URL or a credential. */
data class PhonePlaylist(val id: Long, val name: String, val live: Int)

/** What a CHANNEL_EDITOR session needs from the app (`:data`'s `PhoneEditorEnvironmentImpl`). */
interface PhoneEditorEnvironment {
    val repo: ChannelEditorRepository

    /** Every playlist (id, name, live count). */
    suspend fun playlists(): List<PhonePlaylist>

    /** The parental state now; `PhoneEditorAccess.of(it)` is the phone's access and `pinSet` goes on the wire. */
    fun parental(): ParentalState

    /** Emits when `ParentalState.queryKey` changes (the editor's `version` bumps). */
    fun parentalChanges(): Flow<Unit>

    fun newGroupKey(): String = GroupKeys.newCustom { java.security.SecureRandom().nextBytes(it) }
}

/** The `/api/ed/` handler of one CHANNEL_EDITOR session. Thread-safe; [handle] runs on LAN worker threads. */
interface PhoneEditorHandler {
    fun handle(request: HttpRequest): HttpResponse

    /** `{"version":N,"playlistId":id,"pinSet":b}` for `/api/state`. */
    fun stateJson(): JsonObject

    /** Before a graceful TV stop: later answers are 410 `{"error":"ended","why":why}`. */
    fun ending(why: String)

    /** Cancels the collectors and answers queued writes 410; a running write finishes. */
    fun close()
}

/** `LanPhoneLink` builds one handler per CHANNEL_EDITOR session. [onWrite] republishes the TV-side state. */
fun interface PhoneEditorFactory {
    fun create(session: PairingSession, playlistId: Long?, scope: CoroutineScope, onWrite: () -> Unit): PhoneEditorHandler
}
