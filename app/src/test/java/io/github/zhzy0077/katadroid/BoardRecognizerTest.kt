package io.github.zhzy0077.katadroid

import io.github.zhzy0077.katadroid.assistant.BoardCalibration
import io.github.zhzy0077.katadroid.assistant.BoardGridLocator
import io.github.zhzy0077.katadroid.assistant.BoardRecognizer
import io.github.zhzy0077.katadroid.assistant.NextPlayerMode
import io.github.zhzy0077.katadroid.assistant.RecognizedBoard
import io.github.zhzy0077.katadroid.assistant.ScreenPoint
import io.github.zhzy0077.katadroid.assistant.changesAnalysedPosition
import io.github.zhzy0077.katadroid.assistant.defaultBoardCalibration
import io.github.zhzy0077.katadroid.assistant.winRatePercentages
import io.github.zhzy0077.katadroid.engine.AnalysisCandidate
import io.github.zhzy0077.katadroid.engine.GoRules
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardRecognizerTest {
    @Test
    fun defaultCalibrationIsCenteredSquareWithMargins() {
        val portrait = defaultBoardCalibration(1000, 2000)
        assertEquals(0.05f, portrait.left, 0.0001f)
        assertEquals(0.95f, portrait.right, 0.0001f)
        assertEquals(0.275f, portrait.top, 0.0001f)
        assertEquals(0.725f, portrait.bottom, 0.0001f)
        assertEquals(900f, (portrait.right - portrait.left) * 1000, 0.001f)
        assertEquals(900f, (portrait.bottom - portrait.top) * 2000, 0.001f)

        val landscape = defaultBoardCalibration(2000, 1000)
        assertEquals(0.5f, (landscape.left + landscape.right) / 2f, 0.0001f)
        assertEquals(0.5f, (landscape.top + landscape.bottom) / 2f, 0.0001f)
        assertEquals(900f, (landscape.right - landscape.left) * 2000, 0.001f)
        assertEquals(900f, (landscape.bottom - landscape.top) * 1000, 0.001f)
    }

    @Test
    fun pointRotatesAllCornersClockwiseAndNormalizesQuarterTurns() {
        val calibration = BoardCalibration(0.1f, 0.2f, 0.9f, 0.8f)
        val corners = listOf(0, 18, 360, 342)
        val expected = listOf(
            listOf(point(10, 20), point(90, 20), point(90, 80), point(10, 80)),
            listOf(point(90, 20), point(90, 80), point(10, 80), point(10, 20)),
            listOf(point(90, 80), point(10, 80), point(10, 20), point(90, 20)),
            listOf(point(10, 80), point(10, 20), point(90, 20), point(90, 80)),
        )
        for ((cornerIndex, move) in corners.withIndex()) {
            for (turns in 0..3) {
                assertPoint(expected[cornerIndex][turns], calibration.point(move, 100, 100, turns))
            }
        }
        assertPoint(calibration.point(0, 100, 100, 3), calibration.point(0, 100, 100, -1))
        assertPoint(calibration.point(360, 100, 100, 1), calibration.point(360, 100, 100, 5))
    }

    @Test
    fun invalidCalibrationsAndRecognizedColorsAreRejected() {
        val invalid = listOf<() -> BoardCalibration>(
            { BoardCalibration(0.5f, 0f, 0.5f, 1f) },
            { BoardCalibration(0.8f, 0f, 0.2f, 1f) },
            { BoardCalibration(0f, 0.5f, 1f, 0.5f) },
            { BoardCalibration(-0.1f, 0f, 1f, 1f) },
            { BoardCalibration(0f, 0f, 1.1f, 1f) },
            { BoardCalibration(Float.NaN, 0f, 1f, 1f) },
            { BoardCalibration(0f, 0f, Float.POSITIVE_INFINITY, 1f) },
        )
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { it() } }
        assertThrows(IllegalArgumentException::class.java) { RecognizedBoard(List(360) { 0 }) }
        assertThrows(IllegalArgumentException::class.java) {
            RecognizedBoard(List(361) { if (it == 0) 4 else 0 })
        }
    }

    @Test
    fun positionContainsOnlyInitialStonesAndUsesRequestedNextPlayer() {
        val board = RecognizedBoard(MutableList(361) { 0 }.apply {
            this[0] = 1
            this[20] = 1
            this[360] = 2
        })
        assertEquals(2, board.blackCount)
        assertEquals(1, board.whiteCount)

        val automatic = board.toPosition(NextPlayerMode.AUTO, GoRules.JAPANESE, 6.5f)
        assertEquals(listOf(0, 20), automatic.initialBlack)
        assertEquals(listOf(360), automatic.initialWhite)
        assertTrue(automatic.moves.isEmpty())
        assertEquals(2, automatic.initialPlayer)
        assertEquals(2, automatic.nextPlayer)
        assertEquals(GoRules.JAPANESE, automatic.rules)
        assertEquals(6.5f, automatic.komi, 0f)
        assertEquals(1, board.toPosition(NextPlayerMode.BLACK, GoRules.CHINESE, 7.5f).nextPlayer)
        assertEquals(2, board.toPosition(NextPlayerMode.WHITE, GoRules.CHINESE, 7.5f).nextPlayer)

        val equal = RecognizedBoard(List(361) { if (it == 0) 1 else if (it == 360) 2 else 0 })
        assertEquals(1, equal.toPosition(NextPlayerMode.AUTO, GoRules.CHINESE, 7.5f).nextPlayer)
        val otherBalance = RecognizedBoard(List(361) { if (it == 0 || it == 20) 1 else 0 })
        assertEquals(1, otherBalance.toPosition(NextPlayerMode.AUTO, GoRules.CHINESE, 7.5f).nextPlayer)
    }

    @Test
    fun uncertainStoneIsNotEmptyAndCannotReceiveCandidates() {
        val uncertainMove = 9 + 9 * 19
        val colors = MutableList(361) { 0 }.apply {
            this[0] = 1
            this[1] = 2
            this[uncertainMove] = 3
        }
        val board = RecognizedBoard(colors)
        assertEquals(1, board.unknownCount)
        assertFalse(board.isCertainlyEmpty(uncertainMove))
        assertTrue(board.isCertainlyEmpty(2))

        // Unknown points are analyzed as empty (typical after a capture), but never receive candidates.
        val position = board.toPosition(NextPlayerMode.BLACK, GoRules.CHINESE, 7.5f)
        assertEquals(listOf(0), position.initialBlack)
        assertEquals(listOf(1), position.initialWhite)
        val candidates = listOf(0, 1, uncertainMove, 2, 361).mapIndexed { index, move ->
            AnalysisCandidate(('A' + index).toString(), move, 20, 60f, 1f, listOf(move))
        }
        val analysis = PositionAnalysis(position, 100, 62.5f, 1.2f, 1.1f, candidates, "test")
        assertEquals(listOf(2, 361), board.filterUnsafeCandidates(analysis).candidates.map { it.move })
    }

    @Test
    fun protectedCandidateIntersectionsKeepTheirPreviousValue() {
        val move = 4 + 4 * 19
        val previous = MutableList(361) { 0 }.apply { this[move] = 1 }
        val corrected = MutableList(361) { 0 }.apply { this[0] = 2 }
        val recognized = RecognizedBoard(corrected)
        val protected = recognized.keepProtected(RecognizedBoard(previous), setOf(move))
        assertEquals(1, protected.colors[move])
        assertEquals(2, protected.colors[0])
        assertTrue(recognized.keepProtected(RecognizedBoard(previous), emptySet()) === recognized)
        assertTrue(recognized.keepProtected(null, setOf(move)) === recognized)
    }

    @Test
    fun occupiedPatchWithUncertainColorBecomesUnknownInsteadOfEmpty() {
        val size = 400
        val calibration = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f)
        val uncertainMove = 9 + 9 * 19
        val pixel = woodBoardPixel(size, calibration, 0, mapOf(uncertainMove to rgb(115, 115, 115)))
        val recognized = BoardRecognizer.recognize(size, size, calibration, 0, pixel)
        assertEquals(3, recognized.colors[uncertainMove])
        assertFalse(recognized.isCertainlyEmpty(uncertainMove))
    }

    @Test
    fun saturatedCaptureMarkerIsTreatedAsEmptyPoint() {
        val size = 400
        val calibration = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f)
        val capturedMove = 6 + 14 * 19
        // A red capture box on an empty intersection must not become an unknown stone.
        val pixel = woodBoardPixel(size, calibration, 0, mapOf(capturedMove to rgb(214, 60, 52)))
        val recognized = BoardRecognizer.recognize(size, size, calibration, 0, pixel)
        assertEquals(0, recognized.colors[capturedMove])
        assertEquals(0, recognized.unknownCount)
    }

    @Test
    fun gridLocatorRefinesCalibrationOnlyWithLineEvidence() {
        val size = 400
        val actual = BoardCalibration(0.1f, 0.1f, 0.9f, 0.9f)
        val initial = BoardCalibration(0.1222f, 0.1222f, 0.9222f, 0.9222f)
        val located = BoardGridLocator.locate(size, size, initial, woodBoardPixel(size, actual, 0, emptyMap()))
        assertTrue(located != null)
        val refined = located!!
        assertEquals(actual.left, refined.left, 0.025f)
        assertEquals(actual.top, refined.top, 0.025f)
        assertEquals(actual.right, refined.right, 0.025f)
        assertEquals(actual.bottom, refined.bottom, 0.025f)
        assertNull(BoardGridLocator.locate(size, size, initial) { _, _ -> rgb(196, 150, 85) })
    }

    @Test
    fun gridLocatorRefinesSmallBoardsWithSelectedLineCount() {
        val size = 400
        for (boardSize in listOf(9, 13)) {
            val actual = BoardCalibration(0.1f, 0.1f, 0.9f, 0.9f, boardSize)
            val initial = BoardCalibration(0.1222f, 0.1222f, 0.9222f, 0.9222f, boardSize)
            val located = BoardGridLocator.locate(size, size, initial, woodBoardPixel(size, actual, 0, emptyMap()))
            assertTrue("Board size $boardSize", located != null)
            val refined = located!!
            assertEquals(boardSize, refined.boardSize)
            assertEquals(actual.left, refined.left, 0.025f)
            assertEquals(actual.top, refined.top, 0.025f)
            assertEquals(actual.right, refined.right, 0.025f)
            assertEquals(actual.bottom, refined.bottom, 0.025f)
        }
    }

    @Test
    fun winRateBarUsesBlackPerspectiveAndComplementaryPercentages() {
        assertEquals(64 to 36, winRatePercentages(63.6f))
        assertEquals(0 to 100, winRatePercentages(0.49f))
        assertEquals(100 to 0, winRatePercentages(99.6f))
    }

    @Test
    fun syntheticWoodBoardFindsStonesButNotGridLinesAtEveryRotation() {
        val size = 400
        val calibration = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f)
        val blackMove = 3 + 3 * 19
        val whiteMove = 15 + 3 * 19
        val emptyMove = 9 + 9 * 19
        val stones = mapOf(blackMove to rgb(35, 30, 25), whiteMove to rgb(238, 236, 228))
        val expected = MutableList(361) { 0 }.apply {
            this[blackMove] = 1
            this[whiteMove] = 2
        }

        for (turns in 0..3) {
            val pixel = woodBoardPixel(size, calibration, turns, stones)
            val recognized = BoardRecognizer.recognize(size, size, calibration, turns, pixel)
            assertEquals("Rotation $turns", expected, recognized.colors)
            assertEquals(0, recognized.colors[emptyMove])
        }
    }

    @Test
    fun smallBoardsRecognizeStonesAndUseTheirOwnPassCoordinate() {
        val size = 400
        for (boardSize in listOf(9, 13)) {
            val calibration = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f, boardSize)
            val blackMove = 1 + boardSize
            val whiteMove = boardSize - 2 + boardSize
            val stones = mapOf(blackMove to rgb(35, 30, 25), whiteMove to rgb(238, 236, 228))
            val expected = MutableList(boardSize * boardSize) { 0 }.apply {
                this[blackMove] = 1
                this[whiteMove] = 2
            }
            for (turns in 0..3) {
                val recognized = BoardRecognizer.recognize(
                    size, size, calibration, turns, woodBoardPixel(size, calibration, turns, stones),
                )
                assertEquals("Board $boardSize, rotation $turns", expected, recognized.colors)
                assertEquals(boardSize, recognized.boardSize)
            }

            val board = RecognizedBoard(expected, boardSize)
            val position = board.toPosition(NextPlayerMode.AUTO, GoRules.CHINESE, 7.5f)
            assertEquals(boardSize, position.boardSize)
            assertEquals(boardSize * boardSize, position.pass)
            assertEquals(listOf(blackMove), position.initialBlack)
            assertEquals(listOf(whiteMove), position.initialWhite)
            val candidates = listOf(blackMove, whiteMove, board.pass).mapIndexed { index, move ->
                AnalysisCandidate(('A' + index).toString(), move, 20, 60f, 1f, listOf(move))
            }
            val analysis = PositionAnalysis(position, 100, 62.5f, 1.2f, 1.1f, candidates, "test")
            assertEquals(listOf(board.pass), board.filterUnsafeCandidates(analysis).candidates.map { it.move })
        }
    }

    @Test
    fun outerLineStonesAreNotDraggedTowardsTheBorderLine() {
        val size = 400
        val calibration = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f)
        val black = rgb(35, 30, 25)
        val white = rgb(238, 236, 228)
        val stones = mapOf(
            0 to black, 18 to white, 342 to white, 360 to black, 9 to black, 171 to white,
        )
        val expected = MutableList(361) { 0 }.apply {
            this[0] = 1
            this[18] = 2
            this[342] = 2
            this[360] = 1
            this[9] = 1
            this[171] = 2
        }
        val recognized = BoardRecognizer.recognize(
            size, size, calibration, 0, woodBoardPixel(size, calibration, 0, stones),
        )
        assertEquals(expected, recognized.colors)
    }

    @Test
    fun gridSupportDropsWhenTheFrameNoLongerMatchesTheBoard() {
        val size = 400
        val actual = BoardCalibration(0.1f, 0.1f, 0.9f, 0.9f)
        val pixel = woodBoardPixel(size, actual, 0, emptyMap())
        val aligned = BoardGridLocator.support(size, size, actual, pixel)
        val spacing = (actual.right - actual.left) / 18f
        val shifted = BoardGridLocator.support(
            size, size,
            actual.copy(
                left = actual.left + spacing * 0.5f, right = actual.right + spacing * 0.5f,
                top = actual.top + spacing * 0.5f, bottom = actual.bottom + spacing * 0.5f,
            ),
            pixel,
        )
        assertTrue("Aligned support $aligned", aligned >= 0.08f)
        assertTrue("Shifted support $shifted", shifted < aligned * 0.5f)
    }

    @Test
    fun gridSupportSurvivesADenseBoard() {
        val size = 400
        val calibration = BoardCalibration(0.1f, 0.1f, 0.9f, 0.9f)
        // Stones cover the lines they sit on, which used to collapse the evidence on a full board.
        val stones = (0 until 361).filter { it % 3 != 0 }.associateWith { move ->
            if (move % 2 == 0) rgb(35, 30, 25) else rgb(238, 236, 228)
        }
        val aligned = BoardGridLocator.support(size, size, calibration,
            woodBoardPixel(size, calibration, 0, stones, stoneRadius = 0.46f))
        assertTrue("Dense aligned support $aligned", aligned >= 0.08f)
    }

    @Test
    fun emptyToUnknownFlickerDoesNotChangeTheAnalysedPosition() {
        val withStone = RecognizedBoard(MutableList(361) { 0 }.apply { this[0] = 1 })
        // A crossing flickering between empty and unknown keeps the same analysed position.
        val flicker = RecognizedBoard(MutableList(361) { 0 }.apply {
            this[0] = 1
            this[5] = 3
        })
        assertFalse(flicker.changesAnalysedPosition(withStone))
        // A real change still counts.
        val coloured = RecognizedBoard(MutableList(361) { 0 }.apply {
            this[0] = 1
            this[5] = 2
        })
        assertTrue(coloured.changesAnalysedPosition(withStone))
        // A stone vanishing into unknown is a real change too.
        assertTrue(flicker.changesAnalysedPosition(coloured))
        // No previous frame always counts as changed, and an unknown-to-empty flip is stable.
        assertTrue(withStone.changesAnalysedPosition(null))
        assertFalse(withStone.changesAnalysedPosition(flicker))
    }

    @Test
    fun smallFrameOffsetStillRecognisesStones() {
        val size = 400
        val actual = BoardCalibration(0.05f, 0.05f, 0.95f, 0.95f)
        val spacing = (actual.right - actual.left) / 18f
        val shifted = actual.copy(
            left = actual.left + spacing * 0.12f, right = actual.right + spacing * 0.12f,
            top = actual.top + spacing * 0.12f, bottom = actual.bottom + spacing * 0.12f,
        )
        val blackMove = 3 + 3 * 19
        val whiteMove = 15 + 3 * 19
        val stones = mapOf(blackMove to rgb(35, 30, 25), whiteMove to rgb(238, 236, 228))
        val recognized = BoardRecognizer.recognize(
            size, size, shifted, 0, woodBoardPixel(size, actual, 0, stones),
        )
        assertEquals(1, recognized.colors[blackMove])
        assertEquals(2, recognized.colors[whiteMove])
        assertEquals(0, recognized.colors[9 + 9 * 19])
    }

    @Test
    fun uniformWhiteOrPaleBackgroundDoesNotInventWhiteStones() {
        val width = 320
        val height = 240
        val calibration = BoardCalibration(0f, 0f, 1f, 1f)
        for (background in listOf(rgb(255, 255, 255), rgb(232, 225, 211))) {
            val recognized = BoardRecognizer.recognize(width, height, calibration) { x, y ->
                assertTrue(x in 0 until width)
                assertTrue(y in 0 until height)
                background
            }
            assertTrue(recognized.colors.all { it == 0 })
            assertEquals(0, recognized.whiteCount)
        }
    }

    private fun woodBoardPixel(
        size: Int,
        calibration: BoardCalibration,
        quarterTurns: Int,
        stones: Map<Int, Int>,
        stoneRadius: Float = 0.40f,
    ): (Int, Int) -> Int {
        val wood = rgb(196, 150, 85)
        val grid = rgb(85, 64, 35)
        val left = calibration.left * size
        val top = calibration.top * size
        val right = calibration.right * size
        val bottom = calibration.bottom * size
        val boardSize = calibration.boardSize
        val intervals = boardSize - 1
        val spacing = (right - left) / intervals
        val stoneRadiusSquared = (spacing * stoneRadius) * (spacing * stoneRadius)
        val stonePixels = stones.map { (move, color) ->
            val center = calibration.point(move, size, size, quarterTurns)
            Triple(center.x, center.y, color)
        }
        return { x, y ->
            val stone = stonePixels.firstOrNull { (centerX, centerY, _) ->
                val dx = x - centerX
                val dy = y - centerY
                dx * dx + dy * dy <= stoneRadiusSquared
            }
            if (stone != null) {
                stone.third
            } else {
                val column = ((x - left) / spacing).roundToInt()
                val row = ((y - top) / spacing).roundToInt()
                val onVertical = column in 0 until boardSize && x >= left && x <= right && y >= top && y <= bottom &&
                    abs(x - (left + column * spacing)) <= 0.75f
                val onHorizontal = row in 0 until boardSize && x >= left && x <= right && y >= top && y <= bottom &&
                    abs(y - (top + row * spacing)) <= 0.75f
                if (onVertical || onHorizontal) grid else wood
            }
        }
    }

    private fun rgb(red: Int, green: Int, blue: Int): Int =
        (0xff shl 24) or (red shl 16) or (green shl 8) or blue

    private fun point(x: Int, y: Int) = ScreenPoint(x.toFloat(), y.toFloat())

    private fun assertPoint(expected: ScreenPoint, actual: ScreenPoint) {
        assertEquals(expected.x, actual.x, 0.0001f)
        assertEquals(expected.y, actual.y, 0.0001f)
    }
}
