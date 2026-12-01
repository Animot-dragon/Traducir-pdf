"""Motores de traducción EN->ES. Todos exponen translate_batch(list[str]) -> list[str]."""
from __future__ import annotations

import json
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


class GeminiEngine:
    """Gemini API: requiere GEMINI_API_KEY (o GOOGLE_API_KEY); dispone de cuota gratuita."""

    name = "gemini"

    def __init__(self, model: str | None = None):
        from google import genai

        api_key = os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY")
        if not api_key:
            raise RuntimeError(
                "Falta GEMINI_API_KEY. Crea una clave gratuita en Google AI Studio y configúrala."
            )
        self._client = genai.Client(api_key=api_key)
        self._model = model or os.environ.get(
            "TRADUCIR_GEMINI_MODEL", "gemini-3.1-flash-lite"
        )

    def translate_batch(self, texts):
        out = list(texts)
        indexed = [(i, t) for i, t in enumerate(texts) if t.strip()]
        # Lotes moderados: menos llamadas y contexto suficiente para consistencia.
        batches, batch, size = [], [], 0
        for item in indexed:
            if batch and (len(batch) >= 20 or size + len(item[1]) > 12000):
                batches.append(batch)
                batch, size = [], 0
            batch.append(item)
            size += len(item[1])
        if batch:
            batches.append(batch)

        for items in batches:
            source = [t for _, t in items]
            prompt = (
                "You are a professional English-to-Spanish translator, specialized in "
                "technical books and cybersecurity. Translate every string into clear, "
                "natural Spanish. Preserve meaning, paragraph content, numbers, URLs, "
                "commands, code, flags, CVEs, IP addresses, acronyms and proper names. "
                "Do not summarize, omit, explain, or add anything. Keep terminology "
                "consistent across this batch. Return only a JSON array of strings in "
                "the exact same order and with exactly the same number of elements.\n\n"
                + json.dumps(source, ensure_ascii=False)
            )
            for attempt in range(3):
                try:
                    response = self._client.models.generate_content(
                        model=self._model,
                        contents=prompt,
                        config={
                            "response_mime_type": "application/json",
                            "temperature": 0.1,
                        },
                    )
                    translated = json.loads(response.text or "")
                    if (
                        not isinstance(translated, list)
                        or len(translated) != len(items)
                        or not all(isinstance(value, str) and value.strip() for value in translated)
                    ):
                        raise ValueError("Gemini devolvió una traducción incompleta o inválida.")
                    for (index, _), value in zip(items, translated):
                        out[index] = value.strip()
                    break
                except Exception:
                    if attempt < 2:
                        time.sleep(2 * (attempt + 1))
                    # Si falla la API, conservar el original; no inventar una traducción.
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
        if os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY"):
            name = "gemini"
        elif os.environ.get("ANTHROPIC_API_KEY"):
            name = "claude"
        else:
            try:
                import argostranslate  # noqa: F401
                name = "argos"
            except ImportError:
                name = "google"
    return {
        "argos": ArgosEngine,
        "google": GoogleEngine,
        "gemini": GeminiEngine,
        "claude": ClaudeEngine,
    }[name]()
