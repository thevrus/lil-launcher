package dev.vr.tvlaunch

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Everything drawn once, off the main thread, so that no frame has to. */
object Art {
    /** A finished [w] x [h] tile: the banner, or the icon on its own darkened colour, with the corners cut in. */
    fun tile(banner: Drawable?, icon: Drawable, w: Int, h: Int, radius: Float): Bitmap {
        val flat = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(flat)
        if (banner != null) {
            c.drawColor(TILE)  // some banners have transparent parts
            val bw = banner.intrinsicWidth.takeIf { it > 0 } ?: w; val bh = banner.intrinsicHeight.takeIf { it > 0 } ?: h
            val s = max(w / bw.toFloat(), h / bh.toFloat())
            banner.draw(c, (w - bw * s) / 2, (h - bh * s) / 2, bw * s, bh * s)
        } else {
            c.drawColor(backing(icon))
            val s = h * 0.62f
            icon.draw(c, (w - s) / 2, (h - s) / 2, s, s)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(flat, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(out).drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, p)
        flat.recycle()
        return out
    }

    private fun Drawable.draw(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val old = copyBounds()
        setBounds(x.roundToInt(), y.roundToInt(), (x + w).roundToInt(), (y + h).roundToInt()); draw(c); bounds = old
    }

    /** The icon's average colour, kept dark enough for the icon to stand clear of it. */
    private fun backing(icon: Drawable): Int {
        val n = 16
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        icon.draw(Canvas(b), 0f, 0f, n.toFloat(), n.toFloat())
        val px = IntArray(n * n).also { b.getPixels(it, 0, n, 0, 0, n, n) }; b.recycle()
        var r = 0; var g = 0; var bl = 0; var a = 0
        for (p in px) { val pa = Color.alpha(p); a += pa; r += Color.red(p) * pa / 255; g += Color.green(p) * pa / 255; bl += Color.blue(p) * pa / 255 }
        if (a == 0) return TILE
        val k = 0.38f * 255 / a
        fun ch(v: Int) = (v * k).roundToInt().coerceIn(0, 255)
        return Color.rgb(ch(r) + 14, ch(g) + 14, ch(bl) + 14)
    }

    /** A small, heavily blurred and slightly richer copy; the GPU's own filtering makes it smooth at full size. */
    fun blur(src: Bitmap, dim: Float): Bitmap {
        val w = 160; val h = 90
        val half = Bitmap.createScaledBitmap(src, w * 4, h * 4, true)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cm = ColorMatrix().apply { setSaturation(1.25f); postConcat(ColorMatrix().apply { setScale(dim, dim, dim, 1f) }) }
        Canvas(out).drawBitmap(half, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) })
        if (half !== src) half.recycle()
        var a = IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) }
        var b = IntArray(w * h)
        repeat(3) { box(a, b, w, h, 1, w); box(b, a, h, w, w, 1) }
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    /** One running-sum box pass along lines of [n] pixels [step] apart; the lines start [line] apart. */
    fun box(src: IntArray, dst: IntArray, n: Int, lines: Int, step: Int, line: Int, r: Int = 4) {
        val k = 2 * r + 1
        for (l in 0 until lines) {
            val o = l * line
            var sr = 0; var sg = 0; var sb = 0
            fun add(i: Int, s: Int) { val p = src[o + min(max(i, 0), n - 1) * step]; sr += s * (p shr 16 and 255); sg += s * (p shr 8 and 255); sb += s * (p and 255) }
            for (i in -r..r) add(i, 1)
            for (i in 0 until n) {
                dst[o + i * step] = Color.rgb(sr / k, sg / k, sb / k)
                add(i + r + 1, 1); add(i - r, -1)
            }
        }
    }

    private const val TILE = 0xFF2A2A2E.toInt()
}
