package app.thebox.ui.setup

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import app.thebox.ui.theme.BoxTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The "Phone editing" chip (docs/design/m6-phone-editor.md §8.3): drawn only while live, never over full-screen playback or its own page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-xhdpi")
class PhoneEditorChipTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(chip: EditorChip?, holeFull: Boolean = false, phoneRoute: Boolean = false): MutableStateFlow<EditorChip?> {
        val flow = MutableStateFlow(chip)
        rule.setContent { BoxTheme { PhoneEditorChip(flow, holeFull, phoneRoute) } }
        rule.waitForIdle()
        return flow
    }

    @Test fun drawnWhileLive() {
        show(EditorChip(live = true))
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertIsDisplayed()
    }

    @Test fun notDrawnWithoutASession() {
        show(null)
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertDoesNotExist()
    }

    @Test fun notDrawnOverFullScreenPlayback() {
        show(EditorChip(live = true), holeFull = true)
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertDoesNotExist()
    }

    @Test fun notDrawnOnThePhoneRoute() {
        show(EditorChip(live = true), phoneRoute = true)
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertDoesNotExist()
    }

    @Test fun followsTheFlow() {
        val flow = show(EditorChip(live = true))
        flow.value = null
        rule.waitForIdle()
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertDoesNotExist()
        flow.value = EditorChip(live = true, lastPhoneWriteAtMs = 5L)
        rule.waitForIdle()
        rule.onNodeWithTag(PHONE_EDITOR_CHIP_TAG).assertIsDisplayed()
    }
}
