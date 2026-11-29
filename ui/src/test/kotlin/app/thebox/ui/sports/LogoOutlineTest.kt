package app.thebox.ui.sports

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import app.thebox.core.sports.Contrast
import app.thebox.core.sports.League
import app.thebox.core.sports.TeamLine
import app.thebox.ui.theme.BoxTheme
import app.thebox.ui.theme.DesignTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * (Owner report 2026-11-28) The matchup art's logo outline ([LogoOutline]): the decision measure (the share of the logo's
 * edge whose contrast against its half is below 1.6), the outline's shape (the alpha mask dilated by a 3 design px disc,
 * the logo untouched on top), and a rendered matchup card with same-colour logos (Petes-like maroon on the PBO half,
 * Brampton-like navy-rimmed on the BRAM half). Synthetic bitmaps only; no league logo is in the repo. The PNGs go to
 * `ui/build/sports-tab/hub-matchup-outline-*.png`, which `sportsHashGate` checks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogoOutlineTest {
    @get:Rule val rule = createComposeRule()

    private val maroon = 0xFF77273E.toInt() // PBO's primary (ChlTeamColours)
    private val navy = 0xFF0B2D6E.toInt()   // Brampton's fish rim, about the logo's navy
    private val grey = 0xFFA8A9AC.toInt()

    private val pboHalf = MatchupColours.of(League.OHL, "PBO").toArgb()
    private val bramHalf = MatchupColours.of(League.OHL, "BRAM").toArgb()

    private fun canvasBitmap(w: Int, h: Int, draw: (Canvas, Paint) -> Unit): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
            draw(Canvas(this), Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL })
        }

    /** A Petes-like wordmark: a slanted maroon bar, a bowl and a foot, one flat colour (as `6.png`). */
    private fun petesLike(w: Int = 300, h: Int = 200): Bitmap = canvasBitmap(w, h) { c, p ->
        p.color = maroon
        c.drawPath(Path().apply { moveTo(w * 0.30f, h * 0.10f); lineTo(w * 0.45f, h * 0.10f); lineTo(w * 0.25f, h * 0.90f); lineTo(w * 0.10f, h * 0.90f); close() }, p)
        c.drawCircle(w * 0.50f, h * 0.30f, h * 0.20f, p)
        c.drawRect(w * 0.20f, h * 0.80f, w * 0.90f, h * 0.90f, p)
    }

    /** A Brampton-like badge: a navy disc (the rim) with a grey and a white shape inside. */
    private fun bramptonLike(s: Int = 200): Bitmap = canvasBitmap(s, s) { c, p ->
        p.color = navy; c.drawCircle(s / 2f, s / 2f, s * 0.45f, p)
        p.color = grey; c.drawCircle(s * 0.55f, s * 0.55f, s * 0.25f, p)
        p.color = 0xFFFFFFFF.toInt(); c.drawCircle(s * 0.40f, s * 0.40f, s * 0.08f, p)
    }

    /** A flat disc of [colour]. */
    private fun disc(colour: Int, s: Int = 100): Bitmap = canvasBitmap(s, s) { c, p -> p.color = colour; c.drawCircle(s / 2f, s / 2f, s * 0.4f, p) }

    // ---------------------------------------------------------------- the measure

    @Test
    fun theHalvesAreTheTeamsColoursAndTheSameColourLogosAreLost() {
        assertTrue("PBO's maroon already passes 4.5 : 1 with white, so the half is the logo's colour", Contrast.ratio(pboHalf, maroon) < 1.05)
        assertEquals(1f, LogoOutline.closeEdgeShare(petesLike(), pboHalf), 0f)
        assertTrue(LogoOutline.needsOutline(petesLike(), pboHalf))
        assertTrue("navy rim on the navy half", LogoOutline.needsOutline(bramptonLike(), bramHalf))
    }

    @Test
    fun aLogoThatContrastsIsReturnedUnchanged() {
        val white = disc(0xFFFFFFFF.toInt())
        assertEquals(0f, LogoOutline.closeEdgeShare(white, pboHalf), 0f)
        assertSame("the very same bitmap, so it draws exactly as before", white, LogoOutline.forBackdrop(white, pboHalf, 6))
        // A black logo on the maroon half (about 2.1 : 1) keeps its edge; on the Bruins' black half it is lost.
        val black = disc(0xFF000000.toInt())
        assertFalse(LogoOutline.needsOutline(black, pboHalf))
        assertTrue(LogoOutline.needsOutline(black, MatchupColours.of(League.NHL, "BOS").toArgb()))
        // Grey (Brampton's secondary) on the navy half keeps its edge.
        assertFalse(LogoOutline.needsOutline(disc(grey), bramHalf))
    }

    @Test
    fun theShareCountsPixelsNotTheAverage() {
        // Left half white, right half maroon: the edge's average is a mid pink that contrasts with maroon, but half of
        // the outline is lost, so it draws.
        val twoTone = canvasBitmap(100, 100) { c, p ->
            p.color = 0xFFFFFFFF.toInt(); c.drawRect(10f, 10f, 50f, 90f, p)
            p.color = maroon; c.drawRect(50f, 10f, 90f, 90f, p)
        }
        val share = LogoOutline.closeEdgeShare(twoTone, pboHalf)
        assertTrue("about half: $share", share in 0.4f..0.6f)
        assertTrue(LogoOutline.needsOutline(twoTone, pboHalf))
        // A sliver of lost edge (under the threshold) does not.
        val mostlyWhite = canvasBitmap(100, 100) { c, p ->
            p.color = 0xFFFFFFFF.toInt(); c.drawRect(10f, 10f, 80f, 90f, p)
            p.color = maroon; c.drawRect(80f, 10f, 90f, 90f, p)
        }
        assertFalse(LogoOutline.needsOutline(mostlyWhite, pboHalf))
        // No body at all: nothing to lose.
        assertEquals(0f, LogoOutline.closeEdgeShare(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888), pboHalf), 0f)
    }

    @Test
    fun theRadiusIsThreeDesignPx() {
        assertEquals(3, LogoOutline.radiusPx(1f))
        assertEquals(6, LogoOutline.radiusPx(2f))
        assertEquals(2, LogoOutline.radiusPx(1280f / 1920f)) // a 720p panel: 3 × 0.667 = 2
        assertEquals(1, LogoOutline.radiusPx(0.1f))
    }

    @Test
    fun theScoreCardOutlinesADarkMaroonLogoAndKeepsALightOne() {
        // (Owner request 2026-11-28) The score card checks its logos against its plain fill with a higher bar and a 2 px ring.
        val fill = HubCardFill.toArgb()
        assertFalse("1.7 : 1 passes the art's bar", LogoOutline.needsOutline(petesLike(), fill))
        assertTrue("but not the card's", LogoOutline.needsOutline(petesLike(), fill, LogoOutline.CARD_CONTRAST_MIN))
        assertTrue(LogoOutline.needsOutline(disc(0xFF000000.toInt()), fill, LogoOutline.CARD_CONTRAST_MIN))
        assertFalse(LogoOutline.needsOutline(disc(0xFFFFFFFF.toInt()), fill, LogoOutline.CARD_CONTRAST_MIN))
        assertFalse("a mid grey keeps its edge", LogoOutline.needsOutline(disc(grey), fill, LogoOutline.CARD_CONTRAST_MIN))
        assertEquals(2, LogoOutline.radiusPx(1f, LogoOutline.CARD_WIDTH_DESIGN_PX))
        assertEquals(1, LogoOutline.radiusPx(1280f / 1920f, LogoOutline.CARD_WIDTH_DESIGN_PX))
    }

    // ---------------------------------------------------------------- the shape

    @Test
    fun theOutlineFollowsTheAlphaShapeAndKeepsTheLogo() {
        // A 20 × 20 opaque square in the middle of a 40 × 40 clear bitmap.
        val src = canvasBitmap(40, 40) { c, p -> p.color = maroon; c.drawRect(10f, 10f, 30f, 30f, p) }
        val r = 6
        val out = LogoOutline.outlined(src, r)
        assertEquals(40 + 2 * r, out.width)
        assertEquals(40 + 2 * r, out.height)
        fun a(x: Int, y: Int) = out.getPixel(x + r, y + r) ushr 24
        fun rgb(x: Int, y: Int) = out.getPixel(x + r, y + r) and 0xFFFFFF
        // The logo itself is untouched.
        assertEquals(maroon, out.getPixel(20 + r, 20 + r))
        assertEquals(maroon, out.getPixel(10 + r, 10 + r))
        // Within the ring: near-white, high alpha (left of the square's left edge, inside the radius).
        for (d in 1..r - 1) {
            assertTrue("ring at $d px: alpha ${a(10 - d, 20)}", a(10 - d, 20) >= 0xE0)
            assertEquals(0xFFFFFF, rgb(10 - d, 20))
        }
        // Past the radius: clear. The corner follows a disc (rounded), not a square.
        assertEquals(0, a(10 - r - 1, 20))
        assertEquals(0, a(0, 0))
        val diag = (r / Math.sqrt(2.0)).toInt()
        assertTrue("on the rounded corner", a(10 - diag + 1, 10 - diag + 1) > 0)
        assertEquals("beyond the rounded corner (a square dilation would fill it)", 0, a(10 - r, 10 - r))
        // Smooth: some partial alpha exists on the rim.
        val px = IntArray(out.width * out.height).also { out.getPixels(it, 0, out.width, 0, 0, out.width, out.height) }
        assertTrue(px.any { (it ushr 24) in 0x10..0xD0 })
    }

    @Test
    fun theOutlineHugsAConcaveShape() {
        // A ring (a hole of radius 20 in a disc of 40): the outline fills the hole's rim only, the centre stays clear.
        val src = canvasBitmap(100, 100) { c, p ->
            p.color = maroon; c.drawCircle(50f, 50f, 40f, p)
            p.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR); c.drawCircle(50f, 50f, 20f, p)
        }
        val r = 3
        val out = LogoOutline.outlined(src, r)
        assertEquals("the hole's centre stays clear", 0, out.getPixel(50 + r, 50 + r) ushr 24)
        assertTrue("inside the hole, next to its rim", (out.getPixel(50 + 18 + r, 50 + r) ushr 24) >= 0xE0)
        assertEquals(0xFFFFFF, out.getPixel(50 + 18 + r, 50 + r) and 0xFFFFFF)
    }

    // ---------------------------------------------------------------- the rendered card

    private val out = File("build/sports-tab").apply { mkdirs() }

    private fun art(name: String, away: Bitmap, home: Bitmap, homeAbbrev: String = "BRAM"): Bitmap {
        val slot = SLOT
        val aUrl = "https://test.invalid/outline/$name-away.png"
        val hUrl = "https://test.invalid/outline/$name-home.png"
        CardLogoCache.put(aUrl, slot, slot, LogoTrim.trimAndFit(away, slot, slot).asImageBitmap())
        CardLogoCache.put(hUrl, slot, slot, LogoTrim.trimAndFit(home, slot, slot).asImageBitmap())
        val a = TeamLine("PBO", "Peterborough Petes", 3, aUrl)
        val h = TeamLine(homeAbbrev, "Home", 2, hUrl)
        rule.setContent {
            BoxTheme {
                Box(Modifier.testTag(SHOT).background(DesignTokens.Colors.Canvas).padding(16.dp)) {
                    MatchupArt(a, h, League.OHL, "FINAL", null, "Peterborough Memorial Centre", 300, Modifier.size(720.dp, 300.dp))
                }
            }
        }
        val radius = RADIUS
        val halfA = MatchupColours.of(League.OHL, "PBO").toArgb()
        val halfH = MatchupColours.of(League.OHL, homeAbbrev).toArgb()
        rule.waitUntil(10_000) { OutlineCache.get(aUrl, slot, slot, halfA, radius) != null && OutlineCache.get(hUrl, slot, slot, halfH, radius) != null }
        rule.waitForIdle()
        val bmp = rule.onNodeWithTag(SHOT).captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(File(out, "$name.png").length() > 2_000)
        return bmp
    }

    /** Near-white pixels in the left (away) or right (home) third of [b]. */
    private fun whites(b: Bitmap, left: Boolean): Int {
        val x0 = if (left) 0 else b.width * 2 / 3
        val x1 = if (left) b.width / 3 else b.width
        var n = 0
        for (y in 0 until b.height * 2 / 3) for (x in x0 until x1) {
            val c = b.getPixel(x, y)
            if (((c shr 16) and 0xFF) > 230 && ((c shr 8) and 0xFF) > 230 && (c and 0xFF) > 230) n++
        }
        return n
    }

    @Test
    fun theMatchupCardOutlinesSameColourLogos() {
        val b = art("hub-matchup-outline-same", petesLike(), bramptonLike())
        assertTrue("the Petes-like logo has a white ring: ${whites(b, true)}", whites(b, true) > 300)
        assertEquals(RADIUS, OutlineCache.get("https://test.invalid/outline/hub-matchup-outline-same-away.png", SLOT, SLOT, pboHalf, RADIUS)?.padPx)
        assertEquals("the navy-rimmed one too", RADIUS, OutlineCache.get("https://test.invalid/outline/hub-matchup-outline-same-home.png", SLOT, SLOT, bramHalf, RADIUS)?.padPx)
    }

    @Test
    fun theMatchupCardLeavesAContrastingLogoAlone() {
        // Away: the Petes-like maroon (outlined). Home: a white disc on the BRAM half (no outline, the logo as before).
        val b = art("hub-matchup-outline-mixed", petesLike(), disc(0xFFFFFFFF.toInt(), 200))
        assertTrue(whites(b, true) > 300)
        val home = OutlineCache.get("https://test.invalid/outline/hub-matchup-outline-mixed-home.png", SLOT, SLOT, bramHalf, RADIUS)
        assertEquals("no outline: the cached logo itself", 0, home?.padPx)
        assertSame(CardLogoCache.get("https://test.invalid/outline/hub-matchup-outline-mixed-home.png", SLOT, SLOT), home?.image)
    }

    private companion object {
        const val SHOT = "outline_shot"
        /** BoxTheme scales the root so 1 design px = 1 device px here (960 dp × xhdpi = 1920 px): the 120 px logo slot. */
        const val SLOT = 120
        const val RADIUS = 3
    }
}
