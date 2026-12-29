package io.github.yukonga.kanvassvg.graphics

import android.graphics.Path
import android.graphics.RectF
import androidx.compose.ui.graphics.PathIterator
import androidx.compose.ui.graphics.PathSegment.Type
import androidx.compose.ui.graphics.asComposePath
import kotlin.math.sqrt

// Android's Path.computeBounds returns the control-point box even with exact=true.
// SVG 2 §8.10 requires extrema on the curve itself, in the requested coordinate space.
internal fun Path.tightBounds(result: RectF) {
    if (isRect(result)) return
    val path = asComposePath().iterator(PathIterator.ConicEvaluation.AsConic)
    val points = FloatArray(8)
    val x = Extent()
    val y = Extent()
    while (true) {
        val type = path.next(points)
        when (type) {
            Type.Done -> break
            Type.Move, Type.Close -> continue
            Type.Line, Type.Quadratic, Type.Conic, Type.Cubic -> {
                x.segment(type, points, 0)
                y.segment(type, points, 1)
            }
        }
    }
    if (x.min > x.max) result.setEmpty() else result.set(x.min, y.min, x.max, y.max)
}

private class Extent {
    var min = Float.POSITIVE_INFINITY
        private set
    var max = Float.NEGATIVE_INFINITY
        private set

    fun segment(type: Type, points: FloatArray, axis: Int) {
        val start = points[axis]
        val end = points[axis + when (type) {
            Type.Line -> 2
            Type.Cubic -> 6
            else -> 4
        }]
        val lo = minOf(start, end)
        val hi = maxOf(start, end)
        min = minOf(min, lo)
        max = maxOf(max, hi)
        if (type == Type.Line) return
        val first = points[axis + 2]
        if (first in lo..hi && (type != Type.Cubic || points[axis + 4] in lo..hi)) return
        val p0 = start.toDouble()
        val p1 = first.toDouble()
        if (type == Type.Cubic) {
            val p2 = points[axis + 4].toDouble()
            val a = p1 - p0
            val b = p2 - p1
            val c = end - p2
            roots(a - 2 * b + c, 2 * (b - a), a) { t ->
                val u = 1.0 - t
                u * u * (u * p0 + 3 * t * p1) + t * t * (3 * u * p2 + t * end)
            }
        } else {
            // Keep rational quadratics exact (ovals and roundrects), not flattened at a device tolerance.
            val w = if (type == Type.Conic) points[6].toDouble() else 1.0
            val d = end - p0
            val a = w * (p1 - p0)
            roots((w - 1) * d, d - 2 * a, a) { t ->
                val u = 1.0 - t
                (u * u * p0 + 2 * w * t * u * p1 + t * t * end) / (u * u + 2 * w * t * u + t * t)
            }
        }
    }

    private inline fun roots(a: Double, b: Double, c: Double, evaluate: (Double) -> Double) {
        if (a == 0.0) {
            if (b != 0.0) include(-c / b, evaluate)
            return
        }
        val discriminant = b * b - 4 * a * c
        if (discriminant < 0.0) return
        val s = sqrt(discriminant)
        val q = -.5 * (if (b < 0.0) b - s else b + s)
        include(q / a, evaluate)
        if (q != 0.0) include(c / q, evaluate)
    }

    private inline fun include(t: Double, evaluate: (Double) -> Double) {
        if (t <= 0 || t >= 1) return
        val point = evaluate(t).toFloat()
        min = minOf(min, point)
        max = maxOf(max, point)
    }
}
