package com.animot.traducirpdf

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Vista previa: muestra las páginas de muestra traducidas junto al original (se alterna con un botón).
 * Las páginas se dibujan más anchas que la pantalla para poder leer el texto: se desplaza de costado.
 */
class PreviewActivity : Activity() {
    private val ex: ExecutorService = Executors.newSingleThreadExecutor() // PdfRenderer: una página a la vez
    private var origR: PdfRenderer? = null
    private var prevR: PdfRenderer? = null
    private val fds = ArrayList<ParcelFileDescriptor>()
    private var start = 0
    private val widthPx get() = (resources.displayMetrics.widthPixels * 1.8f).toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        start = intent.getIntExtra("start", 0)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(28), dp(12), dp(16))
        }
        root.addView(TextView(this).apply { text = "Vista previa"; textSize = 22f })
        root.addView(TextView(this).apply {
            text = "Así quedarían estas páginas. Con el botón de cada página alternás entre la traducción y el original; " +
                "deslizá de costado para leer con más detalle."
            setPadding(0, dp(4), 0, dp(10))
        })
        root.addView(Button(this).apply {
            text = "Se ve bien: traducir todo el PDF"
            setOnClickListener { setResult(RESULT_OK); finish() }
        })
        root.addView(Button(this).apply {
            text = "Volver y cambiar opciones"
            setOnClickListener { setResult(RESULT_CANCELED); finish() }
        })
        val pages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(pages)
        setContentView(ScrollView(this).apply { addView(root) })

        ex.execute {
            try {
                val o = open(File(cacheDir, "vista_original.pdf"))
                val p = open(File(cacheDir, "vista_previa.pdf"))
                origR = o; prevR = p
                val n = p.pageCount
                runOnUiThread {
                    if (n == 0) pages.addView(TextView(this).apply { text = "La vista previa quedó vacía." })
                    for (i in 0 until n) addPage(pages, i)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    pages.addView(TextView(this).apply { text = "No se pudo abrir la vista previa: ${e.message ?: e.javaClass.simpleName}" })
                }
            }
        }
    }

    private fun open(f: File): PdfRenderer {
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        fds.add(fd)
        return PdfRenderer(fd)
    }

    private fun addPage(parent: LinearLayout, i: Int) {
        val title = TextView(this).apply { textSize = 16f; setPadding(0, dp(14), 0, dp(4)) }
        val btn = Button(this)
        val iv = ImageView(this).apply { adjustViewBounds = true }
        val hs = HorizontalScrollView(this).apply { addView(iv) }
        var current: Bitmap? = null
        var translated = true

        fun show(t: Boolean) {
            btn.isEnabled = false
            val r = if (t) prevR else origR
            val idx = if (t) i else start + i
            ex.execute {
                val bm = try { r?.let { render(it, idx) } } catch (e: Throwable) { null }
                runOnUiThread {
                    if (bm != null) {
                        iv.setImageBitmap(bm)
                        current?.recycle()
                        current = bm
                    }
                    translated = t
                    title.text = "Página ${start + i + 1} · " + if (t) "traducida" else "original"
                    btn.text = if (t) "Ver el original" else "Ver la traducción"
                    btn.isEnabled = true
                }
            }
        }
        btn.setOnClickListener { show(!translated) }
        parent.addView(title)
        parent.addView(btn)
        parent.addView(hs)
        show(true)
    }

    private fun render(r: PdfRenderer, idx: Int): Bitmap? {
        if (idx < 0 || idx >= r.pageCount) return null
        return r.openPage(idx).use { page ->
            val w = widthPx
            val h = (w.toFloat() / page.width * page.height).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                b.eraseColor(Color.WHITE)
                page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    override fun onDestroy() {
        ex.execute {
            try { origR?.close() } catch (e: Exception) {}
            try { prevR?.close() } catch (e: Exception) {}
            for (fd in fds) try { fd.close() } catch (e: Exception) {}
        }
        ex.shutdown()
        super.onDestroy()
    }
}
