import argparse
import sys
import time
from pathlib import Path

from .core import translate_pdf


def main():
    ap = argparse.ArgumentParser(prog="traducir-pdf", description="Traduce PDFs de inglés a español conservando el diseño.")
    ap.add_argument("entrada", help="PDF en inglés")
    ap.add_argument("salida", nargs="?", help="PDF de salida (por defecto: <entrada>.es.pdf)")
    ap.add_argument("-e", "--motor", default="auto", choices=["auto", "argos", "google", "claude"],
                    help="auto: claude si hay ANTHROPIC_API_KEY, si no argos (offline)")
    ap.add_argument("-w", "--workers", type=int, help="procesos en paralelo")
    ap.add_argument("--ocr", action="store_true", help="aplicar OCR a páginas escaneadas (requiere ocrmypdf)")
    ap.add_argument("-p", "--proteger-codigo", action="store_true",
                    help="NO traducir comandos ni código (Linux, Python, hacking, etc.)")
    ap.add_argument("-t", "--no-traducir", action="append", default=[], metavar="TERMINO",
                    help="término extra que nunca se traduce (repetible; implica --proteger-codigo)")
    a = ap.parse_args()

    src = Path(a.entrada)
    dst = Path(a.salida) if a.salida else src.with_suffix(".es.pdf")
    t0 = time.time()

    def prog(done, total):
        pct = 100 * done // max(total, 1)
        print(f"\r{done}/{total} páginas ({pct}%)  {time.time() - t0:.0f}s", end="", file=sys.stderr, flush=True)

    rep = translate_pdf(src, dst, a.motor, a.workers, prog, a.ocr,
                        protect_code=a.proteger_codigo or bool(a.no_traducir), extra_terms=a.no_traducir)
    print(f"\nListo: {dst}")
    for k, v in rep.items():
        print(f"  {k.replace('_', ' '):28} {v}")


if __name__ == "__main__":
    main()
