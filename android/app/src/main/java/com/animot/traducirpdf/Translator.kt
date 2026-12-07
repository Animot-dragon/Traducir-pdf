package com.animot.traducirpdf

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Traductor EN→ES.
 *  - Offline: ML Kit en el dispositivo (modelo ~30 MB, se baja una vez).
 *  - Claude (opcional): mejor calidad con tu API key; si falla, cae al motor offline.
 *  - Internet gratis (opcional): Google Translate sin API key; si falla o te bloquea, cae al motor offline.
 *  Prioridad: Claude (si hay key) > Google (si está activado) > offline.
 *
 * Es seguro llamarlo desde varias corrutinas a la vez (el pipeline traduce varias páginas en paralelo).
 */
class Translator(
    private val apiKey: String? = null,
    private val internet: Boolean = false,
    private val disk: DiskCache? = null,
) {
    private val tr = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )
    private val cache = HashMap<String, String>()
    private val gate = Semaphore(3)
    private val onlineGate = Semaphore(4)
    @Volatile private var onlineDisabled = false
    @Volatile private var googleDisabled = false
    @Volatile private var modelReady = false
    private val googleFails = AtomicInteger()
    private val useClaude get() = !apiKey.isNullOrBlank()
    val online get() = (useClaude && !onlineDisabled) || (!useClaude && internet && !googleDisabled)
    private val wantsOnline get() = useClaude || internet
    /** Etiqueta del motor principal: separa en el caché de disco lo que produjo cada motor. */
    private val tag get() = if (useClaude) "claude:$MODEL" else if (internet) "google" else "offline"

    private val hits = AtomicInteger()
    private val batchCount = AtomicInteger()
    private val fallback = AtomicInteger()
    val cacheHits: Int get() = hits.get()
    val onlineBatches: Int get() = batchCount.get()
    val fallbackTexts: Int get() = fallback.get()

    @Volatile var warning: String? = null
        private set

    private class ApiError(val code: Int, val retryAfterMs: Long) : IOException("API $code")

    suspend fun ensureModel() {
        try {
            tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            modelReady = true
        } catch (e: Exception) {
            if (!wantsOnline) throw e // sin motor de internet, el modelo offline es imprescindible
        }
    }

    // ------------------------------------------------------------ offline
    private val sentenceSplit = Regex("(?<=[.!?])\\s+")

    private fun chunks(text: String, max: Int = 900): List<String> {
        if (text.length <= max) return listOf(text)
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (s in text.split(sentenceSplit)) {
            if (cur.isNotEmpty() && cur.length + s.length + 1 > max) {
                out.add(cur.toString()); cur.setLength(0)
            }
            if (s.length > max) {
                s.chunked(max).forEach { out.add(it) }
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(s)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private suspend fun offline(text: String): String {
        if (!modelReady) return text
        return gate.withPermit {
            val parts = ArrayList<String>()
            for (c in chunks(text)) parts.add(tr.translate(c).await())
            parts.joinToString(" ")
        }
    }

    // ------------------------------------------------------------ Claude
    private fun callClaude(prompt: String): String {
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 20000
            c.readTimeout = 120000
            c.doOutput = true
            c.setRequestProperty("x-api-key", apiKey)
            c.setRequestProperty("anthropic-version", "2023-06-01")
            c.setRequestProperty("content-type", "application/json")
            val body = JSONObject()
                .put("model", MODEL)
                .put("max_tokens", 8000)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 401 || code == 403) throw SecurityException("API key rechazada ($code)")
            if (code !in 200..299) {
                val wait = (c.getHeaderField("retry-after")?.trim()?.toDoubleOrNull() ?: 0.0) * 1000
                throw ApiError(code, wait.toLong())
            }
            return JSONObject(txt).getJSONArray("content").getJSONObject(0).getString("text")
        } finally {
            c.disconnect()
        }
    }

    private val tagRx = Regex("<t id=\"(\\d+)\">(.*?)</t>", RegexOption.DOT_MATCHES_ALL)

    private suspend fun claudeBatch(texts: List<String>): List<String?> {
        val numbered = texts.mapIndexed { i, t -> "<t id=\"$i\">$t</t>" }.joinToString("\n")
        val prompt = "Eres un traductor profesional de inglés a español. Traduce al español (neutro, natural, " +
            "con terminología técnica correcta) cada elemento <t>. " +
            "Los textos son bloques de una misma página de un PDF y se volverán a escribir en el mismo espacio: " +
            "sé fiel pero conciso, sin agregar explicaciones. " +
            "Conserva exactamente números, URLs, código, siglas, nombres propios y cualquier marcador del tipo ZQX0XQZ " +
            "(no los traduzcas ni los modifiques). Devuelve SOLO los mismos elementos <t id=\"n\">…</t>, " +
            "uno por elemento, sin comentarios.\n\n$numbered"
        var last: Exception? = null
        for (attempt in 0 until 4) {
            try {
                val body = onlineGate.withPermit { withContext(Dispatchers.IO) { callClaude(prompt) } }
                val found = tagRx.findAll(body).associate { it.groupValues[1].toInt() to it.groupValues[2].trim() }
                batchCount.incrementAndGet()
                return texts.indices.map { found[it] }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                onlineDisabled = true
                warning = "La API key fue rechazada: se usó el motor offline."
                return texts.map { null }
            } catch (e: ApiError) {
                last = e
                // errores 4xx (salvo 408/429) no mejoran reintentando
                if (e.code in 400..499 && e.code != 408 && e.code != 429) break
                delay(max(e.retryAfterMs, 1500L * (attempt + 1)))
            } catch (e: Exception) {
                last = e
                delay(1500L * (attempt + 1))
            }
        }
        warning = "Claude no respondió en algunos lotes (${last?.message}); se usó el motor offline."
        return texts.map { null }
    }

    // ------------------------------------------------------------ Google (internet, sin API key)
    private fun callGoogle(q: String): String {
        val c = URL("https://translate.googleapis.com/translate_a/single").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.doOutput = true
            c.setRequestProperty("content-type", "application/x-www-form-urlencoded;charset=UTF-8")
            c.setRequestProperty("user-agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            val form = "client=gtx&sl=en&tl=es&dt=t&q=" + java.net.URLEncoder.encode(q, "UTF-8")
            c.outputStream.use { it.write(form.toByteArray()) }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val wait = (c.getHeaderField("retry-after")?.trim()?.toDoubleOrNull() ?: 0.0) * 1000
                throw ApiError(code, wait.toLong())
            }
            val parts = JSONArray(txt).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val seg = parts.optJSONArray(i) ?: continue
                sb.append(seg.optString(0, ""))
            }
            if (sb.isEmpty()) throw IOException("respuesta vacía")
            return sb.toString()
        } finally {
            c.disconnect()
        }
    }

    /** Traduce un texto con Google; devuelve null si no se pudo (se usará el motor offline). */
    private suspend fun googleOne(text: String): String? {
        if (googleDisabled) return null
        val parts = ArrayList<String>()
        for (chunk in chunks(text, 4000)) {
            var got: String? = null
            for (attempt in 0 until 3) {
                try {
                    got = onlineGate.withPermit { withContext(Dispatchers.IO) { callGoogle(chunk) } }
                    googleFails.set(0)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiError) {
                    delay(max(e.retryAfterMs, 1200L * (attempt + 1)))
                } catch (e: Exception) {
                    delay(1200L * (attempt + 1))
                }
            }
            if (got == null) {
                // muchos fallos seguidos (sin internet o Google te limita): se deja de insistir
                if (googleFails.incrementAndGet() >= 6) {
                    googleDisabled = true
                    warning = "Google no respondió (sin internet o límite de uso): se usó el motor offline."
                }
                return null
            }
            parts.add(got)
        }
        batchCount.incrementAndGet()
        return parts.joinToString(" ")
    }

    // ------------------------------------------------------------ API
    suspend fun translateAll(texts: List<String>): List<String> {
        val res = arrayOfNulls<String>(texts.size)
        val pending = ArrayList<Int>()
        for ((i, t) in texts.withIndex()) {
            if (t.isBlank()) { res[i] = t; continue }
            val hit = synchronized(cache) { cache[t] }
            if (hit != null) { hits.incrementAndGet(); res[i] = hit } else pending.add(i)
        }
        // caché en disco (lo traducido en ejecuciones anteriores: así se puede reanudar)
        if (pending.isNotEmpty() && disk != null) {
            val got = try {
                withContext(Dispatchers.IO) { disk.getMany(tag, pending.map { texts[it] }) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyMap() }
            if (got.isNotEmpty()) {
                val rest = ArrayList<Int>()
                for (i in pending) {
                    val v = got[texts[i]]
                    if (v != null) {
                        hits.incrementAndGet(); res[i] = v
                        synchronized(cache) { if (cache.size > 20000) cache.clear(); cache[texts[i]] = v }
                    } else rest.add(i)
                }
                pending.clear(); pending.addAll(rest)
            }
        }
        val main = BooleanArray(texts.size) // ¿lo produjo el motor principal (y no el respaldo)?
        if (pending.isNotEmpty() && useClaude && !onlineDisabled) {
            val batches = ArrayList<List<Int>>()
            var cur = ArrayList<Int>()
            var size = 0
            for (i in pending) {
                if (cur.isNotEmpty() && (size + texts[i].length > 6000 || cur.size >= 40)) {
                    batches.add(cur); cur = ArrayList(); size = 0
                }
                cur.add(i); size += texts[i].length
            }
            if (cur.isNotEmpty()) batches.add(cur)
            coroutineScope {
                batches.map { b ->
                    async {
                        val out = claudeBatch(b.map { texts[it] })
                        for ((k, idx) in b.withIndex()) out[k]?.let { res[idx] = it; main[idx] = true }
                    }
                }.awaitAll()
            }
        }
        if (pending.isNotEmpty() && !useClaude && internet && !googleDisabled) {
            coroutineScope {
                pending.map { i -> async { googleOne(texts[i])?.let { res[i] = it; main[i] = true } } }.awaitAll()
            }
        }
        // lo que falte (o todo, en modo offline) se traduce en el dispositivo
        coroutineScope {
            pending.filter { res[it] == null }.map { i ->
                async {
                    var okOffline = true
                    res[i] = try {
                        offline(texts[i])
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        okOffline = false
                        texts[i]
                    }
                    if (wantsOnline) {
                        fallback.incrementAndGet()
                    } else if (okOffline && modelReady) {
                        main[i] = true
                    }
                    Unit
                }
            }.awaitAll()
        }
        for (i in pending) synchronized(cache) {
            if (cache.size > 20000) cache.clear()
            cache[texts[i]] = res[i]!!
        }
        // se guarda en disco solo lo del motor principal: un respaldo offline no debe "congelarse"
        // en el caché de Claude/Google, para que al reanudar se vuelva a intentar con el motor bueno
        if (disk != null) {
            val fresh = pending.filter { main[it] }.map { texts[it] to res[it]!! }
            if (fresh.isNotEmpty()) {
                try { withContext(Dispatchers.IO) { disk.putMany(tag, fresh) } }
                catch (e: CancellationException) { throw e } catch (e: Exception) {}
            }
        }
        return res.map { it!! }
    }

    fun close() = tr.close()

    companion object { const val MODEL = "claude-haiku-5-5" }
}
