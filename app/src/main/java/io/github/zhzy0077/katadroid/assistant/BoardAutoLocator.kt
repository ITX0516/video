package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Finds the selected square grid anywhere on the screen from dark-line projections. Evenly spaced,
 * orthogonal lines are strong geometric evidence, so no manual corner handles are needed. Every
 * detected line must belong to the fitted lattice, which stops a 13-line board from being mistaken
 * for a 9-line sub-grid. A wrong frame is never invented: without enough line support the result is
 * null and calibration falls back to the saved or manual rectangle.
 */
object BoardAutoLocator {
    private const val LINE_OFFSET = 4
    private const val ALONG_STEP = 3
    private const val ACROSS_STEP = 2
    // The board may cover only part of the height, so take the strongest part of each column.
    private const val TOP_FRACTION = 0.30f
    private const val MIN_LINE_STRENGTH = 5f
    private const val MIN_PEAKS = 5
    private const val MIN_SPACING_FRACTION = 1f / 40f
    private const val MIN_BOARD_FRACTION = 0.45f
    private const val SPACING_RATIO_TOLERANCE = 0.18f
    private const val MIN_SCORE_FRACTION = 0.28f
    private const val COVERAGE_FRACTION = 0.85f
    private const val LATTICE_TOLERANCE = 0.30f
    private const val STRONG_LINE = 0.60f
    private const val PREFERRED_EXTENT_TOLERANCE = 1.02f

    private data class Fit(val origin: Float, val spacing: Float, val score: Float)
    private data class Profiles(val vertical: FloatArray, val horizontal: FloatArray)

    fun locate(bitmap: Bitmap, boardSize: Int = 19): BoardCalibration? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return locate(width, height, { x, y -> pixels[y * width + x] }, boardSize)
    }

    fun locate(
        width: Int,
        height: Int,
        pixel: (x: Int, y: Int) -> Int,
        boardSize: Int = 19,
    ): BoardCalibration? {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(boardSize in SUPPORTED_BOARD_SIZES) { "Board size must be 9, 13, or 19" }
        val profiles = profiles(width, height, pixel)
        return calibration(profiles, width, height, boardSize)
    }

    /**
     * Finds the best grid over every supported board size, preferring [preferred] when two sizes
     * explain the same lines. The board may change size between games/apps, so the selected size is
     * only a hint, not a hard filter.
     */
    fun locateBest(bitmap: Bitmap, preferred: Int): BoardCalibration? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return locateBest(width, height, { x, y -> pixels[y * width + x] }, preferred)
    }

    fun locateBest(
        width: Int,
        height: Int,
        pixel: (x: Int, y: Int) -> Int,
        preferred: Int,
    ): BoardCalibration? {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(preferred in SUPPORTED_BOARD_SIZES) { "Board size must be 9, 13, or 19" }
        val profiles = profiles(width, height, pixel)
        val sizes = listOf(preferred) + SUPPORTED_BOARD_SIZES.filter { it != preferred }
        var best: BoardCalibration? = null
        var bestExtent = 0f
        for (size in sizes) {
            val candidate = calibration(profiles, width, height, size) ?: continue
            val extent = (candidate.right - candidate.left) * width
            // A larger, fully explained grid wins; the preferred size only breaks near ties.
            if (best == null || extent > bestExtent * PREFERRED_EXTENT_TOLERANCE) {
                best = candidate
                bestExtent = extent
            }
        }
        return best
    }

    private fun profiles(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int): Profiles = Profiles(
        vertical = profile(width, height, pixel, vertical = true),
        horizontal = profile(width, height, pixel, vertical = false),
    )

    private fun calibration(
        profiles: Profiles,
        width: Int,
        height: Int,
        boardSize: Int,
    ): BoardCalibration? {
        val shortSide = minOf(width, height).toFloat()
        val xFit = fit(profiles.vertical, shortSide, boardSize) ?: return null
        val yFit = fit(profiles.horizontal, shortSide, boardSize) ?: return null
        if (abs(xFit.spacing / yFit.spacing - 1f) > SPACING_RATIO_TOLERANCE) return null
        val boardWidth = (boardSize - 1) * xFit.spacing
        val boardHeight = (boardSize - 1) * yFit.spacing
        if (boardWidth < shortSide * MIN_BOARD_FRACTION || boardHeight < shortSide * MIN_BOARD_FRACTION) return null
        val left = xFit.origin / width
        val right = (xFit.origin + boardWidth) / width
        val top = yFit.origin / height
        val bottom = (yFit.origin + boardHeight) / height
        return runCatching { BoardCalibration(left, top, right, bottom, boardSize) }.getOrNull()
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

    private fun fit(values: FloatArray, shortSide: Float, boardSize: Int): Fit? {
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
        val maxSpacing = shortSide / (boardSize - 1)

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
        while (candidate + (boardSize - 1) * spacing <= size) {
            val score = score(values, candidate, spacing, boardSize)
            if (score > bestScore) {
                bestScore = score
                bestOrigin = candidate
            }
            candidate += spacing
        }
        if (bestOrigin < 0f || bestScore < MIN_SCORE_FRACTION) return null
        val fitted = refineByLeastSquares(lines, bestOrigin, spacing, boardSize) ?: return null
        if (fitted.origin < 0f || fitted.origin + (boardSize - 1) * fitted.spacing > size) return null
        // Every strong detected line inside the board must sit on this lattice. Otherwise the fit
        // is a sub-grid of a larger board and the board size is wrong.
        if (!explainsLines(values, lines, fitted, boardSize)) return null
        return fitted
    }

    private fun explainsLines(values: FloatArray, lines: List<Int>, fit: Fit, boardSize: Int): Boolean {
        for (line in lines) {
            if (values[line] < STRONG_LINE) continue
            val index = ((line - fit.origin) / fit.spacing).roundToInt()
            if (index < 0 || index >= boardSize) continue
            if (abs(line - (fit.origin + index * fit.spacing)) > fit.spacing * LATTICE_TOLERANCE) return false
        }
        return true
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

    private fun refineByLeastSquares(lines: List<Int>, origin: Float, spacing: Float, boardSize: Int): Fit? {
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
                if (index < 0 || index >= boardSize) continue
                if (abs(line - (intercept + index * slope)) > slope * 0.35f) continue
                count++
                sumK += index
                sumP += line
                sumKK += index.toDouble() * index
                sumKP += index.toDouble() * line
            }
            if (count < minOf(8, boardSize)) return null
            val denominator = count * sumKK - sumK * sumK
            if (denominator == 0.0) return null
            slope = ((count * sumKP - sumK * sumP) / denominator).toFloat()
            if (slope <= 0f) return null
            intercept = ((sumP - slope.toDouble() * sumK) / count).toFloat()
        }
        return Fit(intercept, slope, 0f)
    }

    private fun score(values: FloatArray, origin: Float, spacing: Float, boardSize: Int): Float {
        if (origin < 0f || origin + (boardSize - 1) * spacing > values.size) return 0f
        val tolerance = spacing * 0.16f
        var coverage = 0
        var total = 0f
        for (line in 0 until boardSize) {
            val peak = localPeak(values, origin + line * spacing, tolerance)
            if (peak > 0f) coverage++
            total += peak
        }
        if (coverage < boardSize * COVERAGE_FRACTION) return 0f
        return total / boardSize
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
