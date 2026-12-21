package com.xetmusic.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class RenderConfig {
    lateinit var cover: Uri
    var audio: Uri? = null
    var lrc: String = ""
    var vinyl: Uri? = null
    var title = ""
    var artist = ""
    var ratio = 0          // 0 = 16:9, 1 = 9:16, 2 = 1:1
    var res = 1080
    var fps = 30
    var start = 0.0
    var dur = 10.0         // sudah termasuk ekor tambahan
    var speed = 1.0
    var sat = 1.0
    var bri = 0.0
    var exp = 0.0
    var con = 0.0
    var vib = 0.0
    var style = 0
    var mesh = true
    var musicMode = true
    var sens = 1.0
    var full = false
    var includeAudio = true
    var off = 0.0
    var gap = 6.0
    var flatLines = true   // true = highlight per baris, false = per kata (perkiraan)
    var bgv = true
    var ending = false
    var hs = 0
    var left = false
    var glow = false
    var fx = 1
    var vrpm = 18.0
    var vout = 4.0
    var fin = 3.0
    var hold = 0.0
    var lsz = 1.0
    var tsz = 0.72
    var bgScale = 4        // latar dirender di 1/bgScale resolusi, lalu di-upscale + dither penuh
    var codecPref = 0      // 0 otomatis, 1 H.264, 2 HEVC
    var force = true       // coba encoder walau di atas batas fps resmi
    var bitrateMbps = 100
}

object RenderBus {
    @Volatile var running = false
    @Volatile var cancel = false
    @Volatile var percent = 0
    @Volatile var text = ""
    @Volatile var result: String? = null
    @Volatile var error: String? = null
    @Volatile var config: RenderConfig? = null
}

object CodecCheck {
    class Pick(
        val name: String, val mime: String, val hw: Boolean, val maxBitrate: Int, val vbr: Boolean,
        val sizeOk: Boolean = true, val rateOk: Boolean = true, val maxFps: Int = 60, val mimeIdx: Int = 0
    )

    private fun encoders(mime: String): List<MediaCodecInfo> {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        return all.filter { ci -> ci.isEncoder && ci.supportedTypes.any { it.equals(mime, true) } }
            .sortedByDescending { it.isHardwareAccelerated }
    }

    fun find(mime: String, w: Int, h: Int, fps: Int): Pick? {
        for (ci in encoders(mime)) {
            try {
                val cc = ci.getCapabilitiesForType(mime)
                val v = cc.videoCapabilities
                if (v.isSizeSupported(w, h) && v.areSizeAndRateSupported(w, h, fps.toDouble())) {
                    val vbr = cc.encoderCapabilities.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    )
                    return Pick(ci.name, mime, ci.isHardwareAccelerated, v.bitrateRange.upper, vbr)
                }
            } catch (ignored: Exception) {
            }
        }
        return null
    }

    /** Daftar encoder kandidat, urut terbaik: hardware dulu, lalu yang resmi mendukung fps, lalu mime sesuai urutan. */
    fun candidates(mimes: List<String>, w: Int, h: Int, fps: Int, force: Boolean): List<Pick> {
        val out = ArrayList<Pick>()
        for ((mi, mime) in mimes.withIndex()) {
            for (ci in encoders(mime)) {
                try {
                    val cc = ci.getCapabilitiesForType(mime)
                    val v = cc.videoCapabilities
                    val sizeOk = v.isSizeSupported(w, h)
                    val rateOk = sizeOk && v.areSizeAndRateSupported(w, h, fps.toDouble())
                    if (!force && !rateOk) continue
                    val mf = try { v.getSupportedFrameRatesFor(w, h).upper.toInt() } catch (ex: Exception) { fps }
                    val vbr = cc.encoderCapabilities.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    )
                    out.add(Pick(ci.name, mime, ci.isHardwareAccelerated, v.bitrateRange.upper, vbr, sizeOk, rateOk, mf, mi))
                } catch (ignored: Exception) {
                }
            }
        }
        return out.sortedWith(compareBy({ !it.hw }, { !it.sizeOk }, { !it.rateOk }, { it.mimeIdx }))
    }

    /** Profil + level tertinggi (maks 5.2) yang diumumkan encoder; dipakai agar 4K60 tidak ditolak karena level default. */
    fun topProfileLevel(p: Pick): Pair<Int, Int>? {
        try {
            val ci = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == p.name }
                ?: return null
            val hevc = p.mime == MediaFormat.MIMETYPE_VIDEO_HEVC
            val wantProfile = if (hevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            val cap = if (hevc) MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
                else MediaCodecInfo.CodecProfileLevel.AVCLevel52
            var best = -1
            for (pl in ci.getCapabilitiesForType(p.mime).profileLevels) {
                if (pl.profile != wantProfile) continue
                if (hevc && (pl.level and 0x55555555) == 0) continue // hanya Main tier
                if (pl.level <= cap && pl.level > best) best = pl.level
            }
            return if (best >= 0) Pair(wantProfile, best) else null
        } catch (ex: Exception) {
            return null
        }
    }

    fun maxFps(mime: String, w: Int, h: Int): Int {
        var best = 0
        for (ci in encoders(mime)) {
            if (!ci.isHardwareAccelerated) continue
            try {
                val v = ci.getCapabilitiesForType(mime).videoCapabilities
                if (v.isSizeSupported(w, h)) best = max(best, v.getSupportedFrameRatesFor(w, h).upper.toInt())
            } catch (ignored: Exception) {
            }
        }
        return best
    }

    fun explain(w: Int, h: Int, fps: Int): String {
        val a = maxFps(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        val b = maxFps(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h)
        return "Encoder hardware perangkat ini tidak mendukung ${w}x$h pada $fps fps. " +
            "Maksimum: H.264 ${if (a > 0) "$a fps" else "tidak didukung"}, " +
            "HEVC ${if (b > 0) "$b fps" else "tidak didukung"}. Turunkan FPS atau resolusi."
    }

    fun report(): String {
        val sb = StringBuilder()
        val sizes = listOf("1080p" to (1920 to 1080), "2K" to (2560 to 1440), "4K" to (3840 to 2160))
        for ((label, mime) in listOf("H.264" to MediaFormat.MIMETYPE_VIDEO_AVC, "HEVC" to MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            sb.append(label).append('\n')
            for ((sl, wh) in sizes) {
                val f = maxFps(mime, wh.first, wh.second)
                sb.append("  ").append(sl).append(": ")
                sb.append(if (f > 0) "hingga $f fps (hardware)" else "tidak didukung hardware").append('\n')
            }
        }
        sb.append("\nEncoder untuk 4K 60fps:\n")
        val c = candidates(listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC), 3840, 2160, 60, true)
        if (c.isEmpty()) sb.append("  (tidak ada encoder yang menerima 3840x2160)\n")
        for (p in c) {
            sb.append("  ").append(p.name).append(if (p.hw) " [HW]" else " [SW]")
                .append(" resmi 4K60: ").append(if (p.rateOk) "ya" else "tidak (maks ${p.maxFps} fps)")
                .append(", maks ${p.maxBitrate / 1_000_000} Mbps\n")
        }
        return sb.toString()
    }
}

private class EglCore(surface: Surface) {
    private val dpy: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var ctx: EGLContext
    private var surf: EGLSurface

    init {
        val v = IntArray(2)
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw RuntimeException("EGL init gagal")
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            0x3142, 1,                        // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, num, 0) || num[0] <= 0 || cfgs[0] == null) {
            throw RuntimeException("Perangkat tidak mendukung OpenGL ES 3 untuk encoder")
        }
        ctx = EGL14.eglCreateContext(
            dpy, cfgs[0]!!, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0]!!, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw RuntimeException("eglMakeCurrent gagal")
    }

    fun setPts(ns: Long) { EGLExt.eglPresentationTimeANDROID(dpy, surf, ns) }
    fun swap() { EGL14.eglSwapBuffers(dpy, surf) }
    fun release() {
        try {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, surf)
            EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(dpy)
        } catch (ignored: Exception) {
        }
    }
}

/** Latar: shader dirender di resolusi rendah (half-float), lalu di-upscale bilinear + dither di resolusi penuh. */
private class Background(private val W: Int, private val H: Int, scale: Int) {
    private val bgProg = Gl.program(Shaders.FULLSCREEN_VS, Shaders.BG_FS)
    private val compProg = Gl.program(Shaders.FULLSCREEN_VS, Shaders.COMP_FS)
    private val fw = max(16, ceil(W.toDouble() / scale).toInt())
    private val fh = max(16, ceil(H.toDouble() / scale).toInt())
    private var fbo = 0
    private var tex = 0
    private val flat = FloatArray(15)

    private val uRes = GLES30.glGetUniformLocation(bgProg, "uResolution")
    private val uTime = GLES30.glGetUniformLocation(bgProg, "uTime")
    private val uSpeed = GLES30.glGetUniformLocation(bgProg, "uSpeed")
    private val uSat = GLES30.glGetUniformLocation(bgProg, "uSat")
    private val uBri = GLES30.glGetUniformLocation(bgProg, "uBri")
    private val uColors = GLES30.glGetUniformLocation(bgProg, "uColors")
    private val uAud = GLES30.glGetUniformLocation(bgProg, "uAud")
    private val uStyle = GLES30.glGetUniformLocation(bgProg, "uStyle")
    private val uSrc = GLES30.glGetUniformLocation(bgProg, "uSrc")
    private val uAdj = GLES30.glGetUniformLocation(bgProg, "uAdj")
    private val cBg = GLES30.glGetUniformLocation(compProg, "uBg")
    private val cRes = GLES30.glGetUniformLocation(compProg, "uRes")
    private val cTime = GLES30.glGetUniformLocation(compProg, "uTime")

    init {
        if (!makeFbo(true)) {
            if (!makeFbo(false)) throw RuntimeException("Framebuffer latar tidak bisa dibuat")
        }
        GLES30.glDisable(GLES30.GL_DITHER)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun makeFbo(half: Boolean): Boolean {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        if (half) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, fw, fh, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        } else {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, fw, fh, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
        val ok = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (ok) {
            fbo = f[0]; tex = t[0]
        } else {
            GLES30.glDeleteFramebuffers(1, f, 0)
            GLES30.glDeleteTextures(1, t, 0)
        }
        return ok
    }

    fun render(
        time: Double, speed: Double, colors: Array<FloatArray>, sat: Double, bri: Double,
        a0: Double, a1: Double, style: Int, src: Boolean, exp: Double, con: Double, vib: Double
    ) {
        for (i in 0 until 5) for (k in 0 until 3) flat[i * 3 + k] = colors[i][k]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, fw, fh)
        GLES30.glUseProgram(bgProg)
        GLES30.glUniform2f(uRes, fw.toFloat(), fh.toFloat())
        GLES30.glUniform1f(uTime, time.toFloat())
        GLES30.glUniform1f(uSpeed, speed.toFloat())
        GLES30.glUniform1f(uSat, sat.toFloat())
        GLES30.glUniform1f(uBri, bri.toFloat())
        GLES30.glUniform3fv(uColors, 5, flat, 0)
        GLES30.glUniform2f(uAud, a0.toFloat(), a1.toFloat())
        GLES30.glUniform1f(uStyle, style.toFloat())
        GLES30.glUniform1f(uSrc, if (src) 1f else 0f)
        GLES30.glUniform3f(uAdj, exp.toFloat(), con.toFloat(), vib.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, W, H)
        GLES30.glUseProgram(compProg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(cBg, 0)
        GLES30.glUniform2f(cRes, W.toFloat(), H.toFloat())
        GLES30.glUniform1f(cTime, time.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }
}

class RenderEngine(private val ctx: Context, private val cfg: RenderConfig) {

    private fun status(pct: Int, text: String) {
        RenderBus.percent = pct
        RenderBus.text = text
    }

    private fun decodeBitmap(uri: Uri, target: Int): Bitmap {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
        var ss = 1
        while (min(o.outWidth, o.outHeight) / (ss * 2) >= target) ss *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = ss
        o2.inPreferredConfig = Bitmap.Config.ARGB_8888
        return ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o2) }
            ?: throw IllegalStateException("Gambar tidak bisa dibaca")
    }

    private fun configureEncoder(
        p: CodecCheck.Pick, W: Int, H: Int, fps: Int, br: Int, extended: Boolean, levelMax: Boolean
    ): MediaCodec {
        val fmt = MediaFormat.createVideoFormat(p.mime, W, H)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, br)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        if (extended) {
            if (p.vbr) fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            // batas quantiser kasar agar encoder yang salah hitung budget tetap memakai bitrate (Android 12+)
            if (Build.VERSION.SDK_INT >= 31) fmt.setInteger("video-qp-max", 40)
        }
        if (levelMax) {
            val pl = CodecCheck.topProfileLevel(p)
            if (pl != null) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, pl.first)
                fmt.setInteger(MediaFormat.KEY_LEVEL, pl.second)
            }
        }
        val enc = MediaCodec.createByCodecName(p.name)
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            try { enc.release() } catch (ignored: Exception) {}
            throw e
        }
        return enc
    }

    private class Att(val fps: Int, val ext: Boolean, val level: Boolean, val br: Long)

    private class Opened(val codec: MediaCodec, val surface: Surface, val pick: CodecCheck.Pick)

    /** Coba kandidat satu per satu (hardware dulu); tiap kandidat dicoba dengan beberapa variasi konfigurasi. */
    private fun openEncoder(cands: List<CodecCheck.Pick>, W: Int, H: Int, fps: Int): Opened {
        val errs = StringBuilder()
        for (c in cands) {
            val brWant = min((cfg.bitrateMbps * 1_000_000L), c.maxBitrate.toLong())
            // urutan seperti CapCraft: sesuai permintaan -> level tertinggi -> tanpa kunci ekstra ->
            // deklarasi 30 fps (waktu frame tetap 60 fps) dengan bitrate makin kecil
            val attempts = ArrayList<Att>()
            attempts.add(Att(fps, true, false, brWant))
            attempts.add(Att(fps, true, true, brWant))
            attempts.add(Att(fps, false, false, brWant))
            if (fps > 30) {
                attempts.add(Att(30, false, false, brWant))
                attempts.add(Att(30, false, true, brWant))
                attempts.add(Att(30, false, false, min(brWant, 50_000_000L)))
                attempts.add(Att(30, false, false, min(brWant, 32_000_000L)))
            }
            for (a in attempts) {
                var codec: MediaCodec? = null
                try {
                    codec = configureEncoder(c, W, H, a.fps, a.br.toInt(), a.ext, a.level)
                    val surf = codec.createInputSurface()
                    codec.start()
                    RenderBus.text = "Encoder: ${c.name} (${a.fps} fps, ${a.br / 1_000_000} Mbps)"
                    return Opened(codec, surf, c)
                } catch (ex: Exception) {
                    errs.append(c.name).append(" [").append(a.fps).append("fps ")
                        .append(a.br / 1_000_000).append("Mbps")
                        .append(if (a.ext) " ext" else "").append(if (a.level) " lvl" else "").append("]: ")
                        .append(ex.message ?: ex.javaClass.simpleName).append('\n')
                    try { codec?.release() } catch (ignored: Exception) {}
                }
            }
        }
        throw IllegalStateException("Semua encoder gagal untuk ${W}x$H $fps fps:\n$errs")
    }

    /** Menjalankan render penuh. Mengembalikan URI file hasil (di Movies/XetMusic). */
    fun run(): String {
        val cancelled = { RenderBus.cancel }
        val fps = cfg.fps
        val n = ceil(cfg.dur * fps).toInt()
        var W = cfg.res
        var H = cfg.res
        val long = (Math.round(cfg.res * 16.0 / 9.0 / 2.0) * 2).toInt()
        if (cfg.ratio == 0) W = long else if (cfg.ratio == 1) H = long

        status(0, "Membaca cover…")
        val cover = decodeBitmap(cfg.cover, 1600)
        val colors = Palette.extract(cover)
        val vinyl: Bitmap? = try { cfg.vinyl?.let { decodeBitmap(it, 1200) } } catch (ignored: Exception) { null }

        var dec: Decoded? = null
        var aac: AacResult? = null
        val au = cfg.audio
        val pcmFile = File(ctx.cacheDir, "xet_pcm.tmp")
        if (au != null && (cfg.musicMode || cfg.includeAudio)) {
            status(1, "Menganalisis lagu…")
            val d = AudioPipeline.decode(ctx, au, cfg.start, cfg.dur, pcmFile, cancelled)
            dec = d
            if (cfg.includeAudio) {
                status(3, "Menyandi audio…")
                aac = AudioPipeline.encodeAac(d, cancelled)
            }
        }
        pcmFile.delete()
        val feats: FloatArray? = if (cfg.musicMode) dec?.features else null

        // pilih encoder
        val order = when (cfg.codecPref) {
            1 -> listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
            2 -> listOf(MediaFormat.MIMETYPE_VIDEO_HEVC)
            else -> listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        }
        val cands = CodecCheck.candidates(order, W, H, fps, cfg.force)
        if (cands.isEmpty()) throw IllegalStateException(CodecCheck.explain(W, H, fps))

        // output (MediaStore → Movies/XetMusic)
        val base = (if (cfg.title.isNotBlank()) cfg.title else "xet").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "xet" }
        val values = ContentValues()
        values.put(MediaStore.Video.Media.DISPLAY_NAME, "${base}_${W}x${H}_${fps}fps_${System.currentTimeMillis() / 1000}.mp4")
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/XetMusic")
        values.put(MediaStore.Video.Media.IS_PENDING, 1)
        val outUri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak bisa membuat file hasil")
        val pfd = ctx.contentResolver.openFileDescriptor(outUri, "rw")
            ?: throw IllegalStateException("Tidak bisa membuka file hasil")

        var enc: MediaCodec? = null
        var inSurface: Surface? = null
        var egl: EglCore? = null
        var scene: Scene? = null
        var mux: MediaMuxer? = null
        var ok = false
        try {
            val m: MediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            val op = openEncoder(cands, W, H, fps)
            val e: MediaCodec = op.codec
            enc = e
            val surface: Surface = op.surface
            inSurface = surface
            val pick: CodecCheck.Pick = op.pick
            val eglc = EglCore(surface)
            egl = eglc

            val bg = Background(W, H, if (cfg.bgScale < 1) 1 else cfg.bgScale)
            if (cfg.full) {
                val lines = Lrc.shift(Lrc.parse(cfg.lrc), cfg.off, cfg.bgv)
                val sp = SceneParams(
                    lines, cfg.start, cfg.start + cfg.dur, cfg.gap, cfg.title, cfg.artist, cfg.flatLines,
                    cfg.vrpm / 60.0, cfg.vout, cfg.fin, cfg.hold, cfg.tsz, cfg.lsz, cfg.glow, cfg.hs,
                    cfg.ending, cfg.left, cfg.fx
                )
                scene = Scene(W, H, cover, vinyl, sp)
            }
            cover.recycle()

            val info = MediaCodec.BufferInfo()
            var vTrack = -1
            var aTrack = -1
            var started = false
            var ai = 0
            val aacF: AacResult? = aac

            fun flushAudio(upTo: Long) {
                val a = aacF ?: return
                while (ai < a.chunks.size && a.chunks[ai].pts <= upTo) {
                    val c = a.chunks[ai++]
                    val bi = MediaCodec.BufferInfo()
                    bi.set(0, c.data.size, c.pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    m.writeSampleData(aTrack, ByteBuffer.wrap(c.data), bi)
                }
            }

            fun drain(eos: Boolean) {
                var spins = 0
                while (true) {
                    val idx = e.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!eos) return
                        if (++spins > 3000) throw IllegalStateException("Encoder tidak merespons")
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (started) throw IllegalStateException("Format encoder berubah")
                        vTrack = m.addTrack(e.outputFormat)
                        if (aacF != null) aTrack = m.addTrack(aacF.format)
                        m.start()
                        started = true
                        continue
                    }
                    if (idx < 0) continue
                    val buf = e.getOutputBuffer(idx)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && started) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        flushAudio(info.presentationTimeUs)
                        m.writeSampleData(vTrack, buf, info)
                    }
                    e.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }

            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val aud = DoubleArray(4)
            var ph = 0.0
            val dt = 1.0 / fps
            val t0 = System.nanoTime()
            for (i in 0 until n) {
                if ((i and 15) == 0) {
                    if (cancelled()) throw CancelledException()
                    while (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                        status(RenderBus.percent, "Perangkat terlalu panas, jeda sebentar…")
                        Thread.sleep(3000)
                        if (cancelled()) throw CancelledException()
                    }
                }
                val ts = cfg.start + i * dt
                audAt(feats, ts, cfg.sens, aud)
                ph += dt * (1 + (aud[0] * 0.5 + aud[1] * 0.3 + aud[2] * 0.2) * 3)
                bg.render(
                    ph, cfg.speed, colors, cfg.sat * (1 + aud[2] * 0.5), cfg.bri + aud[3] * 0.12,
                    aud[0], aud[1], cfg.style, cfg.mesh, cfg.exp, cfg.con, cfg.vib
                )
                scene?.draw(ts, i.toLong())
                eglc.setPts(i * 1_000_000_000L / fps)
                eglc.swap()
                drain(false)
                if ((i % 10) == 0 || i == n - 1) {
                    val el = (System.nanoTime() - t0) / 1e9
                    val rate = if (el > 0) (i + 1) / el else 0.0
                    val left = if (rate > 0) ((n - i - 1) / rate).toInt() else 0
                    val pct = 5 + ((i + 1) * 94L / n).toInt()
                    status(
                        min(99, pct),
                        "Frame ${i + 1}/$n · ${"%.1f".format(rate)} fps · sisa ±${left / 60}m ${left % 60}d · " +
                            "${W}x$H ${if (pick.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264"} ${if (pick.hw) "HW" else "SW"}"
                    )
                }
            }
            status(99, "Menyelesaikan file…")
            e.signalEndOfInputStream()
            drain(true)
            flushAudio(Long.MAX_VALUE)
            m.stop()
            ok = true
        } finally {
            try { scene?.release() } catch (ignored: Exception) {}
            try { egl?.release() } catch (ignored: Exception) {}
            try { enc?.stop() } catch (ignored: Exception) {}
            try { enc?.release() } catch (ignored: Exception) {}
            try { inSurface?.release() } catch (ignored: Exception) {}
            try { mux?.release() } catch (ignored: Exception) {}
            try { pfd.close() } catch (ignored: Exception) {}
            if (ok) {
                val v = ContentValues()
                v.put(MediaStore.Video.Media.IS_PENDING, 0)
                ctx.contentResolver.update(outUri, v, null, null)
            } else {
                try { ctx.contentResolver.delete(outUri, null, null) } catch (ignored: Exception) {}
            }
        }
        return outUri.toString()
    }
}
