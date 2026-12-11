package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import io.github.zhzy0077.katadroid.engine.AnalysisPosition
import io.github.zhzy0077.katadroid.engine.GoRules
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Stones fill most of a cell, so the disk stays well inside a stone even with a slightly
// imperfect frame. Empty points read as the board's own wood/paper colour.
private const val CENTER_RADIUS = 0.26f
private const val CENTER_SAMPLES = 21
// A saturated board (wood, bamboo) is the common case; stones are nearly neutral.
private const val WOOD_MIN_SATURATION = 0.25f
private const val BLACK_LUMINANCE_RATIO = 0.60f
private const val BLACK_LUMINANCE_MAX = 96f
private const val BLACK_MAX_SATURATION = 0.35f
private const val WHITE_MIN_LUMINANCE = 185f
private const val WHITE_LUMINANCE_MARGIN = 8f
private const val WHITE_MAX_SATURATION = 0.20f
private const val UNKNOWN_LUMINANCE_DELTA = 32f
private const val UNKNOWN_MAX_SATURATION = 0.20f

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
        val boardSize = calibration.boardSize
        val area = boardSize * boardSize
        val left = (calibration.left * width).roundToInt().coerceIn(0, width - 1)
        val top = (calibration.top * height).roundToInt().coerceIn(0, height - 1)
        val right = (calibration.right * width).roundToInt().coerceIn(left, width - 1)
        val bottom = (calibration.bottom * height).roundToInt().coerceIn(top, height - 1)
        val gridSpacing = min(right - left, bottom - top).toFloat() / (boardSize - 1)
        val centerRadius = max(1f, gridSpacing * CENTER_RADIUS)
        val samples = Array(area) { move ->
            sampleIntersection(
                pixel, left, top, right, bottom,
                calibration.point(move, width, height, quarterTurns), centerRadius,
            )
        }
        // Most crossings are empty; the board colour is the reference for both stone colours.
        val woodLuminance = woodLuminance(samples)
        val blackLimit = min(BLACK_LUMINANCE_MAX, woodLuminance * BLACK_LUMINANCE_RATIO)
        val whiteFloor = max(WHITE_MIN_LUMINANCE, woodLuminance + WHITE_LUMINANCE_MARGIN)
        val colors = IntArray(area)
        for (move in 0 until area) {
            val value = samples[move]
            colors[move] = when {
                // Black stones are far darker than the board and almost neutral.
                value.luminance <= blackLimit && value.saturation <= BLACK_MAX_SATURATION -> 1
                // White/ivory stones are much brighter than the board and almost neutral.
                value.luminance >= whiteFloor && value.saturation <= WHITE_MAX_SATURATION -> 2
                // A neutral patch that is neither colour is occupied but unclear (covered/transition).
                abs(value.luminance - woodLuminance) >= UNKNOWN_LUMINANCE_DELTA &&
                    value.saturation <= UNKNOWN_MAX_SATURATION -> 3
                // Saturated marks (capture boxes, move markers) sit on normally empty points.
                else -> 0
            }
        }
        return RecognizedBoard(colors.asList(), boardSize)
    }

    private data class IntersectionSample(val luminance: Float, val saturation: Float)

    private fun sampleIntersection(
        pixel: (x: Int, y: Int) -> Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        center: ScreenPoint,
        centerRadius: Float,
    ): IntersectionSample {
        val luminances = FloatArray(CENTER_SAMPLES)
        val saturations = FloatArray(CENTER_SAMPLES)
        var index = 0
        for (gridY in -2..2) {
            for (gridX in -2..2) {
                if (gridX * gridX + gridY * gridY > 5) continue
                val color = sample(
                    pixel, left, top, right, bottom,
                    center.x + gridX * centerRadius / 2.25f,
                    center.y + gridY * centerRadius / 2.25f,
                )
                luminances[index] = luminance(color)
                saturations[index] = saturation(color)
                index++
            }
        }
        return IntersectionSample(median(luminances), median(saturations))
    }

    /** Board colour from crossings that look like a saturated board rather than a stone. */
    private fun woodLuminance(samples: Array<IntersectionSample>): Float {
        val saturated = FloatArray(samples.size)
        var count = 0
        for (sample in samples) {
            if (sample.saturation >= WOOD_MIN_SATURATION) saturated[count++] = sample.luminance
        }
        if (count * 5 >= samples.size) return median(saturated.copyOf(count))
        return median(FloatArray(samples.size) { samples[it].luminance })
    }

    private fun sample(
        pixel: (x: Int, y: Int) -> Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        x: Float,
        y: Float,
    ): Int {
        val clampedX = x.roundToInt().coerceIn(left, right)
        val clampedY = y.roundToInt().coerceIn(top, bottom)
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
