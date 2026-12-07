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
    @Volatile var job: Job? = null

    fun reset() {
        phase = "Preparando"; done = 0; total = 0; error = null; report = null
        blocks = 0; words = 0; protectedBlocks = 0; keptEnglish = 0; errors = 0
        skippedPages = 0; ocrPages = 0; warning = null; cacheHits = 0; startedAt = System.currentTimeMillis()
    }

    fun etaText(): String {
        if (done <= 0 || total <= 0) return ""
        val el = (System.currentTimeMillis() - startedAt) / 1000.0
        val left = el / done * (total - done)
        val m = (left / 60).toInt()
        return if (m >= 1) "~${m} min restantes" else "~${left.toInt()} s restantes"
    }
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
        val outUri = Uri.parse(intent.getStringExtra("out"))
        val opts = Opts(
            intent.getBooleanExtra("protect", false),
            intent.getStringArrayListExtra("extra") ?: arrayListOf(),
            intent.getBooleanExtra("ocr", true),
        )
        val apiKey = intent.getStringExtra("apikey")?.trim()?.takeIf { it.isNotEmpty() }
        val internet = intent.getBooleanExtra("internet", false)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "traducirpdf:work").apply { acquire(6 * 60 * 60 * 1000L) }

        TranslationState.reset()
        TranslationState.running = true
        TranslationState.job = scope.launch {
            val tmp = File(cacheDir, "entrada.pdf")
            val tr = Translator(apiKey, internet)
            try {
                TranslationState.phase = "Copiando archivo"
                contentResolver.openInputStream(inUri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }

                TranslationState.phase = "Descargando modelo (solo la primera vez)"
                tr.ensureModel()

                // notificación con progreso
                val ticker = launch {
                    while (true) {
                        val s = TranslationState
                        val text = if (s.total > 0) "${s.done}/${s.total} páginas · ${s.etaText()}" else s.phase
                        nm.notify(1, notif(text, if (s.total > 0) s.done * 100 / s.total else null))
                        kotlinx.coroutines.delay(1500)
                    }
                }
                contentResolver.openOutputStream(outUri, "wt")!!.let { BufferedOutputStream(it, 1 shl 20) }.use { out ->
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
                    appendLine("bloques dejados en inglés: ${s.keptEnglish}")
                    appendLine("páginas con OCR: ${s.ocrPages}")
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
            } catch (e: CancellationException) {
                TranslationState.phase = "Cancelado"
            } catch (e: Throwable) {
                TranslationState.error = e.message ?: e.javaClass.simpleName
                TranslationState.phase = "Error"
            } finally {
                tr.close()
                tmp.delete()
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
