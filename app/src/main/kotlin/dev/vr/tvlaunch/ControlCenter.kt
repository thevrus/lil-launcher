package dev.vr.tvlaunch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Quick controls under the clock. All the panes share one baked [Glass] bitmap as this view's background; the tiles on
 * top only draw their icon and text, and a solid pill when focused.
 */
class ControlCenter(c: Context, attrs: AttributeSet) : ViewGroup(c, attrs) {
    class Tile(c: Context, icon: Int, label: CharSequence, big: Boolean) : LinearLayout(c) {
        private val d = resources.displayMetrics.density
        val title = text(c, 13f).apply { text = label }
        val sub = text(c, 12f).apply { alpha = 0.75f; visibility = GONE }
        init {
            isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false
            contentDescription = label
            // The glass is baked behind the tiles, so only focus draws anything, in exactly the pane's shape.
            background = StateListDrawable().apply {
                setEnterFadeDuration(140); setExitFadeDuration(200)
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(c.getColor(R.color.ink)); cornerRadius = (if (big) BIG_RADIUS else H / 2) * d })
                addState(intArrayOf(), ColorDrawable(0))
            }
            gravity = if (big) Gravity.CENTER else Gravity.CENTER_VERTICAL
            orientation = if (big) VERTICAL else HORIZONTAL
            val s = ((if (big) 46 else 22) * d).roundToInt()
            addView(ImageView(c).apply { setImageResource(icon); imageTintList = c.getColorStateList(R.color.gear_tint); isDuplicateParentStateEnabled = true }, LayoutParams(s, s))
            addView(LinearLayout(c).apply {
                orientation = VERTICAL; isDuplicateParentStateEnabled = true
                addView(title); addView(sub)
            }, (if (big) LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT) else LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)).apply { if (big) topMargin = (8 * d).roundToInt() else marginStart = (9 * d).roundToInt() })
            if (!big) setPadding((14 * d).roundToInt(), 0, (8 * d).roundToInt(), 0)
            setOnFocusChangeListener { v, f ->
                val z = if (f) 1.06f else 1f
                v.animate().scaleX(z).scaleY(z).setDuration(300).setInterpolator(Spring.EASE).start()
            }
        }
        private fun text(c: Context, sp: Float) = TextView(c, null, 0, R.style.Text_Small).apply {
            textSize = sp; setTextColor(c.getColorStateList(R.color.gear_tint)); includeFontPadding = false
            isDuplicateParentStateEnabled = true; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        fun sub(s: CharSequence?) { sub.text = s; sub.visibility = if (s.isNullOrEmpty()) GONE else VISIBLE }
    }

    private val d = resources.displayMetrics.density
    private lateinit var boxes: List<RectF>
    var isOpen = false; private set
    private var first: View? = null

    /** [big] fills the first two rows of the left column and [wide] the rest; an odd last one spans both columns. */
    fun fill(big: Tile, wide: List<Tile>, first: Tile) {
        removeAllViews()
        this.first = first
        boxes = boxes(wide.size)
        (listOf(big) + wide).forEach(::addView)
        if (isOpen) post { first.requestFocus() }
    }

    private fun boxes(wide: Int): List<RectF> {
        val out = ArrayList<RectF>()
        out += RectF(0f, 0f, W, 2 * H + GAP)
        for (i in 0 until wide) {
            // Two beside the big one, then left and right in turn.
            val col = if (i < 2) 1 else i % 2; val row = if (i < 2) i else 2 + (i - 2) / 2
            val alone = i >= 2 && i == wide - 1 && col == 0
            out += RectF(col * (W + GAP), row * (H + GAP), if (alone) 2 * W + GAP else col * (W + GAP) + W, row * (H + GAP) + H)
        }
        return out.map { RectF(it.left * d, it.top * d, it.right * d, it.bottom * d) }
    }

    /** The panes in screen pixels, for [Glass]. Valid after layout. */
    fun panes() = boxes.mapIndexed { i, b -> Glass.Pane(RectF(b.left + left, b.top + top, b.right + left, b.bottom + top), if (i == 0) BIG_RADIUS * d else b.height() / 2) }
    fun area() = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
    fun setGlass(b: Bitmap) { background = BitmapDrawable(resources, b) }

    override fun onMeasure(w: Int, h: Int) {
        for (i in 0 until childCount) boxes[i].let { getChildAt(i).measure(MeasureSpec.makeMeasureSpec(it.width().roundToInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(it.height().roundToInt(), MeasureSpec.EXACTLY)) }
        setMeasuredDimension(boxes.maxOf { it.right }.roundToInt(), boxes.maxOf { it.bottom }.roundToInt())
    }
    override fun onLayout(ch: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) getChildAt(i).let { v -> val x = boxes[i].left.roundToInt(); val y = boxes[i].top.roundToInt(); v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight) }
    }

    fun open() {
        if (isOpen) return
        isOpen = true
        visibility = VISIBLE
        pivotX = width.toFloat(); pivotY = 0f
        if (alpha == 0f) { scaleX = 0.9f; scaleY = 0.9f }
        // One texture while it grows; the baked glass, text and icons are not redrawn per frame.
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(Spring.EASE).withLayer().withEndAction(null).start()
        first?.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(200).setInterpolator(Spring.EASE).withLayer().withEndAction { visibility = INVISIBLE }.start()
    }

    fun navigate(e: KeyEvent) {
        val dir = when (e.keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> FOCUS_LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> FOCUS_RIGHT; KeyEvent.KEYCODE_DPAD_UP -> FOCUS_UP; else -> FOCUS_DOWN }
        FocusFinder.getInstance().findNextFocus(this, findFocus() ?: run { first?.requestFocus(); return }, dir)?.let { context.tick(e); it.requestFocus() }
    }

    private companion object { const val W = 150f; const val H = 50f; const val GAP = 9f; const val BIG_RADIUS = 28f }
}
