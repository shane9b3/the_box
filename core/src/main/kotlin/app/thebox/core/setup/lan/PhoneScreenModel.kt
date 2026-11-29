package app.thebox.core.setup.lan

import app.thebox.core.input.BoxAction

/** The phone setup screen's own focus state (docs/design/m5-setup-settings.md §3.5.1). */
data class PhoneScreenState(
    /** "I can't scan": the URL and code drawn large instead of the QR. */
    val large: Boolean = false,
    /** Focus on the "Type on the TV instead" row (only while it is shown). */
    val typeOnTvFocused: Boolean = false,
    /** (Phone editor commit 0, docs/design/m6-phone-editor.md §8.2) Connected CHANNEL_EDITOR: 0 Keep watching, 1 Stop. */
    val editorFocus: Int = 0,
)

/**
 * (Phone editor commit 0, §8.2, review B1) LEAVE_KEEP: BACK on a connected CHANNEL_EDITOR screen (the page pops, the
 * session stays); KEEP_WATCHING: leave Settings to the guide (session stays); STOP_EDITOR: the graceful stop.
 */
enum class PhoneScreenEffect { TYPE_ON_TV, LEAVE, LEAVE_KEEP, KEEP_WATCHING, STOP_EDITOR }

/**
 * Keys of the phone screen (§3.5.1 table), pure: OK toggles the large view (or, on the "Type on the TV instead" row,
 * leaves for the form); ↓/↑ move between the main block and that row when it is shown; BACK stops the server and
 * returns. WP-A's machine hands the screen's actions here and runs the effect.
 */
object PhoneScreenModel {
    /**
     * [editorPaired] (docs/design/m6-phone-editor.md §8.2, review B1): a CHANNEL_EDITOR session is paired. The screen then
     * shows two buttons: BACK leaves the page and keeps the session ([PhoneScreenEffect.LEAVE_KEEP]); UP/DOWN move
     * between Keep watching (0) and Stop (1); OK runs the focused one. The large view and the type-on-TV row are inert.
     */
    fun act(
        s: PhoneScreenState, action: BoxAction, typeOnTvShown: Boolean,
        editorPaired: Boolean = false,
    ): Pair<PhoneScreenState, PhoneScreenEffect?> {
        if (editorPaired) {
            return when (action) {
                BoxAction.SELECT -> s to if (s.editorFocus == 1) PhoneScreenEffect.STOP_EDITOR else PhoneScreenEffect.KEEP_WATCHING
                BoxAction.DOWN -> s.copy(editorFocus = 1, typeOnTvFocused = false) to null
                BoxAction.UP -> s.copy(editorFocus = 0) to null
                BoxAction.BACK -> s to PhoneScreenEffect.LEAVE_KEEP
                else -> s to null
            }
        }
        return when (action) {
            BoxAction.SELECT -> if (s.typeOnTvFocused && typeOnTvShown) s to PhoneScreenEffect.TYPE_ON_TV else s.copy(large = !s.large) to null
            BoxAction.DOWN -> s.copy(typeOnTvFocused = typeOnTvShown) to null
            BoxAction.UP -> s.copy(typeOnTvFocused = false) to null
            BoxAction.BACK -> s to PhoneScreenEffect.LEAVE
            else -> s to null
        }
    }

    /** The amber isolation hint replaces the footer after [LanLimits.NO_REQUEST_HINT_MS] with no request at all. */
    fun showIsolationHint(state: LanServerState, shownAtMs: Long, nowMs: Long): Boolean =
        state.lastRequestAtMs == null && state.phase == ServerPhase.WAITING && nowMs - shownAtMs >= LanLimits.NO_REQUEST_HINT_MS

    /** "Type on the TV instead" is offered with the hint, and at once while a VPN is on (S4). */
    fun showTypeOnTv(hint: Boolean, vpn: Boolean, purpose: app.thebox.core.settings.PhonePurpose): Boolean =
        purpose == app.thebox.core.settings.PhonePurpose.SETUP && (hint || vpn)

    /**
     * (WP-S6, docs/design/m6-storage-locations.md §7.4) A NETWORK_FOLDER session that ended after
     * [LanLimits.PAIR_MAX_WRONG] failed sign-ins: `TOO_MANY_WRONG_CODES` with [LanServerState.signInsExhausted]. Since the
     * same-IP re-pair (2026-11-01) a paired phone can also exhaust the pairing code, which keeps the wrong-code reason.
     */
    fun tooManySignIns(state: LanServerState, purpose: app.thebox.core.settings.PhonePurpose): Boolean =
        purpose == app.thebox.core.settings.PhonePurpose.NETWORK_FOLDER && state.phase == ServerPhase.FAILED &&
            state.failure == LanFailure.TOO_MANY_WRONG_CODES && state.signInsExhausted

    /**
     * (U-N1 display, closure fix pass) The text of the last failed phone sign-in of a NETWORK_FOLDER session (the reason
     * and next step the phone shows), for the TV to draw in amber under its status line; null when the last one worked,
     * none was reported, or the phone just sent again (the TV is signing in).
     */
    fun failedSignIn(state: LanServerState, purpose: app.thebox.core.settings.PhonePurpose): String? =
        state.lastSignInStatus?.takeIf {
            purpose == app.thebox.core.settings.PhonePurpose.NETWORK_FOLDER && state.lastSignInOk == false &&
                state.phase != ServerPhase.RECEIVED && it.isNotBlank()
        }
}
