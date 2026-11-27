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
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.OutputStream
import java.io.Writer
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Opts(val protect: Boolean, val extra: List<String>, val ocr: Boolean = true)

/** Procesa el PDF página por página (memoria acotada: PDFBox usa archivos temporales). */
object Pipeline {
    private class Word(
        val text: String, val x0: Float, val x1: Float, val y: Float, val size: Float,
        val mono: Boolean, val bold: Boolean,
    )

    private class Seg(val words: List<Word>) {
        val x0 = words.minOf { it.x0 }
        val x1 = words.maxOf { it.x1 }
        val y = words.first().y
        val size = words.map { it.size }.average().toFloat()
        val chars = words.sumOf { it.text.length }
        val monoChars = words.filter { it.mono }.sumOf { it.text.length }
        val boldChars = words.filter { it.bold }.sumOf { it.text.length }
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
            val bold = try {
                font?.name?.contains("bold", true) == true || font?.fontDescriptor?.isForceBold == true
            } catch (e: Exception) { false }
            words.add(
                Word(
                    text, first.xDirAdj, last.xDirAdj + last.widthDirAdj, first.yDirAdj,
                    textPositions.map { it.fontSizeInPt }.average().toFloat(), mono, bold,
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

    private val LETTERS = Regex("[A-Za-zÀ-ÿ]")
    private val URLONLY = Regex("^(https?://|www\\.|\\S+@\\S+\\.\\S+)\\S*$")
    private val LIGS = mapOf('ﬀ' to "ff", 'ﬁ' to "fi", 'ﬂ' to "fl", 'ﬃ' to "ffi", 'ﬄ' to "ffl")

    private class Item(val b: Block, val text: String, val masks: List<String>)

    // ------------------------------------------------------------ dibujo
    private val okChars = HashMap<Pair<PDFont, Char>, Boolean>()

    private fun safe(font: PDFont, s: String): String {
        val sb = StringBuilder()
        for (c0 in s) {
            val c = when (c0) {
                ' ', ' ', ' ' -> ' '
                '‐', '‑', '‒' -> '-'
                else -> c0
            }
            val ok = okChars.getOrPut(font to c) {
                try { font.getStringWidth(c.toString()); true } catch (e: Exception) { false }
            }
            sb.append(if (ok) c else '?')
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
            add(masks.getOrElse(m.groupValues[1].toInt()) { "" }, true)
            last = m.range.last + 1
        }
        add(tr.substring(last), false)
        return out
    }

    private fun drawBlock(
        cs: PDPageContentStream, crop: com.tom_roush.pdfbox.pdmodel.common.PDRectangle,
        it: Item, tr: String, bg: Int, fg: Int,
    ) {
        val b = it.b
        val pad = 1f
        val xL = crop.lowerLeftX + b.x0 - pad
        val w = (b.x1 - b.x0) + 2 * pad
        val topAdj = b.top - pad
        val h = (b.bottom - b.top) + 2 * pad
        val yBottom = crop.lowerLeftY + crop.height - (topAdj + h)

        cs.setNonStrokingColor(Color.red(bg), Color.green(bg), Color.blue(bg))
        cs.addRect(xL, yBottom, w, h)
        cs.fill()

        val normal: PDFont = if (b.bold) PDType1Font.HELVETICA_BOLD else PDType1Font.HELVETICA
        val mono: PDFont = PDType1Font.COURIER
        val toks = tokens(tr, it.masks).map { t -> Tok(safe(if (t.mono) mono else normal, t.text), t.mono, t.spaceBefore) }
        if (toks.isEmpty()) return
        val units = ArrayList<ArrayList<Tok>>()
        for (t in toks) if (t.spaceBefore || units.isEmpty()) units.add(arrayListOf(t)) else units.last().add(t)

        fun wid(t: Tok, size: Float) = (if (t.mono) mono else normal).getStringWidth(t.text) / 1000f * size
        var size = b.size
        val minSize = max(4f, b.size * 0.5f)
        var lines: List<List<ArrayList<Tok>>>
        val availH = h * 1.25f
        while (true) {
            val spaceW = normal.getStringWidth(" ") / 1000f * size
            val ls = ArrayList<ArrayList<ArrayList<Tok>>>()
            var cur = ArrayList<ArrayList<Tok>>()
            var cw = 0f
            for (u in units) {
                val uw = u.sumOf { t -> wid(t, size).toDouble() }.toFloat()
                if (cur.isNotEmpty() && cw + spaceW + uw > w) { ls.add(cur); cur = ArrayList(); cw = 0f }
                cw += (if (cur.isEmpty()) 0f else spaceW) + uw
                cur.add(u)
            }
            if (cur.isNotEmpty()) ls.add(cur)
            lines = ls
            if (ls.size * size * 1.15f <= availH || size <= minSize) break
            size = max(minSize, size - 0.5f)
        }

        val yTop = crop.lowerLeftY + crop.height - topAdj
        cs.setNonStrokingColor(Color.red(fg), Color.green(fg), Color.blue(fg))
        for ((li, line) in lines.withIndex()) {
            cs.beginText()
            cs.newLineAtOffset(xL + pad, yTop - size * 0.9f - li * size * 1.15f)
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

    // ------------------------------------------------------------ marcadores
    private suspend fun translateOutline(node: PDOutlineNode?, tr: Translator) {
        var item: PDOutlineItem? = node?.firstChild
        while (item != null) {
            item.title?.let { t -> item!!.title = tr.translateAll(listOf(t)).first() }
            translateOutline(item, tr)
            item = item.nextSibling
        }
    }

    // ------------------------------------------------------------ principal
    suspend fun run(ctx: Context, input: File, out: OutputStream, opts: Opts, tr: Translator, st: TranslationState) {
        PDFBoxResourceLoader.init(ctx)
        System.setProperty("java.io.tmpdir", ctx.cacheDir.absolutePath)
        val doc = PDDocument.load(input, MemoryUsageSetting.setupTempFileOnly())
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        val rec: TextRecognizer? = if (opts.ocr) TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) else null
        try {
            try {
                pfd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
            } catch (e: Exception) { renderer = null }

            val total = doc.numberOfPages
            st.total = total
            st.phase = "Traduciendo"
            for (i in 0 until total) {
                coroutineContext.ensureActive()
                try {
                    processPage(doc, i, renderer, rec, opts, tr, st)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    st.errors++
                }
                st.done = i + 1
            }
            try { translateOutline(doc.documentCatalog.documentOutline, tr) } catch (e: Exception) {}
            st.phase = "Guardando PDF"
            doc.save(out)
        } finally {
            try { rec?.close() } catch (e: Exception) {}
            try { renderer?.close() } catch (e: Exception) {}
            try { pfd?.close() } catch (e: Exception) {}
            doc.close()
        }
    }

    private suspend fun processPage(doc: PDDocument, idx: Int, renderer: PdfRenderer?, rec: TextRecognizer?, opts: Opts, tr: Translator, st: TranslationState) {
        val page: PDPage = doc.getPage(idx)
        if (page.rotation != 0) { st.skippedPages++; return }
        val ex = Extractor()
        ex.startPage = idx + 1
        ex.endPage = idx + 1
        ex.writeText(doc, NullWriter)
        var words: List<Word> = ex.words
        var bmp: Bitmap? = null
        var f = 0.5f
        if (rec != null && renderer != null && words.count { it.text.length > 1 } < 8) {
            // página escaneada (casi sin texto): OCR sobre un render de alta resolución
            f = min(3f, 1800f / max(1f, page.cropBox.width))
            bmp = renderPage(renderer, idx, f)
            if (bmp != null) {
                val ow = try { ocrWords(rec, bmp, f) } catch (e: Exception) { emptyList() }
                if (ow.isNotEmpty()) { words = ow; st.ocrPages++ }
            }
        }
        if (words.isEmpty()) { bmp?.recycle(); return }

        val items = ArrayList<Item>()
        for (b in buildBlocks(words)) {
            if (opts.protect && b.chars > 0 &&
                Protect.isCodeBlock(b.segs.map { it.text(false) }, b.monoRatio)
            ) { st.protectedBlocks++; continue }
            var text = b.segs.fold("") { acc, s ->
                val t = s.text(opts.protect)
                if (acc.endsWith("-") && acc.length >= 2 && acc[acc.length - 2].isLetter()) acc.dropLast(1) + t
                else if (acc.isEmpty()) t else "$acc $t"
            }
            for ((k, v) in LIGS) text = text.replace(k.toString(), v)
            text = text.replace(Regex("\\s+"), " ").trim()
            var masks: List<String> = emptyList()
            if (opts.protect) {
                val (mt, mk) = Protect.maskText(text, opts.extra)
                text = mt; masks = mk
                if (LETTERS.findAll(Protect.PH.replace(text, "")).count() < 2) {
                    if (mk.isNotEmpty()) st.protectedBlocks++
                    continue
                }
            }
            if (LETTERS.findAll(text).count() < 2 || URLONLY.matches(text)) continue
            items.add(Item(b, text, masks))
        }
        if (items.isEmpty()) { bmp?.recycle(); return }

        val uniq = items.map { it.text }.distinct()
        val trs = uniq.zip(tr.translateAll(uniq)).toMap()

        val apply = ArrayList<Pair<Item, String>>()
        for (it in items) {
            val t = trs[it.text] ?: it.text
            if (it.masks.isNotEmpty()) {
                val found = Protect.PH.findAll(t).map { m -> m.groupValues[1].toInt() }.toSet()
                if (found != it.masks.indices.toSet()) { st.keptEnglish++; continue }
            }
            apply.add(it to t)
        }
        if (apply.isEmpty()) { bmp?.recycle(); return }

        if (bmp == null) { f = 0.5f; bmp = renderPage(renderer, idx, f) }

        val crop = page.cropBox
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
                drawBlock(cs, crop, item, t, bg, fg)
                st.blocks++
                st.words += item.text.split(' ').size
            }
        }
        bmp?.recycle()
        st.cacheHits = tr.cacheHits
    }
}
