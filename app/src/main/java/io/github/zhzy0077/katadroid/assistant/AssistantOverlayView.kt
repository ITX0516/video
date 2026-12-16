package io.github.zhzy0077.katadroid.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.graphics.toArgb
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import io.github.zhzy0077.katadroid.ui.record.candidateColor
import io.github.zhzy0077.katadroid.ui.record.candidateTextColor
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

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

    // Crossings our own guidance is painting right now (move markers in full mode, mist in area
    // mode). Captured frames contain this overlay, so the recogniser must be told which crossings
    // to keep instead of reading the overlay back as a change.
    @Volatile private var annotationMoves: Set<Int> = emptySet()

    /** Intersections the overlay is painting; a captured frame shows them, so recognition keeps
     *  their previous value rather than mistaking the tint for a stone. */
    fun drawnMoves(): Set<Int> = annotationMoves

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
        annotationMoves = when {
            calibrating -> {
                drawCalibration(canvas)
                emptySet()
            }
            !showCandidates -> emptySet()
            hintMode == AssistantHintMode.FULL -> drawCandidates(canvas)
            hintMode == AssistantHintMode.AREA -> drawAreaHint(canvas)
            else -> emptySet()
        }
    }

    /**
     * A diffuse, irregular fog bank over the region where the top candidates cluster. Several soft
     * radial blobs overlap with no crisp outline or single centre, so the hint suggests an area
     * without pinpointing the exact best intersection. The tint is saturated on purpose: the
     * recogniser treats a saturated patch as an empty board crossing, so the fog cannot be misread
     * as a stone.
     */
    private fun drawAreaHint(canvas: Canvas): Set<Int> {
        val recognized = board ?: return emptySet()
        val result = recognized.filterUnsafeCandidates(analysis ?: return emptySet())
        val candidateMoves = result.candidates.map { it.move }
            .filter { it in recognized.colors.indices }
        if (candidateMoves.isEmpty()) return emptySet()
        val intervals = calibration.boardSize - 1
        val spacing = min(
            (calibration.right - calibration.left) * width / intervals,
            (calibration.bottom - calibration.top) * height / intervals,
        )
        // Centre the fog on the candidate cluster, not on the single best move, and size it from
        // how spread out the candidates are so it reads as a region, not a pinpoint.
        val points = candidateMoves.map { calibration.point(it, width, height, quarterTurns) }
        val cx = points.map { it.x }.average().toFloat()
        val cy = points.map { it.y }.average().toFloat()
        val spread = points.maxOfOrNull { hypot(it.x - cx, it.y - cy) } ?: 0f
        val baseRadius = (spread * 1.5f + spacing * 0.95f).coerceIn(dp(44f), dp(130f))
        // Stable per position so the mist holds its shape while the board is unchanged.
        val rng = Random(candidateMoves.fold(1) { acc, move -> acc * 31 + move }.toLong())
        // Four overlapping blobs of varying size and offset build an irregular mist. Every blob,
        // including the first, is pushed away from the cluster centre so none of them sits exactly
        // on the best move.
        val blobs = 4
        val bank = ArrayList<FogBlob>(blobs)
        for (i in 0 until blobs) {
            val angle = (i.toFloat() / blobs) * 2f * Math.PI.toFloat() + rng.nextFloat() * 0.9f
            val offset = baseRadius * (0.22f + rng.nextFloat() * 0.4f)
            val radius = baseRadius * (0.62f + rng.nextFloat() * 0.58f)
            val peakAlpha = if (i == 0) 44 else (26 + rng.nextFloat() * 18).toInt()
            bank += FogBlob(cx + cos(angle) * offset, cy + sin(angle) * offset, radius, peakAlpha)
        }
        markerPaint.style = Paint.Style.FILL
        try {
            for (blob in bank) {
                markerPaint.shader = RadialGradient(
                    blob.x, blob.y, blob.radius,
                    intArrayOf(Color.argb(blob.alpha, 40, 196, 116), Color.argb(0, 40, 196, 116)),
                    null, Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(blob.x, blob.y, blob.radius, markerPaint)
            }
        } finally {
            markerPaint.shader = null
        }
        // The mist tints every crossing inside a blob. Report them so the recogniser keeps their
        // previous value instead of reading the tint back as a board change, which reset the
        // analysis, cleared the mist and looped "waiting → analyzing → annotate".
        val covered = HashSet<Int>()
        for (move in 0 until calibration.boardSize * calibration.boardSize) {
            val point = calibration.point(move, width, height, quarterTurns)
            if (bank.any { hypot(point.x - it.x, point.y - it.y) <= it.radius }) covered.add(move)
        }
        return covered
    }

    private fun drawCandidates(canvas: Canvas): Set<Int> {
        val recognized = board ?: return emptySet()
        val result = recognized.filterUnsafeCandidates(analysis ?: return emptySet())
        val player = result.position.nextPlayer
        val bestWinRate = result.candidates.maxOfOrNull { it.winRateFor(player) } ?: return emptySet()
        val intervals = calibration.boardSize - 1
        val horizontalSpacing = (calibration.right - calibration.left) * width / intervals
        val verticalSpacing = (calibration.bottom - calibration.top) * height / intervals
        val radius = (min(horizontalSpacing, verticalSpacing) * .32f).coerceIn(11f, 30f)
        textPaint.textSize = radius * .95f
        val drawn = HashSet<Int>()
        result.candidates.forEach { candidate ->
            if (candidate.move !in recognized.colors.indices) return@forEach
            drawn.add(candidate.move)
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
        return drawn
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

    private class FogBlob(val x: Float, val y: Float, val radius: Float, val alpha: Int)
}
