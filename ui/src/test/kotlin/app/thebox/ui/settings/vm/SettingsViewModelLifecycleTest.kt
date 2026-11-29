package app.thebox.ui.settings.vm

import app.thebox.core.guide.GuideEvent
import app.thebox.core.input.BoxAction
import app.thebox.core.settings.RowId
import app.thebox.core.settings.RowIntent
import app.thebox.core.settings.SectionId
import app.thebox.core.settings.SettingsRoute
import app.thebox.core.settings.state.PageContext
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M5 code review 2026-10-16 (adopted from the shell reviewer's `ReviewSettingsVmLifecycleTest`): the adapters' lifetime. */
class SettingsViewModelLifecycleTest {
    /** U-S2: a section page closed by the view model while the machine keeps it cached is rebuilt when the cursor returns. */
    @Test
    fun sectionPageRefreshesAfterTheCursorComesBack() {
        val r = SettingsVmRig(firstDataMs = 0)
        r.machine.open(SettingsRoute.Root, fromFull = false)
        r.advance(1_000)
        assertEquals("Main · 2,140 channels", r.shownLabel())
        r.machine.act(GuideEvent.Act(BoxAction.DOWN)); r.advance(500) // sections pane → TV guide
        r.machine.act(GuideEvent.Act(BoxAction.UP)); r.advance(500)   // back to Playlists (cached page shown)
        r.data.value = "Main · Refreshing · reading channels"
        r.advance(2_000)
        assertEquals("provider pages open vs closed: opens=${r.provider.opens} closes=${r.provider.closes}", "Main · Refreshing · reading channels", r.shownLabel())
    }

    /** U-S3: Settings left while the first page is still loading: the provider's page is closed and no page lands after the leave. */
    @Test
    fun leavingWhileThePageLoadsClosesItsSource() {
        val r = SettingsVmRig(firstDataMs = 100, immediatePlaceholder = false)
        r.machine.open(SettingsRoute.Root, fromFull = false)
        r.advance(10)
        r.machine.onLeave()
        r.advance(1_000)
        assertNull("no page published after onLeave: ${r.machine.ui.value.page?.route}", r.machine.ui.value.page)
        assertEquals("every provider page opened is closed (opens=${r.provider.opens})", r.provider.opens, r.provider.closes)
    }

    /** U-S3: a page() call waiting on a slot that is closed returns a placeholder instead of waiting forever. */
    @Test
    fun aWaitingPageCallEndsWhenItsRouteCloses() {
        val r = SettingsVmRig(firstDataMs = 10_000, immediatePlaceholder = false)
        val route = SettingsRoute.Section(SectionId.PLAYLISTS)
        var got: app.thebox.core.settings.PageModel? = null
        r.scope.launch { got = r.source.page(route, PageContext(false, 0)) }
        r.advance(10)
        r.source.closed(route)
        r.advance(10)
        assertTrue("the waiter got a placeholder: $got", got?.placeholder != null)
    }

    /** U-L2: an intent for a provider page the user has left is dropped, not delivered to a page reopened for it. */
    @Test
    fun anIntentForAPageNoLongerShownDoesNotReopenIt() {
        val r = SettingsVmRig(firstDataMs = 0)
        val route = SettingsRoute.AddSource(app.thebox.core.settings.SourceKind.XTREAM)
        r.machine.open(SettingsRoute.Root, fromFull = false)
        r.advance(1_000)
        val opens = r.provider.opens
        r.scope.launch { r.source.onIntent(route, RowIntent.Run(RowId("setup.xtream.connect")), PageContext(false, 0)) }
        r.advance(2_000)
        assertEquals("no page reopened for a route not shown", opens, r.provider.opens)
        assertTrue(r.provider.intents.isEmpty())
    }

    /** Review 2026-11-24 (C-B2): a relock closes the Parental page, back to the page under it; other pages stay. */
    @Test
    fun aRelockLeavesTheParentalPage() {
        val r = SettingsVmRig(firstDataMs = 0)
        val link = r.machine as app.thebox.core.settings.state.SettingsShellLink
        r.machine.open(SettingsRoute.Root, fromFull = false)
        r.advance(100)
        link.push(SettingsRoute.Section(app.thebox.core.settings.SectionId.PARENTAL)); r.advance(100)
        assertEquals(SettingsRoute.Section(app.thebox.core.settings.SectionId.PARENTAL), r.machine.ui.value.route)
        leaveParentalPage(link); r.advance(100)
        assertEquals(SettingsRoute.Root, r.machine.ui.value.route)
        // Not on the Parental page: nothing moves.
        link.push(SettingsRoute.Section(app.thebox.core.settings.SectionId.NETWORK)); r.advance(100)
        leaveParentalPage(link); r.advance(100)
        assertEquals(SettingsRoute.Section(app.thebox.core.settings.SectionId.NETWORK), r.machine.ui.value.route)
    }

    /**
     * Phone editor integration 2026-11-29: the phone paired while the QR screen covered Channels and groups; the section
     * (cached by the machine) must show "Connected" when BACK returns to it, not the value it had before the QR screen.
     */
    @Test
    fun aPageThatChangedWhileCoveredIsRebuiltWhenShownAgain() {
        val section = SettingsRoute.Section(SectionId.CHANNELS)
        var value = "Scan a code"
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val src = object : app.thebox.core.settings.state.SettingsPageSource {
            override fun handles(route: SettingsRoute) = route == section
            override suspend fun page(route: SettingsRoute, ctx: PageContext) = app.thebox.core.settings.PageModel(
                route, "Channels", rows = listOf(app.thebox.core.settings.SettingsRow(RowId("ch.phone"), value, kind = app.thebox.core.settings.RowKind.Info(emptyList()))), version = 1,
            )
            override val changes: kotlinx.coroutines.flow.Flow<Unit> get() = changes
        }
        val r = SettingsVmRig(firstDataMs = 0, extra = listOf(src))
        val link = r.machine as app.thebox.core.settings.state.SettingsShellLink
        r.machine.open(SettingsRoute.Root, fromFull = false)
        r.advance(100)
        link.push(section); r.advance(500)
        assertEquals("Scan a code", r.machine.ui.value.page?.rows?.firstOrNull()?.label)
        link.push(SettingsRoute.PhoneSetup(purpose = app.thebox.core.settings.PhonePurpose.CHANNEL_EDITOR)); r.advance(500)
        value = "Connected · 10.0.2.16"
        changes.tryEmit(Unit); r.advance(500)
        link.pop(); r.advance(500)
        assertEquals(section, r.machine.ui.value.page?.route)
        assertEquals("Connected · 10.0.2.16", r.machine.ui.value.page?.rows?.firstOrNull()?.label)
    }
}
