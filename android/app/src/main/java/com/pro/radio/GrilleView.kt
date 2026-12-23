package com.pro.radio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Speaker grille: dot pattern like the approved handset design. */
class GrilleView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val bg = Paint().apply { color = 0xFF20252C.toInt() }
    private val dot = Paint().apply { color = 0xFF05070A.toInt(); isAntiAlias = true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = 18f * resources.displayMetrics.density
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bg)
        val step = 17f * resources.displayMetrics.density
        val rad = 3.2f * resources.displayMetrics.density
        var y = step / 2
        while (y < height) {
            var x = step / 2
            while (x < width) {
                canvas.drawCircle(x, y, rad, dot)
                x += step
            }
            y += step
        }
    }
}
