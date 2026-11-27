package com.animot.traducirpdf

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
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

/**
 * Traductor EN→ES.
 *  - Offline: ML Kit en el dispositivo (modelo ~30 MB, se baja una vez).
 *  - Claude (opcional): mejor calidad con tu API key; si falla, cae al motor offline.
 */
class Translator(private val apiKey: String? = null) {
    private val tr = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )
    private val cache = HashMap<String, String>()
    private val gate = Semaphore(3)
    private var onlineDisabled = false
    private var modelReady = false
    val online get() = !apiKey.isNullOrBlank() && !onlineDisabled
    var cacheHits = 0
        private set
    var onlineBatches = 0
        private set
    var fallbackTexts = 0
        private set
    var warning: String? = null
        private set

    suspend fun ensureModel() {
        try {
            tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            modelReady = true
        } catch (e: Exception) {
            if (apiKey.isNullOrBlank()) throw e // sin Claude, el modelo es imprescindible
        }
    }

    // ------------------------------------------------------------ offline
    private val sentenceSplit = Regex("(?<=[.!?])\\s+")

    private fun chunks(text: String): List<String> {
        if (text.length <= 900) return listOf(text)
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (s in text.split(sentenceSplit)) {
            if (cur.isNotEmpty() && cur.length + s.length + 1 > 900) {
                out.add(cur.toString()); cur.setLength(0)
            }
            if (s.length > 900) {
                s.chunked(900).forEach { out.add(it) }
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
        val txt = (if (code in 200..299) c.inputStream else c.errorStream).bufferedReader().use { it.readText() }
        if (code == 401 || code == 403) throw SecurityException("API key rechazada ($code)")
        if (code !in 200..299) throw IOException("API $code")
        return JSONObject(txt).getJSONArray("content").getJSONObject(0).getString("text")
    }

    private suspend fun claudeBatch(texts: List<String>): List<String?> {
        val numbered = texts.mapIndexed { i, t -> "<t id=\"$i\">$t</t>" }.joinToString("\n")
        val prompt = "Traduce al español (neutro, natural, con terminología técnica correcta) cada elemento <t>. " +
            "Conserva exactamente números, URLs, código, siglas, nombres propios y cualquier marcador del tipo ZQX0XQZ " +
            "(no los traduzcas ni los modifiques). Devuelve SOLO los mismos elementos <t id=\"n\">…</t>, " +
            "uno por elemento, sin comentarios.\n\n$numbered"
        var last: Exception? = null
        for (attempt in 0 until 4) {
            try {
                val body = withContext(Dispatchers.IO) { callClaude(prompt) }
                val found = Regex("<t id=\"(\\d+)\">(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(body).associate { it.groupValues[1].toInt() to it.groupValues[2].trim() }
                onlineBatches++
                return texts.indices.map { found[it] }
            } catch (e: SecurityException) {
                onlineDisabled = true
                warning = "La API key fue rechazada: se usó el motor offline."
                return texts.map { null }
            } catch (e: Exception) {
                last = e
                delay(1500L * (attempt + 1))
            }
        }
        warning = "Claude no respondió en algunos lotes (${last?.message}); se usó el motor offline."
        return texts.map { null }
    }

    // ------------------------------------------------------------ API
    suspend fun translateAll(texts: List<String>): List<String> {
        val res = arrayOfNulls<String>(texts.size)
        val pending = ArrayList<Int>()
        for ((i, t) in texts.withIndex()) {
            if (t.isBlank()) { res[i] = t; continue }
            val hit = synchronized(cache) { cache[t] }
            if (hit != null) { cacheHits++; res[i] = hit } else pending.add(i)
        }
        if (pending.isNotEmpty() && online) {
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
                        for ((k, idx) in b.withIndex()) out[k]?.let { res[idx] = it }
                    }
                }.awaitAll()
            }
        }
        // lo que falte (o todo, en modo offline) se traduce en el dispositivo
        coroutineScope {
            pending.filter { res[it] == null }.map { i ->
                async {
                    res[i] = try { offline(texts[i]) } catch (e: Exception) { texts[i] }
                    if (online || !apiKey.isNullOrBlank()) fallbackTexts++
                }
            }.awaitAll()
        }
        for (i in pending) synchronized(cache) {
            if (cache.size > 20000) cache.clear()
            cache[texts[i]] = res[i]!!
        }
        return res.map { it!! }
    }

    fun close() = tr.close()

    companion object { const val MODEL = "claude-haiku-5-5" }
}
