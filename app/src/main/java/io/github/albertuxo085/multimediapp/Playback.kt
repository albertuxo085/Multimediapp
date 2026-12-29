/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Reproducción automática y mando a distancia desde la web.
 * Con "empezar solos" activado, los vídeos arrancan cuando se abre la app, se conecta el USB o se enciende la tele.
 */
object Playback {

    private const val TAG = "Multimediapp"
    private const val AUTOPLAY_DEFAULT = false
    private const val BOOT_DELAY_MS = 20_000L      // al arrancar: después de que el lanzador haya tomado la pantalla
    private const val SCREEN_ON_DELAY_MS = 5_000L
    private const val MAX_DEPTH = 3

    private val main = Handler(Looper.getMainLooper())

    /** Reproductor en pantalla, o null. Solo se usa en el hilo principal. */
    var player: PlayerActivity? = null

    /** Carpeta que se quedó sin vídeos mientras se reproducía: al subir otro, se reanuda. Solo hilo principal. */
    var emptied: File? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("playback", Context.MODE_PRIVATE)

    fun autoplay(ctx: Context): Boolean = prefs(ctx).getBoolean("autoplay", AUTOPLAY_DEFAULT)

    /** Carpeta elegida para arrancar, o "" si es automática. */
    fun chosenFolder(ctx: Context): String = prefs(ctx).getString("folder", "").orEmpty()

    fun save(ctx: Context, autoplay: Boolean, folder: String) {
        prefs(ctx).edit().putBoolean("autoplay", autoplay).putString("folder", folder).apply()
    }

    fun playable(dir: File): List<Entry> = UsbStorage.list(dir).filter { it.isPlayable }

    /** Carpeta con la que arrancar: la elegida si tiene vídeos; si no, la primera que los tenga (antes USB que interno). */
    fun startFolder(ctx: Context): File? {
        val roots = UsbStorage.findRoots(ctx)
        chosenFolder(ctx).takeIf { it.isNotEmpty() }?.let { File(it) }
            ?.takeIf { it.isDirectory && UsbStorage.rootOf(it, roots) != null && playable(it).isNotEmpty() }
            ?.let { return it }
        for (root in roots) {
            var level = listOf(root)
            repeat(MAX_DEPTH) {
                level.firstOrNull { playable(it).isNotEmpty() }?.let { return it }
                level = level.flatMap { d -> UsbStorage.list(d).filter { it.type == EntryType.FOLDER }.map { it.file } }
            }
        }
        return null
    }

    /** Android 10+ solo deja abrir la app desde segundo plano con "Mostrar sobre otras apps". */
    fun canOpen(ctx: Context): Boolean = Build.VERSION.SDK_INT < 29 || UsbStorage.canAutoOpen(ctx)

    /** Abre la app; con [play] reproduce esa carpeta (o esa carpeta empezando por ese archivo). */
    fun open(ctx: Context, play: File? = null) {
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (play != null) putExtra(MainActivity.EXTRA_PLAY, play.path)
            })
        } catch (e: Exception) { Log.w(TAG, "No se pudo abrir la app", e) }
    }

    /** Pasado [delay], abre la app si "empezar solos" está activado y no se está reproduciendo ya. */
    private fun openLater(ctx: Context, delay: Long, why: String) {
        if (!autoplay(ctx)) return
        val app = ctx.applicationContext
        main.removeCallbacksAndMessages(this)
        main.postAtTime({
            if (player == null && startFolder(app) != null) { Log.i(TAG, "Reproducción automática: $why"); open(app) }
        }, this, android.os.SystemClock.uptimeMillis() + delay)
    }

    fun onBoot(ctx: Context) = openLater(ctx, BOOT_DELAY_MS, "tele arrancada")

    /** Aviso de pantalla encendida (solo se puede recibir registrado en marcha: lo hace WebService). */
    val screenOn = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) = openLater(ctx, SCREEN_ON_DELAY_MS, "pantalla encendida")
    }

    /** Ejecuta en el hilo principal y espera el resultado (las peticiones web llegan en otros hilos). */
    fun <T> onMain(block: () -> T): T {
        val task = FutureTask(block)
        main.post(task)
        return task.get(3, TimeUnit.SECONDS)
    }
}
