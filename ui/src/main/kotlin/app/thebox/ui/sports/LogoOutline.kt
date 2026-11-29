package app.thebox.ui.sports

import android.graphics.Bitmap
import android.graphics.Canvas
import app.thebox.core.sports.Contrast
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * (Owner report 2026-11-28) A logo on the matchup art's team-coloured half can vanish into it: the Peterborough Petes'
 * maroon wordmark on the maroon half, Brampton's navy-edged fish on the navy half. This draws a thin near-white outline
 * that follows the logo's own alpha shape behind it, **only** when the logo's edge is too close to the half it sits on.
 *
 * The measure ([closeEdgeShare]): the logo's edge pixels are the ones with alpha at least [EDGE_ALPHA] that touch (4-way) a
 * pixel below it or the bitmap's border. Each is "lost" when its WCAG contrast ([Contrast.ratio]) against the half is below
 * [EDGE_CONTRAST_MIN]; the outline is drawn when at least [LOST_SHARE_MIN] of the edge is lost. Per pixel rather than the
 * edge's average, so a two-tone rim (half white, half black) is not averaged into a grey that reads as "close".
 *
 * The shape ([outlined]): the alpha mask dilated by a disc of [WIDTH_DESIGN_PX] design px (anti-aliased by the distance
 * to the disc's rim), filled [OUTLINE_ARGB], with the logo drawn over it; the result is padded by the radius on each side.
 * Pure bitmap work, done once per logo, slot and half (the [HubLogo] caller caches it); never per frame, no blur, no layer.
 *
 * A logo that keeps its edge gets the input bitmap back unchanged, so it draws exactly as before. The rule looks only at
 * the pixels, so it applies to every league (a black logo on the Bruins' black half is as lost as the Petes' maroon).
 * Checked on the real logos: the Petes' `6.png` loses all of its edge on the PBO half, Brampton's knocked-out `18.jpg` 69 %
 * on the BRAM half; both are outlined.
 */
internal object LogoOutline {
    /** The outline's width at 1920 px wide (1 design px = width / 1920). */
    const val WIDTH_DESIGN_PX = 3f

    /** (Owner request 2026-11-28) The thinner outline on the score cards' small logos. */
    const val CARD_WIDTH_DESIGN_PX = 2f

    /**
     * The score cards' "lost" bar, higher than the art's: the card is near-black, where a dark maroon measures 1.7 : 1 yet
     * reads dim at the small size (the Petes on the plain card). Checked against the plain fill only, so focus never
     * adds or removes the outline.
     */
    const val CARD_CONTRAST_MIN = 2.0

    /** An edge pixel's contrast against the half below this counts as lost (1.0 = identical luminance). */
    const val EDGE_CONTRAST_MIN = 1.6

    /** At least this share of the edge lost draws the outline. */
    const val LOST_SHARE_MIN = 0.35f

    /** A pixel at or above this alpha is part of the logo's visible body for the edge test. */
    const val EDGE_ALPHA = 128

    /** Near-white at about 95 % alpha. */
    const val OUTLINE_ARGB = 0xF2FFFFFF.toInt()

    /** The outline's radius in device px for [density] device px per design px and a [designPx] wide outline; at least 1. */
    fun radiusPx(density: Float, designPx: Float = WIDTH_DESIGN_PX): Int = (designPx * density).roundToInt().coerceAtLeast(1)

    /** The share (0..1) of [logo]'s edge pixels whose contrast against [backdrop] (opaque ARGB) is below [EDGE_CONTRAST_MIN]; 0 when it has no edge. */
    fun closeEdgeShare(logo: Bitmap, backdrop: Int, minContrast: Double = EDGE_CONTRAST_MIN): Float {
        val w = logo.width
        val h = logo.height
        if (w <= 0 || h <= 0) return 0f
        val px = IntArray(w * h)
        logo.getPixels(px, 0, w, 0, 0, w, h)
        val bg = backdrop or (0xFF shl 24)
        fun body(i: Int) = (px[i] ushr 24) >= EDGE_ALPHA
        var edge = 0
        var lost = 0
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (!body(i)) continue
            val rim = x == 0 || y == 0 || x == w - 1 || y == h - 1 || !body(i - 1) || !body(i + 1) || !body(i - w) || !body(i + w)
            if (!rim) continue
            edge++
            if (Contrast.ratio(px[i] or (0xFF shl 24), bg) < minContrast) lost++
        }
        return if (edge == 0) 0f else lost.toFloat() / edge
    }

    /** True when [logo] on [backdrop] needs the outline ([closeEdgeShare] at least [LOST_SHARE_MIN]). */
    fun needsOutline(logo: Bitmap, backdrop: Int, minContrast: Double = EDGE_CONTRAST_MIN): Boolean =
        closeEdgeShare(logo, backdrop, minContrast) >= LOST_SHARE_MIN

    /**
     * [logo] with the outline behind it, padded by [radius] px on every side ((w + 2r) × (h + 2r)), the logo's pixels at
     * (r, r). Each output pixel's outline alpha is the maximum over the disc of the source alpha times the disc's coverage
     * there (`clamp(r + 0.5 − distance, 0, 1)`), so the rim is smooth.
     */
    fun outlined(logo: Bitmap, radius: Int): Bitmap {
        val w = logo.width
        val h = logo.height
        val r = radius.coerceAtLeast(1)
        val src = IntArray(w * h)
        logo.getPixels(src, 0, w, 0, 0, w, h)
        val a = IntArray(w * h) { src[it] ushr 24 }
        // The disc's offsets and their coverage (0..256 fixed point).
        val ox = ArrayList<Int>(); val oy = ArrayList<Int>(); val ow = ArrayList<Int>()
        for (dy in -r - 1..r + 1) for (dx in -r - 1..r + 1) {
            val cov = (r + 0.5f - sqrt((dx * dx + dy * dy).toFloat())).coerceIn(0f, 1f)
            if (cov > 0f) { ox += dx; oy += dy; ow += (cov * 256f).roundToInt() }
        }
        val ow2 = w + 2 * r
        val oh2 = h + 2 * r
        val mask = IntArray(ow2 * oh2)
        // Stamp every non-empty source pixel's disc (max blend); empty pixels add nothing.
        for (sy in 0 until h) for (sx in 0 until w) {
            val sa = a[sy * w + sx]
            if (sa == 0) continue
            val cx = sx + r
            val cy = sy + r
            for (k in ox.indices) {
                val v = (sa * ow[k]) shr 8
                val j = (cy + oy[k]) * ow2 + cx + ox[k]
                if (v > mask[j]) mask[j] = v
            }
        }
        val baseA = OUTLINE_ARGB ushr 24
        val rgb = OUTLINE_ARGB and 0xFFFFFF
        val out = IntArray(ow2 * oh2) { ((mask[it] * baseA / 255) shl 24) or rgb }
        val res = Bitmap.createBitmap(ow2, oh2, Bitmap.Config.ARGB_8888)
        res.setHasAlpha(true)
        res.setPixels(out, 0, ow2, 0, 0, ow2, oh2)
        Canvas(res).drawBitmap(logo, r.toFloat(), r.toFloat(), null)
        return res
    }

    /** [logo] itself when its edge contrasts with [backdrop]; else [outlined] with [radius]. */
    fun forBackdrop(logo: Bitmap, backdrop: Int, radius: Int, minContrast: Double = EDGE_CONTRAST_MIN): Bitmap =
        if (needsOutline(logo, backdrop, minContrast)) outlined(logo, radius) else logo
}
