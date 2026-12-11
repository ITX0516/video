package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import io.github.zhzy0077.katadroid.engine.AnalysisPosition
import io.github.zhzy0077.katadroid.engine.GoRules
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val CENTER_RADIUS = 0.30f
private const val RING_RADIUS = 0.60f
private const val CENTER_SAMPLES = 21
private const val RING_SAMPLES = 24
private const val MIN_OCCUPANCY_CONTRAST = 16f
private const val MAX_OCCUPANCY_THRESHOLD = 30f
private const val BLACK_MAX_LUMINANCE = 100f
private const val WHITE_MIN_LUMINANCE = 180f
private const val MAX_WHITE_SATURATION = 0.30f
// Capture boxes and last-move triangles are saturated colors, not black/white stones.
private const val MARKER_MIN_SATURATION = 0.40f
private const val MARKER_MIN_LUMINANCE = 55f
private const val MARKER_MAX_LUMINANCE = 205f

enum class NextPlayerMode { AUTO, BLACK, WHITE }

/** Color 3 is deliberately unknown, not empty: it is visible in the preview and blocks candidates. */
data class RecognizedBoard(val colors: List<Int>, val boardSize: Int = 19) {
    init {
        require(boardSize in SUPPORTED_BOARD_SIZES) { "Board size must be 9, 13, or 19" }
        require(colors.size == boardSize * boardSize) { "Board colors must match the selected board size" }
        require(colors.all { it in 0..3 }) { "Intersection colors must be 0, 1, 2, or 3 (unknown)" }
    }

    val pass: Int get() = boardSize * boardSize
    val blackCount: Int get() = colors.count { it == 1 }
    val whiteCount: Int get() = colors.count { it == 2 }
    val unknownCount: Int get() = colors.count { it == 3 }

    fun isEmptyBoard() = blackCount == 0 && whiteCount == 0 && unknownCount == 0

    fun isCertainlyEmpty(move: Int) = move in colors.indices && colors[move] == 0

    /** Our own candidate markers cover these crossings, so their previous value is kept. */
    fun keepProtected(previous: RecognizedBoard?, protectedMoves: Set<Int>): RecognizedBoard {
        val base = previous ?: return this
        if (protectedMoves.isEmpty()) return this
        return copy(colors = colors.mapIndexed { index, color ->
            if (index in protectedMoves) base.colors[index] else color
        })
    }

    fun filterUnsafeCandidates(analysis: PositionAnalysis): PositionAnalysis = analysis.copy(
        candidates = analysis.candidates.filter { it.move == pass || isCertainlyEmpty(it.move) },
    )

    /**
     * Unknown intersections are treated as empty for analysis (a capture is the common cause) and
     * stay excluded from candidate projection. The preview still highlights them for review.
     */
    fun toPosition(mode: NextPlayerMode, rules: GoRules, komi: Float): AnalysisPosition {
        val initialPlayer = when (mode) {
            NextPlayerMode.BLACK -> 1
            NextPlayerMode.WHITE -> 2
            NextPlayerMode.AUTO -> if (blackCount == whiteCount + 1) 2 else 1
        }
        return AnalysisPosition(
            moves = emptyList(),
            komi = komi,
            rules = rules,
            initialBlack = colors.indices.filter { colors[it] == 1 },
            initialWhite = colors.indices.filter { colors[it] == 2 },
            initialPlayer = initialPlayer,
            boardSize = boardSize,
        )
    }
}

object BoardRecognizer {
    fun recognize(
        bitmap: Bitmap,
        calibration: BoardCalibration,
        quarterTurns: Int = 0,
    ): RecognizedBoard = recognize(bitmap.width, bitmap.height, calibration, quarterTurns) { x, y ->
        bitmap.getPixel(x, y)
    }

    fun recognize(
        width: Int,
        height: Int,
        calibration: BoardCalibration,
        quarterTurns: Int = 0,
        pixel: (x: Int, y: Int) -> Int,
    ): RecognizedBoard {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        val boardWidth = (calibration.right - calibration.left) * width
        val boardHeight = (calibration.bottom - calibration.top) * height
        val boardSize = calibration.boardSize
        val area = boardSize * boardSize
        val gridSpacing = min(boardWidth, boardHeight) / (boardSize - 1)
        val centerRadius = gridSpacing * CENTER_RADIUS
        val ringRadius = gridSpacing * RING_RADIUS
        val samples = Array(area) { move ->
            sampleIntersection(pixel, width, height, calibration.point(move, width, height, quarterTurns),
                centerRadius, ringRadius)
        }
        // Empty crossings provide a robust estimate of local sampling noise. Stones remain outliers.
        val noise = median(FloatArray(area) { samples[it].contrast })
        val occupancyThreshold = (noise * 2f + 10f)
            .coerceIn(MIN_OCCUPANCY_CONTRAST, MAX_OCCUPANCY_THRESHOLD)
        val colors = IntArray(area)
        for (move in 0 until area) {
            val value = samples[move]
            val darkContrast = value.ringLuminance - value.centerLuminance
            val lightContrast = -darkContrast
            colors[move] = when {
                // Stones are dark or bright disks. Anything else with contrast is occupied but uncertain.
                darkContrast >= occupancyThreshold && value.centerLuminance <= BLACK_MAX_LUMINANCE -> 1
                lightContrast >= occupancyThreshold && value.centerLuminance >= WHITE_MIN_LUMINANCE &&
                    value.centerSaturation <= MAX_WHITE_SATURATION -> 2
                // A saturated mid-tone mark (capture box, last-move triangle) sits on an empty point.
                value.contrast >= occupancyThreshold && value.centerSaturation >= MARKER_MIN_SATURATION &&
                    value.centerLuminance >= MARKER_MIN_LUMINANCE &&
                    value.centerLuminance <= MARKER_MAX_LUMINANCE -> 0
                value.contrast >= occupancyThreshold -> 3
                else -> 0
            }
        }
        return RecognizedBoard(colors.asList(), boardSize)
    }

    private data class IntersectionSample(
        val centerLuminance: Float,
        val centerSaturation: Float,
        val ringLuminance: Float,
    ) {
        val contrast: Float get() = abs(centerLuminance - ringLuminance)
    }

    private fun sampleIntersection(
        pixel: (x: Int, y: Int) -> Int,
        width: Int,
        height: Int,
        center: ScreenPoint,
        centerRadius: Float,
        ringRadius: Float,
    ): IntersectionSample {
        val centerLuminances = FloatArray(CENTER_SAMPLES)
        val centerSaturations = FloatArray(CENTER_SAMPLES)
        val ringLuminances = FloatArray(RING_SAMPLES)
        var index = 0
        for (gridY in -2..2) {
            for (gridX in -2..2) {
                if (gridX * gridX + gridY * gridY > 5) continue
                val color = sample(
                    pixel, width, height,
                    center.x + gridX * centerRadius / 2.25f,
                    center.y + gridY * centerRadius / 2.25f,
                )
                centerLuminances[index] = luminance(color)
                centerSaturations[index] = saturation(color)
                index++
            }
        }
        for (sampleIndex in 0 until RING_SAMPLES) {
            val angle = 2.0 * PI * sampleIndex / RING_SAMPLES
            val color = sample(
                pixel, width, height,
                center.x + (cos(angle) * ringRadius).toFloat(),
                center.y + (sin(angle) * ringRadius).toFloat(),
            )
            ringLuminances[sampleIndex] = luminance(color)
        }
        return IntersectionSample(median(centerLuminances), median(centerSaturations), median(ringLuminances))
    }

    private fun sample(
        pixel: (x: Int, y: Int) -> Int,
        width: Int,
        height: Int,
        x: Float,
        y: Float,
    ): Int {
        val clampedX = x.roundToInt().coerceIn(0, width - 1)
        val clampedY = y.roundToInt().coerceIn(0, height - 1)
        return pixel(clampedX, clampedY)
    }

    private fun luminance(color: Int): Float {
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        return 0.299f * red + 0.587f * green + 0.114f * blue
    }

    private fun saturation(color: Int): Float {
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        val maximum = max(red, max(green, blue))
        if (maximum == 0) return 0f
        return (maximum - min(red, min(green, blue))).toFloat() / maximum
    }

    private fun median(values: FloatArray): Float {
        values.sort()
        val middle = values.size / 2
        return if (values.size % 2 == 0) (values[middle - 1] + values[middle]) / 2f else values[middle]
    }
}
