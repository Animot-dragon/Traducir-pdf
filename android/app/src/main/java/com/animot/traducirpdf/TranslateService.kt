package com.animot.traducirpdf

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.File

/** Estado compartido entre el servicio y la pantalla. */
object TranslationState {
    @Volatile var running = false
    @Volatile var phase = ""
    @Volatile var done = 0
    @Volatile var total = 0
    @Volatile var error: String? = null
    @Volatile var report: String? = null
    @Volatile var startedAt = 0L
    @Volatile var blocks = 0
    @Volatile var words = 0
    @Volatile var protectedBlocks = 0
    @Volatile var keptEnglish = 0
    @Volatile var errors = 0
    @Volatile var skippedPages = 0
    @Volatile var ocrPages = 0
    @Volatile var warning: String? = null
    @Volatile var cacheHits = 0
    @Volatile var glossaryHits = 0
    @Volatile var imagePages = 0
    @Volatile var previewReady = false
    @Volatile var previewStart = 0
    @Volatile var job: Job? = null

    fun reset() {
        phase = "Preparando"; done = 0; total = 0; error = null; report = null
        blocks = 0; words = 0; protectedBlocks = 0; keptEnglish = 0; errors = 0
        skippedPages = 0; ocrPages = 0; warning = null; cacheHits = 0; glossaryHits = 0; imagePages = 0; previewReady = false; previewStart = 0; startedAt = System.currentTimeMillis()
    }

    fun etaText(): String {
        if (done <= 0 || total <= 0) return ""
        val el = (System.currentTimeMillis() - startedAt) / 1000.0
        val left = el / done * (total - done)
        val m = (left / 60).toInt()
        return if (m >= 1) "~${m} min restantes" else "~${left.toInt()} s restantes"
    }
}

/** Trabajo interrumpido (cancelado, app cerrada, batería…) que se puede reanudar. */
class SavedJob(
    val inUri: String, val outUri: String, val protect: Boolean, val extra: List<String>,
    val ocr: Boolean, val internet: Boolean, val apiKey: String, val name: String,
    val done: Int, val total: Int, val glossary: List<String> = emptyList(),
    val layout: Boolean = true, val imageText: Boolean = false,
)

object JobStore {
    private fun p(ctx: Context) = ctx.getSharedPreferences("job", Context.MODE_PRIVATE)

    fun save(ctx: Context, j: SavedJob) {
        p(ctx).edit()
            .putString("in", j.inUri).putString("out", j.outUri)
            .putBoolean("protect", j.protect).putString("extra", j.extra.joinToString("\n"))
            .putBoolean("ocr", j.ocr).putBoolean("internet", j.internet)
            .putString("apikey", j.apiKey).putString("name", j.name)
            .putInt("done", j.done).putInt("total", j.total)
            .putString("glossary", j.glossary.joinToString("\n"))
            .putBoolean("layout", j.layout).putBoolean("imageText", j.imageText).apply()
    }

    fun progress(ctx: Context, done: Int, total: Int) {
        if (p(ctx).contains("in")) p(ctx).edit().putInt("done", done).putInt("total", total).apply()
    }

    fun load(ctx: Context): SavedJob? {
        val s = p(ctx)
        val i = s.getString("in", null) ?: return null
        val o = s.getString("out", null) ?: return null
        return SavedJob(
            i, o, s.getBoolean("protect", false),
            (s.getString("extra", "") ?: "").split("\n").filter { it.isNotEmpty() },
            s.getBoolean("ocr", true), s.getBoolean("internet", false),
            s.getString("apikey", "") ?: "", s.getString("name", "documento.pdf") ?: "documento.pdf",
            s.getInt("done", 0), s.getInt("total", 0),
            (s.getString("glossary", "") ?: "").split("\n").filter { it.isNotEmpty() },
            s.getBoolean("layout", true), s.getBoolean("imageText", false),
        )
    }

    fun clear(ctx: Context) { p(ctx).edit().clear().apply() }
}

class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notif(text: String, progress: Int?, max: Int = 100): Notification {
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Traducir PDF")
            .setContentText(text)
            .setOngoing(true)
        if (progress != null) b.setProgress(max, progress, false) else b.setProgress(0, 0, true)
        return b.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || TranslationState.running) return START_NOT_STICKY
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Traducción", NotificationManager.IMPORTANCE_LOW))
        val n = notif("Preparando…", null)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)

        val inUri = Uri.parse(intent.getStringExtra("in"))
        val preview = intent.getBooleanExtra("preview", false)
        val outStr = intent.getStringExtra("out")
        val outUri = if (outStr != null) Uri.parse(outStr) else Uri.EMPTY
        val glossaryLines: List<String> = intent.getStringArrayListExtra("glossary") ?: arrayListOf()
        val opts = Opts(
            intent.getBooleanExtra("protect", false),
            intent.getStringArrayListExtra("extra") ?: arrayListOf(),
            intent.getBooleanExtra("ocr", true),
            Protect.parseGlossary(glossaryLines),
            intent.getBooleanExtra("layout", true),
            intent.getBooleanExtra("imageText", false),
            if (preview) intent.getIntExtra("count", 3) else 0,
            if (preview) intent.getIntExtra("from", -1) else -1,
        )
        val apiKey = intent.getStringExtra("apikey")?.trim()?.takeIf { it.isNotEmpty() }
        val internet = intent.getBooleanExtra("internet", false)
        val resume = intent.getBooleanExtra("resume", false)
        val jobName = intent.getStringExtra("name") ?: "documento.pdf"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "traducirpdf:work").apply { acquire(6 * 60 * 60 * 1000L) }

        TranslationState.reset()
        // se guarda el trabajo: si se corta a la mitad, la app ofrece reanudarlo
        val prev = if (resume) JobStore.load(this) else null
        if (!preview) JobStore.save(
            this,
            SavedJob(
                intent.getStringExtra("in") ?: "", intent.getStringExtra("out") ?: "", opts.protect, opts.extra,
                opts.ocr, internet, apiKey ?: "", jobName, prev?.done ?: 0, prev?.total ?: 0, glossaryLines,
                opts.layout, opts.imageText,
            )
        )
        TranslationState.running = true
        TranslationState.job = scope.launch {
            // la vista previa usa archivos propios: no toca el trabajo guardado para reanudar
            val tmp = File(cacheDir, if (preview) "vista_original.pdf" else "entrada.pdf")
            if (preview) File(cacheDir, "vista_previa.pdf").delete()
            val disk = DiskCache(applicationContext)
            val tr = Translator(apiKey, internet, disk)
            var finished = false
            try {
                if (resume && tmp.exists() && tmp.length() > 0) {
                    TranslationState.phase = "Retomando"
                } else {
                    TranslationState.phase = "Copiando archivo"
                    contentResolver.openInputStream(inUri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                }

                TranslationState.phase = "Descargando modelo (solo la primera vez)"
                tr.ensureModel()

                // notificación con progreso
                val ticker = launch {
                    while (true) {
                        val s = TranslationState
                        val text = if (s.total > 0) "${s.done}/${s.total} páginas · ${s.etaText()}" else s.phase
                        nm.notify(1, notif(text, if (s.total > 0) s.done * 100 / s.total else null))
                        if (!preview && s.total > 0) JobStore.progress(applicationContext, s.done, s.total)
                        kotlinx.coroutines.delay(1500)
                    }
                }
                val sink = if (preview) File(cacheDir, "vista_previa.pdf").outputStream()
                else contentResolver.openOutputStream(outUri, "wt")!!
                BufferedOutputStream(sink, 1 shl 20).use { out ->
                    Pipeline.run(applicationContext, tmp, out, opts, tr, TranslationState)
                }
                ticker.cancel()
                val s = TranslationState
                val secs = (System.currentTimeMillis() - s.startedAt) / 1000
                s.report = buildString {
                    appendLine("páginas: ${s.total}")
                    appendLine("tiempo: ${secs}s")
                    appendLine("bloques traducidos: ${s.blocks}")
                    appendLine("palabras: ${s.words}")
                    appendLine("textos reutilizados (caché): ${s.cacheHits}")
                    if (opts.protect) appendLine("bloques de código protegidos: ${s.protectedBlocks}")
                    if (opts.gloss != null) appendLine("términos del glosario aplicados: ${s.glossaryHits}")
                    appendLine("bloques dejados en inglés: ${s.keptEnglish}")
                    appendLine("páginas con OCR: ${s.ocrPages}")
                    if (opts.imageText) appendLine("páginas con texto en imágenes traducido: ${s.imagePages}")
                    appendLine("detección de tablas y columnas: ${if (opts.layout) "sí" else "no"}")
                    appendLine("motor: ${when {
                        apiKey != null -> "Claude (" + Translator.MODEL + ") + respaldo offline"
                        internet -> "Google por internet + respaldo offline"
                        else -> "offline (ML Kit)"
                    }}")
                    if (apiKey != null || internet) appendLine("textos traducidos por respaldo offline: ${tr.fallbackTexts}")
                    appendLine("páginas rotadas omitidas: ${s.skippedPages}")
                    tr.warning?.let { appendLine("AVISO: $it") }
                    append("páginas con error: ${s.errors}")
                }
                s.phase = "Listo"
                if (preview) { s.phase = "Vista previa lista"; s.previewReady = true }
                finished = true
            } catch (e: CancellationException) {
                TranslationState.phase = if (preview) "Vista previa cancelada" else "Cancelado: podés reanudar desde donde quedó"
            } catch (e: Throwable) {
                TranslationState.error = e.message ?: e.javaClass.simpleName
                TranslationState.phase = "Error"
            } finally {
                tr.close()
                disk.close()
                // solo si terminó bien se borra el trabajo guardado; si no, queda para reanudar
                if (finished && !preview) { tmp.delete(); JobStore.clear(applicationContext) }
                TranslationState.running = false
                try { wake?.release() } catch (e: Exception) {}
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    companion object { const val CHANNEL = "traduccion" }
}
