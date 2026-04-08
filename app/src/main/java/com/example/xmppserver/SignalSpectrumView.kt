package com.example.xmppserver

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.xmppserver.audio.MicSpectrumFrame
import kotlin.math.log10
import kotlin.math.max

class SignalSpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val HISTORY_COLUMNS = 140
        const val FRAME_INTERVAL_MS = 70
        const val HISTORY_SECONDS = (HISTORY_COLUMNS * FRAME_INTERVAL_MS) / 1000f
        private const val DB_MIN = -72f
        private const val DB_MAX = 0f
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#233238")
        strokeWidth = resources.displayMetrics.density
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2F454D")
        strokeWidth = resources.displayMetrics.density * 1.2f
    }
    private val rmsLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#4DD0E1")
        strokeWidth = resources.displayMetrics.density * 2f
    }
    private val peakLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FFD54F")
        strokeWidth = resources.displayMetrics.density * 1.7f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F3A43")
        alpha = 92
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88AAB5")
        textSize = resources.displayMetrics.scaledDensity * 10f
    }

    private val historyRmsDb = FloatArray(HISTORY_COLUMNS) { DB_MIN }
    private val historyPeakDb = FloatArray(HISTORY_COLUMNS) { DB_MIN }
    private var historyIndex = 0
    private var historyCount = 0
    private var rms = 0f
    private var peak = 0f
    private var active = false

    fun submitFrame(frame: MicSpectrumFrame) {
        historyRmsDb[historyIndex] = amplitudeToDb(frame.rms)
        historyPeakDb[historyIndex] = amplitudeToDb(frame.peak)
        historyIndex = (historyIndex + 1) % HISTORY_COLUMNS
        historyCount = (historyCount + 1).coerceAtMost(HISTORY_COLUMNS)
        rms = frame.rms
        peak = frame.peak
        active = frame.active
        postInvalidateOnAnimation()
    }

    fun clear() {
        historyRmsDb.fill(DB_MIN)
        historyPeakDb.fill(DB_MIN)
        historyIndex = 0
        historyCount = 0
        rms = 0f
        peak = 0f
        active = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val contentLeft = paddingLeft.toFloat()
        val contentTop = paddingTop.toFloat()
        val contentRight = viewWidth - paddingRight
        val contentBottom = viewHeight - paddingBottom
        val contentWidth = contentRight - contentLeft
        val contentHeight = contentBottom - contentTop
        if (contentWidth <= 0f || contentHeight <= 0f) return

        drawGrid(canvas, contentLeft, contentTop, contentRight, contentBottom, contentWidth, contentHeight)

        if (historyCount <= 0) return

        val stepX = if (HISTORY_COLUMNS > 1) contentWidth / (HISTORY_COLUMNS - 1) else contentWidth
        val startColumn = HISTORY_COLUMNS - historyCount
        val oldestIndex = if (historyCount < HISTORY_COLUMNS) 0 else historyIndex

        var previousRmsX = 0f
        var previousRmsY = 0f
        var previousPeakX = 0f
        var previousPeakY = 0f
        var hasPrevious = false

        for (column in 0 until historyCount) {
            val sourceIndex = (oldestIndex + column) % HISTORY_COLUMNS
            val x = contentLeft + ((startColumn + column) * stepX)
            val rmsY = dbToY(historyRmsDb[sourceIndex], contentTop, contentBottom)
            val peakY = dbToY(historyPeakDb[sourceIndex], contentTop, contentBottom)

            canvas.drawLine(x, contentBottom, x, rmsY, fillPaint)

            if (hasPrevious) {
                canvas.drawLine(previousRmsX, previousRmsY, x, rmsY, rmsLinePaint)
                canvas.drawLine(previousPeakX, previousPeakY, x, peakY, peakLinePaint)
            }

            previousRmsX = x
            previousRmsY = rmsY
            previousPeakX = x
            previousPeakY = peakY
            hasPrevious = true
        }

        if (hasPrevious) {
            canvas.drawCircle(previousRmsX, previousRmsY, resources.displayMetrics.density * 2.4f, rmsLinePaint)
            canvas.drawCircle(previousPeakX, previousPeakY, resources.displayMetrics.density * 2.2f, peakLinePaint)
        }
    }

    private fun drawGrid(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        width: Float,
        height: Float
    ) {
        val dbLevels = floatArrayOf(0f, -12f, -24f, -36f, -48f, -60f, -72f)
        for (db in dbLevels) {
            val y = dbToY(db, top, bottom)
            canvas.drawLine(left, y, right, y, gridPaint)
            canvas.drawText(
                "${db.toInt()} dB",
                left + resources.displayMetrics.density * 4f,
                y - resources.displayMetrics.density * 2f,
                labelPaint
            )
        }

        val verticalLines = 7
        for (index in 1 until verticalLines) {
            val x = left + (width * index / verticalLines)
            canvas.drawLine(x, top, x, bottom, gridPaint)
        }

        canvas.drawText(
            String.format("%.1fs ago", HISTORY_SECONDS),
            left + resources.displayMetrics.density * 4f,
            bottom - resources.displayMetrics.density * 4f,
            labelPaint
        )
        val nowLabel = "now"
        canvas.drawText(
            nowLabel,
            right - labelPaint.measureText(nowLabel) - resources.displayMetrics.density * 4f,
            bottom - resources.displayMetrics.density * 4f,
            labelPaint
        )

        framePaint.alpha = if (active || rms > 0.01f) 255 else 180
        canvas.drawRoundRect(
            left,
            top,
            right,
            bottom,
            resources.displayMetrics.density * 10f,
            resources.displayMetrics.density * 10f,
            framePaint
        )
    }

    private fun dbToY(db: Float, top: Float, bottom: Float): Float {
        val normalized = ((db.coerceIn(DB_MIN, DB_MAX) - DB_MIN) / (DB_MAX - DB_MIN)).coerceIn(0f, 1f)
        return bottom - ((bottom - top) * normalized)
    }

    private fun amplitudeToDb(amplitude: Float): Float {
        val safeAmplitude = max(amplitude, 1e-5f)
        return (20.0 * log10(safeAmplitude.toDouble())).toFloat().coerceIn(DB_MIN, DB_MAX)
    }
}
