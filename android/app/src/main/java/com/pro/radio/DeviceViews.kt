package com.pro.radio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Ribbed channel knob (top-right in the reference photo). */
class RibbedKnobView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val body = Paint().apply { color = 0xFF171B20.toInt(); isAntiAlias = true }
    private val rib = Paint().apply { color = 0xFF3A424C.toInt(); isAntiAlias = true }
    private val mark = Paint().apply { color = 0xFFE8C65A.toInt(); isAntiAlias = true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        canvas.drawRoundRect(0f, 6 * d, width.toFloat(), height.toFloat(), 8 * d, 8 * d, body)
        val step = 7 * d
        var x = step / 2
        while (x < width) {
            canvas.drawRoundRect(x, 10 * d, x + 3 * d, height - 4 * d, 2 * d, 2 * d, rib)
            x += step
        }
        canvas.drawRoundRect(width / 2f - 2 * d, 0f, width / 2f + 2 * d, 14 * d, 2 * d, 2 * d, mark)
    }
}

/** Horizontal speaker slats below the MENU/▲/▼/OK row (reference photo). */
class SpeakerSlatsView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val slat = Paint().apply { color = 0xFF05070A.toInt(); isAntiAlias = true }
    private val edge = Paint().apply { color = 0xFF39424D.toInt(); isAntiAlias = true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val rows = 5
        val gap = height / rows.toFloat()
        for (i in 0 until rows) {
            val top = i * gap + gap * 0.28f
            val bottom = i * gap + gap * 0.72f
            // slight trapezoid feel: inset grows toward the middle rows
            val inset = (if (i < rows / 2) i else rows - 1 - i) * 4 * d
            canvas.drawRoundRect(inset, top, width - inset, bottom, 6 * d, 6 * d, slat)
            canvas.drawRoundRect(inset, bottom - 2 * d, width - inset, bottom, 2 * d, 2 * d, edge)
        }
    }
}
