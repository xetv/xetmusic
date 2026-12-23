package com.xetmusic.render

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.util.Properties

/**
 * Menyimpan progres render ke penyimpanan internal aplikasi supaya render yang terputus
 * (layar mati lalu proses dimatikan sistem, baterai habis, aplikasi crash, dll.) bisa dilanjutkan
 * dari titik terakhir, bukan mengulang dari frame 0.
 *
 * Isi folder files/xetjob/:
 *  - cfg.properties : seluruh RenderConfig
 *  - fmt.properties : format track video (mime, ukuran, fps, csd) agar MP4 lanjutan identik
 *  - video.bin      : log sample video yang sudah di-encode: [pts Long][flags Int][size Int][bytes]
 *  - out.txt        : URI file hasil (IS_PENDING) yang belum selesai
 */
object RenderJob {
    class Fmt(val mime: String, val w: Int, val h: Int, val fps: Int, val csd0: ByteArray, val csd1: ByteArray?)
    class Cut(val frame: Int, val offset: Long)

    private fun dir(ctx: Context): File {
        val d = File(ctx.filesDir, "xetjob")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun f(ctx: Context, name: String) = File(dir(ctx), name)

    fun exists(ctx: Context): Boolean = f(ctx, "cfg.properties").exists()

    fun clear(ctx: Context) {
        val d = File(ctx.filesDir, "xetjob")
        d.listFiles()?.forEach { try { it.delete() } catch (ignored: Exception) {} }
        try { d.delete() } catch (ignored: Exception) {}
    }

    /** Mulai pekerjaan baru: hapus sisa lama lalu simpan konfigurasi. */
    fun begin(ctx: Context, cfg: RenderConfig) {
        clear(ctx)
        saveCfg(ctx, cfg)
    }

    // ---------- konfigurasi ----------

    fun saveCfg(ctx: Context, cfg: RenderConfig) {
        val p = Properties()
        for (fl in RenderConfig::class.java.declaredFields) {
            if (Modifier.isStatic(fl.modifiers) || fl.isSynthetic) continue
            fl.isAccessible = true
            val v = fl.get(cfg) ?: continue
            p.setProperty(fl.name, v.toString())
        }
        val tmp = f(ctx, "cfg.tmp")
        FileOutputStream(tmp).use { p.store(it, null) }
        val dst = f(ctx, "cfg.properties")
        dst.delete()
        if (!tmp.renameTo(dst)) throw IllegalStateException("Gagal menyimpan konfigurasi render")
    }

    fun loadCfg(ctx: Context): RenderConfig? {
        val src = f(ctx, "cfg.properties")
        if (!src.exists()) return null
        val p = Properties()
        try {
            FileInputStream(src).use { p.load(it) }
        } catch (ex: Exception) {
            return null
        }
        val cfg = RenderConfig()
        for (fl in RenderConfig::class.java.declaredFields) {
            if (Modifier.isStatic(fl.modifiers) || fl.isSynthetic) continue
            val s = p.getProperty(fl.name) ?: continue
            fl.isAccessible = true
            try {
                val t = fl.type
                when {
                    t == Int::class.javaPrimitiveType -> fl.setInt(cfg, s.toInt())
                    t == Double::class.javaPrimitiveType -> fl.setDouble(cfg, s.toDouble())
                    t == Boolean::class.javaPrimitiveType -> fl.setBoolean(cfg, s.toBoolean())
                    t == String::class.java -> fl.set(cfg, s)
                    t == Uri::class.java -> fl.set(cfg, Uri.parse(s))
                }
            } catch (ignored: Exception) {
            }
        }
        // cover wajib ada
        try { cfg.cover.toString() } catch (ex: Exception) { return null }
        return cfg
    }

    // ---------- URI hasil ----------

    fun saveOut(ctx: Context, uri: String?) {
        val file = f(ctx, "out.txt")
        if (uri == null) { file.delete(); return }
        file.writeText(uri)
    }

    fun loadOut(ctx: Context): String? {
        val file = f(ctx, "out.txt")
        return if (file.exists()) file.readText().trim().ifEmpty { null } else null
    }

    /** Hapus file hasil setengah jadi (IS_PENDING) dari percobaan sebelumnya, bila masih ada. */
    fun discardOut(ctx: Context) {
        val s = loadOut(ctx) ?: return
        try { ctx.contentResolver.delete(Uri.parse(s), null, null) } catch (ignored: Exception) {}
        saveOut(ctx, null)
    }

    // ---------- format track ----------

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) { val v = x.toInt() and 0xff; sb.append("0123456789abcdef"[v shr 4]); sb.append("0123456789abcdef"[v and 15]) }
        return sb.toString()
    }

    private fun unhex(s: String): ByteArray {
        val o = ByteArray(s.length / 2)
        for (i in o.indices) o[i] = ((Character.digit(s[2 * i], 16) shl 4) or Character.digit(s[2 * i + 1], 16)).toByte()
        return o
    }

    fun saveFmt(ctx: Context, fm: Fmt) {
        val p = Properties()
        p.setProperty("mime", fm.mime)
        p.setProperty("w", fm.w.toString())
        p.setProperty("h", fm.h.toString())
        p.setProperty("fps", fm.fps.toString())
        p.setProperty("csd0", hex(fm.csd0))
        if (fm.csd1 != null) p.setProperty("csd1", hex(fm.csd1))
        val tmp = f(ctx, "fmt.tmp")
        FileOutputStream(tmp).use { p.store(it, null) }
        val dst = f(ctx, "fmt.properties")
        dst.delete()
        tmp.renameTo(dst)
    }

    fun loadFmt(ctx: Context): Fmt? {
        val src = f(ctx, "fmt.properties")
        if (!src.exists()) return null
        return try {
            val p = Properties()
            FileInputStream(src).use { p.load(it) }
            Fmt(
                p.getProperty("mime"), p.getProperty("w").toInt(), p.getProperty("h").toInt(), p.getProperty("fps").toInt(),
                unhex(p.getProperty("csd0")), p.getProperty("csd1")?.let { unhex(it) }
            )
        } catch (ex: Exception) {
            null
        }
    }

    fun bytesOf(b: ByteBuffer?): ByteArray? {
        if (b == null) return null
        val d = b.duplicate()
        d.rewind()
        val o = ByteArray(d.remaining())
        d.get(o)
        return o
    }

    // ---------- log sample video ----------

    /** Penulis log append-only. Aman terhadap proses yang dimatikan paksa (record terakhir bisa terpotong, itu ditangani saat cut). */
    class Writer(ctx: Context) {
        private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(File(dir(ctx), "video.bin"), true), 1 shl 16))
        private var n = 0

        fun write(pts: Long, flags: Int, data: ByteArray) {
            out.writeLong(pts)
            out.writeInt(flags and 1)
            out.writeInt(data.size)
            out.write(data)
            n++
            if ((flags and 1) != 0 || n % 32 == 0) out.flush()
        }

        fun close() {
            try { out.flush() } catch (ignored: Exception) {}
            try { out.close() } catch (ignored: Exception) {}
        }
    }

    private fun idxOf(pts: Long, fps: Int): Long = Math.round(pts * fps / 1_000_000.0)

    /**
     * Titik lanjut terbaik: keyframe pada frame ke-idx yang didahului TEPAT frame 0..idx-1 (tanpa lubang/B-frame
     * yang tertinggal). Mengembalikan frame 0 / offset 0 bila belum ada titik aman.
     */
    fun cut(ctx: Context, fps: Int): Cut {
        val file = f(ctx, "video.bin")
        if (!file.exists()) return Cut(0, 0)
        var best = Cut(0, 0)
        var off = 0L
        var count = 0L
        var maxIdx = -1L
        try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { ins ->
                val skipBuf = ByteArray(1 shl 16)
                while (true) {
                    val pts = try { ins.readLong() } catch (eof: EOFException) { break }
                    val flags = ins.readInt()
                    val size = ins.readInt()
                    if (size < 0 || size > 256 * 1024 * 1024) break
                    // pastikan seluruh isi record ada (record terakhir bisa terpotong)
                    var left = size
                    while (left > 0) {
                        val r = ins.read(skipBuf, 0, minOf(left, skipBuf.size))
                        if (r < 0) break
                        left -= r
                    }
                    if (left > 0) break
                    val idx = idxOf(pts, fps)
                    if ((flags and 1) != 0 && idx > 0 && count == idx && maxIdx == idx - 1) {
                        if (idx <= Int.MAX_VALUE) best = Cut(idx.toInt(), off)
                    }
                    count++
                    if (idx > maxIdx) maxIdx = idx
                    off += 16L + size
                }
            }
        } catch (ex: Exception) {
        }
        return best
    }

    fun savedFrames(ctx: Context, fps: Int): Int = cut(ctx, fps).frame

    fun truncate(ctx: Context, offset: Long) {
        val file = f(ctx, "video.bin")
        if (!file.exists()) return
        RandomAccessFile(file, "rw").use { it.setLength(offset) }
    }

    /** Memutar ulang seluruh sample yang tersimpan (sesudah truncate) ke muxer. */
    fun replay(ctx: Context, sink: (pts: Long, flags: Int, data: ByteArray) -> Unit) {
        val file = f(ctx, "video.bin")
        if (!file.exists()) return
        DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { ins ->
            while (true) {
                val pts = try { ins.readLong() } catch (eof: EOFException) { break }
                val flags = ins.readInt()
                val size = ins.readInt()
                if (size < 0) break
                val data = ByteArray(size)
                try { ins.readFully(data) } catch (eof: EOFException) { break }
                sink(pts, flags, data)
            }
        }
    }
}
