package dev.vr.tvlaunch

import android.app.Activity
import android.app.Dialog
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** A column of pills over the dimmed screen; the focused one turns solid. Back closes it. */
fun Activity.menu(title: String, rows: List<Pair<String, () -> Unit>>): Dialog? {
    if (rows.isEmpty() || isFinishing) return null
    val dialog = Dialog(this, R.style.Menu)
    val d = resources.displayMetrics.density
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (30 * d).roundToInt(), 0, (30 * d).roundToInt()) }
    list.addView(TextView(this, null, 0, R.style.MenuTitle).apply { text = title })
    rows.forEach { (label, act) ->
        list.addView(TextView(this, null, 0, R.style.MenuRow).apply {
            text = label
            setOnClickListener { dialog.dismiss(); act() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (6 * d).roundToInt() })
    }
    dialog.setContentView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(list) })
    dialog.window?.apply { setLayout((300 * d).roundToInt(), WRAP_CONTENT); setGravity(Gravity.CENTER) }
    // Moved by hand: the framework's own focus search always plays the full-volume system sound.
    dialog.setOnKeyListener { _, key, e ->
        val dir = when (key) { KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP; KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN; else -> return@setOnKeyListener false }
        if (e.action == KeyEvent.ACTION_DOWN) list.findFocus()?.let { at ->
            at.focusSearch(dir)?.takeIf { it !== at }?.let { tick(e); it.requestFocus() }
        }
        true
    }
    dialog.show()
    list.getChildAt(1).requestFocus()
    return dialog
}
