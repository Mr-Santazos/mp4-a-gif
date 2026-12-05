# MP4 a GIF

Aplicación web para recortar vídeos (MP4, MOV, WebM), hacer zoom en una zona y guardarlos como GIF, PNG animado o MP4. Todo el proceso ocurre en el navegador: el vídeo no se sube a ningún servidor. Se puede instalar como app y funciona sin conexión.

## Funciones

- Recorte del tramo de vídeo (inicio y fin) con deslizadores o escribiendo los segundos.
- Resolución original por defecto, o anchos de 1280, 800, 640 y 480 px.
- Fotogramas por segundo de 1 a 50 (30 por defecto).
- Velocidad de 0,1× a 10×, con accesos rápidos a 0,5×, 0,67×, 1×, 1,5× y 2×.
- Zoom: convertir solo una zona del vídeo, manteniendo la proporción para que el resultado salga al tamaño original.
- Giro de 90°, 180° y 270°, con vista previa del resultado.
- Unir varios vídeos en uno: cada uno con su propio recorte de tiempo, en el orden que elijas. El tamaño lo marca el primero; si otro tiene distinta proporción, se encaja con bandas negras.
- GIF con paleta propia de 256 colores en cada fotograma (median cut refinado con k-means) y tramado Floyd–Steinberg opcional.
- PNG animado (APNG) sin ninguna pérdida de calidad.
- MP4 (H.264) con audio: recortador de vídeo con zoom, velocidad y calidad máxima, alta o media. Usa WebCodecs y [mp4-muxer](https://github.com/Vanilagy/mp4-muxer) (MIT), incluido en `index.html`.
- Detección de los fps del vídeo para usarlos en la salida.
- Instalable como app (PWA) con icono propio y uso sin conexión.
- Previsualización en bucle a la velocidad elegida, pantalla completa del vídeo y del resultado.
- Convertir otro vídeo conservando los mismos ajustes.

## Uso

Versión web: https://mr-santazos.github.io/mp4-a-gif/ (GitHub Pages, rama `main`, raíz).

Para instalarla, pulsa «Instalar» al final de la página. En iPhone/iPad: Compartir → «Añadir a pantalla de inicio».

## Archivos

- `index.html`: la aplicación completa.
- `manifest.webmanifest` y `sw.js`: lo necesario para instalarla y usarla sin conexión.
- `icons/`: icono de la pestaña y de la app.

## Notas

- El GIF está limitado a 256 colores por fotograma, así que nunca es exactamente igual al vídeo. Para una copia idéntica, usa PNG animado.
- Ampliar una zona no añade detalle: los píxeles nuevos se interpolan.
- Los vídeos en HEVC/H.265 solo se abren en navegadores que tengan ese códec.
- El MP4 se vuelve a codificar (no es una copia bit a bit). El audio va en AAC, o en Opus si el navegador no codifica AAC. A otra velocidad, el tono del audio también cambia.
- La salida MP4 necesita WebCodecs: Chrome, Edge, Safari 16.4+ o Firefox 130+.
