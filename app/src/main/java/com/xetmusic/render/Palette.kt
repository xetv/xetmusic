package com.xetmusic.render

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Port pickColors/extractColors: k-means berbobot luas area, hasil 5 warna. */
object Palette {
    fun extract(src: Bitmap): Array<FloatArray> {
        val b = Bitmap.createScaledBitmap(src, 56, 56, true)
        val px = IntArray(56 * 56)
        b.getPixels(px, 0, 56, 0, 0, 56, 56)
        val pts = Array(px.size) { i ->
            floatArrayOf(Color.red(px[i]) / 255f, Color.green(px[i]) / 255f, Color.blue(px[i]) / 255f)
        }
        return pick(pts)
    }

    private fun d(a: FloatArray, b: FloatArray): Float {
        val x = a[0] - b[0]; val y = a[1] - b[1]; val z = a[2] - b[2]
        return x * x + y * y + z * z
    }

    private class Sc(val c: FloatArray, val s: Float)

    fun pick(P: Array<FloatArray>): Array<FloatArray> {
        val N = P.size
        val K = 6
        val mean = FloatArray(3)
        for (p in P) {
            mean[0] = mean[0] + p[0]
            mean[1] = mean[1] + p[1]
            mean[2] = mean[2] + p[2]
        }
        val nf = N.toFloat()
        mean[0] = mean[0] / nf
        mean[1] = mean[1] / nf
        mean[2] = mean[2] / nf
        var c0 = P[0]
        for (p in P) if (d(p, mean) < d(c0, mean)) c0 = p
        val C = ArrayList<FloatArray>()
        C.add(c0)
        while (C.size < K) {
            var bd = -1f
            var best = P[0]
            for (p in P) {
                var m = 9f
                for (c in C) m = min(m, d(p, c))
                if (m > bd) { bd = m; best = p }
            }
            C.add(best)
        }
        var cnt = IntArray(K)
        for (it in 0 until 10) {
            val sum = Array(K) { FloatArray(3) }
            cnt = IntArray(K)
            for (p in P) {
                var bi = 0
                var bd = 9f
                for (i in 0 until K) {
                    val x = d(p, C[i])
                    if (x < bd) { bd = x; bi = i }
                }
                cnt[bi]++
                val acc = sum[bi]
                acc[0] = acc[0] + p[0]
                acc[1] = acc[1] + p[1]
                acc[2] = acc[2] + p[2]
            }
            for (i in 0 until K) {
                if (cnt[i] > 0) {
                    val n = cnt[i]
                    C[i] = floatArrayOf(sum[i][0] / n, sum[i][1] / n, sum[i][2] / n)
                }
            }
        }
        val sc = ArrayList<Sc>()
        for (i in 0 until K) {
            val c = C[i]
            val mx = max(c[0], max(c[1], c[2]))
            val mn = min(c[0], min(c[1], c[2]))
            val sat = if (mx > 0f) (mx - mn) / mx else 0f
            val l = (mx + mn) / 2f
            val lf = if (l < 0.1f) 0.2f else if (l < 0.18f) 0.55f else if (l > 0.93f) 0.35f else 1f
            val s = (cnt[i].toFloat() / N).pow(0.6f) * (0.3f + sat * 1.4f) * lf
            sc.add(Sc(c, s))
        }
        val sorted = sc.sortedByDescending { it.s }
        val top = ArrayList<FloatArray>()
        for (i in 0 until 5) top.add(sorted[i].c)
        val base = top.removeAt(0)
        top.sortByDescending { d(it, base) }
        val all = ArrayList<FloatArray>()
        all.add(base)
        all.addAll(top)
        return Array(all.size) { idx ->
            val c = all[idx]
            val l = (max(c[0], max(c[1], c[2])) + min(c[0], min(c[1], c[2]))) / 2f
            FloatArray(3) { k -> (l + (c[k] - l) * 1.15f).coerceIn(0f, 1f) }
        }
    }
}
