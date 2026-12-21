package com.xetmusic.render

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private class FloatBuf {
    var a = FloatArray(4096)
    var n = 0
    fun add(v: Float) {
        if (n == a.size) a = a.copyOf(n * 2)
        a[n++] = v
    }
}

/** Port analyze(): bass/mid/high + beat, 60 data per detik, dihitung streaming. */
class AudioAnalyzer(sr: Int) {
    private val hop = max(1, sr / 60)
    private val a1 = 1.0 - exp(-2.0 * PI * 150.0 / sr)
    private val a2 = 1.0 - exp(-2.0 * PI * 2500.0 / sr)
    private var l1 = 0.0
    private var l2 = 0.0
    private var cnt = 0
    private var b = 0.0
    private var m = 0.0
    private var h = 0.0
    private val rb = FloatBuf()
    private val rm = FloatBuf()
    private val rh = FloatBuf()

    fun feed(x: Float) {
        l1 += a1 * (x - l1)
        l2 += a2 * (x - l2)
        val mi = l2 - l1
        val hi = x - l2
        b += l1 * l1
        m += mi * mi
        h += hi * hi
        if (++cnt == hop) {
            rb.add(sqrt(b / hop).toFloat())
            rm.add(sqrt(m / hop).toFloat())
            rh.add(sqrt(h / hop).toFloat())
            cnt = 0; b = 0.0; m = 0.0; h = 0.0
        }
    }

    fun finish(): FloatArray {
        val n = rb.n
        val F = FloatArray(n * 4)
        if (n == 0) return F
        val raw = arrayOf(rb.a.copyOf(n), rm.a.copyOf(n), rh.a.copyOf(n))
        fun norm(a: FloatArray) {
            val s = a.copyOf()
            s.sort()
            var p = s[min(n - 1, floor(n * 0.95).toInt())]
            if (p == 0f || p.isNaN()) p = 1e-6f
            for (i in 0 until n) a[i] = min(1.3f, a[i] / p)
        }
        for (r in raw) norm(r)
        val on = FloatArray(n)
        for (i in 1 until n) {
            var av = 0f
            var c = 0
            for (j in max(0, i - 20) until i) { av += raw[0][j]; c++ }
            on[i] = max(0f, raw[0][i] - av / c * 1.1f)
        }
        norm(on)
        val v = floatArrayOf(0f, 0f, 0f)
        var p = 0f
        for (i in 0 until n) {
            for (k in 0..2) {
                val x = raw[k][i]
                v[k] += (x - v[k]) * (if (x > v[k]) 0.6f else 0.12f)
                F[i * 4 + k] = v[k]
            }
            p = max(on[i], p * 0.88f)
            F[i * 4 + 3] = p
        }
        return F
    }
}

/** Port aud(): interpolasi fitur musik pada waktu t (detik lagu). */
fun audAt(F: FloatArray?, t: Double, k: Double, out: DoubleArray) {
    out[0] = 0.0; out[1] = 0.0; out[2] = 0.0; out[3] = 0.0
    if (F == null) return
    val x = max(0.0, t * 60.0)
    val i = floor(x).toInt()
    val f = x - i
    if (i >= F.size / 4 - 1) return
    for (q in 0..3) {
        out[q] = min(1.5, (F[i * 4 + q] * (1 - f) + F[i * 4 + q + 4] * f) * k)
    }
}

class Decoded(val sr: Int, val ch: Int, val pcm: File, val frames: Long, val features: FloatArray)

class AacChunk(val data: ByteArray, val pts: Long, val flags: Int)
class AacResult(val format: MediaFormat, val chunks: List<AacChunk>)

object AudioPipeline {
    fun durationSec(ctx: Context, uri: Uri): Double {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull() ?: 0.0
            return d / 1000.0
        } catch (e: Exception) {
            return 0.0
        } finally {
            try { r.release() } catch (ignored: Exception) {}
        }
    }

    /**
     * Decode seluruh lagu sampai (start+dur), hitung fitur musik, dan tulis jendela [start, start+dur)
     * sebagai PCM 16-bit little-endian ke file sementara (dipad hening bila lagu lebih pendek).
     */
    fun decode(
        ctx: Context, uri: Uri, startSec: Double, durSec: Double, outFile: File,
        cancelled: () -> Boolean
    ): Decoded {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var track = -1
        var inFmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) { track = i; inFmt = f; break }
        }
        if (track < 0 || inFmt == null) {
            ex.release()
            throw IllegalStateException("File lagu tidak berisi trek audio")
        }
        ex.selectTrack(track)
        val dec = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
        dec.configure(inFmt, null, null, 0)
        dec.start()

        var sr = inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var chIn = inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmFloat = false
        var analyzer: AudioAnalyzer? = null
        var outCh = 1
        var i0 = 0L
        var i1 = 0L
        var aEnd = 0L
        var written = 0L
        var pos = 0L
        var tmp = ByteArray(0)
        val os = BufferedOutputStream(FileOutputStream(outFile), 1 shl 16)
        val info = MediaCodec.BufferInfo()
        var inDone = false
        var outDone = false
        try {
            while (!outDone) {
                if (cancelled()) throw CancelledException()
                if (!inDone) {
                    val ii = dec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = dec.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = dec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    if (info.size > 0) {
                        if (analyzer == null) {
                            analyzer = AudioAnalyzer(sr)
                            outCh = min(2, chIn)
                            i0 = floor(startSec * sr).toLong()
                            i1 = i0 + ceil(durSec * sr).toLong()
                            aEnd = i1 + sr
                        }
                        val ob = dec.getOutputBuffer(oi)!!
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        ob.order(ByteOrder.nativeOrder())
                        val bytesPer = if (pcmFloat) 4 else 2
                        val frames = info.size / (bytesPer * chIn)
                        val sb = if (!pcmFloat) ob.asShortBuffer() else null
                        val fb = if (pcmFloat) ob.asFloatBuffer() else null
                        if (tmp.size < frames * outCh * 2) tmp = ByteArray(frames * outCh * 2)
                        var tp = 0
                        for (f in 0 until frames) {
                            val base = f * chIn
                            val l = if (fb != null) fb.get(base) else sb!!.get(base) / 32768f
                            val r = if (chIn > 1) {
                                if (fb != null) fb.get(base + 1) else sb!!.get(base + 1) / 32768f
                            } else l
                            if (pos < aEnd) analyzer!!.feed((l + r) * 0.5f)
                            if (pos >= i0 && pos < i1) {
                                val ls = (l.coerceIn(-1f, 1f) * 32767f).toInt()
                                tmp[tp++] = (ls and 0xFF).toByte()
                                tmp[tp++] = ((ls shr 8) and 0xFF).toByte()
                                if (outCh == 2) {
                                    val rs = (r.coerceIn(-1f, 1f) * 32767f).toInt()
                                    tmp[tp++] = (rs and 0xFF).toByte()
                                    tmp[tp++] = ((rs shr 8) and 0xFF).toByte()
                                }
                                written++
                            }
                            pos++
                        }
                        if (tp > 0) os.write(tmp, 0, tp)
                    }
                    dec.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    if (aEnd > 0 && pos >= aEnd) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = dec.outputFormat
                    sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    chIn = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmFloat = nf.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        nf.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
            }
            val an = analyzer ?: throw IllegalStateException("Lagu tidak bisa didekode")
            // pad hening bila lagu lebih pendek dari jendela yang diminta (mis. ekor tambahan)
            val need = i1 - i0
            if (written < need) {
                val zero = ByteArray(8192)
                var left = (need - written) * outCh * 2
                while (left > 0) {
                    val c = min(left, zero.size.toLong()).toInt()
                    os.write(zero, 0, c)
                    left -= c
                }
            }
            os.flush()
            return Decoded(sr, outCh, outFile, need, an.finish())
        } finally {
            try { dec.stop() } catch (ignored: Exception) {}
            try { dec.release() } catch (ignored: Exception) {}
            try { ex.release() } catch (ignored: Exception) {}
            try { os.close() } catch (ignored: Exception) {}
        }
    }

    /** Encode PCM 16-bit ke AAC-LC 192 kbps; hasil disimpan di memori (kecil) untuk di-mux belakangan. */
    fun encodeAac(d: Decoded, cancelled: () -> Boolean): AacResult {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, d.sr, d.ch)
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val chunks = ArrayList<AacChunk>()
        var outFmt: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        val fis = FileInputStream(d.pcm)
        val frameBytes = 2 * d.ch
        var framesFed = 0L
        var inDone = false
        var outDone = false
        val arr = ByteArray(16384 / frameBytes * frameBytes)
        try {
            while (!outDone) {
                if (cancelled()) throw CancelledException()
                if (!inDone) {
                    val ii = enc.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = enc.getInputBuffer(ii)!!
                        ib.clear()
                        val want = min(arr.size, ib.capacity() / frameBytes * frameBytes)
                        val n = fis.read(arr, 0, want)
                        val pts = framesFed * 1_000_000L / d.sr
                        if (n <= 0) {
                            enc.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            val usable = n / frameBytes * frameBytes
                            ib.put(arr, 0, usable)
                            enc.queueInputBuffer(ii, 0, usable, pts, 0)
                            framesFed += usable / frameBytes
                        }
                    }
                }
                val oi = enc.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    val ob = enc.getOutputBuffer(oi)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        ob.get(data)
                        chunks.add(AacChunk(data, info.presentationTimeUs, info.flags))
                    }
                    enc.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFmt = enc.outputFormat
                }
            }
        } finally {
            try { enc.stop() } catch (ignored: Exception) {}
            try { enc.release() } catch (ignored: Exception) {}
            try { fis.close() } catch (ignored: Exception) {}
        }
        return AacResult(outFmt ?: fmt, chunks)
    }
}
