package io.github.zhzy0077.katadroid.assistant

import android.content.Context
import androidx.core.content.edit

internal object AssistantPreferences {
    private const val FILE = "local_assistant"
    private const val CALIBRATED = "calibrated"
    private const val LEFT = "left"
    private const val TOP = "top"
    private const val RIGHT = "right"
    private const val BOTTOM = "bottom"
    private const val NEXT_PLAYER = "next_player"
    private const val QUARTER_TURNS = "quarter_turns"
    private const val BOARD_SIZE = "board_size"
    private const val SCAN_INTERVAL_MS = "scan_interval_ms"
    private const val PANEL_RECAPTURE = "panel_recapture"

    const val DEFAULT_SCAN_INTERVAL_MS = 350
    const val MIN_SCAN_INTERVAL_MS = 100
    const val MAX_SCAN_INTERVAL_MS = 2000

    private fun preferences(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun calibrated(context: Context) = preferences(context).getBoolean(CALIBRATED, false)

    fun loadCalibration(context: Context, width: Int, height: Int): BoardCalibration {
        val p = preferences(context)
        val fallback = defaultBoardCalibration(width, height).copy(boardSize = boardSize(context))
        if (!p.getBoolean(CALIBRATED, false)) return fallback
        return runCatching {
            BoardCalibration(p.getFloat(LEFT, fallback.left), p.getFloat(TOP, fallback.top),
                p.getFloat(RIGHT, fallback.right), p.getFloat(BOTTOM, fallback.bottom), fallback.boardSize)
        }.getOrDefault(fallback)
    }

    fun saveCalibration(context: Context, calibration: BoardCalibration, complete: Boolean) {
        preferences(context).edit {
            putFloat(LEFT, calibration.left); putFloat(TOP, calibration.top)
            putFloat(RIGHT, calibration.right); putFloat(BOTTOM, calibration.bottom)
            if (complete) putBoolean(CALIBRATED, true)
        }
    }

    fun nextPlayer(context: Context): NextPlayerMode = runCatching {
        NextPlayerMode.valueOf(preferences(context).getString(NEXT_PLAYER, NextPlayerMode.AUTO.name)!!)
    }.getOrDefault(NextPlayerMode.AUTO)

    fun setNextPlayer(context: Context, mode: NextPlayerMode) {
        preferences(context).edit { putString(NEXT_PLAYER, mode.name) }
    }

    fun quarterTurns(context: Context) = preferences(context).getInt(QUARTER_TURNS, 0)

    fun setQuarterTurns(context: Context, turns: Int) {
        preferences(context).edit { putInt(QUARTER_TURNS, ((turns % 4) + 4) % 4) }
    }

    fun boardSize(context: Context): Int = preferences(context).getInt(BOARD_SIZE, 19)
        .takeIf { it in SUPPORTED_BOARD_SIZES } ?: 19

    fun setBoardSize(context: Context, size: Int) {
        require(size in SUPPORTED_BOARD_SIZES) { "Board size must be 9, 13, or 19" }
        preferences(context).edit {
            putInt(BOARD_SIZE, size)
            if (size != boardSize(context)) putBoolean(CALIBRATED, false)
        }
    }

    fun scanIntervalMs(context: Context): Int =
        preferences(context).getInt(SCAN_INTERVAL_MS, DEFAULT_SCAN_INTERVAL_MS)
            .coerceIn(MIN_SCAN_INTERVAL_MS, MAX_SCAN_INTERVAL_MS)

    fun setScanIntervalMs(context: Context, value: Int) {
        preferences(context).edit {
            putInt(SCAN_INTERVAL_MS, value.coerceIn(MIN_SCAN_INTERVAL_MS, MAX_SCAN_INTERVAL_MS))
        }
    }

    /** Refresh crossings hidden by our own panel by briefly hiding it. On by default. */
    fun panelRecapture(context: Context) = preferences(context).getBoolean(PANEL_RECAPTURE, true)

    fun setPanelRecapture(context: Context, enabled: Boolean) {
        preferences(context).edit { putBoolean(PANEL_RECAPTURE, enabled) }
    }
}
