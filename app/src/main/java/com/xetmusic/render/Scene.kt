package com.xetmusic.render

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.MaskFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.opengl.GLES30
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

class SceneParams(
    val lines: List<LLine>, val t0: Double, val t1: Double, val minGap: Double,
    val title: String, val artist: String, val flat: Boolean, val rps: Double,
    val vout: Double, val fin: Double, val hold: Double, val tsz: Double, val lsz: Double,
    val glow: Boolean, val hs: Int, val en: Boolean, val left: Boolean, val fx: Int,
    val lyricFace: Typeface? = null, val titleFace: Typeface? = null, val artistFace: Typeface? = null,
    val vinylScale: Double = 1.0,
    val marquee: Boolean = true, val marqueeSpeed: Double = 1.5, val marqueePause: Double = 2.0,
    val bgAlways: Boolean = false,
    /** Titik tiga penanda jeda instrumen. */
    val dots: Boolean = true,
    /** Font untuk aksara non-Latin (CJK, Hangul, dll.); null = font sistem. */
    val altFace: Typeface? = null
)

/**
 * Teks campuran: huruf Latin dan tanda baca umum memakai font utama; aksara lain (Kanji/Hanzi, Kana, Hangul,
 * Cyrillic, Arab, dll.) memakai font aksara kustom bila ada. Tanpa font aksara kustom, perilakunya sama seperti biasa.
 */
private class FontMix(base: Typeface, alt: Typeface?) {
    private val pBase = Paint(Paint.ANTI_ALIAS_FLAG).also { it.typeface = base }
    private val pAlt: Paint? = if (alt != null) Paint(Paint.ANTI_ALIAS_FLAG).also { it.typeface = alt } else null

    private fun isAlt(cp: Int): Boolean = when {
        cp < 0x250 -> false               // Basic Latin, Latin-1, Latin Extended-A/B
        cp in 0x250..0x2FF -> false       // IPA dan huruf pengubah
        cp in 0x1E00..0x1EFF -> false     // Latin Extended Additional (mis. Vietnam)
        cp in 0x2000..0x20CF -> false     // tanda baca umum, superskrip, mata uang
        else -> true
    }

    private fun runs(text: String): List<Pair<String, Boolean>> {
        if (pAlt == null) return listOf(Pair(text, false))
        val out = ArrayList<Pair<String, Boolean>>()
        val sb = StringBuilder()
        var cur = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            // tanda diakritik, variation selector, ZWJ/ZWNJ mengikuti huruf sebelumnya
            val follow = cp in 0x300..0x36F || cp in 0xFE00..0xFE0F || cp == 0x200D || cp == 0x200C
            val useAlt = if (follow && sb.isNotEmpty()) cur else isAlt(cp)
            if (sb.isNotEmpty() && useAlt != cur) {
                out.add(Pair(sb.toString(), cur))
                sb.setLength(0)
            }
            cur = useAlt
            sb.append(text, i, i + n)
            i += n
        }
        if (sb.isNotEmpty()) out.add(Pair(sb.toString(), cur))
        return out
    }

    fun measure(text: String, size: Float): Float {
        if (pAlt == null) {
            pBase.textSize = size
            return pBase.measureText(text)
        }
        var w = 0f
        for (r in runs(text)) {
            val p = if (r.second) pAlt else pBase
            p.textSize = size
            w += p.measureText(r.first)
        }
        return w
    }

    fun draw(c: Canvas, text: String, x: Float, y: Float, size: Float, color: Int, mask: MaskFilter?) {
        var cx = x
        for (r in runs(text)) {
            val p = if (r.second && pAlt != null) pAlt else pBase
            p.textSize = size
            p.color = color
            p.maskFilter = mask
            c.drawText(r.first, cx, y, p)
            cx += p.measureText(r.first)
        }
        pBase.maskFilter = null
        pAlt?.maskFilter = null
    }
}

private class WPos(val i: Int, val x: Double, val w: Double)
private class WRow(val ws: ArrayList<WPos>, var w: Double)
private class BgLay(val rows: List<WRow>, val bh: Double)
private class WordTex(val tex: Int, val bw: Int, val bh: Int, val padX: Int, val tw: Double) {
    var glow = 0
    var last = 0L
}
private class TextTex(val tex: Int, val bw: Int, val bh: Int, val padX: Int, val tw: Double)

/**
 * Adegan "Video lengkap" yang dikomposit di GPU: cover, vinyl, judul, lirik per kata.
 * Semua teks dirasterisasi sekali ke tekstur kecil, lalu per frame hanya digambar sebagai quad.
 */
class Scene(
    private val W: Int, private val H: Int, cover: Bitmap, vinylImg: Bitmap?,
    private val P: SceneParams
) {
    private val land = W.toDouble() / H >= 1.2
    private val port = W.toDouble() / H < 0.9
    private var S0 = 0.0
    private var S1 = 0.0
    private var cy0 = 0.0
    private var cy1 = 0.0
    private var x1 = 0.0
    private var lyCx = 0.0
    private var lyCy = 0.0
    private var lyMaxW = 0.0
    private var lyFont = 0.0
    private var lyTop = 0.0
    private val cx0 = W / 2.0
    /** Ukuran piringan vinyl relatif terhadap cover (1.0 = sama besar dengan cover). */
    private val vs: Double = if (P.vinylScale > 0) P.vinylScale.coerceIn(0.5, 1.3) else 1.0
    private val Sm: Double

    val TL: Timeline = Timeline.build(P)

    private val lyricFace: Typeface = P.lyricFace ?: Typeface.create(Typeface.DEFAULT, 700, false)
    private val titleFace: Typeface = P.titleFace ?: Typeface.create(Typeface.DEFAULT, 700, false)
    private val artistFace: Typeface = P.artistFace ?: Typeface.create(Typeface.DEFAULT, 500, false)
    private val lyricMix = FontMix(lyricFace, P.altFace)
    private val titleMix = FontMix(titleFace, P.altFace)
    private val artistMix = FontMix(artistFace, P.altFace)

    // sprite GL
    private val prog = Gl.program(Shaders.SPRITE_VS, Shaders.SPRITE_FS)
    private val uView = GLES30.glGetUniformLocation(prog, "uView")
    private val uBox = GLES30.glGetUniformLocation(prog, "uBox")
    private val uRot = GLES30.glGetUniformLocation(prog, "uRot")
    private val uTex = GLES30.glGetUniformLocation(prog, "uTex")
    private val uMul = GLES30.glGetUniformLocation(prog, "uMul")
    private val uLod = GLES30.glGetUniformLocation(prog, "uLod")
    private val uP = GLES30.glGetUniformLocation(prog, "uP")
    private val uSpan = GLES30.glGetUniformLocation(prog, "uSpan")
    private val uClip = GLES30.glGetUniformLocation(prog, "uClip")
    private val uClipOn = GLES30.glGetUniformLocation(prog, "uClipOn")
    private val solid = Gl.program(Shaders.FULLSCREEN_VS, Shaders.SOLID_FS)
    private val uC = GLES30.glGetUniformLocation(solid, "uC")

    // aset statis
    private var coverTex = 0
    private var coverSize = 0
    private var coverMargin = 0
    private var vinylTex = 0
    private var vinylSize = 0
    private var dotTex = 0
    private var titleTex: TextTex? = null
    private var artistTex: TextTex? = null

    // tata letak lirik
    private var lh = 0.0
    private var gp = 0.0
    private var bgF = 0.0
    private var bgLh = 0.0
    private var bgGap = 0.0
    private val rows = ArrayList<List<WRow>>()
    private val mh = ArrayList<Double>()
    private val bgL = ArrayList<List<BgLay>>()
    private val bo = ArrayList<DoubleArray>()
    private val bgTot = ArrayList<Double>()
    private val romL = ArrayList<BgLay?>()
    private var romGap = 0.0
    private val cs: DoubleArray
    private val dhArr: DoubleArray
    private val wordCache = HashMap<Long, WordTex>()
    private var frameNo = 0L

    init {
        if (land) {
            S0 = 0.51 * H; S1 = S0; cy0 = 0.42 * H; cy1 = cy0; x1 = 0.0742 * W
            lyCx = 0.735 * W; lyCy = 0.42 * H; lyMaxW = 0.40 * W; lyFont = 0.06 * H; lyTop = 0.04 * H
        } else {
            S0 = (if (port) 0.52 else 0.46) * W
            S1 = (if (port) 0.40 else 0.30) * W
            cy0 = (if (port) 0.40 else 0.42) * H
            cy1 = (if (port) 0.07 * H else 0.05 * H) + S1 / 2
            lyCx = W / 2.0; lyCy = (if (port) 0.68 else 0.72) * H; lyMaxW = 0.84 * W
            lyFont = (if (port) 0.05 else 0.048) * W
            lyTop = (if (port) 0.44 else 0.5) * H
        }
        lyFont *= (if (P.lsz > 0) P.lsz else 1.0)
        Sm = max(S0, S1)

        buildCover(cover)
        buildVinyl(vinylImg, cover)
        buildDot()
        buildTitle()
        buildLayout()
        cs = DoubleArray(P.lines.size + 1)
        dhArr = DoubleArray(P.lines.size + 1)
    }

    // ---------- pembuatan aset ----------

    private fun squareCrop(src: Bitmap, size: Int): Bitmap {
        val q = min(src.width, src.height)
        val c = Bitmap.createBitmap(src, (src.width - q) / 2, (src.height - q) / 2, q, q)
        val s = Bitmap.createScaledBitmap(c, size, size, true)
        if (c !== src && c !== s) c.recycle()
        return s
    }

    private fun buildCover(img: Bitmap) {
        val cs0 = ceil(Sm).toInt()
        val m = ceil(0.14 * cs0).toInt()
        coverSize = cs0 + 2 * m
        coverMargin = m
        val bmp = Bitmap.createBitmap(coverSize, coverSize, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val rect = RectF(m.toFloat(), m.toFloat(), (m + cs0).toFloat(), (m + cs0).toFloat())
        val rad = (0.025 * cs0).toFloat()
        val sp = Paint(Paint.ANTI_ALIAS_FLAG)
        sp.color = Color.parseColor("#111111")
        sp.setShadowLayer((0.08 * cs0).toFloat(), 0f, (0.025 * cs0).toFloat(), Color.argb(128, 0, 0, 0))
        c.drawRoundRect(rect, rad, rad, sp)
        val sq = squareCrop(img, cs0)
        val ip = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val sh = BitmapShader(sq, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val mx = Matrix()
        mx.setTranslate(m.toFloat(), m.toFloat())
        sh.setLocalMatrix(mx)
        ip.shader = sh
        c.drawRoundRect(rect, rad, rad, ip)
        coverTex = Gl.texture(bmp, true)
        bmp.recycle()
        sq.recycle()
    }

    private fun buildVinyl(vimg: Bitmap?, cover: Bitmap) {
        val R = Sm * vs / 2
        val D = ceil(Sm * vs).toInt() + 2
        vinylSize = D
        val bmp = Bitmap.createBitmap(D, D, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val o = D / 2f
        if (vimg != null) {
            val q = max(vimg.width, vimg.height)
            val k = D.toFloat() / q
            val w = vimg.width * k
            val h = vimg.height * k
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(vimg, null, RectF(o - w / 2, o - h / 2, o + w / 2, o + h / 2), p)
        } else {
            val Rf = R.toFloat()
            val rl = Rf * 0.33f
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.shader = RadialGradient(
                o, o, Rf,
                intArrayOf(Color.parseColor("#1c1c1f"), Color.parseColor("#09090a")),
                floatArrayOf(0.3f, 1f), Shader.TileMode.CLAMP
            )
            c.drawCircle(o, o, Rf, p)
            p.shader = null
            p.style = Paint.Style.STROKE
            p.strokeWidth = max(1f, Rf * 0.004f)
            var r = Rf * 0.36f
            var j = 0
            while (r < Rf * 0.985f) {
                val a = (0.022 + 0.035 * abs(sin(j * 1.7))) * 255
                p.color = Color.argb(a.toInt(), 255, 255, 255)
                c.drawCircle(o, o, r, p)
                r += Rf * 0.0165f
                j++
            }
            p.color = Color.argb((0.14 * 255).toInt(), 255, 255, 255)
            p.strokeWidth = max(1.2f, Rf * 0.006f)
            c.drawCircle(o, o, Rf - p.strokeWidth / 2, p)
            // kilau kerucut
            val stops = floatArrayOf(0f, 0.02f, 0.07f, 0.5f, 0.53f, 0.58f, 1f)
            val al = floatArrayOf(0f, 0.2f, 0f, 0f, 0.1f, 0f, 0f)
            val cols = IntArray(7) { Color.argb((al[it] * 255).toInt(), 255, 255, 255) }
            val sw = SweepGradient(o, o, cols, stops)
            val mx = Matrix()
            mx.setRotate((-1.1 * 180.0 / Math.PI).toFloat(), o, o)
            sw.setLocalMatrix(mx)
            val fp = Paint(Paint.ANTI_ALIAS_FLAG)
            fp.shader = sw
            val ring = Path()
            ring.addCircle(o, o, Rf, Path.Direction.CW)
            ring.addCircle(o, o, rl, Path.Direction.CCW)
            c.drawPath(ring, fp)
            // label dari cover
            val lab = squareCrop(cover, max(2, (rl * 2).toInt()))
            val lp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val ls = BitmapShader(lab, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val lm = Matrix()
            lm.setTranslate(o - lab.width / 2f, o - lab.height / 2f)
            ls.setLocalMatrix(lm)
            lp.shader = ls
            c.drawCircle(o, o, rl, lp)
            val dp = Paint(Paint.ANTI_ALIAS_FLAG)
            dp.color = Color.argb((0.12 * 255).toInt(), 0, 0, 0)
            c.drawCircle(o, o, rl, dp)
            dp.color = Color.parseColor("#0a0a0a")
            c.drawCircle(o, o, Rf * 0.04f, dp)
            lab.recycle()
        }
        vinylTex = Gl.texture(bmp, true)
        bmp.recycle()
    }

    private fun buildDot() {
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE
        c.drawCircle(128f, 128f, 126f, p)
        dotTex = Gl.texture(bmp, true)
        bmp.recycle()
    }

    private fun makeText(text: String, mix: FontMix, size: Double): TextTex? {
        if (text.isEmpty()) return null
        val tw = mix.measure(text, size.toFloat()).toDouble()
        val pad = ceil(size * 0.2).toInt() + 2
        val bw = ceil(tw).toInt() + 2 * pad
        val bh = ceil(size * 1.6).toInt()
        val bmp = Bitmap.createBitmap(max(2, bw), max(2, bh), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        mix.draw(c, text, pad.toFloat(), (bh / 2.0 + 0.35 * size).toFloat(), size.toFloat(), Color.WHITE, null)
        val t = Gl.texture(bmp, true)
        bmp.recycle()
        return TextTex(t, bw, bh, pad, tw)
    }

    private fun buildTitle() {
        val zz = if (P.tsz > 0) P.tsz else 0.72
        titleTex = makeText(P.title, titleMix, 0.1 * Sm * zz)
        artistTex = makeText(P.artist, artistMix, 0.075 * Sm * zz)
    }

    private fun wrap(words: List<LWord>, size: Float, space: Double): List<WRow> {
        val out = ArrayList<WRow>()
        var cur = WRow(ArrayList(), 0.0)
        for (wi in words.indices) {
            val ww = lyricMix.measure(words[wi].w, size).toDouble()
            if (cur.ws.isNotEmpty() && cur.w + space + ww > lyMaxW) {
                out.add(cur)
                cur = WRow(ArrayList(), 0.0)
            }
            val x = if (cur.ws.isNotEmpty()) cur.w + space else 0.0
            cur.ws.add(WPos(wi, x, ww))
            cur.w = x + ww
        }
        if (cur.ws.isNotEmpty()) out.add(cur)
        return out
    }

    private fun buildLayout() {
        val F = lyFont
        val bF = F * 0.62
        val sp = lyricMix.measure(" ", F.toFloat()).toDouble()
        val bsp = lyricMix.measure(" ", bF.toFloat()).toDouble()
        lh = F * 1.26; gp = F * 0.7; bgF = bF; bgLh = bF * 1.26; bgGap = F * 0.16; romGap = F * 0.06
        for (ln0 in P.lines) {
            val r = wrap(ln0.words, F.toFloat(), sp)
            rows.add(r)
            // baris kecil (latin atau aksara asli) di bawah baris utama, tingginya ikut dihitung dalam blok baris utama
            val rom = ln0.roman?.let { val rr = wrap(it.words, bF.toFloat(), bsp); BgLay(rr, rr.size * bgLh) }
            romL.add(rom)
            mh.add(r.size * lh + if (rom != null) romGap + rom.bh else 0.0)
            val bl = ArrayList<BgLay>()
            val bs = ln0.bgs
            if (bs != null) for (b in bs) {
                val rr = wrap(b.words, bF.toFloat(), bsp)
                bl.add(BgLay(rr, rr.size * bgLh))
            }
            bgL.add(bl)
            bo.add(DoubleArray(bl.size))
            var tot = 0.0
            for (b in bl) tot += bgGap + b.bh
            bgTot.add(tot)
        }
    }

    // ---------- tekstur kata (lazy + cache) ----------

    private fun wordTex(key: Long, text: String, fontPx: Double): WordTex {
        val ex = wordCache[key]
        if (ex != null) { ex.last = frameNo; return ex }
        val tw = lyricMix.measure(text, fontPx.toFloat()).toDouble()
        val pad = ceil(fontPx * 0.5).toInt()
        val bw = max(2, ceil(tw).toInt() + 2 * pad)
        val bh = max(2, ceil(fontPx * 1.9).toInt())
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        lyricMix.draw(Canvas(bmp), text, pad.toFloat(), (bh / 2.0 + 0.35 * fontPx).toFloat(), fontPx.toFloat(), Color.WHITE, null)
        val w = WordTex(Gl.texture(bmp, true), bw, bh, pad, tw)
        bmp.recycle()
        w.last = frameNo
        wordCache[key] = w
        return w
    }

    private fun glowTex(wt: WordTex, text: String, fontPx: Double): Int {
        if (wt.glow != 0) return wt.glow
        val mask = BlurMaskFilter(max(1f, (fontPx * 0.28 * 0.55).toFloat()), BlurMaskFilter.Blur.NORMAL)
        val bmp = Bitmap.createBitmap(wt.bw, wt.bh, Bitmap.Config.ARGB_8888)
        lyricMix.draw(Canvas(bmp), text, wt.padX.toFloat(), (wt.bh / 2.0 + 0.35 * fontPx).toFloat(), fontPx.toFloat(), Color.WHITE, mask)
        wt.glow = Gl.texture(bmp, true)
        bmp.recycle()
        return wt.glow
    }

    private fun evict() {
        val it = wordCache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (frameNo - e.value.last > 30) {
                Gl.deleteTexture(e.value.tex)
                Gl.deleteTexture(e.value.glow)
                it.remove()
            }
        }
    }

    // ---------- gambar ----------

    private fun quad(
        tex: Int, cx: Double, cy: Double, w: Double, h: Double, rot: Double, mul: Double,
        lod: Float = 0f, dim: Float = 1f, sung: Float = 1f, pp: Float = 0f, mode: Float = 0f,
        spanX: Float = 0f, spanW: Float = 1f
    ) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform4f(uBox, cx.toFloat(), cy.toFloat(), (w / 2).toFloat(), (h / 2).toFloat())
        GLES30.glUniform1f(uRot, rot.toFloat())
        GLES30.glUniform1f(uMul, mul.toFloat())
        GLES30.glUniform1f(uLod, lod)
        GLES30.glUniform4f(uP, dim, sung, pp, mode)
        GLES30.glUniform2f(uSpan, spanX, spanW)
        GLES30.glUniform4f(uClip, clipX0, clipX1, clipFadeL, clipFadeR)
        GLES30.glUniform1f(uClipOn, if (clipOn) 1f else 0f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private var clipOn = false
    private var clipX0 = 0f
    private var clipX1 = 0f
    private var clipFadeL = 0f
    private var clipFadeR = 0f

    /**
     * Satu baris teks (judul/artis), dipusatkan di tengah gabungan cover + vinyl (hanya cover bila vinyl belum keluar).
     * Teks yang lebih lebar dari cover berjalan
     * seperti marquee pemutar musik: berhenti sejenak di awal, lalu terus ke kiri (tanpa mundur) sementara salinan
     * kedua masuk dari kanan; saat salinan kedua tiba di posisi awal, siklus mengulang mulus. Tepi memudar.
     * Kecepatan, jeda, dan jarak antar-salinan proporsional terhadap ukuran huruf, jadi sama di 1080p maupun 4K.
     */
    private fun textLine(
        t: TextTex, st: State, p: Double, X: Double, S: Double, sc: Double, xb: Double,
        cy: Double, alpha: Double, fontPx: Double, ts: Double
    ) {
        val tw = t.tw * sc
        val startIn = 0.015 * S   // jarak awal teks dari tepi kiri: sama dengan teks statis (sejajar dengan artis)
        val fadeW = 0.04 * S
        val vis = S - startIn - fadeW
        if (P.marquee && tw > vis) {
            // jendela selebar cover, berpusat di titik tengah yang sama dengan teks statis
            val wl = if (land) lerp(cx0 - S / 2, xb, p) else cx0 - S / 2
            val gap = 2.5 * fontPx
            val dist = tw + gap
            val spd = max(0.2, P.marqueeSpeed) * fontPx
            val pause = max(0.0, P.marqueePause)
            val travel = dist / spd
            val cyc = pause + travel
            val u = max(0.0, ts - TL.resetBefore(ts)) % cyc
            val f = if (u < pause) 0.0 else (u - pause) / travel
            val off = dist * (0.5 * f + 0.5 * sm(f))
            clipOn = true
            clipX0 = wl.toFloat()
            clipX1 = (wl + S).toFloat()
            // tepi kiri baru memudar setelah teks mulai bergeser; saat diam teks tetap penuh dan sejajar
            clipFadeL = (fadeW * clamp01(off / (0.03 * S))).toFloat()
            clipFadeR = fadeW.toFloat()
            val l1 = wl + startIn - off
            quad(t.tex, l1 - t.padX * sc + sc * t.bw / 2, cy, sc * t.bw, sc * t.bh, 0.0, st.ta * alpha)
            val l2 = l1 + dist
            if (l2 < wl + S) {
                quad(t.tex, l2 - t.padX * sc + sc * t.bw / 2, cy, sc * t.bw, sc * t.bh, 0.0, st.ta * alpha)
            }
            clipOn = false
        } else {
            val xl = lerp(cx0 - tw / 2, if (land) xb + 0.015 * S else W / 2 - tw / 2, p)
            quad(t.tex, xl - t.padX * sc + sc * t.bw / 2, cy, sc * t.bw, sc * t.bh, 0.0, st.ta * alpha)
        }
    }

    /** Lagu duet: ada baris bertanda penyanyi kedua (v2: / F:). Penyanyi 1 rata kiri, penyanyi 2 rata kanan. */
    private val duet: Boolean = P.lines.any { it.side == 1 }

    private fun rowX(side: Int, rowW: Double, left: Boolean): Double {
        if (duet) {
            return when (side) {
                1 -> lyMaxW - rowW
                2 -> (lyMaxW - rowW) / 2
                else -> 0.0
            }
        }
        return if (left) 0.0 else -rowW / 2
    }

    private var curTs = 0.0
    private var curFxm = 0

    /** Satu kata: sapuan highlight + (opsional) naik tipis dan glow saat dinyanyikan. */
    private fun word(
        key: Long, w: LWord, wdW: Double, x: Double, ry: Double, fpx: Double,
        dimA: Double, sungA: Double, flat: Boolean,
        tx: Double, ty: Double, sc: Double, alphaG: Double, lod: Float
    ) {
        val wt = wordTex(key, w.w, fpx)
        val span = wt.tw.toFloat() / wt.bw
        val spanX = wt.padX.toFloat() / wt.bw
        val left = tx + sc * x - sc * wt.padX
        val cxq = left + sc * wt.bw / 2
        val bw = sc * wt.bw
        val bh = sc * wt.bh
        val ts = curTs
        if (flat) {
            quad(wt.tex, cxq, ty + sc * ry, bw, bh, 0.0, alphaG, lod, 1f, sungA.toFloat(), 0f, 0f, spanX, span)
            return
        }
        val pp = clamp01((ts - w.s) / max(0.05, w.e - w.s))
        val fall = if (ts < w.e) 1.0 else 1 - sm((ts - w.e) / 0.4)
        if (curFxm == 0 || pp <= 0 || fall <= 0.003) {
            quad(wt.tex, cxq, ty + sc * ry, bw, bh, 0.0, alphaG, lod, dimA.toFloat(), sungA.toFloat(), pp.toFloat(), 1f, spanX, span)
            return
        }
        if (curFxm == 2) {
            letters(key, w, wdW, x, ry, fpx, dimA, sungA, pp, fall, tx, ty, sc, alphaG, lod)
            return
        }
        val L = fpx * 0.07
        val e = sm(pp * 5) * fall
        val cyq = ty + sc * (ry - L * e)
        if (P.glow && e > 0.003) {
            val g = glowTex(wt, w.w, fpx)
            quad(g, cxq, cyq, bw, bh, 0.0, alphaG * 0.55 * e, lod, 1f, sungA.toFloat(), 0f, 0f, spanX, span)
        }
        quad(wt.tex, cxq, cyq, bw, bh, 0.0, alphaG, lod, dimA.toFloat(), sungA.toFloat(), pp.toFloat(), 1f, spanX, span)
    }

    private val measureCache = HashMap<Int, Paint>()

    private fun mPaint(fpx: Double): Paint = measureCache.getOrPut(fpx.toFloat().toBits()) {
        Paint(Paint.ANTI_ALIAS_FLAG).also { it.typeface = lyricFace; it.textSize = fpx.toFloat() }
    }

    /**
     * Efek "Per huruf": tiap huruf punya tekstur sendiri dan naik berurutan mengikuti sapuan highlight.
     * Posisi huruf dihitung dari lebar awalan dikurangi lebar huruf itu, jadi kerning antar huruf tetap sama
     * dengan kata utuh (tidak ada huruf yang tiba-tiba menempel lalu lepas).
     */
    private fun letters(
        key: Long, w: LWord, wdW: Double, x: Double, ry: Double, fpx: Double,
        dimA: Double, sungA: Double, pp: Double, fall: Double,
        tx: Double, ty: Double, sc: Double, alphaG: Double, lod: Float
    ) {
        val fs = fpx.toFloat()
        val t = w.w
        val L = fpx * 0.07
        val f = 0.4
        var idx = 0
        var k = 0
        while (idx < t.length) {
            val end = idx + Character.charCount(t.codePointAt(idx))
            val ch = t.substring(idx, end)
            val wk = lyricMix.measure(ch, fs).toDouble()
            val xk = lyricMix.measure(t.substring(0, end), fs).toDouble() - wk
            val b = clamp01((pp * (1 + f) - (xk + wk / 2) / max(1.0, wdW)) / f)
            val e = sm(b) * fall
            val a = lerp(dimA, sungA, b).toFloat()
            val lt = wordTex((1L shl 60) or (key shl 8) or (min(k, 254) + 1).toLong(), ch, fpx)
            val cxq = tx + sc * (x + xk) - sc * lt.padX + sc * lt.bw / 2
            val cyq = ty + sc * (ry - L * e)
            if (P.glow && e > 0.003) {
                val g = glowTex(lt, ch, fpx)
                quad(g, cxq, cyq, sc * lt.bw, sc * lt.bh, 0.0, alphaG * 0.55 * e, lod, 1f, a, 0f, 0f, 0f, 1f)
            }
            quad(lt.tex, cxq, cyq, sc * lt.bw, sc * lt.bh, 0.0, alphaG, lod, 1f, a, 0f, 0f, 0f, 1f)
            idx = end
            k++
        }
    }

    fun draw(ts: Double, frame: Long): State {
        frameNo = frame
        curTs = ts
        val st = TL.stateAt(ts)
        val p = st.p
        val vo = st.vo
        val S = lerp(S0, S1, p)
        val gw0 = S0 * (1 + 0.46 * vs * vo)
        val gw1 = S1 * (1 + 0.46 * vs * vo)
        val xa = cx0 - gw0 / 2
        val xb = if (land) x1 else W / 2.0 - gw1 / 2
        val X = lerp(xa, xb, p)
        val CY = lerp(cy0, cy1, p)
        val sc = S / Sm

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(prog)
        GLES30.glUniform2f(uView, W.toFloat(), H.toFloat())
        GLES30.glUniform1i(uTex, 0)

        if (vo > 0.002) {
            val d = vinylSize * sc
            // pusat vinyl bergeser sehingga bagian yang menonjol dari cover = 0.46 * ukuran vinyl (proporsional)
            quad(vinylTex, X + S * (0.5 + (0.5 - 0.04 * vs) * vo), CY, d, d, TL.ang(ts), 1.0)
        }
        val cw = coverSize * sc
        quad(coverTex, X - coverMargin * sc + cw / 2, CY - S / 2 - coverMargin * sc + cw / 2, cw, cw, 0.0, 1.0)

        if (st.ta > 0.003) {
            val bottom = CY + S / 2
            val zz = if (P.tsz > 0) P.tsz else 0.72
            val tf = 0.1 * S * zz
            val af = 0.075 * S * zz
            val ty = bottom + 0.062 * S + tf * 0.85
            val ay = ty + tf * 0.5 + af * 0.5 + tf * 0.16
            val tt = titleTex
            if (tt != null) textLine(tt, st, p, X, S, sc, xb, ty, 0.96, tf, ts)
            val at = artistTex
            if (at != null) textLine(at, st, p, X, S, sc, xb, ay, 0.52, af, ts)
        }

        val lns = P.lines
        val n = lns.size
        if (n > 0 && st.la > 0.004) drawLyrics(ts, st, lns, n)

        if (st.g < 0.999) {
            GLES30.glUseProgram(solid)
            GLES30.glUniform4f(uC, 0f, 0f, 0f, (1 - st.g).toFloat())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }
        GLES30.glDisable(GLES30.GL_BLEND)
        evict()
        return st
    }

    private fun drawLyrics(ts: Double, st: State, lns: List<LLine>, n: Int) {
        val left = P.left
        val hs = P.hs
        val ctr = hs >= 2   // 2 = Baris tengah (satu baris utuh), 3 = Tengah + sapuan kata
        val fxm = if (hs == 2) 0 else P.fx
        curFxm = fxm
        val lx = if (duet || left) lyCx - lyMaxW / 2 else lyCx
        val CYA = if (hs == 1) lyTop + 0.5 * (lyCy - lyTop) else lyCy
        var acc = 0.0
        for (i in 0 until n) {
            var ext = 0.0
            val bs = lns[i].bgs
            if (bs != null) {
                for (k in bs.indices) {
                    val b = bs[k]
                    // bgAlways: backvokal tampil terus bersama baris induknya (ruangnya selalu tersedia, tanpa lompatan)
                    val o = if (P.bgAlways) 1.0 else sm((ts - (b.s - 0.15)) / 0.3) * (1 - sm((ts - (b.e + 0.08)) / 0.3))
                    bo[i][k] = o
                    ext += o * (bgGap + bgL[i][k].bh)
                }
            }
            val dd = if (i > 0) TL.dotAt[i] else null
            var dh = 0.0
            if (dd != null) dh = lyFont * 1.85 * sm((ts - dd.a) / 0.8) * (1 - sm((ts - (dd.b - 0.55)) / 0.5))
            dhArr[i] = dh
            acc += dh
            cs[i] = acc + mh[i] / 2
            acc += mh[i] + gp + ext
        }
        fun foc(i: Int): Double {
            var f = cs[0]
            for (j in 1 until n) {
                val w = TL.sw[j]
                if (ts < w.t) break
                var u = 1.0
                if (w.d > 0.1) {
                    if (ctr) {
                        val x = clamp01((ts - w.t - min(0.3, 0.022 * max(0, i - j))) / (w.d * 1.57))
                        u = (1 - exp(-5.5 * x)) / (1 - exp(-5.5))
                    } else {
                        val x = clamp01((ts - w.t - min(0.3, 0.035 * max(0, i - j))) / w.d)
                        u = 1 - (1 - x) * (1 - x) * (1 - x)
                    }
                }
                f += (cs[j] - cs[j - 1]) * u
            }
            return f
        }

        for (i in 0 until n) {
            val rws = rows[i]
            val yc = CYA + cs[i] - foc(i)
            val hh = mh[i] / 2
            if (yc + hh + bgTot[i] < lyTop - 0.05 * H || yc - hh > H) continue
            val m = sm((yc - lyTop) / (0.1 * H)) * sm((0.99 * H - yc) / (0.09 * H))
            if (m <= 0.003) continue
            val l = lns[i]
            val flat = hs == 2 || (P.flat && l.plain)
            var pf = 1.0
            var act = 0.0
            if (ctr) {
                val tn = if (i + 1 < n) TL.sw[i + 1].t else l.e + 0.05
                val td = if (TL.dotAt.containsKey(i + 1)) min(tn, l.e + 0.3) else tn
                act = min(sm((ts - TL.sw[i].t) / 0.3), if (ts < td) 1.0 else exp(-(ts - td) / 0.05))
                pf = if (ts < tn) 1.0 else 1 - sm((ts - tn) / 0.6)
                if (pf <= 0.003) continue
            } else {
                act = min(sm((ts - (l.s - 0.08)) / 0.2), 1 - sm((ts - (l.e + 0.05)) / 0.4))
            }
            val dk = abs(yc - CYA) / (H * 0.15)
            val blur = (1 - act) * min(if (hs == 1) 6.5 else 5.0, dk * (if (hs == 1) 1.9 else 1.5)) * H / 1080.0
            val scl = if (ctr) 1.0 else 0.94 + 0.06 * act
            val alphaG = st.la * m * pf
            val lod = if (blur > 0.4) max(0.0, ln(blur * 1.6) / ln(2.0)).toFloat() else 0f
            val dn = clamp01(abs(yc - CYA) / (H * 0.5))
            val base = 0.1 + 0.52 * (1 - dn).pow(1.6)
            val sA = lerp(base, 1.0, act)
            val dimL = lerp(base, 0.4, act)
            for (r in rws.indices) {
                val row = rws[r]
                val ry = -hh + (r + 0.5) * lh
                val rx = rowX(l.side, row.w, left)
                for (wd in row.ws) {
                    val key = (i.toLong() * 16 + 0) * 4096 + wd.i
                    word(key, l.words[wd.i], wd.w, rx + wd.x, ry, lyFont, dimL, sA, flat, lx, yc, scl, alphaG, lod)
                }
            }
            val rom = romL[i]
            val romLine = l.roman
            if (rom != null && romLine != null) {
                for (r in rom.rows.indices) {
                    val row = rom.rows[r]
                    val ry = -hh + rws.size * lh + romGap + (r + 0.5) * bgLh
                    val rx = rowX(l.side, row.w, left)
                    for (wd in row.ws) {
                        // slot 15 pada kunci cache dipakai khusus romanisasi
                        val key = (i.toLong() * 16 + 15) * 4096 + wd.i
                        word(key, romLine.words[wd.i], wd.w, rx + wd.x, ry, bgF, dimL, sA * 0.9, flat, lx, yc, scl, alphaG, lod)
                    }
                }
            }
            val bs = l.bgs
            if (bs != null) {
                var pe = 0.0
                for (k in bs.indices) {
                    val o = bo[i][k]
                    val bm = bgL[i][k]
                    val b = bs[k]
                    if (o > 0.01) {
                        val by = hh + pe + o * bgGap + o * bm.bh / 2
                        val bsc = if (ctr) 1.0 else 0.88 + 0.12 * o
                        val bflat = hs == 2 || (P.flat && b.plain)
                        val ty2 = yc + scl * by
                        val sc2 = scl * bsc
                        val ag = st.la * m * o * pf
                        // mode selalu tampil: terang mengikuti baris induk (redup bila jauh dari fokus), sedikit lebih redup dari vokal utama
                        val bgDim = if (P.bgAlways) dimL * 0.9 else 0.42
                        val bgSung = if (P.bgAlways) sA * 0.88 else 0.88
                        for (r in bm.rows.indices) {
                            val row = bm.rows[r]
                            val ry = (r + 0.5 - bm.rows.size / 2.0) * bgLh
                            val rx = rowX(l.side, row.w, left)
                            for (wd in row.ws) {
                                val key = (i.toLong() * 16 + (k + 1)) * 4096 + wd.i
                                word(key, b.words[wd.i], wd.w, rx + wd.x, ry, bgF, bgDim, bgSung, bflat, lx, ty2, sc2, ag, lod)
                            }
                        }
                    }
                    pe += o * (bgGap + bm.bh)
                }
            }
        }

        // titik tiga: penanda menunggu baris berikutnya saat jeda instrumen
        for (d in TL.dots) {
            if (ts < d.a || ts >= d.b) continue
            val yc = CYA + cs[d.i] - foc(d.i)
            val y = yc - mh[d.i] / 2 - (gp + (if (d.i > 0) dhArr[d.i] else lyFont * 1.85)) / 2
            val pn = if (d.pin != 0.0) d.pin else 0.5
            val pin = sm((ts - d.a) / pn)
            val pout = sm((d.b - ts) / 0.4)
            val al = min(pin, pout) * st.la
            if (al <= 0.003) continue
            val fp = clamp01((ts - d.a - pn) / max(0.3, d.b - d.a - pn - 0.6))
            val r0 = lyFont * 0.21
            val gap = lyFont * 0.58
            for (k in 0..2) {
                val f = clamp01(fp * 3 - k)
                val nextRight = duet && d.i < n && lns[d.i].side == 1
                val cx = if (nextRight) lyCx + lyMaxW / 2 - r0 - (2 - k) * gap
                    else if (left || duet) lx + r0 + k * gap
                    else lyCx + (k - 1) * gap
                quad(dotTex, cx, y, 2 * r0, 2 * r0, 0.0, al * lerp(0.3, 1.0, f))
            }
        }
    }

    fun release() {
        Gl.deleteTexture(coverTex); Gl.deleteTexture(vinylTex); Gl.deleteTexture(dotTex)
        titleTex?.let { Gl.deleteTexture(it.tex) }
        artistTex?.let { Gl.deleteTexture(it.tex) }
        for (w in wordCache.values) { Gl.deleteTexture(w.tex); Gl.deleteTexture(w.glow) }
        wordCache.clear()
    }
}
