package io.github.zhzy0077.katadroid.assistant

internal val SUPPORTED_BOARD_SIZES = listOf(9, 13, 19)
private const val DEFAULT_BOARD_FRACTION = 0.9f

data class ScreenPoint(val x: Float, val y: Float)

data class BoardCalibration(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val boardSize: Int = 19,
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
            "Calibration coordinates must be finite"
        }
        require(left >= 0f && top >= 0f && right <= 1f && bottom <= 1f) {
            "Calibration coordinates must be normalized to 0..1"
        }
        require(left < right && top < bottom) {
            "Calibration must enclose a non-empty rectangle"
        }
        require(boardSize in SUPPORTED_BOARD_SIZES) { "Board size must be 9, 13, or 19" }
    }

    fun point(move: Int, displayWidth: Int, displayHeight: Int, quarterTurns: Int = 0): ScreenPoint {
        require(move in 0 until boardSize * boardSize) { "Move must be on the selected board" }
        require(displayWidth > 0 && displayHeight > 0) { "Display dimensions must be positive" }
        val column = move % boardSize
        val row = move / boardSize
        val u = column.toFloat() / (boardSize - 1)
        val v = row.toFloat() / (boardSize - 1)
        val width = right - left
        val height = bottom - top
        val turns = ((quarterTurns % 4) + 4) % 4
        val normalized = when (turns) {
            0 -> ScreenPoint(left + u * width, top + v * height)
            1 -> ScreenPoint(right - v * width, top + u * height)
            2 -> ScreenPoint(right - u * width, bottom - v * height)
            else -> ScreenPoint(left + v * width, bottom - u * height)
        }
        return ScreenPoint(normalized.x * displayWidth, normalized.y * displayHeight)
    }
}

fun defaultBoardCalibration(width: Int, height: Int): BoardCalibration {
    require(width > 0 && height > 0) { "Display dimensions must be positive" }
    val side = minOf(width, height) * DEFAULT_BOARD_FRACTION
    val halfWidth = side / width / 2f
    val halfHeight = side / height / 2f
    return BoardCalibration(0.5f - halfWidth, 0.5f - halfHeight, 0.5f + halfWidth, 0.5f + halfHeight)
}
