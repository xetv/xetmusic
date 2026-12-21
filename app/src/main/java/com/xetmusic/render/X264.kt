package com.xetmusic.render

import java.nio.ByteBuffer

/** Jembatan ke libx264 (encoder software, GPL) yang dikompilasi di CI. Dipakai bila encoder hardware tidak sanggup 4K. */
object X264 {
    @Volatile private var loaded = false

    fun ensure() {
        if (!loaded) {
            System.loadLibrary("xetenc")
            loaded = true
        }
    }

    external fun open(w: Int, h: Int, fps: Int, preset: String, crf: Int, maxrateKbps: Int, threads: Int): Long
    external fun headers(h: Long, out: ByteBuffer, meta: LongArray): Int
    external fun encode(h: Long, y: ByteBuffer, uv: ByteBuffer, pts: Long, out: ByteBuffer, meta: LongArray): Int
    external fun flush(h: Long, out: ByteBuffer, meta: LongArray): Int
    external fun close(h: Long)
}
