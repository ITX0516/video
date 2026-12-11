package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Finds a 19x19 grid anywhere on the screen from dark-line projections. Nineteen evenly spaced,
 * orthogonal lines are strong geometric evidence, so no manual corner handles are needed. A wrong
 * frame is never invented: without enough line support the result is null and calibration falls back
 * to the saved or manual rectangle.
 */
object BoardAutoLocator {
    private const val BOARD_LINES = 19
    private const val LINE_OFFSET = 4
    private const val ALONG_STEP = 3
    private const val ACROSS_STEP = 2
    // The board may cover only part of the height, so take the strongest part of each column.
    private const val TOP_FRACTION = 0.30f
    private const val MIN_LINE_STRENGTH = 5f
    private const val MIN_PEAKS = 5
    private const val MIN_COVERAGE = 12
    private const val MIN_SPACING_FRACTION = 1f / 40f
    private const val MAX_SPACING_FRACTION = 1f / 18f
    private const val MIN_BOARD_FRACTION = 0.45f
    private const val SPACING_RATIO_TOLERANCE = 0.18f
    private const val MIN_SCORE_FRACTION = 0.28f

    private data class Fit(val origin: Float, val spacing: Float)

    fun locate(bitmap: Bitmap): BoardCalibration? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return locate(width, height) { x, y -> pixels[y * width + x] }
    }

    fun locate(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int): BoardCalibration? {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        val vertical = profile(width, height, pixel, vertical = true)
        val horizontal = profile(width, height, pixel, vertical = false)
        val shortSide = minOf(width, height).toFloat()
        val xFit = fit(vertical, shortSide) ?: return null
        val yFit = fit(horizontal, shortSide) ?: return null
        if (abs(xFit.spacing / yFit.spacing - 1f) > SPACING_RATIO_TOLERANCE) return null
        val boardWidth = 18f * xFit.spacing
        val boardHeight = 18f * yFit.spacing
        if (boardWidth < shortSide * MIN_BOARD_FRACTION || boardHeight < shortSide * MIN_BOARD_FRACTION) return null
        val left = xFit.origin / width
        val right = (xFit.origin + boardWidth) / width
        val top = yFit.origin / height
        val bottom = (yFit.origin + boardHeight) / height
        return runCatching { BoardCalibration(left, top, right, bottom) }.getOrNull()
    }

    private fun profile(
        width: Int,
        height: Int,
        pixel: (x: Int, y: Int) -> Int,
        vertical: Boolean,
    ): FloatArray {
        val size = if (vertical) width else height
        val span = if (vertical) height else width
        val values = FloatArray(size)
        val capacity = span / ALONG_STEP + 2
        val samples = FloatArray(capacity)
        var across = 0
        while (across < size) {
            var count = 0
            var along = LINE_OFFSET + ALONG_STEP
            while (along < span - LINE_OFFSET && count < capacity) {
                val center = luminanceAt(pixel, across, along, vertical)
                val before = luminanceAt(pixel, across, along - LINE_OFFSET, vertical)
                val after = luminanceAt(pixel, across, along + LINE_OFFSET, vertical)
                samples[count++] = max(0f, (before + after) * 0.5f - center)
                along += ALONG_STEP
            }
            values[across] = topMean(samples, count, TOP_FRACTION)
            across += ACROSS_STEP
        }
        var last = 0f
        for (index in 0 until size) {
            if (index % ACROSS_STEP == 0) last = values[index] else values[index] = last
        }
        return if (normalize(values)) values else FloatArray(0)
    }

    private fun fit(values: FloatArray, shortSide: Float): Fit? {
        if (values.isEmpty()) return null
        val size = values.size
        val threshold = 0.45f
        val peaks = ArrayList<Int>()
        for (index in 1 until size - 1) {
            if (values[index] >= threshold && values[index] >= values[index - 1] &&
                values[index] >= values[index + 1]) {
                peaks.add(index)
            }
        }
        if (peaks.size < MIN_PEAKS) return null
        val minSpacing = shortSide * MIN_SPACING_FRACTION
        val maxSpacing = shortSide * MAX_SPACING_FRACTION

        // A thick line produces several adjacent peak pixels; merge them into one line position.
        val lines = mergePeaks(values, peaks, maxSpacing * 0.35f)
        if (lines.size < MIN_PEAKS) return null
        val differences = ArrayList<Float>()
        for (index in 0 until lines.size - 1) {
            val difference = (lines[index + 1] - lines[index]).toFloat()
            if (difference >= minSpacing * 0.8f && difference <= maxSpacing) differences.add(difference)
        }
        if (differences.isEmpty()) return null
        differences.sort()
        val spacing = differences[differences.size / 2]

        var bestSpacing = spacing
        var bestOrigin = phase(values, lines, spacing)
        var bestScore = score(values, bestOrigin, bestSpacing)
        // Small refinements keep the fit inside real line pixels.
        for (step in -2..2) {
            val candidateSpacing = spacing * (1f + step * 0.01f)
            val candidateOrigin = phase(values, lines, candidateSpacing)
            val candidateScore = score(values, candidateOrigin, candidateSpacing)
            if (candidateScore > bestScore) {
                bestScore = candidateScore
                bestSpacing = candidateSpacing
                bestOrigin = candidateOrigin
            }
        }
        if (bestScore < MIN_SCORE_FRACTION) return null
        if (bestOrigin < 0f || bestOrigin + 18f * bestSpacing > size) return null
        return Fit(bestOrigin, bestSpacing)
    }

    private fun mergePeaks(values: FloatArray, peaks: List<Int>, gap: Float): List<Int> {
        val merged = ArrayList<Int>()
        var groupStart = -1
        var strongest = -1
        for (peak in peaks) {
            if (groupStart >= 0 && peak - groupStart <= gap) {
                if (values[peak] > values[strongest]) strongest = peak
            } else {
                if (strongest >= 0) merged.add(strongest)
                groupStart = peak
                strongest = peak
            }
        }
        if (strongest >= 0) merged.add(strongest)
        return merged
    }

    /** Chooses the grid phase that best explains the detected peaks. */
    private fun phase(values: FloatArray, peaks: List<Int>, spacing: Float): Float {
        val scores = HashMap<Int, Float>()
        for (peak in peaks) {
            var remainder = peak - spacing * (peak / spacing).roundToInt()
            if (remainder < -spacing / 2f) remainder += spacing
            if (remainder >= spacing / 2f) remainder -= spacing
            val key = (remainder * 2f).roundToInt()
            scores[key] = (scores[key] ?: 0f) + values[peak]
        }
        val base = (scores.maxByOrNull { it.value }?.key ?: 0) / 2f
        var origin = base
        while (origin < 0f) origin += spacing
        while (origin >= spacing) origin -= spacing
        var bestOrigin = origin
        var bestScore = score(values, origin, spacing)
        for (delta in -3..3) {
            val candidate = origin + delta * 0.5f
            if (candidate < 0f || candidate + 18f * spacing > values.size) continue
            val candidateScore = score(values, candidate, spacing)
            if (candidateScore > bestScore) {
                bestScore = candidateScore
                bestOrigin = candidate
            }
        }
        return bestOrigin
    }

    private fun score(values: FloatArray, origin: Float, spacing: Float): Float {
        if (origin < 0f || origin + 18f * spacing > values.size) return 0f
        val tolerance = spacing * 0.16f
        var coverage = 0
        var total = 0f
        for (line in 0 until BOARD_LINES) {
            val peak = localPeak(values, origin + line * spacing, tolerance)
            if (peak > 0f) coverage++
            total += peak
        }
        if (coverage < MIN_COVERAGE) return 0f
        return total / BOARD_LINES
    }

    private fun localPeak(values: FloatArray, position: Float, tolerance: Float): Float {
        val start = (position - tolerance).roundToInt().coerceAtLeast(0)
        val end = (position + tolerance).roundToInt().coerceAtMost(values.size - 1)
        var best = 0f
        for (index in start..end) if (values[index] > best) best = values[index]
        return best
    }

    private fun normalize(values: FloatArray): Boolean {
        var maximum = 0f
        for (value in values) if (value > maximum) maximum = value
        if (maximum < MIN_LINE_STRENGTH) return false
        for (index in values.indices) values[index] /= maximum
        return true
    }

    private fun topMean(values: FloatArray, count: Int, fraction: Float): Float {
        if (count <= 0) return 0f
        val copy = values.copyOf(count)
        copy.sort()
        val from = (count * (1f - fraction)).toInt().coerceIn(0, count - 1)
        var sum = 0f
        for (index in from until count) sum += copy[index]
        return sum / (count - from)
    }

    private fun luminanceAt(pixel: (x: Int, y: Int) -> Int, across: Int, along: Int, vertical: Boolean): Float {
        val color = if (vertical) pixel(across, along) else pixel(along, across)
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        return 0.299f * red + 0.587f * green + 0.114f * blue
    }
}
