/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.File

/** Reproductor a pantalla completa: reproduce la lista de la carpeta en bucle. */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LIST = "list"
        const val EXTRA_INDEX = "index"
        private const val RETRY_MS = 5_000L
    }

    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    private var paths: List<String> = emptyList()
    private var startIndex = 0
    private var startPos = 0L
    private var consecutiveErrors = 0
    private var hasPlayed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        playerView = findViewById(R.id.playerView)
        playerView.controllerShowTimeoutMs = 3000
        playerView.keepScreenOn = true

        paths = intent.getStringArrayListExtra(EXTRA_LIST) ?: emptyList()
        startIndex = intent.getIntExtra(EXTRA_INDEX, 0)
        if (savedInstanceState != null) {
            startIndex = savedInstanceState.getInt("idx", startIndex)
            startPos = savedInstanceState.getLong("pos", 0L)
        }
        if (paths.isEmpty()) finish()
    }

    // Si se extrae el pendrive durante la reproducción, se cierra el reproductor
    private val unmountReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val gone = i.data?.path ?: return
            if (paths.firstOrNull()?.startsWith(gone) == true) {
                // Soltar el archivo ya: si sigue abierto, Android mata la app al desmontar
                player?.release(); player = null; playerView.player = null
                finish()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(this, unmountReceiver, f, ContextCompat.RECEIVER_EXPORTED)
        if (paths.isEmpty()) return
        Playback.player = this
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(this, renderers).build()
        FileEvents.add(webChanges)
        p.setMediaItems(paths.map { item(it) }, startIndex.coerceIn(0, paths.size - 1), startPos)
        p.repeatMode = Player.REPEAT_MODE_ALL
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) { consecutiveErrors = 0; hasPlayed = true }
            }
            override fun onPlayerError(error: PlaybackException) {
                consecutiveErrors++
                val name = p.currentMediaItem?.localConfiguration?.uri?.lastPathSegment ?: ""
                Toast.makeText(this@PlayerActivity, "No se puede reproducir: $name", Toast.LENGTH_SHORT).show()
                val allFailed = consecutiveErrors >= paths.size
                if (!File(paths[0]).parentFile!!.exists() || (allFailed && !hasPlayed)) {
                    finish(); return  // pendrive extraído o ningún archivo válido
                }
                p.seekToNextMediaItem()
                // Cartelería: si ya se estaba reproduciendo, un fallo pasajero no corta el bucle; se reintenta con calma
                if (allFailed) playerView.postDelayed({ if (player === p) resume(p) }, RETRY_MS) else resume(p)
            }
        })
        p.prepare()
        p.playWhenReady = true
        playerView.player = p
        playerView.requestFocus()
        player = p
    }

    private fun resume(p: ExoPlayer) { p.prepare(); p.play() }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(unmountReceiver) } catch (_: Exception) { }
        FileEvents.remove(webChanges)
        if (Playback.player === this) Playback.player = null
        player?.let {
            startIndex = it.currentMediaItemIndex
            startPos = it.currentPosition
            it.release()
        }
        player = null
        playerView.player = null
    }

    // ---------- Mando desde la web (hilo principal) ----------

    /** Lo que se está viendo, o null si aún no ha empezado. */
    fun status(): JSONObject? = player?.let { p ->
        JSONObject().put("path", p.currentMediaItem?.mediaId.orEmpty())
            .put("paused", !p.playWhenReady)
            .put("index", p.currentMediaItemIndex + 1).put("count", p.mediaItemCount)
            .put("position", p.currentPosition).put("duration", p.duration.coerceAtLeast(0))
    }

    /** Orden de la web: pause, resume, next, prev o stop. */
    fun command(cmd: String) {
        val p = player ?: return
        when (cmd) {
            "pause" -> p.pause()
            "resume" -> p.play()
            "next" -> { p.seekToNextMediaItem(); p.play() }
            "prev" -> { p.seekToPreviousMediaItem(); p.play() }
            "stop" -> { Playback.player = null; finish() }
        }
    }

    private fun item(path: String) =
        MediaItem.Builder().setUri(Uri.fromFile(File(path))).setMediaId(path).build()

    /**
     * Vídeos subidos o borrados desde la web en la carpeta que se está reproduciendo:
     * se actualiza la lista sin cortar el vídeo actual (los nuevos entran en su sitio por orden de nombre).
     */
    private val webChanges: (File) -> Unit = changes@{ dir ->
        val p = player ?: return@changes
        val folder = paths.firstOrNull()?.let { File(it).parentFile } ?: return@changes
        if (folder.absolutePath != dir.absolutePath) return@changes
        val desired = UsbStorage.list(folder).filter { it.isPlayable }.map { it.file.absolutePath }
        if (desired.isEmpty()) { Playback.emptied = folder; finish(); return@changes }
        val current = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
        for (i in current.indices.reversed()) if (current[i] !in desired) p.removeMediaItem(i)
        val kept = current.filter { it in desired }.toSet()
        desired.forEachIndexed { j, path -> if (path !in kept) p.addMediaItem(j, item(path)) }
        paths = desired
        consecutiveErrors = 0
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) { p.prepare(); p.play() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let {
            outState.putInt("idx", it.currentMediaItemIndex)
            outState.putLong("pos", it.currentPosition)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val p = player ?: return super.onKeyDown(keyCode, event)
        // Si los controles están ocultos: izquierda/derecha = vídeo anterior/siguiente
        if (!playerView.isControllerFullyVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> { p.seekToNextMediaItem(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { p.seekToPreviousMediaItem(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
