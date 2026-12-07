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
import com.tom_roush.pdfbox.pdmodel.PDResources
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
import kotlin.math.roundToInt

class Opts(
    val protect: Boolean, val extra: List<String>, val ocr: Boolean = true,
    glossary: List<Pair<String, String>> = emptyList(),
    /** Detectar columnas y tablas. */
    val layout: Boolean = true,
    /** OCR de figuras y diagramas dentro de páginas con texto (más lento). */
    val imageText: Boolean = false,
    /** Vista previa: cuántas páginas traducir (0 = documento completo) y desde cuál (-1 = automática). */
    val previewCount: Int = 0,
    val previewFrom: Int = -1,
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

    /** Un bloque ya medido (tamaño y cortes de línea), listo para pintarse. */
    private class Lay(
        val item: Item, val bg: Int, val fg: Int,
        val normal: PDFont, val mono: PDFont,
        val units: List<List<Tok>>, val fit: List<FitUnit>, val space1: Float,
        val origSize: Float, val track: Float, val maxW: Float, val lineRatio: Float,
        val centered: Boolean, val key: String?,
        val xL: Float, val xText: Float, val yBottom: Float, val w: Float, val h: Float, val yTop: Float,
    ) {
        var size = origSize
        var lines: List<List<Int>> = emptyList()
    }

    private fun prepareLay(crop: PDRectangle, item: Item, tr: String, bg: Int, fg: Int, room: Float, fonts: Fonts): Lay? {
        val b = item.b
        val pad = 1f
        val xL = crop.lowerLeftX + b.x0 - pad
        val w = (b.x1 - b.x0) + 2 * pad
        val topAdj = b.top - pad
        val h = (b.bottom - b.top) + 2 * pad
        val yBottom = crop.lowerLeftY + crop.height - (topAdj + h)
        val yTop = crop.lowerLeftY + crop.height - topAdj

        val normal: PDFont = fonts.get(if (b.serif) SERIF else SANS, b.bold, b.italic)
        val mono: PDFont = fonts.get(MONO, b.bold, false)
        val toks = tokens(tr, item.masks).map { t -> Tok(safe(if (t.mono) mono else normal, t.text), t.mono, t.spaceBefore) }
        if (toks.isEmpty()) return null
        val units = ArrayList<ArrayList<Tok>>()
        for (t in toks) if (t.spaceBefore || units.isEmpty()) units.add(arrayListOf(t)) else units.last().add(t)

        fun w1(t: Tok) = (if (t.mono) mono else normal).getStringWidth(t.text) / 1000f
        val fit = units.map { u -> FitUnit(u.sumOf { t -> w1(t).toDouble() }.toFloat(), u.sumOf { t -> t.text.length }) }
        val space1 = normal.getStringWidth(" ") / 1000f
        val track = b.track
        val maxW = max(1f, max(b.x1, b.limit) - b.x0) // las celdas pueden usar el ancho libre hasta la columna siguiente
        // el español ocupa más: se permite usar el espacio libre de abajo antes de achicar la letra
        val availH = h * 1.05f + min(room, h * 0.9f)
        val lineRatio = b.leadRatio // mismo interlineado que el original
        val res = Fit.fit(fit, space1, b.size, track, maxW, availH, lineRatio)
        val key = if (b.cell || b.monoRatio > 0.5f || track > 0f) null
        else "${(b.size * 2).roundToInt()}|${b.serif}|${b.bold}|${b.italic}"
        return Lay(
            item, bg, fg, normal, mono, units, fit, space1, b.size, track, maxW, lineRatio,
            b.centered(crop.width), key, xL, crop.lowerLeftX + b.x0, yBottom, w, h, yTop,
        ).also { it.size = res.size; it.lines = res.lines }
    }

    /**
     * Los párrafos del mismo estilo y tamaño original quedan con la MISMA letra (como el libro original),
     * sin achicar más de un 10 % por parejo; el que necesite achicar más lo hace por su cuenta.
     */
    private fun harmonize(lays: List<Lay>) {
        for ((_, g) in lays.filter { it.key != null }.groupBy { it.key }) {
            if (g.size < 2) continue
            val o = g.map { it.origSize }.average().toFloat()
            val t = max(g.minOf { it.size }, 0.9f * o)
            for (l in g) if (l.size > t) { l.size = t; l.lines = Fit.wrap(l.fit, l.space1, t, l.track, l.maxW) }
        }
    }

    private fun paintCover(cs: PDPageContentStream, l: Lay) {
        cs.setNonStrokingColor(Color.red(l.bg), Color.green(l.bg), Color.blue(l.bg))
        cs.addRect(l.xL, l.yBottom, l.w, l.h)
        cs.fill()
    }

    private fun paintText(cs: PDPageContentStream, l: Lay) {
        val size = l.size
        cs.setNonStrokingColor(Color.red(l.fg), Color.green(l.fg), Color.blue(l.fg))
        for ((li, line) in l.lines.withIndex()) {
            val dx = if (l.centered) max(0f, (l.maxW - Fit.lineWidth(l.fit, line, l.space1, size, l.track)) / 2f) else 0f
            cs.beginText()
            cs.setCharacterSpacing(l.track * size)
            cs.newLineAtOffset(l.xText + dx, l.yTop - size * 0.9f - li * size * l.lineRatio)
            for ((ui, idx) in line.withIndex()) {
                if (ui > 0) { cs.setFont(l.normal, size); cs.showText(" ") }
                for (t in l.units[idx]) { cs.setFont(if (t.mono) l.mono else l.normal, size); cs.showText(t.text) }
            }
            cs.endText()
        }
    }

    /**
     * Color de la letra: el píxel más distinto del fondo dentro del bloque (muestreo denso), y después se
     * fuerza un contraste mínimo para que el texto traducido nunca quede pálido ni grisáceo.
     */
    private fun sampleFg(b: Bitmap, f: Float, blk: Block, bg: Int): Int {
        val x0 = (blk.x0 * f).toInt().coerceIn(0, b.width - 1)
        val x1 = (blk.x1 * f).toInt().coerceIn(x0, b.width - 1)
        val y0 = (blk.top * f).toInt().coerceIn(0, b.height - 1)
        val y1 = (blk.bottom * f).toInt().coerceIn(y0, b.height - 1)
        val sx = max(1, (x1 - x0) / 200)
        val sy = max(1, (y1 - y0) / 40)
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
        val rgb = bg and 0xFFFFFF
        val chosen = if (bd >= 60) best and 0xFFFFFF
        else if (Contrast.lum(rgb) < 110f) 0xFFFFFF else 0x000000
        return Contrast.enforce(chosen, rgb) or (0xFF shl 24)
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
            out.add(Word(ln.text, r.left / f, r.right / f, r.bottom / f - 0.2f * lh, lh * 0.8f, false, false, ocr = true))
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

    /** ¿Hay una figura de tamaño razonable (también dentro de formularios)? Solo entonces vale la pena el OCR de imágenes. */
    private fun hasPictures(page: PDPage): Boolean = try { picIn(page.resources, 0) } catch (e: Exception) { false }

    private fun picIn(res: PDResources?, depth: Int): Boolean {
        if (res == null || depth > 2) return false
        for (n in res.xObjectNames) {
            val x = res.getXObject(n)
            if (x is PDImageXObject) {
                if (x.width >= 200 && x.height >= 200) return true
            } else if (x is PDFormXObject) {
                if (picIn(x.resources, depth + 1)) return true
            }
        }
        return false
    }

    /** Texto que el OCR leyó con sentido (descarta ruido de fotos y texturas). */
    private fun plausible(w: Word): Boolean {
        val letters = LETTERS.findAll(w.text).count()
        return letters >= 3 && letters.toFloat() / max(1, w.text.length) >= 0.5f
    }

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
        val rec: TextRecognizer? = if (opts.ocr || opts.imageText) TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) else null
        try {
            try {
                pfd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
            } catch (e: Exception) { renderer = null }

            okChars.clear()
            val fonts = Fonts(ctx, doc)
            val total = doc.numberOfPages
            // vista previa: solo un puñado de páginas (si el libro es largo, se evita la portada y el índice)
            val range: IntRange? = if (opts.previewCount > 0 && total > 0) {
                val auto = if (total > 20) total / 10 else 0
                val s0 = (if (opts.previewFrom >= 0) opts.previewFrom else auto).coerceIn(0, total - 1)
                st.previewStart = s0
                s0..min(total - 1, s0 + opts.previewCount - 1)
            } else null
            st.total = if (range != null) range.last - range.first + 1 else total
            st.phase = if (range != null) "Vista previa" else "Traduciendo"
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

                for (i in (range ?: (0 until total))) {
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
            if (range == null) {
                try { translateOutline(doc, tr) } catch (e: CancellationException) { throw e } catch (e: Exception) {}
            } else {
                // el PDF de la vista previa solo conserva las páginas elegidas
                try { doc.documentCatalog.documentOutline = null } catch (e: Exception) {}
                for (k in total - 1 downTo 0) if (k !in range) doc.removePage(k)
            }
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
        val nativeWords: List<Word> = ex.words
        var words: List<Word> = nativeWords
        var bmp: Bitmap? = null
        var f = 0.5f
        // Página escaneada: casi sin texto real y con una imagen grande → OCR de toda la página.
        // Página con texto y figuras (opcional): OCR solo para recuperar el texto que está dentro de las imágenes.
        val scanned = opts.ocr && nativeWords.count { it.text.length > 1 } < 3 && hasBigImage(page)
        if (rec != null && renderer != null && (scanned || (opts.imageText && hasPictures(page)))) {
            f = min(3f, 1800f / max(1f, page.cropBox.width))
            val rb = renderPage(renderer, idx, f)
            bmp = rb
            if (rb != null) {
                val ow = try { ocrWords(rec, rb, f) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                if (scanned) {
                    if (ow.isNotEmpty()) { words = ow; st.ocrPages++ }
                } else {
                    val extra = Layout.dropCovered(ow.filter { plausible(it) }, nativeWords)
                    if (extra.isNotEmpty()) {
                        words = nativeWords + extra
                        st.imagePages++
                    } else {
                        rb.recycle(); bmp = null; f = 0.5f
                    }
                }
            }
        }
        if (words.isEmpty()) { bmp?.recycle(); return null }

        val blocks = Layout.buildBlocks(words, opts.layout)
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

        val crop = page.cropBox
        var bmp = p.bmp
        var f = p.f
        var own = false
        // más resolución para leer bien el color de fondo y de la letra (usa más memoria, pero se ve más fiel)
        if (bmp == null) { f = min(1f, 1600f / max(1f, crop.width)); bmp = renderPage(renderer, p.idx, f); own = true }

        try {
            val lays = ArrayList<Lay>()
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
                val lay = try {
                    prepareLay(crop, item, t, bg, fg, roomBelow(item.b, p.allBlocks, crop.height), fonts)
                } catch (e: CancellationException) { throw e } catch (e: Throwable) { null }
                if (lay != null) {
                    lays.add(lay)
                    st.blocks++
                    st.words += item.text.split(' ').size
                }
            }
            harmonize(lays)
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                // primero todos los fondos y después todos los textos: un bloque nunca tapa al de al lado
                for (l in lays) paintCover(cs, l)
                for (l in lays) paintText(cs, l)
            }
        } finally {
            if (own) bmp?.recycle()
        }
    }
}
