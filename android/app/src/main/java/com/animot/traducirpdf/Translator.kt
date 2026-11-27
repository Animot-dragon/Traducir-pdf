package com.animot.traducirpdf

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Traductor EN→ES en el dispositivo (ML Kit). El modelo (~30 MB) se baja una sola vez. */
class Translator {
    private val tr = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )
    private val cache = HashMap<String, String>()
    private val gate = Semaphore(3)
    var cacheHits = 0
        private set

    suspend fun ensureModel() {
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
    }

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

    private suspend fun one(text: String): String {
        synchronized(cache) { cache[text]?.let { cacheHits++; return it } }
        val res = gate.withPermit {
            val parts = ArrayList<String>()
            for (c in chunks(text)) parts.add(tr.translate(c).await())
            parts.joinToString(" ")
        }
        synchronized(cache) {
            if (cache.size > 20000) cache.clear()
            cache[text] = res
        }
        return res
    }

    suspend fun translateAll(texts: List<String>): List<String> = coroutineScope {
        texts.map { t -> async { if (t.isBlank()) t else try { one(t) } catch (e: Exception) { t } } }.awaitAll()
    }

    fun close() = tr.close()
}
