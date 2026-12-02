/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca versiones nuevas en las releases de GitHub, avisa con una notificación
 * y descarga e instala el APK cuando el usuario lo acepta.
 */
object Updater {

    private const val RELEASES_API = "https://api.github.com/repos/albertuxo085/multimediapp/releases/latest"
    private const val CHANNEL = "updates"
    private const val NOTIF_ID = 2
    private const val PREFS = "updates"
    const val EXTRA_UPDATE = "update"

    data class Release(val version: String, val apkUrl: String)

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    /** true si [remote] (p. ej. "v1.2.0") es mayor que [local] ("1.1.3"). */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().trimStart('v', 'V').split('.', '-')
            .map { p -> p.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Consulta GitHub. Llamar fuera del hilo principal. */
    fun check(ctx: Context): Release? {
        return try {
            val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Multimediapp")
            }
            if (conn.responseCode != 200) {
                Log.i("Multimediapp", "Actualizaciones: GitHub respondió ${conn.responseCode}")
                return null
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            val assets = json.optJSONArray("assets")
            var apk: String? = null
            for (i in 0 until (assets?.length() ?: 0)) {
                val a = assets!!.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", true)) { apk = a.optString("browser_download_url"); break }
            }
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (apk.isNullOrEmpty() || !isNewer(tag, currentVersion(ctx))) {
                prefs.edit().remove("version").remove("url").apply()
                null
            } else {
                val r = Release(tag.trimStart('v', 'V'), apk)
                prefs.edit().putString("version", r.version).putString("url", r.apkUrl).apply()
                r
            }
        } catch (e: Exception) {
            Log.i("Multimediapp", "Actualizaciones: no se pudo comprobar (${e.message})")
            null
        }
    }

    /** Última versión nueva encontrada, si sigue siendo más nueva que la instalada. */
    fun pending(ctx: Context): Release? {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = prefs.getString("version", null) ?: return null
        val url = prefs.getString("url", null) ?: return null
        return if (isNewer(v, currentVersion(ctx))) Release(v, url) else null
    }

    /** Notificación "Hay una versión nueva" (una vez por versión). */
    fun notify(ctx: Context, r: Release) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("notified", null) == r.version) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_UPDATE, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(NOTIF_ID, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Multimediapp ${r.version} disponible")
            .setContentText("Pulsa para actualizar")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
        prefs.edit().putString("notified", r.version).apply()
    }

    /** Descarga el APK. Llamar fuera del hilo principal; [progress] recibe 0–100 (o -1 si no se sabe). */
    fun download(ctx: Context, r: Release, progress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "Multimediapp-${r.version}.apk")
        val conn = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Multimediapp")
        }
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            out.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                var done = 0L; var last = -2
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    output.write(buf, 0, n); done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else -1
                    if (pct != last) { last = pct; progress(pct) }
                }
            }
        }
        return out
    }

    /** ¿Puede esta app abrir el instalador? (Android 8+: permiso "Instalar apps desconocidas"). */
    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Pantalla de Ajustes para permitir que la app instale actualizaciones. */
    fun openInstallSettings(activity: Activity): Boolean = try {
        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
        true
    } catch (_: Exception) { false }

    /** Abre el instalador de Android con el APK descargado. */
    fun install(activity: Activity, apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", apk)
        activity.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
