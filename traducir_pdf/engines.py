"""Motores de traducción EN->ES. Todos exponen translate_batch(list[str]) -> list[str]."""
from __future__ import annotations

import os
import re
import time


class ArgosEngine:
    """Offline, gratis, sin API key. Descarga el modelo en->es la primera vez."""

    name = "argos"

    def __init__(self):
        import argostranslate.package as pkg
        import argostranslate.translate as tr

        langs = {l.code: l for l in tr.get_installed_languages()}
        ok = "en" in langs and "es" in langs and langs["en"].get_translation(langs["es"])
        if not ok:
            pkg.update_package_index()
            p = next(
                p for p in pkg.get_available_packages()
                if p.from_code == "en" and p.to_code == "es"
            )
            pkg.install_from_path(p.download())
        self._tr = tr

    def translate_batch(self, texts):
        return [self._tr.translate(t, "en", "es") if t.strip() else t for t in texts]


class GoogleEngine:
    """Online, sin API key (deep-translator)."""

    name = "google"

    def __init__(self):
        from deep_translator import GoogleTranslator
        self._t = GoogleTranslator(source="en", target="es")

    def translate_batch(self, texts):
        out = []
        for t in texts:
            if not t.strip():
                out.append(t)
                continue
            # Google Translate limita el tamaño por petición. No truncar silenciosamente.
            pieces = [t[i:i + 4500] for i in range(0, len(t), 4500)]
            translated = []
            for piece in pieces:
                for attempt in range(4):
                    try:
                        translated.append(self._t.translate(piece))
                        break
                    except Exception:
                        if attempt == 3:
                            translated.append(piece)
                        else:
                            time.sleep(1.5 * (attempt + 1))
            out.append("".join(translated))
        return out


class ClaudeEngine:
    """Máxima calidad. Requiere ANTHROPIC_API_KEY. Traduce en lotes numerados."""

    name = "claude"

    def __init__(self, model: str | None = None):
        import anthropic

        self._c = anthropic.Anthropic()
        self._model = model or os.environ.get("TRADUCIR_MODEL", "claude-sonnet-5-5")

    def translate_batch(self, texts):
        idx = [i for i, t in enumerate(texts) if t.strip()]
        if not idx:
            return texts
        numbered = "\n".join(f'<t id="{n}">{texts[i]}</t>' for n, i in enumerate(idx))
        prompt = (
            "Traduce al español (neutro, natural y técnico donde corresponda) cada elemento <t>. "
            "Conserva números, URLs, código, siglas y nombres propios. Devuelve SOLO los mismos "
            "elementos <t id=\"n\">…</t>, uno por elemento, sin comentarios.\n\n" + numbered
        )
        for attempt in range(4):
            try:
                r = self._c.messages.create(
                    model=self._model,
                    max_tokens=8000,
                    messages=[{"role": "user", "content": prompt}],
                )
                body = r.content[0].text
                found = dict(re.findall(r'<t id="(\d+)">(.*?)</t>', body, re.S))
                out = list(texts)
                for n, i in enumerate(idx):
                    out[i] = found.get(str(n), texts[i]).strip()
                return out
            except Exception:
                time.sleep(2 * (attempt + 1))
        return texts


def get_engine(name: str):
    name = (name or "auto").lower()
    if name == "auto":
        # Google funciona sin clave. Claude solo se elige si el usuario configuró su API.
        name = "claude" if os.environ.get("ANTHROPIC_API_KEY") else "google"
    return {
        "argos": ArgosEngine,
        "google": GoogleEngine,
        "claude": ClaudeEngine,
    }[name]()
