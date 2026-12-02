/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Se dispara cuando Android monta un pendrive y abre la app en esa unidad.
 * En Android 10+ requiere el permiso "Mostrar sobre otras apps" para poder
 * abrir la actividad desde segundo plano.
 */
class UsbMountReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_MOUNTED) return
        val path = intent.data?.path ?: return
        if (path.contains("/emulated")) return
        Log.i("Multimediapp", "Pendrive montado: $path")
        try {
            context.startActivity(Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_PATH, path)
            })
        } catch (e: Exception) {
            Log.e("Multimediapp", "No se pudo abrir la app", e)
        }
    }
}
