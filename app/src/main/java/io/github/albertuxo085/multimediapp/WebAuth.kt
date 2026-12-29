/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Acceso a la web de gestión, configurable desde la propia web la primera vez:
 *  - UNSET: recién instalada; la web muestra la pantalla de configuración inicial.
 *  - OPEN: (versiones anteriores) sin usuario. Ya no se permite: al arrancar pasa a UNSET y obliga a crear usuario.
 *  - PASSWORD: un usuario y contraseña. Se guarda solo el hash PBKDF2-HMAC-SHA256 (20 000 iteraciones) con sal.
 * El usuario creado en la configuración inicial es el administrador: puede todo y, desde la web, crea más usuarios
 * eligiendo los permisos (Perm) de cada uno. Solo él gestiona usuarios.
 * Restablecer (volver a UNSET) solo se puede hacer desde la tele, con el botón "Acceso web".
 */
object WebAuth {

    enum class Mode { UNSET, OPEN, PASSWORD }

    /** Lo que se puede permitir a cada usuario. Ver y descargar va incluido en las unidades (USB, INTERNAL). */
    enum class Perm { USB, INTERNAL, UPLOAD, MODIFY, DELETE, PLAY, SCHEDULE }

    /** Usuario conectado y lo que puede hacer. */
    class Account(val user: String, val admin: Boolean, val perms: Set<Perm>) {
        fun can(p: Perm) = admin || p in perms
    }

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
        // El acceso sin contraseña ya no existe: quien lo tuviera debe crear un usuario
        if (mode() == Mode.OPEN) prefs.edit().clear().apply()
    }

    fun mode(): Mode = try { Mode.valueOf(prefs.getString("mode", Mode.UNSET.name)!!) } catch (_: Exception) { Mode.UNSET }

    /** Nombre del usuario configurado (modo PASSWORD), tal como se escribió. */
    fun configuredUser(): String? = prefs.getString("user", null)

    /** Devuelve null si va bien, o el motivo del error. */
    @Synchronized
    fun setupPassword(user: String, password: String): String? {
        if (mode() != Mode.UNSET) return "El acceso ya está configurado. Para cambiarlo, restablécelo desde la tele."
        val u = user.trim()
        check(u, password)?.let { return it }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        prefs.edit()
            .putString("mode", Mode.PASSWORD.name)
            .putString("user", u)
            .putString("salt", hex(salt))
            .putString("hash", hex(derive(password, salt)))
            .apply()
        return null
    }

    private fun check(user: String, password: String): String? = when {
        user.isEmpty() || user.length > 32 || user.any { it.isISOControl() } -> "Usuario no válido (de 1 a 32 caracteres)"
        password.length < 6 || password.length > 128 -> "La contraseña debe tener al menos 6 caracteres"
        else -> null
    }

    // ---------- Usuarios con permisos (los gestiona el administrador) ----------

    /** Usuario guardado, con el hash de su contraseña. */
    private class Stored(val account: Account, val salt: String, val hash: String)

    private fun stored(): List<Stored> {
        val a = JSONArray(prefs.getString("users", null) ?: return emptyList())
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val p = o.getJSONArray("perms")
            val perms = (0 until p.length()).mapNotNull { perm(p.getString(it)) }.toSet()
            Stored(Account(o.getString("user"), false, perms), o.getString("salt"), o.getString("hash"))
        }
    }

    private fun store(list: List<Stored>) {
        val a = JSONArray(list.map { u ->
            JSONObject().put("user", u.account.user).put("salt", u.salt).put("hash", u.hash)
                .put("perms", JSONArray(u.account.perms.map { it.name.lowercase() }))
        })
        prefs.edit().putString("users", a.toString()).apply()
    }

    fun perm(name: String): Perm? = Perm.values().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    /** Usuarios creados por el administrador (sin contarlo a él). */
    @Synchronized
    fun users(): List<Account> = stored().map { it.account }.sortedBy { it.user.lowercase() }

    /**
     * Crea un usuario (create) o cambia los permisos y, si no va vacía, la contraseña de uno que ya existe.
     * Los permisos nuevos valen al momento; al cambiar la contraseña se cierran sus sesiones.
     * Devuelve null si va bien, o el motivo del error.
     */
    @Synchronized
    fun saveUser(create: Boolean, user: String, password: String, perms: Set<Perm>): String? {
        if (mode() != Mode.PASSWORD) return "Primero hay que crear el administrador"
        val u = user.trim()
        val all = stored()
        val old = all.firstOrNull { it.account.user.equals(u, ignoreCase = true) }
        if (create && (old != null || u.equals(configuredUser(), ignoreCase = true))) return "Ya existe un usuario con ese nombre"
        if (!create && old == null) return "El usuario no existe"
        if (create || password.isNotEmpty()) check(u, password)?.let { return it }
        if (Perm.USB !in perms && Perm.INTERNAL !in perms) return "Elige al menos una unidad: USB o almacenamiento interno"
        val account = Account(old?.account?.user ?: u, false, perms)
        val new = if (old != null && password.isEmpty()) Stored(account, old.salt, old.hash) else {
            val salt = ByteArray(16).also { random.nextBytes(it) }
            Stored(account, hex(salt), hex(derive(password, salt)))
        }
        store(all.filter { it !== old } + new)
        if (password.isNotEmpty()) closeSessions(account.user)
        return null
    }

    /** Quita un usuario y cierra sus sesiones. Devuelve false si no existe. */
    @Synchronized
    fun removeUser(user: String): Boolean {
        val all = stored()
        val old = all.firstOrNull { it.account.user.equals(user.trim(), ignoreCase = true) } ?: return false
        store(all.filter { it !== old })
        closeSessions(old.account.user)
        return true
    }

    private fun closeSessions(user: String) { sessions.entries.removeIf { it.value.user == user } }

    /** Cuenta con ese nombre tal como está guardada ahora, o null si ya no existe. */
    @Synchronized
    private fun account(user: String): Account? =
        if (user == configuredUser()) Account(user, true, emptySet())
        else stored().firstOrNull { it.account.user == user }?.account

    /** Vuelve a la configuración inicial y cierra todas las sesiones. Solo desde la tele. */
    @Synchronized
    fun reset() {
        prefs.edit().clear().apply()
        sessions.clear()
        fails.clear()
    }

    /** Usuario de la sesión, o null si no hay sesión válida (en modo OPEN siempre hay acceso). */
    fun accountFor(token: String?): Account? {
        when (mode()) {
            Mode.OPEN -> return Account("Acceso libre", true, emptySet())
            Mode.UNSET -> return null
            Mode.PASSWORD -> Unit
        }
        if (token.isNullOrEmpty()) return null
        val s = sessions[token] ?: return null
        if (System.currentTimeMillis() > s.expires) { sessions.remove(token); return null }
        return account(s.user)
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
        val account = verify(user.trim(), password)
        if (account == null) {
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
        sessions[token] = Session(account.user, System.currentTimeMillis() + SESSION_MS)
        return token to account.user
    }

    /** Comprueba usuario y contraseña contra el administrador y los demás usuarios. */
    @Synchronized
    private fun verify(user: String, password: String): Account? {
        val admin = configuredUser() ?: return null
        val u = if (admin.equals(user, ignoreCase = true))
            Stored(Account(admin, true, emptySet()), prefs.getString("salt", null) ?: return null, prefs.getString("hash", null) ?: return null)
        else stored().firstOrNull { it.account.user.equals(user, ignoreCase = true) } ?: return null
        return u.account.takeIf { MessageDigest.isEqual(derive(password, unhex(u.salt)), unhex(u.hash)) }
    }

    fun logout(token: String?) { if (token != null) sessions.remove(token) }

    private fun derive(password: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)).encoded

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
