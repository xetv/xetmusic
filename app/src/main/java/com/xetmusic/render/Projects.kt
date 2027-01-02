package com.xetmusic.render

import android.content.Context
import org.json.JSONObject
import java.io.File

class ProjectInfo(val id: String, val name: String, val updated: Long)

/** Penyimpanan proyek: satu berkas JSON per proyek di penyimpanan internal aplikasi (tetap ada walau aplikasi ditutup). */
object Projects {
    private fun dir(ctx: Context): File {
        val d = File(ctx.filesDir, "projects")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun file(ctx: Context, id: String) = File(dir(ctx), "$id.json")

    fun newId(): String = "p" + System.currentTimeMillis() + (Math.random() * 1000).toInt()

    fun list(ctx: Context): List<ProjectInfo> {
        val out = ArrayList<ProjectInfo>()
        val files = dir(ctx).listFiles() ?: return out
        for (f in files) {
            if (!f.name.endsWith(".json")) continue
            try {
                val o = JSONObject(f.readText())
                out.add(
                    ProjectInfo(
                        f.name.removeSuffix(".json"),
                        o.optString("name", "Tanpa nama"),
                        o.optLong("updated", f.lastModified())
                    )
                )
            } catch (ex: Exception) {
                // berkas rusak dilewati
            }
        }
        return out.sortedByDescending { it.updated }
    }

    fun load(ctx: Context, id: String): JSONObject? = try {
        JSONObject(file(ctx, id).readText())
    } catch (ex: Exception) {
        null
    }

    fun save(ctx: Context, id: String, o: JSONObject) {
        val f = file(ctx, id)
        val tmp = File(f.parentFile, "$id.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(f)) {
            f.writeText(o.toString())
            tmp.delete()
        }
    }

    fun delete(ctx: Context, id: String) {
        file(ctx, id).delete()
    }

    fun currentId(ctx: Context): String? =
        ctx.getSharedPreferences("xet", Context.MODE_PRIVATE).getString("current", null)

    fun setCurrent(ctx: Context, id: String) {
        ctx.getSharedPreferences("xet", Context.MODE_PRIVATE).edit().putString("current", id).apply()
    }
}
