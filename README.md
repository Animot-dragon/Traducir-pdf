# Traducir-pdf

Traduce PDFs de **inglés a español** conservando el diseño (imágenes, fondos, posiciones y tamaños de letra). Sin límite de tamaño.

## Por qué escala
- El PDF se divide en tramos de 10 páginas; cada tramo se traduce en un proceso paralelo y se fusiona en orden → memoria acotada, miles de páginas sin problema.
- Caché SQLite (`~/.cache/traducir-pdf`): textos repetidos y re-ejecuciones son instantáneos.
- Una página que falla no tumba el documento.
- Traduce también marcadores (índice) y título del documento.
- PDFs escaneados: `--ocr` (requiere `ocrmypdf` + tesseract).

## No traducir comandos ni código
Con `-p/--proteger-codigo` (o el checkbox en la web):
- **Bloques completos** de código/comandos (fuente monoespaciada, prompts `$`/`>>>`, líneas con `nmap`, `sudo`, `pip`, `import`, `def`…) quedan **idénticos al original**.
- **Fragmentos dentro de párrafos** (`nmap -sV 10.0.0.1`, `/etc/passwd`, `--flags`, URLs, IPs, CVEs, `print("x")`, `$VAR`, texto entre backticks…) se conservan tal cual y se muestran en fuente monoespaciada.
- Más de 250 comandos reconocidos (Linux, redes, Metasploit, Hydra, Hashcat, sqlmap, gdb, Docker, git…).
- `-t TERMINO` (repetible) agrega términos propios que nunca se traducen: `-t Kali -t "Burp Suite"`.
- Si el motor altera un fragmento protegido, ese bloque se deja en inglés antes que arriesgar un comando roto.

## Reporte
Al terminar se muestra: páginas, motor, procesos, tiempo, bloques y palabras traducidos, textos reutilizados de la caché, bloques de código y fragmentos protegidos, bloques dejados en inglés, páginas con error y tamaños de entrada/salida.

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
python -m traducir_pdf manual-kali.pdf -p -t Kali      # sin traducir comandos/código

# Web
uvicorn traducir_pdf.web:app --port 8000      # abrir http://localhost:8000
```
