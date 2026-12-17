package io.github.zhzy0077.katadroid.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import io.github.zhzy0077.katadroid.R
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import kotlin.math.min
import kotlin.math.roundToInt

internal fun winRatePercentages(blackWinRate: Float): Pair<Int, Int> {
    val black = blackWinRate.roundToInt().coerceIn(0, 100)
    return black to 100 - black
}

/** A compact recognized-position map and a black/white win-rate bar inside the draggable controls. */
internal class AssistantBoardPreviewView(context: Context) : View(context) {
    private var board: RecognizedBoard? = null
    private var blackWinRate: Float? = null
    private var quarterTurns = 0
    private var previewGrid = BoardCalibration(0f, 0f, 1f, 1f)
    private var scale = AssistantPreferences.DEFAULT_PANEL_SCALE
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(36, 53, 43)
        textAlign = Paint.Align.CENTER
    }

    fun update(
        board: RecognizedBoard?,
        analysis: PositionAnalysis?,
        quarterTurns: Int = 0,
        boardSize: Int = board?.boardSize ?: previewGrid.boardSize,
    ) {
        this.board = board
        this.quarterTurns = quarterTurns
        previewGrid = previewGrid.copy(boardSize = boardSize)
        blackWinRate = analysis?.blackWinRate?.coerceIn(0f, 100f)
        contentDescription = context.getString(
            R.string.assistant_preview_description,
            board?.blackCount ?: 0,
            board?.whiteCount ?: 0,
            board?.unknownCount ?: 0,
        )
        invalidate()
    }

    /** Resizes the preview (and the panel that wraps it) without touching the recognition frame. */
    fun setScaleFactor(value: Float) {
        val clamped = value.coerceIn(AssistantPreferences.MIN_PANEL_SCALE, AssistantPreferences.MAX_PANEL_SCALE)
        if (clamped == scale) return
        scale = clamped
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(scaled(120), scaled(146))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        textPaint.textSize = sp(9)
        val side = min(width - sp(14), sp(106))
        val left = (width - side) / 2f
        val top = sp(4)
        drawBoard(canvas, left, top, side)
        val percentages = blackWinRate?.let(::winRatePercentages)
        val labelY = top + side + sp(17)
        textPaint.textAlign = Paint.Align.LEFT
        val blackText = percentages?.first?.toString() ?: "--"
        val whiteText = percentages?.second?.toString() ?: "--"
        canvas.drawText(context.getString(R.string.assistant_black_percent, blackText), left, labelY, textPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(context.getString(R.string.assistant_white_percent, whiteText), left + side, labelY, textPaint)
        val bar = RectF(left, labelY + sp(5), left + side, labelY + sp(17))
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(238, 238, 232)
        canvas.drawRoundRect(bar, bar.height() / 2f, bar.height() / 2f, paint)
        if (percentages != null) {
            paint.color = Color.rgb(32, 39, 35)
            canvas.drawRect(bar.left, bar.top, bar.left + bar.width() * percentages.first / 100f, bar.bottom, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = sp(1)
        paint.color = Color.rgb(90, 99, 92)
        canvas.drawRoundRect(bar, bar.height() / 2f, bar.height() / 2f, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawBoard(canvas: Canvas, left: Float, top: Float, side: Float) {
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(216, 174, 108)
        canvas.drawRoundRect(RectF(left, top, left + side, top + side), sp(5), sp(5), paint)
        paint.color = Color.rgb(91, 70, 42)
        paint.strokeWidth = 1f
        val boardSize = previewGrid.boardSize
        val intervals = boardSize - 1
        val spacing = side / intervals
        for (index in 0 until boardSize) {
            val offset = index * spacing
            canvas.drawLine(left + offset, top, left + offset, top + side, paint)
            canvas.drawLine(left, top + offset, left + side, top + offset, paint)
        }
        val stones = board
        if (stones == null) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = sp(12)
            canvas.drawText(context.getString(R.string.assistant_preview_waiting), left + side / 2f, top + side / 2f, textPaint)
            return
        }
        val radius = spacing * 0.43f
        for (move in stones.colors.indices) {
            val color = stones.colors[move]
            if (color == 0) continue
            val point = previewGrid.point(move, intervals, intervals, quarterTurns)
            val x = left + point.x * spacing
            val y = top + point.y * spacing
            paint.style = Paint.Style.FILL
            paint.color = when (color) {
                1 -> Color.rgb(24, 27, 25)
                2 -> Color.rgb(248, 247, 239)
                else -> Color.rgb(239, 145, 45)
            }
            canvas.drawCircle(x, y, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.color = if (color == 3) Color.rgb(118, 59, 12) else Color.rgb(72, 73, 67)
            canvas.drawCircle(x, y, radius, paint)
            if (color == 3) {
                canvas.drawLine(x - radius * .45f, y - radius * .45f, x + radius * .45f, y + radius * .45f, paint)
                canvas.drawLine(x - radius * .45f, y + radius * .45f, x + radius * .45f, y - radius * .45f, paint)
            }
        }
        paint.style = Paint.Style.FILL
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun scaled(value: Int) = (dp(value) * scale).roundToInt()

    private fun sp(value: Int) = dp(value) * scale
}
