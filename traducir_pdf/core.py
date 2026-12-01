"""Traducción de PDF EN->ES preservando el diseño.

Estrategia para PDFs de cualquier tamaño:
  * el documento se divide en tramos de N páginas;
  * cada tramo se procesa en un proceso aparte (paralelo) y se guarda como PDF parcial;
  * los parciales se fusionan en orden → memoria acotada, sin límite de páginas;
  * caché SQLite: reanudar o re-traducir textos repetidos es instantáneo.
"""
from __future__ import annotations

import hashlib
import html
import os
import re
import shutil
import sqlite3
import subprocess
import tempfile
import time
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path

import pymupdf

from .engines import get_engine
from .protect import MS, ME, PH_RE, is_code_block, is_mono_span, mask_text

CHUNK_PAGES = 10
_LETTERS = re.compile(r"[A-Za-zÀ-ÿ]")
_SKIP = re.compile(r"^(https?://|www\.|\S+@\S+\.\S+)\S*$")


# ----------------------------------------------------------------- caché
class Cache:
    def __init__(self, engine: str):
        d = Path(os.environ.get("TRADUCIR_CACHE", Path.home() / ".cache" / "traducir-pdf"))
        d.mkdir(parents=True, exist_ok=True)
        self.engine = engine
        self.db = sqlite3.connect(d / "cache.sqlite", timeout=60)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("CREATE TABLE IF NOT EXISTS t (k TEXT PRIMARY KEY, v TEXT)")

    def _k(self, text):
        return hashlib.sha1(f"{self.engine}\0{text}".encode()).hexdigest()

    def get_many(self, texts):
        out = {}
        for t in texts:
            r = self.db.execute("SELECT v FROM t WHERE k=?", (self._k(t),)).fetchone()
            if r:
                out[t] = r[0]
        return out

    def put_many(self, pairs):
        try:
            self.db.executemany("INSERT OR REPLACE INTO t VALUES (?,?)",
                                [(self._k(a), b) for a, b in pairs])
            self.db.commit()
        except sqlite3.Error:
            pass


# ------------------------------------------------------- extracción de bloques
def _color(c: int) -> str:
    return f"#{c & 0xFFFFFF:06x}"


def _blocks(page, protect=False, extra=None):
    """Devuelve (bloques traducibles, nº de bloques de código protegidos)."""
    out = []
    skipped = 0
    d = page.get_text("dict", flags=pymupdf.TEXTFLAGS_TEXT & ~pymupdf.TEXT_PRESERVE_LIGATURES)
    for b in d["blocks"]:
        if b.get("type") != 0:
            continue
        lines, sizes, bolds, colors = [], {}, 0, {}
        total = mono_chars = 0
        ok = True
        for ln in b["lines"]:
            if abs(ln["dir"][0] - 1) > 0.01:  # texto rotado: se deja intacto
                ok = False
                break
            pieces = []
            for s in ln["spans"]:
                if protect and is_mono_span(s) and s["text"].strip():
                    pieces.append(MS + s["text"] + ME)
                else:
                    pieces.append(s["text"])
            txt = "".join(pieces).strip()
            if not txt:
                continue
            lines.append((txt, ln["bbox"]))
            for s in ln["spans"]:
                n = len(s["text"].strip())
                total += n
                if is_mono_span(s):
                    mono_chars += n
                sizes[round(s["size"], 1)] = sizes.get(round(s["size"], 1), 0) + n
                colors[s["color"]] = colors.get(s["color"], 0) + n
                if s["flags"] & 16 or "bold" in s["font"].lower():
                    bolds += n
        if not ok or not lines:
            continue
        if protect and total and is_code_block(
            [l.replace(MS, "").replace(ME, "") for l, _ in lines], mono_chars / total
        ):
            skipped += 1  # bloque de código/comandos: se deja intacto
            continue
        text = ""
        for txt, _ in lines:
            if text.endswith("-") and text[-2:-1].isalpha():
                text = text[:-1] + txt
            else:
                text = f"{text} {txt}" if text else txt
        text = re.sub(r"\s+", " ", text).strip()
        masks = []
        if protect:
            text, masks = mask_text(text, extra)
            if len(_LETTERS.findall(PH_RE.sub("", text))) < 2:
                if masks:
                    skipped += 1  # solo contiene comandos/identificadores
                continue
        if len(_LETTERS.findall(text)) < 2 or _SKIP.match(text):
            continue
        r = pymupdf.Rect(b["bbox"])
        align = "left"
        if len(lines) >= 2:
            gaps = [((bb[0] - r.x0) - (r.x1 - bb[2])) for _, bb in lines]
            if all(abs(g) < 3 for g in gaps) and max(bb[2] - bb[0] for _, bb in lines) < r.width + 1 \
                    and any((r.x1 - bb[2]) > 4 for _, bb in lines):
                align = "center"
        out.append(dict(
            rect=r, text=text, masks=masks,
            size=max(sizes, key=sizes.get),
            color=_color(max(colors, key=colors.get)),
            bold=bolds > total / 2,
            align=align,
        ))
    return out, skipped


def _scanned(page) -> bool:
    area = page.rect.get_area()
    for img in page.get_image_info():
        if pymupdf.Rect(img["bbox"]).get_area() > 0.7 * area:
            return True
    return False


def _bg_color(pix, rect, zoom):
    x = min(max(int(rect.x0 * zoom) - 1, 0), pix.width - 1)
    y = min(max(int(rect.y0 * zoom) - 1, 0), pix.height - 1)
    r, g, b = pix.pixel(x, y)[:3]
    return (r / 255, g / 255, b / 255)


# ------------------------------------------------------------ escritura
def _write_block(page, blk, text):
    r = blk["rect"]
    css = (f"* {{font-family: sans-serif; font-size: {blk['size']:.1f}pt; line-height: 1.12;"
           f" margin:0; padding:0;}}")
    style = f"color:{blk['color']};text-align:{blk['align']};"
    if blk["bold"]:
        style += "font-weight:bold;"
    esc = html.escape(text)
    if blk["masks"]:
        esc = PH_RE.sub(
            lambda m: '<span style="font-family:monospace">' + html.escape(blk["masks"][int(m.group(1))]) + "</span>", esc)
    body = f'<p style="{style}">{esc}</p>'
    pr = page.rect
    tries = [
        (r, 0.55),
        (pymupdf.Rect(r.x0, r.y0, min(r.x1 + r.width * 0.15, pr.x1 - 8), min(r.y1 + r.height * 0.6, pr.y1 - 8)), 0.4),
        (pymupdf.Rect(r.x0, r.y0, min(r.x1 + r.width * 0.3, pr.x1 - 8), min(r.y1 + r.height * 1.5, pr.y1 - 8)), 0.25),
    ]
    for rect, low in tries:
        try:
            spare, _ = page.insert_htmlbox(rect, body, css=css, scale_low=low)
            if spare >= 0:
                return
        except Exception:
            continue


def _process_page(page, engine, cache, stats, protect=False, extra=None):
    blocks, skipped = _blocks(page, protect, extra)
    stats["protected"] += skipped
    if not blocks:
        return
    texts = list(dict.fromkeys(b["text"] for b in blocks))
    done = cache.get_many(texts)
    stats["cached"] += len(done)
    todo = [t for t in texts if t not in done]
    fresh = []
    # lotes de ~6000 caracteres para motores por API
    batch, size = [], 0
    for t in todo + [None]:
        if t is not None and (size + len(t) < 6000 and len(batch) < 40):
            batch.append(t)
            size += len(t)
            continue
        if batch:
            for a, b in zip(batch, engine.translate_batch(batch)):
                done[a] = b
                fresh.append((a, b))
        batch, size = ([t], len(t)) if t is not None else ([], 0)
    cache.put_many(fresh)

    # si el motor perdió algún marcador de comando, el bloque queda en inglés (más seguro)
    apply = []
    for b in blocks:
        tr = done.get(b["text"], b["text"])
        if b["masks"] and {int(i) for i in PH_RE.findall(tr)} != set(range(len(b["masks"]))):
            stats["kept"] += 1
            continue
        apply.append((b, tr))
    blocks = [b for b, _ in apply]
    stats["inline"] += sum(len(b["masks"]) for b in blocks)
    stats["words"] += sum(len(b["text"].split()) for b in blocks)

    scanned = _scanned(page)
    pix, zoom = (page.get_pixmap(matrix=pymupdf.Matrix(0.5, 0.5)), 0.5) if scanned else (None, 1)
    for b in blocks:
        rr = b["rect"] + (0.4, 0.4, -0.4, -0.4)
        fill = _bg_color(pix, b["rect"], zoom) if scanned else False
        page.add_redact_annot(rr, fill=fill)
    page.apply_redactions(
        images=pymupdf.PDF_REDACT_IMAGE_PIXELS if scanned else pymupdf.PDF_REDACT_IMAGE_NONE,
        graphics=pymupdf.PDF_REDACT_LINE_ART_NONE,
    )
    for b, tr in apply:
        _write_block(page, b, tr)
    stats["blocks"] += len(blocks)


# --------------------------------------------------------------- workers
_ENGINE = None
_CACHE = None
_PROTECT = False
_EXTRA = None


def _init_worker(engine_name, protect, extra):
    global _ENGINE, _CACHE, _PROTECT, _EXTRA
    _ENGINE = get_engine(engine_name)
    _CACHE = Cache(_ENGINE.name)
    _PROTECT, _EXTRA = protect, extra


def _do_chunk(src, pages, out_path):
    doc = pymupdf.open(src)
    doc.select(pages)
    stats = dict(blocks=0, words=0, cached=0, protected=0, inline=0, kept=0, errors=0)
    for p in doc:
        try:
            _process_page(p, _ENGINE, _CACHE, stats, _PROTECT, _EXTRA)
        except Exception as e:  # una página rota no debe tirar todo el documento
            stats["errors"] += 1
            print(f"[aviso] página con error, se deja sin traducir: {e}")
    doc.save(out_path, garbage=3, deflate=True)
    doc.close()
    return pages[0], len(pages), stats


# ------------------------------------------------------------------- API
def translate_pdf(src, dst, engine="auto", workers=None, progress=None, ocr=False, chunk=CHUNK_PAGES,
                  protect_code=False, extra_terms=None):
    """Traduce `src` (EN) a `dst` (ES) y devuelve un reporte (dict).

    protect_code: no traduce comandos/código (Linux, Python, hacking…).
    extra_terms: términos adicionales que nunca se traducen (p. ej. nombres de herramientas).
    """
    t0 = time.time()
    src, dst = str(src), str(dst)
    src_orig = src
    extra_terms = [t.strip() for t in (extra_terms or []) if t and t.strip()]
    tmp = Path(tempfile.mkdtemp(prefix="traducir-"))
    try:
        if ocr and shutil.which("ocrmypdf"):
            ocr_path = str(tmp / "ocr.pdf")
            subprocess.run(["ocrmypdf", "--skip-text", "--output-type", "pdf", src, ocr_path],
                           check=True, capture_output=True)
            src = ocr_path

        eng = get_engine(engine)  # valida y descarga modelos una vez antes de lanzar workers
        online = eng.name in ("google", "gemini", "claude")
        workers = workers or (min(8, (os.cpu_count() or 2) * 2) if online else min(4, os.cpu_count() or 2))

        doc = pymupdf.open(src)
        if doc.needs_pass:
            raise ValueError("El PDF está protegido con contraseña.")
        total = doc.page_count
        toc = doc.get_toc()
        meta = doc.metadata
        doc.close()

        ranges = [list(range(i, min(i + chunk, total))) for i in range(0, total, chunk)]
        parts = {}
        done_pages = 0
        agg = dict(blocks=0, words=0, cached=0, protected=0, inline=0, kept=0, errors=0)
        if progress:
            progress(0, total)
        with ProcessPoolExecutor(workers, initializer=_init_worker, initargs=(eng.name, protect_code, extra_terms)) as ex:
            futs = {}
            for n, pages in enumerate(ranges):
                part = str(tmp / f"part{n:06d}.pdf")
                futs[ex.submit(_do_chunk, src, pages, part)] = (n, part)
            for f in as_completed(futs):
                n, part = futs[f]
                first, count, st = f.result()
                for k in agg:
                    agg[k] += st[k]
                parts[n] = part
                done_pages += count
                if progress:
                    progress(done_pages, total)

        out = pymupdf.open()
        for n in sorted(parts):
            with pymupdf.open(parts[n]) as p:
                out.insert_pdf(p)
            os.remove(parts[n])
        if toc:
            titles = eng.translate_batch([t[1] for t in toc])
            out.set_toc([[l, t, p] for (l, _, p), t in zip(toc, titles)])
        if meta:
            title = meta.get("title")
            if title:
                meta["title"] = eng.translate_batch([title])[0]
            out.set_metadata(meta)
        out.save(dst, garbage=4, deflate=True)
        out.close()
        return dict(
            paginas=total, motor=eng.name, procesos=workers, segundos=round(time.time() - t0, 1),
            bloques_traducidos=agg["blocks"], palabras=agg["words"], textos_en_cache=agg["cached"],
            bloques_codigo_protegidos=agg["protected"], fragmentos_protegidos=agg["inline"],
            bloques_dejados_en_ingles=agg["kept"], paginas_con_error=agg["errors"],
            tamano_entrada_mb=round(os.path.getsize(src_orig) / 1e6, 2),
            tamano_salida_mb=round(os.path.getsize(dst) / 1e6, 2),
        )
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
