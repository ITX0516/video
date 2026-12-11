package io.github.zhzy0077.katadroid.engine

import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicBoolean

@Keep
object NativeKataGo {
    init { System.loadLibrary("katadroid") }

    external fun boardPosition(position: String): IntArray
    external fun featuresPosition(position: String): FloatArray
    fun board(position: AnalysisPosition) = boardPosition(position.json().toString())
    fun features(moves: IntArray, komi: Float) = featuresPosition(AnalysisPosition(moves.toList(), komi).json().toString())
    external fun create(runtime: LiteRtNetwork, modelPath: String, modelName: String, modelVersion: Int): Long
    external fun destroy(handle: Long)
    external fun setPositionJson(handle: Long, position: String)
    external fun clearSearchAndCache(handle: Long)
    external fun analyze(handle: Long, visits: Int, cancelled: AtomicBoolean): String?
    external fun analyzeForTime(handle: Long, milliseconds: Int, maxVisits: Int, cancelled: AtomicBoolean): String?
    external fun evaluatePosition(handle: Long, position: String, symmetry: Int): String
}

class BoardSnapshot private constructor(private val data: IntArray, boardSize: Int) {
    private val area = boardSize * boardSize
    val blackToMove get() = data[area] == 1
    val blackCaptures get() = data[area + 1]
    val whiteCaptures get() = data[area + 2]
    val finished get() = data[area + 3] != 0
    fun color(point: Int) = data[point]
    fun isLegal(point: Int) = point in 0..area && !finished && data[area + 5 + point] != 0

    companion object {
        fun from(position: AnalysisPosition) = BoardSnapshot(NativeKataGo.board(position), position.boardSize)
    }
}
