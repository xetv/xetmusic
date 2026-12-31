package com.xetmusic.render

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class State {
    var g = 1.0   // fade global
    var p = 1.0   // 0 = cover di tengah, 1 = cover di kiri/atas
    var vo = 1.0  // vinyl keluar
    var la = 1.0  // alpha lirik
    var ta = 1.0  // alpha judul
    var sp = 1.0  // kecepatan putar vinyl
}

/** k: 0 = intro, 1 = jeda, 2 = outro. Field dipakai bersama sesuai jenis segmen. */
class Seg(val k: Int) {
    var a = 0.0; var b = 0.0
    var s0 = 0.0; var sl = 0.0; var v0 = 0.0; var vo = 0.0; var v1 = 0.0; var sr = 0.0
    var fo = 0.0; var tb = 0.0; var ld = 0.0; var sb = 0.0
    var t2 = 0.0; var t3 = 0.0; var t5 = 0.0; var t6 = 0.0
    var m = false; var spd = 0.0; var rv0 = 0.0; var rvd = 0.0; var sl0 = 0.0; var sld = 0.0
    var r0 = 0.0; var rt = 0.0
    var h = false   // outro setelah masa tahan (cover sudah di tengah)
}

class Sw(var t: Double, var d: Double)
class Dot(val a: Double, val b: Double, val i: Int, val pin: Double)

class Timeline(val t0: Double, val t1: Double, val n: Int) {
    val segs = ArrayList<Seg>()
    val sw = ArrayList<Sw>()
    val dots = ArrayList<Dot>()
    val dotAt = HashMap<Int, Dot>()
    /** Saat judul muncul kembali (awal video, sesudah jeda instrumen); dipakai untuk memulai ulang marquee judul. */
    val resets = ArrayList<Double>()

    fun resetBefore(ts: Double): Double {
        var r = t0
        for (x in resets) if (x <= ts && x > r) r = x
        return r
    }
    var fi = 1.5
    var fo = 1.6
    private var cum = DoubleArray(3)
    private var tableN = 3
    private var w = 0.0
    private val h = 1.0 / 60.0

    fun stateAt(ts: Double): State {
        val st = State()
        st.g = min(sm((ts - t0) / fi), sm((t1 - ts) / fo))
        if (n == 0) {
            st.p = 0.0
            st.la = 0.0
            st.vo = eio((ts - t0 - 1.5) / 2.2)
            st.sp = eio((ts - t0 - 3.7) / 1.5)
            return st
        }
        for (s in segs) {
            if (ts < s.a || ts >= s.b) continue
            when (s.k) {
                0 -> {
                    st.p = eio((ts - s.s0) / s.sl)
                    st.vo = eio((ts - s.v0) / s.vo)
                    st.la = sm((ts - s.v0) / s.vo)
                    st.sp = eio((ts - s.v1) / s.sr)
                }
                1 -> {
                    st.la = if (ts < s.t6) 1 - sm((ts - s.a) / s.fo) else sm((ts - s.t6) / s.ld)
                    st.p = if (ts < s.t5) 1 - eio((ts - s.t2) / s.sl) else eio((ts - s.t5) / s.sb)
                    if (ts < s.t3) st.ta = 1 - sm((ts - s.a) / s.fo)
                    else if (ts < s.t5) st.ta = min(sm((ts - s.t3) / s.tb), 1 - sm((ts - (s.t5 - s.tb)) / s.tb))
                    else if (ts < s.t6) st.ta = 0.0
                    else st.ta = sm((ts - s.t6) / s.tb)
                }
                3 -> {
                    // instrumen panjang di akhir: lirik memudar, cover ke tengah, vinyl tetap keluar
                    st.la = 1 - sm((ts - s.a) / s.fo)
                    st.p = 1 - eio((ts - s.t2) / s.sl)
                    st.ta = if (ts < s.t3) 1 - sm((ts - s.a) / s.fo) else sm((ts - s.t3) / s.tb)
                }
                else -> {
                    st.la = if (s.h) 0.0 else 1 - sm((ts - s.a) / s.fo)
                    if (s.m) {
                        st.sp = 1 - eio((ts - s.a) / s.spd)
                        st.vo = 1 - eio((ts - s.rv0) / s.rvd)
                        st.p = 1 - eio((ts - s.sl0) / s.sld)
                    } else {
                        val u = eio((ts - s.r0) / s.rt)
                        st.p = 1 - u
                        st.vo = 1 - u
                        st.sp = 1 - eio((ts - s.r0) / (s.rt * 0.7))
                    }
                    if (s.h) st.p = 0.0
                }
            }
            break
        }
        return st
    }

    /** Sudut putar vinyl (radian) pada waktu ts, deterministik. */
    fun ang(ts: Double): Double {
        val x = (ts - t0) / h
        if (x <= 0) return 0.0
        val i = min(tableN - 2, floor(x).toInt())
        val f = min(1.0, x - i)
        return w * (cum[i] + (cum[i + 1] - cum[i]) * f)
    }

    private fun buildTable(rps: Double) {
        tableN = max(3, ceil((t1 - t0) / h).toInt() + 2)
        cum = DoubleArray(tableN)
        var prev = stateAt(t0).sp
        for (j in 1 until tableN) {
            val v = stateAt(t0 + j * h).sp
            cum[j] = cum[j - 1] + (prev + v) * 0.5 * h
            prev = v
        }
        w = 2 * Math.PI * rps
    }

    companion object {
        fun build(P: SceneParams): Timeline {
            val L = P.lines
            val n = L.size
            val T0 = P.t0
            val T1 = P.t1
            val mg = max(3.0, if (P.minGap > 0) P.minGap else 6.0)
            val tl = Timeline(T0, T1, n)
            var fiv = 1.5
            var fov = 1.6
            for (i in 0 until n) tl.sw.add(Sw(L[i].s - 0.15, 0.42))
            if (n > 0) {
                val b0 = L[0].s
                val d0 = b0 - T0
                if (d0 >= 2.5) {
                    val FI = if (P.fin > 0) P.fin else 3.0
                    val HD = P.hold
                    val SL = 2.0
                    val VO = if (P.vout > 0) P.vout else 4.0
                    val ST = 1.2
                    val SR = 1.5
                    val tot = FI + HD + SL + VO + ST
                    val k = if (d0 < tot) d0 / tot else 1.0
                    val fi = FI * k
                    val sl = SL * k
                    val vo = VO * k
                    val s0 = T0 + fi + HD * k
                    val v0 = s0 + sl
                    val s = Seg(0)
                    s.a = T0; s.b = b0; s.s0 = s0; s.sl = sl; s.v0 = v0; s.vo = vo; s.v1 = v0 + vo; s.sr = SR * k
                    tl.segs.add(s)
                    fiv = fi
                    if (P.dots && b0 - v0 >= 1.2) tl.dots.add(Dot(v0, b0, 0, vo))
                }
                var me = L[0].e
                for (i in 1..n) {
                    val ns = if (i < n) L[i].s else INF
                    if (me >= T0 && me < T1) {
                        if (ns <= T1) {
                            if (ns - me >= mg) {
                                val d = ns - me
                                val FO = 0.7; val SL = 1.5; val SB = 1.5; val LD = 0.7; val TB = 0.6
                                val need = FO + SL + SB + LD + 2 * TB
                                val k = if (d < need) d / need else 1.0
                                val fo = FO * k; val sl = SL * k; val sb = SB * k; val ld = LD * k; val tb = TB * k
                                val t6 = ns - ld
                                val s = Seg(1)
                                s.a = me; s.b = ns; s.fo = fo; s.sl = sl; s.sb = sb; s.ld = ld; s.tb = tb
                                s.t2 = me + fo; s.t3 = me + fo + sl; s.t5 = t6 - sb; s.t6 = t6
                                tl.segs.add(s)
                                tl.resets.add(s.t3)
                                tl.resets.add(s.t6)
                                tl.sw[i] = Sw(me + fo + 0.05, 0.01)
                            } else if (P.dots && ns - me >= 3) {
                                tl.dots.add(Dot(me + 0.3, ns, i, 1.0))
                            }
                        } else if (T1 - me >= 3.5) {
                            // instrumen panjang di akhir lagu: tahan dulu, outro baru dimulai mendekati akhir
                            val FEh = if (P.fin > 0) P.fin else 3.0
                            val RVh = if (P.vout > 0) P.vout else 4.0
                            val needH = if (P.en) 1.2 + RVh + FEh else 2.2 + 1.0
                            if (T1 - me >= needH + 6.0) {
                                val FO = 0.7; val SL = 1.5; val TB = 0.6
                                val oa = T1 - needH
                                val hs = Seg(3)
                                hs.a = me; hs.b = oa; hs.fo = FO; hs.sl = SL; hs.tb = TB
                                hs.t2 = me + FO; hs.t3 = me + FO + SL
                                tl.segs.add(hs)
                                tl.resets.add(hs.t3)
                                val os = Seg(2)
                                os.h = true; os.a = oa; os.b = T1
                                if (P.en) {
                                    os.m = true; os.spd = 1.2; os.rv0 = oa + 1.2; os.rvd = RVh
                                    fov = FEh
                                } else {
                                    os.r0 = oa; os.rt = 2.2
                                }
                                tl.segs.add(os)
                            } else if (P.en) {
                                val FO = 1.0; val SPD = 1.2
                                val RV = if (P.vout > 0) P.vout else 4.0
                                val SLD = 2.0
                                val FE = if (P.fin > 0) P.fin else 3.0
                                val need = max(FO, SPD) + RV + SLD + FE
                                val d = T1 - me
                                val k = if (d < need) d / need else 1.0
                                val rv0 = me + max(FO, SPD) * k
                                val sl0 = rv0 + RV * k
                                val s = Seg(2)
                                s.m = true; s.a = me; s.b = T1; s.fo = FO * k; s.spd = SPD * k
                                s.rv0 = rv0; s.rvd = RV * k; s.sl0 = sl0; s.sld = SLD * k
                                tl.segs.add(s)
                                fov = FE * k
                            } else {
                                val d = T1 - me
                                val FO = 0.7; val RT = 2.2
                                val k = if (d < FO + RT + 0.5) d / (FO + RT + 0.5) else 1.0
                                val s = Seg(2)
                                s.a = me; s.b = T1; s.fo = FO * k; s.r0 = me + 0.5 * k; s.rt = RT * k
                                tl.segs.add(s)
                            }
                        }
                    }
                    if (i < n) me = max(me, L[i].e)
                }
                for (i in 1 until n) if (tl.sw[i].t < tl.sw[i - 1].t) tl.sw[i].t = tl.sw[i - 1].t
                for (i in 1 until n) {
                    val nx = if (i + 1 < n) tl.sw[i + 1].t - tl.sw[i].t else 9.0
                    tl.sw[i].d = max(0.01, min(tl.sw[i].d, nx))
                }
            }
            for (d in tl.dots) tl.dotAt[d.i] = d
            tl.fi = fiv
            tl.fo = fov
            tl.buildTable(if (P.rps > 0) P.rps else 0.3)
            return tl
        }
    }
}
