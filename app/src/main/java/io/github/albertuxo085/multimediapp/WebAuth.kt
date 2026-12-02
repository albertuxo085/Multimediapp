/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Acceso a la web de gestión, configurable desde la propia web la primera vez:
 *  - UNSET: recién instalada; la web muestra la pantalla de configuración inicial.
 *  - OPEN: sin usuario; cualquiera de la red local puede entrar.
 *  - PASSWORD: un usuario y contraseña. Se guarda solo el hash PBKDF2-HMAC-SHA256 (20 000 iteraciones) con sal.
 * Restablecer (volver a UNSET) solo se puede hacer desde la tele, con el botón "Acceso web".
 */
object WebAuth {

    enum class Mode { UNSET, OPEN, PASSWORD }

    const val COOKIE = "mmapp_sid"
    const val SESSION_MS = 12 * 60 * 60 * 1000L          // 12 horas
    private const val MAX_FAILS = 5
    private const val LOCK_MS = 5 * 60 * 1000L           // bloqueo de 5 minutos
    private const val ITERATIONS = 20_000

    private lateinit var prefs: SharedPreferences

    private class Session(val user: String, val expires: Long)
    private class Fails(var count: Int, var lockedUntil: Long)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val fails = ConcurrentHashMap<String, Fails>()
    private val random = SecureRandom()

    fun init(ctx: Context) {
        if (!::prefs.isInitialized) prefs = ctx.applicationContext.getSharedPreferences("web_access", Context.MODE_PRIVATE)
    }

    fun mode(): Mode = try { Mode.valueOf(prefs.getString("mode", Mode.UNSET.name)!!) } catch (_: Exception) { Mode.UNSET }

    /** Nombre del usuario configurado (modo PASSWORD), tal como se escribió. */
    fun configuredUser(): String? = prefs.getString("user", null)

    @Synchronized
    fun setupOpen(): Boolean {
        if (mode() != Mode.UNSET) return false
        prefs.edit().putString("mode", Mode.OPEN.name).remove("user").remove("salt").remove("hash").apply()
        return true
    }

    /** Devuelve null si va bien, o el motivo del error. */
    @Synchronized
    fun setupPassword(user: String, password: String): String? {
        if (mode() != Mode.UNSET) return "El acceso ya está configurado. Para cambiarlo, restablécelo desde la tele."
        val u = user.trim()
        if (u.isEmpty() || u.length > 32 || u.any { it.isISOControl() }) return "Usuario no válido (de 1 a 32 caracteres)"
        if (password.length < 6 || password.length > 128) return "La contraseña debe tener al menos 6 caracteres"
        val salt = ByteArray(16).also { random.nextBytes(it) }
        prefs.edit()
            .putString("mode", Mode.PASSWORD.name)
            .putString("user", u)
            .putString("salt", hex(salt))
            .putString("hash", hex(derive(password, salt)))
            .apply()
        return null
    }

    /** Vuelve a la configuración inicial y cierra todas las sesiones. Solo desde la tele. */
    @Synchronized
    fun reset() {
        prefs.edit().clear().apply()
        sessions.clear()
        fails.clear()
    }

    /** Usuario de la sesión, o null si no hay sesión válida (en modo OPEN siempre hay acceso). */
    fun userFor(token: String?): String? {
        when (mode()) {
            Mode.OPEN -> return "Acceso libre"
            Mode.UNSET -> return null
            Mode.PASSWORD -> Unit
        }
        if (token.isNullOrEmpty()) return null
        val s = sessions[token] ?: return null
        if (System.currentTimeMillis() > s.expires) { sessions.remove(token); return null }
        return s.user
    }

    /** Minutos de bloqueo que le quedan a una IP (0 = puede intentarlo). */
    fun lockedMinutes(ip: String): Long {
        val f = fails[ip] ?: return 0
        val left = f.lockedUntil - System.currentTimeMillis()
        return if (left > 0) (left + 59_999) / 60_000 else 0
    }

    /** Devuelve (token, usuario) si usuario y contraseña son correctos; null si no. */
    fun login(ip: String, user: String, password: String): Pair<String, String>? {
        if (mode() != Mode.PASSWORD) return null
        val stored = configuredUser() ?: return null
        val salt = prefs.getString("salt", null)
        val hash = prefs.getString("hash", null)
        val ok = salt != null && hash != null && stored.equals(user.trim(), ignoreCase = true) &&
            MessageDigest.isEqual(derive(password, unhex(salt)), unhex(hash))
        if (!ok) {
            val f = fails.getOrPut(ip) { Fails(0, 0) }
            synchronized(f) {
                f.count++
                if (f.count >= MAX_FAILS) { f.lockedUntil = System.currentTimeMillis() + LOCK_MS; f.count = 0 }
            }
            return null
        }
        fails.remove(ip)
        sessions.entries.removeIf { System.currentTimeMillis() > it.value.expires }
        val token = ByteArray(24).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sessions[token] = Session(stored, System.currentTimeMillis() + SESSION_MS)
        return token to stored
    }

    fun logout(token: String?) { if (token != null) sessions.remove(token) }

    private fun derive(password: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)).encoded

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
