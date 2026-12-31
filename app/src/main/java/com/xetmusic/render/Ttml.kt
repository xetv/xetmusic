package com.xetmusic.render

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max

/**
 * Parser lirik TTML (format Apple Music / Better Lyrics): waktu per kata (<span begin end>),
 * penyanyi (ttm:agent: v1 kiri, v2 kanan, grup/v1000 tengah), dan backvokal (ttm:role="x-bg").
 * Suku kata yang berurutan tanpa spasi digabung menjadi satu kata.
 */
object Ttml {
    fun looksLikeTtml(text: String): Boolean {
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return t.startsWith("<") && Regex("<([A-Za-z0-9_]+:)?tt[\\s>]").containsMatchIn(t.take(3000))
    }

    private class Tok(var w: String, var s: Double, var e: Double)

    private class Builder {
        val toks = ArrayList<Tok>()
        var space = false
        val untimed = StringBuilder()

        fun add(raw: String, s: Double, e: Double) {
            if (raw.isEmpty()) return
            if (raw.first().isWhitespace()) space = true
            val t = raw.trim()
            if (t.isNotEmpty()) {
                if (toks.isNotEmpty() && !space) {
                    val p = toks[toks.size - 1]
                    p.w += t
                    p.e = max(p.e, e)
                } else {
                    toks.add(Tok(t, s, e))
                }
                space = false
            }
            if (raw.last().isWhitespace()) space = true
        }
    }

    /** Mendukung "1:23.456", "01:02:03.456", dan "83.456s". */
    private fun parseTime(raw: String?): Double? {
        if (raw == null) return null
        val t = raw.trim()
        if (t.isEmpty()) return null
        try {
            if (t.endsWith("s")) return t.dropLast(1).toDouble()
            var v = 0.0
            for (p in t.split(":")) v = v * 60 + p.toDouble()
            return v
        } catch (ex: NumberFormatException) {
            return null
        }
    }

    private fun name(n: Node): String = n.nodeName.substringAfterLast(':')

    private fun textOf(el: Element): String {
        val sb = StringBuilder()
        val ch = el.childNodes
        for (i in 0 until ch.length) {
            val n = ch.item(i)
            if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) sb.append(n.nodeValue ?: "")
        }
        return sb.toString()
    }

    private fun hasChildElements(el: Element): Boolean {
        val ch = el.childNodes
        for (i in 0 until ch.length) if (ch.item(i).nodeType == Node.ELEMENT_NODE) return true
        return false
    }

    private fun collect(el: Element, b: Builder, bgs: MutableList<Builder>?) {
        val s = parseTime(el.getAttribute("begin"))
        val e = parseTime(el.getAttribute("end"))
        if (!hasChildElements(el)) {
            val tx = textOf(el)
            if (s != null && e != null) b.add(tx, s, e)
            else if (s != null) b.add(tx, s, s + 0.3)
            else b.untimed.append(tx)
            return
        }
        val ch = el.childNodes
        for (i in 0 until ch.length) {
            val n = ch.item(i)
            if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) {
                val tx = n.nodeValue ?: ""
                if (tx.isNotEmpty() && tx.isBlank()) b.space = true
                else if (tx.isNotEmpty()) b.untimed.append(tx)
            } else if (n.nodeType == Node.ELEMENT_NODE) {
                val c = n as Element
                if (name(c) == "br") {
                    b.space = true
                } else if (bgs != null && c.getAttribute("ttm:role") == "x-bg") {
                    val nb = Builder()
                    collect(c, nb, null)
                    bgs.add(nb)
                    b.space = true
                } else {
                    collect(c, b, bgs)
                }
            }
        }
    }

    private fun toWords(b: Builder): List<LWord> {
        val out = ArrayList<LWord>()
        val spaceRe = Regex("\\s+")
        for (t in b.toks) {
            val parts = t.w.split(spaceRe).filter { it.isNotEmpty() }
            if (parts.size <= 1) {
                out.add(LWord(t.w, t.s, t.e))
            } else {
                // teks per baris tanpa waktu kata: bagi rata sesuai panjang kata
                val tot = parts.sumOf { it.length + 1 }.toDouble()
                val dur = max(0.05, t.e - t.s)
                var cur = t.s
                for (p in parts) {
                    val d = dur * (p.length + 1) / tot
                    out.add(LWord(p, cur, cur + d))
                    cur += d
                }
            }
        }
        for (w in out) if (w.e < w.s + 0.05) w.e = w.s + 0.05
        return out
    }

    private fun toLine(b: Builder): LLine? {
        val w = toWords(b)
        return if (w.isEmpty()) null else LLine(w[0].s, w.maxOf { it.e }, false, false, w)
    }

    /** Transliterasi di <iTunesMetadata>: <text for="L12">, dicocokkan dengan itunes:key pada <p>. Utamakan huruf Latin. */
    private fun transliterations(doc: org.w3c.dom.Document): Map<String, Element> {
        val all = doc.getElementsByTagName("transliteration")
        val list = (0 until all.length).map { all.item(it) as Element }
        val pick = list.firstOrNull { it.getAttribute("xml:lang").contains("Latn", true) }
            ?: list.firstOrNull() ?: return emptyMap()
        val texts = pick.getElementsByTagName("text")
        val out = HashMap<String, Element>()
        for (i in 0 until texts.length) {
            val t = texts.item(i) as Element
            out[t.getAttribute("for")] = t
        }
        return out
    }

    fun parse(text: String): List<LLine> {
        val doc = try {
            val f = DocumentBuilderFactory.newInstance()
            f.isNamespaceAware = false
            f.newDocumentBuilder().parse(InputSource(StringReader(text.trimStart('\uFEFF'))))
        } catch (ex: Exception) {
            return emptyList()
        }

        val agentSide = HashMap<String, Int>()
        var persons = 0
        val ag = doc.getElementsByTagName("ttm:agent")
        for (i in 0 until ag.length) {
            val a = ag.item(i) as Element
            val id = a.getAttribute("xml:id")
            if (id.isEmpty()) continue
            if (a.getAttribute("type") == "group") {
                agentSide[id] = 2
            } else {
                agentSide[id] = persons % 2
                persons++
            }
        }

        fun sideOf(id: String): Int {
            if (id.isEmpty()) return 0
            val known = agentSide[id]
            if (known != null) return known
            val n = id.filter { it.isDigit() }.toIntOrNull() ?: return 0
            return if (n >= 1000) 2 else if (n >= 1) (n - 1) % 2 else 0
        }

        val romans = transliterations(doc)
        val groups = ArrayList<List<LLine>>()
        val ps = doc.getElementsByTagName("p")
        for (i in 0 until ps.length) {
            val p = ps.item(i) as Element
            val main = Builder()
            val bgs = ArrayList<Builder>()
            collect(p, main, bgs)
            val side = sideOf(p.getAttribute("ttm:agent"))
            val lineLevel = !hasChildElements(p)
            val mw = toWords(main)
            val group = ArrayList<LLine>()
            val rMain = Builder()
            val rBgs = ArrayList<Builder>()
            romans[p.getAttribute("itunes:key")]?.let { collect(it, rMain, rBgs) }
            if (mw.isNotEmpty()) {
                val l = LLine(mw[0].s, mw.maxOf { it.e }, lineLevel, false, mw)
                l.side = side
                l.roman = toLine(rMain)
                group.add(l)
            }
            for ((bi, b) in bgs.withIndex()) {
                val bw = toWords(b)
                if (bw.isEmpty()) continue
                // backvokal tanpa baris induk diperlakukan sebagai baris biasa
                val l = LLine(bw[0].s, bw.maxOf { it.e }, false, mw.isNotEmpty(), bw)
                l.side = side
                l.roman = rBgs.getOrNull(bi)?.let { toLine(it) }
                group.add(l)
            }
            if (group.isNotEmpty()) groups.add(group)
        }
        groups.sortBy { it[0].s }
        val out = ArrayList<LLine>()
        for (g in groups) out.addAll(g)
        return out
    }
}
