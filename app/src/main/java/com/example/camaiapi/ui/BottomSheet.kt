package com.example.camaiapi.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.annotation.SuppressLint
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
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
    private var expanded = false
    private var builder: (BottomSheet.() -> Unit)? = null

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
        content.addView(handle(), LinearLayout.LayoutParams(-1, dp(30)))
        add(label(title, 20f, Color.WHITE, true), 12)
    }

    /** Полоска: потянуть вниз — спрятать панель, вверх — показать дополнительные настройки. */
    @SuppressLint("ClickableViewAccessibility")
    private fun handle(): View {
        val area = FrameLayout(context)
        val bar = View(context).apply { background = round(0x88FFFFFF.toInt(), 3) }
        area.addView(bar, FrameLayout.LayoutParams(dp(44), dp(5), Gravity.CENTER))
        var startY = 0f
        area.setOnTouchListener { view, e ->
            val moved = e.rawY - startY
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = e.rawY
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> content.translationY = moved.coerceAtLeast(0f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    content.animate().translationY(0f).setDuration(150).start()
                    if (moved > dp(90) || (moved > dp(30) && !expanded)) {
                        dialog.dismiss()
                    } else if (moved > dp(30) || (moved < -dp(24) && !expanded)) {
                        expanded = moved < 0
                        redraw()
                    }
                }
            }
            true
        }
        return area
    }

    private fun redraw() {
        val build = builder ?: return
        clear()
        build()
    }

    /** Настройки, которые видны только когда полоску потянули вверх. */
    fun extra(build: BottomSheet.() -> Unit) {
        if (expanded) build() else note("⌃ Потяни полоску вверх — дополнительные настройки")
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

    fun note(text: String) = add(label(text, 13f, 0xB3FFFFFF.toInt()), 6)

    /** Ползунок-переключатель; [active] = false — показан, но не двигается. */
    fun segmented(options: List<String>, selected: Int, active: Boolean = true, onSelect: (Int) -> Unit) {
        add(SliderSelector(context, options, selected, active, onSelect))
    }

    fun dismiss() = dialog.dismiss()

    fun show(build: BottomSheet.() -> Unit) {
        builder = build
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
