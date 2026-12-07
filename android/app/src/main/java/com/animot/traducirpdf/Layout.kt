package com.animot.traducirpdf

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Una palabra (o línea, si viene de OCR) con su posición en puntos, origen arriba a la izquierda. */
internal class Word(
    val text: String, val x0: Float, val x1: Float, val y: Float, val size: Float,
    val mono: Boolean, val bold: Boolean,
    val italic: Boolean = false, val serif: Boolean = false,
    val ocr: Boolean = false,
    /** Espaciado entre letras (títulos "i n t r o d u c t i o n"), como fracción del tamaño de letra; 0 = normal. */
    val track: Float = 0f,
)

/** Tramo de una línea (palabras seguidas, sin huecos grandes). */
internal class Seg(val words: List<Word>) {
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
    val ocr = words.first().ocr
    val track = words.maxOf { it.track }
    var line = 0

    fun text(protect: Boolean): String = words.joinToString(" ") {
        if (protect && it.mono) "${Protect.MS}${it.text}${Protect.ME}" else it.text
    }
}

/** Bloque de texto que se traduce junto (un párrafo, un título o una celda de tabla). */
internal class Block(first: Seg) {
    val segs = arrayListOf(first)
    var x0 = first.x0
    var x1 = first.x1

    /** Celda de tabla. */
    var cell = false

    /** Hasta dónde se puede extender el texto traducido hacia la derecha (celdas: hasta la columna siguiente). */
    var limit = 0f

    fun add(s: Seg) { segs.add(s); x0 = min(x0, s.x0); x1 = max(x1, s.x1) }
    val top get() = segs.minOf { it.y - it.size * 0.85f }
    val bottom get() = segs.maxOf { it.y + it.size * 0.25f }
    /** Tamaño de letra ponderado por cantidad de caracteres (el que domina el bloque). */
    val size get() = (segs.sumOf { (it.size * it.chars).toDouble() } / max(1, chars)).toFloat()
    val track get() = segs.maxOf { it.track }

    /** Interlineado del original (separación entre líneas / tamaño); 1.2 si el bloque es de una sola línea. */
    val leadRatio: Float
        get() {
            val ys = segs.map { it.y }.sorted()
            val d = ArrayList<Float>()
            for (k in 1 until ys.size) if (ys[k] - ys[k - 1] > 0.3f * size) d.add(ys[k] - ys[k - 1])
            if (d.isEmpty()) return 1.2f
            d.sort()
            return (d[d.size / 2] / size).coerceIn(1.05f, 1.6f)
        }
    val chars get() = segs.sumOf { it.chars }
    val monoRatio get() = segs.sumOf { it.monoChars }.toFloat() / max(1, chars)
    val bold get() = segs.sumOf { it.boldChars } * 2 > chars
    val italic get() = segs.sumOf { it.italicChars } * 2 > chars
    val serif get() = segs.sumOf { it.serifChars } * 2 > chars

    /** ¿Texto centrado? (varias líneas simétricas, o una línea centrada en la página). */
    fun centered(pageW: Float): Boolean {
        if (cell) return false
        if (segs.size >= 2) {
            val gaps = segs.map { (it.x0 - x0) - (x1 - it.x1) }
            return gaps.all { abs(it) < 3f } && segs.any { (x1 - it.x1) > 4f }
        }
        val c = (x0 + x1) / 2f
        return abs(c - pageW / 2f) < 0.02f * pageW && (x1 - x0) < 0.8f * pageW
    }
}

/**
 * Arma los bloques de una página a partir de sus palabras:
 *  - columnas: detecta medianiles (huecos verticales que cruzan casi toda la página) y no junta texto de columnas distintas;
 *  - tablas: detecta filas/columnas alineadas y trata cada celda como un bloque propio;
 *  - lo demás son párrafos (líneas seguidas con el mismo tamaño y alineación).
 * Todo lo "inteligente" está protegido: si algo falla se vuelve al armado simple.
 */
internal object Layout {
    private const val TOL = 4f

    // ------------------------------------------------------------ líneas
    fun lineGroups(words: List<Word>): List<MutableList<Word>> {
        val sorted = words.sortedWith(compareBy({ it.y }, { it.x0 }))
        val lines = ArrayList<MutableList<Word>>()
        for (w in sorted) {
            val last = lines.lastOrNull()
            if (last != null && abs(w.y - last[0].y) <= 0.5f * max(w.size, last[0].size)) last.add(w)
            else lines.add(mutableListOf(w))
        }
        for (l in lines) l.sortBy { it.x0 }
        return lines.map { mergeSpaced(it) }
    }

    private fun isLetter1(w: Word) = w.text.length == 1 && w.text[0].isLetter() && !w.ocr

    /**
     * Títulos con espaciado entre letras ("i n t r o d u c t i o n") llegan como letras sueltas:
     * se vuelven a unir en palabras (los huecos más grandes separan palabras) y se recuerda el espaciado.
     */
    private fun mergeSpaced(line: MutableList<Word>): MutableList<Word> {
        val out = ArrayList<Word>()
        var i = 0
        while (i < line.size) {
            var j = i
            while (j < line.size && isLetter1(line[j]) &&
                (j == i || (line[j].x0 - line[j - 1].x1).let { g -> g >= -0.2f * line[j].size && g <= 1.2f * line[j].size })
            ) j++
            if (j - i >= 4) {
                val run = line.subList(i, j)
                val gaps = (1 until run.size).map { run[it].x0 - run[it - 1].x1 }
                val med = gaps.sorted()[gaps.size / 2]
                var s = 0
                for (k in 1..run.size) {
                    val brk = k == run.size || gaps[k - 1] > max(1.8f * med, med + 0.5f * run[k].size)
                    if (brk) {
                        val part = run.subList(s, k)
                        val sz = part.map { it.size }.average().toFloat()
                        out.add(
                            Word(
                                part.joinToString("") { it.text }, part.first().x0, part.last().x1, part.first().y, sz,
                                part.first().mono, part.first().bold, part.first().italic, part.first().serif,
                                track = (max(0f, med) / sz).coerceIn(0f, 1.5f),
                            )
                        )
                        s = k
                    }
                }
                i = j
            } else { out.add(line[i]); i++ }
        }
        return out
    }

    // ------------------------------------------------------------ columnas
    /** x (en puntos) de cada medianil vertical; vacío si la página es de una sola columna. */
    fun findGutters(lines: List<List<Word>>): List<Float> {
        val ls = lines.map { l -> l.filter { !it.ocr } }.filter { it.isNotEmpty() }
        val n = ls.size
        if (n < 10) return emptyList()
        val all = ls.flatten()
        val minX = all.minOf { it.x0 }
        val maxX = all.maxOf { it.x1 }
        val w = maxX - minX
        if (w < 150f || w > 5000f) return emptyList()
        val nb = ceil(w).toInt() + 2
        val cover = IntArray(nb)
        val stamp = IntArray(nb) { -1 }
        for ((li, l) in ls.withIndex()) for (wd in l) {
            val a = (wd.x0 - minX).toInt().coerceIn(0, nb - 1)
            val b = (wd.x1 - minX).toInt().coerceIn(0, nb - 1)
            for (k in a..b) if (stamp[k] != li) { stamp[k] = li; cover[k]++ }
        }
        val thr = max(1, (0.03f * n).toInt())
        val lo = (0.12f * w).toInt()
        val hi = nb - 1 - lo
        val out = ArrayList<Float>()
        var k = lo
        while (k <= hi) {
            if (cover[k] <= thr) {
                var e = k
                while (e + 1 <= hi && cover[e + 1] <= thr) e++
                if (e - k + 1 >= 9) {
                    val g0 = minX + k
                    val g1 = minX + e + 1
                    val left = all.count { it.x1 <= g0 + 1f }
                    val right = all.count { it.x0 >= g1 - 1f }
                    if (left >= 0.12f * all.size && right >= 0.12f * all.size) out.add((g0 + g1) / 2f)
                }
                k = e + 1
            } else k++
        }
        return out
    }

    private fun buildSegs(lines: List<List<Word>>, gutters: List<Float>): List<Seg> {
        val segs = ArrayList<Seg>()
        for ((li, line) in lines.withIndex()) {
            var cur = ArrayList<Word>()
            for (w in line) {
                if (cur.isNotEmpty()) {
                    val p = cur.last()
                    val split = w.x0 - p.x1 > 2.5f * max(w.size, p.size) ||
                        w.ocr != p.ocr ||
                        gutters.any { g -> p.x1 <= g && w.x0 >= g }
                    if (split) {
                        segs.add(Seg(cur).also { it.line = li }); cur = ArrayList()
                    }
                }
                cur.add(w)
            }
            if (cur.isNotEmpty()) segs.add(Seg(cur).also { it.line = li })
        }
        return segs
    }

    // ------------------------------------------------------------ tablas
    private fun aligned(anchors: List<Float>, row: List<Seg>) = row.count { s -> anchors.any { abs(it - s.x0) <= TOL } }

    private fun addAnchors(anchors: MutableList<Float>, row: List<Seg>) {
        for (s in row) if (anchors.none { abs(it - s.x0) <= TOL }) anchors.add(s.x0)
    }

    private fun colOf(anchors: List<Float>, s: Seg): Int {
        var c = 0
        for ((i, a) in anchors.withIndex()) if (a <= s.x0 + TOL) c = i
        return c
    }

    /** Detecta regiones de tabla y devuelve una celda por bloque; marca en `used` los tramos consumidos. */
    private fun tableBlocks(segs: List<Seg>, used: MutableSet<Seg>): List<Block> {
        val rows = segs.groupBy { it.line }.values.map { r -> r.sortedBy { it.x0 } }
        val out = ArrayList<Block>()
        var i = 0
        while (i < rows.size - 1) {
            val a = rows[i]
            val b = rows[i + 1]
            val sz = a.map { it.size }.average().toFloat()
            val gapAB = b[0].y - a[0].y
            val startsTable = a.size >= 2 && b.size >= 2 && gapAB > 0.3f * sz && gapAB <= 3.5f * sz &&
                aligned(a.map { it.x0 }, b) >= 2 && a.all { it.ocr == a[0].ocr }
            if (!startsTable) { i++; continue }

            val anchors = ArrayList<Float>()
            addAnchors(anchors, a); addAnchors(anchors, b)
            val rowStart = ArrayList<Boolean>().apply { add(true); add(true) }
            var end = i + 1
            var j = i + 2
            while (j < rows.size) {
                val l = rows[j]
                val prev = rows[end]
                val gap = l[0].y - prev[0].y
                if (gap <= 0.3f * sz || gap > 3.5f * sz) break
                val first = anchors.min()
                if (l.size >= 2 && aligned(anchors, l) >= max(2, ceil(0.6f * l.size).toInt())) {
                    addAnchors(anchors, l); rowStart.add(true); end = j; j++; continue
                }
                // línea de continuación: celdas de la fila anterior que siguen abajo (la 1.ª columna está vacía)
                if (l[0].x0 > first + TOL && gap <= 1.9f * sz && aligned(anchors, l) == l.size) {
                    rowStart.add(false); end = j; j++; continue
                }
                break
            }

            val region = rows.subList(i, end + 1)
            val multi = region.filterIndexed { k, _ -> rowStart[k] }
            val longFrac = multi.count { r -> r.all { it.chars >= 28 } }.toFloat() / max(1, multi.size)
            val allSegs = region.flatten()
            val avgChars = allSegs.sumOf { it.chars }.toFloat() / max(1, allSegs.size)
            val continuations = rowStart.count { !it }
            val prose = longFrac >= 0.4f || (avgChars >= 30f && continuations == 0)
            if (prose) { i = end + 1; continue }

            val sorted = anchors.sorted()
            val maxX1 = allSegs.maxOf { it.x1 }
            val last = HashMap<Int, Block>()
            val colOfBlock = HashMap<Block, Int>()
            val made = ArrayList<Block>()
            for ((k, row) in region.withIndex()) {
                for (s in row) {
                    val c = colOf(sorted, s)
                    val p = last[c]
                    val ps = p?.segs?.last()
                    if (!rowStart[k] && p != null && ps != null && s.y - ps.y <= 1.9f * s.size &&
                        s.ocr == ps.ocr && s.mono == ps.mono
                    ) {
                        p.add(s)
                    } else {
                        val nb = Block(s).also { it.cell = true }
                        made.add(nb); last[c] = nb; colOfBlock[nb] = c
                    }
                    used.add(s)
                }
            }
            for (blk in made) {
                val c = colOfBlock[blk] ?: 0
                val lim = if (c + 1 < sorted.size) sorted[c + 1] - TOL else maxX1
                blk.limit = max(blk.x1, lim)
            }
            out.addAll(made)
            i = end + 1
        }
        return out
    }

    // ------------------------------------------------------------ principal
    fun buildBlocks(words: List<Word>, smart: Boolean): List<Block> {
        if (words.isEmpty()) return emptyList()
        val lines = lineGroups(words)
        var gutters: List<Float> = emptyList()
        if (smart) gutters = try { findGutters(lines) } catch (e: Exception) { emptyList() }
        val segs = buildSegs(lines, gutters)

        val used = HashSet<Seg>()
        val out = ArrayList<Block>()
        if (smart) {
            try {
                out.addAll(tableBlocks(segs, used))
            } catch (e: Exception) {
                used.clear(); out.clear()
            }
        }

        val rest = segs.filter { it !in used }.sortedWith(compareBy({ it.y }, { it.x0 }))
        val blocks = ArrayList<Block>()
        for (s in rest) {
            var target: Block? = null
            for (b in blocks.asReversed().take(10)) {
                val last = b.segs.last()
                val dy = s.y - last.y
                val ov = min(b.x1, s.x1) - max(b.x0, s.x0)
                if (dy > 0.3f * s.size && dy <= 1.75f * s.size &&
                    abs(s.size - last.size) <= 0.2f * max(s.size, last.size) + 0.1f &&
                    ov >= 0.3f * min(b.x1 - b.x0, s.x1 - s.x0) && s.mono == last.mono && s.ocr == last.ocr
                ) { target = b; break }
            }
            if (target != null) target.add(s) else blocks.add(Block(s))
        }
        out.addAll(blocks)
        if (smart) try { mergeContinuations(out) } catch (e: Exception) {}
        return out
    }

    private val SENTENCE_END = Regex("[.!?:;…][\\s\"'”’)\\]]*$")

    /**
     * Una oración que sigue en otro bloque (p. ej. las primeras líneas en letra grande y el resto en chica)
     * se traduce junta: si el bloque de arriba no termina la frase y el de abajo empieza en minúscula,
     * se unen. Así no se traducen dos mitades sueltas.
     */
    private fun mergeContinuations(blocks: MutableList<Block>) {
        val order = blocks.filter { !it.cell }.sortedBy { it.top }
        val gone = HashSet<Block>()
        for (b in order) {
            if (b in gone || b.monoRatio > 0.5f || b.segs.first().ocr) continue
            val first = b.segs.first().words.first().text
            if (first.isEmpty() || !first[0].isLowerCase()) continue
            // el bloque inmediatamente superior de la misma columna
            var a: Block? = null
            for (c in order) {
                if (c === b || c in gone || c.cell || c.monoRatio > 0.5f) continue
                if (c.bottom > b.top + 2f) continue
                val ov = min(c.x1, b.x1) - max(c.x0, b.x0)
                if (ov < 0.5f * min(c.x1 - c.x0, b.x1 - b.x0)) continue
                if (a == null || c.bottom > a.bottom) a = c
            }
            if (a == null) continue
            val gap = b.top - a.bottom
            val lastText = a.segs.last().words.joinToString(" ") { it.text }
            if (gap > 0.8f * max(a.size, b.size)) continue
            if (abs(a.x0 - b.x0) > 0.6f * max(a.size, b.size)) continue
            if (SENTENCE_END.containsMatchIn(lastText)) continue
            if (a.segs.last().ocr != b.segs.first().ocr) continue
            for (s in b.segs) a.add(s)
            gone.add(b)
        }
        blocks.removeAll(gone)
    }

    // ------------------------------------------------------------ texto en imágenes
    /** De lo que encontró el OCR, deja solo lo que NO está encima de texto real de la página. */
    fun dropCovered(ocr: List<Word>, native: List<Word>): List<Word> {
        fun top(w: Word) = w.y - w.size * 0.85f
        fun bot(w: Word) = w.y + w.size * 0.25f
        return ocr.filter { o ->
            val area = max(0.01f, (o.x1 - o.x0) * (bot(o) - top(o)))
            var covered = 0f
            for (n in native) {
                val ix = min(o.x1, n.x1) - max(o.x0, n.x0)
                val iy = min(bot(o), bot(n)) - max(top(o), top(n))
                if (ix > 0f && iy > 0f) covered += ix * iy
                if (covered / area >= 0.25f) break
            }
            covered / area < 0.25f
        }
    }
}

/** Un "trozo" de texto que no se parte (palabra o palabra con partes en distinta fuente): ancho a tamaño 1 y cantidad de letras. */
internal class FitUnit(val w: Float, val chars: Int)

/** Ajuste del texto traducido dentro de su caja: cortes de línea y tamaño de letra. Sin dependencias de Android. */
internal object Fit {
    private fun unitW(u: FitUnit, size: Float, track: Float) = (u.w + u.chars * track) * size

    /** Cortes de línea: lista de líneas, cada una con los índices de sus unidades. */
    fun wrap(units: List<FitUnit>, space1: Float, size: Float, track: Float, maxW: Float): List<List<Int>> {
        val spaceW = (space1 + track) * size
        val lines = ArrayList<List<Int>>()
        var cur = ArrayList<Int>()
        var cw = 0f
        for ((i, u) in units.withIndex()) {
            val uw = unitW(u, size, track)
            if (cur.isNotEmpty() && cw + spaceW + uw > maxW) { lines.add(cur); cur = ArrayList(); cw = 0f }
            cw += (if (cur.isEmpty()) 0f else spaceW) + uw
            cur.add(i)
        }
        if (cur.isNotEmpty()) lines.add(cur)
        return lines
    }

    fun lineWidth(units: List<FitUnit>, line: List<Int>, space1: Float, size: Float, track: Float): Float =
        line.sumOf { unitW(units[it], size, track).toDouble() }.toFloat() + (space1 + track) * size * (line.size - 1)

    class Result(val size: Float, val lines: List<List<Int>>)

    /**
     * Busca el tamaño más grande (hasta el original) con el que el texto cabe en `availH` y en `maxW`.
     * Puede achicar hasta el 35 % del original, para que NUNCA se pase de su caja y tape al bloque de abajo.
     */
    fun fit(
        units: List<FitUnit>, space1: Float, size0: Float, track: Float,
        maxW: Float, availH: Float, lineRatio: Float,
    ): Result {
        var size = size0
        val floor = max(3.5f, size0 * 0.35f)
        while (true) {
            val lines = wrap(units, space1, size, track, maxW)
            val widest = units.maxOfOrNull { unitW(it, size, track) } ?: 0f
            val fits = lines.size * size * lineRatio <= availH && widest <= maxW * 1.02f
            if (fits || size <= floor) return Result(size, lines)
            size = max(floor, size - 0.25f)
        }
    }
}

/** Contraste mínimo del texto traducido: nunca pálido ni grisáceo. Sin dependencias de Android (colores 0xRRGGBB). */
internal object Contrast {
    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF
    fun lum(c: Int) = 0.299f * r(c) + 0.587f * g(c) + 0.114f * b(c)
    private fun pack(r: Float, g: Float, b: Float) =
        (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)

    /** Oscurece la letra clara sobre fondo claro (o aclara la oscura sobre fondo oscuro), conservando su tono. */
    fun enforce(c: Int, bg: Int): Int {
        val l = lum(c)
        val bl = lum(bg)
        if (l <= bl) {
            val maxL = min(55f, bl * 0.45f)
            if (l <= maxL) return c
            val k = maxL / max(1f, l)
            return pack(r(c) * k, g(c) * k, b(c) * k)
        }
        if (bl >= 140f) return c
        val minL = 215f
        if (l >= minL) return c
        val t = (minL - l) / (255f - l)
        return pack(r(c) + (255 - r(c)) * t, g(c) + (255 - g(c)) * t, b(c) + (255 - b(c)) * t)
    }
}
