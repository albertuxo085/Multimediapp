/*
 * Multimediapp — Servicio multimedia para Android TV.
 * Copyright (c) 2026 Alberto Marín. Licencia MIT (ver LICENSE).
 */
package io.github.albertuxo085.multimediapp

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.Executors

/** Visor de imágenes. Izq/Der: anterior/siguiente. OK: activa/desactiva pase automático (8 s). */
class ImageActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LIST = "list"
        const val EXTRA_INDEX = "index"
        private const val SLIDE_MS = 8000L
    }

    private lateinit var image: ImageView
    private lateinit var caption: TextView
    private var paths: List<String> = emptyList()
    private var index = 0
    private var slideshow = false
    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor()
    private val next = Runnable { show(index + 1); scheduleNext() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        image = findViewById(R.id.image)
        caption = findViewById(R.id.caption)
        paths = intent.getStringArrayListExtra(EXTRA_LIST) ?: emptyList()
        if (paths.isEmpty()) { finish(); return }
        show(intent.getIntExtra(EXTRA_INDEX, 0))
    }

    private fun show(i: Int) {
        index = ((i % paths.size) + paths.size) % paths.size
        val f = File(paths[index])
        caption.text = "${f.name}   (${index + 1}/${paths.size})" + if (slideshow) "   ▶ pase automático" else ""
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val target = index
        pool.execute {
            val bmp = try { ThumbLoader.decodeSampled(f, w, h) } catch (e: Throwable) { null }
            runOnUiThread { if (target == index && !isFinishing) image.setImageBitmap(bmp) }
        }
    }

    private fun scheduleNext() {
        handler.removeCallbacks(next)
        if (slideshow) handler.postDelayed(next, SLIDE_MS)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> { show(index + 1); scheduleNext(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { show(index - 1); scheduleNext(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                slideshow = !slideshow; show(index); scheduleNext(); return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() { super.onStop(); handler.removeCallbacks(next) }
    override fun onStart() { super.onStart(); scheduleNext() }
    override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }
}
