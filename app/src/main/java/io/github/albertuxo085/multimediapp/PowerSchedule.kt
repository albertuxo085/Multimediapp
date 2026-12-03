/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Horario de la tele: la pone en reposo a una hora y la despierta a otra, sin otro equipo.
 * - Reposo: DevicePolicyManager.lockNow() (la app tiene que ser administrador del dispositivo).
 * - Encendido: alarma de Android (setAlarmClock) + wakelock que enciende la pantalla.
 * Funciona solo si en reposo la tele mantiene Android en suspensión (no apagado del todo).
 */
object PowerSchedule {

    private const val TAG = "Multimediapp"
    private const val PREFS = "horario"
    const val ACTION_ON = "io.github.albertuxo085.multimediapp.ENCENDER"
    const val ACTION_OFF = "io.github.albertuxo085.multimediapp.APAGAR"

    data class Config(
        val enabled: Boolean,
        val on: String,                 // "HH:MM"
        val off: String,                // "HH:MM"
        val days: Set<Int>              // Calendar.MONDAY…SUNDAY
    )

    private val WEEKDAYS = setOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY)

    fun load(ctx: Context): Config {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val days = p.getString("days", null)?.split(",")?.mapNotNull { it.toIntOrNull() }?.toSet() ?: WEEKDAYS
        return Config(p.getBoolean("enabled", false), p.getString("on", "08:00")!!, p.getString("off", "20:00")!!, days)
    }

    fun save(ctx: Context, c: Config) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", c.enabled).putString("on", c.on).putString("off", c.off)
            .putString("days", c.days.sorted().joinToString(",")).apply()
        schedule(ctx)
    }

    fun parseTime(s: String): Pair<Int, Int>? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(s.trim()) ?: return null
        val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        return if (h in 0..23 && min in 0..59) h to min else null
    }

    // ---------- Administrador del dispositivo (para poder poner la tele en reposo) ----------

    fun adminComponent(ctx: Context) = ComponentName(ctx, AdminReceiver::class.java)

    fun isAdmin(ctx: Context): Boolean =
        (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isAdminActive(adminComponent(ctx))

    fun adminAdbCommand(ctx: Context) =
        "adb shell dpm set-active-admin ${ctx.packageName}/${AdminReceiver::class.java.name}"

    /** Pone la tele en reposo. */
    fun sleepNow(ctx: Context): Boolean {
        if (!isAdmin(ctx)) { Log.w(TAG, "Horario: no se puede apagar, falta el permiso de administrador"); return false }
        Log.i(TAG, "Horario: poniendo la tele en reposo")
        (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).lockNow()
        return true
    }

    /** Enciende la pantalla y abre la app. */
    @Suppress("DEPRECATION")
    fun wakeNow(ctx: Context) {
        Log.i(TAG, "Horario: encendiendo la tele")
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "Multimediapp:horario"
        )
        wl.acquire(30_000)
        // Abrir la app un momento después de que la pantalla se haya encendido
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { Log.w(TAG, "Horario: no se pudo abrir la app", e) }
        }, 3_000)
    }

    // ---------- Alarmas ----------

    private fun pending(ctx: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(ctx, code, Intent(ctx, PowerReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Próximo momento (ms) a la hora [hhmm] en uno de los [days], después de [from]. */
    fun next(hhmm: String, days: Set<Int>, from: Long = System.currentTimeMillis()): Long? {
        val (h, m) = parseTime(hhmm) ?: return null
        if (days.isEmpty()) return null
        val c = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        repeat(8) {
            if (c.timeInMillis > from && c.get(Calendar.DAY_OF_WEEK) in days) return c.timeInMillis
            c.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }

    private fun setAlarm(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // setAlarmClock es la alarma que más fuerza tiene para despertar al dispositivo
        val show = PendingIntent.getActivity(ctx, 9, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        try {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
        } catch (e: SecurityException) {
            // Sin permiso de alarmas exactas: alarma normal que también despierta
            Log.w(TAG, "Horario: sin alarmas exactas, se usa una alarma normal", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /** Programa (o quita) las próximas alarmas de encendido y apagado según la configuración. */
    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pOn = pending(ctx, ACTION_ON, 1); val pOff = pending(ctx, ACTION_OFF, 2)
        am.cancel(pOn); am.cancel(pOff)
        val c = load(ctx)
        if (!c.enabled) { Log.i(TAG, "Horario: desactivado"); return }
        next(c.on, c.days)?.let { setAlarm(ctx, it, pOn) }
        next(c.off, c.days)?.let { setAlarm(ctx, it, pOff) }
        Log.i(TAG, "Horario: encender ${c.on}, apagar ${c.off}, días ${c.days.sorted()}")
    }

    /** Prueba: reposo ahora y encendido dentro de [minutes] minutos. */
    fun test(ctx: Context, minutes: Int = 2): Boolean {
        if (!isAdmin(ctx)) return false
        setAlarm(ctx, System.currentTimeMillis() + minutes * 60_000L, pending(ctx, ACTION_ON, 3))
        Handler(Looper.getMainLooper()).postDelayed({ sleepNow(ctx) }, 3_000)
        return true
    }

    fun toJson(ctx: Context): JSONObject {
        val c = load(ctx)
        return JSONObject()
            .put("enabled", c.enabled).put("on", c.on).put("off", c.off)
            .put("days", JSONArray(c.days.sorted()))
            .put("admin", isAdmin(ctx))
            .put("adminCmd", adminAdbCommand(ctx))
            .put("nextOn", if (c.enabled) next(c.on, c.days) ?: 0 else 0)
            .put("nextOff", if (c.enabled) next(c.off, c.days) ?: 0 else 0)
    }
}

/** Recibe las alarmas del horario. */
class PowerReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            PowerSchedule.ACTION_ON -> PowerSchedule.wakeNow(ctx.applicationContext)
            PowerSchedule.ACTION_OFF -> PowerSchedule.sleepNow(ctx)
        }
        PowerSchedule.schedule(ctx)   // programa la siguiente
    }
}

/** Permiso de administrador del dispositivo: solo se usa para "bloquear pantalla" (poner la tele en reposo). */
class AdminReceiver : DeviceAdminReceiver()
