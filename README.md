# MP4 a GIF

Aplicación web para convertir vídeos (MP4, MOV, WebM) en GIF o en PNG animado. Es un único archivo HTML y todo el proceso ocurre en el navegador: el vídeo no se sube a ningún servidor.

## Funciones

- Recorte del tramo de vídeo (inicio y fin) con deslizadores o escribiendo los segundos.
- Resolución original por defecto, o anchos de 1280, 800, 640 y 480 px.
- Fotogramas por segundo de 1 a 50 (30 por defecto).
- Velocidad de 0,1× a 10×, con accesos rápidos a 0,5×, 0,67×, 1×, 1,5× y 2×.
- Zoom: convertir solo una zona del vídeo, manteniendo la proporción para que el resultado salga al tamaño original.
- GIF con paleta propia de 256 colores en cada fotograma (median cut refinado con k-means) y tramado Floyd–Steinberg opcional.
- PNG animado (APNG) sin ninguna pérdida de calidad.
- Previsualización en bucle a la velocidad elegida, pantalla completa del vídeo y del resultado.
- Convertir otro vídeo conservando los mismos ajustes.

## Uso

Abre `index.html` en un navegador moderno (Chrome, Edge, Firefox o Safari), o publícalo con GitHub Pages:
*Settings → Pages → Deploy from a branch → `main` / raíz*.

## Notas

- El GIF está limitado a 256 colores por fotograma, así que nunca es exactamente igual al vídeo. Para una copia idéntica, usa PNG animado.
- Ampliar una zona no añade detalle: los píxeles nuevos se interpolan.
- Los vídeos en HEVC/H.265 solo se abren en navegadores que tengan ese códec.
