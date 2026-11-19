package com.doubleexposure.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/**
 * 作品仓库：把一次双重曝光的「底图 / 叠加图 / 合成图 / 配方」留在应用私有目录，
 * 供相册查看与蒙版再编辑使用。
 */
object WorkStore {

    data class Work(
        val id: String,
        val base: File,
        val overlay: File,
        val composite: File,
        val mode: Int,
        val alpha: Float,
        val zoom: Float,
        val offsetX: Float,
        val offsetY: Float
    )

    private fun root(ctx: Context) = File(ctx.filesDir, "works").apply { mkdirs() }

    fun saveWork(
        ctx: Context,
        base: Bitmap,
        overlay: Bitmap,
        composite: Bitmap,
        mode: Int,
        alpha: Float,
        zoom: Float,
        offsetX: Float,
        offsetY: Float,
        alignX: Float = 0f,
        alignY: Float = 0f
    ): Work? = runCatching {
        val id = System.currentTimeMillis().toString()
        val dir = File(root(ctx), id).apply { mkdirs() }
        writeJpeg(File(dir, "base.jpg"), base)
        writeJpeg(File(dir, "overlay.jpg"), overlay)
        writeJpeg(File(dir, "composite.jpg"), composite)
        File(dir, "meta.txt").writeText(
            "mode=$mode\nalpha=$alpha\nzoom=$zoom\nox=$offsetX\noy=$offsetY\nax=$alignX\nay=$alignY"
        )
        File(root(ctx), "last.txt").writeText(id)
        // 只保留最近 20 个作品，避免无限占用空间
        root(ctx).listFiles()?.filter { it.isDirectory }
            ?.sortedByDescending { it.name }
            ?.drop(20)
            ?.forEach { it.deleteRecursively() }
        Work(id, File(dir, "base.jpg"), File(dir, "overlay.jpg"), File(dir, "composite.jpg"),
            mode, alpha, zoom, offsetX, offsetY)
    }.getOrNull()

    /** 全部作品，按拍摄时间倒序（最新的在前）。 */
    fun listWorks(ctx: Context, limit: Int = 20): List<Work> = runCatching {
        root(ctx).listFiles()?.filter { it.isDirectory && it.name != "last.txt" }
            ?.sortedByDescending { it.name }
            ?.take(limit)
            ?.mapNotNull { parseDir(it) } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun parseDir(dir: File): Work? {
        val base = File(dir, "base.jpg")
        val overlay = File(dir, "overlay.jpg")
        val composite = File(dir, "composite.jpg")
        if (!base.exists() || !overlay.exists() || !composite.exists()) return null
        var mode = 0; var alpha = 0.5f; var zoom = 1f; var ox = 0f; var oy = 0f; var ax = 0f; var ay = 0f
        runCatching {
            File(dir, "meta.txt").readLines().forEach { line ->
                val k = line.substringBefore('='); val v = line.substringAfter('=')
                when (k) {
                    "mode" -> mode = v.toIntOrNull() ?: 0
                    "alpha" -> alpha = v.toFloatOrNull() ?: 0.5f
                    "zoom" -> zoom = v.toFloatOrNull() ?: 1f
                    "ox" -> ox = v.toFloatOrNull() ?: 0f
                    "oy" -> oy = v.toFloatOrNull() ?: 0f
                    "ax" -> ax = v.toFloatOrNull() ?: 0f
                    "ay" -> ay = v.toFloatOrNull() ?: 0f
                }
            }
        }
        return Work(dir.name, base, overlay, composite, mode, alpha.coerceIn(0f, 1f), zoom, ox, oy)
    }

    /** 删除一个作品；若删的正是「最近一张」，把 last.txt 指向剩下的最新一个。 */
    fun delete(ctx: Context, id: String): Boolean = runCatching {
        val dir = File(root(ctx), id)
        if (!dir.exists()) return false
        dir.deleteRecursively()
        val lastFile = File(root(ctx), "last.txt")
        if (lastFile.exists() && lastFile.readText().trim() == id) {
            val newest = root(ctx).listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
            if (newest != null) lastFile.writeText(newest.name) else lastFile.delete()
        }
        true
    }.getOrDefault(false)

    fun latest(ctx: Context): Work? = runCatching {
        val lastId = File(root(ctx), "last.txt").takeIf { it.exists() }?.readText()?.trim()
        val dir = when {
            lastId != null && File(root(ctx), lastId).exists() -> File(root(ctx), lastId)
            else -> root(ctx).listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name } ?: return null
        }
        val base = File(dir, "base.jpg")
        val overlay = File(dir, "overlay.jpg")
        val composite = File(dir, "composite.jpg")
        if (!base.exists() || !overlay.exists() || !composite.exists()) return null
        var mode = 0; var alpha = 0.5f; var zoom = 1f; var ox = 0f; var oy = 0f
        runCatching {
            File(dir, "meta.txt").readLines().forEach { line ->
                val k = line.substringBefore('='); val v = line.substringAfter('=')
                when (k) {
                    "mode" -> mode = v.toIntOrNull() ?: 0
                    "alpha" -> alpha = v.toFloatOrNull() ?: 0.5f
                    "zoom" -> zoom = v.toFloatOrNull() ?: 1f
                    "ox" -> ox = v.toFloatOrNull() ?: 0f
                    "oy" -> oy = v.toFloatOrNull() ?: 0f
                }
            }
        }
        Work(dir.name, base, overlay, composite, mode, alpha.coerceIn(0f, 1f), zoom, ox, oy)
    }.getOrNull()

    fun loadBitmap(file: File, maxLongEdge: Int = 0): Bitmap? = runCatching {
        if (maxLongEdge <= 0) return BitmapFactory.decodeFile(file.absolutePath)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxLongEdge) sample *= 2
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun writeJpeg(file: File, bmp: Bitmap) {
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
    }
}
