package io.github.zhzy0077.katadroid.assistant

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Refines an existing calibration by dark grid-line projections; it never invents a board without evidence. */
object BoardGridLocator {
    private const val LINE_SAMPLES = 32
    private const val MIN_ACCEPTED_SCORE = 0.055f
    private const val MIN_IMPROVEMENT = 1.025f
    // An already accurate manual frame barely gains; it must not be nudged by sampling noise.
    private const val MIN_SCORE_GAIN = 0.02f

    /**
     * Average dark-line evidence along the expected grid. A frame that no longer matches the board
     * (window moved, board size changed, another app) scores far below a valid one. The weaker axis
     * decides, so a frame shifted along a single axis is still detected as invalid.
     */
    fun support(
        width: Int,
        height: Int,
        calibration: BoardCalibration,
        pixel: (x: Int, y: Int) -> Int,
    ): Float {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        val intervals = calibration.boardSize - 1
        val spacingX = (calibration.right - calibration.left) * width / intervals
        val spacingY = (calibration.bottom - calibration.top) * height / intervals
        val left = calibration.left * width
        val top = calibration.top * height
        val right = calibration.right * width
        val bottom = calibration.bottom * height
        val vertical = FloatArray(calibration.boardSize) { line ->
            val x = left + (right - left) * line / intervals
            lineScore(width, height, top, bottom, x, true, spacingX, pixel)
        }
        val horizontal = FloatArray(calibration.boardSize) { line ->
            val y = top + (bottom - top) * line / intervals
            lineScore(width, height, left, right, y, false, spacingY, pixel)
        }
        return minOf(axisScore(vertical), axisScore(horizontal))
    }

    /** Ignores only the weakest lines, which may be hidden by stones or adjacent UI. */
    private fun axisScore(scores: FloatArray): Float {
        scores.sort()
        val count = scores.size * 3 / 4
        var total = 0f
        for (index in scores.size - count until scores.size) total += scores[index]
        return total / count
    }

    fun locate(
        width: Int,
        height: Int,
        initial: BoardCalibration,
        pixel: (x: Int, y: Int) -> Int,
    ): BoardCalibration? {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        val intervals = initial.boardSize - 1
        val spacingX = (initial.right - initial.left) * width / intervals
        val spacingY = (initial.bottom - initial.top) * height / intervals
        val limitX = min(spacingX * 0.55f, 32f)
        val limitY = min(spacingY * 0.55f, 32f)
        val baseline = gridScore(width, height, initial, spacingX, spacingY, pixel)
        // A coarse pass moves each edge onto the lines; a second, finer pass pulls the frame to
        // sub-pixel accuracy, which the stone sampler needs to stay clear of the grid lines.
        val coarse = refine(width, height, initial, baseline, spacingX, spacingY,
            max(1f, spacingX / 7f), max(1f, spacingY / 7f), limitX, limitY, pixel)
        val fine = refine(width, height, coarse.first, coarse.second, spacingX, spacingY,
            max(0.75f, spacingX / 20f), max(0.75f, spacingY / 20f),
            max(1.5f, spacingX / 20f * 3f), max(1.5f, spacingY / 20f * 3f), pixel)
        val best = fine.first
        val bestScore = fine.second
        val moved = abs(best.left - initial.left) * width >= 0.75f ||
            abs(best.right - initial.right) * width >= 0.75f ||
            abs(best.top - initial.top) * height >= 0.75f ||
            abs(best.bottom - initial.bottom) * height >= 0.75f
        return best.takeIf {
            moved && bestScore >= MIN_ACCEPTED_SCORE &&
                bestScore >= baseline * MIN_IMPROVEMENT && bestScore - baseline >= MIN_SCORE_GAIN
        }
    }

    /**
     * Moves each of the four edges independently within one step/limit budget and returns the best
     * frame with its score. Edges are optimised one at a time, so the rectangle can fit a slightly
     * non-square or shifted board without inventing lines that are not there.
     */
    private fun refine(
        width: Int,
        height: Int,
        start: BoardCalibration,
        startScore: Float,
        spacingX: Float,
        spacingY: Float,
        stepX: Float,
        stepY: Float,
        limitX: Float,
        limitY: Float,
        pixel: (x: Int, y: Int) -> Int,
    ): Pair<BoardCalibration, Float> {
        var best = start
        var bestScore = startScore
        for (edge in 0..3) {
            var edgeBest = best
            var edgeScore = bestScore
            val limit = if (edge % 2 == 0) limitX else limitY
            val step = if (edge % 2 == 0) stepX else stepY
            var offset = -limit
            while (offset <= limit) {
                val candidate = best.movedEdge(edge, offset / (if (edge % 2 == 0) width else height))
                if (candidate != null) {
                    val score = gridScore(width, height, candidate, spacingX, spacingY, pixel)
                    if (score > edgeScore) {
                        edgeBest = candidate
                        edgeScore = score
                    }
                }
                offset += step
            }
            best = edgeBest
            bestScore = edgeScore
        }
        return best to bestScore
    }

    private fun BoardCalibration.movedEdge(edge: Int, delta: Float): BoardCalibration? = runCatching {
        when (edge) {
            0 -> copy(left = left + delta)
            1 -> copy(top = top + delta)
            2 -> copy(right = right + delta)
            else -> copy(bottom = bottom + delta)
        }
    }.getOrNull()

    private fun gridScore(
        width: Int,
        height: Int,
        calibration: BoardCalibration,
        spacingX: Float,
        spacingY: Float,
        pixel: (x: Int, y: Int) -> Int,
    ): Float {
        val left = calibration.left * width
        val top = calibration.top * height
        val right = calibration.right * width
        val bottom = calibration.bottom * height
        val boardSize = calibration.boardSize
        val scores = FloatArray(boardSize * 2)
        for (line in 0 until boardSize) {
            val fraction = line.toFloat() / (boardSize - 1)
            val x = left + (right - left) * fraction
            val y = top + (bottom - top) * fraction
            scores[line] = lineScore(width, height, top, bottom, x, true, spacingX, pixel)
            scores[boardSize + line] = lineScore(width, height, left, right, y, false, spacingY, pixel)
        }
        return axisScore(scores)
    }

    private fun lineScore(
        width: Int,
        height: Int,
        from: Float,
        to: Float,
        fixed: Float,
        vertical: Boolean,
        spacing: Float,
        pixel: (x: Int, y: Int) -> Int,
    ): Float {
        val evidence = FloatArray(LINE_SAMPLES)
        for (index in 0 until LINE_SAMPLES) {
            val along = from + (to - from) * (index + 0.5f) / LINE_SAMPLES
            val center = fixed
            val on = if (vertical) {
                (luminanceAt(pixel, width, height, center, along) +
                    luminanceAt(pixel, width, height, center - 0.6f, along) +
                    luminanceAt(pixel, width, height, center + 0.6f, along)) / 3f
            } else {
                (luminanceAt(pixel, width, height, along, center) +
                    luminanceAt(pixel, width, height, along, center - 0.6f) +
                    luminanceAt(pixel, width, height, along, center + 0.6f)) / 3f
            }
            val offset = spacing * 0.23f
            val off = if (vertical) {
                (luminanceAt(pixel, width, height, center - offset, along) +
                    luminanceAt(pixel, width, height, center + offset, along)) / 2f
            } else {
                (luminanceAt(pixel, width, height, along, center - offset) +
                    luminanceAt(pixel, width, height, along, center + offset)) / 2f
            }
            evidence[index] = ((off - on) / max(45f, off)).coerceIn(-0.5f, 1f)
        }
        evidence.sort()
        // A stone hides the line under it, so a full board pushes the median to zero even when the
        // frame is perfectly aligned. The brightest quarter still comes from the segments between
        // stones; a frame that no longer matches the board has none of them.
        val usable = evidence.size / 4
        var total = 0f
        for (index in evidence.size - usable until evidence.size) total += evidence[index]
        return (total / usable).coerceAtLeast(0f)
    }

    private fun luminanceAt(
        pixel: (x: Int, y: Int) -> Int,
        width: Int,
        height: Int,
        x: Float,
        y: Float,
    ): Float {
        val color = pixel(x.roundToInt().coerceIn(0, width - 1), y.roundToInt().coerceIn(0, height - 1))
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        return 0.299f * red + 0.587f * green + 0.114f * blue
    }
}
