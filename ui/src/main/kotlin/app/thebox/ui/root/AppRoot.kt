package app.thebox.ui.root

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.text.Cue
import app.thebox.core.full.PlayerLayer
import app.thebox.core.full.PlayerUiState
import app.thebox.core.guide.MiniPhase
import app.thebox.core.guide.Overlay
import app.thebox.core.guide.ScreenMode
import app.thebox.core.guide.TunedState
import app.thebox.core.playback.RectPx
import app.thebox.core.playback.Viewport
import app.thebox.player.api.PlaybackState
import app.thebox.ui.ambient.AmbientBackground
import app.thebox.ui.full.FullScreenHost
import app.thebox.ui.full.PlayerUi
import app.thebox.ui.full.StickyVideo
import app.thebox.ui.full.SubtitleLayer
import app.thebox.ui.full.subtitleLiftPx
import app.thebox.ui.guide.screen.GuideScreen
import app.thebox.ui.guide.screen.ProvideShellImageLoader
import app.thebox.ui.playback.VideoLayer
import app.thebox.ui.reminder.ReminderCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

const val KEY_SINK_TAG = "key_sink"
/** The blank canvas drawn while `GuideUiState.booting` (owner ruling 2026-10-17). */
const val BOOT_TAG = "boot_blank"
/** The opaque SETTINGS layer (the settings screen, or an empty canvas while the settings machine is not attached, S11). */
const val SETTINGS_TAG = app.thebox.ui.settings.SETTINGS_SCREEN_TAG
const val VIDEO_LAYER_TAG = "video_layer"
/** (Score bug commit 0) The SPORTS layer (WP-4a's Sports screen; an opaque canvas until then). */
const val SPORTS_TAG = "sports_layer"
const val WEATHER_TAG = "weather_layer"
/** U-S5: debug composition counter of the root body. */
const val COMPOSITIONS_ROOT = "AppRoot"

/** `SCRIM_MS` (Appendix B): the black scrim over the hole fades in/out in 120 ms (§3.13.5). */
const val SCRIM_MS = 120
/** The boot blank's hard cap: a slow first tune shows the player's own chrome after this rather than a blank. */
const val BOOT_BLANK_MAX_MS = 8_000L
/**
 * Coming from a still (or the HDR poster), the FULL scrim lifts on the re-enabled video track's first rendered frame
 * (`VideoInfo.renderedFirstFrames`, code review 2026-10-14, H-S10), waiting at most this long (N6).
 */
const val STILL_TO_FULL_MAX_WAIT_MS = 2_000L
/**
 * (Sports Hub, docs/design/m6-sports-hub.md §6.5, A-S2; WP-5) How long the clip hole stays black waiting for the clip's
 * first rendered frame. Longer than [STILL_TO_FULL_MAX_WAIT_MS]: a clip's first frame comes after a manifest and a
 * segment from the NHL's CDN (often 2–4 s), and lifting the black early would show the surface's last live frame.
 */
const val CLIP_BLACK_MAX_WAIT_MS = 10_000L
/** (Sports Hub §6.5) The clip transport bar's top (design px); captions sit above it while a clip shows. */
const val CLIP_BAR_TOP = 852f

/**
 * §3.13.2: what the hole shows for the displayed mode. (Sports Hub §6.5) [clip]: a Sports clip plays full screen
 * ([clipHoleFull]); SPORTS is then FULL instead of COVERED.
 */
fun holeModeFor(mode: ScreenMode, tuned: TunedState, clip: Boolean = false): HoleMode = when (mode) {
    ScreenMode.GUIDE -> if (tuned.still || nothingTuned(tuned)) HoleMode.STILL else HoleMode.MINI
    ScreenMode.FULL -> HoleMode.FULL
    ScreenMode.SPORTS -> if (clip) HoleMode.FULL else HoleMode.COVERED
    // (Score bug commit 0, docs/design/m6-score-bug.md §5.1) Sports covers the hole, as Search does.
    ScreenMode.SEARCH, ScreenMode.SETTINGS, ScreenMode.WEATHER -> HoleMode.COVERED
}

/**
 * (Sports Hub §6.5, A-S2; WP-5) The FULL hole comes from a clip: the Sports page is shown, its clip layer is up
 * ([ClipUi.showing][app.thebox.ui.sports.ClipUi.showing], true only after `playClip` returned) and the player is not on
 * a later non-clip tune. The last condition covers the frames between a resume tune and the page's `showing = false`
 * (ClipSession clears it first, this is the backstop): a tune past the clip's never gets the FULL hole under the page.
 */
fun clipHoleFull(shown: ScreenMode, clip: app.thebox.ui.sports.ClipUi, playback: PlaybackState): Boolean {
    if (shown != ScreenMode.SPORTS || !clip.showing) return false
    val t = playback.target ?: return true
    return t.isClip || t.tuneId <= clip.tuneId
}

/** §3.13.2: GUIDE → MINI (HIDDEN while the mini is a still), FULL → FULL, SEARCH/SETTINGS → HIDDEN. */
fun viewportFor(hole: HoleMode): Viewport = when (hole) {
    HoleMode.MINI -> Viewport.MINI
    HoleMode.FULL -> Viewport.FULL
    HoleMode.STILL, HoleMode.COVERED -> Viewport.HIDDEN
}

/**
 * The viewport the controller gets (owner report 2026-11-10, docs/decisions/2026-11-10-guide-start-back-audio.md): an
 * opaque screen (SETTINGS, SEARCH, SPORTS: COVERED without [screenOff]) keeps [beneath], the viewport of the screen it
 * covers, so opening and leaving it never toggles the video track: the toggle re-selects tracks in the player, which
 * cut the audio for about a second each way. Its picture still goes to the 1 × 1 parked surface. The player's screen
 * off is COVERED with [screenOff] and keeps HIDDEN (decoding stops there).
 */
fun viewportFor(hole: HoleMode, screenOff: Boolean, beneath: Viewport): Viewport =
    if (hole == HoleMode.COVERED && !screenOff) beneath else viewportFor(hole)

private fun nothingTuned(t: TunedState) = t.identity == null || t.phase == MiniPhase.IDLE || t.phase == MiniPhase.STOPPED

/** The bottom bar FULL shows (toasts and captions lift over it, N8, U-B2). */
enum class PlayerBar { NONE, INFO_OR_SCRUB, QUICK }

fun barOf(player: PlayerUiState): PlayerBar = when {
    player.info != null || player.scrub != null -> PlayerBar.INFO_OR_SCRUB
    player.quick != null -> PlayerBar.QUICK
    else -> PlayerBar.NONE
}

/**
 * Bottom offset (design px) of the toasts in the displayed mode (docs/design/m4-player-ux.md §3.9, N8): 96, lifted to
 * 276 while the info or scrub bar shows in FULL and to 156 over the quick bar.
 */
fun toastBottomFor(shown: ScreenMode, bar: PlayerBar): Float = when {
    shown != ScreenMode.FULL -> PlayerUi.TOAST_B
    bar == PlayerBar.INFO_OR_SCRUB -> PlayerUi.TOAST_B_OVER_BAR
    bar == PlayerBar.QUICK -> PlayerUi.TOAST_B_OVER_QUICK
    else -> PlayerUi.TOAST_B
}

fun toastBottomFor(shown: ScreenMode, player: PlayerUiState): Float = toastBottomFor(shown, barOf(player))

/**
 * Right offset (design px) of the reminder card: 64, or 568 while the picker sheet (or the settings panel, which sits in
 * the picker box: docs/design/m6-player-settings-panel.md §5.11) is open in FULL (N8).
 */
fun reminderEndFor(shown: ScreenMode, pickerOpen: Boolean): Float =
    if (shown == ScreenMode.FULL && pickerOpen) PlayerUi.REMINDER_R_BESIDE_PICKER else PlayerUi.REMINDER_R

fun reminderEndFor(shown: ScreenMode, player: PlayerUiState): Float = reminderEndFor(shown, player.picker != null)

/** The settings panel's slot in the key sink (docs/design/m6-player-settings-panel.md §5.13); `SettingsPanel` draws inside. */
const val SETTINGS_PANEL_SLOT_TAG = "settings_panel_slot"

/**
 * (Settings panel §2.6, S10) The posted expand check for navigation outside a key (a page source's push, replace, popTo
 * or pushGated, a PIN grant's step): each time the settings machine shows a route that expands while it is presented as
 * the PANEL, [dispatch] gets one `GuideEvent.ExpandSettings`. `AppRoot` runs it in a `LaunchedEffect`, so the dispatch is
 * a later main-thread turn, never inside the machine's own dispatch; the guide's handler is idempotent and checks again.
 * A key's own expand is the guide's (after `SettingsMachine.act` returns): by the time this collector resumes the
 * machine is FULL_SCREEN again and the StateFlow has conflated the PANEL value away (and a duplicate would be a no-op).
 */
suspend fun collectPanelExpands(
    ui: kotlinx.coroutines.flow.Flow<app.thebox.core.settings.SettingsUiState>,
    dispatch: (app.thebox.core.guide.GuideEvent) -> Unit,
) {
    ui.map { s ->
        s.route.takeIf { s.presentation == app.thebox.core.settings.SettingsPresentation.PANEL && app.thebox.core.settings.state.SettingsPanelRules.expands(it) }
    }.distinctUntilChanged().collect { route -> if (route != null) dispatch(app.thebox.core.guide.GuideEvent.ExpandSettings) }
}

/**
 * The root tree (docs/design/m3-guide.md §3.13.1, B1, B8; M4 docs/design/m4-player-ux.md §3.6.3):
 * ```
 * Box {                       // at the window origin; no layer, alpha or clip
 *   VideoLayer                 // the one SurfaceView; first, because it clears with an unclipped CLEAR on API ≤ 30
 *   AmbientBackground          // own default layer (B8): base, ambient bitmap, hole shadow; never inside the video rect
 *   HoleChrome                 // corners, ring, letterbox, still, scrim; drawn after the surface
 *   SubtitleLayer              // (M4, FULL; Sports Hub: SPORTS + clip) AndroidView(SubtitleView) on the video rect; a direct child (N11)
 *   Box(key sink) {            // the one key sink (WP-D's KeyRouter.sinkModifier), survives every mode change
 *     GUIDE | FULL | SEARCH | SETTINGS screen (M5: SettingsScreen, in-tree overlays only); settings panel (over FULL,
 *     docs/design/m6-player-settings-panel.md §5.13); reminder card; PIN pad; toast
 *   }
 * }
 * ```
 * No node here applies `graphicsLayer`, alpha, clip, shadow or a RenderEffect to an ancestor of `VideoLayer`;
 * `RootTreeRuleTest` walks the tree. The key sink and the subtitle layer are siblings after `HoleChrome`, never
 * ancestors of `VideoLayer`.
 *
 * GUIDE ↔ FULL runs the scrim sequence (§3.13.5): the scrim fades over the hole in [SCRIM_MS], the displayed mode
 * switches in one layout pass (viewport and video rect follow the *displayed* mode), two frames later it fades out;
 * coming from a still or the HDR poster it waits for the next rendered first frame or [STILL_TO_FULL_MAX_WAIT_MS] (N6).
 *
 * (code review 2026-10-14, H-B1) The HDR poster is the controller's state, not a hole mode: the viewport stays MINI
 * (the controller keeps the video track off there) and the mini overlay and [HoleChrome] draw the poster still.
 *
 * (M4) The video rect comes from [StickyVideo] (§3.6.2): the previous picture's size and aspect are held across a zap
 * until the new tune renders or settles. The player's SCREEN_OFF layer maps to `HoleMode.COVERED` (viewport HIDDEN,
 * black); waking runs the scrim until the next rendered first frame (M3 H-S10). Player toasts and notices
 * ([ShellHost.player] events) share the toast slot, which lifts over the bottom bars (N8).
 */
@Composable
fun AppRoot(
    host: ShellHost,
    modifier: Modifier = Modifier,
    onExit: () -> Unit = {},
    /** Selected startup destination is visible and usable, rather than the initial blank frame. */
    onReady: () -> Unit = {},
    debugHint: Boolean = false,
    videoLayer: @Composable (RectPx?) -> Unit = { rect -> VideoLayer(host.surfacePlayer, rect, Modifier.testTag(VIDEO_LAYER_TAG)) },
    search: @Composable () -> Unit = {},
    /** (docs/design/m6-score-bug.md §5.1) The Sports screen (the activity owns its view model); an opaque canvas by default. */
    sports: @Composable (clock24: Boolean) -> Unit = {},
    /**
     * (Sports Hub commit 0, docs/design/m6-sports-hub.md §6.5) The clip layer's state (`SportsViewModel.clipUi`). WP-5
     * reads it: `holeModeFor` gives FULL for SPORTS while [ClipUi.showing][app.thebox.ui.sports.ClipUi.showing]
     * ([clipHoleFull]), `beneath` is not updated then, the hole stays black until the clip's first frame, the root draws
     * no canvas behind the page and `SubtitleLayer` is composed.
     */
    sportsClip: androidx.compose.runtime.State<app.thebox.ui.sports.ClipUi> = app.thebox.ui.sports.NoSportsClip,
    /** (Weather page 2026-11-19) The Weather screen, hosted like [sports]. */
    weather: @Composable (clock24: Boolean) -> Unit = {},
    /** (M5 integration) WP-D's phone page for `SettingsRoute.PhoneSetup` (the activity owns its view model). */
    settingsPhone: (@Composable (app.thebox.core.settings.SettingsRoute.PhoneSetup) -> Unit)? = null,
    /** (M6, docs/design/m6-channel-editor.md §2.0) The channel editor page for `SettingsRoute.ChannelEditor`. */
    settingsEditor: (@Composable (app.thebox.core.settings.SettingsRoute.ChannelEditor) -> Unit)? = null,
    /**
     * (Phone editor §8.3) The "Phone editing" chip slot: a sibling after the toast, never an ancestor of `VideoLayer`. The
     * root only says where it goes and the two facts it knows (the hole is full screen / the phone page is shown); the
     * chip collects its own flow (S4).
     */
    phoneChip: (@Composable (modifier: Modifier, holeFull: Boolean, phoneRoute: Boolean) -> Unit)? = null,
    grid: @Composable (Modifier) -> Unit,
) {
    if (app.thebox.ui.guide.GuideDebugCounters.ENABLED) androidx.compose.runtime.SideEffect { app.thebox.ui.guide.GuideDebugCounters.bump(COMPOSITIONS_ROOT) } // U-S5
    val ui by host.machine.ui.collectAsState()
    val video by host.video.collectAsState()
    val playback by host.playback.collectAsState()
    val settings by host.settings.collectAsState()
    val lowEnd by host.lowEnd.collectAsState()
    val player = host.player
    val playerFlow = remember(player) { player?.machine?.ui ?: MutableStateFlow(PlayerUiState()) }
    // U-S5: the player's state and the cues are never read in the root body. The root derives the few values it needs
    // (screen off, the bar under the toast and the captions, the picker), so a 25 Hz list or quick-bar hold recomposes
    // FullScreenHost only, and a cue list re-runs SubtitleLayer's update only.
    val puiState = playerFlow.collectAsState()
    val cuesFlow: StateFlow<List<Cue>> = remember(player) { player?.cues ?: MutableStateFlow(emptyList()) }
    val cues = cuesFlow.collectAsState()
    val playerScreenOff by remember(puiState) { derivedStateOf { puiState.value.layer == PlayerLayer.SCREEN_OFF } }
    val playerBar by remember(puiState) { derivedStateOf { barOf(puiState.value) } }
    val pickerOpen by remember(puiState) { derivedStateOf { puiState.value.picker != null } }

    // ---- geometry (window px)
    val container = LocalWindowInfo.current.containerSize
    val geometry = remember { HoleGeometry() }
    var holeVersion by remember { mutableIntStateOf(0) }
    if (container.width != geometry.windowWidthPx || container.height != geometry.windowHeightPx) {
        geometry.update(container.width, container.height)
    }
    LaunchedEffect(container) { host.onWindowSize(container.width, container.height) }
    val onHoleMeasured: (RectPx) -> Unit = remember(geometry) { { r -> if (geometry.publishMeasured(r)) holeVersion++ } }

    // ---- displayed mode and the scrim (§3.13.5)
    var shown by remember { mutableStateOf(ui.mode) }
    // Owner ruling 2026-10-17: the boot blank outlives `GuideUiState.booting` until the displayed mode has caught up
    // with the machine's (the GUIDE → FULL crossing below animates the scrim before `shown` moves), so a launch into
    // FULL never shows the guide, not even for the crossing.
    var bootBlank by remember { mutableStateOf(ui.booting) }
    LaunchedEffect(ui.booting, ui.mode, shown) { if (!ui.booting && shown == ui.mode) bootBlank = false }
    // Safety net (2026-10-18): whatever the machine and the crossing do, the blank never outlives BOOT_BLANK_MAX_MS.
    LaunchedEffect(Unit) { if (bootBlank) { kotlinx.coroutines.delay(BOOT_BLANK_MAX_MS); bootBlank = false } }
    val onReadyNow by rememberUpdatedState(onReady)
    var reportedReady by remember { mutableStateOf(false) }
    LaunchedEffect(bootBlank, ui.booting, shown, ui.mode) {
        if (!reportedReady && !bootBlank && !ui.booting && shown == ui.mode) {
            withFrameNanos { }
            onReadyNow()
            reportedReady = true
        }
    }
    val scrim = remember { Animatable(0f) }
    val tunedNow by rememberUpdatedState(ui.tuned)
    val posterNow by rememberUpdatedState(video.posterMode)
    LaunchedEffect(ui.mode) {
        val target = ui.mode
        val from = shown
        val framesBefore = host.video.value.renderedFirstFrames
        if (from == target) {
            scrim.snapTo(0f)
            return@LaunchedEffect
        }
        val crossesFull = (from == ScreenMode.GUIDE && target == ScreenMode.FULL) || (from == ScreenMode.FULL && target == ScreenMode.GUIDE)
        if (!crossesFull) {
            shown = target
            scrim.snapTo(0f)
            return@LaunchedEffect
        }
        val fromStill = holeModeFor(from, tunedNow) == HoleMode.STILL || (from == ScreenMode.GUIDE && posterNow)
        scrim.animateTo(1f, tween(SCRIM_MS, easing = LinearEasing))
        shown = target
        withFrameNanos { }
        withFrameNanos { }
        if (target == ScreenMode.FULL && fromStill && host.playback.value !is PlaybackState.Idle) {
            // H-S10: the re-enabled track's first frame, not the next `Playing` (often equal, so never emitted).
            withTimeoutOrNull(STILL_TO_FULL_MAX_WAIT_MS) { host.video.first { it.renderedFirstFrames != framesBefore } }
        }
        scrim.animateTo(0f, tween(SCRIM_MS, easing = LinearEasing))
    }

    // ---- screen off (§3.4.5): COVERED while off; waking waits for the next rendered first frame under the scrim.
    val screenOff = shown == ScreenMode.FULL && playerScreenOff
    var wasOff by remember { mutableStateOf(false) }
    LaunchedEffect(screenOff) {
        if (screenOff) {
            wasOff = true
            return@LaunchedEffect
        }
        if (!wasOff) return@LaunchedEffect
        wasOff = false
        val framesBefore = host.video.value.renderedFirstFrames
        scrim.snapTo(1f)
        withTimeoutOrNull(STILL_TO_FULL_MAX_WAIT_MS) { host.video.first { it.renderedFirstFrames != framesBefore } }
        scrim.animateTo(0f, tween(SCRIM_MS, easing = LinearEasing))
    }

    // ---- (Sports Hub §6.5, A-S2) a clip on the Sports page: FULL hole, black until the clip's first frame.
    val clipUi = sportsClip.value
    val clipFull = clipHoleFull(shown, clipUi, playback)
    val clipScrim = remember { Animatable(0f) }
    LaunchedEffect(clipFull, clipUi.tuneId) {
        if (!clipFull) {
            clipScrim.snapTo(0f)
            return@LaunchedEffect
        }
        val framesBefore = host.video.value.renderedFirstFrames
        clipScrim.snapTo(1f)
        withTimeoutOrNull(CLIP_BLACK_MAX_WAIT_MS) { host.video.first { it.renderedFirstFrames != framesBefore } }
        clipScrim.animateTo(0f, tween(SCRIM_MS, easing = LinearEasing))
    }

    val holeMode = if (screenOff) HoleMode.COVERED else holeModeFor(shown, ui.tuned, clip = clipFull)
    // The viewport of the last uncovered hole (HIDDEN before there was one, e.g. a first-run Settings). (Sports Hub §6.5,
    // A-S2) Not while the FULL hole comes from a clip: after it the live channel gets back the viewport it had under the page.
    val beneath = remember { arrayOf(Viewport.HIDDEN) }
    if (holeMode != HoleMode.COVERED && !clipFull) beneath[0] = viewportFor(holeMode)
    val viewport = viewportFor(holeMode, screenOff, beneath[0])
    LaunchedEffect(viewport) { host.setViewport(viewport) }
    val sticky = remember { StickyVideo() }
    val placed = sticky.resolve(video, playback, ui.tuned.handoff)
    val rects = remember(holeMode, holeVersion, container, placed.width, placed.height, placed.pixelRatio, placed.aspectMode) {
        geometry.rects(holeMode, placed.width, placed.height, placed.pixelRatio, placed.aspectMode)
    }

    // ---- key sink focus (B1): on every mode change and on resume (the ON_RESUME effect is below, after `editorOpen`)
    val requester = remember { FocusRequester() }
    val sink = remember(host.keyRouter, requester) { host.keyRouter.sinkModifier(requester) }
    LaunchedEffect(ui.mode) { requestSinkFocus(requester) }
    // H-S11: Compose drops the key-ups of keys held while the window loses focus or detaches; end their holds.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { host.keyRouter.onFocusLost() }
    DisposableEffect(host.keyRouter) { onDispose { host.keyRouter.onFocusLost() } }

    // ---- shell events (the guide's and the player's share one toast slot)
    val resources = androidx.compose.ui.platform.LocalResources.current
    val view = LocalView.current
    var toast by remember { mutableStateOf<Pair<Long, String>?>(null) }
    val exit by rememberUpdatedState(onExit)
    val seq = remember { longArrayOf(0L) }
    val onEvent: (ShellEvent) -> Unit = { e ->
        when (e) {
            is ShellEvent.Toast -> {
                val text = toastText(resources, e.kind, e.arg)
                if (toast?.second != text) toast = (++seq[0]) to text
            }
            is ShellEvent.Message -> if (toast?.second != e.text) toast = (++seq[0]) to e.text
            is ShellEvent.Announce -> announce(view, e.text)
            ShellEvent.Exit -> exit()
        }
    }
    LaunchedEffect(host) { host.events.collect { onEvent(it) } }
    // (M5, docs/design/m5-setup-settings.md §3.2) The settings machine the guide composes for SETTINGS. AppRoot is the one
    // place that sees both, so it links the guide's dispatch (FULL → Settings on a route) and shows the settings layer's
    // shell events (toast slot, announcements, exit).
    val settingsMachine = host.machine.settings
    val settingsLink = settingsMachine as? app.thebox.core.settings.state.SettingsShellLink
    DisposableEffect(host.machine, settingsLink) {
        settingsLink?.attachGuide(host.machine::dispatch)
        onDispose { settingsLink?.attachGuide(null) }
    }
    LaunchedEffect(settingsLink) {
        settingsLink?.shellEvents?.collect { e ->
            when (e) {
                is app.thebox.core.settings.state.SettingsShellEvent.Toast -> onEvent(ShellEvent.Message(e.text))
                is app.thebox.core.settings.state.SettingsShellEvent.Announce -> announce(view, e.text)
                app.thebox.core.settings.state.SettingsShellEvent.Exit -> exit()
            }
        }
    }
    // The editor overlay owned Compose focus (S3); when it closes the root key sink takes focus back, as after SEARCH.
    val settingsUiFlow = remember(settingsMachine) { settingsMachine?.ui }
    // U-L6 (code review 2026-10-16): only "is the editor open" recomposes the root, not every settings key.
    val editorOpenFlow = remember(settingsUiFlow) {
        settingsUiFlow?.map { it.editor != null }?.distinctUntilChanged() ?: kotlinx.coroutines.flow.flowOf(false)
    }
    val editorOpen by editorOpenFlow.collectAsState(initial = false)
    // (Phone editor §8.3) Only "is the phone page shown" reaches the root (the chip hides on its own page).
    val phoneRouteFlow = remember(settingsUiFlow) {
        settingsUiFlow?.map { it.route is app.thebox.core.settings.SettingsRoute.PhoneSetup }?.distinctUntilChanged() ?: kotlinx.coroutines.flow.flowOf(false)
    }
    val phoneRoute by phoneRouteFlow.collectAsState(initial = false)
    LaunchedEffect(editorOpen) { if (!editorOpen) requestSinkFocus(requester) }
    // (Settings panel §2.6, S10) The posted expand collector: a route that needs the whole canvas, reached outside a key.
    LaunchedEffect(settingsUiFlow, host.machine) { settingsUiFlow?.let { f -> collectPanelExpands(f, host.machine::dispatch) } }
    // ON_RESUME (B1) re-takes sink focus. U1 (code review 2026-11-09): not in SEARCH, SPORTS or the settings text editor,
    // which are on Compose focus: on the sink they would never see BACK. Compose keeps their focused child across a pause.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val composeFocus = ui.mode == ScreenMode.SEARCH || ui.mode == ScreenMode.SPORTS || ui.mode == ScreenMode.WEATHER || editorOpen
        if (!composeFocus) requestSinkFocus(requester)
    }
    LaunchedEffect(player) { player?.events?.collect { onEvent(it) } }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(TOAST_MS)
            toast = null
        }
    }

    val density = LocalDensity.current.density
    val anchor = remember(ui.overlay) { if (ui.overlay is Overlay.Menu || ui.overlay is Overlay.Sheet) cellAnchor(host, density) else null }
    val ambientShadowHole = if (holeMode == HoleMode.MINI || holeMode == HoleMode.STILL) rects.hole else null
    val toastBottom = toastBottomFor(shown, playerBar)
    // (Settings panel §5.11) The panel sits in the picker box: the reminder card moves beside it.
    val panelShown = shown == ScreenMode.FULL && ui.settingsPanel && settingsMachine != null
    val reminderEnd = reminderEndFor(shown, pickerOpen || panelShown)
    // (Score bug commit 0, docs/design/m6-score-bug.md §4.4, A-B2) What only the root knows: its toast, the reminder card
    // and a modal (the PIN pad, the exit dialog).
    val scoreFacts = app.thebox.core.sports.ScoreBugHostFacts(
        toast = toast != null,
        reminder = ui.reminder != null,
        modal = ui.pin != null || (ui.overlay as? Overlay.Exit)?.dialog == true,
    )

    ProvideShellImageLoader(host.imageLoader) {
        run { // (was the static LocalPlayerArchive provider; U-S5/L-4: GuideScreen passes state.archive itself)
            Box(modifier.fillMaxSize()) {
                // VideoLayer first: on API ≤ 30 its SurfaceView punches the hole with an unclipped drawColor(CLEAR), which
                // would erase anything drawn before it in the frame (see AmbientBackground). The background then paints
                // everything except the video rect.
                videoLayer(rects.video)
                AmbientBackground(host.ambient, rects.video, ambientShadowHole, black = holeMode == HoleMode.FULL || screenOff || bootBlank)
                if (!bootBlank) HoleChrome(rects, holeMode, host.ambient, scrim = { maxOf(scrim.value, clipScrim.value) }, poster = holeMode == HoleMode.MINI && video.posterMode)
                val videoRect = rects.video
                // (Sports Hub §6.5, A-S2) Also for a clip on the Sports page, over its transport bar.
                if (((shown == ScreenMode.FULL && !screenOff) || clipFull) && player != null && videoRect != null) {
                    val barTop = when {
                        clipFull -> CLIP_BAR_TOP * density
                        playerBar == PlayerBar.INFO_OR_SCRUB -> PlayerUi.BAR_T * density
                        playerBar == PlayerBar.QUICK -> PlayerUi.QUICK_T * density
                        else -> null
                    }
                    SubtitleLayer(cues, videoRect, subtitleLiftPx(videoRect, barTop, density)) // U-B2
                }
                Box(Modifier.fillMaxSize().testTag(KEY_SINK_TAG).then(sink)) {
                    // Owner ruling 2026-10-17: nothing but the canvas until the startup decision (no guide flash before FULL).
                    if (bootBlank) Box(Modifier.fillMaxSize().background(app.thebox.ui.theme.DesignTokens.Colors.Canvas).testTag(BOOT_TAG))
                    else when (shown) {
                        ScreenMode.GUIDE -> GuideScreen(
                            state = ui,
                            clock24 = settings.clock24,
                            poster = video.posterMode,
                            anchor = anchor,
                            onHoleMeasured = onHoleMeasured,
                            debugHint = debugHint,
                            scrollDescriptions = settings.scrollDescriptions,
                            grid = grid,
                        )
                        ScreenMode.FULL -> FullScreenHost(ui, player = player, clock24 = settings.clock24, lowEnd = lowEnd, hostFacts = scoreFacts)
                        ScreenMode.SEARCH -> search()
                        // (docs/design/m6-score-bug.md §5.1) The Sports tab: opaque, covers the hole, on Compose focus.
                        // (Sports Hub §6.5) No canvas while a clip shows: the page composes its transparent clip layer.
                        ScreenMode.SPORTS -> Box(
                            Modifier.fillMaxSize().then(if (clipFull) Modifier else Modifier.background(app.thebox.ui.theme.DesignTokens.Colors.Canvas)).testTag(SPORTS_TAG),
                        ) { sports(settings.clock24) }
                        ScreenMode.WEATHER -> Box(Modifier.fillMaxSize().background(app.thebox.ui.theme.DesignTokens.Colors.Canvas).testTag(WEATHER_TAG)) { weather(settings.clock24) }
                        ScreenMode.SETTINGS -> if (settingsMachine != null) {
                            app.thebox.ui.settings.SettingsScreen(settingsMachine, settings.clock24, phone = settingsPhone, channelEditor = settingsEditor)
                        } else {
                            // S11: the settings machine is not attached yet; the guide machine waits. Opaque, covers the hole.
                            Box(Modifier.fillMaxSize().background(app.thebox.ui.theme.DesignTokens.Colors.Canvas).testTag(SETTINGS_TAG))
                        }
                    }
                    // (Settings panel §5.13) Over FULL's overlays, below the reminder card, the PIN pad and the toast. A
                    // key-sink child, never an ancestor of VideoLayer; no layer or clip on this slot (§6).
                    if (panelShown && settingsMachine != null) {
                        Box(Modifier.fillMaxSize().testTag(SETTINGS_PANEL_SLOT_TAG)) {
                            app.thebox.ui.settings.SettingsPanel(settingsMachine, lowEnd)
                        }
                    }
                    // (Phone editor §8.3) Not over full-screen playback (a FULL hole, the sleeping screen, boot) nor on the
                    // phone page; a flat pill, a sibling after HoleChrome (RootTreeRuleTest). (Code review 2026-11-29 nit)
                    // Composed before the reminder card, the update card, the PIN pad and the toast, so a modal draws over it.
                    phoneChip?.invoke(
                        Modifier.align(Alignment.TopEnd).padding(top = 12.dp, end = 64.dp),
                        holeMode == HoleMode.FULL || screenOff || bootBlank,
                        shown == ScreenMode.SETTINGS && phoneRoute,
                    )
                    if (shown == ScreenMode.GUIDE || shown == ScreenMode.FULL) {
                        ui.reminder?.let { ReminderCard(it, Modifier.align(Alignment.BottomEnd).padding(end = reminderEnd.dp, bottom = toastBottom.dp)) }
                    }
                    // M5 commit 0 (docs/design/m5-setup-settings.md §1.3a): the update card in the guide only (S17), the
                    // PIN prompt above every mode (§0.9). Bodies: WP-E, WP-C.
                    if (shown == ScreenMode.GUIDE) ui.update?.let { app.thebox.ui.update.UpdateCard(it) }
                    // U-L5 (code review 2026-10-16): the countdown reads the clock `lockedUntilMs` came from (DebugOverrides).
                    ui.pin?.let { app.thebox.ui.parental.PinPadView(it, nowMs = app.thebox.core.diag.DebugOverrides::nowMs) }
                    toast?.let { (_, text) -> ToastView(text, Modifier.align(Alignment.BottomStart).padding(start = PlayerUi.TOAST_L.dp, bottom = toastBottom.dp)) }
                }
            }
        }
    }
}

/** TalkBack/VoiceView announcement (§3.6.6); the platform call is the only one VoiceView on Fire OS honours. */
@Suppress("DEPRECATION")
private fun announce(view: android.view.View, text: String) = view.announceForAccessibility(text)

private fun requestSinkFocus(requester: FocusRequester) {
    try {
        requester.requestFocus()
    } catch (e: IllegalStateException) {
        // Not attached yet (first frame); the next mode change or ON_RESUME requests again.
    }
}

/** The focused cell in design px (renderer bounds are device px), or null when it is off-screen or unknown. */
private fun cellAnchor(host: ShellHost, density: Float): Rect? {
    val out = FloatArray(4)
    if (!host.focusedCellBounds(out) || density <= 0f) return null
    return Rect(out[0] / density, out[1] / density, out[2] / density, out[3] / density)
}
