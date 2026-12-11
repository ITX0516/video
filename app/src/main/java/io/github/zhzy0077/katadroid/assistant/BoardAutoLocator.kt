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
            val lower = (across - LINE_OFFSET).coerceAtLeast(0)
            val upper = (across + LINE_OFFSET).coerceAtMost(size - 1)
            while (along < span - LINE_OFFSET && count < capacity) {
                val center = luminanceAt(pixel, across, along, vertical)
                val before = luminanceAt(pixel, lower, along, vertical)
                val after = luminanceAt(pixel, upper, along, vertical)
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
        val peaks = ArrayList<Int>()
        for (index in 1 until size - 1) {
            if (values[index] >= 0.45f && values[index] >= values[index - 1] &&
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

        // The phase alone does not say which line is the first one; try every multiple that fits.
        var bestOrigin = -1f
        var bestScore = 0f
        var candidate = phaseOf(lines, spacing)
        while (candidate + 18f * spacing <= size) {
            val score = score(values, candidate, spacing)
            if (score > bestScore) {
                bestScore = score
                bestOrigin = candidate
            }
            candidate += spacing
        }
        if (bestOrigin < 0f || bestScore < MIN_SCORE_FRACTION) return null
        val fitted = refineByLeastSquares(lines, bestOrigin, spacing) ?: return null
        if (fitted.origin < 0f || fitted.origin + 18f * fitted.spacing > size) return null
        return fitted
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

    private fun phaseOf(lines: List<Int>, spacing: Float): Float {
        val votes = HashMap<Int, Int>()
        for (line in lines) {
            var remainder = line - spacing * (line / spacing).roundToInt()
            if (remainder < -spacing / 2f) remainder += spacing
            if (remainder >= spacing / 2f) remainder -= spacing
            val key = (remainder * 2f).roundToInt()
            votes[key] = (votes[key] ?: 0) + 1
        }
        var base = (votes.maxByOrNull { it.value }?.key ?: 0) / 2f
        while (base < 0f) base += spacing
        while (base >= spacing) base -= spacing
        return base
    }

    private fun refineByLeastSquares(lines: List<Int>, origin: Float, spacing: Float): Fit? {
        var intercept = origin
        var slope = spacing
        repeat(2) {
            var count = 0
            var sumK = 0.0
            var sumP = 0.0
            var sumKK = 0.0
            var sumKP = 0.0
            for (line in lines) {
                val index = ((line - intercept) / slope).roundToInt()
                if (index < 0 || index > 18) continue
                if (abs(line - (intercept + index * slope)) > slope * 0.35f) continue
                count++
                sumK += index
                sumP += line
                sumKK += index.toDouble() * index
                sumKP += index.toDouble() * line
            }
            if (count < 8) return null
            val denominator = count * sumKK - sumK * sumK
            if (denominator == 0.0) return null
            slope = ((count * sumKP - sumK * sumP) / denominator).toFloat()
            if (slope <= 0f) return null
            intercept = ((sumP - slope.toDouble() * sumK) / count).toFloat()
        }
        return Fit(intercept, slope)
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
