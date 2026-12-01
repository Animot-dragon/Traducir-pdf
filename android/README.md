# Traducir PDF para Android

Esta primera versión es una aplicación Android instalable que abre Google Translate Document en una vista web de escritorio, permite elegir un PDF desde el almacenamiento del teléfono y descargar el resultado.

## Límites del servicio
- Requiere conexión a Internet.
- Google documenta un límite de 10 MB y 300 páginas para PDFs.
- La traducción de documentos no está oficialmente soportada en pantallas móviles; esta app solicita la versión de escritorio, pero Google puede cambiar o bloquear ese flujo.
- Los PDFs escaneados pueden no traducirse correctamente.

La app no contiene claves API ni sube documentos a servidores propios. El archivo se envía directamente a Google cuando el usuario selecciona y confirma la traducción.
