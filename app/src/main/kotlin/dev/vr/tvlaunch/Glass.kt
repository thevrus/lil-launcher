package dev.vr.tvlaunch

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Liquid glass, worked out once per photo on a background thread: the photo bends through a rounded edge, splits
 * slightly into its colours there, and light runs along the rim. The panes and the photo both stand still, so a frame
 * only ever draws the finished bitmap; that is what keeps it affordable on a TV chip.
 */
class Glass(photo: Bitmap, dim: Float) {
    class Pane(val box: RectF, val radius: Float)

    private val w = photo.width / 2; private val h = photo.height / 2
    private var px = IntArray(w * h)

    init {
        val small = Bitmap.createScaledBitmap(photo, w, h, true)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== photo) small.recycle()
        for (i in px.indices) { val p = px[i]; px[i] = rgb((p shr 16 and 255) * dim, (p shr 8 and 255) * dim, (p and 255) * dim) }
        px = soften(soften(soften(px, 14), 11), 8)  // three passes: fewer leave square patches around bright spots
    }

    private fun soften(src: IntArray, r: Int): IntArray {
        val a = IntArray(src.size); val b = IntArray(src.size)
        Art.box(src, a, w, h, 1, w, r); Art.box(a, b, h, w, w, 1, r)
        return b
    }

    /**
     * Draws [panes] into one bitmap covering [area]; both are in screen pixels, on a screen [screenW] wide. [bevel] is
     * how far the bent edge reaches in, [tone] multiplies the photo and [lift] adds white.
     */
    fun bake(area: RectF, panes: List<Pane>, screenW: Int, density: Float, bevel: Float, tone: Float, lift: Float): Bitmap {
        val bw = area.width().toInt(); val bh = area.height().toInt()
        val out = IntArray(bw * bh)
        val src = px
        val k = w / screenW.toFloat()
        for (p in panes) {
            val cx = p.box.centerX() - area.left; val cy = p.box.centerY() - area.top
            val hw = p.box.width() / 2; val hh = p.box.height() / 2; val r = p.radius
            for (y in max(0, (cy - hh).toInt() - 1)..min(bh - 1, (cy + hh).toInt() + 1)) for (x in max(0, (cx - hw).toInt() - 1)..min(bw - 1, (cx + hw).toInt() + 1)) {
                val dx = x + 0.5f - cx; val dy = y + 0.5f - cy
                val qx = abs(dx) - hw + r; val qy = abs(dy) - hh + r
                var nx = 0f; var ny = 0f
                val sd = if (qx > 0 && qy > 0) { val l = sqrt(qx * qx + qy * qy); nx = qx / l; ny = qy / l; l - r }
                    else if (qx > qy) { nx = 1f; qx - r } else { ny = 1f; qy - r }
                val cover = (0.5f - sd).coerceIn(0f, 1f)
                if (cover == 0f) continue
                if (dx < 0) nx = -nx; if (dy < 0) ny = -ny
                val depth = max(0f, -sd)
                val sx = x + area.left; val sy = y + area.top
                var cr: Float; var cg: Float; var cb: Float
                if (depth < bevel) {
                    val e = 1 - depth / bevel
                    val bend = bevel * 1.7f * (1 - sqrt(1 - min(e * e, 1f)))
                    cr = sample(src, (sx - nx * bend * 1.08f) * k, (sy - ny * bend * 1.08f) * k, 16)
                    cg = sample(src, (sx - nx * bend) * k, (sy - ny * bend) * k, 8)
                    cb = sample(src, (sx - nx * bend * 0.92f) * k, (sy - ny * bend * 0.92f) * k, 0)
                } else { cr = sample(src, sx * k, sy * k, 16); cg = sample(src, sx * k, sy * k, 8); cb = sample(src, sx * k, sy * k, 0) }
                // Light from the upper left catches that edge, and leaves through the opposite one more faintly.
                val facing = -(nx * 0.55f + ny * 0.835f)
                val spec = if (facing > 0) facing.pow(1.5f) else 0.5f * (-facing).pow(1.5f)
                val rim = exp(-(depth / (1.1f * density)).pow(2)) * (0.14f + 0.5f * spec)
                val white = lift + rim
                cr = cr * tone + (255 - cr * tone) * white; cg = cg * tone + (255 - cg * tone) * white; cb = cb * tone + (255 - cb * tone) * white
                out[y * bw + x] = ((cover * 255).toInt() shl 24) or (rgb(cr, cg, cb) and 0xFFFFFF)
            }
        }
        return Bitmap.createBitmap(out, bw, bh, Bitmap.Config.ARGB_8888).also { it.prepareToDraw() }
    }

    private fun sample(src: IntArray, fx: Float, fy: Float, shift: Int): Float {
        val x = (fx - 0.5f).coerceIn(0f, w - 1.001f); val y = (fy - 0.5f).coerceIn(0f, h - 1.001f)
        val x0 = x.toInt(); val y0 = y.toInt(); val tx = x - x0; val ty = y - y0; val i = y0 * w + x0
        val a = src[i] shr shift and 255; val b = src[i + 1] shr shift and 255
        val c = src[i + w] shr shift and 255; val d = src[i + w + 1] shr shift and 255
        return (a + (b - a) * tx) * (1 - ty) + (c + (d - c) * tx) * ty
    }

    private fun rgb(r: Float, g: Float, b: Float) = 0xFF shl 24 or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
}
