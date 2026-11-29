package app.thebox.ui.backup

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import app.thebox.core.input.BoxAction
import app.thebox.core.settings.PhonePurpose
import app.thebox.core.settings.tree.PhoneBackupFlow
import app.thebox.core.setup.fakes.FakePhoneLink
import app.thebox.core.setup.lan.LanAddressFinder
import app.thebox.core.setup.lan.LanFailure
import app.thebox.core.setup.lan.LanServerState
import app.thebox.core.setup.lan.PhoneScreenEffect
import app.thebox.core.setup.lan.ServerPhase
import app.thebox.ui.theme.BoxTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** U-S7 (M5 code review 2026-10-16, Blocker; adopted from the shell reviewer's `phoneServerStopsOnStop`): §3.5.2 lifetime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w960dp-h540dp-xhdpi")
class PhoneSetupHostTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun vm(phone: FakePhoneLink) = PhoneSetupViewModel(
        phone,
        object : PhoneBackupFlow { override fun attach(purpose: PhonePurpose) = Unit; override fun detach() = Unit },
        object : LanAddressFinder { override fun find() = "192.168.1.20"; override fun vpnActive() = false },
    )

    /** "Lifetime … stops … on app stop (ON_STOP)", and opens again (a fresh code) on ON_START. */
    @Test
    fun phoneServerStopsOnStop() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        rule.setContent { BoxTheme { PhoneSetupHost(vm, PhonePurpose.SETUP, clock = { 0L }) } }
        rule.waitForIdle()
        assertEquals(listOf(PhonePurpose.SETUP), phone.started)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // Home, standby, HDMI off
        rule.waitForIdle()
        assertTrue("the LAN server still runs after ON_STOP (stops=${phone.stops}, state=${phone.state.value.phase})", phone.stops >= 1)
        assertEquals(ServerPhase.CLOSED, phone.state.value.phase)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals("ON_START opens the server again (new code)", listOf(PhonePurpose.SETUP, PhonePurpose.SETUP), phone.started)
    }

    // ---- (Phone editor §5.6, §8.2, review B1, B5) a paired CHANNEL_EDITOR session outlives its screen

    private fun showEditor(vm: PhoneSetupViewModel, shown: () -> Boolean) =
        rule.setContent { BoxTheme { if (shown()) PhoneSetupHost(vm, PhonePurpose.CHANNEL_EDITOR, clock = { 0L }, playlistId = 7L) } }

    @Test
    fun pairedEditorSessionSurvivesLeavingTheScreen() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        var shown by mutableStateOf(true)
        showEditor(vm) { shown }
        rule.waitForIdle()
        assertEquals(listOf(PhonePurpose.CHANNEL_EDITOR), phone.started)
        assertEquals("the page opens on the playlist the row chose", 7L, phone.contexts.single()?.playlistId)
        phone.pair()
        rule.waitForIdle()
        assertTrue(vm.editorLive.value)
        shown = false // Keep watching / BACK pops the page
        rule.waitForIdle()
        assertEquals("a paired editor stays up", 0, phone.stops)
        assertEquals(ServerPhase.PAIRED, phone.state.value.phase)
        assertTrue(vm.editorChip.value!!.live)
    }

    @Test
    fun unpairedEditorSessionStopsWhenTheScreenLeaves() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        var shown by mutableStateOf(true)
        showEditor(vm) { shown }
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        assertEquals(1, phone.stops)
        assertEquals(ServerPhase.CLOSED, phone.state.value.phase)
    }

    @Test
    fun backWhilePairedKeepsTheSession() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        showEditor(vm) { true }
        rule.waitForIdle()
        phone.pair()
        rule.waitForIdle()
        assertEquals(PhoneScreenEffect.LEAVE_KEEP, vm.act(BoxAction.BACK, false, editorPaired = true))
        assertEquals(0, phone.stops)
        assertEquals(ServerPhase.PAIRED, phone.state.value.phase)
    }

    @Test
    fun activityStopEndsAPairedEditorAtOnce() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        showEditor(vm) { true }
        rule.waitForIdle()
        phone.pair()
        rule.waitForIdle()
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // Home, standby, HDMI off
        rule.waitForIdle()
        assertTrue(phone.stops >= 1)
        assertEquals("ON_STOP is not graceful", 0, phone.gracefulStops)
        assertEquals(ServerPhase.CLOSED, phone.state.value.phase)
        vm.onActivityStop() // MainActivity's observer: idempotent
    }

    @Test
    fun onlyTheTvStopButtonIsGracefulAndHidesTheChipAtOnce() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        showEditor(vm) { true }
        rule.waitForIdle()
        phone.pair()
        rule.waitForIdle()
        assertEquals(PhoneScreenEffect.KEEP_WATCHING, vm.act(BoxAction.SELECT, false, editorPaired = true))
        assertEquals(0, phone.gracefulStops)
        vm.act(BoxAction.DOWN, false, editorPaired = true)
        assertEquals(PhoneScreenEffect.STOP_EDITOR, vm.act(BoxAction.SELECT, false, editorPaired = true))
        assertEquals(1, phone.gracefulStops)
        rule.waitForIdle()
        assertFalse(vm.editorLive.value)
        assertNull(vm.editorChip.value)
    }

    @Test
    fun reenteringAfterTheSessionFailedStartsAgain() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        var shown by mutableStateOf(true)
        showEditor(vm) { shown }
        rule.waitForIdle()
        phone.pair()
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        phone.state.value = LanServerState(ServerPhase.FAILED, failure = LanFailure.EXPIRED, purpose = PhonePurpose.CHANNEL_EDITOR)
        rule.waitForIdle()
        assertNull("a failed session is not live", vm.editorChip.value)
        shown = true
        rule.waitForIdle()
        assertEquals(listOf(PhonePurpose.CHANNEL_EDITOR, PhonePurpose.CHANNEL_EDITOR), phone.started)
        assertEquals(ServerPhase.WAITING, phone.state.value.phase)
    }

    @Test
    fun reopeningWhileLiveDoesNotRestartForAnotherPlaylist() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 7L)
        phone.pair()
        vm.leaveScreen()
        vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 9L)
        assertEquals(1, phone.started.size)
        assertEquals(0, phone.stops)
    }

    @Test
    fun otherPurposesStopWhenLeft() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        vm.open(PhonePurpose.SETUP, 0L)
        phone.pair()
        vm.leaveScreen()
        assertEquals(1, phone.stops)
    }
}
