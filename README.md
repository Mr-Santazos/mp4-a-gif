# MP4 a GIF

Aplicación web para recortar vídeos (MP4, MOV, WebM), hacer zoom en una zona y guardarlos como GIF, PNG animado o MP4. La conversión ocurre en tu dispositivo: tus vídeos no se suben a ningún servidor. Se puede instalar como app y funciona sin conexión (salvo los enlaces).

## Funciones

- Traer un vídeo pegando el enlace de su página, para convertirlo o guardar el original (con la [app de Android](#app-de-android) o con el servidor, ver [Vídeos desde un enlace en el navegador](#vídeos-desde-un-enlace-en-el-navegador)).
- Recorte del tramo de vídeo sobre una tira con sus fotogramas, o escribiendo los segundos de inicio y fin.
- Conversión rápida: con un toque, el vídeo entero a GIF, a 60 fps y 0,72×, con tramado y en bucle. Respeta el zoom, el giro y el ancho elegidos.
- Resolución original por defecto, o anchos de 1280, 800, 640 y 480 px.
- Fotogramas por segundo de 1 a 60 (30 por defecto).
- Velocidad de 0,1× a 10×, con accesos rápidos a 0,5×, 0,67×, 1×, 1,5× y 2×.
- Zoom: convertir solo una zona del vídeo, con la proporción del vídeo (el resultado sale al tamaño original), en vertical de móvil (9:16) o libre.
- Giro de 90°, 180° y 270°, con vista previa del resultado.
- Unir varios vídeos en uno: cada uno con su propio recorte de tiempo, en el orden que elijas. El tamaño lo marca el primero; si otro tiene distinta proporción, se encaja con bandas negras.
- GIF con paleta propia de 256 colores en cada fotograma (median cut refinado con k-means) y tramado Floyd–Steinberg opcional.
- PNG animado (APNG) sin ninguna pérdida de calidad.
- MP4 (H.264) con audio: recortador de vídeo con zoom, velocidad y calidad máxima, alta o media. Usa WebCodecs y [mp4-muxer](https://github.com/Vanilagy/mp4-muxer) (MIT), incluido en `index.html`.
- Detección de los fps del vídeo para usarlos en la salida.
- Instalable como app (PWA) con icono propio y uso sin conexión.
- Previsualización en bucle a la velocidad elegida, pantalla completa del vídeo y del resultado.
- Tiempo estimado antes de convertir, que se ajusta a la velocidad del dispositivo con cada conversión, y tiempo restante mientras convierte.
- Convertir otro vídeo conservando los mismos ajustes.

## Uso

Versión web: https://mr-santazos.github.io/mp4-a-gif/ (GitHub Pages, rama `main`, raíz).

Para instalarla, pulsa «Instalar» al final de la página. En iPhone/iPad: Compartir → «Añadir a pantalla de inicio».

## App de Android

La carpeta `android/` contiene una app con la misma página dentro, que además extrae los vídeos de un enlace en el propio móvil (con [youtubedl-android](https://github.com/yausername/youtubedl-android)), sin servidor. Necesita Android 10 o posterior.

- Pega el enlace en la app, o usa Compartir → «MP4 a GIF» desde YouTube, el navegador u otra app.
- Si el vídeo tiene varias resoluciones, o la página varios vídeos, se elige cuál traer. Lo mismo ocurre al usar el servidor.
- Si la página tiene varios vídeos, «Guardar varios originales» permite marcar los que se quieran y los guarda en la galería sin abrirlos. La descarga sigue al cambiar de aplicación, y si uno falla continúa con los demás.
- «Abrir la página» muestra la web dentro de la app. Sirve para los vídeos que solo se cargan al pulsar «play» (la app detecta el archivo que pide el reproductor) y para las webs que exigen iniciar sesión, como Instagram o X. Con un vídeo ya abierto, «Abrir la página y unir» añade a continuación el que se encuentre.
- La pestaña «Fotos» descarga de una vez las fotos de una web: ver [Fotos de una web](#fotos-de-una-web).
- La pestaña «Tele» reproduce una lista de vídeos, fotos y GIF en la tele: ver [En la tele](#en-la-tele).
- La pestaña «Fusión» une varios GIF en un vídeo: ver [Fusión de GIF](#fusión-de-gif).
- Las sesiones iniciadas ahí se quedan en el móvil y se usan también con los enlaces pegados. Se borran con «Cerrar las sesiones de webs», al final de la página.
- Al abrirse busca si hay una versión nueva en [Releases](https://github.com/mr-santazos/mp4-a-gif/releases). Solo si la hay, aparece arriba a la derecha el botón «Actualizar», que la instala sin desinstalar nada.
- Convierte con el ffmpeg incluido, con los archivos en disco: el tamaño no depende de la memoria del navegador, sino del espacio libre. El vídeo elegido se copia mientras se convierte.
- La conversión sigue al cambiar de aplicación o apagar la pantalla, con el avance en una notificación.
- Los GIF y PNG animados se convierten en trozos, con un ffmpeg por núcleo del móvil (según la memoria libre), y luego se unen. Android reserva los núcleos más rápidos a la app que está a la vista, así que en segundo plano siempre va algo más lento.
- Los resultados se guardan en la galería, en la carpeta «MP4 a GIF».
- Si una web cambia y la extracción falla, la app descarga la última versión de yt-dlp y lo reintenta.

### Fotos de una web

- «Buscar fotos» abre el enlace sin mostrarlo, baja por la página para que se carguen todas las imágenes (hasta dos minutos) y las enseña para elegir. Las pequeñas, como los iconos, quedan aparte.
- «Abrir la página» muestra la web para navegar o iniciar sesión. Las fotos que van apareciendo se añaden a la lista, también al pasar de una página a otra.
- «Marcar solo las de gran resolución» desmarca todas y deja marcadas las que miden 1080 px o más en su lado más corto.
- Se guarda la versión más grande que ofrezca la web, en la galería, en «MP4 a GIF/nombre de la web» o en la carpeta que se escriba. La descarga sigue al cambiar de aplicación.
- Al compartir un enlace con la app mientras está abierta la pestaña «Fotos», se buscan sus fotos en vez del vídeo.
- Solo salen las fotos que la web llega a cargar: en un carrusel hay que pasarlas, y en un álbum, abrirlo. No funciona con webs sin cifrar (`http://`).

La web se examina con `android/app/src/main/assets/photos.js`.

### En la tele

- La pestaña «Tele» lleva una lista de reproducción, que se conserva al cerrar la app. Admite vídeos de un enlace, fotos de una web (se eligen en «Fotos») y fotos, GIF y vídeos del móvil. También se pueden añadir el vídeo que se haya traído en «Vídeos» y el resultado de una conversión.
- Funciona con las teles que reproducen por DLNA (Samsung, LG y muchas otras) y con los Chromecast y las teles y pantallas que llevan Google Cast, en el mismo wifi que el móvil. No funciona con las que solo tienen AirPlay o Miracast.
- Con DLNA, la primera vez la tele puede preguntar si se permite conectar el móvil.
- La tele lee los archivos del móvil por la red de casa, sin pasar por internet: el móvil tiene que seguir encendido y en el wifi. Se puede cambiar de aplicación o apagar la pantalla; la notificación lleva los mandos.
- Las listas se pueden guardar con un nombre y volver a abrir desde el desplegable «Lista». Guardan también el tiempo de cada foto y si se repiten.
- Cada retransmisión empieza con el volumen al 5 %. Si se cambia en la app o con el mando, se mantiene ese hasta que se para, también al repetir la lista. Para pasar del 10 % en la app hay que aceptar un aviso, que vuelve a salir si se baja de ahí o en la siguiente retransmisión; con el mando no hay aviso. Si la tele lo sube sola al pasar de una cosa a otra, la app lo vuelve a poner.
- En los vídeos se puede ir a cualquier momento con la barra, o saltar 10 segundos adelante o atrás.
- A los vídeos y GIF se les puede cambiar la velocidad, de 0,1× a 10×, con los mismos ajustes que en el conversor pero sin que cambie el tono de las voces. Lo hace el móvil. Si el vídeo es H.264 o HEVC, basta con cambiar los tiempos y tarda poco; si con la nueva velocidad pasaría de 60 fps, si tiene zoom o si es de otro tipo, hay que volver a codificarlo.
- Mientras se ve algo se le puede hacer zoom, hasta 5 veces, y mover la zona que se ve. El recorte lo hace el móvil: las fotos y los GIF cambian en un momento, pero un vídeo hay que volver a codificarlo entero, y si es largo tarda minutos. Mientras, la tele sigue con lo que tenía.
- El zoom y la velocidad se quedan en cada elemento de la lista: se mantienen en cada vuelta, al cerrar la app y en las listas guardadas. Lo convertido se aprovecha en todas las vueltas y se borra al parar, así que en la siguiente retransmisión se prepara otra vez.
- Cada foto se ve el tiempo elegido. Cada GIF se ve entero una vez, dure lo que dure; los de menos de 3 segundos dan las vueltas enteras que hagan falta para llegar a ese tiempo. Lo último de la lista, si es una foto o un GIF, se queda en la tele hasta que se pare.
- Las fotos se reducen a 1080p y los GIF y PNG animados se mandan como vídeo. Los vídeos van tal cual si la tele los admite; si no (por ejemplo, HEVC en un Chromecast), se convierten antes a H.264 de hasta 1080p, y uno largo puede tardar minutos.

`CastConnection.kt` habla el protocolo de Google Cast directamente, sin Google Play Services. `DlnaConnection.kt` hace lo mismo con DLNA. Las pruebas usan teles de mentira (`FakeCast.kt` y `FakeDlna.kt`).

### Fusión de GIF

- La pestaña «Fusión» une varios GIF del móvil en un solo MP4, uno detrás de otro y en el orden que se elija con las flechas.
- Cada GIF se ve entero una vez, a su velocidad. Los de una sola imagen se ven 3 segundos.
- El vídeo tiene el tamaño del GIF más grande. Los demás se amplían hasta caber en él, con bandas negras si tienen otra proporción. Lo transparente queda en negro.
- El vídeo va a 50 fps, para que no se pierda ningún fotograma de los GIF más rápidos, y sin sonido.

Se instala con el APK de [Releases](https://github.com/mr-santazos/mp4-a-gif/releases/latest). La mayoría de los móviles usan la versión `arm64-v8a`; los más antiguos, `armeabi-v7a`. Para compilarla hacen falta el SDK de Android y JDK 21:

```sh
cd android
SIGNING_PROPERTIES=/ruta/signing.properties ./gradlew assembleRelease
```

Pruebas sin dispositivo: `./gradlew testDebugUnitTest`. Con ffmpeg instalado en el ordenador, también convierten vídeos de prueba. Pruebas en un dispositivo o emulador: `./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.url=https://…` (el enlace de un vídeo).

Los APK quedan en `android/app/build/outputs/apk/release/`. Android solo deja actualizar la app si se firma siempre con la misma clave, que no está en el repositorio. Para publicar una versión, sube `versionCode` y `versionName` en `android/app/build.gradle.kts`: al fusionar en `main`, `.github/workflows/android.yml` compila, firma y publica los APK en Releases, donde los busca la app. La clave está en el secreto `ANDROID_SIGNING` del repositorio.

Límites de la app: no puede traer vídeos con DRM ni directos, y Google no permite iniciar sesión dentro de otras apps. Instagram y X pueden limitar una cuenta si detectan muchas descargas seguidas.

youtubedl-android tiene licencia GPL-3.0, que se aplica también al APK que se distribuya.

## Vídeos desde un enlace en el navegador

Un navegador no puede leer los vídeos de otras webs, así que esta función necesita un pequeño servidor (`server/server.py`) que los extrae con [yt-dlp](https://github.com/yt-dlp/yt-dlp). El servidor también sirve la app. GitHub Pages no puede ejecutarlo: en la versión web, sin servidor, solo funcionan los enlaces directos a un archivo de vídeo cuya web permita leerlo.

### En tu ordenador

Necesitas Python 3.11 o posterior y [ffmpeg](https://ffmpeg.org/download.html) (`winget install ffmpeg`, `brew install ffmpeg` o `apt install ffmpeg`).

```sh
pip install -U -r server/requirements.txt
python server/server.py
```

Abre http://localhost:8000, pega el enlace y pulsa «Traer».

### En internet (para usarlo también desde el móvil)

El `Dockerfile` contiene la app y el servidor; sirve en cualquier alojamiento que acepte contenedores:

```sh
docker build -t mp4-a-gif .
docker run -p 8000:8000 mp4-a-gif
```

Con el alojamiento en marcha, abre su dirección y la app usará su servidor sin configurar nada. Para que también lo use la versión de GitHub Pages, escribe esa dirección en la constante `SERVER` de `index.html`.

El servidor no pide contraseña: quien conozca la dirección puede usarlo. Solo acepta otras webs que estén en `ORIGINS`, rechaza direcciones de red interna, limita el tamaño (`MAX_MB`) y las extracciones a la vez (`MAX_JOBS`), y borra cada vídeo en cuanto llega al navegador. Las opciones están al principio de `server/server.py`.

### Límites

- No funciona con vídeos protegidos con DRM (Netflix, etc.), privados, en directo o que exijan iniciar sesión.
- Se prefiere H.264, porque lo abren todos los navegadores. Las resoluciones altas pueden venir solo en otros formatos.
- Solo aparecen los vídeos que yt-dlp encuentra en la página. Los que un reproductor carga con JavaScript en webs que yt-dlp no conoce pueden faltar; en la app de Android, usa «Abrir la página».
- Vimeo suele exigir iniciar sesión, así que muchos de sus vídeos no se pueden traer.
- YouTube y otras webs suelen bloquear los servidores alojados en la nube; desde tu ordenador falla menos.
- Las webs cambian a menudo. Si un enlace deja de funcionar, repite el `pip install -U` (o reconstruye la imagen con `--no-cache`).
- Descarga solo vídeos tuyos o que tengas permiso para usar.

Pruebas del servidor: `python -m unittest discover server`.

## Archivos

- `index.html`: la aplicación completa.
- `server/` y `Dockerfile`: el servidor para los enlaces y sus pruebas.
- `android/`: la app de Android.
- `manifest.webmanifest` y `sw.js`: lo necesario para instalarla y usarla sin conexión.
- `icons/`: icono de la pestaña y de la app.

## Notas

- El GIF está limitado a 256 colores por fotograma, así que nunca es exactamente igual al vídeo. Para una copia idéntica, usa PNG animado.
- Ampliar una zona no añade detalle: los píxeles nuevos se interpolan.
- Los vídeos en HEVC/H.265 solo se abren en navegadores que tengan ese códec.
- El MP4 se vuelve a codificar (no es una copia bit a bit). El audio va en AAC, o en Opus si el navegador no codifica AAC. A otra velocidad, el tono del audio también cambia.
- La salida MP4 necesita WebCodecs: Chrome, Edge, Safari 16.4+ o Firefox 130+.
