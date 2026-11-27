# Traducir-pdf

Traduce PDFs de **inglés a español** conservando el diseño (imágenes, fondos, posiciones y tamaños de letra). Sin límite de tamaño.

## Por qué escala
- El PDF se divide en tramos de 10 páginas; cada tramo se traduce en un proceso paralelo y se fusiona en orden → memoria acotada, miles de páginas sin problema.
- Caché SQLite (`~/.cache/traducir-pdf`): textos repetidos y re-ejecuciones son instantáneos.
- Una página que falla no tumba el documento.
- Traduce también marcadores (índice) y título del documento.
- PDFs escaneados: `--ocr` (requiere `ocrmypdf` + tesseract).

## Motores
| Motor | Requisitos | Notas |
|---|---|---|
| `argos` | ninguno (descarga el modelo en→es la primera vez) | offline y gratis |
| `google` | internet | rápido, sin API key |
| `claude` | `ANTHROPIC_API_KEY` | mejor calidad |

`auto` usa `claude` si hay API key; si no, `argos`.

## Uso
```bash
pip install -r requirements.txt

# CLI
python -m traducir_pdf libro.pdf              # → libro.es.pdf
python -m traducir_pdf libro.pdf out.pdf -e claude -w 8

# Web
uvicorn traducir_pdf.web:app --port 8000      # abrir http://localhost:8000
```
