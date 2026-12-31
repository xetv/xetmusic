package com.xetmusic.render

import kotlin.math.max
import kotlin.math.min

class LWord(var w: String, var s: Double, var e: Double, var open: Boolean = false)

class LLine(
    var s: Double,
    var e: Double,
    val plain: Boolean,
    val isBg: Boolean,
    var words: List<LWord>,
    var bgs: MutableList<LLine>? = null
) {
    /** 0 = kiri/umum, 1 = kanan (penyanyi kedua), 2 = tengah (bersama). */
    var side = 0
    /** Bacaan latin (transliterasi) baris ini dari TTML, lengkap dengan waktunya; null bila tidak ada. */
    var roman: LLine? = null
}

/** Port dari parseLRC / shiftLines di versi web: LRC biasa dan LRC per kata (<mm:ss.xx>). */
object Lrc {
    private val metaRe = Regex("^\\[([a-zA-Z]+):([^\\]]*)\\]$")
    private val stampRe = Regex("^\\[(\\d+):(\\d+(?:[.:]\\d+)?)\\]")
    private val wordRe = Regex("<(\\d+):(\\d+(?:\\.\\d+)?)>")
    private val spaceRe = Regex("\\s+")

    private class Tmp(var s: Double, var words: List<LWord>?, var plain: String?, var blank: Boolean) {
        var side = 0
    }

    /** Penanda penyanyi di awal baris: v1: / v2: / M: / F: / D: . Mengembalikan (sisi atau -1, teks tanpa penanda). */
    private val singerRe = Regex("^\\s*(?:([vV])([12])|([MFD]))\\s*[:：]\\s*")

    private fun singer(text: String): Pair<Int, String> {
        val m = singerRe.find(text) ?: return Pair(-1, text)
        val side = if (m.groupValues[2] == "1") 0
        else if (m.groupValues[2] == "2") 1
        else when (m.groupValues[3]) {
            "M" -> 0
            "F" -> 1
            else -> 2
        }
        return Pair(side, text.substring(m.value.length))
    }
    private class Item(val t: Double, val text: String)

    fun parse(txt: String): List<LLine> {
        if (Ttml.looksLikeTtml(txt)) return Ttml.parse(txt)
        val tmp = ArrayList<Tmp>()
        for (raw in txt.split(Regex("\\r?\\n"))) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (metaRe.matches(line)) continue
            val stamps = ArrayList<Double>()
            var rest = line
            while (true) {
                val mm = stampRe.find(rest) ?: break
                stamps.add(mm.groupValues[1].toDouble() * 60.0 + mm.groupValues[2].replace(':', '.').toDouble())
                rest = rest.substring(mm.value.length)
            }
            if (stamps.isEmpty()) continue
            var lineSide = -1
            val sg0 = singer(rest)
            if (sg0.first >= 0) {
                lineSide = sg0.first
                rest = sg0.second
            }
            val matches = wordRe.findAll(rest).toList()
            if (matches.isNotEmpty()) {
                val items = ArrayList<Item>()
                val first = rest.substring(0, matches[0].range.first)
                if (first.trim().isNotEmpty()) items.add(Item(stamps[0], first))
                for (k in matches.indices) {
                    val m = matches[k]
                    val tEnd = if (k + 1 < matches.size) matches[k + 1].range.first else rest.length
                    val t = m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble()
                    items.add(Item(t, rest.substring(m.range.last + 1, tEnd)))
                }
                if (lineSide < 0 && items.isNotEmpty()) {
                    val sg1 = singer(items[0].text)
                    if (sg1.first >= 0) {
                        lineSide = sg1.first
                        items[0] = Item(items[0].t, sg1.second)
                    }
                }
                val words = ArrayList<LWord>()
                for (q in items.indices) {
                    val tx = items[q].text.trim()
                    if (tx.isEmpty()) continue
                    val nx = if (q + 1 < items.size) items[q + 1] else null
                    words.add(LWord(tx, items[q].t, nx?.t ?: (items[q].t + 0.6), nx == null))
                }
                if (words.isEmpty()) continue
                for (st in stamps) {
                    val d = st - stamps[0]
                    tmp.add(Tmp(words[0].s + d, words.map { LWord(it.w, it.s + d, it.e + d, it.open) }, null, false).also { it.side = max(0, lineSide) })
                }
            } else {
                val text = rest.trim()
                if (text.isEmpty()) {
                    for (st in stamps) tmp.add(Tmp(st, null, null, true))
                    continue
                }
                for (st in stamps) tmp.add(Tmp(st, null, text, false).also { it.side = max(0, lineSide) })
            }
        }
        val sorted = tmp.sortedBy { it.s }
        val lines = ArrayList<LLine>()
        for (i in sorted.indices) {
            val l = sorted[i]
            if (l.blank) continue
            val nxt = if (i + 1 < sorted.size) sorted[i + 1].s else INF
            var j = i + 1
            while (j < sorted.size && sorted[j].blank) j++
            val ns = if (j < sorted.size) sorted[j].s else INF
            val words: List<LWord>
            val e: Double
            if (l.plain != null) {
                val ws = l.plain!!.split(spaceRe).filter { it.isNotEmpty() }
                val tot = ws.sumOf { it.length + 1 }.toDouble()
                val iv = nxt - l.s
                val cap = max(1.5, 0.55 * ws.size + 1)
                val dur = max(0.6, if (iv.isFinite()) min(iv * 0.92, cap) else cap)
                var t = l.s
                val out = ArrayList<LWord>()
                for (w in ws) {
                    val d = dur * (w.length + 1) / tot
                    out.add(LWord(w, t, t + d))
                    t += d
                }
                words = out
                e = if (nxt.isFinite()) nxt else l.s + dur + 0.6
            } else {
                val src = l.words!!
                for (w in src) {
                    if (w.open && ns.isFinite() && ns < w.e) w.e = max(w.s + 0.1, ns)
                    if (w.e < w.s + 0.05) w.e = w.s + 0.05
                }
                words = src.map { LWord(it.w, it.s, it.e) }
                e = src.maxOf { it.e }
            }
            if (words.isEmpty()) continue
            val isBg = words[0].w.startsWith("(") && words[words.size - 1].w.endsWith(")")
            lines.add(LLine(words[0].s, e, l.plain != null, isBg, words).also { it.side = l.side })
        }
        return lines
    }

    /** Geser waktu; bila grp, baris dalam kurung menjadi backvokal yang menempel pada baris utama sebelumnya. */
    fun shift(src: List<LLine>, off: Double, grp: Boolean, roman: Int = 0): List<LLine> {
        // roman: 0 = aksara asli, 1 = romanisasi menggantikan aksara asli, 2 = aksara asli + latin kecil, 3 = latin + aksara asli kecil
        val out = ArrayList<LLine>()
        for (l in src) {
            val rm = l.roman
            val base = if ((roman == 1 || roman == 3) && rm != null) rm.words else l.words
            val ws = base.map { LWord(it.w, it.s + off, it.e + off) }
            val t = LLine(l.s + off, l.e + off, l.plain, false, ws)
            t.side = l.side
            // baris kecil di bawah: latin (mode 2) atau aksara asli (mode 3)
            val small = if (roman == 2) rm else if (roman == 3 && rm != null) l else null
            if (small != null) {
                t.roman = LLine(small.s + off, small.e + off, false, false, small.words.map { LWord(it.w, it.s + off, it.e + off) })
            }
            if (grp && l.isBg && out.isNotEmpty()) {
                ws[0].w = ws[0].w.replace(Regex("^\\("), "")
                ws[ws.size - 1].w = ws[ws.size - 1].w.replace(Regex("\\)$"), "")
                val words = ws.filter { it.w.isNotEmpty() }
                if (words.isNotEmpty()) {
                    t.words = words
                    t.s = words[0].s
                    val m = out[out.size - 1]
                    if (m.bgs == null) m.bgs = ArrayList()
                    m.bgs!!.add(t)
                    m.e = max(m.e, t.e)
                    continue
                }
            }
            out.add(t)
        }
        return out
    }
}
