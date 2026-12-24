package com.example.camaiapi.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Тёмная выезжающая снизу панель: карточки вариантов и сегментированные переключатели. */
class BottomSheet(private val context: Context, private val title: String) {
    private val accent = 0xFFFFD60A.toInt()
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val dialog = Dialog(context)

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(2), stroke)
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun add(view: View, top: Int = 8) {
        content.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    /** Убирает всё, кроме заголовка: для перерисовки после выбора. */
    fun clear() {
        content.removeAllViews()
        val handle = View(context).apply { background = round(0x66FFFFFF, 3) }
        content.addView(handle, LinearLayout.LayoutParams(dp(36), dp(5)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        add(label(title, 20f, Color.WHITE, true), 12)
    }

    fun section(text: String) = add(label(text.uppercase(), 12f, 0x99FFFFFF.toInt(), true), 16)

    fun card(name: String, description: String, selected: Boolean, onClick: () -> Unit) {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = round(if (selected) 0x33FFD60A else 0x1FFFFFFF, 16, if (selected) accent else 0)
            setOnClickListener { onClick() }
        }
        card.addView(label(if (selected) "✓  $name" else name, 16f, if (selected) accent else Color.WHITE, true))
        card.addView(label(description, 13f, 0xB3FFFFFF.toInt()))
        add(card)
    }

    fun segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val row = LinearLayout(context).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = round(0x1FFFFFFF, 12)
        }
        options.forEachIndexed { i, text ->
            val item = label(text, 14f, if (i == selected) Color.BLACK else Color.WHITE, i == selected).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                if (i == selected) background = round(accent, 10)
                setOnClickListener { onSelect(i) }
            }
            row.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        add(row)
    }

    fun dismiss() = dialog.dismiss()

    fun show(build: BottomSheet.() -> Unit) {
        clear()
        build()
        val scroll = ScrollView(context).apply {
            background = GradientDrawable().apply {
                setColor(0xF21C1C1E.toInt())
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            content.setPadding(dp(16), dp(10), dp(16), dp(28))
            addView(content)
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply { windowAnimations = android.R.style.Animation_InputMethod }
        }
        dialog.show()
    }
}
