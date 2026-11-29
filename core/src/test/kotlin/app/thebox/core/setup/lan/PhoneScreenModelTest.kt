package app.thebox.core.setup.lan

import app.thebox.core.input.BoxAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The connected CHANNEL_EDITOR screen's keys (docs/design/m6-phone-editor.md §8.2, review B1). */
class PhoneScreenModelTest {
    private val s0 = PhoneScreenState()

    @Test
    fun backWhilePairedKeepsTheSession() {
        assertEquals(PhoneScreenEffect.LEAVE_KEEP, PhoneScreenModel.act(s0, BoxAction.BACK, false, editorPaired = true).second)
    }

    @Test
    fun focusMovesBetweenKeepWatchingAndStopAndOkRunsTheFocusedOne() {
        val (s1, e1) = PhoneScreenModel.act(s0, BoxAction.SELECT, false, editorPaired = true)
        assertEquals(PhoneScreenEffect.KEEP_WATCHING, e1)
        val (down, _) = PhoneScreenModel.act(s1, BoxAction.DOWN, false, editorPaired = true)
        assertEquals(1, down.editorFocus)
        assertEquals(PhoneScreenEffect.STOP_EDITOR, PhoneScreenModel.act(down, BoxAction.SELECT, false, editorPaired = true).second)
        val (up, _) = PhoneScreenModel.act(down, BoxAction.UP, false, editorPaired = true)
        assertEquals(0, up.editorFocus)
    }

    @Test
    fun largeViewAndTypeOnTvAreInertWhilePaired() {
        val (s, e) = PhoneScreenModel.act(s0.copy(typeOnTvFocused = true), BoxAction.DOWN, typeOnTvShown = true, editorPaired = true)
        assertEquals(false, s.typeOnTvFocused)
        assertNull(e)
        assertEquals(false, PhoneScreenModel.act(s0, BoxAction.SELECT, true, editorPaired = true).first.large)
    }

    @Test
    fun unpairedKeysAreUnchanged() {
        assertEquals(PhoneScreenEffect.LEAVE, PhoneScreenModel.act(s0, BoxAction.BACK, false).second)
        assertEquals(true, PhoneScreenModel.act(s0, BoxAction.SELECT, false).first.large)
        assertEquals(PhoneScreenEffect.LEAVE, PhoneScreenModel.act(s0, BoxAction.BACK, false, editorPaired = false).second)
    }
}
