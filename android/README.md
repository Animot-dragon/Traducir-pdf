# Traducir PDF para Android

App nativa que traduce PDFs de inglés a español conservando el diseño.

## Motores
- **Offline (por defecto):** ML Kit en el teléfono. Sin límite de tamaño, no envía nada a ningún servidor.
- **Internet (Google, gratis):** casilla "Ayudarse con internet". Sin API key; se envía el texto (no el archivo). Si no hay conexión o Google limita el uso, cae solo al modo offline.
- **Claude:** con tu API key, mejor calidad. Tiene prioridad sobre Google si ambos están activados.

## Notas
- Los PDFs escaneados se procesan con OCR en el teléfono.
- Varias páginas se traducen a la vez; el PDF se escribe en orden.
- Compilación: GitHub Actions (`Build APK`). El APK queda en Releases.
