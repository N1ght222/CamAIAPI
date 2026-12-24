package com.example.camaiapi.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.example.camaiapi.video.Luts
import java.io.File
import java.util.concurrent.Executors

/** Лента LUT: каждая миниатюра — текущий кадр с этим LUT. Последняя плитка загружает свой .cube. */
class LutStrip(context: Context) : HorizontalScrollView(context) {
    private val row = LinearLayout(context)
    private val executor = Executors.newSingleThreadExecutor()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    init {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(0x99000000.toInt())
        row.setPadding(dp(6), dp(8), dp(6), dp(6))
        addView(row)
    }

    private fun frameDrawable(selected: Boolean) = GradientDrawable().apply {
        setColor(0x33FFFFFF)
        cornerRadius = dp(10).toFloat()
        if (selected) setStroke(dp(3), 0xFFFFD60A.toInt())
    }

    private fun tile(name: String): Pair<LinearLayout, ImageView> {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setPadding(dp(3), dp(3), dp(3), dp(3))
            clipToOutline = true
        }
        val text = TextView(context).apply {
            this.text = name
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        box.addView(image, LinearLayout.LayoutParams(dp(68), dp(84)))
        box.addView(text, LinearLayout.LayoutParams(dp(72), -2))
        row.addView(box, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(3); marginEnd = dp(3) })
        return box to image
    }

    fun show(frame: Bitmap, dir: File, current: String, onSelect: (String) -> Unit, onImport: () -> Unit) {
        row.removeAllViews()
        val images = mutableListOf<Pair<String, ImageView>>()
        for (name in Luts.names(dir)) {
            val (box, image) = tile(name)
            image.background = frameDrawable(name == current)
            images.add(name to image)
            box.setOnClickListener {
                for ((other, view) in images) view.background = frameDrawable(other == name)
                onSelect(name)
            }
            executor.execute {
                val lut = Luts.load(dir, name)
                val preview = if (lut == null) frame else Luts.apply(frame, lut)
                image.post { image.setImageBitmap(preview) }
            }
        }
        val (add, plus) = tile("Свой .cube")
        plus.background = frameDrawable(false)
        plus.scaleType = ImageView.ScaleType.CENTER
        plus.setImageResource(android.R.drawable.ic_input_add)
        add.setOnClickListener { onImport() }
    }
}
