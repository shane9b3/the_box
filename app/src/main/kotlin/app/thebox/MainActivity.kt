package app.thebox

import android.os.Bundle
import androidx.core.view.OneShotPreDrawListener
import app.thebox.data.di.StartupGate
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.lifecycleScope
import app.thebox.core.guide.GuideRenderer
import app.thebox.player.api.PlaybackController
import app.thebox.player.engine.WindowDisplayModeBinder
import app.thebox.ui.guide.grid.GuideGridHost
import app.thebox.ui.guide.grid.GuideTrim
import app.thebox.ui.full.vm.PlayerViewModel
import app.thebox.ui.guide.vm.GuideViewModel
import app.thebox.ui.root.AppRoot
import app.thebox.ui.search.SearchScreen
import app.thebox.ui.search.SearchViewModel
import app.thebox.ui.theme.BoxTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The one activity (docs/design/m3-guide.md §1.4, §3.13.1, §3.16.1): keeps M2's screen-on and API < 31 display-mode
 * wiring, and hosts [AppRoot] with the guide view model as
 * its [app.thebox.ui.root.ShellHost] (and the player view model attached to it, M4 §3.10.1). View models come from the activity's Hilt default factory (`by viewModels()`), so
 * no `hilt-navigation-compose` is needed. The Search screen's effects go to the guide view model (B7, §2.13 item 7);
 * `onTrimMemory` goes to [GuideTrim] (§4.7, §2.13 item 6).
 *
 * (M3 code review 2026-10-14, O-7) Startup order: the guide view model first (its feeds and the startup tune are the
 * first frame's content), then the composition; after the first frame has drawn, the [StartupGate] opens (reminders)
 * and `controller.prewarm()` runs (a no-op when the composition's `VideoLayer` already built the engine).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var controller: PlaybackController
    @Inject lateinit var renderer: GuideRenderer
    @Inject lateinit var guideTrim: GuideTrim
    @Inject lateinit var startupGate: StartupGate
    @Inject lateinit var documentPicker: app.thebox.core.settings.tree.DocumentPicker

    private val guide: GuideViewModel by viewModels()
    private val player: PlayerViewModel by viewModels()
    private val search: SearchViewModel by viewModels()
    private val sportsVm: app.thebox.ui.sports.SportsViewModel by viewModels()
    private val weatherVm: app.thebox.ui.weather.WeatherViewModel by viewModels()
    private val settings: app.thebox.ui.settings.vm.SettingsViewModel by viewModels()
    private val phone: app.thebox.ui.backup.PhoneSetupViewModel by viewModels()
    /** (M6, docs/design/m6-channel-editor.md §3.2) The channel editor page; internal for the on-device suite. */
    internal val channelEditor: app.thebox.ui.editor.ChannelEditorViewModel by viewModels()

    /** (M5 integration) WP-D's SAF requests (backup to / restore from a file) and WP-B's M3U file pick. */
    // (Review 2026-11-24, Low 5) Both pending picks are held for the process, not the activity: the system may destroy
    // the activity while the document picker is in front, and the result is delivered to the new instance. A field of
    // the old instance lost the request id (the backup page waited for ever) and the route (the picked M3U file was
    // dropped). After a process death nothing is waiting for either, so neither needs the saved-state bundle.
    private var backupRequestId: Long
        get() = pendingBackupRequestId
        set(value) { pendingBackupRequestId = value }
    private val backupDocument = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        documentPicker.picked(backupRequestId, app.thebox.ui.backup.BackupDocuments.resultUri(r.resultCode, r.data))
    }
    private var m3uRoute: app.thebox.core.settings.SettingsRoute?
        get() = pendingM3uRoute
        set(value) { pendingM3uRoute = value }
    private val m3uDocument = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        val route = m3uRoute ?: return@registerForActivityResult
        m3uRoute = null
        val uri = r.data?.data?.takeIf { r.resultCode == RESULT_OK }
        var name: String? = null
        if (uri != null) {
            // The import reads the document later (and on every refresh): keep the read grant.
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            name = runCatching {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
        }
        settings.setupPages?.filePicked(route, uri?.toString(), name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // M2 §3.10.6 / §3.9.2: screen-on while playing, API < 31 AFR mode on this window.
        WindowDisplayModeBinder(controller).bind(this)

        val host = guide // creates the view model and its feeds (§3.16.1)
        // (M4, docs/design/m4-player-ux.md §1.7 item 10, §3.10.1, S9) The player view model and its machine exist, and
        // the guide machine delegates FULL to it, before the startup tune: no FULL state runs without the player machine.
        host.attachPlayer(player)
        // (M5 commit 0, docs/design/m5-setup-settings.md §2.13, S11) The settings machine SETTINGS delegates to; attached
        // before startup, which waits for it (bounded) before the first-run decision.
        host.attachSettings(settings.machine)
        wireSettingsPages()
        // (Phone editor §5.6, review B5) Home, standby and HDMI-off end every phone session at once, a paired editor too.
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) phone.onActivityStop()
        })
        // M2 §3.10.6 / §3.9.2: screen-on while playing.
        // (M5 integration, S4) Also while the phone page or the import progress is open (the screen saver would end them).
        val settingsKeepOn = kotlinx.coroutines.flow.combine(
            settings.machine.ui.map { u -> u.route is app.thebox.core.settings.SettingsRoute.PhoneSetup || u.route is app.thebox.core.settings.SettingsRoute.ImportProgress },
            // (Phone editor N10) Also while a phone is editing: the screen saver would end the watching, and the session is at most 4 h.
            phone.editorLive,
        ) { a, b -> a || b }
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(controller.keepScreenOn, settingsKeepOn) { a, b -> a || b }.distinctUntilChanged().collect {
                if (it) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        player.runTicker(lifecycle)
        host.startup()
        lifecycleScope.launch { search.effects.collect { host.onSearchEffect(it) } }
        // (Sports Hub commit 0, docs/design/m6-sports-hub.md §4.1, A-S6) Tune / catch-up / clip resume from the Sports page.
        lifecycleScope.launch { sportsVm.effects.collect { host.onSportsEffect(it) } }
        setContent {
            BoxTheme {
                AppRoot(
                    host = host,
                    onExit = ::finish,
                    onReady = ::reportFullyDrawn,
                    debugHint = BuildConfig.DEBUG,
                    search = { SearchScreen(search, onIdleChanged = { idle -> host.searchFieldIdle = idle }) },
                    // The "idle" flag is the router's BACK gate in SEARCH and SPORTS alike (SportsScreen: no choice list open).
                    sports = { clock24 -> app.thebox.ui.sports.SportsScreen(sportsVm, clock24, onBackFreeChanged = { free -> host.searchFieldIdle = free }) },
                    // (Sports Hub commit 0, §6.5) The clip layer's state: SPORTS + a clip → a FULL hole (WP-5).
                    sportsClip = sportsVm.clipUi.collectAsState(),
                    weather = { clock24 -> app.thebox.ui.weather.WeatherScreen(weatherVm, clock24, onBackFreeChanged = { free -> host.searchFieldIdle = free }) },
                    settingsPhone = { route -> app.thebox.ui.backup.PhoneSetupHost(phone, route.purpose, browse = route.browse, playlistId = route.playlistId) },
                    // (Phone editor §8.3) The "Phone editing" chip: its own flow, a flat sibling of the video surface.
                    phoneChip = { m, holeFull, phoneRoute -> app.thebox.ui.setup.PhoneEditorChip(phone.editorChip, holeFull, phoneRoute, m) },
                    settingsEditor = { route -> app.thebox.ui.editor.ChannelEditorHost(channelEditor, route) },
                    grid = { modifier -> GuideGridHost(host.machine, renderer, modifier) },
                )
            }
        }
        val decor = window.decorView
        OneShotPreDrawListener.add(decor) {
            // Runs after the first frame's draw pass (posted from its pre-draw).
            decor.post {
                firstFrameAtElapsedMs = android.os.SystemClock.elapsedRealtime()
                startupGate.open()
                controller.prewarm()
                // (Stacked fix pass, review U N11) The Stacked bar's italic into the font cache, off the main thread.
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Default) { app.thebox.ui.sports.StackedFonts.preload(this@MainActivity) }
            }
        }
    }

    /**
     * (M5 integration, docs/design/m5-setup-settings.md §1.5a, §1.7a) The activity-owned parts of the settings pages:
     * the phone page's keys (WP-D `PhoneScreenModel` through [PhoneSetupViewModel]), the channel editor's keys and shell
     * seams (M6), WP-D's document requests and WP-B's M3U file picker.
     */
    private fun wireSettingsPages() {
        val link = settings.machine as? app.thebox.core.settings.state.SettingsShellLink
        // (M6, m6-channel-editor §3.2) The editor uses the settings machine's text editor, number pad and PIN seams.
        channelEditor.attach(link)
        link?.keyHandler = handler@{ route, act ->
            // (M6, m6-channel-editor §2.4, §3.2) The editor page's keys go to its machine; false (BACK at the bottom of
            // its ladder) lets the settings machine pop the page. OPEN_GUIDE and EXIT never get here.
            if (route is app.thebox.core.settings.SettingsRoute.ChannelEditor) return@handler channelEditor.act(act)
            if (route !is app.thebox.core.settings.SettingsRoute.PhoneSetup) return@handler false
            val now = System.currentTimeMillis()
            val hint = app.thebox.core.setup.lan.PhoneScreenModel.showIsolationHint(phone.server.value, phone.shownAtMs, now)
            val typeOnTv = app.thebox.core.setup.lan.PhoneScreenModel.showTypeOnTv(hint, phone.vpn, route.purpose)
            // (Phone editor §8.2, B1) A connected editor screen has its own two buttons and keeps the session on BACK.
            val editorPaired = route.purpose == app.thebox.core.settings.PhonePurpose.CHANNEL_EDITOR && phone.editorLive.value
            when (phone.act(act.action, typeOnTv, editorPaired)) {
                app.thebox.core.setup.lan.PhoneScreenEffect.TYPE_ON_TV -> {
                    link.replace(app.thebox.core.settings.SettingsRoute.AddSource(kind = null, firstRun = route.firstRun))
                    true
                }
                // BACK: the session stopped; the machine pops the page as usual.
                app.thebox.core.setup.lan.PhoneScreenEffect.LEAVE -> false
                // (Phone editor §8.2, B1) BACK on the connected screen: the session stays; the machine pops the page.
                app.thebox.core.setup.lan.PhoneScreenEffect.LEAVE_KEEP -> false
                app.thebox.core.setup.lan.PhoneScreenEffect.KEEP_WATCHING -> { link.leaveToGuide(); true }
                // The view model has already stopped the editor (the one graceful stop, B5).
                app.thebox.core.setup.lan.PhoneScreenEffect.STOP_EDITOR -> {
                    link.pop()
                    android.widget.Toast.makeText(this, app.thebox.ui.R.string.phone_editor_stopped, android.widget.Toast.LENGTH_SHORT).show()
                    true
                }
                null -> act.action != app.thebox.core.input.BoxAction.BACK
            }
        }
        lifecycleScope.launch {
            documentPicker.requests.collect { req ->
                if (req == null || req.id == backupRequestId) return@collect
                backupRequestId = req.id
                try {
                    backupDocument.launch(app.thebox.ui.backup.BackupDocuments.intentFor(req))
                } catch (e: android.content.ActivityNotFoundException) {
                    documentPicker.picked(req.id, null)
                }
            }
        }
        lifecycleScope.launch {
            settings.setupPages?.pickRequests?.collect { route ->
                m3uRoute = route
                val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("*/*")
                try {
                    m3uDocument.launch(intent)
                } catch (e: android.content.ActivityNotFoundException) {
                    m3uRoute = null
                    settings.setupPages?.filePicked(route, null, null)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        guideTrim.onTrimMemory(level)
    }

    companion object {
        /** `elapsedRealtime` just after the latest instance's first frame drew (I-1 measures from it). */
        @Volatile var firstFrameAtElapsedMs: Long = 0L
            private set
        /** The document-picker requests in flight (see the fields of the same names). Main thread only. */
        private var pendingBackupRequestId = 0L
        private var pendingM3uRoute: app.thebox.core.settings.SettingsRoute? = null
    }
}
