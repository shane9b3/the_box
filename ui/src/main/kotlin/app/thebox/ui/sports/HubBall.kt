package app.thebox.ui.sports

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import app.thebox.core.sports.FieldPos
import app.thebox.core.sports.GamePhase
import app.thebox.core.sports.GameSnapshot
import app.thebox.core.sports.LeagueDetail
import app.thebox.core.sports.NflPlay
import app.thebox.core.sports.Side
import app.thebox.ui.guide.screen.GuideUi
import app.thebox.ui.guide.screen.Line

/**
 * (Owner request 2026-11-28) Football on the Sports Hub's game cards:
 * - a yellow football beside the team with the ball, where hockey's PP chip sits (just left of the score);
 * - in the bottom row, right of the status pill, a red field line with a tick every ten yards, a red football where the
 *   ball is and the spot under it ("BUF 49", "50" at midfield).
 *
 * Both come from the board snapshot's own `LeagueDetail.Nfl` and only while the game is LIVE: [possession] is the feed's
 * (ESPN omits it after a kick-off, so the icon is then absent, never guessed); [field] needs a down or a kick-off with a
 * spot. The line runs from the away team's goal line (left, the top team) to the home team's (right).
 */
internal object HubBall {
    /** The possession icon, design px. */
    const val ICON_W = 34
    const val ICON_H = 20
    /** The field strip: the ball, the line's band and the least width worth drawing. */
    const val FIELD_BALL_W = 24
    const val FIELD_BALL_H = 14
    const val FIELD_BAND_H = 16
    const val FIELD_MIN_W = 120
    const val LABEL_PX = 22

    val Yellow = HubPp.Fill
    val Red = GuideUi.Live

    /** Where the ball is: [fraction] 0 = the away goal line, 1 = the home goal line; [label] "BUF 49" or "50". */
    data class FieldMark(val fraction: Float, val label: String)

    fun possession(g: GameSnapshot): Side? {
        if (g.phase != GamePhase.LIVE) return null
        return (g.detail as? LeagueDetail.Nfl)?.possession
    }

    fun field(g: GameSnapshot): FieldMark? {
        if (g.phase != GamePhase.LIVE) return null
        val pos: FieldPos = when (val p = (g.detail as? LeagueDetail.Nfl)?.play) {
            is NflPlay.Down -> p.field
            is NflPlay.Kickoff -> p.field
            else -> null
        } ?: return null
        val yard = pos.yard.coerceIn(1, 50)
        return when (pos.territory) {
            Side.AWAY -> FieldMark(yard / 100f, "${g.away.abbrev} $yard")
            Side.HOME -> FieldMark((100 - yard) / 100f, "${g.home.abbrev} $yard")
            null -> FieldMark(0.5f, "50")
        }
    }

    /** The label's left edge: centred under the ball at [ballX], kept inside `0..width`. */
    fun labelX(ballX: Float, labelW: Float, width: Float): Float = (ballX - labelW / 2f).coerceIn(0f, (width - labelW).coerceAtLeast(0f))

    /** A football filling [size] at [topLeft]: two arcs meeting in points, with a lace line and three cross stitches in [lace]. */
    fun DrawScope.football(topLeft: Offset, size: Size, color: Color, lace: Color) {
        translate(topLeft.x, topLeft.y) {
            val w = size.width
            val h = size.height
            val body = Path().apply {
                moveTo(0f, h / 2f)
                quadraticTo(w / 2f, -h * 0.55f, w, h / 2f)
                quadraticTo(w / 2f, h * 1.55f, 0f, h / 2f)
                close()
            }
            drawPath(body, color)
            val s = (h / 10f).coerceAtLeast(1f)
            drawLine(lace, Offset(w * 0.34f, h / 2f), Offset(w * 0.66f, h / 2f), s, StrokeCap.Round)
            for (f in floatArrayOf(0.40f, 0.50f, 0.60f)) drawLine(lace, Offset(w * f, h * 0.36f), Offset(w * f, h * 0.64f), s, StrokeCap.Round)
        }
    }
}

/** The yellow football beside the team with the ball. */
@Composable
internal fun BallIcon(modifier: Modifier = Modifier) {
    Canvas(modifier.size(HubBall.ICON_W.dp, HubBall.ICON_H.dp)) {
        with(HubBall) { football(Offset.Zero, size, HubBall.Yellow, HubPp.Ink) }
    }
}

/** The field line with its ticks, the red football at [mark] and the spot under it; fills the width it is given. */
@Composable
internal fun FieldStrip(mark: HubBall.FieldMark, modifier: Modifier = Modifier) {
    Layout(
        content = { Line(mark.label, GuideUi.sans(HubBall.LABEL_PX, FontWeight.SemiBold), Modifier.testTag(HUB_FIELD_LABEL_TAG)) },
        modifier = modifier.drawBehind {
            val ballW = HubBall.FIELD_BALL_W.dp.toPx()
            val ballH = HubBall.FIELD_BALL_H.dp.toPx()
            val band = HubBall.FIELD_BAND_H.dp.toPx()
            val x0 = ballW / 2f
            val x1 = size.width - ballW / 2f
            val y = band / 2f
            val stroke = 2.dp.toPx()
            drawLine(HubBall.Red, Offset(x0, y), Offset(x1, y), stroke)
            for (i in 0..10) {
                val x = x0 + (x1 - x0) * i / 10f
                // The goal lines and midfield are full height, the other ten-yard lines shorter.
                val half = if (i == 0 || i == 5 || i == 10) band / 2f else band / 4f
                drawLine(HubBall.Red, Offset(x, y - half), Offset(x, y + half), stroke)
            }
            val bx = x0 + (x1 - x0) * mark.fraction
            // A dark rim keeps the ball readable where it sits on a tick.
            with(HubBall) {
                football(Offset(bx - ballW / 2f - stroke, y - ballH / 2f - stroke), Size(ballW + 2 * stroke, ballH + 2 * stroke), HubCardFill, HubCardFill)
                football(Offset(bx - ballW / 2f, y - ballH / 2f), Size(ballW, ballH), HubBall.Red, Color.White)
            }
        },
    ) { ms, c ->
        val label = ms[0].measure(Constraints(maxWidth = c.maxWidth))
        val ballW = HubBall.FIELD_BALL_W.dp.toPx()
        val bx = ballW / 2f + (c.maxWidth - ballW) * mark.fraction
        val band = HubBall.FIELD_BAND_H.dp.roundToPx()
        layout(c.maxWidth, c.maxHeight) {
            // The label takes what is left under the band, centred there; it never leaves the strip sideways.
            val y = band + ((c.maxHeight - band - label.height) / 2).coerceAtLeast(0)
            label.place(HubBall.labelX(bx, label.width.toFloat(), c.maxWidth.toFloat()).toInt(), y)
        }
    }
}

internal const val HUB_FIELD_TAG = "sports_field_"
internal const val HUB_FIELD_LABEL_TAG = "sports_field_label"
internal const val SPORTS_BALL_TAG = "sports_ball_"
