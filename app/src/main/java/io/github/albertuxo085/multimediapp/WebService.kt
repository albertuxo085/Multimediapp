/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Mantiene la web de gestión del pendrive funcionando en segundo plano. */
class WebService : Service() {

    companion object {
        private const val CHANNEL = "web"
        private const val NOTIF_ID = 1

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, WebService::class.java))
            } catch (e: Exception) {
                Log.e("Multimediapp", "No se pudo arrancar la web", e)
            }
        }
    }

    private var server: WebServer? = null
    private var updates: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerReceiver(Playback.screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        if (server == null) {
            try {
                server = WebServer(applicationContext).also { it.start(60_000, true) }
                Log.i("Multimediapp", "Web activa en ${WebServer.url() ?: "puerto ${WebServer.PORT}"}")
            } catch (e: Exception) {
                Log.e("Multimediapp", "No se pudo abrir el puerto ${WebServer.PORT}", e)
            }
        }
        if (updates == null) {
            // Busca versiones nuevas al minuto de arrancar y después una vez al día
            updates = Thread {
                try {
                    Thread.sleep(60_000)
                    while (true) {
                        Updater.check(applicationContext)?.let { Updater.notify(applicationContext, it) }
                        Thread.sleep(24 * 60 * 60 * 1000L)
                    }
                } catch (_: InterruptedException) { }
            }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(Playback.screenOn)
        server?.stop()
        server = null
        updates?.interrupt()
        updates = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Web de gestión", NotificationManager.IMPORTANCE_MIN))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Multimediapp")
            .setContentText("Gestión web: ${WebServer.url() ?: "sin red"}")
            .setOngoing(true)
            .build()
    }
}

/** Arranca la web al encender la tele, aunque no haya pendrive. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            WebService.start(context)
        }
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Playback.onBoot(context)
        // Al arrancar, al actualizar la app o si cambia la hora: volver a programar el horario
        PowerSchedule.schedule(context)
    }
}
