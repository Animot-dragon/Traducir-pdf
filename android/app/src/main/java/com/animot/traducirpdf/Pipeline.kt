package com.animot.traducirpdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.OutputStream
import java.io.Writer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Opts(
    val protect: Boolean, val extra: List<String>, val ocr: Boolean = true,
    glossary: List<Pair<String, String>> = emptyList(),
) {
    val gloss: Protect.Glossary? = Protect.Glossary.of(glossary)
}

/**
 * Procesa el PDF página por página (memoria acotada: PDFBox usa archivos temporales).
 *
 * Velocidad: las páginas se leen en orden, pero su traducción se lanza en segundo plano y se
 * dibuja en orden cuando está lista, así que varias páginas se traducen a la vez.
 * El PDF solo lo toca un hilo a la vez (PDFBox no es thread-safe).
 */
object Pipeline {
    private class Word(
        val text: String, val x0: Float, val x1: Float, val y: Float, val size: Float,
        val mono: Boolean, val bold: Boolean,
        val italic: Boolean = false, val serif: Boolean = false,
    )

    private class Seg(val words: List<Word>) {
        val x0 = words.minOf { it.x0 }
        val x1 = words.maxOf { it.x1 }
        val y = words.first().y
        val size = words.map { it.size }.average().toFloat()
        val chars = words.sumOf { it.text.length }
        val monoChars = words.filter { it.mono }.sumOf { it.text.length }
        val boldChars = words.filter { it.bold }.sumOf { it.text.length }
        val italicChars = words.filter { it.italic }.sumOf { it.text.length }
        val serifChars = words.filter { it.serif }.sumOf { it.text.length }
        val mono get() = monoChars * 2 > chars
        fun text(protect: Boolean): String = words.joinToString(" ") {
            if (protect && it.mono) "${Protect.MS}${it.text}${Protect.ME}" else it.text
        }
    }

    private class Block(first: Seg) {
        val segs = arrayListOf(first)
        var x0 = first.x0
        var x1 = first.x1
        fun add(s: Seg) { segs.add(s); x0 = min(x0, s.x0); x1 = max(x1, s.x1) }
        val top get() = segs.minOf { it.y - it.size * 0.85f }
        val bottom get() = segs.maxOf { it.y + it.size * 0.25f }
        val size get() = segs.map { it.size }.average().toFloat()
        val chars get() = segs.sumOf { it.chars }
        val monoRatio get() = segs.sumOf { it.monoChars }.toFloat() / max(1, chars)
        val bold get() = segs.sumOf { it.boldChars } * 2 > chars
        val italic get() = segs.sumOf { it.italicChars } * 2 > chars
        val serif get() = segs.sumOf { it.serifChars } * 2 > chars

        /** ¿Texto centrado? (varias líneas simétricas, o una línea centrada en la página). */
        fun centered(pageW: Float): Boolean {
            if (segs.size >= 2) {
                val gaps = segs.map { (it.x0 - x0) - (x1 - it.x1) }
                return gaps.all { abs(it) < 3f } && segs.any { (x1 - it.x1) > 4f }
            }
            val c = (x0 + x1) / 2f
            return abs(c - pageW / 2f) < 0.02f * pageW && (x1 - x0) < 0.8f * pageW
        }
    }

    private class Extractor : PDFTextStripper() {
        val words = ArrayList<Word>()
        init { sortByPosition = true }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            if (textPositions.isEmpty() || text.isBlank()) return
            if (textPositions.any { it.dir != 0f }) return // texto rotado: se deja intacto
            val first = textPositions.first()
            val last = textPositions.last()
            val font = first.font
            val mono = try {
                Protect.isMonoFont(font?.name, font?.fontDescriptor?.isFixedPitch == true)
            } catch (e: Exception) { false }
            val name = try { font?.name ?: "" } catch (e: Exception) { "" }
            val bold = try {
                name.contains("bold", true) || name.contains("black", true) || name.contains("heavy", true) ||
                    font?.fontDescriptor?.isForceBold == true
            } catch (e: Exception) { false }
            val italic = try {
                name.contains("italic", true) || name.contains("oblique", true) ||
                    font?.fontDescriptor?.isItalic == true
            } catch (e: Exception) { false }
            val serif = try {
                !name.contains("sans", true) && (SERIF_NAME.containsMatchIn(name) || font?.fontDescriptor?.isSerif == true)
            } catch (e: Exception) { false }
            words.add(
                Word(
                    text, first.xDirAdj, last.xDirAdj + last.widthDirAdj, first.yDirAdj,
                    textPositions.map { it.fontSizeInPt }.average().toFloat(), mono, bold, italic, serif,
                )
            )
        }
    }

    private object NullWriter : Writer() {
        override fun write(cbuf: CharArray, off: Int, len: Int) {}
        override fun flush() {}
        override fun close() {}
    }

    private fun buildSegs(words: List<Word>): List<Seg> {
        val sorted = words.sortedWith(compareBy({ it.y }, { it.x0 }))
        val lines = ArrayList<MutableList<Word>>()
        for (w in sorted) {
            val last = lines.lastOrNull()
            if (last != null && abs(w.y - last[0].y) <= 0.5f * max(w.size, last[0].size)) last.add(w)
            else lines.add(mutableListOf(w))
        }
        val segs = ArrayList<Seg>()
        for (line in lines) {
            line.sortBy { it.x0 }
            var cur = ArrayList<Word>()
            for (w in line) {
                if (cur.isNotEmpty() && w.x0 - cur.last().x1 > 2.5f * max(w.size, cur.last().size)) {
                    segs.add(Seg(cur)); cur = ArrayList()
                }
                cur.add(w)
            }
            if (cur.isNotEmpty()) segs.add(Seg(cur))
        }
        return segs
    }

    private fun buildBlocks(words: List<Word>): List<Block> {
        val segs = buildSegs(words).sortedWith(compareBy({ it.y }, { it.x0 }))
        val blocks = ArrayList<Block>()
        for (s in segs) {
            var target: Block? = null
            for (b in blocks.asReversed().take(10)) {
                val last = b.segs.last()
                val dy = s.y - last.y
                val ov = min(b.x1, s.x1) - max(b.x0, s.x0)
                if (dy > 0.3f * s.size && dy <= 1.75f * s.size &&
                    abs(s.size - last.size) <= 0.2f * max(s.size, last.size) + 0.1f &&
                    ov >= 0.3f * min(b.x1 - b.x0, s.x1 - s.x0) && s.mono == last.mono
                ) { target = b; break }
            }
            if (target != null) target.add(s) else blocks.add(Block(s))
        }
        return blocks
    }

    private val SERIF_NAME = Regex(
        "(?i)times|georgia|garamond|minion|palatino|cambria|baskerville|bookman|century|serif|caslon|charter|" +
            "utopia|didot|bodoni|merriweather|lora|cmr|cmbx|cmti|libertin|sabon|goudy|plantin"
    )
    private val LETTERS = Regex("[A-Za-zÀ-ÿ]")
    private val URLONLY = Regex("^(https?://|www\\.|\\S+@\\S+\\.\\S+)\\S*$")
    private val SPACES = Regex("\\s+")
    private val LIGS = mapOf('ﬀ' to "ff", 'ﬁ' to "fi", 'ﬂ' to "fl", 'ﬃ' to "ffi", 'ﬄ' to "ffl")

    /** literal = solo contiene términos del glosario: se reemplazan sin pasar por el traductor. */
    private class Item(val b: Block, val text: String, val masks: List<String>, val literal: Boolean = false)

    /** Una página ya leída, con su traducción en marcha. */
    private class Prep(
        val idx: Int,
        val items: List<Item>,
        val uniq: List<String>,
        val deferred: Deferred<List<String>>,
        val allBlocks: List<Block>,
        val bmp: Bitmap?,
        val f: Float,
    )

    // ------------------------------------------------------------ fuentes
    private const val SANS = 0
    private const val SERIF = 1
    private const val MONO = 2

    /**
     * Fuentes embebidas (Noto: tildes, ñ, ¿ ¡, comillas…) que copian el estilo del original.
     * Cada fuente se incrusta solo con los caracteres usados (el PDF no crece mucho).
     * Si alguna no se puede cargar, se usa la estándar del PDF (Helvetica/Times/Courier): nunca falla.
     */
    private class Fonts(private val ctx: Context, private val doc: PDDocument) {
        private val cache = HashMap<String, PDFont>()

        fun get(kind: Int, bold: Boolean, italic: Boolean): PDFont {
            val key = "$kind$bold$italic"
            return cache.getOrPut(key) { load(kind, bold, italic) ?: standard(kind, bold, italic) }
        }

        private fun load(kind: Int, bold: Boolean, italic: Boolean): PDFont? {
            val style = when {
                bold && italic -> "bolditalic"
                bold -> "bold"
                italic -> "italic"
                else -> "regular"
            }
            val file = when (kind) {
                SERIF -> "notoserif-$style"
                MONO -> "notosansmono-${if (bold) "bold" else "regular"}"
                else -> "notosans-$style"
            }
            return try {
                ctx.assets.open("fonts/$file.ttf").use { PDType0Font.load(doc, it, true) }
            } catch (e: Throwable) { null }
        }

        private fun standard(kind: Int, bold: Boolean, italic: Boolean): PDFont = when (kind) {
            SERIF -> when {
                bold && italic -> PDType1Font.TIMES_BOLD_ITALIC
                bold -> PDType1Font.TIMES_BOLD
                italic -> PDType1Font.TIMES_ITALIC
                else -> PDType1Font.TIMES_ROMAN
            }
            MONO -> if (bold) PDType1Font.COURIER_BOLD else PDType1Font.COURIER
            else -> when {
                bold && italic -> PDType1Font.HELVETICA_BOLD_OBLIQUE
                bold -> PDType1Font.HELVETICA_BOLD
                italic -> PDType1Font.HELVETICA_OBLIQUE
                else -> PDType1Font.HELVETICA
            }
        }
    }

    // ------------------------------------------------------------ dibujo
    private val okChars = HashMap<Pair<PDFont, Char>, Boolean>()

    /** Caracteres que la fuente estándar no tiene → equivalente simple (o nada). */
    private fun mapChar(c: Char): String = when (c) {
        ' ', ' ', ' ', ' ', ' ', ' ', ' ' -> " "
        '‐', '‑', '‒', '−' -> "-"
        '​', '‌', '‍', '­', '﻿' -> ""
        '→' -> "->"
        '←' -> "<-"
        '≥' -> ">="
        '≤' -> "<="
        '≠' -> "!="
        '≈' -> "~"
        else -> c.toString()
    }

    private fun has(font: PDFont, c: Char): Boolean =
        okChars.getOrPut(font to c) {
            try { font.getStringWidth(c.toString()); true } catch (e: Exception) { false }
        }

    private fun safe(font: PDFont, s: String): String {
        val sb = StringBuilder()
        for (c0 in s) {
            if (c0 == '\u200B' || c0 == '\u200C' || c0 == '\u200D' || c0 == '\u00AD' || c0 == '\uFEFF') continue
            if (c0 != '\u00A0' && has(font, c0)) { sb.append(c0); continue }
            for (c in mapChar(c0)) sb.append(if (has(font, c)) c else '?')
        }
        return sb.toString()
    }

    private class Tok(val text: String, val mono: Boolean, val spaceBefore: Boolean)

    private fun tokens(tr: String, masks: List<String>): List<Tok> {
        val out = ArrayList<Tok>()
        var space = false
        fun add(str: String, mono: Boolean) {
            var i = 0
            while (i < str.length) {
                if (str[i].isWhitespace()) { space = true; i++; continue }
                var j = i
                while (j < str.length && !str[j].isWhitespace()) j++
                out.add(Tok(str.substring(i, j), mono, space && out.isNotEmpty()))
                space = false
                i = j
            }
        }
        var last = 0
        for (m in Protect.PH.findAll(tr)) {
            add(tr.substring(last, m.range.first), false)
            val mk = masks.getOrElse(m.groupValues[1].toInt()) { "" }
            if (mk.startsWith(Protect.GL)) add(mk.substring(1), false) else add(mk, true)
            last = m.range.last + 1
        }
        add(tr.substring(last), false)
        return out
    }

    /** Espacio libre debajo del bloque hasta el siguiente bloque de la misma columna (o el borde). */
    private fun roomBelow(b: Block, all: List<Block>, pageH: Float): Float {
        var limit = pageH - 6f
        for (o in all) {
            if (o === b) continue
            if (o.top < b.bottom - 1f) continue
            if (min(b.x1, o.x1) - max(b.x0, o.x0) <= 0f) continue
            limit = min(limit, o.top)
        }
        return max(0f, limit - b.bottom - 1f)
    }

    private fun drawBlock(
        cs: PDPageContentStream, crop: PDRectangle,
        item: Item, tr: String, bg: Int, fg: Int, room: Float, fonts: Fonts,
    ) {
        val b = item.b
        val pad = 1f
        val xL = crop.lowerLeftX + b.x0 - pad
        val w = (b.x1 - b.x0) + 2 * pad
        val topAdj = b.top - pad
        val h = (b.bottom - b.top) + 2 * pad
        val yBottom = crop.lowerLeftY + crop.height - (topAdj + h)

        cs.setNonStrokingColor(Color.red(bg), Color.green(bg), Color.blue(bg))
        cs.addRect(xL, yBottom, w, h)
        cs.fill()

        val normal: PDFont = fonts.get(if (b.serif) SERIF else SANS, b.bold, b.italic)
        val mono: PDFont = fonts.get(MONO, b.bold, false)
        val toks = tokens(tr, item.masks).map { t -> Tok(safe(if (t.mono) mono else normal, t.text), t.mono, t.spaceBefore) }
        if (toks.isEmpty()) return
        val units = ArrayList<ArrayList<Tok>>()
        for (t in toks) if (t.spaceBefore || units.isEmpty()) units.add(arrayListOf(t)) else units.last().add(t)

        fun wid(t: Tok, size: Float) = (if (t.mono) mono else normal).getStringWidth(t.text) / 1000f * size
        val maxW = max(1f, b.x1 - b.x0)
        var size = b.size
        val minSize = max(4f, b.size * 0.5f)
        // el español ocupa más: se permite usar el espacio libre de abajo antes de achicar la letra
        val availH = h * 1.05f + min(room, h * 0.9f)
        var lines: List<List<ArrayList<Tok>>>
        while (true) {
            val spaceW = normal.getStringWidth(" ") / 1000f * size
            val ls = ArrayList<ArrayList<ArrayList<Tok>>>()
            var cur = ArrayList<ArrayList<Tok>>()
            var cw = 0f
            var widest = 0f
            for (u in units) {
                val uw = u.sumOf { t -> wid(t, size).toDouble() }.toFloat()
                if (uw > widest) widest = uw
                if (cur.isNotEmpty() && cw + spaceW + uw > maxW) { ls.add(cur); cur = ArrayList(); cw = 0f }
                cw += (if (cur.isEmpty()) 0f else spaceW) + uw
                cur.add(u)
            }
            if (cur.isNotEmpty()) ls.add(cur)
            lines = ls
            val fits = ls.size * size * 1.15f <= availH && widest <= maxW * 1.02f
            if (fits || size <= minSize) break
            size = max(minSize, size - 0.5f)
        }

        val centered = b.centered(crop.width)
        val spaceW = normal.getStringWidth(" ") / 1000f * size
        val yTop = crop.lowerLeftY + crop.height - topAdj
        cs.setNonStrokingColor(Color.red(fg), Color.green(fg), Color.blue(fg))
        for ((li, line) in lines.withIndex()) {
            val dx = if (centered) {
                val lw = line.sumOf { u -> u.sumOf { t -> wid(t, size).toDouble() } }.toFloat() + spaceW * (line.size - 1)
                max(0f, (maxW - lw) / 2f)
            } else 0f
            cs.beginText()
            cs.newLineAtOffset(xL + pad + dx, yTop - size * 0.9f - li * size * 1.15f)
            for ((ui, u) in line.withIndex()) {
                if (ui > 0) { cs.setFont(normal, size); cs.showText(" ") }
                for (t in u) { cs.setFont(if (t.mono) mono else normal, size); cs.showText(t.text) }
            }
            cs.endText()
        }
    }

    private fun sampleFg(b: Bitmap, f: Float, blk: Block, bg: Int): Int {
        val x0 = (blk.x0 * f).toInt().coerceIn(0, b.width - 1)
        val x1 = (blk.x1 * f).toInt().coerceIn(x0, b.width - 1)
        val y0 = (blk.top * f).toInt().coerceIn(0, b.height - 1)
        val y1 = (blk.bottom * f).toInt().coerceIn(y0, b.height - 1)
        val sx = max(1, (x1 - x0) / 60)
        val sy = max(1, (y1 - y0) / 14)
        var best = bg
        var bd = -1
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = b.getPixel(x, y)
                val d = abs(Color.red(p) - Color.red(bg)) + abs(Color.green(p) - Color.green(bg)) + abs(Color.blue(p) - Color.blue(bg))
                if (d > bd) { bd = d; best = p }
                x += sx
            }
            y += sy
        }
        if (bd >= 120) return best or (0xFF shl 24)
        val lum = 0.299f * Color.red(bg) + 0.587f * Color.green(bg) + 0.114f * Color.blue(bg)
        return if (lum < 110f) Color.WHITE else Color.BLACK
    }

    private fun renderPage(renderer: PdfRenderer?, idx: Int, f: Float): Bitmap? {
        if (renderer == null) return null
        return try {
            renderer.openPage(idx).use { rp ->
                val bw = max(1, (rp.width * f).toInt())
                val bh = max(1, (rp.height * f).toInt())
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { b ->
                    b.eraseColor(Color.WHITE)
                    rp.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        } catch (e: Exception) { null }
    }

    private suspend fun ocrWords(rec: TextRecognizer, bmp: Bitmap, f: Float): List<Word> {
        val res = rec.process(InputImage.fromBitmap(bmp, 0)).await()
        val out = ArrayList<Word>()
        for (blk in res.textBlocks) for (ln in blk.lines) {
            val r = ln.boundingBox ?: continue
            val lh = r.height() / f
            if (lh < 3f || ln.text.isBlank()) continue
            out.add(Word(ln.text, r.left / f, r.right / f, r.bottom / f - 0.2f * lh, lh * 0.8f, false, false))
        }
        return out
    }

    /** ¿La página tiene una imagen grande (o formularios que pueden contenerla)? Solo entonces vale la pena el OCR. */
    private fun hasBigImage(page: PDPage): Boolean = try {
        val res = page.resources
        if (res == null) true else {
            var found = false
            for (n in res.xObjectNames) {
                val x = res.getXObject(n)
                if (x is PDFormXObject || (x is PDImageXObject && x.width >= 300 && x.height >= 300)) { found = true; break }
            }
            found
        }
    } catch (e: Exception) { true }

    // ------------------------------------------------------------ marcadores
    private fun collectOutline(node: PDOutlineNode?, out: ArrayList<PDOutlineItem>) {
        var item: PDOutlineItem? = node?.firstChild
        while (item != null) {
            out.add(item)
            collectOutline(item, out)
            item = item.nextSibling
        }
    }

    /** Traduce todos los marcadores (índice) y el título del documento en un solo lote. */
    private suspend fun translateOutline(doc: PDDocument, tr: Translator) {
        val items = ArrayList<PDOutlineItem>()
        collectOutline(doc.documentCatalog.documentOutline, items)
        val idxs = items.indices.filter { LETTERS.findAll(items[it].title ?: "").count() >= 2 }
        if (idxs.isNotEmpty()) {
            val res = tr.translateAll(idxs.map { items[it].title!! })
            for ((k, i) in idxs.withIndex()) if (res[k].isNotBlank()) items[i].title = res[k]
        }
        val info = doc.documentInformation
        val t = info.title
        if (!t.isNullOrBlank() && LETTERS.findAll(t).count() >= 2) {
            val r = tr.translateAll(listOf(t)).first()
            if (r.isNotBlank()) info.title = r
        }
    }

    // ------------------------------------------------------------ principal
    suspend fun run(ctx: Context, input: File, out: OutputStream, opts: Opts, tr: Translator, st: TranslationState) {
        PDFBoxResourceLoader.init(ctx)
        System.setProperty("java.io.tmpdir", ctx.cacheDir.absolutePath)
        val mem = if (input.length() > 40L * 1024 * 1024) MemoryUsageSetting.setupTempFileOnly()
        else MemoryUsageSetting.setupMixed(48L * 1024 * 1024)
        val doc = PDDocument.load(input, mem)
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        val rec: TextRecognizer? = if (opts.ocr) TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) else null
        try {
            try {
                pfd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
            } catch (e: Exception) { renderer = null }

            okChars.clear()
            val fonts = Fonts(ctx, doc)
            val total = doc.numberOfPages
            st.total = total
            st.phase = "Traduciendo"
            val window = if (tr.online) 6 else 3 // páginas con la traducción en marcha a la vez
            coroutineScope {
                val pending = ArrayDeque<Prep>()

                suspend fun finishSafe(p: Prep) {
                    try {
                        finish(doc, renderer, p, st, tr, fonts)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        st.errors++
                    } finally {
                        p.deferred.cancel()
                        try { p.bmp?.recycle() } catch (e: Exception) {}
                        st.done++
                    }
                }

                for (i in 0 until total) {
                    ensureActive()
                    try {
                        val p = prepare(this, doc, i, renderer, rec, opts, tr, st)
                        if (p == null) {
                            st.done++
                        } else {
                            pending.addLast(p)
                            // página con OCR: bitmap grande en memoria → se termina todo antes de seguir
                            val flushAll = p.bmp != null
                            while (pending.isNotEmpty() && (flushAll || pending.size >= window)) {
                                finishSafe(pending.removeFirst())
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        st.errors++
                        st.done++
                    }
                }
                while (pending.isNotEmpty()) finishSafe(pending.removeFirst())
            }
            try { translateOutline(doc, tr) } catch (e: CancellationException) { throw e } catch (e: Exception) {}
            st.phase = "Guardando PDF"
            doc.save(out)
        } finally {
            try { rec?.close() } catch (e: Exception) {}
            try { renderer?.close() } catch (e: Exception) {}
            try { pfd?.close() } catch (e: Exception) {}
            doc.close()
        }
    }

    /** Lee la página (texto o OCR), arma los bloques y lanza su traducción en segundo plano. */
    private suspend fun prepare(
        scope: CoroutineScope, doc: PDDocument, idx: Int, renderer: PdfRenderer?, rec: TextRecognizer?,
        opts: Opts, tr: Translator, st: TranslationState,
    ): Prep? {
        val page: PDPage = doc.getPage(idx)
        if (page.rotation != 0) { st.skippedPages++; return null }
        val ex = Extractor()
        ex.startPage = idx + 1
        ex.endPage = idx + 1
        ex.writeText(doc, NullWriter)
        var words: List<Word> = ex.words
        var bmp: Bitmap? = null
        var f = 0.5f
        // OCR solo si la página no tiene texto real y sí una imagen grande (escaneo):
        // las páginas casi vacías o con pocas palabras reales se dejan como están.
        if (rec != null && renderer != null && words.count { it.text.length > 1 } < 3 && hasBigImage(page)) {
            f = min(3f, 1800f / max(1f, page.cropBox.width))
            bmp = renderPage(renderer, idx, f)
            if (bmp != null) {
                val ow = try { ocrWords(rec, bmp, f) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                if (ow.isNotEmpty()) { words = ow; st.ocrPages++ }
            }
        }
        if (words.isEmpty()) { bmp?.recycle(); return null }

        val blocks = buildBlocks(words)
        val items = ArrayList<Item>()
        for (b in blocks) {
            if (opts.protect && b.chars > 0 &&
                Protect.isCodeBlock(b.segs.map { it.text(false) }, b.monoRatio)
            ) { st.protectedBlocks++; continue }
            var text = b.segs.fold("") { acc, s ->
                val t = s.text(opts.protect)
                if (acc.endsWith("-") && acc.length >= 2 && acc[acc.length - 2].isLetter()) acc.dropLast(1) + t
                else if (acc.isEmpty()) t else "$acc $t"
            }
            for ((k, v) in LIGS) text = text.replace(k.toString(), v)
            text = text.replace(SPACES, " ").trim()
            var masks: List<String> = emptyList()
            if (opts.protect || opts.gloss != null) {
                val (mt, mk) = Protect.maskText(text, opts.extra, opts.gloss, opts.protect)
                text = mt; masks = mk
                if (LETTERS.findAll(Protect.PH.replace(text, "")).count() < 2) {
                    if (mk.any { it.startsWith(Protect.GL) }) items.add(Item(b, text, masks, true))
                    else if (mk.isNotEmpty()) st.protectedBlocks++
                    continue
                }
            }
            if (LETTERS.findAll(text).count() < 2 || URLONLY.matches(text)) continue
            items.add(Item(b, text, masks))
        }
        if (items.isEmpty()) { bmp?.recycle(); return null }

        val uniq = items.filter { !it.literal }.map { it.text }.distinct()
        val deferred = scope.async {
            try {
                tr.translateAll(uniq)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                uniq // si algo falla, la página queda en inglés (no se rompe)
            }
        }
        return Prep(idx, items, uniq, deferred, blocks, bmp, f)
    }

    /** Espera la traducción de la página y la dibuja sobre el original. */
    private suspend fun finish(doc: PDDocument, renderer: PdfRenderer?, p: Prep, st: TranslationState, tr: Translator, fonts: Fonts) {
        val page: PDPage = doc.getPage(p.idx)
        val trs = p.uniq.zip(p.deferred.await()).toMap()

        val apply = ArrayList<Pair<Item, String>>()
        for (item in p.items) {
            val t = trs[item.text] ?: item.text
            if (item.masks.isNotEmpty()) {
                val found = Protect.PH.findAll(t).map { m -> m.groupValues[1].toInt() }.toSet()
                if (found != item.masks.indices.toSet()) { st.keptEnglish++; continue }
            }
            st.glossaryHits += item.masks.count { it.startsWith(Protect.GL) }
            apply.add(item to t)
        }
        st.cacheHits = tr.cacheHits
        if (apply.isEmpty()) return

        var bmp = p.bmp
        var f = p.f
        var own = false
        if (bmp == null) { f = 0.5f; bmp = renderPage(renderer, p.idx, f); own = true }

        val crop = page.cropBox
        try {
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                for ((item, t) in apply) {
                    var bg = Color.WHITE
                    var fg = Color.BLACK
                    val b = bmp
                    if (b != null) {
                        val sx = (((item.b.x0 - 2f) * f).toInt()).coerceIn(0, b.width - 1)
                        val sy = ((((item.b.top + item.b.bottom) / 2f) * f).toInt()).coerceIn(0, b.height - 1)
                        bg = b.getPixel(sx, sy) or (0xFF shl 24)
                        fg = sampleFg(b, f, item.b, bg)
                    }
                    drawBlock(cs, crop, item, t, bg, fg, roomBelow(item.b, p.allBlocks, crop.height), fonts)
                    st.blocks++
                    st.words += item.text.split(' ').size
                }
            }
        } finally {
            if (own) bmp?.recycle()
        }
    }
}
