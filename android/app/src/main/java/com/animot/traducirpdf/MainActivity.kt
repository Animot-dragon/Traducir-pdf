package com.animot.traducirpdf

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var inUri: Uri? = null
    private var inName = "documento.pdf"
    private lateinit var fileInfo: TextView
    private lateinit var protect: CheckBox
    private lateinit var extra: EditText
    private lateinit var ocr: CheckBox
    private lateinit var glossary: EditText
    private lateinit var layoutBox: CheckBox
    private lateinit var imageText: CheckBox
    private lateinit var claude: CheckBox
    private lateinit var internet: CheckBox
    private lateinit var apiKey: EditText
    private lateinit var go: Button
    private lateinit var previewBtn: Button
    private lateinit var previewFrom: EditText
    private lateinit var cancel: Button
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var report: TextView
    private lateinit var resumeBox: LinearLayout
    private lateinit var resumeInfo: TextView
    private val h = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(20))
        }
        root.addView(TextView(this).apply { text = "Traducir PDF · EN → ES"; textSize = 24f })
        root.addView(TextView(this).apply {
            text = "Por defecto traduce en tu teléfono, sin enviar tus archivos a ningún servidor. Si activás internet o Claude, el texto (no el archivo) se envía a ese servicio. Pensada para PDFs grandes."
            setPadding(0, dp(6), 0, dp(16))
        })
        root.addView(Button(this).apply { text = "1. Elegir PDF"; setOnClickListener { pick() } })
        fileInfo = TextView(this).apply { text = "Ningún archivo elegido"; setPadding(0, dp(6), 0, dp(10)) }
        root.addView(fileInfo)
        protect = CheckBox(this).apply { text = "No traducir comandos ni código (Linux, Python, hacking…)" }
        root.addView(protect)
        extra = EditText(this).apply { hint = "Términos extra a no traducir (separados por coma)" }
        root.addView(extra)
        ocr = CheckBox(this).apply { text = "Reconocer texto en páginas escaneadas (OCR)"; isChecked = true }
        root.addView(ocr)
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        layoutBox = CheckBox(this).apply {
            text = "Detectar tablas y columnas (recomendado)"
            isChecked = prefs.getBoolean("layout", true)
        }
        root.addView(layoutBox)
        imageText = CheckBox(this).apply {
            text = "Traducir también el texto dentro de imágenes y diagramas (más lento)"
            isChecked = prefs.getBoolean("imageText", false)
        }
        root.addView(imageText)
        root.addView(TextView(this).apply {
            text = "Glosario propio (opcional): una línea por término, con = y su traducción. " +
                "Sin = el término no se traduce. Ej.: payload = carga útil"
            setPadding(0, dp(10), 0, 0)
        })
        glossary = EditText(this).apply {
            hint = "payload = carga útil\nexploit = exploit\nKali"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = Gravity.TOP
            setText(prefs.getString("glossary", ""))
        }
        root.addView(glossary)
        internet = CheckBox(this).apply {
            text = "Ayudarse con internet (Google, gratis, sin API key; si falla usa el modo offline)"
            isChecked = prefs.getBoolean("internet", false)
        }
        root.addView(internet)
        claude = CheckBox(this).apply { text = "Usar Claude (mejor calidad, necesita internet y API key)" }
        apiKey = EditText(this).apply {
            hint = "API key de Anthropic (sk-ant-…)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("apikey", ""))
            visibility = View.GONE
        }
        claude.setOnCheckedChangeListener { _, on -> apiKey.visibility = if (on) View.VISIBLE else View.GONE }
        root.addView(claude)
        root.addView(apiKey)
        previewFrom = EditText(this).apply {
            hint = "Vista previa desde la página… (vacío = automática)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        root.addView(previewFrom)
        previewBtn = Button(this).apply { text = "Vista previa (3 páginas, opcional)"; setOnClickListener { startPreview() } }
        root.addView(previewBtn)
        go = Button(this).apply { text = "2. Traducir"; setOnClickListener { start() } }
        root.addView(go)
        resumeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        resumeInfo = TextView(this).apply { setPadding(0, dp(10), 0, dp(4)) }
        resumeBox.addView(resumeInfo)
        resumeBox.addView(Button(this).apply { text = "Reanudar traducción anterior"; setOnClickListener { resumeJob() } })
        resumeBox.addView(Button(this).apply { text = "Descartar"; setOnClickListener { discardJob() } })
        root.addView(resumeBox)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = View.GONE }
        root.addView(bar)
        status = TextView(this).apply { setPadding(0, dp(8), 0, dp(4)) }
        root.addView(status)
        cancel = Button(this).apply {
            text = "Cancelar"; visibility = View.GONE
            setOnClickListener { TranslationState.job?.cancel() }
        }
        root.addView(cancel)
        report = TextView(this).apply { typeface = android.graphics.Typeface.MONOSPACE; textSize = 13f }
        root.addView(report)
        setContentView(ScrollView(this).apply { addView(root) })
        poll.run()
    }

    private val poll = object : Runnable {
        override fun run() {
            val s = TranslationState
            val busy = s.running
            go.isEnabled = !busy
            previewBtn.isEnabled = !busy
            if (s.previewReady && !busy) {
                s.previewReady = false
                startActivityForResult(
                    Intent(this@MainActivity, PreviewActivity::class.java).putExtra("start", s.previewStart), REQ_PREVIEW
                )
            }
            cancel.visibility = if (busy) View.VISIBLE else View.GONE
            bar.visibility = if (busy || s.total > 0) View.VISIBLE else View.GONE
            if (s.total > 0) { bar.isIndeterminate = false; bar.max = s.total; bar.progress = s.done }
            else bar.isIndeterminate = true
            status.text = when {
                s.error != null -> "Error: ${s.error}"
                busy && s.total > 0 -> "${s.phase}: ${s.done}/${s.total} páginas · ${s.etaText()}"
                else -> s.phase
            }
            report.text = s.report ?: ""
            val job = if (busy) null else JobStore.load(this@MainActivity)
            resumeBox.visibility = if (job != null) View.VISIBLE else View.GONE
            if (job != null) {
                val pg = if (job.total > 0) " (página ${job.done} de ${job.total})" else ""
                resumeInfo.text = "Quedó una traducción sin terminar: ${job.name}$pg. " +
                    "Lo ya traducido se guarda y se reutiliza al reanudar."
            }
            h.postDelayed(this, 700)
        }
    }

    private fun resumeJob() {
        val j = JobStore.load(this) ?: return
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9)
        startForegroundService(Intent(this, TranslateService::class.java).apply {
            putExtra("in", j.inUri)
            putExtra("out", j.outUri)
            putExtra("protect", j.protect)
            putStringArrayListExtra("extra", ArrayList(j.extra))
            putExtra("ocr", j.ocr)
            putExtra("internet", j.internet)
            putExtra("layout", j.layout)
            putExtra("imageText", j.imageText)
            putExtra("apikey", j.apiKey)
            putExtra("name", j.name)
            putStringArrayListExtra("glossary", ArrayList(j.glossary))
            putExtra("resume", true)
        })
    }

    private fun discardJob() {
        JobStore.clear(this)
        try { java.io.File(cacheDir, "entrada.pdf").delete() } catch (e: Exception) {}
        TranslationState.phase = ""
    }

    private fun pick() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/pdf"
        }, REQ_PICK)
    }

    /** Pone en el intent todas las opciones elegidas (y las recuerda para la próxima vez). */
    private fun fillOptions(i: Intent) {
        val terms = ArrayList(extra.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() })
        val gl = ArrayList(glossary.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() })
        val key = if (claude.isChecked) apiKey.text.toString().trim() else ""
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        prefs.edit().putString("glossary", glossary.text.toString())
            .putBoolean("layout", layoutBox.isChecked).putBoolean("imageText", imageText.isChecked)
            .putBoolean("internet", internet.isChecked).apply()
        if (key.isNotEmpty()) prefs.edit().putString("apikey", key).apply()
        i.putExtra("in", inUri.toString())
        i.putExtra("name", inName)
        i.putStringArrayListExtra("glossary", gl)
        i.putExtra("protect", protect.isChecked || terms.isNotEmpty())
        i.putStringArrayListExtra("extra", terms)
        i.putExtra("ocr", ocr.isChecked)
        i.putExtra("internet", internet.isChecked)
        i.putExtra("layout", layoutBox.isChecked)
        i.putExtra("imageText", imageText.isChecked)
        i.putExtra("apikey", key)
    }

    private fun startPreview() {
        if (inUri == null) { Toast.makeText(this, "Elegí un PDF primero", Toast.LENGTH_SHORT).show(); return }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9)
        val from = (previewFrom.text.toString().trim().toIntOrNull() ?: 0) - 1 // 1-based en pantalla; -1 = automática
        startForegroundService(Intent(this, TranslateService::class.java).apply {
            fillOptions(this)
            putExtra("preview", true)
            putExtra("count", 3)
            putExtra("from", if (from >= 0) from else -1)
        })
    }

    private fun start() {
        val u = inUri
        if (u == null) { Toast.makeText(this, "Elegí un PDF primero", Toast.LENGTH_SHORT).show(); return }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9)
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/pdf"
            putExtra(Intent.EXTRA_TITLE, inName.removeSuffix(".pdf") + ".es.pdf")
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }, REQ_SAVE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PREVIEW) {
            if (resultCode == RESULT_OK) start() // la vista previa gustó: se sigue con todo el documento
            return
        }
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (requestCode == REQ_PICK) {
            inUri = uri
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) {}
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sz = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) inName = c.getString(n)
                    val mb = if (sz >= 0 && !c.isNull(sz)) " · %.1f MB".format(c.getLong(sz) / 1e6) else ""
                    fileInfo.text = inName + mb
                }
            }
        } else if (requestCode == REQ_SAVE) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: Exception) {}
            startForegroundService(Intent(this, TranslateService::class.java).apply {
                fillOptions(this)
                putExtra("out", uri.toString())
            })
        }
    }

    companion object {
        const val REQ_PICK = 1
        const val REQ_SAVE = 2
        const val REQ_PREVIEW = 3
    }
}
