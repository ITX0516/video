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

    private fun preferences(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun calibrated(context: Context) = preferences(context).getBoolean(CALIBRATED, false)

    fun loadCalibration(context: Context, width: Int, height: Int): BoardCalibration {
        val p = preferences(context)
        val fallback = defaultBoardCalibration(width, height)
        if (!p.getBoolean(CALIBRATED, false)) return fallback
        return runCatching {
            BoardCalibration(p.getFloat(LEFT, fallback.left), p.getFloat(TOP, fallback.top),
                p.getFloat(RIGHT, fallback.right), p.getFloat(BOTTOM, fallback.bottom))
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
}
