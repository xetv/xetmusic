package com.xetmusic.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.Image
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
import java.nio.ByteOrder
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
    var bgAlways = false
    var roman = 0          // TTML: 0 = aksara asli, 1 = romanisasi saja, 2 = asli + latin kecil, 3 = latin + asli kecil
    var dots = true        // titik tiga saat jeda instrumen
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
    var vinylScale = 1.0
    var marquee = true
    var mqSpeed = 1.5
    var mqPause = 2.0
    var bgScale = 4        // latar dirender di 1/bgScale resolusi, lalu di-upscale + dither penuh
    var codecPref = 0      // 0 otomatis, 1 H.264, 2 HEVC
    var force = true       // coba encoder walau di atas batas fps resmi
    var bitrateMbps = 100
    var fontLyric: Uri? = null
    var fontTitle: Uri? = null
    var fontArtist: Uri? = null
    var fontAlt: Uri? = null   // font aksara non-Latin (Jepang/Tionghoa/Korea, dll.)
    var encoderPref = 0   // 0 otomatis (hardware lalu x264), 1 hardware saja, 2 x264 (CPU) saja
    var swPreset = 2      // 0 ultrafast .. 5 medium
    var crf = 16
    var swThreads = 0
    var inputMode = 0     // 0 otomatis (surface lalu buffer), 1 surface saja, 2 buffer saja
}

object RenderBus {
    @Volatile var running = false
    @Volatile var cancel = false
    @Volatile var percent = 0
    @Volatile var text = ""
    @Volatile var result: String? = null
    @Volatile var error: String? = null
    @Volatile var config: RenderConfig? = null
    @Volatile var resume = false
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

    fun supportsColor(p: Pick, colorFormat: Int): Boolean {
        return try {
            val ci = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == p.name }
            ci != null && ci.getCapabilitiesForType(p.mime).colorFormats.contains(colorFormat)
        } catch (ex: Exception) {
            false
        }
    }

    /** Uji langsung: buka tiap encoder hardware pada beberapa resolusi/fps dan catat mana yang benar-benar diterima chip. */
    fun probe(): String {
        val sb = StringBuilder()
        val tests = listOf(
            Triple(1920, 1080, 60), Triple(2560, 1440, 30), Triple(2560, 1440, 60),
            Triple(3840, 2160, 24), Triple(3840, 2160, 30), Triple(3840, 2160, 60), Triple(4096, 2160, 30)
        )
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            for (ci in encoders(mime)) {
                if (!ci.isHardwareAccelerated) continue
                sb.append(ci.name).append('\n')
                try {
                    val cc = ci.getCapabilitiesForType(mime)
                    val v = cc.videoCapabilities
                    sb.append("  lebar ").append(v.supportedWidths).append(", tinggi ").append(v.supportedHeights)
                        .append(", bitrate ").append(v.bitrateRange.upper / 1_000_000).append(" Mbps maks, instance maks ")
                        .append(cc.maxSupportedInstances).append('\n')
                } catch (ex: Exception) {
                    sb.append("  (info kemampuan tidak terbaca)\n")
                }
                for (t in tests) {
                    var res = "OK"
                    var codec: MediaCodec? = null
                    try {
                        val fmt = MediaFormat.createVideoFormat(mime, t.first, t.second)
                        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000)
                        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, t.third)
                        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        codec = MediaCodec.createByCodecName(ci.name)
                        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        val surf = codec.createInputSurface()
                        codec.start()
                        surf.release()
                    } catch (ex: Exception) {
                        res = "GAGAL: " + (ex.message ?: ex.javaClass.simpleName)
                    } finally {
                        try { codec?.stop() } catch (ignored: Exception) {}
                        try { codec?.release() } catch (ignored: Exception) {}
                    }
                    sb.append("  ").append(t.first).append('x').append(t.second).append('@').append(t.third)
                        .append(": ").append(res).append('\n')
                }
            }
        }
        if (sb.isEmpty()) sb.append("Tidak ada encoder hardware ditemukan.")
        return sb.toString()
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

private class EglCore(surface: Surface?) {
    private val dpy: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var ctx: EGLContext
    private var surf: EGLSurface

    init {
        val v = IntArray(2)
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw RuntimeException("EGL init gagal")
        val attrs = if (surface != null) intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            0x3142, 1,                        // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        ) else intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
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
        surf = if (surface != null) {
            EGL14.eglCreateWindowSurface(dpy, cfgs[0]!!, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } else {
            EGL14.eglCreatePbufferSurface(
                dpy, cfgs[0]!!, intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0
            )
        }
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
internal class Background(private val W: Int, private val H: Int, scale: Int) {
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

    fun release() {
        try {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            GLES30.glDeleteProgram(bgProg)
            GLES30.glDeleteProgram(compProg)
        } catch (ignored: Exception) {
        }
    }

    fun render(
        time: Double, speed: Double, colors: Array<FloatArray>, sat: Double, bri: Double,
        a0: Double, a1: Double, style: Int, src: Boolean, exp: Double, con: Double, vib: Double, target: Int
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

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target)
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

/** Target render RGBA8 penuh (untuk mode input buffer). */
private class Target(W: Int, H: Int) {
    var fbo = 0
    var tex = 0

    init {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, W, H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Framebuffer target ${W}x$H tidak bisa dibuat (memori GPU?)")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        fbo = f[0]
        tex = t[0]
    }
}

/** Konversi RGB -> NV12 di GPU lalu baca balik hanya 1,5 byte/piksel (bukan 4). */
private class Nv12(private val W: Int, private val H: Int) {
    private val yProg = Gl.program(Shaders.FULLSCREEN_VS, Shaders.Y_FS)
    private val uvProg = Gl.program(Shaders.FULLSCREEN_VS, Shaders.UV_FS)
    private val ySrc = GLES30.glGetUniformLocation(yProg, "uSrc")
    private val ySize = GLES30.glGetUniformLocation(yProg, "uSize")
    private val uSrc = GLES30.glGetUniformLocation(uvProg, "uSrc")
    private val uSize = GLES30.glGetUniformLocation(uvProg, "uSize")
    private var yFbo = 0
    private var uvFbo = 0

    init {
        yFbo = rt(W / 4, H)
        uvFbo = rt(W / 4, H / 2)
    }

    private fun rt(w: Int, h: Int): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Framebuffer konversi tidak bisa dibuat")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return f[0]
    }

    fun convert(srcTex: Int, yBuf: ByteBuffer, uvBuf: ByteBuffer) {
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, yFbo)
        GLES30.glViewport(0, 0, W / 4, H)
        GLES30.glUseProgram(yProg)
        GLES30.glUniform1i(ySrc, 0)
        GLES30.glUniform2i(ySize, W, H)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        yBuf.position(0)
        GLES30.glReadPixels(0, 0, W / 4, H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, yBuf)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, uvFbo)
        GLES30.glViewport(0, 0, W / 4, H / 2)
        GLES30.glUseProgram(uvProg)
        GLES30.glUniform1i(uSrc, 0)
        GLES30.glUniform2i(uSize, W, H)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        uvBuf.position(0)
        GLES30.glReadPixels(0, 0, W / 4, H / 2, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, uvBuf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }
}

/** Menulis baris-baris `src` (rapat) ke `dst` dengan stride tujuan tertentu mulai dari offset tertentu. */
private fun putRows(dst: ByteBuffer, dstOffset: Int, dstStride: Int, src: ByteBuffer, rowBytes: Int, rows: Int) {
    if (dstStride == rowBytes) {
        src.limit(rowBytes * rows)
        src.position(0)
        dst.position(dstOffset)
        dst.put(src)
    } else {
        for (r in 0 until rows) {
            src.limit(r * rowBytes + rowBytes)
            src.position(r * rowBytes)
            dst.position(dstOffset + r * dstStride)
            dst.put(src)
        }
    }
    src.clear()
}

/** Isi Image (COLOR_FormatYUV420Flexible) dari plane Y dan UV(NV12) hasil GPU. */
private fun fillFlex(img: Image, yBuf: ByteBuffer, uvArr: ByteArray, W: Int, H: Int) {
    val planes = img.planes
    putRows(planes[0].buffer, 0, planes[0].rowStride, yBuf, W, H)
    val up = planes[1]
    val vp = planes[2]
    val ub = up.buffer
    val vb = vp.buffer
    val cw = W / 2
    val ch = H / 2
    if (up.pixelStride == 2 && vp.pixelStride == 2 && ub.capacity() > 1) {
        // NV12 jika byte V tepat setelah byte U di memori yang sama
        val sU = ub.get(0)
        val sV = vb.get(0)
        ub.put(0, 0x11.toByte())
        vb.put(0, 0x22.toByte())
        val nv12 = ub.get(1) == 0x22.toByte()
        ub.put(0, sU)
        vb.put(0, sV)
        if (nv12) {
            val rs = up.rowStride
            for (r in 0 until ch - 1) {
                ub.position(r * rs)
                ub.put(uvArr, r * W, W)
            }
            val r = ch - 1
            for (cx in 0 until cw) {
                ub.put(r * rs + cx * 2, uvArr[r * W + cx * 2])
                vb.put(r * vp.rowStride + cx * 2, uvArr[r * W + cx * 2 + 1])
            }
            return
        }
    }
    for (r in 0 until ch) {
        for (cx in 0 until cw) {
            ub.put(r * up.rowStride + cx * up.pixelStride, uvArr[r * W + cx * 2])
            vb.put(r * vp.rowStride + cx * vp.pixelStride, uvArr[r * W + cx * 2 + 1])
        }
    }
}

/** Isi buffer NV12 semi-planar biasa dengan stride & slice-height yang dilaporkan encoder. */
private fun fillSemi(
    buf: ByteBuffer, yBuf: ByteBuffer, uvBuf: ByteBuffer, W: Int, H: Int, stride: Int, slice: Int
): Int {
    buf.clear()
    putRows(buf, 0, stride, yBuf, W, H)
    val base = stride * slice
    putRows(buf, base, stride, uvBuf, W, H / 2)
    return min(buf.capacity(), base + (H / 2) * stride)
}

class RenderEngine(private val ctx: Context, private val cfg: RenderConfig) {

    private fun status(pct: Int, text: String) {
        RenderBus.percent = pct
        RenderBus.text = text
    }

    private fun loadFont(uri: Uri?, tag: String): Typeface? {
        if (uri == null) return null
        return try {
            val f = File(ctx.cacheDir, "xet_font_$tag.ttf")
            ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            Typeface.createFromFile(f)
        } catch (ex: Exception) {
            null
        }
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
        p: CodecCheck.Pick, W: Int, H: Int, fps: Int, br: Int, extended: Boolean, levelMax: Boolean, colorFormat: Int
    ): MediaCodec {
        val fmt = MediaFormat.createVideoFormat(p.mime, W, H)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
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

    private class Opened(val codec: MediaCodec, val surface: Surface?, val pick: CodecCheck.Pick, val mode: Int)

    /**
     * Mode 0 = input surface (zero-copy), 1 = buffer YUV420 flexible, 2 = buffer NV12 semi-planar.
     * Banyak encoder Qualcomm menolak 4K lewat surface (error -12) tapi menerima lewat buffer.
     */
    private fun openEncoder(cands: List<CodecCheck.Pick>, W: Int, H: Int, fps: Int): Opened {
        val errs = StringBuilder()
        val modes = ArrayList<Pair<Int, Int>>()
        if (cfg.inputMode != 2) modes.add(Pair(0, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
        if (cfg.inputMode != 1) {
            modes.add(Pair(1, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible))
            modes.add(Pair(2, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar))
        }
        for (md in modes) {
            val mode = md.first
            val cf = md.second
            val label = if (mode == 0) "S" else if (mode == 1) "F" else "N"
            for (c in cands) {
                if (mode != 0 && !CodecCheck.supportsColor(c, cf)) {
                    errs.append(c.name).append(" [").append(label).append("]: format warna tidak didukung\n")
                    continue
                }
                val brWant = min((cfg.bitrateMbps * 1_000_000L), c.maxBitrate.toLong())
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
                        codec = configureEncoder(c, W, H, a.fps, a.br.toInt(), a.ext, a.level, cf)
                        val surf: Surface? = if (mode == 0) codec.createInputSurface() else null
                        codec.start()
                        RenderBus.text = "Encoder: ${c.name} [${if (mode == 0) "surface" else "buffer"}] " +
                            "(${a.fps} fps, ${a.br / 1_000_000} Mbps)"
                        return Opened(codec, surf, c, mode)
                    } catch (ex: Exception) {
                        errs.append(c.name).append(" [").append(label).append(' ').append(a.fps).append("fps ")
                            .append(a.br / 1_000_000).append("Mbps")
                            .append(if (a.ext) " ext" else "").append(if (a.level) " lvl" else "").append("]: ")
                            .append(ex.message ?: ex.javaClass.simpleName).append('\n')
                        try { codec?.release() } catch (ignored: Exception) {}
                    }
                }
            }
        }
        throw IllegalStateException("Semua encoder gagal untuk ${W}x$H $fps fps:\n$errs")
    }

    /** Menjalankan render penuh. Mengembalikan URI file hasil (di Movies/XetMusic). */
    fun run(resume: Boolean = false): String {
        val cancelled = { RenderBus.cancel }
        val fps = cfg.fps
        val n = ceil(cfg.dur * fps).toInt()
        var W = cfg.res
        var H = cfg.res
        val long = (Math.round(cfg.res * 16.0 / 9.0 / 2.0) * 2).toInt()
        if (cfg.ratio == 0) W = long else if (cfg.ratio == 1) H = long

        // lanjutkan render yang terputus (progres disimpan di files/xetjob oleh RenderJob)
        var startFrame = 0
        var resumeOff = 0L
        var savedF: RenderJob.Fmt? = null
        RenderJob.discardOut(ctx)
        if (resume) {
            val rc = RenderJob.cut(ctx, fps)
            val sf = RenderJob.loadFmt(ctx)
            if (rc.frame > 0 && sf != null && sf.w == W && sf.h == H && sf.fps == fps) {
                startFrame = minOf(rc.frame, n)
                resumeOff = rc.offset
                savedF = sf
            }
        }
        if (startFrame == 0) RenderJob.begin(ctx, cfg) else RenderJob.truncate(ctx, resumeOff)
        val sFmt: RenderJob.Fmt? = savedF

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
        val cands = if (cfg.encoderPref == 2) ArrayList<CodecCheck.Pick>() else CodecCheck.candidates(order, W, H, fps, cfg.force)

        // output (MediaStore → Movies/XetMusic)
        val base = (if (cfg.title.isNotBlank()) cfg.title else "xet").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "xet" }
        val values = ContentValues()
        values.put(MediaStore.Video.Media.DISPLAY_NAME, "${base}_${W}x${H}_${fps}fps_${System.currentTimeMillis() / 1000}.mp4")
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/XetMusic")
        values.put(MediaStore.Video.Media.IS_PENDING, 1)
        val outUri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak bisa membuat file hasil")
        RenderJob.saveOut(ctx, outUri.toString())
        val pfd = ctx.contentResolver.openFileDescriptor(outUri, "rw")
            ?: throw IllegalStateException("Tidak bisa membuka file hasil")

        var enc: MediaCodec? = null
        var inSurface: Surface? = null
        var egl: EglCore? = null
        var scene: Scene? = null
        var mux: MediaMuxer? = null
        var jw: RenderJob.Writer? = null
        var ok = false
        var x264h = 0L
        try {
            val m: MediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            val jwr: RenderJob.Writer? = try { RenderJob.Writer(ctx) } catch (ex: Exception) { null }
            jw = jwr
            var opTry: Opened? = null
            if (cfg.encoderPref != 2) {
                if (cands.isEmpty()) {
                    if (cfg.encoderPref == 1) throw IllegalStateException(CodecCheck.explain(W, H, fps))
                } else {
                    try {
                        opTry = openEncoder(cands, W, H, fps)
                    } catch (ex: IllegalStateException) {
                        if (cfg.encoderPref == 1) throw ex
                    }
                }
            }
            val op: Opened? = opTry
            val e: MediaCodec? = op?.codec
            enc = e
            inSurface = op?.surface
            val pick: CodecCheck.Pick? = op?.pick
            val mode = op?.mode ?: 3
            if (mode == 3) status(4, "Encoder hardware tidak sanggup ${W}x$H, memakai x264 (CPU)…")
            if (mode != 0 && (W % 4 != 0 || H % 2 != 0)) {
                throw IllegalStateException("Mode buffer butuh lebar kelipatan 4 dan tinggi genap (${W}x$H)")
            }
            val eglc = EglCore(op?.surface)
            egl = eglc

            val bg = Background(W, H, if (cfg.bgScale < 1) 1 else cfg.bgScale)
            if (cfg.full) {
                val lines = Lrc.shift(Lrc.parse(cfg.lrc), cfg.off, cfg.bgv, cfg.roman)
                val sp = SceneParams(
                    lines, cfg.start, cfg.start + cfg.dur, cfg.gap, cfg.title, cfg.artist, cfg.flatLines,
                    cfg.vrpm / 60.0, cfg.vout, cfg.fin, cfg.hold, cfg.tsz, cfg.lsz, cfg.glow, cfg.hs,
                    cfg.ending, cfg.left, cfg.fx,
                    loadFont(cfg.fontLyric, "l"), loadFont(cfg.fontTitle, "t"), loadFont(cfg.fontArtist, "a"),
                    cfg.vinylScale, cfg.marquee, cfg.mqSpeed, cfg.mqPause, cfg.bgAlways, cfg.dots,
                    loadFont(cfg.fontAlt, "x")
                )
                scene = Scene(W, H, cover, vinyl, sp)
            }
            cover.recycle()

            val tgt: Target? = if (mode != 0) Target(W, H) else null
            val nv: Nv12? = if (mode != 0) Nv12(W, H) else null
            val yBuf: ByteBuffer? = if (mode != 0) ByteBuffer.allocateDirect(W * H).order(ByteOrder.nativeOrder()) else null
            val uvBuf: ByteBuffer? = if (mode != 0) ByteBuffer.allocateDirect(W * H / 2).order(ByteOrder.nativeOrder()) else null
            val uvArr: ByteArray? = if (mode != 0) ByteArray(W * H / 2) else null
            var inStride = W
            var inSlice = H
            if (mode == 2) {
                val inf = e!!.inputFormat
                if (inf.containsKey("stride")) inStride = max(W, inf.getInteger("stride"))
                if (inf.containsKey("slice-height")) inSlice = max(H, inf.getInteger("slice-height"))
            }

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
                    val idx = e!!.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!eos) return
                        if (++spins > 3000) throw IllegalStateException("Encoder tidak merespons")
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = e!!.outputFormat
                        if (started) {
                            // render dilanjutkan: track sudah dibuat dari format tersimpan, pastikan encoder baru identik
                            if (sFmt == null) throw IllegalStateException("Format encoder berubah")
                            val c0 = if (of.containsKey("csd-0")) RenderJob.bytesOf(of.getByteBuffer("csd-0")) else null
                            if (c0 != null && !c0.contentEquals(sFmt.csd0)) {
                                throw IllegalStateException("Encoder sekarang menghasilkan format berbeda dari render sebelumnya, tidak bisa disambung. Buang render tersimpan lalu render ulang dari awal.")
                            }
                            continue
                        }
                        vTrack = m.addTrack(of)
                        if (aacF != null) aTrack = m.addTrack(aacF.format)
                        m.start()
                        started = true
                        try {
                            val c0 = if (of.containsKey("csd-0")) RenderJob.bytesOf(of.getByteBuffer("csd-0")) else null
                            val c1 = if (of.containsKey("csd-1")) RenderJob.bytesOf(of.getByteBuffer("csd-1")) else null
                            if (c0 != null) RenderJob.saveFmt(ctx, RenderJob.Fmt(pick?.mime ?: MediaFormat.MIMETYPE_VIDEO_AVC, W, H, fps, c0, c1))
                        } catch (ignored: Exception) {
                        }
                        continue
                    }
                    if (idx < 0) continue
                    val buf = e!!.getOutputBuffer(idx)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && started) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        flushAudio(info.presentationTimeUs)
                        if (jwr != null) {
                            try {
                                val dup = buf.duplicate()
                                val arr = ByteArray(info.size)
                                dup.get(arr)
                                jwr.write(info.presentationTimeUs, info.flags, arr)
                            } catch (ignored: Exception) {
                            }
                        }
                        m.writeSampleData(vTrack, buf, info)
                    }
                    e!!.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }

            val xOut: ByteBuffer? = if (mode == 3) ByteBuffer.allocateDirect(48 * 1024 * 1024) else null
            val xMeta = LongArray(2)
            if (mode == 3) {
                X264.ensure()
                val preset = arrayOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium")[cfg.swPreset.coerceIn(0, 5)]
                val threads = if (cfg.swThreads > 0) cfg.swThreads else min(8, Runtime.getRuntime().availableProcessors())
                x264h = X264.open(W, H, fps, preset, cfg.crf, cfg.bitrateMbps * 1000, threads)
                if (x264h == 0L) throw IllegalStateException("x264 gagal dibuka (${W}x$H)")
                val hb = ByteBuffer.allocateDirect(8192)
                val hm = LongArray(2)
                val hn = X264.headers(x264h, hb, hm)
                if (hn <= 0) throw IllegalStateException("x264: header SPS/PPS kosong")
                val sps = ByteArray(hm[0].toInt())
                val pps = ByteArray(hm[1].toInt())
                hb.position(0)
                hb.get(sps)
                hb.get(pps)
                if (sFmt != null) {
                    // render dilanjutkan: header x264 harus sama persis dengan yang tersimpan; track dibuat sebelum loop
                    val sc1 = sFmt.csd1
                    if (!sFmt.csd0.contentEquals(sps) || sc1 == null || !sc1.contentEquals(pps)) {
                        throw IllegalStateException("Encoder sekarang menghasilkan format berbeda dari render sebelumnya, tidak bisa disambung. Buang render tersimpan lalu render ulang dari awal.")
                    }
                } else {
                    val xf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H)
                    xf.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    xf.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    xf.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    vTrack = m.addTrack(xf)
                    if (aacF != null) aTrack = m.addTrack(aacF.format)
                    m.start()
                    started = true
                    try { RenderJob.saveFmt(ctx, RenderJob.Fmt(MediaFormat.MIMETYPE_VIDEO_AVC, W, H, fps, sps, pps)) } catch (ignored: Exception) {}
                }
            }

            fun writeX(sz: Int) {
                val ob = xOut!!
                ob.position(0)
                ob.limit(sz)
                val bi = MediaCodec.BufferInfo()
                val pts = xMeta[0] * 1_000_000L / fps
                bi.set(0, sz, pts, if (xMeta[1] == 1L) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                if (jwr != null) {
                    try {
                        val arr = ByteArray(sz)
                        ob.duplicate().get(arr)
                        jwr.write(pts, bi.flags, arr)
                    } catch (ignored: Exception) {
                    }
                }
                flushAudio(pts)
                m.writeSampleData(vTrack, ob, bi)
                ob.clear()
            }

            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val aud = DoubleArray(4)
            var ph = 0.0
            val dt = 1.0 / fps
            if (startFrame > 0 && sFmt != null) {
                status(4, "Melanjutkan render dari frame $startFrame…")
                // fase latar bersifat kumulatif, hitung ulang sampai titik lanjut (murah: hanya analisis audio)
                for (j in 0 until startFrame) {
                    audAt(feats, cfg.start + j * dt, cfg.sens, aud)
                    ph += dt * (1 + (aud[0] * 0.5 + aud[1] * 0.3 + aud[2] * 0.2) * 3)
                }
                if (!started) {
                    val vf = MediaFormat.createVideoFormat(sFmt.mime, W, H)
                    vf.setByteBuffer("csd-0", ByteBuffer.wrap(sFmt.csd0))
                    val sc1 = sFmt.csd1
                    if (sc1 != null) vf.setByteBuffer("csd-1", ByteBuffer.wrap(sc1))
                    vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    vTrack = m.addTrack(vf)
                    if (aacF != null) aTrack = m.addTrack(aacF.format)
                    m.start()
                    started = true
                }
                // tulis ulang sample yang sudah tersimpan ke file MP4 baru
                RenderJob.replay(ctx) { pts, fl, data ->
                    flushAudio(pts)
                    val bi = MediaCodec.BufferInfo()
                    bi.set(0, data.size, pts, if ((fl and 1) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    m.writeSampleData(vTrack, ByteBuffer.wrap(data), bi)
                }
            }
            val t0 = System.nanoTime()
            for (i in startFrame until n) {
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
                    aud[0], aud[1], cfg.style, cfg.mesh, cfg.exp, cfg.con, cfg.vib, tgt?.fbo ?: 0
                )
                scene?.draw(ts, i.toLong())
                if (mode == 0) {
                    eglc.setPts(i * 1_000_000_000L / fps)
                    eglc.swap()
                    drain(false)
                } else if (mode == 3) {
                    nv!!.convert(tgt!!.tex, yBuf!!, uvBuf!!)
                    val nb = X264.encode(x264h, yBuf, uvBuf, i.toLong(), xOut!!, xMeta)
                    if (nb < 0) throw IllegalStateException("x264 gagal meng-encode frame $i (kode $nb)")
                    if (nb > 0) writeX(nb)
                } else {
                    nv!!.convert(tgt!!.tex, yBuf!!, uvBuf!!)
                    uvBuf.position(0)
                    uvBuf.get(uvArr!!)
                    uvBuf.clear()
                    var idx = -1
                    var spins = 0
                    while (idx < 0) {
                        idx = e!!.dequeueInputBuffer(10_000)
                        if (idx < 0) {
                            drain(false)
                            if (cancelled()) throw CancelledException()
                            if (++spins > 6000) throw IllegalStateException("Encoder tidak menerima frame")
                        }
                    }
                    val size: Int
                    if (mode == 1) {
                        val img = e!!.getInputImage(idx) ?: throw IllegalStateException("getInputImage null")
                        fillFlex(img, yBuf, uvArr, W, H)
                        size = W * H * 3 / 2
                    } else {
                        size = fillSemi(e!!.getInputBuffer(idx)!!, yBuf, uvBuf, W, H, inStride, inSlice)
                    }
                    e!!.queueInputBuffer(idx, 0, size, i * 1_000_000L / fps, 0)
                    drain(false)
                }
                if ((i % 10) == 0 || i == n - 1) {
                    val el = (System.nanoTime() - t0) / 1e9
                    val rate = if (el > 0) (i + 1 - startFrame) / el else 0.0
                    val left = if (rate > 0) ((n - i - 1) / rate).toInt() else 0
                    val pct = 5 + ((i + 1) * 94L / n).toInt()
                    status(
                        min(99, pct),
                        "Frame ${i + 1}/$n · ${"%.1f".format(rate)} fps · sisa ±${left / 60}m ${left % 60}d · " +
                            "${W}x$H " + (if (pick == null) "x264 CPU" else (if (pick.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264") + " " + (if (pick.hw) "HW" else "SW"))
                    )
                }
            }
            status(99, "Menyelesaikan file…")
            if (mode == 3) {
                while (true) {
                    val nb = X264.flush(x264h, xOut!!, xMeta)
                    if (nb <= 0) break
                    writeX(nb)
                }
            } else if (mode == 0) {
                e!!.signalEndOfInputStream()
            } else {
                var idx = -1
                var spins = 0
                while (idx < 0) {
                    idx = e!!.dequeueInputBuffer(10_000)
                    if (idx < 0) {
                        drain(false)
                        if (++spins > 6000) throw IllegalStateException("Encoder tidak menerima akhir stream")
                    }
                }
                e!!.queueInputBuffer(idx, 0, 0, n * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            if (mode != 3) drain(true)
            flushAudio(Long.MAX_VALUE)
            m.stop()
            ok = true
        } finally {
            if (x264h != 0L) { try { X264.close(x264h) } catch (ignored: Throwable) {} }
            try { scene?.release() } catch (ignored: Exception) {}
            try { egl?.release() } catch (ignored: Exception) {}
            try { enc?.stop() } catch (ignored: Exception) {}
            try { enc?.release() } catch (ignored: Exception) {}
            try { inSurface?.release() } catch (ignored: Exception) {}
            try { jw?.close() } catch (ignored: Exception) {}
            try { mux?.release() } catch (ignored: Exception) {}
            try { pfd.close() } catch (ignored: Exception) {}
            if (ok) {
                val v = ContentValues()
                v.put(MediaStore.Video.Media.IS_PENDING, 0)
                ctx.contentResolver.update(outUri, v, null, null)
                try { RenderJob.saveOut(ctx, null); RenderJob.clear(ctx) } catch (ignored: Exception) {}
            } else {
                // file MP4 setengah jadi dibuang; progres di files/xetjob tetap ada supaya bisa dilanjutkan
                try { ctx.contentResolver.delete(outUri, null, null) } catch (ignored: Exception) {}
                try { RenderJob.saveOut(ctx, null) } catch (ignored: Exception) {}
            }
        }
        return outUri.toString()
    }
}
