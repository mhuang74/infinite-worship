package org.infiniteworship.android.visual

import java.util.Locale

/**
 * OpenDesign's pointed-pen calligraphy alphabet (index.html ~1620–2343).
 * Coordinates are upright and baseline-relative: x grows right, y grows up,
 * cap height is 1. [buildPath] applies the italic slant, resamples with
 * pen-lift bridges, and normalises while keeping authored stroke directions.
 */
object LatinGlyphs {

    const val SLANT = 0.22
    const val GLYPH_GAP = 0.24

    private const val SPACE_ADVANCE = 0.34
    private const val DEG = Math.PI / 180.0
    private const val TAU = Math.PI * 2.0

    val CHAR_ALIASES: Map<Char, Char> = mapOf(
        '\n' to ' ',
        '\t' to ' ',
        '’' to '\'',
        '‘' to '\'',
        '“' to '"',
        '”' to '"',
        '–' to '-',
        '—' to '-',
    )

    data class Glyph(val width: Double, val strokes: List<List<DoublePoint>>)

    data class CubicSegment(
        val c1: DoublePoint,
        val c2: DoublePoint,
        val end: DoublePoint,
        val steps: Int = 12,
    )

    private data class GlyphGroup(
        val char: Char,
        val center: Double,
        val strokes: List<List<DoublePoint>>,
    )

    private fun p(x: Double, y: Double): DoublePoint = DoublePoint(x, y)

    private fun seg(
        c1x: Double,
        c1y: Double,
        c2x: Double,
        c2y: Double,
        ex: Double,
        ey: Double,
        steps: Int = 12,
    ): CubicSegment = CubicSegment(p(c1x, c1y), p(c2x, c2y), p(ex, ey), steps)

    fun arcPoints(
        cx: Double,
        cy: Double,
        rx: Double,
        ry: Double,
        start: Double,
        end: Double,
        steps: Int = 24,
    ): List<DoublePoint> {
        val points = ArrayList<DoublePoint>(steps + 1)
        for (i in 0..steps) {
            val angle = start + (end - start) * (i.toDouble() / steps)
            points.add(p(cx + Math.cos(angle) * rx, cy + Math.sin(angle) * ry))
        }
        return points
    }

    fun bezierPoints(
        p0: DoublePoint,
        p1: DoublePoint,
        p2: DoublePoint,
        p3: DoublePoint,
        steps: Int = 16,
    ): List<DoublePoint> {
        val points = ArrayList<DoublePoint>(steps + 1)
        for (i in 0..steps) {
            val t = i.toDouble() / steps
            val mt = 1.0 - t
            val x = mt * mt * mt * p0.x + 3.0 * mt * mt * t * p1.x +
                3.0 * mt * t * t * p2.x + t * t * t * p3.x
            val y = mt * mt * mt * p0.y + 3.0 * mt * mt * t * p1.y +
                3.0 * mt * t * t * p2.y + t * t * t * p3.y
            points.add(p(x, y))
        }
        return points
    }

    fun joinPoints(vararg parts: List<DoublePoint>): List<DoublePoint> {
        val out = ArrayList<DoublePoint>()
        for (part in parts) {
            for (point in part) {
                val last = out.lastOrNull()
                if (last != null &&
                    Math.abs(last.x - point.x) < 1e-7 &&
                    Math.abs(last.y - point.y) < 1e-7
                ) {
                    continue
                }
                out.add(p(point.x, point.y))
            }
        }
        return out
    }

    /** A cubic chain: chain([x, y], CubicSegment(...), ...). */
    fun chain(start: DoublePoint, vararg segments: CubicSegment): List<DoublePoint> {
        val out = ArrayList<DoublePoint>()
        out.add(p(start.x, start.y))
        var from = start
        for (segment in segments) {
            val part = bezierPoints(from, segment.c1, segment.c2, segment.end, segment.steps)
            for (i in 1 until part.size) {
                out.add(part[i])
            }
            from = segment.end
        }
        return out
    }

    private val FONT: Map<Char, Glyph> = buildMap {
        defineGlyph(this, 'A', 0.60, listOf(
            chain(
                p(0.06, 0.0),
                seg(0.14, 0.42, 0.26, 0.78, 0.38, 1.0, 16),
                seg(0.40, 1.0, 0.42, 0.98, 0.43, 0.94, 6),
            ),
            chain(
                p(0.38, 0.98),
                seg(0.42, 0.66, 0.48, 0.32, 0.54, 0.0, 16),
                seg(0.58, 0.01, 0.62, 0.05, 0.66, 0.10, 8),
            ),
            chain(p(0.20, 0.38), seg(0.30, 0.41, 0.40, 0.41, 0.50, 0.38, 10)),
        ))
        defineGlyph(this, 'B', 0.56, listOf(
            chain(
                p(0.04, 0.88),
                seg(0.04, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.68, 0.11, 0.34, 0.08, 0.0, 16),
            ),
            chain(
                p(0.14, 1.0),
                seg(0.28, 1.02, 0.40, 0.99, 0.43, 0.86, 10),
                seg(0.45, 0.72, 0.33, 0.60, 0.20, 0.56, 10),
                seg(0.36, 0.54, 0.50, 0.44, 0.47, 0.26, 10),
                seg(0.44, 0.08, 0.28, 0.01, 0.10, 0.0, 12),
            ),
        ))
        defineGlyph(this, 'C', 0.60, listOf(
            chain(
                p(0.54, 0.84),
                seg(0.54, 0.94, 0.44, 1.0, 0.32, 1.0, 10),
                seg(0.14, 1.0, 0.04, 0.80, 0.04, 0.58, 14),
                seg(0.04, 0.28, 0.20, 0.01, 0.40, 0.0, 14),
                seg(0.48, 0.0, 0.54, 0.04, 0.58, 0.10, 8),
            ),
        ))
        defineGlyph(this, 'D', 0.64, listOf(
            chain(
                p(0.04, 0.88),
                seg(0.04, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.30, 0.08, 0.0, 14),
            ),
            chain(
                p(0.14, 1.0),
                seg(0.30, 1.02, 0.46, 0.94, 0.53, 0.76, 12),
                seg(0.60, 0.54, 0.46, 0.14, 0.24, 0.03, 14),
                seg(0.16, 0.0, 0.12, 0.0, 0.08, 0.0, 8),
            ),
        ))
        defineGlyph(this, 'E', 0.64, listOf(
            chain(
                p(0.05, 0.80),
                seg(0.10, 0.94, 0.24, 1.0, 0.38, 0.98, 12),
                seg(0.54, 0.96, 0.59, 0.82, 0.48, 0.71, 10),
                seg(0.39, 0.63, 0.24, 0.61, 0.14, 0.54, 10),
                seg(0.08, 0.46, 0.10, 0.30, 0.16, 0.20, 10),
                seg(0.22, 0.06, 0.36, 0.0, 0.47, 0.0, 10),
                seg(0.56, 0.0, 0.61, 0.05, 0.65, 0.13, 8),
            ),
            chain(
                p(0.14, 0.56),
                seg(0.25, 0.63, 0.40, 0.66, 0.48, 0.59, 8),
                seg(0.53, 0.50, 0.44, 0.43, 0.32, 0.42, 8),
                seg(0.22, 0.42, 0.15, 0.46, 0.12, 0.51, 6),
            ),
        ))
        defineGlyph(this, 'F', 0.54, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.30, 0.08, 0.0, 14),
            ),
            chain(p(0.14, 1.0), seg(0.26, 1.02, 0.40, 0.99, 0.54, 0.93, 12)),
            chain(p(0.12, 0.52), seg(0.24, 0.56, 0.36, 0.56, 0.46, 0.52, 10)),
        ))
        defineGlyph(this, 'G', 0.62, listOf(
            chain(
                p(0.54, 0.84),
                seg(0.54, 0.94, 0.44, 1.0, 0.32, 1.0, 10),
                seg(0.14, 1.0, 0.04, 0.80, 0.04, 0.58, 14),
                seg(0.04, 0.28, 0.20, 0.01, 0.40, 0.0, 14),
                seg(0.50, 0.0, 0.58, 0.10, 0.58, 0.24, 10),
                seg(0.58, 0.36, 0.58, 0.46, 0.56, 0.52, 10),
                seg(0.48, 0.54, 0.40, 0.54, 0.34, 0.50, 8),
            ),
        ))
        defineGlyph(this, 'H', 0.66, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.30, 0.08, 0.0, 14),
            ),
            chain(
                p(0.44, 0.88),
                seg(0.45, 0.95, 0.52, 1.0, 0.58, 1.0, 8),
                seg(0.56, 0.64, 0.52, 0.30, 0.48, 0.0, 14),
                seg(0.52, 0.01, 0.58, 0.05, 0.62, 0.10, 6),
            ),
            chain(p(0.11, 0.52), seg(0.25, 0.555, 0.40, 0.555, 0.52, 0.52, 12)),
        ))
        defineGlyph(this, 'I', 0.44, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.66, 0.12, 0.30, 0.10, 0.02, 14),
                seg(0.16, 0.0, 0.24, 0.02, 0.30, 0.08, 6),
            ),
        ))
        defineGlyph(this, 'J', 0.64, listOf(
            chain(
                p(0.04, 0.84),
                seg(0.08, 0.95, 0.22, 1.0, 0.38, 1.0, 12),
                seg(0.52, 1.0, 0.58, 0.90, 0.52, 0.80, 10),
                seg(0.46, 0.62, 0.42, 0.36, 0.40, 0.12, 14),
                seg(0.38, -0.08, 0.30, -0.24, 0.18, -0.28, 12),
                seg(0.06, -0.31, -0.02, -0.22, 0.0, -0.12, 10),
                seg(0.02, -0.02, 0.12, 0.03, 0.22, 0.02, 10),
                seg(0.32, 0.0, 0.40, 0.04, 0.46, 0.10, 10),
                seg(0.50, 0.14, 0.56, 0.16, 0.62, 0.14, 6),
            ),
        ))
        defineGlyph(this, 'K', 0.64, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.30, 0.08, 0.0, 14),
            ),
            chain(
                p(0.52, 1.0),
                seg(0.44, 0.88, 0.32, 0.68, 0.22, 0.56, 10),
                seg(0.16, 0.50, 0.12, 0.48, 0.10, 0.48, 6),
            ),
            chain(
                p(0.18, 0.56),
                seg(0.28, 0.44, 0.40, 0.28, 0.46, 0.10, 12),
                seg(0.48, 0.04, 0.50, 0.01, 0.52, 0.0, 6),
                seg(0.56, 0.0, 0.60, 0.04, 0.64, 0.10, 6),
            ),
        ))
        defineGlyph(this, 'L', 0.64, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.10, 0.28, 0.08, 0.04, 14),
                seg(0.08, 0.0, 0.14, 0.0, 0.22, 0.0, 8),
                seg(0.34, 0.0, 0.46, 0.02, 0.56, 0.08, 10),
                seg(0.60, 0.11, 0.64, 0.15, 0.64, 0.20, 6),
            ),
        ))
        defineGlyph(this, 'M', 0.76, listOf(
            chain(
                p(0.02, 0.06),
                seg(0.06, 0.40, 0.12, 0.80, 0.18, 1.0, 12),
                seg(0.22, 0.66, 0.26, 0.30, 0.30, 0.14, 12),
                seg(0.34, 0.42, 0.38, 0.72, 0.42, 0.96, 12),
                seg(0.46, 0.66, 0.52, 0.30, 0.58, 0.0, 14),
                seg(0.62, 0.0, 0.68, 0.04, 0.74, 0.10, 8),
            ),
        ))
        defineGlyph(this, 'N', 0.66, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.28, 0.08, 0.0, 14),
            ),
            chain(
                p(0.10, 0.02),
                seg(0.20, 0.30, 0.34, 0.68, 0.48, 0.96, 12),
                seg(0.50, 1.0, 0.52, 1.0, 0.54, 1.0, 6),
                seg(0.56, 0.64, 0.52, 0.28, 0.48, 0.0, 14),
                seg(0.52, 0.0, 0.58, 0.04, 0.64, 0.10, 6),
            ),
        ))
        defineGlyph(this, 'O', 0.64, listOf(
            chain(
                p(0.52, 0.82),
                seg(0.52, 0.92, 0.44, 1.0, 0.32, 1.0, 10),
                seg(0.14, 1.0, 0.04, 0.78, 0.04, 0.52, 14),
                seg(0.04, 0.24, 0.18, 0.0, 0.34, 0.0, 14),
                seg(0.50, 0.0, 0.60, 0.22, 0.60, 0.48, 14),
                seg(0.60, 0.72, 0.52, 0.92, 0.44, 0.98, 10),
            ),
        ))
        defineGlyph(this, 'P', 0.56, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.28, 0.08, 0.0, 14),
            ),
            chain(
                p(0.14, 1.0),
                seg(0.28, 1.02, 0.42, 0.98, 0.47, 0.84, 10),
                seg(0.52, 0.68, 0.38, 0.54, 0.24, 0.52, 10),
                seg(0.18, 0.51, 0.12, 0.50, 0.08, 0.50, 6),
            ),
        ))
        defineGlyph(this, 'Q', 0.72, listOf(
            chain(
                p(0.52, 0.82),
                seg(0.52, 0.92, 0.44, 1.0, 0.32, 1.0, 10),
                seg(0.14, 1.0, 0.04, 0.78, 0.04, 0.52, 14),
                seg(0.04, 0.24, 0.18, 0.0, 0.34, 0.0, 14),
                seg(0.50, 0.0, 0.60, 0.22, 0.60, 0.48, 14),
                seg(0.60, 0.72, 0.52, 0.92, 0.44, 0.98, 10),
            ),
            chain(
                p(0.30, 0.20),
                seg(0.38, 0.08, 0.48, -0.02, 0.58, -0.06, 12),
                seg(0.62, -0.07, 0.66, -0.02, 0.70, 0.04, 6),
            ),
        ))
        defineGlyph(this, 'R', 0.64, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.03, 0.95, 0.10, 1.0, 0.16, 1.0, 8),
                seg(0.14, 0.64, 0.11, 0.28, 0.08, 0.0, 14),
            ),
            chain(
                p(0.14, 1.0),
                seg(0.28, 1.02, 0.42, 0.98, 0.47, 0.84, 10),
                seg(0.52, 0.68, 0.38, 0.54, 0.24, 0.52, 10),
                seg(0.18, 0.51, 0.12, 0.50, 0.08, 0.50, 6),
            ),
            chain(
                p(0.24, 0.52),
                seg(0.32, 0.40, 0.42, 0.22, 0.48, 0.06, 10),
                seg(0.50, 0.02, 0.54, 0.0, 0.58, 0.0, 6),
                seg(0.62, 0.01, 0.64, 0.05, 0.66, 0.10, 6),
            ),
        ))
        defineGlyph(this, 'S', 0.60, listOf(
            chain(
                p(0.52, 0.86),
                seg(0.48, 0.96, 0.38, 1.0, 0.28, 1.0, 10),
                seg(0.12, 1.0, 0.05, 0.86, 0.07, 0.74, 10),
                seg(0.09, 0.62, 0.20, 0.56, 0.30, 0.50, 10),
                seg(0.42, 0.44, 0.52, 0.34, 0.50, 0.20, 12),
                seg(0.46, 0.04, 0.28, 0.0, 0.14, 0.02, 12),
                seg(0.06, 0.03, 0.0, 0.10, 0.0, 0.20, 8),
                seg(0.0, 0.26, 0.04, 0.30, 0.08, 0.32, 6),
            ),
        ))
        defineGlyph(this, 'T', 0.60, listOf(
            chain(
                p(0.02, 0.90),
                seg(0.06, 0.97, 0.18, 1.0, 0.30, 1.0, 10),
                seg(0.42, 1.0, 0.52, 0.96, 0.58, 0.90, 10),
            ),
            chain(
                p(0.30, 0.98),
                seg(0.28, 0.66, 0.24, 0.30, 0.20, 0.02, 14),
                seg(0.24, 0.0, 0.30, 0.02, 0.36, 0.08, 6),
            ),
        ))
        defineGlyph(this, 'U', 0.72, listOf(
            chain(
                p(0.02, 0.86),
                seg(0.06, 0.95, 0.14, 1.0, 0.22, 0.98, 10),
                seg(0.26, 0.96, 0.24, 0.86, 0.22, 0.74, 8),
                seg(0.20, 0.56, 0.18, 0.36, 0.20, 0.20, 12),
                seg(0.22, 0.06, 0.32, 0.0, 0.42, 0.0, 10),
                seg(0.54, 0.0, 0.60, 0.12, 0.60, 0.30, 10),
                seg(0.60, 0.52, 0.58, 0.74, 0.58, 0.90, 12),
                seg(0.58, 0.96, 0.62, 1.0, 0.68, 0.99, 8),
                seg(0.73, 0.98, 0.76, 0.94, 0.76, 0.88, 8),
            ),
        ))
        defineGlyph(this, 'V', 0.68, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.05, 0.96, 0.12, 1.0, 0.20, 1.0, 10),
                seg(0.26, 0.66, 0.32, 0.30, 0.38, 0.04, 14),
                seg(0.44, 0.36, 0.50, 0.72, 0.54, 1.0, 14),
                seg(0.58, 0.98, 0.62, 0.94, 0.66, 0.88, 8),
            ),
        ))
        defineGlyph(this, 'W', 0.90, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.05, 0.96, 0.12, 1.0, 0.20, 1.0, 10),
                seg(0.24, 0.64, 0.28, 0.28, 0.32, 0.04, 12),
                seg(0.38, 0.36, 0.42, 0.70, 0.46, 0.92, 12),
                seg(0.50, 0.64, 0.54, 0.28, 0.58, 0.04, 12),
                seg(0.64, 0.36, 0.70, 0.72, 0.74, 1.0, 12),
                seg(0.78, 0.98, 0.84, 0.94, 0.88, 0.88, 8),
            ),
        ))
        defineGlyph(this, 'X', 0.68, listOf(
            chain(
                p(0.02, 0.92),
                seg(0.06, 0.98, 0.14, 1.0, 0.22, 1.0, 10),
                seg(0.32, 0.70, 0.44, 0.34, 0.54, 0.06, 14),
                seg(0.58, 0.0, 0.62, 0.0, 0.66, 0.04, 6),
            ),
            chain(
                p(0.06, 0.02),
                seg(0.16, 0.30, 0.30, 0.64, 0.46, 0.94, 12),
                seg(0.50, 1.0, 0.56, 1.0, 0.62, 0.96, 8),
            ),
        ))
        defineGlyph(this, 'Y', 0.74, listOf(
            chain(
                p(0.02, 0.88),
                seg(0.05, 0.96, 0.12, 1.0, 0.20, 1.0, 10),
                seg(0.26, 0.72, 0.32, 0.48, 0.38, 0.34, 12),
                seg(0.38, 0.22, 0.34, 0.10, 0.30, 0.02, 10),
                seg(0.34, 0.0, 0.40, 0.02, 0.46, 0.08, 6),
            ),
            chain(
                p(0.38, 0.36),
                seg(0.46, 0.56, 0.54, 0.80, 0.58, 1.0, 12),
                seg(0.62, 0.98, 0.66, 0.94, 0.70, 0.88, 8),
            ),
        ))
        defineGlyph(this, 'Z', 0.72, listOf(
            chain(
                p(0.02, 0.90),
                seg(0.06, 0.97, 0.18, 1.0, 0.30, 1.0, 10),
                seg(0.42, 1.0, 0.52, 0.98, 0.58, 0.92, 10),
            ),
            chain(
                p(0.56, 0.96),
                seg(0.42, 0.68, 0.26, 0.34, 0.12, 0.06, 12),
                seg(0.14, 0.0, 0.22, 0.0, 0.32, 0.0, 8),
                seg(0.44, 0.0, 0.54, 0.02, 0.62, 0.08, 10),
                seg(0.66, 0.11, 0.70, 0.15, 0.70, 0.20, 6),
            ),
        ))

        /* Digits and punctuation keep the same single-stroke skeletons. */
        defineGlyph(this, '0', 0.58, listOf(
            arcPoints(0.29, 0.5, 0.27, 0.5, Math.PI / 2, TAU + Math.PI / 2, 36),
        ))
        defineGlyph(this, '1', 0.56, listOf(
            listOf(p(0.10, 0.78), p(0.31, 1.0), p(0.31, 0.0)),
            listOf(p(0.12, 0.0), p(0.50, 0.0)),
        ))
        defineGlyph(this, '2', 0.60, listOf(
            joinPoints(
                bezierPoints(p(0.08, 0.82), p(0.18, 0.98), p(0.50, 0.98), p(0.54, 0.80), 14),
                bezierPoints(p(0.54, 0.80), p(0.56, 0.62), p(0.18, 0.20), p(0.08, 0.0), 14),
                listOf(p(0.60, 0.0)),
            ),
        ))
        defineGlyph(this, '3', 0.60, listOf(
            joinPoints(
                bezierPoints(p(0.08, 0.86), p(0.12, 1.0), p(0.54, 1.0), p(0.54, 0.80), 12),
                bezierPoints(p(0.54, 0.80), p(0.54, 0.62), p(0.32, 0.55), p(0.30, 0.55), 12),
                bezierPoints(p(0.30, 0.55), p(0.54, 0.52), p(0.56, 0.04), p(0.28, 0.02), 14),
                bezierPoints(p(0.28, 0.02), p(0.12, 0.0), p(0.06, 0.06), p(0.06, 0.14), 10),
            ),
        ))
        defineGlyph(this, '4', 0.62, listOf(
            listOf(p(0.0, 0.34), p(0.44, 1.0), p(0.44, 0.0)),
            listOf(p(0.04, 0.34), p(0.62, 0.34)),
        ))
        defineGlyph(this, '5', 0.60, listOf(
            listOf(
                p(0.54, 1.0), p(0.10, 1.0), p(0.08, 0.55), p(0.30, 0.61), p(0.52, 0.48),
                p(0.54, 0.28), p(0.44, 0.06), p(0.18, 0.02), p(0.06, 0.14),
            ),
        ))
        defineGlyph(this, '6', 0.60, listOf(
            joinPoints(
                bezierPoints(p(0.50, 0.90), p(0.30, 0.98), p(0.08, 0.80), p(0.06, 0.50), 12),
                bezierPoints(p(0.06, 0.50), p(0.04, 0.20), p(0.22, 0.02), p(0.36, 0.02), 12),
                bezierPoints(p(0.36, 0.02), p(0.56, 0.02), p(0.60, 0.24), p(0.56, 0.38), 12),
                bezierPoints(p(0.56, 0.38), p(0.50, 0.52), p(0.26, 0.54), p(0.06, 0.40), 12),
            ),
        ))
        defineGlyph(this, '7', 0.60, listOf(
            listOf(p(0.05, 1.0), p(0.60, 1.0), p(0.20, 0.0)),
        ))
        defineGlyph(this, '8', 0.60, listOf(
            arcPoints(0.30, 0.76, 0.24, 0.24, Math.PI / 2, TAU + Math.PI / 2, 28),
            arcPoints(0.30, 0.25, 0.27, 0.25, Math.PI / 2, TAU + Math.PI / 2, 30),
        ))
        defineGlyph(this, '9', 0.60, listOf(
            joinPoints(
                bezierPoints(p(0.12, 0.10), p(0.30, 0.02), p(0.54, 0.20), p(0.54, 0.50), 12),
                bezierPoints(p(0.54, 0.50), p(0.54, 0.80), p(0.38, 0.98), p(0.26, 0.98), 12),
                bezierPoints(p(0.26, 0.98), p(0.06, 0.98), p(0.02, 0.76), p(0.06, 0.62), 12),
                bezierPoints(p(0.06, 0.62), p(0.12, 0.48), p(0.36, 0.46), p(0.54, 0.60), 12),
            ),
        ))

        defineGlyph(this, ' ', 0.34, emptyList())
        defineGlyph(this, '.', 0.20, listOf(
            arcPoints(0.10, 0.045, 0.035, 0.035, 0.0, TAU, 10),
        ))
        defineGlyph(this, ',', 0.20, listOf(
            listOf(p(0.12, 0.10), p(0.12, 0.02), p(0.04, -0.11)),
        ))
        defineGlyph(this, '!', 0.20, listOf(
            listOf(p(0.10, 0.28), p(0.10, 1.0)),
            arcPoints(0.10, 0.06, 0.035, 0.035, 0.0, TAU, 10),
        ))
        defineGlyph(this, '?', 0.52, listOf(
            joinPoints(
                bezierPoints(p(0.08, 0.82), p(0.08, 0.98), p(0.52, 0.98), p(0.54, 0.80), 12),
                bezierPoints(p(0.54, 0.80), p(0.56, 0.64), p(0.30, 0.58), p(0.30, 0.40), 12),
            ),
            arcPoints(0.30, 0.06, 0.035, 0.035, 0.0, TAU, 10),
        ))
        defineGlyph(this, '\'', 0.16, listOf(
            listOf(p(0.08, 0.82), p(0.08, 1.0)),
        ))
        defineGlyph(this, '"', 0.26, listOf(
            listOf(p(0.06, 0.82), p(0.06, 1.0)),
            listOf(p(0.18, 0.82), p(0.18, 1.0)),
        ))
        defineGlyph(this, '-', 0.50, listOf(
            listOf(p(0.02, 0.45), p(0.50, 0.45)),
        ))
        defineGlyph(this, '_', 0.58, listOf(
            listOf(p(0.0, -0.10), p(0.56, -0.10)),
        ))
        defineGlyph(this, ':', 0.20, listOf(
            arcPoints(0.10, 0.10, 0.035, 0.035, 0.0, TAU, 10),
            arcPoints(0.10, 0.46, 0.035, 0.035, 0.0, TAU, 10),
        ))
        defineGlyph(this, ';', 0.20, listOf(
            arcPoints(0.10, 0.46, 0.035, 0.035, 0.0, TAU, 10),
            listOf(p(0.12, 0.10), p(0.12, 0.02), p(0.04, -0.11)),
        ))
        defineGlyph(this, '/', 0.60, listOf(
            listOf(p(0.0, -0.05), p(0.60, 1.05)),
        ))
        defineGlyph(this, '\\', 0.60, listOf(
            listOf(p(0.0, 1.0), p(0.60, -0.05)),
        ))
        defineGlyph(this, '(', 0.28, listOf(
            arcPoints(0.28, 0.5, 0.22, 0.56, 120 * DEG, 240 * DEG, 20),
        ))
        defineGlyph(this, ')', 0.28, listOf(
            arcPoints(0.02, 0.5, 0.22, 0.56, -60 * DEG, 60 * DEG, 20),
        ))
        defineGlyph(this, '[', 0.30, listOf(
            listOf(p(0.28, 1.0), p(0.08, 1.0), p(0.08, 0.0), p(0.28, 0.0)),
        ))
        defineGlyph(this, ']', 0.30, listOf(
            listOf(p(0.02, 1.0), p(0.22, 1.0), p(0.22, 0.0), p(0.02, 0.0)),
        ))
        defineGlyph(this, '+', 0.52, listOf(
            listOf(p(0.26, 0.18), p(0.26, 0.72)),
            listOf(p(0.05, 0.45), p(0.47, 0.45)),
        ))
        defineGlyph(this, '=', 0.52, listOf(
            listOf(p(0.05, 0.36), p(0.47, 0.36)),
            listOf(p(0.05, 0.56), p(0.47, 0.56)),
        ))
        defineGlyph(this, '*', 0.48, listOf(
            listOf(p(0.24, 0.30), p(0.24, 0.78)),
            listOf(p(0.06, 0.42), p(0.42, 0.66)),
            listOf(p(0.42, 0.42), p(0.06, 0.66)),
        ))
    }

    private fun defineGlyph(target: MutableMap<Char, Glyph>, char: Char, width: Double, strokes: List<List<DoublePoint>>) {
        target[char] = Glyph(width, strokes)
    }

    fun glyph(char: Char): Glyph? = FONT[char]

    private fun nearestGroups(groups: List<GlyphGroup>): List<GlyphGroup> {
        if (groups.size < 2) {
            return groups.map { GlyphGroup(it.char, it.center, it.strokes.map { stroke -> stroke.toList() }) }
        }
        val remaining = groups.drop(1).toMutableList()
        var current = groups[0]
        val ordered = ArrayList<GlyphGroup>()
        ordered.add(current)
        while (remaining.isNotEmpty()) {
            var bestIndex = 0
            var bestDistance = Double.POSITIVE_INFINITY
            for (i in remaining.indices) {
                val distance = Math.abs(remaining[i].center - current.center)
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestIndex = i
                }
            }
            current = remaining.removeAt(bestIndex)
            ordered.add(current)
        }
        return ordered.map { GlyphGroup(it.char, it.center, orderStrokes(it.strokes)) }
    }

    private fun orderStrokes(strokes: List<List<DoublePoint>>): List<List<DoublePoint>> {
        if (strokes.size < 2) return strokes.map { it.toList() }
        val remaining = strokes.map { it.toList() }.toMutableList()
        val first = remaining.removeAt(0)
        val ordered = ArrayList<List<DoublePoint>>()
        ordered.add(first)
        var end = first.last()
        while (remaining.isNotEmpty()) {
            var bestIndex = 0
            var bestDistance = Double.POSITIVE_INFINITY
            for (i in remaining.indices) {
                val stroke = remaining[i]
                val start = stroke.first()
                val finish = stroke.last()
                val dStart = Math.hypot(end.x - start.x, end.y - start.y)
                val dFinish = Math.hypot(end.x - finish.x, end.y - finish.y)
                if (dStart < bestDistance) {
                    bestDistance = dStart
                    bestIndex = i
                }
                if (dFinish < bestDistance) {
                    bestDistance = dFinish
                    bestIndex = i
                }
            }
            /* Keep each stroke's authored direction so thick downstrokes and
               hairline upstrokes stay faithful to the design. */
            val next = remaining.removeAt(bestIndex)
            ordered.add(next)
            end = next.last()
        }
        return ordered
    }

    fun buildPath(char: Char): List<DoublePoint>? = buildPath(char.toString())

    fun buildPath(text: String): List<DoublePoint>? {
        val upper = text.uppercase(Locale.ROOT)
        val groups = ArrayList<GlyphGroup>()
        var cursorX = 0.0
        var offset = 0
        while (offset < upper.length) {
            val codePoint = upper.codePointAt(offset)
            offset += Character.charCount(codePoint)
            val rawChar = String(Character.toChars(codePoint))
            val aliased = if (rawChar.length == 1) CHAR_ALIASES[rawChar[0]] ?: rawChar[0] else null
            if (aliased == ' ') {
                cursorX += SPACE_ADVANCE
                continue
            }
            val char = aliased ?: rawChar[0]
            val glyph = if (rawChar.length == 1) FONT[char] else null
            if (glyph == null) {
                continue
            }
            if (glyph.strokes.isNotEmpty()) {
                val strokes = glyph.strokes.map { stroke ->
                    stroke.map { point ->
                        p(point.x + cursorX + SLANT * point.y, point.y)
                    }
                }
                groups.add(GlyphGroup(char, cursorX + glyph.width / 2.0, strokes))
            }
            cursorX += glyph.width + GLYPH_GAP
        }

        if (groups.isEmpty()) return null
        val orderedGroups = nearestGroups(groups)
        val strokes = ArrayList<List<DoublePoint>>()
        for (group in orderedGroups) {
            for (stroke in group.strokes) {
                if (stroke.size >= 2) strokes.add(stroke)
            }
        }
        if (strokes.isEmpty()) return null
        val points = FourierMath.resampleStrokes(strokes, FourierCharacter.N)
        if (points.isEmpty()) return null
        return FourierMath.normalisePoints(points)
    }
}
