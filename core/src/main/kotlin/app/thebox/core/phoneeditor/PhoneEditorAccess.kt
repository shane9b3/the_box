// Contract (phone editor commit 0): docs/design/m6-phone-editor.md §3.6; docs/decisions/2026-11-29-phone-editor.md ruling 4.
package app.thebox.core.phoneeditor

import app.thebox.core.parental.ParentalAccess
import app.thebox.core.parental.ParentalState

/**
 * The access a phone editor session acts under. A PIN set → always a locked session, whatever the TV's state (unlocked
 * on the TV included): LOCKED_AUTO with auto-lock on, else LOCKED_MANUAL_ONLY. No PIN → exactly the access a TV
 * session without a PIN has ([ParentalState.access]: FILTERED_NO_PIN or OPEN); there is no protection to bypass then,
 * and the TV editor already lists and edits the same groups.
 */
object PhoneEditorAccess {
    fun of(state: ParentalState): ParentalAccess = when {
        state.pinSet -> if (state.policy.autoLockAdult) ParentalAccess.LOCKED_AUTO else ParentalAccess.LOCKED_MANUAL_ONLY
        else -> state.access
    }
}
