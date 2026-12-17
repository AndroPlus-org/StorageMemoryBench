package jp.androplus.bench

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Bar split into the four tiers, filled up to the metric's score (0..4). */
class ScoreBar(context: Context, private val score: Double, private val color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2
        paint.color = TRACK
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, paint)
        paint.color = color
        rect.set(0f, 0f, (w * score / Metric.TIERS).toFloat().coerceAtLeast(h), h)
        canvas.drawRoundRect(rect, r, r, paint)
        paint.color = Color.WHITE
        for (i in 1 until Metric.TIERS) {
            val x = w * i / Metric.TIERS
            canvas.drawRect(x - 1.5f, 0f, x + 1.5f, h, paint)
        }
    }

    private companion object {
        val TRACK = Color.rgb(0xE4, 0xE6, 0xEA)
    }
}
