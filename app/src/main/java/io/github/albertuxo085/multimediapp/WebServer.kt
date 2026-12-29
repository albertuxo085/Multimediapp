/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArraySet
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Avisos dentro de la app cuando cambian los archivos de una carpeta (subida o borrado por web). */
object FileEvents {
    private val listeners = CopyOnWriteArraySet<(File) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    fun add(l: (File) -> Unit) { listeners.add(l) }
    fun remove(l: (File) -> Unit) { listeners.remove(l) }
    fun changed(dir: File) { main.post { listeners.forEach { it(dir) } } }
}

/**
 * Web de gestión del pendrive: ver, subir y borrar archivos desde un navegador de la red local.
 * Solo acepta conexiones de direcciones privadas (LAN) y solo dentro de los pendrives y del almacenamiento interno.
 */
class WebServer(private val ctx: Context, port: Int = PORT) : NanoHTTPD(port) {

    companion object {
        const val PORT = 8080
        private const val TAG = "Multimediapp"

        /** IPv4 local de la tele (Wi-Fi o Ethernet), o null si no hay red. */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }

        fun url(): String? = localIp()?.let { "http://$it:$PORT" }
    }

    override fun serve(s: IHTTPSession): Response {
        if (!isLan(s.remoteIpAddress)) return text(Response.Status.FORBIDDEN, "Solo desde la red local")
        return try {
            WebAuth.init(ctx)
            val mode = WebAuth.mode()
            // Rutas públicas: logo, configuración inicial y acceso
            when {
                s.method == Method.GET && s.uri == "/logo.png" -> return logo()
                s.method == Method.GET && s.uri == "/api/state" -> return json(JSONObject().put("mode", mode.name.lowercase()))
                s.method == Method.GET && s.uri == "/setup" ->
                    return if (mode == WebAuth.Mode.UNSET) asset("web/setup.html") else redirect("/")
                s.method == Method.POST && s.uri == "/api/setup" -> return setup(s)
                s.method == Method.GET && s.uri == "/login" ->
                    return if (mode == WebAuth.Mode.PASSWORD) asset("web/login.html") else redirect("/")
                s.method == Method.POST && s.uri == "/api/login" -> return login(s)
                s.method == Method.POST && s.uri == "/api/logout" -> return logout(s)
            }
            // Recién instalada: primero hay que elegir cómo se accede
            if (mode == WebAuth.Mode.UNSET) {
                return if (s.uri.startsWith("/api/")) error(Response.Status.FORBIDDEN, "Falta la configuración inicial") else redirect("/setup")
            }
            // Con contraseña, todo lo demás exige sesión iniciada (sin contraseña, accountFor() siempre deja pasar)
            val account = WebAuth.accountFor(s.cookies.read(WebAuth.COOKIE))
            if (account == null) {
                return if (s.uri.startsWith("/api/")) error(Response.Status.UNAUTHORIZED, "Sesión caducada: vuelve a entrar")
                else redirect("/login")
            }
            current.set(account)
            denied(account, s.uri)?.let { return error(Response.Status.FORBIDDEN, it) }
            when {
                s.method == Method.GET && (s.uri == "/" || s.uri == "/index.html") -> page()
                s.method == Method.GET && s.uri == "/api/me" -> json(JSONObject().put("user", account.user)
                    .put("admin", account.admin).put("perms", perms(account)).put("mode", mode.name.lowercase()))
                s.method == Method.GET && s.uri == "/api/list" -> list(s.parms["path"].orEmpty())
                s.method == Method.GET && s.uri == "/api/download" -> download(s.parms["path"].orEmpty())
                s.method == Method.GET && s.uri == "/api/zip" -> zip(s.parms["path"].orEmpty())
                s.method == Method.GET && s.uri == "/api/thumb" -> thumb(s.parms["path"].orEmpty())
                s.method == Method.PUT && s.uri == "/api/upload" -> upload(s)
                s.method == Method.POST && s.uri == "/api/delete" -> delete(s.parms["path"].orEmpty())
                s.method == Method.POST && s.uri == "/api/rename" -> rename(s.parms["path"].orEmpty(), s.parms["name"].orEmpty())
                s.method == Method.POST && s.uri == "/api/mkdir" -> mkdir(s.parms["dir"].orEmpty(), s.parms["name"].orEmpty())
                s.method == Method.GET && s.uri == "/api/play" -> json(playState())
                s.method == Method.POST && s.uri == "/api/play" -> play(s)
                s.method == Method.POST && s.uri == "/api/play/config" -> savePlayConfig(s)
                s.method == Method.GET && s.uri == "/api/schedule" -> json(PowerSchedule.toJson(ctx))
                s.method == Method.POST && s.uri == "/api/schedule" -> saveSchedule(s)
                s.method == Method.POST && s.uri == "/api/schedule/test" -> testSchedule()
                s.method == Method.GET && s.uri == "/api/users" -> users()
                s.method == Method.POST && s.uri == "/api/users" -> saveUser(s)
                s.method == Method.POST && s.uri == "/api/users/delete" -> deleteUser(s)
                else -> text(Response.Status.NOT_FOUND, "No encontrado")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error web en ${s.uri}", e)
            error(Response.Status.INTERNAL_ERROR, e.message ?: "Error interno")
        }
    }

    // ---------- Rutas ----------

    private val current = ThreadLocal<WebAuth.Account>()
    private fun who() = current.get()?.user ?: "?"

    /** Motivo por el que esta cuenta no puede usar una ruta, o null si puede. Las unidades se limitan en roots(). */
    private fun denied(a: WebAuth.Account, uri: String): String? {
        if (uri.startsWith("/api/users")) return if (a.admin) null else "Solo el administrador gestiona los usuarios"
        val need = when {
            uri == "/api/upload" || uri == "/api/mkdir" -> WebAuth.Perm.UPLOAD
            uri == "/api/rename" -> WebAuth.Perm.MODIFY
            uri == "/api/delete" -> WebAuth.Perm.DELETE
            uri.startsWith("/api/play") -> WebAuth.Perm.PLAY
            uri.startsWith("/api/schedule") -> WebAuth.Perm.SCHEDULE
            else -> return null
        }
        return if (a.can(need)) null else "Tu usuario no tiene permiso para esto"
    }

    private fun perms(a: WebAuth.Account) = JSONArray(WebAuth.Perm.values().filter { a.can(it) }.map { it.name.lowercase() })

    private fun page() = asset("web/index.html")

    private fun asset(name: String): Response {
        val html = ctx.assets.open(name).bufferedReader().use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun login(s: IHTTPSession): Response {
        s.parseBody(HashMap())   // lee el formulario (user, pass) del cuerpo del POST
        val ip = s.remoteIpAddress ?: "?"
        WebAuth.lockedMinutes(ip).let { if (it > 0) return error(Response.Status.FORBIDDEN, "Demasiados intentos fallidos. Espera $it min.") }
        val r = WebAuth.login(ip, s.parms["user"].orEmpty(), s.parms["pass"].orEmpty())
        if (r == null) {
            Log.w(TAG, "Web: acceso fallido de $ip (usuario '${s.parms["user"].orEmpty().take(30)}')")
            Thread.sleep(800)   // frena los intentos a ciegas
            val lock = WebAuth.lockedMinutes(ip)
            return error(Response.Status.UNAUTHORIZED,
                if (lock > 0) "Demasiados intentos fallidos. Espera $lock min." else "Usuario o contraseña incorrectos")
        }
        Log.i(TAG, "Web: acceso de ${r.second} desde $ip")
        val maxAge = WebAuth.SESSION_MS / 1000
        return json(JSONObject().put("ok", true).put("user", r.second)).apply {
            addHeader("Set-Cookie", "${WebAuth.COOKIE}=${r.first}; Path=/; Max-Age=$maxAge; HttpOnly; SameSite=Strict")
        }
    }

    private fun redirect(to: String): Response =
        newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER, "text/plain", "").apply { addHeader("Location", to) }

    /** Configuración inicial: crear usuario y contraseña. Solo mientras está sin configurar. */
    private fun setup(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        if (WebAuth.mode() != WebAuth.Mode.UNSET) return error(Response.Status.FORBIDDEN, "El acceso ya está configurado. Para cambiarlo, restablécelo desde la tele.")
        return when (s.parms["mode"]) {
            "password" -> {
                WebAuth.setupPassword(s.parms["user"].orEmpty(), s.parms["pass"].orEmpty())?.let { return error(Response.Status.BAD_REQUEST, it) }
                Log.i(TAG, "Web: configurada con usuario desde ${s.remoteIpAddress}")
                // Se entra directamente con la cuenta recién creada
                val r = WebAuth.login(s.remoteIpAddress ?: "?", s.parms["user"].orEmpty(), s.parms["pass"].orEmpty())
                json(JSONObject().put("ok", true)).apply {
                    if (r != null) addHeader("Set-Cookie", "${WebAuth.COOKIE}=${r.first}; Path=/; Max-Age=${WebAuth.SESSION_MS / 1000}; HttpOnly; SameSite=Strict")
                }
            }
            else -> error(Response.Status.BAD_REQUEST, "Modo no válido")
        }
    }

    private fun logout(s: IHTTPSession): Response {
        WebAuth.logout(s.cookies.read(WebAuth.COOKIE))
        return json(JSONObject().put("ok", true)).apply {
            addHeader("Set-Cookie", "${WebAuth.COOKIE}=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
        }
    }

    private fun logo(): Response {
        val bytes = ctx.resources.openRawResource(R.drawable.logo).use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, "image/png", bytes.inputStream(), bytes.size.toLong())
    }

    private fun list(path: String): Response {
        val roots = roots()
        val out = JSONObject()
        out.put("roots", JSONArray(roots.map { JSONObject().put("name", UsbStorage.label(it)).put("path", it.path) }))
        val dir = when {
            path.isNotEmpty() -> resolve(path) ?: return error(Response.Status.BAD_REQUEST, "Ruta no válida")
            roots.size == 1 -> roots[0]
            else -> null
        }
        if (dir == null) return json(out.put("path", "").put("entries", JSONArray()))
        if (!dir.isDirectory) return error(Response.Status.NOT_FOUND, "La carpeta no existe")

        val root = UsbStorage.rootOf(dir, roots)!!
        val st = StatFs(root.path)
        out.put("path", dir.path)
            .put("display", UsbStorage.shortName(root) + dir.path.removePrefix(root.path).ifEmpty { "/" })
            .put("parent", if (dir.path == root.path) (if (roots.size > 1) "" else null) else dir.parent)
            .put("free", st.availableBytes)
            .put("total", st.totalBytes)
        val entries = JSONArray()
        for (e in UsbStorage.list(dir, includeOther = true)) {
            entries.put(JSONObject()
                .put("name", e.file.name)
                .put("path", e.file.path)
                .put("type", e.type.name.lowercase())
                .put("size", if (e.file.isFile) e.file.length() else 0)
                .put("modified", e.file.lastModified()))
        }
        return json(out.put("entries", entries))
    }

    private fun upload(s: IHTTPSession): Response {
        val dir = resolve(s.parms["dir"].orEmpty())?.takeIf { it.isDirectory }
            ?: return error(Response.Status.BAD_REQUEST, "Carpeta no válida")
        val name = cleanName(s.parms["name"].orEmpty()) ?: return error(Response.Status.BAD_REQUEST, "Nombre no válido")
        val len = s.headers["content-length"]?.toLongOrNull() ?: return error(Response.Status.BAD_REQUEST, "Falta el tamaño")
        if (StatFs(dir.path).availableBytes < len + 1_000_000) return error(Response.Status.BAD_REQUEST, "No hay espacio suficiente en la unidad")

        // Reemplazar un archivo que ya existe es modificarlo
        if (File(dir, name).exists() && current.get()?.can(WebAuth.Perm.MODIFY) != true)
            return error(Response.Status.FORBIDDEN, "Ya existe un archivo con ese nombre y tu usuario no puede reemplazarlo")

        // Se escribe en un archivo oculto y se renombra al terminar: la tele no ve vídeos a medias
        val part = File(dir, ".$name.part")
        val dest = File(dir, name)
        var left = len
        try {
            FileOutputStream(part).use { out ->
                val buf = ByteArray(256 * 1024)
                val input = s.inputStream
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                out.fd.sync()
            }
            if (left > 0) throw IllegalStateException("Subida incompleta")
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) throw IllegalStateException("No se pudo guardar el archivo")
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        Log.i(TAG, "Web: ${who()} subió ${dest.path} ($len bytes)")
        FileEvents.changed(dir)
        return json(JSONObject().put("ok", true).put("name", name))
    }

    // Miniaturas JPEG para la vista de la web (caché en memoria; máx. 2 a la vez para no saturar la tele)
    private val thumbs = object : android.util.LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val thumbSlots = java.util.concurrent.Semaphore(2)

    private fun thumb(path: String): Response {
        val f = resolve(path)?.takeIf { it.isFile } ?: return error(Response.Status.NOT_FOUND, "El archivo no existe")
        val key = f.path + ":" + f.lastModified()
        val bytes = thumbs.get(key) ?: run {
            thumbSlots.acquire()
            try {
                thumbs.get(key) ?: ThumbLoader.thumbnail(f, UsbStorage.typeOf(f), 480, 270)?.let { bmp ->
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                    bmp.recycle()
                    out.toByteArray().also { thumbs.put(key, it) }
                }
            } finally { thumbSlots.release() }
        } ?: return error(Response.Status.NOT_FOUND, "Sin miniatura")
        val r = newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong())
        r.addHeader("Cache-Control", "max-age=86400")
        return r
    }

    /** Descarga de un archivo del pendrive al PC. */
    private fun download(path: String): Response {
        val f = resolve(path)?.takeIf { it.isFile } ?: return error(Response.Status.NOT_FOUND, "El archivo no existe")
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        val r = newFixedLengthResponse(Response.Status.OK, mime, f.inputStream(), f.length())
        attachment(r, f.name)
        Log.i(TAG, "Web: ${who()} descargó ${f.path}")
        return r
    }

    /** Nombre con acentos/espacios: versión ASCII de respaldo + versión UTF-8 (RFC 5987) */
    private fun attachment(r: Response, name: String) {
        val ascii = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        val utf8 = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        r.addHeader("Content-Disposition", "attachment; filename=\"$ascii\"; filename*=UTF-8''$utf8")
    }

    /**
     * Descarga de una carpeta con sus subcarpetas en un zip. Se genera al vuelo mientras se envía (no ocupa sitio en la
     * tele) y sin comprimir: los vídeos ya vienen comprimidos y así no se carga el procesador.
     */
    private fun zip(path: String): Response {
        val dir = resolve(path)?.takeIf { it.isDirectory } ?: return error(Response.Status.NOT_FOUND, "La carpeta no existe")
        val out = PipedOutputStream()
        var failure: IOException? = null
        val input = object : PipedInputStream(out, 256 * 1024) {
            // Si algo falla a medias se corta la conexión: el navegador da error en vez de guardar un zip incompleto
            private fun check(n: Int): Int { if (n < 0) failure?.let { throw it }; return n }
            override fun read(): Int = check(super.read())
            override fun read(b: ByteArray, off: Int, len: Int): Int = check(super.read(b, off, len))
        }
        thread(name = "zip") {
            try {
                val z = ZipOutputStream(out.buffered(64 * 1024))
                z.setLevel(Deflater.NO_COMPRESSION)
                addToZip(z, dir, dir.name)
                z.close()   // solo si ha ido bien: cerrarlo escribe el índice y el zip parecería completo
            } catch (e: Exception) {
                failure = e as? IOException ?: IOException(e)
                Log.w(TAG, "Web: zip de ${dir.path} interrumpido (${e.message})")
            } finally {
                try { out.close() } catch (_: IOException) { }
            }
        }
        Log.i(TAG, "Web: ${who()} descarga la carpeta ${dir.path}")
        return newChunkedResponse(Response.Status.OK, "application/zip", input).apply {
            attachment(this, dir.name + ".zip")
            closeConnection(true)
        }
    }

    /** Añade la carpeta con lo mismo que enseña la web (sin archivos ocultos ni del sistema). */
    private fun addToZip(z: ZipOutputStream, dir: File, name: String) {
        z.putNextEntry(ZipEntry("$name/").apply { time = dir.lastModified() })
        z.closeEntry()
        for (e in UsbStorage.list(dir, includeOther = true)) {
            val entry = "$name/${e.file.name}"
            if (e.type == EntryType.FOLDER) { addToZip(z, e.file, entry); continue }
            z.putNextEntry(ZipEntry(entry).apply { time = e.file.lastModified() })
            e.file.inputStream().use { it.copyTo(z, 256 * 1024) }
            z.closeEntry()
        }
    }

    private fun delete(path: String): Response {
        val f = resolve(path) ?: return error(Response.Status.BAD_REQUEST, "Ruta no válida")
        if (roots().any { it.path == f.path }) return error(Response.Status.BAD_REQUEST, "No se puede borrar la unidad")
        val ok = if (f.isDirectory) (f.list()?.isEmpty() == true && f.delete()) else f.delete()
        if (!ok) return error(Response.Status.BAD_REQUEST, if (f.isDirectory) "Solo se pueden borrar carpetas vacías" else "No se pudo borrar")
        Log.i(TAG, "Web: ${who()} borró ${f.path}")
        f.parentFile?.let { FileEvents.changed(it) }
        return json(JSONObject().put("ok", true))
    }

    /** Cambia el nombre de un archivo o carpeta dentro de la misma carpeta. */
    private fun rename(path: String, name: String): Response {
        val f = resolve(path)?.takeIf { it.exists() } ?: return error(Response.Status.NOT_FOUND, "El archivo no existe")
        if (roots().any { it.path == f.path }) return error(Response.Status.BAD_REQUEST, "No se puede renombrar la unidad")
        val n = cleanName(name) ?: return error(Response.Status.BAD_REQUEST, "Nombre no válido")
        val dir = f.parentFile ?: return error(Response.Status.BAD_REQUEST, "Ruta no válida")
        val dest = File(dir, n)
        if (dest.path == f.path) return json(JSONObject().put("ok", true))
        // En NTFS/FAT solo cambian mayúsculas: se pasa por un nombre temporal
        val sameIgnoringCase = dest.path.equals(f.path, ignoreCase = true)
        if (dest.exists() && !sameIgnoringCase) return error(Response.Status.BAD_REQUEST, "Ya existe un archivo con ese nombre")
        val ok = if (sameIgnoringCase) {
            val tmp = File(dir, ".renombrando_${System.currentTimeMillis()}")
            f.renameTo(tmp) && tmp.renameTo(dest)
        } else f.renameTo(dest)
        if (!ok) return error(Response.Status.BAD_REQUEST, "No se pudo cambiar el nombre")
        Log.i(TAG, "Web: ${who()} renombró ${f.path} -> ${dest.name}")
        FileEvents.changed(dir)
        return json(JSONObject().put("ok", true).put("name", n))
    }

    private fun mkdir(dirPath: String, name: String): Response {
        val dir = resolve(dirPath)?.takeIf { it.isDirectory } ?: return error(Response.Status.BAD_REQUEST, "Carpeta no válida")
        val n = cleanName(name) ?: return error(Response.Status.BAD_REQUEST, "Nombre no válido")
        val f = File(dir, n)
        if (!f.mkdir()) return error(Response.Status.BAD_REQUEST, "No se pudo crear la carpeta")
        FileEvents.changed(dir)
        return json(JSONObject().put("ok", true))
    }

    // ---------- Reproducción en la tele ----------

    /** Nombre para mostrar de una ruta; las de unidades sin permiso no se enseñan. */
    private fun display(path: String): String {
        val f = resolve(path) ?: return "Contenido de otra unidad"
        val root = UsbStorage.rootOf(f, roots())!!
        return UsbStorage.shortName(root) + f.path.removePrefix(root.path).ifEmpty { "/" }
    }

    private fun playState(): JSONObject {
        val st = Playback.onMain { Playback.player?.status() }
        val folder = Playback.chosenFolder(ctx)
        val o = JSONObject().put("autoplay", Playback.autoplay(ctx)).put("canOpen", Playback.canOpen(ctx))
            .put("folder", if (folder.isEmpty()) "" else display(folder))
        if (st != null) {
            val path = st.getString("path"); st.remove("path")
            o.put("playing", st.put("name", display(path)))
        }
        return o
    }

    private fun play(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        when (val cmd = s.parms["cmd"].orEmpty()) {
            "start" -> {
                val f = resolve(s.parms["path"].orEmpty())?.takeIf { it.exists() } ?: return error(Response.Status.BAD_REQUEST, "Ruta no válida")
                val dir = if (f.isDirectory) f else f.parentFile!!
                if (Playback.playable(dir).isEmpty()) return error(Response.Status.BAD_REQUEST, "No hay vídeos ni música en esa carpeta")
                if (!Playback.canOpen(ctx)) return error(Response.Status.BAD_REQUEST, "Falta el permiso «Mostrar sobre otras apps» en la tele")
                Playback.onMain { Playback.open(ctx, f) }
                Thread.sleep(1_500)   // lo que tarda en abrirse, para devolver ya el estado nuevo
            }
            "pause", "resume", "next", "prev", "stop" -> {
                if (!Playback.onMain { Playback.player?.also { it.command(cmd) } != null })
                    return error(Response.Status.BAD_REQUEST, "La tele no está reproduciendo nada")
                Thread.sleep(400)
            }
            else -> return error(Response.Status.BAD_REQUEST, "Orden no válida")
        }
        Log.i(TAG, "Web: ${who()} reproducción: ${s.parms["cmd"]} ${s.parms["path"].orEmpty()}")
        return json(playState())
    }

    /** "Empezar solos" (autoplay) y carpeta de arranque (folder; vacía = automática). Solo cambia lo que se envía. */
    private fun savePlayConfig(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        val auto = s.parms["autoplay"]?.let { it == "1" } ?: Playback.autoplay(ctx)
        val folder = when (val p = s.parms["folder"]) {
            null -> Playback.chosenFolder(ctx)
            "" -> ""
            else -> resolve(p)?.takeIf { it.isDirectory }?.path ?: return error(Response.Status.BAD_REQUEST, "Carpeta no válida")
        }
        Playback.save(ctx, auto, folder)
        Log.i(TAG, "Web: ${who()} reproducción automática=$auto, carpeta '${folder.ifEmpty { "automática" }}'")
        return json(playState())
    }

    // ---------- Horario de encendido y apagado ----------

    private fun saveSchedule(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        val on = s.parms["on"].orEmpty(); val off = s.parms["off"].orEmpty()
        if (PowerSchedule.parseTime(on) == null || PowerSchedule.parseTime(off) == null)
            return error(Response.Status.BAD_REQUEST, "Hora no válida (usa HH:MM)")
        if (on == off) return error(Response.Status.BAD_REQUEST, "La hora de encendido y la de apagado no pueden ser la misma")
        val days = s.parms["days"].orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }.toSet()
        val enabled = s.parms["enabled"] == "1"
        if (enabled && days.isEmpty()) return error(Response.Status.BAD_REQUEST, "Elige al menos un día")
        PowerSchedule.save(ctx, PowerSchedule.Config(enabled, on, off, days))
        Log.i(TAG, "Web: ${who()} cambió el horario (activo=$enabled, $on-$off, días $days)")
        return json(PowerSchedule.toJson(ctx))
    }

    private fun testSchedule(): Response {
        if (!PowerSchedule.test(ctx, 2)) return error(Response.Status.BAD_REQUEST, "Falta activar el permiso de administrador en la tele")
        Log.i(TAG, "Web: ${who()} lanzó la prueba del horario")
        return json(JSONObject().put("ok", true))
    }

    // ---------- Usuarios y permisos (solo el administrador) ----------

    private fun users() = json(JSONObject().put("users", JSONArray(WebAuth.users().map {
        JSONObject().put("user", it.user).put("perms", perms(it))
    })))

    private fun saveUser(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        val user = s.parms["user"].orEmpty()
        val perms = s.parms["perms"].orEmpty().split(",").mapNotNull { WebAuth.perm(it) }.toSet()
        WebAuth.saveUser(s.parms["create"] == "1", user, s.parms["pass"].orEmpty(), perms)
            ?.let { return error(Response.Status.BAD_REQUEST, it) }
        Log.i(TAG, "Web: ${who()} guardó el usuario '${user.trim()}' con permisos $perms")
        return users()
    }

    private fun deleteUser(s: IHTTPSession): Response {
        s.parseBody(HashMap())
        val user = s.parms["user"].orEmpty()
        if (!WebAuth.removeUser(user)) return error(Response.Status.BAD_REQUEST, "El usuario no existe")
        Log.i(TAG, "Web: ${who()} quitó el usuario '${user.trim()}'")
        return users()
    }

    // ---------- Seguridad y utilidades ----------

    /** Unidades a las que llega quien hace la petición, según sus permisos. */
    private fun roots(): List<File> {
        val a = current.get() ?: return emptyList()
        return UsbStorage.findRoots(ctx)
            .filter { a.can(if (UsbStorage.isInternal(it)) WebAuth.Perm.INTERNAL else WebAuth.Perm.USB) }
            .map { it.canonicalFile }
    }

    /** Solo rutas dentro de las unidades permitidas (roots). */
    private fun resolve(path: String): File? {
        if (path.isEmpty()) return null
        val f = File(path).canonicalFile
        return f.takeIf { UsbStorage.rootOf(it, roots()) != null }
    }

    private fun cleanName(raw: String): String? {
        val n = raw.trim()
        if (n.isEmpty() || n.startsWith(".") || n.contains('/') || n.contains('\\') || n.length > 200) return null
        if (n.any { it < ' ' || it in "<>:\"|?*" }) return null
        return n
    }

    private fun isLan(ip: String?): Boolean {
        if (ip == null) return false
        if (ip == "127.0.0.1" || ip == "::1" || ip.startsWith("10.") || ip.startsWith("192.168.") || ip.startsWith("fe80")) return true
        if (ip.startsWith("172.")) return ip.split(".").getOrNull(1)?.toIntOrNull() in 16..31
        return false
    }

    private fun json(o: JSONObject) = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString())
    private fun text(st: Response.Status, msg: String) = newFixedLengthResponse(st, "text/plain; charset=utf-8", msg)
    private fun error(st: Response.Status, msg: String) =
        newFixedLengthResponse(st, "application/json; charset=utf-8", JSONObject().put("error", msg).toString())
}
