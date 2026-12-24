package dev.vr.tvlaunch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** [art] is the finished tile, corners and all, so drawing one costs a single textured quad. */
data class AppEntry(val pkg: String, val label: String, val art: Bitmap)

/**
 * Home's foreground: the header with the greeting, and the rows of tiles below it. Every position
 * follows from the tile's index, so nothing is measured or laid out while moving around: scrolling translates this one
 * view. All tiles stay attached, since their bitmaps are in memory anyway and off-screen ones are never drawn.
 */
class Shelf(c: Context, attrs: AttributeSet) : ViewGroup(c, attrs) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).roundToInt()
    private val tileW = dp(TILE_W); private val tileH = dp(TILE_H)
    private val stepX = dp(TILE_W + GAP_X); private val stepY = dp(STEP_Y)

    var onClick: (AppEntry, View) -> Unit = { _, _ -> }
    var onLong: (AppEntry) -> Unit = {}
    /** 0 on the first screen, 1 once the header has made way for the rows. */
    var onProgress: (Float) -> Unit = {}

    var items: List<AppEntry> = emptyList(); private set
    private val tiles = ArrayList<ImageView>()
    private lateinit var header: View
    private var screenH = 0
    private var lastFocus = 0
    private var wantFocus = -1

    private val scroll = Spring(SCROLL_RESPONSE, ::applyShift)

    init {
        // Holds the focus until the tiles are in; otherwise the globe would get it at start and run its speed test.
        isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        header = findViewById(R.id.header)
    }

    private val rows get() = (items.size + SPAN - 1) / SPAN
    private fun left(i: Int) = (width - stepX * (SPAN - 1) - tileW) / 2 + i % SPAN * stepX
    private fun rowTop(row: Int) = header.measuredHeight + dp(HEADER_GAP) + row * stepY

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w); screenH = MeasureSpec.getSize(h)
        val ex = { v: Int -> MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY) }
        header.measure(ex(width), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        tiles.forEach { it.measure(ex(tileW), ex(tileH)) }
        setMeasuredDimension(width, max(screenH, rowTop(rows)))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        header.layout(0, 0, header.measuredWidth, header.measuredHeight)
        tiles.indices.forEach(::place)
        if (wantFocus >= 0) { val i = wantFocus; wantFocus = -1; post { focus(i) } }
    }

    private fun place(i: Int) = left(i).let { x -> rowTop(i / SPAN).let { y -> tiles[i].layout(x, y, x + tileW, y + tileH) } }

    fun submit(list: List<AppEntry>) {
        items = list
        while (tiles.size > list.size) removeView(tiles.removeAt(tiles.size - 1))
        while (tiles.size < list.size) newTile().let { tiles += it; addView(it) }
        list.forEachIndexed { i, e -> tiles[i].setImageBitmap(e.art); tiles[i].contentDescription = e.label }
        requestLayout()
    }

    private fun newTile() = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY  // the art is baked at focus size and shrunk at rest
        isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false
        foreground = context.getDrawable(R.drawable.tile_fg)
        outlineProvider = TILE_OUTLINE
        setOnFocusChangeListener { v, f -> focusChanged(v as ImageView, f) }
        setOnClickListener { v -> items.getOrNull(tiles.indexOf(v))?.let { onClick(it, v) } }
        setOnLongClickListener { v -> items.getOrNull(tiles.indexOf(v))?.let(onLong); true }
    }

    private fun focusChanged(v: ImageView, f: Boolean) {
        val s = if (f) FOCUS_SCALE else 1f
        v.animate().scaleX(s).scaleY(s).translationZ(if (f) dp(LIFT).toFloat() else 0f).setDuration(FOCUS_MS).setInterpolator(Spring.EASE).start()
        if (!f) return
        val i = tiles.indexOf(v)
        lastFocus = i
        scrollToRow(i / SPAN)
    }

    fun focused(): Int? = tiles.indexOfFirst { it.isFocused }.takeIf { it >= 0 }
    fun tile(i: Int): View? = tiles.getOrNull(i)

    /** Focuses tile [i], after the next layout when it has no size yet. */
    fun focus(i: Int = lastFocus) {
        val at = i.coerceIn(0, max(0, tiles.size - 1))
        val t = tiles.getOrNull(at)
        if (t == null || t.width == 0 || isLayoutRequested) wantFocus = at else t.requestFocus()
    }

    /** D-pad by index instead of the framework's geometric search. False when the move leaves the grid upwards. */
    fun navigate(e: KeyEvent): Boolean {
        val key = e.keyCode
        val i = focused() ?: return false
        if (key == KeyEvent.KEYCODE_DPAD_UP && i < SPAN) return false
        val to = step(i, key)
        if (to != i) { context.tick(e); tiles[to].requestFocus() }
        return true
    }

    private fun step(i: Int, key: Int) = when (key) {
        KeyEvent.KEYCODE_DPAD_LEFT -> if (i % SPAN > 0) i - 1 else i
        KeyEvent.KEYCODE_DPAD_RIGHT -> if (i % SPAN < SPAN - 1 && i + 1 < items.size) i + 1 else i
        KeyEvent.KEYCODE_DPAD_UP -> if (i >= SPAN) i - SPAN else i
        KeyEvent.KEYCODE_DPAD_DOWN -> if (i / SPAN < rows - 1) min(i + SPAN, items.size - 1) else i
        else -> i
    }

    /** Move mode: takes tile [from] one step; the tiles in between slide into their new slots. */
    fun move(from: Int, key: Int): Int {
        // Left and right run on across row ends here, so a tile can reach any slot with them.
        val to = when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> max(0, from - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> min(items.size - 1, from + 1)
            else -> step(from, key)
        }
        if (to == from) return from
        items = items.toMutableList().apply { add(to, removeAt(from)) }
        tiles.add(to, tiles.removeAt(from))
        for (i in min(from, to)..max(from, to)) {
            val t = tiles[i]
            val x = t.x; val y = t.y
            place(i)
            t.x = x; t.y = y
            t.animate().translationX(0f).translationY(0f).setDuration(MOVE_MS).setInterpolator(Spring.EASE).start()
        }
        lastFocus = to
        scrollToRow(to / SPAN)
        return to
    }

    fun atTop() = scroll.target == 0f

    /**
     * The first two rows sit under the greeting. Going further down brings the rows to the top of the screen, and from
     * there on it scrolls only as far as the focused row needs. Back on the first row, the greeting returns.
     */
    private fun scrollToRow(row: Int) {
        val up = rowTop(0) - dp(TOP)
        val now = scroll.target.toInt()
        val top = rowTop(row) - dp(TOP); val bottom = rowTop(row) + tileH + dp(BOTTOM) - screenH
        val to = when {
            row == 0 || (now == 0 && bottom <= 0) -> 0
            else -> now.coerceIn(max(up, bottom), max(max(up, bottom), top))
        }
        if (to.toFloat() != scroll.target) scroll.to(to.toFloat())
    }

    private fun applyShift(s: Float) {
        translationY = -s
        val t = (s / (rowTop(0) - dp(TOP))).coerceIn(0f, 1f)
        header.alpha = (1f - t * 2f).coerceAtLeast(0f)
        onProgress(t)
    }

    companion object {
        const val SPAN = 4
        const val FOCUS_SCALE = 1.07f
        // The layout in dp, on the 960 x 540 dp canvas every TV reports.
        const val TILE_W = 196.5f; const val TILE_H = 110f; const val RADIUS = 15f
        private const val GAP_X = 18f; private const val STEP_Y = 120f
        private const val HEADER_GAP = 32f
        /** Clear space kept above and below the rows once scrolled. */
        private const val TOP = 40f; private const val BOTTOM = 30f
        private const val LIFT = 7f
        private const val FOCUS_MS = 360L; private const val MOVE_MS = 300L; private const val SCROLL_RESPONSE = 0.42f

        private val TILE_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, RADIUS * v.resources.displayMetrics.density)
        }
    }
}
