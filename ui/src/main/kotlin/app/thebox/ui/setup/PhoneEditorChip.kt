package app.thebox.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.thebox.ui.R
import app.thebox.ui.guide.screen.GuideUi
import app.thebox.ui.guide.screen.Line
import app.thebox.ui.theme.DesignTokens
import kotlinx.coroutines.flow.StateFlow

const val PHONE_EDITOR_CHIP_TAG = "phone_editor_chip"

/**
 * (Phone editor §8.3, review S4) What the chip needs of a phone editing session: [live] (paired, CHANNEL_EDITOR). The view
 * model emits it through `distinctUntilChanged`, so neither the ticking request clock of the server state nor each phone
 * write (code review 2026-11-29 nit: the chip shows no write time since the FULL-window cut) reaches the root.
 */
data class EditorChip(val live: Boolean)

/**
 * The "Phone editing" chip (docs/design/m6-phone-editor.md §8.3), design px on the 1920 canvas: top 12, right 64, 36 high,
 * a flat solid pill (`#0A0D13` at .88, a 1 px white .14 border, a 10 px accent dot, sans 20/600). Flat on purpose: no
 * blur, shadow or `graphicsLayer`, and it is a sibling of the video surface, never an ancestor. It is not drawn while the
 * video hole is full screen ([holeFull]) or on the phone page itself ([phoneRoute]). It collects [chip] inside itself, so
 * the root does not recompose per emission (S4).
 */
@Composable
fun PhoneEditorChip(chip: StateFlow<EditorChip?>, holeFull: Boolean, phoneRoute: Boolean, modifier: Modifier = Modifier) {
    val c by chip.collectAsState()
    if (c?.live != true || holeFull || phoneRoute) return
    Row(
        modifier.height(36.dp)
            .background(Color(0xE00A0D13), RoundedCornerShape(DesignTokens.Radii.Pill))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(DesignTokens.Radii.Pill))
            .padding(horizontal = 16.dp).testTag(PHONE_EDITOR_CHIP_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(GuideUi.Accent, CircleShape))
        Box(Modifier.size(10.dp))
        Line(stringResource(R.string.phone_editor_chip), GuideUi.sans(20, FontWeight.SemiBold))
    }
}
