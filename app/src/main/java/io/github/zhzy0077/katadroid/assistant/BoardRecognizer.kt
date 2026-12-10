package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import io.github.zhzy0077.katadroid.engine.AnalysisPosition
import io.github.zhzy0077.katadroid.engine.GoRules
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val BOARD_SIZE = 361
private const val GRID_INTERVALS = 18
private const val CENTER_RADIUS = 0.30f
private const val RING_RADIUS = 0.60f
private const val CENTER_SAMPLES = 21
private const val RING_SAMPLES = 16
private const val BLACK_MAX_LUMINANCE = 85f
private const val BLACK_MIN_CONTRAST = 40f
private const val WHITE_MIN_LUMINANCE = 190f
private const val WHITE_MAX_SATURATION = 0.20f
private const val WHITE_MIN_CONTRAST = 35f

enum class NextPlayerMode { AUTO, BLACK, WHITE }

data class RecognizedBoard(val colors: List<Int>) {
    init {
        require(colors.size == BOARD_SIZE) { "A board must contain exactly 361 intersections" }
        require(colors.all { it in 0..2 }) { "Intersection colors must be 0, 1, or 2" }
    }

    val blackCount: Int get() = colors.count { it == 1 }
    val whiteCount: Int get() = colors.count { it == 2 }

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
        val gridSpacing = min(boardWidth, boardHeight) / GRID_INTERVALS
        val centerRadius = gridSpacing * CENTER_RADIUS
        val ringRadius = gridSpacing * RING_RADIUS
        val centerLuminances = FloatArray(CENTER_SAMPLES)
        val centerSaturations = FloatArray(CENTER_SAMPLES)
        val ringLuminances = FloatArray(RING_SAMPLES)
        val colors = IntArray(BOARD_SIZE)

        for (move in 0 until BOARD_SIZE) {
            val center = calibration.point(move, width, height, quarterTurns)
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
            val centerLuminance = median(centerLuminances)
            val centerSaturation = median(centerSaturations)
            val ringLuminance = median(ringLuminances)
            colors[move] = when {
                centerLuminance <= BLACK_MAX_LUMINANCE &&
                    ringLuminance - centerLuminance >= BLACK_MIN_CONTRAST -> 1
                centerLuminance >= WHITE_MIN_LUMINANCE && centerSaturation <= WHITE_MAX_SATURATION &&
                    centerLuminance - ringLuminance >= WHITE_MIN_CONTRAST -> 2
                else -> 0
            }
        }
        return RecognizedBoard(colors.asList())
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
