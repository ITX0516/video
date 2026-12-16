package io.github.zhzy0077.katadroid.assistant

import android.graphics.Bitmap
import io.github.zhzy0077.katadroid.engine.AnalysisPosition
import io.github.zhzy0077.katadroid.engine.GoRules
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// Stones fill most of a cell, so the disk stays well inside a stone even with a slightly
// imperfect frame. Several radii are sampled and trimmed so an anti-aliased stone edge, a
// specular highlight or a small frame drift cannot swing the reading. The exact centre and the
// two grid axes are skipped: they carry grid-line ink, not stone colour.
private const val CENTER_RADIUS = 0.26f
private val SAMPLE_RADII = floatArrayOf(0.55f, 0.82f, 1f)
// Off-axis angles only, so no sample lands on the vertical or horizontal grid line.
private val SAMPLE_ANGLES = floatArrayOf(30f, 60f, 120f, 150f, 210f, 240f, 300f, 330f)
private const val CENTER_SAMPLES = 24
// Stones on the outer lines extend past the outermost grid lines, so sampling must be
// allowed to follow them into the board margin instead of collapsing onto the border line.
private const val SAMPLE_MARGIN = 0.3f
// Wood (or paper) is saturated; black and white stones are nearly neutral. The board colour
// is therefore taken from saturated crossings only, so a cream control panel or a bright
// stone count cannot move the reference and hide every white stone.
private const val WOOD_MIN_SATURATION = 0.15f
private const val WOOD_MIN_FRACTION = 0.15f
private const val WOOD_MODE_TOLERANCE = 20f
private const val BLACK_LUMINANCE_RATIO = 0.62f
private const val BLACK_LUMINANCE_MAX = 110f
private const val BLACK_MAX_SATURATION = 0.35f
private const val MIN_BLACK_SATURATION = 0.20f
private const val BLACK_SATURATION_RATIO = 0.75f
private const val VERY_DARK_LUMINANCE = 75f
private const val WHITE_MIN_LUMINANCE = 190f
private const val WHITE_LUMINANCE_MARGIN = 8f
private const val WHITE_MAX_SATURATION = 0.35f
private const val MIN_WHITE_SATURATION = 0.20f
private const val WHITE_SATURATION_RATIO = 0.55f
// Very pale boards leave almost no luminance headroom above the wood colour.
private const val NEAR_NEUTRAL_SATURATION = 0.10f
private const val WHITE_BRIGHT_WOOD_MARGIN = 4f
private const val UNKNOWN_LUMINANCE_DELTA = 30f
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

/** A move inferred by diffing two consecutive recognised boards. [move] is null when the colour
 *  changed but the exact intersection could not be isolated (e.g. a recognition correction). */
internal data class DetectedMove(val player: Int, val move: Int?)

/**
 * Diff two consecutive frames to infer the move just played. Only changes that look like a single
 * stone being placed (optionally removing captured stones) count; anything else — a board reset, a
 * recognition correction, several stones appearing at once — returns null so the history is not
 * polluted by noise.
 */
internal fun detectMove(previous: RecognizedBoard, current: RecognizedBoard): DetectedMove? {
    if (previous.boardSize != current.boardSize) return null
    var addedBlack = 0
    var addedWhite = 0
    var blackPoint = -1
    var whitePoint = -1
    for (i in current.colors.indices) {
        if (previous.colors[i] == 0) when (current.colors[i]) {
            1 -> { addedBlack++; blackPoint = i }
            2 -> { addedWhite++; whitePoint = i }
        }
    }
    return when {
        addedBlack == 1 && addedWhite == 0 -> DetectedMove(1, blackPoint)
        addedWhite == 1 && addedBlack == 0 -> DetectedMove(2, whitePoint)
        addedBlack > 1 && addedWhite == 0 -> DetectedMove(1, null)
        addedWhite > 1 && addedBlack == 0 -> DetectedMove(2, null)
        else -> null
    }
}

/** Win-rate swing from the mover's perspective: positive means the move helped the player. */
internal fun winrateDelta(player: Int, before: Float?, after: Float?): Float? {
    require(player in 1..2)
    if (before == null || after == null || !before.isFinite() || !after.isFinite()) return null
    val raw = after - before
    return if (player == 1) raw else -raw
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
        val bounds = SampleBounds(
            left = (left - gridSpacing * SAMPLE_MARGIN).coerceAtLeast(0f),
            top = (top - gridSpacing * SAMPLE_MARGIN).coerceAtLeast(0f),
            right = (right + gridSpacing * SAMPLE_MARGIN).coerceAtMost(width - 1f),
            bottom = (bottom + gridSpacing * SAMPLE_MARGIN).coerceAtMost(height - 1f),
        )
        val samples = Array(area) { move ->
            sampleIntersection(
                pixel, bounds, calibration.point(move, width, height, quarterTurns), centerRadius,
            )
        }
        val wood = woodReference(samples)
        val blackLimit = min(BLACK_LUMINANCE_MAX, wood.luminance * BLACK_LUMINANCE_RATIO)
        val whiteFloor = max(WHITE_MIN_LUMINANCE, wood.luminance + WHITE_LUMINANCE_MARGIN)
        val blackMaxSaturation = min(
            BLACK_MAX_SATURATION, max(MIN_BLACK_SATURATION, wood.saturation * BLACK_SATURATION_RATIO),
        )
        val whiteMaxSaturation = min(
            WHITE_MAX_SATURATION, max(MIN_WHITE_SATURATION, wood.saturation * WHITE_SATURATION_RATIO),
        )
        val colors = IntArray(area)
        for (move in 0 until area) {
            val value = samples[move]
            colors[move] = when {
                // Black stones are far darker than the board and almost neutral.
                value.luminance <= blackLimit &&
                    (value.saturation <= blackMaxSaturation || value.luminance <= VERY_DARK_LUMINANCE) -> 1
                // White/ivory stones are much brighter than the board and almost neutral.
                value.luminance >= whiteFloor && value.saturation <= whiteMaxSaturation -> 2
                // On very bright themes the stone only adds a few levels of luminance; being
                // neutral and brighter than the wood still separates it from the board itself.
                value.luminance >= wood.luminance + WHITE_BRIGHT_WOOD_MARGIN &&
                    value.luminance >= WHITE_MIN_LUMINANCE &&
                    value.saturation <= NEAR_NEUTRAL_SATURATION -> 2
                // A neutral patch that is neither colour is occupied but unclear (covered/transition).
                value.saturation <= UNKNOWN_MAX_SATURATION &&
                    abs(value.luminance - wood.luminance) >= UNKNOWN_LUMINANCE_DELTA -> 3
                // Saturated marks (capture boxes, move markers) sit on normally empty points.
                else -> 0
            }
        }
        return RecognizedBoard(colors.asList(), boardSize)
    }

    private data class SampleBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    )

    private data class IntersectionSample(val luminance: Float, val saturation: Float)

    private data class WoodReference(val luminance: Float, val saturation: Float)

    private fun sampleIntersection(
        pixel: (x: Int, y: Int) -> Int,
        bounds: SampleBounds,
        center: ScreenPoint,
        centerRadius: Float,
    ): IntersectionSample {
        val luminances = FloatArray(CENTER_SAMPLES)
        val saturations = FloatArray(CENTER_SAMPLES)
        var index = 0
        for (radius in SAMPLE_RADII) {
            for (angle in SAMPLE_ANGLES) {
                val radians = angle * (Math.PI / 180.0)
                val color = sample(
                    pixel, bounds,
                    center.x + (cos(radians) * radius * centerRadius).toFloat(),
                    center.y + (sin(radians) * radius * centerRadius).toFloat(),
                )
                luminances[index] = luminance(color)
                saturations[index] = saturation(color)
                index++
            }
        }
        return IntersectionSample(trimmedMean(luminances), trimmedMean(saturations))
    }

    /**
     * Board colour from crossings that look like saturated board rather than a stone or our own
     * cream panel. Most crossings are empty, so this stays stable even on a very full board.
     */
    private fun woodReference(samples: Array<IntersectionSample>): WoodReference {
        val luminances = FloatArray(samples.size)
        val saturations = FloatArray(samples.size)
        var count = 0
        for (sample in samples) {
            if (sample.saturation >= WOOD_MIN_SATURATION) {
                luminances[count] = sample.luminance
                saturations[count] = sample.saturation
                count++
            }
        }
        if (count >= samples.size * WOOD_MIN_FRACTION) {
            return WoodReference(median(luminances.copyOf(count)), median(saturations.copyOf(count)))
        }
        // A neutral (paper/grey) board has no saturation to rely on. The largest luminance cluster
        // is still the board, even when stones cover almost half of it.
        val mode = luminanceMode(samples)
        var near = 0
        for (sample in samples) {
            if (abs(sample.luminance - mode) > WOOD_MODE_TOLERANCE) continue
            luminances[near] = sample.luminance
            saturations[near] = sample.saturation
            near++
        }
        if (near >= samples.size * WOOD_MIN_FRACTION) {
            return WoodReference(median(luminances.copyOf(near)), median(saturations.copyOf(near)))
        }
        return WoodReference(
            median(FloatArray(samples.size) { samples[it].luminance }),
            median(FloatArray(samples.size) { samples[it].saturation }),
        )
    }

    private fun luminanceMode(samples: Array<IntersectionSample>): Float {
        val bins = IntArray(32)
        for (sample in samples) {
            bins[(sample.luminance / 8f).toInt().coerceIn(0, bins.size - 1)]++
        }
        var best = 0
        for (index in bins.indices) if (bins[index] > bins[best]) best = index
        return best * 8f + 4f
    }

    private fun sample(
        pixel: (x: Int, y: Int) -> Int,
        bounds: SampleBounds,
        x: Float,
        y: Float,
    ): Int {
        val clampedX = x.coerceIn(bounds.left, bounds.right).roundToInt()
        val clampedY = y.coerceIn(bounds.top, bounds.bottom).roundToInt()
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

    /** Mean of the middle half after sorting; the dropped quarters are highlights and edge pixels. */
    private fun trimmedMean(values: FloatArray): Float {
        values.sort()
        val trim = values.size / 4
        var total = 0f
        for (index in trim until values.size - trim) total += values[index]
        return total / (values.size - 2 * trim)
    }
}

/**
 * True when the analysed position would differ. Unknown (3) and empty (0) crossings are both
 * analysed as empty, so a crossing flickering between them must not discard a running analysis:
 * only a real change — a stone appearing, vanishing or swapping colour — counts.
 */
internal fun RecognizedBoard.changesAnalysedPosition(previous: RecognizedBoard?): Boolean {
    if (previous == null || previous.boardSize != boardSize) return true
    for (index in colors.indices) {
        if (analysedClass(previous.colors[index]) != analysedClass(colors[index])) return true
    }
    return false
}

private fun analysedClass(color: Int): Int = if (color == 3) 0 else color
