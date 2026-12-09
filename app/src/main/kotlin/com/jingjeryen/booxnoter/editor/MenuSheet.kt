package com.jingjeryen.booxnoter.editor

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The editor's 選單 as a black-and-white sheet built for e-ink: a header, sections of large rows
 * separated by hairlines, a row of picture tiles (the page background), and a small footer.
 * Every tap closes the sheet first, then acts.
 */
class MenuSheet private constructor(private val activity: Activity) {
    private val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var dialog: AlertDialog

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics).toInt()

    private fun text(s: String, sp: Float, color: Int = BLACK, bold: Boolean = false) = TextView(activity).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rule() = View(activity).apply {
        setBackgroundColor(RULE)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
    }

    private fun act(action: () -> Unit) = View.OnClickListener { dialog.dismiss(); action() }

    fun header(title: String, subtitle: String) {
        body += LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(20f), dp(24f), dp(14f))
            this += text(title, 24f, bold = true)
            this += text(subtitle, 15f, GRAY)
        }
        body += View(activity).apply { setBackgroundColor(BLACK); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(2f)) }
    }

    fun section(label: String) {
        body += text(label, 14f, GRAY, bold = true).apply { setPadding(dp(24f), dp(18f), dp(24f), dp(6f)) }
    }

    /** One picture tile: [draw] paints the preview into a w×h canvas. */
    class Tile(val label: String, val selected: Boolean, val draw: (Canvas, Float, Float) -> Unit, val onClick: () -> Unit)

    fun tiles(list: List<Tile>) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18f), 0, dp(18f), dp(12f))
        }
        for (t in list) {
            row += LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                this += Preview(t).apply { layoutParams = LinearLayout.LayoutParams(dp(84f), dp(112f)) }
                this += text(t.label, 17f, if (t.selected) WHITE else BLACK, bold = t.selected).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10f), dp(2f), dp(10f), dp(2f))
                    if (t.selected) setBackgroundColor(BLACK)
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(6f) }
                }
                setOnClickListener(act(t.onClick))
            }
        }
        body += row
    }

    /** A large row: [title], and a grey [detail] line under it. */
    fun row(title: String, detail: String?, action: () -> Unit) {
        body += rule()
        body += LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(14f), dp(24f), dp(14f))
            this += text(title, 21f)
            detail?.let { this += text(it, 15f, GRAY) }
            setOnClickListener(act(action))
        }
    }

    fun footer(label: String, action: () -> Unit) {
        body += rule()
        body += LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24f), dp(6f), dp(8f), dp(6f))
            this += text(label, 13f, GRAY).apply {
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                setPadding(0, dp(10f), 0, dp(10f))
                setOnClickListener(act(action))
            }
            this += text("關閉", 19f, bold = true).apply {
                setPadding(dp(24f), dp(12f), dp(16f), dp(12f))
                setOnClickListener { dialog.dismiss() }
            }
        }
    }

    private inner class Preview(private val t: Tile) : View(activity) {
        private val border = Paint().apply { style = Paint.Style.STROKE; color = BLACK }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            c.save(); c.clipRect(0f, 0f, w, h); t.draw(c, w, h); c.restore()
            border.strokeWidth = if (t.selected) dp(3f).toFloat() else 1.5f
            val i = border.strokeWidth / 2
            c.drawRect(i, i, w - i, h - i, border)
        }
    }

    private operator fun android.view.ViewGroup.plusAssign(v: View) = addView(v)

    companion object {
        private const val BLACK = 0xFF000000.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val GRAY = 0xFF555555.toInt()
        private const val RULE = 0xFFBBBBBB.toInt()

        fun show(activity: Activity, build: MenuSheet.() -> Unit): AlertDialog {
            val sheet = MenuSheet(activity)
            sheet.build()
            val scroll = ScrollView(activity).apply { addView(sheet.body) }
            sheet.dialog = AlertDialog.Builder(activity).setView(scroll).create()
            sheet.dialog.show()
            return sheet.dialog
        }
    }
}
