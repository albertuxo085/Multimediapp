/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/** Miniaturas de vídeos e imágenes, en segundo plano y con caché. */
object ThumbLoader {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failed = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    fun load(file: File, type: EntryType, target: ImageView, onResult: (Boolean) -> Unit) {
        val key = file.absolutePath + ":" + file.lastModified()  // si se reemplaza el archivo, nueva miniatura
        target.tag = key
        cache.get(key)?.let { target.setImageBitmap(it); onResult(true); return }
        if (synchronized(failed) { key in failed }) { onResult(false); return }
        onResult(false)
        pool.execute {
            val bmp = try {
                if (type == EntryType.VIDEO) videoFrame(file) else decodeSampled(file, 320, 180)
            } catch (e: Throwable) { null }
            if (bmp != null) cache.put(key, bmp) else synchronized(failed) { failed.add(key) }
            main.post {
                if (target.tag == key && bmp != null) { target.setImageBitmap(bmp); onResult(true) }
            }
        }
    }

    /** Miniatura sin caché ni hilos, para la web (se llama desde el hilo del servidor). */
    fun thumbnail(file: File, type: EntryType, w: Int = 320, h: Int = 180): Bitmap? = try {
        when (type) {
            EntryType.VIDEO -> videoFrame(file, w, h)
            EntryType.IMAGE -> decodeSampled(file, w, h)
            else -> null
        }
    } catch (e: Throwable) { null }

    private fun videoFrame(file: File, w: Int = 320, h: Int = 180): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val t = (dur * 1000L / 10).coerceAtMost(10_000_000L) // 10 % del vídeo, máx. 10 s
            if (Build.VERSION.SDK_INT >= 27)
                r.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
            else r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let {
                Bitmap.createScaledBitmap(it, w, w * it.height / it.width.coerceAtLeast(1), true)
            }
        } finally { r.release() }
    }

    fun decodeSampled(file: File, reqW: Int, reqH: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        var s = 1
        while (o.outWidth / (s * 2) >= reqW && o.outHeight / (s * 2) >= reqH) s *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
    }
}
