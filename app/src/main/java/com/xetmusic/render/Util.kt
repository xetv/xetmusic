package com.xetmusic.render

import kotlin.math.pow

const val INF = Double.POSITIVE_INFINITY

fun clamp01(x: Double): Double = if (x < 0.0) 0.0 else if (x > 1.0) 1.0 else x
fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
fun sm(x: Double): Double {
    val t = clamp01(x)
    return t * t * (3.0 - 2.0 * t)
}

fun eio(x: Double): Double {
    val t = clamp01(x)
    return if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).pow(3) / 2.0
}

class CancelledException : RuntimeException("Dibatalkan")
