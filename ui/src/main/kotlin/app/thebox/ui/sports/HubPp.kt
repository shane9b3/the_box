package app.thebox.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.thebox.core.sports.GamePhase
import app.thebox.core.sports.GameSnapshot
import app.thebox.core.sports.PeriodKind
import app.thebox.core.sports.Side
import app.thebox.core.sports.Sport
import app.thebox.core.sports.sport
import app.thebox.ui.R
import app.thebox.ui.guide.screen.GuideUi
import app.thebox.ui.guide.screen.Line

/**
 * (Owner request 2026-11-28) The Sports Hub's power-play chip: a yellow rounded square with "PP" beside the team that has
 * the man advantage, on the score card's team row and in the panel's stats header.
 *
 * [side] is the snapshot's own power play under the score bug's gate (`ScoreBugMachine.gatedPp`): a hockey game that is
 * LIVE or in an INTERMISSION (a penalty carried over the break) and not in the shootout. No feed state = no chip: the NHL
 * board carries it for every game; a CHL board game does not (the league's scores list has no penalties, and the
 * once-a-minute game summary is too old to call a two-minute penalty), so the chip never guesses there.
 */
internal object HubPp {
    /** The chip's horizontal padding and its gap to the neighbour it sits beside, in design px. */
    const val PAD = 8
    const val GAP = 8
    const val TEXT_PX = 22
    /** The most the card's name column gives up to make room for the chip; past this the chip is not drawn. */
    const val NAME_GIVE_MAX = 56
    /** The least room kept between the name column and the chip. */
    const val NAME_GAP = 4

    val Fill = Color(0xFFFFD60A)
    val Ink = Color(0xFF1A1400)

    fun side(g: GameSnapshot): Side? {
        if (g.id.league.sport != Sport.HOCKEY) return null
        if (g.phase != GamePhase.LIVE && g.phase != GamePhase.INTERMISSION) return null
        if (g.periodKind == PeriodKind.SO) return null
        return g.powerPlay?.side
    }

    /**
     * The card row's room for the chip, in px: [freePx] is what the row has left beside the logo, the name column and the
     * score's own width; [chipPx] the chip with its gap. Returns how much the name column gives up (0 when the chip fits
     * as is), or null when it would have to give more than [maxGivePx]: no chip.
     */
    fun nameGive(freePx: Float, chipPx: Float, maxGivePx: Float): Float? {
        val short = chipPx - freePx
        return if (short <= 0f) 0f else if (short <= maxGivePx) short else null
    }
}

/** The chip itself: 22 px bold "PP" in dark ink on yellow, radius 8. */
@Composable
internal fun PpChip(modifier: Modifier = Modifier) {
    Box(
        modifier.background(HubPp.Fill, RoundedCornerShape(8.dp)).padding(horizontal = HubPp.PAD.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) { Line(stringResource(R.string.sports_hub_chip_pp), GuideUi.sans(HubPp.TEXT_PX, FontWeight.Bold, HubPp.Ink)) }
}
