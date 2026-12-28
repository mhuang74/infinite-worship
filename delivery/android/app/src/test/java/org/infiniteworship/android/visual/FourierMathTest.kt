package org.infiniteworship.android.visual

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Acceptance tests for issue #88: pure Fourier math, contour tracing, Latin
 * calligraphy glyph table, and the primitive FourierCharacter contract.
 * Pure JVM: no Android framework or Robolectric.
 */
class FourierMathTest {

    private fun p(x: Double, y: Double, jump: Boolean = false) = DoublePoint(x, y, jump)

    private fun squareStroke(): List<DoublePoint> = listOf(
        p(0.0, 0.0),
        p(1.0, 0.0),
        p(1.0, 1.0),
        p(0.0, 1.0),
        p(0.0, 0.0),
    )

    private fun circleStroke(samples: Int = 64): List<DoublePoint> =
        (0..samples).map { i ->
            val angle = FourierMath.TAU * i / samples
            p(Math.cos(angle), Math.sin(angle))
        }

    private fun bounds(points: List<DoublePoint>): DoubleArray {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (point in points) {
            if (point.x < minX) minX = point.x
            if (point.x > maxX) maxX = point.x
            if (point.y < minY) minY = point.y
            if (point.y > maxY) maxY = point.y
        }
        return doubleArrayOf(minX, maxX, minY, maxY)
    }

    private fun assertFinite(points: List<DoublePoint>) {
        for (point in points) {
            assertTrue("non-finite x ${point.x}", point.x.isFinite())
            assertTrue("non-finite y ${point.y}", point.y.isFinite())
        }
    }

    @Test
    fun fourierCharacterConstantsMatchContract() {
        assertEquals(1024, FourierCharacter.N)
        assertEquals(360, FourierCharacter.DEFAULT_K)
        assertEquals(1, FourierCharacter.K_MIN)
        assertEquals(512, FourierCharacter.K_MAX)
        assertEquals(0.011, FourierCharacter.CJK_PEN_MIN, 0.0)
        assertEquals(0.026, FourierCharacter.CJK_PEN_MAX, 0.0)
        assertEquals(0.0085, FourierCharacter.PEN_MIN, 0.0)
        assertEquals(0.044, FourierCharacter.PEN_MAX, 0.0)
        assertEquals(0.25, FourierCharacter.PEN_HORIZONTAL, 0.0)
        assertEquals(0.36, FourierCharacter.BASE_SCALE_FRACTION, 0.0)
        assertEquals(0.35, FourierCharacter.ZOOM_MIN, 0.0)
        assertEquals(8.0, FourierCharacter.ZOOM_MAX, 0.0)
        assertEquals(10.0, FourierCharacter.LOOP_SECONDS, 0.0)
        assertEquals(1.15, FourierCharacter.HOLD_SECONDS, 0.0)
        assertEquals(20000, FourierCharacter.MAX_POINTS)
        assertEquals(384, FourierCharacter.CJK_RASTER)
        assertEquals(0.22, LatinGlyphs.SLANT, 0.0)
        assertEquals(0.24, LatinGlyphs.GLYPH_GAP, 0.0)
        assertEquals(Math.PI * 2.0, FourierMath.TAU, 0.0)
    }

    @Test
    fun glyphTableCoversAsciiAlphabetDigitsAndPunctuation() {
        val punctuation = listOf(
            ' ', '.', ',', '!', '?', '\'', '"', '-', '_', ':', ';',
            '/', '\\', '(', ')', '[', ']', '+', '=', '*',
        )
        assertEquals(20, punctuation.size)
        for (c in ('A'..'Z')) {
            assertNotNull("missing glyph $c", LatinGlyphs.glyph(c))
        }
        for (c in ('0'..'9')) {
            assertNotNull("missing glyph $c", LatinGlyphs.glyph(c))
        }
        for (c in punctuation) {
            assertNotNull("missing glyph $c", LatinGlyphs.glyph(c))
        }
        val space = LatinGlyphs.glyph(' ')!!
        assertEquals(0.34, space.width, 0.0)
        assertTrue(space.strokes.isEmpty())

        assertEquals(8, LatinGlyphs.CHAR_ALIASES.size)
        assertEquals(' ', LatinGlyphs.CHAR_ALIASES['\n'])
        assertEquals(' ', LatinGlyphs.CHAR_ALIASES['\t'])
        assertEquals('\'', LatinGlyphs.CHAR_ALIASES['’'])
        assertEquals('\'', LatinGlyphs.CHAR_ALIASES['‘'])
        assertEquals('"', LatinGlyphs.CHAR_ALIASES['“'])
        assertEquals('"', LatinGlyphs.CHAR_ALIASES['”'])
        assertEquals('-', LatinGlyphs.CHAR_ALIASES['–'])
        assertEquals('-', LatinGlyphs.CHAR_ALIASES['—'])
    }

    @Test
    fun buildPathUppercasesAppliesAliasesAndRejectsSpacesAndCjk() {
        val upper = LatinGlyphs.buildPath('A')
        val lower = LatinGlyphs.buildPath('a')
        assertNotNull(upper)
        assertEquals(upper, lower)
        assertEquals(upper, LatinGlyphs.buildPath("A"))
        assertEquals(LatinGlyphs.buildPath('\''), LatinGlyphs.buildPath('’'))
        assertEquals(LatinGlyphs.buildPath('-'), LatinGlyphs.buildPath('—'))
        assertNull(LatinGlyphs.buildPath(' '))
        assertNull(LatinGlyphs.buildPath("   "))
        assertNull(LatinGlyphs.buildPath("齊"))
        assertNull(LatinGlyphs.buildPath(""))
    }

    @Test
    fun latinGlyphBuildsReturnNormalized1024FinitePoints() {
        val sample = listOf('A', 'g', 'Z', '0', '9', '?', '—', '’', ' ')
        for (c in sample) {
            if (c == ' ') continue
            val points = LatinGlyphs.buildPath(c)
            assertNotNull("no path for $c", points)
            assertEquals("path size for $c", 1024, points!!.size)
            assertFinite(points)
            val b = bounds(points)
            val centerX = (b[0] + b[1]) / 2.0
            val centerY = (b[2] + b[3]) / 2.0
            assertEquals("center x for $c", 0.0, centerX, 1e-12)
            assertEquals("center y for $c", 0.0, centerY, 1e-12)
            val spanX = b[1] - b[0]
            val spanY = b[3] - b[2]
            assertEquals("max span for $c", 2.0, maxOf(spanX, spanY), 1e-12)
        }
        assertNull(LatinGlyphs.buildPath(' '))
        assertNull(LatinGlyphs.buildPath("齊"))
    }

    @Test
    fun resampleStrokesProducesExactCountWithJumpFlags() {
        val square = FourierMath.resampleStrokes(listOf(squareStroke()), 1024)
        val circle = FourierMath.resampleStrokes(listOf(circleStroke()), 1024)
        assertEquals(1024, square.size)
        assertEquals(1024, circle.size)
        assertFinite(square)
        assertFinite(circle)
        assertTrue("square should have jump-flagged pen-lift bridges", square.any { it.jump })
        assertTrue("circle should have jump-flagged pen-lift bridges", circle.any { it.jump })

        val multi = FourierMath.resampleStrokes(
            listOf(squareStroke(), listOf(p(2.0, 2.0), p(3.0, 2.0), p(3.0, 4.0))),
            1024,
        )
        assertEquals(1024, multi.size)
        assertFinite(multi)
        assertTrue(multi.any { it.jump })

        val tiny = FourierMath.resampleStrokes(
            listOf(squareStroke(), listOf(p(2.0, 2.0), p(3.0, 3.0))),
            5,
        )
        assertEquals(5, tiny.size)
        assertTrue(FourierMath.resampleStrokes(emptyList(), 1024).isEmpty())
        assertTrue(FourierMath.resampleStrokes(listOf(listOf(p(0.0, 0.0), p(0.0, 0.0))), 1024).isEmpty())
    }

    @Test
    fun fullHarmonicReconstructionMatchesInputWithin1e6() {
        val fixtures = listOf(
            "square" to FourierMath.resampleStrokes(listOf(squareStroke()), 1024),
            "circle" to FourierMath.resampleStrokes(listOf(circleStroke()), 1024),
        )
        for ((name, path) in fixtures) {
            val coefficients = FourierMath.computeCoefficients(path)
            assertEquals("$name coefficient count", 1024, coefficients.size)
            assertEquals(
                "$name k values",
                (-512..511).toList().sorted(),
                coefficients.map { it.k }.sorted(),
            )
            for (c in coefficients) {
                assertTrue("$name finite real", c.real.isFinite())
                assertTrue("$name finite imag", c.imaginary.isFinite())
                assertTrue("$name finite radius", c.radius.isFinite())
                assertTrue("$name finite phase", c.phase.isFinite())
                assertEquals("$name radius hypot", Math.hypot(c.real, c.imaginary), c.radius, 1e-15)
                assertEquals("$name phase atan2", Math.atan2(c.imaginary, c.real), c.phase, 1e-15)
            }
            for (i in 1 until coefficients.size) {
                assertTrue(
                    "$name coefficients sorted by radius at $i",
                    coefficients[i - 1].radius >= coefficients[i].radius,
                )
            }

            val character = FourierMath.buildCharacter(path, FourierStyle.CALLIGRAPHY)
            assertEquals(1024, character.pathSize)
            assertEquals(1024, character.coefficientCount)
            assertEquals(FourierStyle.CALLIGRAPHY, character.style)
            assertEquals(FourierCharacter.PEN_MIN, character.penMin, 0.0)
            assertEquals(FourierCharacter.PEN_MAX, character.penMax, 0.0)

            val tipX = DoubleArray(character.coefficientCount + 1)
            val tipY = DoubleArray(character.coefficientCount + 1)
            for (i in 0 until path.size) {
                val theta = FourierMath.TAU * i / path.size
                val full = FourierMath.evaluateTip(coefficients, theta)
                assertEquals("$name reconstructed x at $i", path[i].x, full.x, 1e-6)
                assertEquals("$name reconstructed y at $i", path[i].y, full.y, 1e-6)
                val fromCharacter = FourierMath.evaluateTip(character, 1024, theta)
                assertEquals("$name character x at $i", full.x, fromCharacter.x, 1e-9)
                assertEquals("$name character y at $i", full.y, fromCharacter.y, 1e-9)
                if (i == 0 || i == 127 || i == 512 || i == 1023) {
                    FourierMath.fillTipChain(character, 1024, theta, tipX, tipY)
                    assertEquals("$name tipX[0]", 0.0, tipX[0], 0.0)
                    assertEquals("$name tipY[0]", 0.0, tipY[0], 0.0)
                    assertEquals("$name tipX full", full.x, tipX[1024], 1e-9)
                    assertEquals("$name tipY full", full.y, tipY[1024], 1e-9)
                    for (prefix in listOf(1, 128, 512)) {
                        val partial = FourierMath.evaluateTip(coefficients.take(prefix), theta)
                        assertEquals("$name tip chain x prefix $prefix", partial.x, tipX[prefix], 1e-9)
                        assertEquals("$name tip chain y prefix $prefix", partial.y, tipY[prefix], 1e-9)
                    }
                }
            }
        }
        assertTrue(FourierMath.computeCoefficients(emptyList()).isEmpty())
    }

    @Test
    fun topKErrorDecreasesMonotonically() {
        val path = FourierMath.resampleStrokes(listOf(circleStroke()), 1024)
        val coefficients = FourierMath.computeCoefficients(path)
        val ks = listOf(1, 2, 8, 32, 128, 360, 512, 1024)
        var previous = Double.POSITIVE_INFINITY
        for (k in ks) {
            val active = coefficients.take(k)
            var sumSq = 0.0
            for (i in 0 until path.size) {
                val theta = FourierMath.TAU * i / path.size
                val tip = FourierMath.evaluateTip(active, theta)
                val dx = tip.x - path[i].x
                val dy = tip.y - path[i].y
                sumSq += dx * dx + dy * dy
            }
            val rms = Math.sqrt(sumSq / path.size)
            assertTrue("error at K=$k ($rms) should not exceed previous ($previous)", rms <= previous + 1e-9)
            previous = rms
        }
        assertTrue("full K error should be tiny", previous < 1e-6)
    }

    @Test
    fun tipEvaluationIsFiniteForAllTheta() {
        val path = FourierMath.resampleStrokes(listOf(squareStroke()), 1024)
        val coefficients = FourierMath.computeCoefficients(path)
        val character = FourierMath.buildCharacter(path, FourierStyle.CALLIGRAPHY)
        val thetas = ArrayList<Double>()
        for (i in 0..720) {
            thetas.add(FourierMath.TAU * i / 720.0)
        }
        thetas.addAll(listOf(-1.0, 4.0, 100.0))
        for (theta in thetas) {
            val listTip = FourierMath.evaluateTip(coefficients, theta)
            assertTrue("finite list tip x at $theta", listTip.x.isFinite())
            assertTrue("finite list tip y at $theta", listTip.y.isFinite())
            val characterTip = FourierMath.evaluateTip(character, 360, theta)
            assertTrue("finite character tip x at $theta", characterTip.x.isFinite())
            assertTrue("finite character tip y at $theta", characterTip.y.isFinite())
        }
    }

    @Test
    fun normalisePointsCentersAndScalesSpanToTwo() {
        val points = listOf(
            p(10.0, 20.0),
            p(14.0, 22.0, jump = true),
            p(12.0, 26.0),
            p(10.0, 22.0),
        )
        val normalized = FourierMath.normalisePoints(points)
        assertEquals(4, normalized.size)
        val b = bounds(normalized)
        val centerX = (b[0] + b[1]) / 2.0
        val centerY = (b[2] + b[3]) / 2.0
        assertEquals(0.0, centerX, 1e-12)
        assertEquals(0.0, centerY, 1e-12)
        assertEquals(2.0, maxOf(b[1] - b[0], b[3] - b[2]), 1e-12)
        for (point in normalized) {
            assertTrue(point.x >= -1.0 - 1e-12 && point.x <= 1.0 + 1e-12)
            assertTrue(point.y >= -1.0 - 1e-12 && point.y <= 1.0 + 1e-12)
        }
        assertTrue("jump flag preserved", normalized[1].jump)
        assertFalse(normalized[0].jump)
        assertTrue(FourierMath.normalisePoints(emptyList()).isEmpty())
    }

    @Test
    fun buildJumpMapMarksNeighborsAroundJumps() {
        val points = List(1024) { i -> p(i.toDouble(), 0.0, jump = i == 0 || i == 10) }
        val map = FourierMath.buildJumpMap(points)
        assertEquals(1024, map.size)
        val expected = setOf(1023, 0, 1, 9, 10, 11)
        for (i in 0 until 1024) {
            assertEquals("index $i", if (i in expected) 1.toByte() else 0.toByte(), map[i])
        }
        assertTrue(FourierMath.buildJumpMap(emptyList()).isEmpty())
    }

    @Test
    fun smoothClosedAppliesNeighborWeightsAndKeepsLoopClosed() {
        val square = squareStroke()
        val onePass = FourierMath.smoothClosed(square, 1)
        assertEquals(5, onePass.size)
        assertEquals(0.25, onePass[0].x, 1e-15)
        assertEquals(0.25, onePass[0].y, 1e-15)
        assertEquals(0.75, onePass[1].x, 1e-15)
        assertEquals(0.25, onePass[1].y, 1e-15)
        assertEquals(0.75, onePass[2].x, 1e-15)
        assertEquals(0.75, onePass[2].y, 1e-15)
        assertEquals(0.25, onePass[3].x, 1e-15)
        assertEquals(0.75, onePass[3].y, 1e-15)
        assertEquals(onePass[0], onePass[4])

        val twoPasses = FourierMath.smoothClosed(square, 2)
        assertEquals(5, twoPasses.size)
        assertEquals(0.375, twoPasses[0].x, 1e-15)
        assertEquals(0.375, twoPasses[0].y, 1e-15)
        assertEquals(0.625, twoPasses[1].x, 1e-15)
        assertEquals(0.375, twoPasses[1].y, 1e-15)
        assertEquals(0.625, twoPasses[2].x, 1e-15)
        assertEquals(0.625, twoPasses[2].y, 1e-15)
        assertEquals(0.375, twoPasses[3].x, 1e-15)
        assertEquals(0.625, twoPasses[3].y, 1e-15)
        assertEquals(twoPasses[0], twoPasses[4])
        assertEquals(twoPasses, FourierMath.smoothClosed(onePass, 1))

        val untouched = FourierMath.smoothClosed(square, 0)
        assertEquals(square, untouched)
        assertTrue(untouched !== square || untouched == square)
    }

    @Test
    fun orderContoursStartsLargestAndRotatesNearestEvenEndpoint() {
        val largest = listOf(p(0.0, 0.0), p(10.0, 0.0), p(10.0, 1.0), p(0.0, 1.0), p(0.0, 0.0))
        val smaller = listOf(p(5.0, 5.0), p(2.0, 2.0), p(0.5, 0.5), p(4.0, 4.0), p(5.0, 5.0))
        val ordered = FourierMath.orderContours(listOf(smaller, largest))
        assertEquals(2, ordered.size)
        assertEquals(largest, ordered[0])
        val expectedRotated = smaller.drop(2) + smaller.take(3)
        assertEquals(expectedRotated, ordered[1])
        assertEquals("input contour not mutated", p(5.0, 5.0), smaller[0])

        val single = listOf(smaller)
        val copied = FourierMath.orderContours(single)
        assertEquals(single, copied)
        assertTrue(FourierMath.orderContours(emptyList()).isEmpty())
    }

    @Test
    fun samplePolylineInterpolatesAndClamps() {
        val points = listOf(p(0.0, 0.0), p(2.0, 0.0), p(2.0, 4.0))
        val info = FourierMath.preparePolyline(points)
        assertNotNull(info)
        assertEquals(6.0, info!!.length, 1e-15)
        assertArrayEquals(doubleArrayOf(0.0, 2.0, 6.0), info.cumulative, 1e-15)

        fun sampled(distance: Double) = FourierMath.samplePolyline(info, distance)
        assertEquals(0.0, sampled(0.0).x, 1e-15)
        assertEquals(0.0, sampled(0.0).y, 1e-15)
        assertEquals(1.0, sampled(1.0).x, 1e-15)
        assertEquals(0.0, sampled(1.0).y, 1e-15)
        assertEquals(2.0, sampled(2.0).x, 1e-15)
        assertEquals(0.0, sampled(2.0).y, 1e-15)
        assertEquals(2.0, sampled(4.0).x, 1e-15)
        assertEquals(2.0, sampled(4.0).y, 1e-15)
        assertEquals(2.0, sampled(6.0).x, 1e-15)
        assertEquals(4.0, sampled(6.0).y, 1e-15)
        assertEquals(0.0, sampled(-3.0).x, 1e-15)
        assertEquals(0.0, sampled(-3.0).y, 1e-15)
        assertEquals(2.0, sampled(100.0).x, 1e-15)
        assertEquals(4.0, sampled(100.0).y, 1e-15)
        assertFalse(sampled(1.0).jump)

        assertNull(FourierMath.preparePolyline(listOf(p(0.0, 0.0))))
        assertNull(FourierMath.preparePolyline(listOf(p(0.0, 0.0), p(0.0, 0.0))))
    }

    @Test
    fun traceMaskContoursFindsClosedLoopForSyntheticSquareMask() {
        val width = 16
        val height = 16
        val mask = BooleanArray(width * height)
        for (y in 4..11) {
            for (x in 4..11) {
                mask[y * width + x] = true
            }
        }
        val loops = FourierMath.traceMaskContours(mask, width, height)
        assertTrue("expected at least one loop", loops.isNotEmpty())
        for (loop in loops) {
            assertTrue("loop should have >= 8 points, got ${loop.size}", loop.size >= 8)
            val first = loop.first()
            val last = loop.last()
            assertTrue(
                "loop should close within 1e-9",
                Math.hypot(first.x - last.x, first.y - last.y) < 1e-9,
            )
            for (point in loop) {
                assertTrue("x in bounds", point.x >= 0.0 && point.x <= width.toDouble())
                assertTrue("y in bounds", point.y >= 0.0 && point.y <= height.toDouble())
                assertFalse(point.jump)
            }
        }

        val empty = FourierMath.traceMaskContours(BooleanArray(width * height), width, height)
        assertTrue(empty.isEmpty())

        val single = BooleanArray(width * height)
        single[4 * width + 4] = true
        assertTrue(FourierMath.traceMaskContours(single, width, height).isEmpty())

        assertNull(FourierMath.buildMaskPath(BooleanArray(width * height), width, height))
        assertNull(FourierMath.buildMaskPath(single, width, height))
        val built = FourierMath.buildMaskPath(mask, width, height)
        assertNotNull("non-empty mask should build a path", built)
        assertEquals(1024, built!!.size)
        assertFinite(built)
        val b = bounds(built)
        assertEquals(0.0, (b[0] + b[1]) / 2.0, 1e-12)
        assertEquals(0.0, (b[2] + b[3]) / 2.0, 1e-12)
        assertEquals(2.0, maxOf(b[1] - b[0], b[3] - b[2]), 1e-12)
    }

    @Test
    fun computeCoefficientsMatchesSignedDftFormula() {
        val path = FourierMath.resampleStrokes(listOf(squareStroke()), 1024)
        val coefficients = FourierMath.computeCoefficients(path)
        val n = path.size
        for (targetK in listOf(0, 17, -23)) {
            val coefficient = coefficients.first { it.k == targetK }
            var real = 0.0
            var imaginary = 0.0
            for (i in 0 until n) {
                val angle = FourierMath.TAU * targetK * i / n
                val cosine = Math.cos(angle)
                val sine = Math.sin(angle)
                val x = path[i].x
                val y = path[i].y
                real += x * cosine + y * sine
                imaginary += y * cosine - x * sine
            }
            real /= n
            imaginary /= n
            assertEquals("real for k=$targetK", real, coefficient.real, 1e-12)
            assertEquals("imag for k=$targetK", imaginary, coefficient.imaginary, 1e-12)
        }
    }
}
