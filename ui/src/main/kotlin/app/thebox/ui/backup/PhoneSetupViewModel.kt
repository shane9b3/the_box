package app.thebox.ui.backup

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.thebox.core.input.BoxAction
import app.thebox.core.settings.PhonePurpose
import app.thebox.core.settings.tree.PhoneBackupFlow
import app.thebox.core.setup.lan.LanAddressFinder
import app.thebox.core.setup.lan.LanServerState
import app.thebox.core.setup.lan.PhoneContext
import app.thebox.core.setup.lan.PhoneContextProvider
import app.thebox.core.setup.lan.PhoneLink
import app.thebox.core.setup.lan.PhoneScreenEffect
import app.thebox.core.setup.lan.PhoneScreenModel
import app.thebox.core.setup.lan.PhoneScreenState
import app.thebox.core.setup.lan.ServerPhase
import app.thebox.ui.setup.EditorChip
import app.thebox.ui.setup.PhoneSetupScreen
import app.thebox.ui.setup.PhoneSetupUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * The phone screen's session (docs/design/m5-setup-settings.md §3.5): starts the server for a purpose, attaches the
 * backup side of the page (RESTORE / BACKUP_DOWNLOAD / SETUP's Restore tab), and stops both when the screen goes.
 * Keys: [act] runs [PhoneScreenModel] and returns the effect WP-A's machine performs (TYPE_ON_TV → AddSource, LEAVE →
 * pop the route). WP-B's setup flow collects `PhoneLink.submissions` for the setup kinds itself.
 */
@HiltViewModel
class PhoneSetupViewModel @Inject constructor(
    private val phone: PhoneLink,
    private val backupFlow: PhoneBackupFlow,
    private val finder: LanAddressFinder,
    /** WP-S6 (docs/design/m6-storage-locations.md §7.4): what a NETWORK_FOLDER page knows for its browse token. */
    private val folderContext: PhoneContextProvider = PhoneContextProvider { null },
) : ViewModel() {
    val server: StateFlow<LanServerState> get() = phone.state
    private val _screen = MutableStateFlow(PhoneScreenState())
    val screen: StateFlow<PhoneScreenState> = _screen.asStateFlow()
    private var purpose: PhonePurpose? = null
    private var browse: Long? = null

    /** (Phone editor §5.6) The TV's Stop was pressed: the session is going (the server lingers [LanLimits.EDITOR_STOP_GRACE_MS]). */
    private val stopRequested = MutableStateFlow(false)

    /**
     * (Phone editor §5.6) A CHANNEL_EDITOR session is paired and not being stopped. Activity-scoped, so the answer outlives
     * the QR screen: MainActivity reads it for the keys, the screen-on flag and the chip.
     */
    val editorLive: StateFlow<Boolean> = combine(phone.state, stopRequested) { s, stopping -> !stopping && isLiveEditor(s) }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * (Phone editor §8.3, review S4) What the root's chip draws: only changes of "live" get through, never the server
     * state's ticking request clock or (code review 2026-11-29 nit) each phone write, which the chip does not show.
     */
    val editorChip: StateFlow<EditorChip?> = combine(phone.state, stopRequested) { s, stopping ->
        if (!stopping && isLiveEditor(s)) EditorChip(live = true) else null
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Shown at (the isolation hint's clock) and whether a VPN is on, read once per opening. */
    var shownAtMs: Long = 0L
        private set
    var vpn: Boolean = false
        private set

    /**
     * [browse] (WP-S6, §7.4): the `StoragePages` browse token of a NETWORK_FOLDER sign-in. The session is bound to it:
     * the page shows that browse's [PhoneContext] (never a credential), and another token starts a new session.
     *
     * [playlistId] (phone editor §8.1): the playlist a CHANNEL_EDITOR page opens on. A live editor session is not
     * restarted for another playlist (N4: the identity ignores it; the phone has its own picker), and no backup plumbing
     * is attached to it (S15). A FAILED or CLOSED editor session is started again.
     */
    fun open(purpose: PhonePurpose, nowMs: Long, browse: Long? = null, playlistId: Long? = null) {
        val editor = purpose == PhonePurpose.CHANNEL_EDITOR
        if (this.purpose == purpose && this.browse == browse) {
            val ended = phone.state.value.phase.let { it == ServerPhase.FAILED || it == ServerPhase.CLOSED }
            if (!editor || !ended) {
                // Back on a kept editor session: focus starts on "Keep watching" again.
                if (editor) _screen.value = PhoneScreenState()
                return
            }
        }
        val previous = this.purpose
        this.purpose = purpose
        this.browse = browse
        shownAtMs = nowMs
        vpn = runCatching { finder.vpnActive() }.getOrDefault(false)
        _screen.value = PhoneScreenState()
        stopRequested.value = false
        if (editor) {
            if (previous != null && previous != PhonePurpose.CHANNEL_EDITOR) backupFlow.detach()
        } else {
            backupFlow.attach(purpose)
        }
        val context = when {
            purpose == PhonePurpose.NETWORK_FOLDER && browse != null -> runCatching { folderContext.context(browse) }.getOrNull()
            editor -> PhoneContext(host = null, share = null, shares = emptyList(), playlistId = playlistId)
            else -> null
        }
        phone.start(purpose, context)
    }

    fun close() {
        if (purpose == null) return
        val editor = purpose == PhonePurpose.CHANNEL_EDITOR
        purpose = null
        browse = null
        if (!editor) backupFlow.detach()
        phone.stop()
    }

    /**
     * (Phone editor §5.6, review B1) The screen went away (BACK, Keep watching, leaving the composition). A paired
     * CHANNEL_EDITOR session keeps running so the owner can watch while the phone edits; every other state, and every
     * other purpose, stops (U-S7).
     */
    fun leaveScreen() {
        if (purpose == PhonePurpose.CHANNEL_EDITOR && isLiveEditor(phone.state.value) && !stopRequested.value) return
        close()
    }

    /** (Review B5) Home, standby or the HDMI input going away: every session stops at once, a paired editor too. */
    fun onActivityStop() = close()

    /** (Review B5) The TV's "Stop phone editing": the only graceful stop (the phone may read why for ~2 s). */
    fun stopEditor() {
        if (purpose != PhonePurpose.CHANNEL_EDITOR) return
        purpose = null
        browse = null
        stopRequested.value = true
        phone.stop(graceful = true)
    }

    /**
     * [editorPaired] (§8.2): the open page is a connected CHANNEL_EDITOR screen (defaults to the live state when the
     * caller's route is a CHANNEL_EDITOR one). Effects the view model performs itself: LEAVE, LEAVE_KEEP, STOP_EDITOR.
     */
    fun act(action: BoxAction, typeOnTvShown: Boolean, editorPaired: Boolean = false): PhoneScreenEffect? {
        val (next, effect) = PhoneScreenModel.act(_screen.value, action, typeOnTvShown, editorPaired)
        _screen.value = next
        when (effect) {
            PhoneScreenEffect.LEAVE -> close()
            PhoneScreenEffect.LEAVE_KEEP -> leaveScreen()
            PhoneScreenEffect.STOP_EDITOR -> stopEditor()
            else -> Unit
        }
        return effect
    }

    /**
     * (Code review 2026-11-29 K11, review B1) MainActivity's phone-page key: [editorPaired] is computed here, from the
     * open page's [purpose] and the live state, so BACK on a connected CHANNEL_EDITOR screen is LEAVE_KEEP (the session
     * stays) and the wiring is covered by the view model's tests. [handled] says what the key handler returns.
     */
    fun key(action: BoxAction, typeOnTvShown: Boolean, purpose: PhonePurpose): PhoneScreenEffect? =
        act(action, typeOnTvShown, editorPaired = purpose == PhonePurpose.CHANNEL_EDITOR && editorLive.value)

    private fun isLiveEditor(s: LanServerState) =
        s.purpose == PhonePurpose.CHANNEL_EDITOR && (s.phase == ServerPhase.PAIRED || s.phase == ServerPhase.RECEIVED)

    override fun onCleared() = close()

    companion object {
        /**
         * (K11) The settings key handler's answer for [effect]: true = consumed; false lets the settings machine pop the
         * page (LEAVE stopped the session, LEAVE_KEEP kept it; neither the pop nor this answer stops anything).
         */
        fun handled(effect: PhoneScreenEffect?, action: BoxAction): Boolean = when (effect) {
            PhoneScreenEffect.TYPE_ON_TV, PhoneScreenEffect.KEEP_WATCHING, PhoneScreenEffect.STOP_EDITOR -> true
            PhoneScreenEffect.LEAVE, PhoneScreenEffect.LEAVE_KEEP -> false
            null -> action != BoxAction.BACK
        }
    }
}

/**
 * Draws [PhoneSetupScreen] for [purpose] while composed: starts the session on ON_START and stops it on ON_STOP or
 * when the screen leaves (U-S7), keeps the screen on (S4) and ticks
 * a 1 s clock for the isolation hint. WP-A's settings screen places it for `SettingsRoute.PhoneSetup`.
 */
@Composable
fun PhoneSetupHost(
    vm: PhoneSetupViewModel,
    purpose: PhonePurpose,
    modifier: Modifier = Modifier,
    clock: () -> Long = System::currentTimeMillis,
    /** WP-S6: `SettingsRoute.PhoneSetup.browse` (NETWORK_FOLDER); null for every other purpose. */
    browse: Long? = null,
    /** (Phone editor §8.1) `SettingsRoute.PhoneSetup.playlistId` (CHANNEL_EDITOR); ignored by the identity of a live session. */
    playlistId: Long? = null,
) {
    val view: View = LocalView.current
    DisposableEffect(vm, purpose, browse) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // U-S7 (code review 2026-10-16, Blocker): §3.5.2 lifetime: the LAN server runs only while the screen is shown and
    // the app is started. ON_STOP (Home, standby, HDMI off) or leaving the screen stops it; ON_START opens it again,
    // which shows a fresh pairing code (no socket stays bound on the LAN while the app is in the background).
    // (Phone editor §5.6, B1, B5) A paired CHANNEL_EDITOR session outlives the screen: leaving the composition keeps it,
    // but ON_STOP (the lifecycle is no longer STARTED when this runs) stops every session at once.
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LifecycleStartEffect(vm, purpose, browse) {
        vm.open(purpose, clock(), browse, playlistId)
        onStopOrDispose {
            if (purpose == PhonePurpose.CHANNEL_EDITOR && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) vm.leaveScreen()
            else vm.close()
        }
    }
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(vm) {
        while (true) {
            delay(1_000)
            now = clock()
        }
    }
    val server by vm.server.collectAsStateWithLifecycle()
    val screen by vm.screen.collectAsStateWithLifecycle()
    PhoneSetupScreen(PhoneSetupUi(purpose, server, screen, vm.shownAtMs, now, vm.vpn), modifier)
}
