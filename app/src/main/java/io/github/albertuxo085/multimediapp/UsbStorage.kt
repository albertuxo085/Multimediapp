/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import java.io.File

enum class EntryType { FOLDER, VIDEO, AUDIO, IMAGE, OTHER }

data class Entry(val file: File, val type: EntryType, val label: String = file.name) {
    val isPlayable get() = type == EntryType.VIDEO || type == EntryType.AUDIO
}

object UsbStorage {

    private val VIDEO = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "3gp", "wmv", "flv", "vob")
    private val AUDIO = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma")
    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic")
    private val HIDDEN = setOf("system volume information", "lost.dir", "\$recycle.bin", "android")

    fun typeOf(f: File): EntryType {
        if (f.isDirectory) return EntryType.FOLDER
        return when (f.extension.lowercase()) {
            in VIDEO -> EntryType.VIDEO
            in AUDIO -> EntryType.AUDIO
            in IMAGE -> EntryType.IMAGE
            else -> EntryType.OTHER
        }
    }

    /** Devuelve las carpetas raíz de los pendrives/discos USB montados. */
    fun findUsbRoots(context: Context): List<File> {
        val result = LinkedHashSet<String>()
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        for (v in sm.storageVolumes) {
            if (!v.isRemovable || v.state != Environment.MEDIA_MOUNTED) continue
            val dir: File? = if (Build.VERSION.SDK_INT >= 30) v.directory else {
                v.uuid?.let { File("/storage/$it") }
            }
            if (dir != null && dir.exists()) result.add(dir.absolutePath)
        }
        // Respaldo: cualquier carpeta legible en /storage que no sea la interna
        File("/storage").listFiles()?.forEach {
            if (it.name != "emulated" && it.name != "self" && it.isDirectory && it.canRead()) {
                result.add(it.absolutePath)
            }
        }
        return result.map { File(it) }
    }

    /** Almacenamiento interno del dispositivo (donde están Download, Movies, DCIM…). */
    val internalRoot: File get() = Environment.getExternalStorageDirectory()

    fun isInternal(root: File): Boolean = root.absolutePath == internalRoot.absolutePath

    /** Pendrives primero y después el almacenamiento interno. */
    fun findRoots(context: Context): List<File> {
        val internal = internalRoot
        return findUsbRoots(context) + listOfNotNull(internal.takeIf { it.isDirectory && it.canRead() })
    }

    /** Nombre para mostrar de una unidad. */
    fun label(root: File): String = if (isInternal(root)) "Almacenamiento interno" else "USB · ${root.name}"

    /** Prefijo corto para la ruta mostrada. */
    fun shortName(root: File?): String = if (root != null && isInternal(root)) "Interno" else "USB"

    fun rootOf(path: File, roots: List<File>): File? =
        roots.firstOrNull { path.absolutePath == it.absolutePath || path.absolutePath.startsWith(it.absolutePath + "/") }

    fun list(dir: File, includeOther: Boolean = false): List<Entry> {
        val files = dir.listFiles() ?: return emptyList()
        return files.asSequence()
            .filter { !it.name.startsWith(".") && it.name.lowercase() !in HIDDEN }
            .map { Entry(it, typeOf(it)) }
            .filter { includeOther || it.type != EntryType.OTHER }
            .sortedWith(compareBy<Entry> { if (it.type == EntryType.FOLDER) 0 else 1 }
                .thenComparator { a, b -> naturalCompare(a.file.name, b.file.name) })
            .toList()
    }

    /** Orden "natural": video2 antes que video10. */
    fun naturalCompare(a: String, b: String): Int {
        val x = a.lowercase(); val y = b.lowercase()
        var i = 0; var j = 0
        while (i < x.length && j < y.length) {
            val cx = x[i]; val cy = y[j]
            if (cx.isDigit() && cy.isDigit()) {
                val si = i; while (i < x.length && x[i].isDigit()) i++
                val sj = j; while (j < y.length && y[j].isDigit()) j++
                val nx = x.substring(si, i).trimStart('0'); val ny = y.substring(sj, j).trimStart('0')
                if (nx.length != ny.length) return nx.length - ny.length
                val c = nx.compareTo(ny); if (c != 0) return c
            } else {
                if (cx != cy) return cx - cy
                i++; j++
            }
        }
        return (x.length - i) - (y.length - j)
    }

    fun hasStorageAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    fun canAutoOpen(context: Context): Boolean = Settings.canDrawOverlays(context)
}
