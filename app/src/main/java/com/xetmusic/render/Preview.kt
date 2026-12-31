package com.xetmusic.render

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.content.pm.ActivityInfo
import android.net.Uri
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Semua data yang dibutuhkan preview; dibuat di thread latar, dipakai di thread GL. */
class PreviewData(
    val cfg: RenderConfig, val cover: Bitmap, val vinyl: Bitmap?, val colors: Array<FloatArray>,
    val lines: List<LLine>, val feats: FloatArray?, val phTable: DoubleArray,
    val t0: Double, val t1: Double, val pw: Int, val ph: Int,
    val lyric: Typeface?, val title: Typeface?, val artist: Typeface?, val alt: Typeface? = null
)

private class PreviewRenderer : GLSurfaceView.Renderer {
    @Volatile var pending: PreviewData? = null
    @Volatile var timeProvider: (() -> Double)? = null
    @Volatile var error: String? = null
    private var data: PreviewData? = null
    private var bg: Background? = null
    private var scene: Scene? = null
    private var sw = 0
    private var sh = 0
    private var needBuild = false
    private var frame = 0L
    private val aud = DoubleArray(4)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // konteks baru: objek GL lama sudah tidak valid
        bg = null
        scene = null
        needBuild = data != null
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        sw = w
        sh = h
        needBuild = data != null
    }

    private fun rebuild(d: PreviewData) {
        try {
            scene?.release()
            bg?.release()
        } catch (ignored: Exception) {
        }
        scene = null
        bg = null
        try {
            val c = d.cfg
            bg = Background(d.pw, d.ph, 2)
            if (c.full) {
                val sp = SceneParams(
                    d.lines, d.t0, d.t1, c.gap, c.title, c.artist, c.flatLines,
                    c.vrpm / 60.0, c.vout, c.fin, c.hold, c.tsz, c.lsz, c.glow, c.hs,
                    c.ending, c.left, c.fx, d.lyric, d.title, d.artist, c.vinylScale,
                    c.marquee, c.mqSpeed, c.mqPause, c.bgAlways, c.dots, d.alt
                )
                scene = Scene(d.pw, d.ph, d.cover, d.vinyl, sp)
            }
            error = null
        } catch (t: Throwable) {
            error = t.javaClass.simpleName + ": " + (t.message ?: "")
        }
    }

    private fun phAt(d: PreviewData, t: Double): Double {
        val tab = d.phTable
        if (tab.size < 2) return 0.0
        val x = max(0.0, (t - d.t0) * 60.0)
        val i = min(tab.size - 2, floor(x).toInt())
        val f = min(1.0, x - i)
        return tab[i] + (tab[i + 1] - tab[i]) * f
    }

    override fun onDrawFrame(gl: GL10?) {
        val pend = pending
        if (pend != null) {
            pending = null
            data = pend
            needBuild = true
        }
        val d = data
        if (d == null || sw != d.pw || sh != d.ph) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        if (needBuild) {
            rebuild(d)
            needBuild = false
        }
        val b = bg ?: run {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        val c = d.cfg
        val t = (timeProvider?.invoke() ?: d.t0).coerceIn(d.t0, d.t1)
        audAt(d.feats, t, c.sens, aud)
        b.render(
            phAt(d, t), c.speed, d.colors, c.sat * (1 + aud[2] * 0.5), c.bri + aud[3] * 0.12,
            aud[0], aud[1], c.style, c.mesh, c.exp, c.con, c.vib, 0
        )
        try {
            scene?.draw(t, frame++)
        } catch (ex: Throwable) {
            error = ex.javaClass.simpleName + ": " + (ex.message ?: "")
        }
    }
}

class PreviewView(ctx: Context) : GLSurfaceView(ctx) {
    private val rnd = PreviewRenderer()

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(rnd)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setTimeProvider(p: () -> Double) {
        rnd.timeProvider = p
    }

    fun glError(): String? = rnd.error

    fun load(d: PreviewData) {
        rnd.pending = d
        holder.setFixedSize(d.pw, d.ph)
        requestRender()
    }
}

private fun decodeBmp(ctx: Context, uri: Uri, target: Int): Bitmap {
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

private fun loadFontFile(ctx: Context, uri: Uri?, tag: String): Typeface? {
    if (uri == null) return null
    return try {
        val f = File(ctx.cacheDir, "xet_pv_font_$tag.ttf")
        ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        Typeface.createFromFile(f)
    } catch (ex: Exception) {
        null
    }
}

/** Panel preview: tampilan GL kecil + play/pause + penggeser waktu + audio. Tidak dipakai saat render berjalan. */
class PreviewController(
    private val act: Activity,
    private val buildConfig: () -> RenderConfig?,
    private val quality: () -> Int
) {
    val panel = LinearLayout(act)
    private val row = LinearLayout(act)
    private val btnFs = Button(act)
    private val fsRoot = FrameLayout(act)
    private var fullscreen = false
    private var inlineLp: FrameLayout.LayoutParams? = null
    val isFullscreen: Boolean get() = fullscreen
    private val hideCtl = Runnable { if (fullscreen) row.visibility = View.GONE }
    private val box = FrameLayout(act)
    private val view = PreviewView(act)
    private val btnPlay = Button(act)
    private val seek = SeekBar(act)
    private val timeTv = TextView(act)
    private val infoTv = TextView(act)
    private val handler = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()

    private var gen = 0
    private var data: PreviewData? = null
    private var mp: MediaPlayer? = null
    private var mpUri: Uri? = null
    private var playing = false
    private var ended = false
    private var clockT = 0.0
    private var clockNs = 0L
    private var dragging = false
    var active = false
        private set

    // cache agar penyegaran cepat
    private var coverKey: Uri? = null
    private var coverBmp: Bitmap? = null
    private var vinylKey: Uri? = null
    private var vinylBmp: Bitmap? = null
    private var featKey: Uri? = null
    private var feats: FloatArray? = null

    private val refreshRun = Runnable { refreshNow() }
    private val uiTick = object : Runnable {
        override fun run() {
            if (!active) return
            val d = data
            if (d != null) {
                val t = curT().coerceIn(d.t0, d.t1)
                if (!dragging) seek.progress = ((t - d.t0) * 10).toInt()
                timeTv.text = fmt(t - d.t0) + " / " + fmt(d.t1 - d.t0)
                val e = view.glError()
                if (e != null) infoTv.text = "Preview error: $e"
            }
            handler.postDelayed(this, 100)
        }
    }

    init {
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(Color.BLACK)
        box.setBackgroundColor(Color.BLACK)
        box.addView(view, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        panel.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        btnPlay.text = "▶"
        btnPlay.minWidth = 0
        btnPlay.minimumWidth = 0
        btnPlay.setOnClickListener {
            if (playing) pause() else play()
            showControls()
        }
        val btnRef = Button(act)
        btnRef.text = "⟳"
        btnRef.minWidth = 0
        btnRef.minimumWidth = 0
        btnRef.setOnClickListener { refreshNow() }
        timeTv.text = "0:00 / 0:00"
        timeTv.setPadding(8, 0, 8, 0)
        row.addView(btnPlay)
        row.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(timeTv)
        btnFs.text = "⛶"
        btnFs.minWidth = 0
        btnFs.minimumWidth = 0
        btnFs.setOnClickListener { if (fullscreen) exitFullscreen() else enterFullscreen() }
        row.addView(btnRef)
        row.addView(btnFs)
        panel.addView(row)
        fsRoot.setBackgroundColor(Color.BLACK)
        fsRoot.setOnClickListener { if (row.visibility == View.VISIBLE) row.visibility = View.GONE else showControls() }
        fsRoot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitFs() }
        infoTv.setPadding(16, 0, 16, 8)
        infoTv.textSize = 12f
        panel.addView(infoTv)
        panel.visibility = View.GONE

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val d = data ?: return
                if (fromUser) seekTo(d.t0 + p / 10.0)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {
                dragging = true
                handler.removeCallbacks(hideCtl)
            }

            override fun onStopTrackingTouch(s: SeekBar?) {
                dragging = false
                showControls()
            }
        })
        view.setTimeProvider { tick() }
    }

    private fun fmt(t: Double): String {
        val s = max(0, t.toInt())
        return "%d:%02d".format(s / 60, s % 60)
    }

    fun toggle() {
        if (panel.visibility == View.VISIBLE) close() else open()
    }

    private fun open() {
        panel.visibility = View.VISIBLE
        active = true
        handler.post(uiTick)
        refreshNow()
    }

    private fun close() {
        pause()
        active = false
        handler.removeCallbacks(uiTick)
        panel.visibility = View.GONE
    }

    fun scheduleRefresh() {
        if (!active) return
        handler.removeCallbacks(refreshRun)
        handler.postDelayed(refreshRun, 700)
    }

    /** Pengaturan berubah: preview dibangun ulang (aset dicache, jadi cepat). */
    fun refreshNow() {
        handler.removeCallbacks(refreshRun)
        val cfg = buildConfig() ?: return
        val myGen = ++gen
        val q = quality()
        infoTv.text = "Menyiapkan preview…"
        exec.execute {
            try {
                val d = prepare(cfg, q)
                act.runOnUiThread { if (myGen == gen && active) applyData(d) }
            } catch (t: Throwable) {
                act.runOnUiThread { infoTv.text = "Preview gagal: " + (t.message ?: t.javaClass.simpleName) }
            }
        }
    }

    private fun prepare(cfg: RenderConfig, q: Int): PreviewData {
        if (coverKey != cfg.cover || coverBmp == null) {
            coverBmp = decodeBmp(act, cfg.cover, 700)
            coverKey = cfg.cover
        }
        val cover = coverBmp!!
        val colors = Palette.extract(cover)
        val vu = cfg.vinyl
        if (vu == null) {
            vinylBmp = null
            vinylKey = null
        } else if (vinylKey != vu || vinylBmp == null) {
            vinylBmp = try { decodeBmp(act, vu, 600) } catch (ex: Exception) { null }
            vinylKey = vu
        }
        val lines = if (cfg.full) Lrc.shift(Lrc.parse(cfg.lrc), cfg.off, cfg.bgv, cfg.roman) else emptyList()

        val au = cfg.audio
        var f: FloatArray? = null
        if (cfg.musicMode && au != null) {
            if (featKey != au || feats == null) {
                infoTv.post { infoTv.text = "Menganalisis lagu untuk preview…" }
                val dur = AudioPipeline.durationSec(act, au).let { if (it > 0) it else 300.0 }
                val tmp = File(act.cacheDir, "xet_pv_pcm.tmp")
                try {
                    feats = AudioPipeline.decode(act, au, 0.0, dur, tmp, { false }).features
                    featKey = au
                } finally {
                    tmp.delete()
                }
            }
            f = feats
        }

        val t0 = cfg.start
        val t1 = cfg.start + cfg.dur
        val n = ceil((t1 - t0) * 60.0).toInt() + 2
        val tab = DoubleArray(n)
        val a = DoubleArray(4)
        var ph = 0.0
        for (k in 1 until n) {
            audAt(f, t0 + (k - 1) / 60.0, cfg.sens, a)
            ph += (1.0 / 60.0) * (1 + (a[0] * 0.5 + a[1] * 0.3 + a[2] * 0.2) * 3)
            tab[k] = ph
        }
        val longSide = (Math.round(q * 16.0 / 9.0 / 2.0) * 2).toInt()
        var pw = longSide
        var ph2 = q
        if (cfg.ratio == 1) { pw = q; ph2 = longSide } else if (cfg.ratio == 2) { pw = q; ph2 = q }
        return PreviewData(
            cfg, cover, vinylBmp, colors, lines, f, tab, t0, t1, pw, ph2,
            loadFontFile(act, cfg.fontLyric, "l"), loadFontFile(act, cfg.fontTitle, "t"), loadFontFile(act, cfg.fontArtist, "a"),
            loadFontFile(act, cfg.fontAlt, "x")
        )
    }

    private fun applyData(d: PreviewData) {
        val keepT = if (data != null) curT() else d.t0
        data = d
        applyInlineLayout(d)
        seek.max = (d.cfg.dur * 10).toInt()

        setupAudio(d.cfg.audio)
        val t = keepT.coerceIn(d.t0, d.t1)
        synchronized(lock) {
            clockT = t
            clockNs = System.nanoTime()
        }
        try { mp?.seekTo((t * 1000).toLong(), MediaPlayer.SEEK_CLOSEST) } catch (ignored: Exception) {}
        if (playing) {
            try { mp?.start() } catch (ignored: Exception) {}
        }
        view.load(d)
        if (fullscreen) fitFs()
        infoTv.text = "Preview ${d.pw}x${d.ph} · bukan hasil akhir (resolusi kecil)"
    }

    /** Ukuran preview di panel (mengandaikan layar tegak, supaya benar juga setelah keluar dari layar penuh). */
    private fun applyInlineLayout(d: PreviewData) {
        val dm = act.resources.displayMetrics
        val sw = min(dm.widthPixels, dm.heightPixels)
        val sh = max(dm.widthPixels, dm.heightPixels)
        val maxH = (sh * 0.36).toInt()
        val aspect = d.pw.toDouble() / d.ph
        var w = sw
        var h = (w / aspect).toInt()
        if (h > maxH) {
            h = maxH
            w = (h * aspect).toInt()
        }
        box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
        val lp = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        inlineLp = lp
        if (!fullscreen) view.layoutParams = lp
    }

    private fun showControls() {
        row.visibility = View.VISIBLE
        handler.removeCallbacks(hideCtl)
        if (fullscreen && !dragging) handler.postDelayed(hideCtl, 3500)
    }

    /** Muat preview pas ke layar dengan rasio yang sama (bar hitam di sisa area). */
    private fun fitFs() {
        if (!fullscreen) return
        val d = data ?: return
        val w = fsRoot.width
        val h = fsRoot.height
        if (w <= 0 || h <= 0) return
        val aspect = d.pw.toDouble() / d.ph
        var vw = w
        var vh = (w / aspect).toInt()
        if (vh > h) {
            vh = h
            vw = (h * aspect).toInt()
        }
        val cur = view.layoutParams
        if (cur == null || cur.width != vw || cur.height != vh) {
            view.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
        }
    }

    private fun hideSystemBars(hide: Boolean) {
        val w = act.window
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(!hide)
            val c = w.insetsController ?: return
            if (hide) {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                c.show(WindowInsets.Type.systemBars())
            }
        } else {
            w.decorView.systemUiVisibility = if (hide) {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            } else {
                View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    fun enterFullscreen() {
        val d = data ?: return
        if (fullscreen) return
        fullscreen = true
        (view.parent as? ViewGroup)?.removeView(view)
        (row.parent as? ViewGroup)?.removeView(row)
        fsRoot.addView(view, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        row.setBackgroundColor(0xAA000000.toInt())
        fsRoot.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        val content = act.findViewById<ViewGroup>(android.R.id.content)
        content.addView(fsRoot, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        btnFs.text = "✕"
        act.requestedOrientation = if (d.pw >= d.ph) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        hideSystemBars(true)
        view.holder.setFixedSize(d.pw, d.ph)
        showControls()
        fsRoot.post { fitFs() }
    }

    fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        handler.removeCallbacks(hideCtl)
        fsRoot.removeView(view)
        fsRoot.removeView(row)
        (fsRoot.parent as? ViewGroup)?.removeView(fsRoot)
        row.setBackgroundColor(Color.TRANSPARENT)
        row.visibility = View.VISIBLE
        val d = data
        if (d != null) applyInlineLayout(d)
        box.addView(view, inlineLp ?: FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        panel.addView(row, 1)
        btnFs.text = "⛶"
        act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        hideSystemBars(false)
        if (d != null) view.holder.setFixedSize(d.pw, d.ph)
        view.requestRender()
    }

    private fun setupAudio(uri: Uri?) {
        if (uri == mpUri && (uri == null || mp != null)) return
        try { mp?.release() } catch (ignored: Exception) {}
        mp = null
        mpUri = uri
        if (uri == null) return
        try {
            val m = MediaPlayer()
            m.setDataSource(act, uri)
            m.prepare()
            mp = m
        } catch (ex: Exception) {
            mp = null
            infoTv.text = "Audio preview gagal dimuat"
        }
    }

    private fun curT(): Double = synchronized(lock) {
        if (playing) clockT + (System.nanoTime() - clockNs) / 1e9 else clockT
    }

    /** Dipanggil dari thread GL tiap frame. */
    private fun tick(): Double {
        val d = data ?: return 0.0
        var t = 0.0
        var endNow = false
        synchronized(lock) {
            val now = System.nanoTime()
            t = if (playing) clockT + (now - clockNs) / 1e9 else clockT
            if (playing) {
                val m = mp
                if (m != null) {
                    try {
                        val p = m.currentPosition / 1000.0
                        if (abs(p - t) > 0.12) {
                            clockT = p
                            clockNs = now
                            t = p
                        }
                    } catch (ignored: Exception) {
                    }
                }
                if (t >= d.t1 && !ended) {
                    ended = true
                    endNow = true
                }
            }
        }
        if (endNow) handler.post { pause() }
        return t
    }

    private fun play() {
        val d = data ?: return
        var t = curT()
        if (t >= d.t1 - 0.05) t = d.t0
        synchronized(lock) {
            clockT = t
            clockNs = System.nanoTime()
            playing = true
            ended = false
        }
        try {
            mp?.seekTo((t * 1000).toLong(), MediaPlayer.SEEK_CLOSEST)
            mp?.start()
        } catch (ignored: Exception) {
        }
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        btnPlay.text = "⏸"
    }

    fun pause() {
        val t = curT()
        synchronized(lock) {
            clockT = t
            playing = false
        }
        try { mp?.pause() } catch (ignored: Exception) {}
        view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        view.requestRender()
        btnPlay.text = "▶"
    }

    private fun seekTo(t: Double) {
        synchronized(lock) {
            clockT = t
            clockNs = System.nanoTime()
            ended = false
        }
        try { mp?.seekTo((t * 1000).toLong(), MediaPlayer.SEEK_CLOSEST) } catch (ignored: Exception) {}
        view.requestRender()
    }

    /** Preview dijeda otomatis saat render berjalan agar tidak berebut GPU. */
    fun onRenderRunning(running: Boolean) {
        if (running && playing) pause()
    }

    fun onPause() {
        pause()
        view.onPause()
    }

    fun onResume() {
        view.onResume()
        if (data != null) view.requestRender()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        try { mp?.release() } catch (ignored: Exception) {}
        mp = null
        exec.shutdownNow()
    }
}
