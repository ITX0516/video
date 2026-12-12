package io.github.zhzy0077.katadroid.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.graphics.toArgb
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import io.github.zhzy0077.katadroid.ui.record.candidateColor
import io.github.zhzy0077.katadroid.ui.record.candidateTextColor
import kotlin.math.hypot
import kotlin.math.min

/** A passive projection surface. It accepts touches only while the two corners are calibrated. */
internal class AssistantOverlayView(context: Context) : View(context) {
    private var calibration = BoardCalibration(.05f, .2f, .95f, .8f)
    private var quarterTurns = 0
    private var analysis: PositionAnalysis? = null
    private var board: RecognizedBoard? = null
    private var showCandidates = true
    private var hintMode = AssistantHintMode.FULL
    private var calibrating = false
    private var draggedCorner = -1
    var onCalibrationChanged: ((BoardCalibration) -> Unit)? = null

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 45, 160, 105)
        strokeWidth = 2f
    }

    fun update(
        calibration: BoardCalibration,
        quarterTurns: Int,
        board: RecognizedBoard?,
        analysis: PositionAnalysis?,
        showCandidates: Boolean,
        hintMode: AssistantHintMode = AssistantHintMode.FULL,
    ) {
        this.calibration = calibration
        this.quarterTurns = quarterTurns
        this.board = board
        this.analysis = analysis
        this.showCandidates = showCandidates
        this.hintMode = hintMode
        invalidate()
    }

    fun setCalibrating(value: Boolean) {
        calibrating = value
        draggedCorner = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (calibrating) drawCalibration(canvas)
        else if (showCandidates) when (hintMode) {
            AssistantHintMode.FULL -> drawCandidates(canvas)
            AssistantHintMode.AREA -> drawAreaHint(canvas)
            AssistantHintMode.OFF -> Unit
        }
    }

    /**
     * A translucent ring around the best move without an exact marker, so the player still has to
     * find the precise intersection. The tint is saturated on purpose: the recogniser treats a
     * saturated patch as an empty board crossing, so the hint cannot be misread as a stone.
     */
    private fun drawAreaHint(canvas: Canvas) {
        val recognized = board ?: return
        val result = recognized.filterUnsafeCandidates(analysis ?: return)
        val best = result.candidates.firstOrNull() ?: return
        if (best.move !in recognized.colors.indices) return
        val intervals = calibration.boardSize - 1
        val spacing = min(
            (calibration.right - calibration.left) * width / intervals,
            (calibration.bottom - calibration.top) * height / intervals,
        )
        val point = calibration.point(best.move, width, height, quarterTurns)
        val radius = (spacing * 1.5f).coerceIn(dp(34f), dp(98f))
        markerPaint.style = Paint.Style.FILL
        markerPaint.color = Color.argb(54, 40, 196, 116)
        canvas.drawCircle(point.x, point.y, radius, markerPaint)
        outlinePaint.style = Paint.Style.STROKE
        outlinePaint.color = Color.argb(215, 40, 196, 116)
        outlinePaint.strokeWidth = 3f
        canvas.drawCircle(point.x, point.y, radius, outlinePaint)
        outlinePaint.color = Color.argb(120, 40, 196, 116)
        outlinePaint.strokeWidth = 1.5f
        canvas.drawCircle(point.x, point.y, radius * 1.18f, outlinePaint)
    }

    private fun drawCandidates(canvas: Canvas) {
        val recognized = board ?: return
        val result = recognized.filterUnsafeCandidates(analysis ?: return)
        val player = result.position.nextPlayer
        val bestWinRate = result.candidates.maxOfOrNull { it.winRateFor(player) } ?: return
        val intervals = calibration.boardSize - 1
        val horizontalSpacing = (calibration.right - calibration.left) * width / intervals
        val verticalSpacing = (calibration.bottom - calibration.top) * height / intervals
        val radius = (min(horizontalSpacing, verticalSpacing) * .32f).coerceIn(11f, 30f)
        textPaint.textSize = radius * .95f
        result.candidates.forEach { candidate ->
            if (candidate.move !in recognized.colors.indices) return@forEach
            val point = calibration.point(candidate.move, width, height, quarterTurns)
            val fill = candidateColor(candidate.winRateFor(player), bestWinRate).toArgb()
            markerPaint.color = fill
            canvas.drawCircle(point.x, point.y, radius, markerPaint)
            outlinePaint.color = if (candidate.label == "A") Color.WHITE else Color.argb(210, 25, 35, 28)
            outlinePaint.strokeWidth = if (candidate.label == "A") 3f else 2f
            canvas.drawCircle(point.x, point.y, radius, outlinePaint)
            textPaint.color = candidateTextColor(candidateColor(candidate.winRateFor(player), bestWinRate)).toArgb()
            canvas.drawText(candidate.label, point.x, point.y - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
        }
    }

    private fun drawCalibration(canvas: Canvas) {
        val left = calibration.left * width
        val top = calibration.top * height
        val right = calibration.right * width
        val bottom = calibration.bottom * height
        canvas.drawRect(left, top, right, bottom, gridPaint)
        for (index in 0 until calibration.boardSize) {
            val fraction = index.toFloat() / (calibration.boardSize - 1)
            val x = left + (right - left) * fraction
            val y = top + (bottom - top) * fraction
            canvas.drawLine(x, top, x, bottom, gridPaint)
            canvas.drawLine(left, y, right, y, gridPaint)
        }
        markerPaint.color = Color.argb(235, 35, 125, 205)
        canvas.drawCircle(left, top, 30f, markerPaint)
        canvas.drawCircle(right, bottom, 30f, markerPaint)
        outlinePaint.color = Color.WHITE
        outlinePaint.strokeWidth = 4f
        canvas.drawCircle(left, top, 30f, outlinePaint)
        canvas.drawCircle(right, bottom, 30f, outlinePaint)
        textPaint.color = Color.WHITE
        textPaint.textSize = 28f
        canvas.drawText("1", left, top - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
        canvas.drawText("2", right, bottom - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!calibrating) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val left = calibration.left * width
                val top = calibration.top * height
                val right = calibration.right * width
                val bottom = calibration.bottom * height
                val firstDistance = hypot(event.x - left, event.y - top)
                val secondDistance = hypot(event.x - right, event.y - bottom)
                draggedCorner = if (firstDistance <= secondDistance) 0 else 1
                moveCorner(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> moveCorner(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                moveCorner(event.x, event.y)
                onCalibrationChanged?.invoke(calibration)
                draggedCorner = -1
            }
            MotionEvent.ACTION_CANCEL -> draggedCorner = -1
        }
        return true
    }

    private fun moveCorner(x: Float, y: Float) {
        if (draggedCorner < 0 || width <= 0 || height <= 0) return
        val minWidth = 80f / width
        val minHeight = 80f / height
        calibration = if (draggedCorner == 0) {
            calibration.copy(
                left = (x / width).coerceIn(0f, calibration.right - minWidth),
                top = (y / height).coerceIn(0f, calibration.bottom - minHeight),
            )
        } else {
            calibration.copy(
                left = calibration.left,
                top = calibration.top,
                right = (x / width).coerceIn(calibration.left + minWidth, 1f),
                bottom = (y / height).coerceIn(calibration.top + minHeight, 1f),
            )
        }
        invalidate()
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density
}
