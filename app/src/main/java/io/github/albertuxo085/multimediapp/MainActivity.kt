/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        private const val COLUMNS = 5
    }

    private lateinit var grid: RecyclerView
    private lateinit var pathText: TextView
    private lateinit var playAll: Button
    private lateinit var footer: TextView
    private lateinit var msgPanel: View
    private lateinit var msgIcon: TextView
    private lateinit var msgTitle: TextView
    private lateinit var msgText: TextView
    private lateinit var msgButton: Button

    private val adapter = FileAdapter { onEntryClick(it) }
    private val handler = Handler(Looper.getMainLooper())

    private var roots: List<File> = emptyList()
    private var currentDir: File? = null          // null = vista de unidades
    private val focusStack = ArrayDeque<Int>()     // posición de foco al volver atrás
    private var waitingTries = 0
    private var waiting = false
    private var askedStorage = false               // permiso de archivos pedido en esta apertura
    private var storageBlocked = false              // Android ya no muestra la ventana (Denegar + "no volver a preguntar")

    // Cambios en caliente de pendrives mientras la app está abierta
    private val storageReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_MEDIA_MOUNTED -> openPath(i.data?.path)
                else -> {
                    val gone = i.data?.path
                    if (gone != null && currentDir?.absolutePath?.startsWith(gone) == true) currentDir = null
                    refresh()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askedStorage = savedInstanceState?.getBoolean("askedStorage") ?: false
        setContentView(R.layout.activity_main)
        grid = findViewById(R.id.grid)
        pathText = findViewById(R.id.pathText)
        playAll = findViewById(R.id.playAllButton)
        footer = findViewById(R.id.footerText)
        msgPanel = findViewById(R.id.messagePanel)
        msgIcon = findViewById(R.id.messageIcon)
        msgTitle = findViewById(R.id.messageTitle)
        msgText = findViewById(R.id.messageText)
        msgButton = findViewById(R.id.messageButton)

        grid.layoutManager = GridLayoutManager(this, COLUMNS)
        grid.adapter = adapter
        grid.itemAnimator = null

        WebAuth.init(this)
        findViewById<Button>(R.id.webAccessButton).setOnClickListener { showWebAccessDialog() }

        playAll.setOnClickListener {
            val items = adapter.items.filter { it.isPlayable }
            if (items.isNotEmpty()) startPlayer(items, 0)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goUp()
        })

        WebService.start(this)
        handleIntent(intent)
    }

    // Archivos subidos o borrados desde la web: refrescar la carpeta que se está viendo
    private val webChanges: (File) -> Unit = { dir ->
        if (currentDir?.absolutePath == dir.absolutePath) {
            val pos = grid.focusedChild?.let { grid.getChildAdapterPosition(it) }?.takeIf { it >= 0 } ?: 0
            refresh(pos)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("askedStorage", askedStorage)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(this, storageReceiver, f, ContextCompat.RECEIVER_EXPORTED)
        FileEvents.add(webChanges)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(storageReceiver)
        FileEvents.remove(webChanges)
    }

    override fun onResume() {
        super.onResume()
        updateFooter()
        // Al volver de Ajustes (permisos) o del reproductor
        if (!UsbStorage.hasStorageAccess(this)) showPermissionPanel()
        else {
            maybeAskOverlay()
            if (msgPanel.visibility == View.VISIBLE && !waiting) refresh()
        }
    }

    // ---------- Navegación ----------

    private fun handleIntent(intent: Intent?) {
        if (!UsbStorage.hasStorageAccess(this)) {
            showPermissionPanel()
            // Primera vez: pedir el permiso directamente, sin esperar a que el usuario pulse el botón
            if (!askedStorage) { askedStorage = true; requestStorage() }
            return
        }
        android.util.Log.i("Multimediapp", "Abierta por: ${intent?.action} extras=${intent?.extras?.keySet()}")
        val path = intent?.getStringExtra(EXTRA_PATH)
        when {
            path != null -> openPath(path)
            intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED -> waitForMount()
            else -> refresh()
        }
    }

    /** El USB se ha enchufado pero aún no está montado: reintenta unos segundos. */
    private fun waitForMount() {
        waitingTries = 0
        waiting = true
        showMessage("⏳", "Leyendo pendrive…", "Espera un momento.")
        val check = object : Runnable {
            override fun run() {
                roots = UsbStorage.findUsbRoots(this@MainActivity)
                if (roots.isNotEmpty() || ++waitingTries >= 15) {
                    waiting = false; currentDir = null; refresh()
                } else handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(check, 1000)
    }

    private fun openPath(path: String?) {
        if (path == null || path.contains("/emulated")) { refresh(); return }
        // Puede tardar un instante en ser legible
        handler.postDelayed({
            focusStack.clear()
            currentDir = File(path).takeIf { it.isDirectory }
            refresh()
        }, 400)
    }

    private fun refresh(focusPos: Int = 0) {
        if (!UsbStorage.hasStorageAccess(this)) { showPermissionPanel(); return }
        roots = UsbStorage.findUsbRoots(this)

        val dir = currentDir
        if (dir != null && (!dir.exists() || UsbStorage.rootOf(dir, roots) == null)) currentDir = null

        if (currentDir == null && roots.size == 1) currentDir = roots[0]

        if (roots.isEmpty()) {
            showMessage("🔌", "Conecta un pendrive", "La aplicación se abrirá automáticamente al detectarlo.")
            pathText.text = ""
            playAll.visibility = View.GONE
            return
        }

        val entries = if (currentDir == null) {
            roots.map { Entry(it, EntryType.FOLDER, "USB · ${it.name}") }
        } else UsbStorage.list(currentDir!!)

        showList(entries, focusPos)
    }

    private fun showList(entries: List<Entry>, focusPos: Int) {
        msgPanel.visibility = View.GONE
        grid.visibility = View.VISIBLE
        val dir = currentDir
        pathText.text = if (dir == null) "Unidades USB" else {
            val root = UsbStorage.rootOf(dir, roots)
            "USB" + (root?.let { dir.absolutePath.removePrefix(it.absolutePath) } ?: "").ifEmpty { "/" }
        }
        playAll.visibility = if (entries.any { it.isPlayable }) View.VISIBLE else View.GONE

        if (entries.isEmpty()) {
            showMessage("📂", "Carpeta vacía", "No hay vídeos, imágenes ni música aquí.")
            return
        }
        adapter.submit(entries)
        focusAt(focusPos)
    }

    private fun focusAt(pos: Int) {
        val p = pos.coerceIn(0, (adapter.itemCount - 1).coerceAtLeast(0))
        grid.scrollToPosition(p)
        grid.post {
            grid.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus()
                ?: grid.postDelayed({ grid.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus() }, 150)
        }
    }

    private fun onEntryClick(e: Entry) {
        val pos = adapter.items.indexOf(e)
        when (e.type) {
            EntryType.FOLDER -> {
                focusStack.addLast(pos)
                currentDir = e.file
                refresh()
            }
            EntryType.VIDEO, EntryType.AUDIO -> {
                val playable = adapter.items.filter { it.isPlayable }
                startPlayer(playable, playable.indexOf(e))
            }
            EntryType.IMAGE -> {
                val imgs = adapter.items.filter { it.type == EntryType.IMAGE }
                startActivity(Intent(this, ImageActivity::class.java).apply {
                    putStringArrayListExtra(ImageActivity.EXTRA_LIST, ArrayList(imgs.map { it.file.absolutePath }))
                    putExtra(ImageActivity.EXTRA_INDEX, imgs.indexOf(e))
                })
            }
            EntryType.OTHER -> Unit
        }
    }

    private fun startPlayer(items: List<Entry>, index: Int) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_LIST, ArrayList(items.map { it.file.absolutePath }))
            putExtra(PlayerActivity.EXTRA_INDEX, index.coerceAtLeast(0))
        })
    }

    private fun goUp() {
        val dir = currentDir
        if (dir == null || msgPanel.visibility == View.VISIBLE && roots.isEmpty()) { finish(); return }
        val root = UsbStorage.rootOf(dir, roots)
        if (root == null || dir.absolutePath == root.absolutePath) {
            if (roots.size > 1) { currentDir = null; refresh(focusStack.removeLastOrNull() ?: 0) } else finish()
            return
        }
        currentDir = dir.parentFile
        refresh(focusStack.removeLastOrNull() ?: 0)
    }

    // ---------- Acceso web (dirección y restablecer usuario/contraseña) ----------

    private fun showWebAccessDialog() {
        val url = WebServer.url() ?: "sin conexión de red"
        val state = when (WebAuth.mode()) {
            WebAuth.Mode.UNSET -> "Sin configurar: quien abra la web primero elegirá si se entra con usuario y contraseña o sin ella."
            WebAuth.Mode.OPEN -> "Sin contraseña: cualquier equipo de la red puede entrar."
            WebAuth.Mode.PASSWORD -> "Con usuario y contraseña (usuario «${WebAuth.configuredUser()}»)."
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Acceso web")
            .setMessage("Dirección: $url\n\n$state")
            .setPositiveButton("Cerrar", null)
            .setNegativeButton("Restablecer acceso") { _, _ ->
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("¿Restablecer el acceso web?")
                    .setMessage("Se borrarán el usuario y la contraseña y se cerrarán las sesiones abiertas. " +
                        "La próxima vez que alguien abra la web, volverá a elegir cómo se entra.")
                    .setPositiveButton("Restablecer") { _, _ ->
                        WebAuth.reset()
                        android.widget.Toast.makeText(this, "Acceso web restablecido", android.widget.Toast.LENGTH_LONG).show()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            .show()
    }

    // ---------- Mensajes y permisos ----------

    private fun showMessage(icon: String, title: String, text: String, button: String? = null, action: (() -> Unit)? = null) {
        grid.visibility = View.GONE
        msgPanel.visibility = View.VISIBLE
        msgIcon.text = icon
        msgTitle.text = title
        msgText.text = text
        if (button != null && action != null) {
            msgButton.visibility = View.VISIBLE
            msgButton.text = button
            msgButton.setOnClickListener { action() }
            msgButton.requestFocus()
        } else msgButton.visibility = View.GONE
    }

    private fun showPermissionPanel() {
        playAll.visibility = View.GONE
        showMessage(
            "📂", "Multimediapp necesita acceder al pendrive",
            "Pulsa «Permitir acceso» y acepta el permiso para ver y reproducir tus vídeos.\n\n" +
                "Si el televisor no muestra la opción, un técnico puede darlo una vez con ADB:\n" +
                adbCommand(),
            "Permitir acceso"
        ) { requestStorage() }
    }

    private fun adbCommand(): String =
        if (Build.VERSION.SDK_INT >= 30) "adb shell appops set $packageName MANAGE_EXTERNAL_STORAGE allow"
        else "adb shell pm grant $packageName android.permission.READ_EXTERNAL_STORAGE"

    /** Pide el acceso a archivos: ventana de Android (10 o inferior) o pantalla de Ajustes (11 o superior). */
    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            val intents = listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
            if (!openFirst(intents)) msgText.text = "Este televisor no tiene la pantalla de este permiso.\n" +
                "Un técnico puede darlo una vez con ADB:\n" + adbCommand()
        } else if (storageBlocked) {
            // Android ya no muestra la ventana: llevar a la ficha de la app (Permisos > Almacenamiento)
            if (!openFirst(listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))))
                msgText.text = "Activa el permiso en Ajustes > Aplicaciones > Multimediapp > Permisos, o con ADB:\n" + adbCommand()
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (UsbStorage.hasStorageAccess(this)) {
            refresh()
            maybeAskOverlay()
        } else {
            // Denegado con "no volver a preguntar": el botón abrirá los Ajustes de la app
            storageBlocked = !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE)
            showPermissionPanel()
        }
    }

    /**
     * Pide una sola vez "Mostrar sobre otras apps", que Android exige para que la app se abra sola
     * al conectar un pendrive. Si el televisor no tiene esa pantalla, queda el aviso del pie.
     */
    private fun maybeAskOverlay() {
        if (UsbStorage.canAutoOpen(this)) return
        val prefs = getSharedPreferences("permisos", MODE_PRIVATE)
        if (prefs.getBoolean("overlayAsked", false)) return
        prefs.edit().putBoolean("overlayAsked", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Abrir sola al conectar un pendrive")
            .setMessage("Para que Multimediapp se abra sola al conectar un pendrive, Android necesita el permiso " +
                "«Mostrar sobre otras apps». En la siguiente pantalla, actívalo para Multimediapp.")
            .setPositiveButton("Continuar") { _, _ ->
                openFirst(listOf(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                ))
            }
            .setNegativeButton("Ahora no", null)
            .show()
    }

    /** Abre la primera pantalla que exista en el dispositivo. */
    private fun openFirst(intents: List<Intent>): Boolean {
        for (i in intents) {
            try { startActivity(i); return true } catch (_: Exception) { }
        }
        return false
    }

    private fun updateFooter() {
        val web = WebServer.url()?.let { "   ·   Subir vídeos desde el PC: $it" } ?: ""
        val base = "OK: abrir   ·   ATRÁS: subir de carpeta$web"
        footer.text = if (UsbStorage.canAutoOpen(this)) base
        else "⚠ Apertura automática desactivada: falta «Mostrar sobre otras apps» (ver README).   ·   $base"
        footer.setTextColor(getColor(if (UsbStorage.canAutoOpen(this)) R.color.text_dim else R.color.warn))
    }

    // ---------- Adaptador ----------

    private class FileAdapter(val onClick: (Entry) -> Unit) : RecyclerView.Adapter<FileAdapter.VH>() {
        var items: List<Entry> = emptyList(); private set

        fun submit(list: List<Entry>) { items = list; notifyDataSetChanged() }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: TextView = v.findViewById(R.id.icon)
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val badge: TextView = v.findViewById(R.id.badge)
            val name: TextView = v.findViewById(R.id.name)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val e = items[position]
            h.name.text = e.label
            h.icon.text = when (e.type) {
                EntryType.FOLDER -> "📁"
                EntryType.VIDEO -> "🎬"
                EntryType.AUDIO -> "🎵"
                EntryType.IMAGE -> "🖼"
                EntryType.OTHER -> "📄"
            }
            h.badge.visibility = if (e.type == EntryType.VIDEO) View.VISIBLE else View.GONE
            h.badge.text = e.file.extension.uppercase()
            h.thumb.setImageDrawable(null)
            h.thumb.tag = null
            h.thumb.visibility = View.GONE
            h.icon.visibility = View.VISIBLE
            if (e.type == EntryType.VIDEO || e.type == EntryType.IMAGE) {
                ThumbLoader.load(e.file, e.type, h.thumb) { ok ->
                    h.thumb.visibility = if (ok) View.VISIBLE else View.GONE
                    h.icon.visibility = if (ok) View.GONE else View.VISIBLE
                }
            }
            h.itemView.setOnClickListener { onClick(e) }
        }
    }
}
