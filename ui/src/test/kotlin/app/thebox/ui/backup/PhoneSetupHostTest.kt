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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

    /** (Code review 2026-11-29 K12, S15) Records the backup plumbing the view model attaches. */
    private class RecordingBackupFlow : PhoneBackupFlow {
        val attached = ArrayList<PhonePurpose>()
        var detaches = 0
        override fun attach(purpose: PhonePurpose) { attached += purpose }
        override fun detach() { detaches++ }
    }

    private fun vm(phone: FakePhoneLink, backup: PhoneBackupFlow = RecordingBackupFlow()) = PhoneSetupViewModel(
        phone,
        backup,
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

    // ---- (Code review 2026-11-29) K11: MainActivity's key wiring; K12: S4 and S15 regressions

    /** K11 (B1): the host's key path computes "paired" itself; BACK on a connected editor keeps the session. */
    @Test
    fun theHostKeyPathKeepsAPairedEditorOnBack() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        showEditor(vm) { true }
        rule.waitForIdle()
        phone.pair()
        rule.waitForIdle()
        val effect = vm.key(BoxAction.BACK, false, PhonePurpose.CHANNEL_EDITOR)
        assertEquals(PhoneScreenEffect.LEAVE_KEEP, effect)
        assertFalse("the settings machine pops the page", PhoneSetupViewModel.handled(effect, BoxAction.BACK))
        assertEquals("a paired editor stays up", 0, phone.stops)
        assertEquals(ServerPhase.PAIRED, phone.state.value.phase)
        assertTrue(vm.editorLive.value)
    }

    @Test
    fun theHostKeyPathStopsAnUnpairedEditorOnBack() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        showEditor(vm) { true }
        rule.waitForIdle()
        val effect = vm.key(BoxAction.BACK, false, PhonePurpose.CHANNEL_EDITOR)
        assertEquals(PhoneScreenEffect.LEAVE, effect)
        assertFalse(PhoneSetupViewModel.handled(effect, BoxAction.BACK))
        assertEquals(1, phone.stops)
    }

    @Test
    fun handledMapsEveryEffect() {
        assertTrue(PhoneSetupViewModel.handled(PhoneScreenEffect.TYPE_ON_TV, BoxAction.SELECT))
        assertTrue(PhoneSetupViewModel.handled(PhoneScreenEffect.KEEP_WATCHING, BoxAction.SELECT))
        assertTrue(PhoneSetupViewModel.handled(PhoneScreenEffect.STOP_EDITOR, BoxAction.SELECT))
        assertFalse(PhoneSetupViewModel.handled(PhoneScreenEffect.LEAVE, BoxAction.BACK))
        assertFalse(PhoneSetupViewModel.handled(PhoneScreenEffect.LEAVE_KEEP, BoxAction.BACK))
        assertFalse(PhoneSetupViewModel.handled(null, BoxAction.BACK))
        assertTrue(PhoneSetupViewModel.handled(null, BoxAction.DOWN))
    }

    /** K12 / S4: ten polls (request clock, deadline) and a phone write emit nothing on the chip and live flows. */
    @Test
    fun theChipAndLiveFlowsEmitOnlyOnRealChanges() {
        val phone = FakePhoneLink()
        val vm = vm(phone)
        val chips = ArrayList<app.thebox.ui.setup.EditorChip?>()
        val lives = ArrayList<Boolean>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        scope.launch { vm.editorChip.collect { chips += it } }
        scope.launch { vm.editorLive.collect { lives += it } }
        try {
            vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 7L)
            phone.pair()
            rule.waitForIdle()
            repeat(10) { i ->
                phone.state.value = phone.state.value.copy(lastRequestAtMs = 1_000L * (i + 1), expiresAtMs = 90_000L + i)
                rule.waitForIdle()
            }
            phone.state.value = phone.state.value.copy(phoneWrites = 1, lastPhoneWriteAtMs = 12_345L)
            rule.waitForIdle()
            assertEquals(listOf(null, app.thebox.ui.setup.EditorChip(live = true)), chips)
            assertEquals(listOf(false, true), lives)
        } finally {
            scope.cancel()
        }
    }

    /** K12 / S15: an editor session attaches no backup plumbing (a backup purpose still does). */
    @Test
    fun anEditorSessionAttachesNoBackupPlumbing() {
        val phone = FakePhoneLink()
        val backup = RecordingBackupFlow()
        val vm = vm(phone, backup)
        vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 7L)
        phone.pair()
        vm.leaveScreen()
        vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 7L)
        assertEquals(emptyList<PhonePurpose>(), backup.attached)
        vm.close()
        vm.open(PhonePurpose.BACKUP_DOWNLOAD, 0L)
        assertEquals("the recorder works", listOf(PhonePurpose.BACKUP_DOWNLOAD), backup.attached)
        vm.close()
        vm.open(PhonePurpose.CHANNEL_EDITOR, 0L, playlistId = 7L)
        assertEquals("still nothing for the editor", listOf(PhonePurpose.BACKUP_DOWNLOAD), backup.attached)
    }
}
