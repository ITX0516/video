package io.github.zhzy0077.katadroid

import io.github.zhzy0077.katadroid.assistant.BoardAutoLocator
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardAutoLocatorTest {
    @Test
    fun findsBoardAnywhereOnScreenFromGridLines() {
        val width = 832
        val height = 1800
        val left = 36
        val top = 520
        val spacing = 760f / 18f
        val located = BoardAutoLocator.locate(width, height, screen(width, height, left, top, spacing))
        assertTrue(located != null)
        val calibration = located!!
        assertEquals(left.toFloat() / width, calibration.left, 0.02f)
        assertEquals(top.toFloat() / height, calibration.top, 0.02f)
        assertEquals((left + 18 * spacing) / width, calibration.right, 0.02f)
        assertEquals((top + 18 * spacing) / height, calibration.bottom, 0.02f)
    }

    @Test
    fun findsSmallerBoardInLandscape() {
        val width = 2000
        val height = 1000
        val left = 600
        val top = 120
        val spacing = 620f / 18f
        val located = BoardAutoLocator.locate(width, height, screen(width, height, left, top, spacing))
        assertTrue(located != null)
        assertEquals(left.toFloat() / width, located!!.left, 0.02f)
        assertEquals(top.toFloat() / height, located.top, 0.02f)
    }

    @Test
    fun findsNineAndThirteenLineBoards() {
        val width = 900
        val height = 1600
        val left = 80
        val top = 400
        for (boardSize in listOf(9, 13)) {
            val spacing = 720f / (boardSize - 1)
            val located = BoardAutoLocator.locate(
                width, height, screen(width, height, left, top, spacing, boardSize), boardSize,
            )
            assertTrue("Board size $boardSize", located != null)
            val calibration = located!!
            assertEquals(boardSize, calibration.boardSize)
            assertEquals(left.toFloat() / width, calibration.left, 0.02f)
            assertEquals(top.toFloat() / height, calibration.top, 0.02f)
            assertEquals((left + (boardSize - 1) * spacing) / width, calibration.right, 0.02f)
            assertEquals((top + (boardSize - 1) * spacing) / height, calibration.bottom, 0.02f)
        }
    }

    @Test
    fun locateBestFindsTheBoardsOwnSizeInsteadOfTheSelectedOne() {
        val width = 900
        val height = 1600
        val left = 80
        val top = 400
        val spacing = 720f / 12f
        val located = BoardAutoLocator.locateBest(
            width, height, screen(width, height, left, top, spacing, boardSize = 13), preferred = 19,
        )
        assertTrue(located != null)
        assertEquals(13, located!!.boardSize)
    }

    @Test
    fun plainInterfaceWithoutABoardIsRejected() {
        val width = 900
        val height = 1600
        val background = rgb(246, 246, 244)
        val bar = rgb(214, 214, 210)
        val result = BoardAutoLocator.locate(width, height, pixel = { _, y ->
            if (y in 80..110 || y in 1500..1540 || y % 190 == 0) bar else background
        })
        assertNull(result)
    }

    @Test
    fun evenlySpacedTextColumnIsNotMistakenForAGrid() {
        val width = 900
        val height = 1600
        val background = rgb(246, 246, 244)
        val text = rgb(60, 60, 60)
        val result = BoardAutoLocator.locate(width, height, pixel = { x, y ->
            // Repeated short text lines cannot provide 19 long vertical lines.
            if (x % 60 < 2 && y % 40 < 12) text else background
        })
        assertNull(result)
    }

    private fun screen(
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        spacing: Float,
        boardSize: Int = 19,
    ): (Int, Int) -> Int {
        val background = rgb(246, 246, 244)
        val wood = rgb(214, 166, 96)
        val line = rgb(96, 74, 46)
        val right = left + (boardSize - 1) * spacing
        val bottom = top + (boardSize - 1) * spacing
        return { x, y ->
            when {
                x < left || x > right || y < top || y > bottom -> background
                else -> {
                    val fx = (x - left) / spacing
                    val fy = (y - top) / spacing
                    val dx = abs(fx - fx.roundToInt()) * spacing
                    val dy = abs(fy - fy.roundToInt()) * spacing
                    if (dx <= 1.2f || dy <= 1.2f) line else wood
                }
            }
        }
    }

    private fun rgb(red: Int, green: Int, blue: Int): Int =
        (0xff shl 24) or (red shl 16) or (green shl 8) or blue
}
