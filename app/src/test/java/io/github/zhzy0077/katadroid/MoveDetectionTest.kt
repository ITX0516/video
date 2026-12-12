package io.github.zhzy0077.katadroid

import io.github.zhzy0077.katadroid.assistant.RecognizedBoard
import io.github.zhzy0077.katadroid.assistant.detectMove
import io.github.zhzy0077.katadroid.assistant.winrateDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoveDetectionTest {
    private fun board(vararg stones: Pair<Int, Int>, size: Int = 9): RecognizedBoard {
        val colors = MutableList(size * size) { 0 }
        for ((move, color) in stones) colors[move] = color
        return RecognizedBoard(colors, size)
    }

    @Test fun detectsABlackMove() {
        val move = detectMove(board(), board(40 to 1))
        assertEquals(1, move?.player)
        assertEquals(40, move?.move)
    }

    @Test fun detectsAWhiteMove() {
        val move = detectMove(board(40 to 1), board(40 to 1, 41 to 2))
        assertEquals(2, move?.player)
        assertEquals(41, move?.move)
    }

    @Test fun captureStillAttributesTheMover() {
        // Black plays 40, capturing a white stone at 39 (39 flips 2 -> 0).
        val move = detectMove(board(39 to 2), board(40 to 1))
        assertEquals(1, move?.player)
        assertEquals(40, move?.move)
    }

    @Test fun noAddedStoneReturnsNull() {
        // A stone disappears with nothing added — not a move.
        assertNull(detectMove(board(40 to 1), board()))
    }

    @Test fun bothColorsAddedReturnsNull() {
        assertNull(detectMove(board(), board(40 to 1, 41 to 2)))
    }

    @Test fun boardSizeMismatchReturnsNull() {
        assertNull(detectMove(board(size = 9), board(size = 13)))
    }

    @Test fun winrateDeltaFromBlackPerspective() {
        assertEquals(2.5f, winrateDelta(1, 40f, 42.5f)!!, 0.0001f)
        assertEquals(-3.0f, winrateDelta(1, 55f, 52f)!!, 0.0001f)
    }

    @Test fun winrateDeltaFromWhitePerspectiveIsFlipped() {
        // Black winrate drops 42.5 -> 40, which is good for white.
        assertEquals(2.5f, winrateDelta(2, 42.5f, 40f)!!, 0.0001f)
        assertEquals(-3.0f, winrateDelta(2, 52f, 55f)!!, 0.0001f)
    }

    @Test fun winrateDeltaMissingInputsIsNull() {
        assertNull(winrateDelta(1, null, 40f))
        assertNull(winrateDelta(1, 40f, null))
        assertNull(winrateDelta(1, Float.NaN, 40f))
    }
}
