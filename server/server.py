"""Servidor de MP4 a GIF: sirve la app y extrae el vídeo de un enlace con yt-dlp.

    python server/server.py        ->  http://localhost:8000

Un navegador no puede leer vídeos de otras webs, así que esa parte se hace aquí.
La conversión a GIF, PNG o MP4 sigue haciéndose en el navegador.

Variables de entorno (todas opcionales):
    HOST, PORT       dirección y puerto (127.0.0.1 y 8000)
    ORIGINS          webs que pueden usar este servidor, separadas por comas
    MAX_MB           tamaño máximo de cada vídeo (500)
    MAX_JOBS         extracciones a la vez (2)
    ALLOW_PRIVATE=1  permite enlaces de la red local y salir por un proxy local
"""
import ipaddress
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote, urlsplit

ROOT = Path(__file__).resolve().parent.parent
HOST = os.environ.get('HOST', '127.0.0.1')
PORT = int(os.environ.get('PORT', '8000'))
ORIGINS = {o.strip().rstrip('/') for o in os.environ.get('ORIGINS', 'https://mr-santazos.github.io').split(',') if o.strip()}
MAX_MB = int(os.environ.get('MAX_MB', '500'))
MAX_JOBS = int(os.environ.get('MAX_JOBS', '2'))
ALLOW_PRIVATE = os.environ.get('ALLOW_PRIVATE') == '1'
MAX_SECONDS = 15 * 60   # lo que puede durar una extracción
KEEP_SECONDS = 10 * 60  # lo que se guarda un vídeo que nadie recoge
MAX_CHOICES = 12        # vídeos de una misma página entre los que se puede elegir
BUSY = 'El servidor está ocupado con otros vídeos. Prueba en un minuto.'

STATIC = {'index.html', 'manifest.webmanifest', 'sw.js'} | {
    f'icons/{p.name}' for p in (ROOT / 'icons').glob('*')}
TYPES = {'.webmanifest': 'application/manifest+json', '.js': 'text/javascript',
         '.mp4': 'video/mp4', '.m4v': 'video/mp4', '.webm': 'video/webm', '.mov': 'video/quicktime'}


# ---- Extracción: cada paso se ejecuta en un proceso aparte, para poder cancelarlo ----

def block_private_network():
    """Impide que un enlace sirva para llegar a la red interna del servidor."""
    original = socket.getaddrinfo

    def public_only(*args, **kwargs):
        found = [r for r in original(*args, **kwargs) if is_public(r[4][0])]
        if not found:
            raise socket.gaierror('dirección no permitida')
        return found
    socket.getaddrinfo = public_only


def is_public(address):
    ip = ipaddress.ip_address(address.split('%')[0])
    ip = getattr(ip, 'ipv4_mapped', None) or ip
    return ip.is_global and not ip.is_multicast


def explain(message):
    """Convierte un error de yt-dlp en algo que se entienda."""
    m = message.lower()
    for pattern, text in (
        (r'too_big', f'El vídeo pesa más de {MAX_MB} MB, que es el máximo.'),
        (r'is_live', 'Es una emisión en directo: solo se pueden traer vídeos terminados.'),
        (r'drm', 'Este vídeo está protegido contra copia (DRM) y no se puede extraer.'),
        (r'not a bot|rate.?limit|too many requests|http error 429', 'La web está limitando las descargas desde este servidor. Prueba más tarde.'),
        (r'private|log ?in|sign in|cookies|members.only|http error 40[13]', 'La web no deja ver este vídeo sin iniciar sesión, o es privado.'),
        (r'not available in your|geo.?restrict', 'Este vídeo no está disponible en el país del servidor.'),
        (r'ffmpeg', 'Falta ffmpeg en el servidor, o no ha podido preparar este vídeo.'),
        (r'unsupported url|no video|no media', 'No se ha encontrado ningún vídeo en ese enlace.'),
        (r'unavailable|removed|http error 404|http error 410', 'El vídeo ya no existe o no está disponible.'),
        (r'no permitida|resolve|timed out|connection', 'No se ha podido conectar con esa web.'),
    ):
        if re.search(pattern, m):
            return text
    return 'No se ha podido extraer el vídeo de ese enlace.'


def describe(info):
    """Lo que la app necesita para que se elija un vídeo y su resolución."""
    heights = set()
    for f in info.get('formats') or []:
        if f.get('vcodec') != 'none' and f.get('height') and not f.get('has_drm'):
            heights.add(min(f['height'], f.get('width') or f['height']))
    direct = (info.get('protocol') or '') in ('http', 'https')
    return {
        'title': info.get('title') or 'video', 'duration': info.get('duration'), 'thumbnail': info.get('thumbnail'),
        # si no hay miniatura, la app enseña un fotograma del propio archivo
        'preview': info.get('url') if direct else None,
        'heights': sorted(heights, reverse=True),
    }


def run_step(folder, task):
    """Un paso del trabajo, en su propio proceso. Escribe el avance en la salida, una línea JSON cada vez.

    {'url'}: busca los vídeos de la página.  {'item', 'height'}: descarga uno de los encontrados.
    """
    report = os.fdopen(os.dup(1), 'w', encoding='utf-8')
    os.dup2(2, 1)  # nada más debe escribir en la salida

    def say(**data):
        report.write(json.dumps(data) + '\n')
        report.flush()

    if not ALLOW_PRIVATE:
        block_private_network()
    import yt_dlp
    from yt_dlp.downloader.external import FFmpegFD

    def no_ffmpeg_download(*_):
        raise yt_dlp.utils.DownloadError('ffmpeg no puede descargar: se saltaría block_private_network')
    FFmpegFD.real_download = no_ffmpeg_download

    errors = []

    class Logger:
        def debug(self, message):
            pass
        info = warning = debug

        def error(self, message):
            errors.append(message)
            print(message, file=sys.stderr)

    options = {
        'noplaylist': True, 'js_runtimes': {'deno': {}, 'node': {}},
        'socket_timeout': 20, 'retries': 3, 'cachedir': False,
        'quiet': True, 'noprogress': True, 'logger': Logger(),
    }
    try:
        if 'url' in task:
            videos = find_videos(yt_dlp, options, folder, task['url'], errors)
            say(videos=videos)
        else:
            file, title = download(yt_dlp, options, folder, task['item'], task['height'], say)
            say(file=file, title=title)
    except Exception as e:
        print(e, file=sys.stderr)
        say(error=explain(str(e)))


def find_videos(yt_dlp, options, folder, url, errors):
    # ignoreerrors: un vídeo que falla no impide elegir los demás de la página
    with yt_dlp.YoutubeDL({**options, 'playlist_items': f'1:{MAX_CHOICES}', 'ignoreerrors': True}) as ydl:
        found = ydl.sanitize_info(ydl.extract_info(url, download=False))
    entries = [found] if found else []
    while any(e.get('entries') is not None for e in entries):
        entries = [x for e in entries for x in (e['entries'] if e.get('entries') is not None else [e]) if x]
    ready = [e for e in entries if not e.get('is_live') and e.get('live_status') != 'is_upcoming'][:MAX_CHOICES]
    if not ready:
        raise RuntimeError('is_live' if entries else '\n'.join(errors) or 'no video')
    for i, info in enumerate(ready):
        Path(folder, f'info-{i}.json').write_text(json.dumps(info), encoding='utf-8')
    return [describe(info) for info in ready]


def download(yt_dlp, options, folder, item, height, say):
    limit = MAX_MB * 1024 * 1024
    done = {}

    def progress(d):
        size = d.get('downloaded_bytes') or 0
        total = d.get('total_bytes') or d.get('total_bytes_estimate') or 0
        done[d.get('filename')] = size
        # el total estimado puede fallar mucho: solo se corta por el exacto o por lo ya descargado
        if sum(done.values()) > limit or (d.get('total_bytes') or 0) > limit:
            raise yt_dlp.utils.DownloadCancelled('too_big')
        info = d.get('info_dict') or {}
        kind = 'audio' if info.get('vcodec') == 'none' else 'video'
        say(progress=min(1, size / total) if total else None, kind=kind)

    options = {
        **options,
        'outtmpl': os.path.join(folder, 'video.%(ext)s'),
        'format': 'bv*+ba/b',
        # H.264 y AAC si existen en la resolución elegida: es lo que abren todos los navegadores
        'format_sort': [f'res:{height or 1080}', 'vcodec:h264', 'acodec:aac'],
        'merge_output_format': 'mp4',
        'postprocessors': [{'key': 'FFmpegVideoRemuxer', 'preferedformat': 'webm>webm/mov>mov/mp4'}],
        'progress_hooks': [progress],
    }
    info = json.loads(Path(folder, f'info-{item}.json').read_text(encoding='utf-8'))
    with yt_dlp.YoutubeDL(options) as ydl:
        ydl.process_ie_result(info, download=True)
    files = [p for p in Path(folder).glob('video.*') if p.suffix != '.part']
    if not files:
        raise RuntimeError('no video')
    return files[0].name, info.get('title') or 'video'


# ---- Trabajos en marcha ----

class Job:
    """Primero busca los vídeos de la página; cuando la app elige uno (pick), lo descarga."""

    def __init__(self, url):
        self.id = secrets.token_urlsafe(16)
        self.folder = Path(tempfile.mkdtemp(prefix='mp4agif-'))
        self.file = None
        self.run({'url': url})

    def run(self, task):
        self.state = {'status': 'working', 'progress': None}
        self.finished = None
        self.process = subprocess.Popen(
            [sys.executable, str(Path(__file__).resolve()), '--step', str(self.folder)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding='utf-8')
        self.process.stdin.write(json.dumps(task))
        self.process.stdin.close()
        self.timer = threading.Timer(MAX_SECONDS, self.process.kill)
        self.timer.daemon = True
        self.timer.start()
        threading.Thread(target=self.follow, args=(self.process, self.timer), daemon=True).start()

    def follow(self, process, timer):
        state = None
        for line in process.stdout:
            d = json.loads(line)
            if 'error' in d:
                state = {'status': 'error', 'error': d['error']}
            elif 'videos' in d:
                state = {'status': 'choose', 'videos': d['videos']}
            elif 'file' in d:
                self.file = self.folder / d['file']
                state = {'status': 'ready', 'title': d['title'], 'ext': self.file.suffix[1:]}
            else:
                self.state = {'status': 'working', **d}
        process.wait()
        process.stdout.close()
        timer.cancel()
        self.finished = time.monotonic()
        self.state = state or {'status': 'error', 'error': 'La extracción se ha interrumpido o ha tardado demasiado.'}

    def close(self):
        self.process.kill()
        self.process.wait()
        shutil.rmtree(self.folder, ignore_errors=True)


jobs = {}
lock = threading.Lock()


def is_busy():
    return sum(j.finished is None for j in jobs.values()) >= MAX_JOBS


def create_job(url):
    with lock:
        if is_busy():
            return None
        job = Job(url)
        jobs[job.id] = job
        return job


def pick_video(job, item, height):
    """Devuelve el código HTTP: 200 si empieza a descargarse."""
    with lock:
        if job.state['status'] != 'choose' or not 0 <= item < len(job.state['videos']):
            return 400
        if is_busy():
            return 429
        job.run({'item': item, 'height': height})
        return 200


def remove_job(job_id):
    with lock:
        job = jobs.pop(job_id, None)
    if job:
        job.close()
    return job


def clean_forever():
    while True:
        time.sleep(30)
        now = time.monotonic()
        for job in list(jobs.values()):
            if job.finished is not None and now - job.finished > KEEP_SECONDS:
                remove_job(job.id)


# ---- HTTP ----

class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    timeout = 60

    def allowed_origin(self):
        """None si la petición viene de otra web que no está en ORIGINS."""
        origin = self.headers.get('Origin')
        if not origin:
            return ''
        if origin in ORIGINS or urlsplit(origin).netloc == self.headers.get('Host'):
            return origin
        return None

    def start(self, status, headers):
        self.send_response(status)
        origin = self.allowed_origin()
        if origin:
            self.send_header('Access-Control-Allow-Origin', origin)
        self.send_header('Vary', 'Origin')
        self.send_header('X-Content-Type-Options', 'nosniff')
        for k, v in headers.items():
            self.send_header(k, v)
        self.end_headers()

    def json(self, status, data):
        body = json.dumps(data, ensure_ascii=False).encode()
        self.start(status, {'Content-Type': 'application/json; charset=utf-8',
                            'Content-Length': len(body), 'Cache-Control': 'no-store'})
        if self.command != 'HEAD':
            self.wfile.write(body)

    def send_path(self, path, headers):
        with open(path, 'rb') as f:
            kind = TYPES.get(path.suffix) or mimetypes.guess_type(path.name)[0] or 'application/octet-stream'
            self.start(200, {'Content-Type': kind, 'Content-Length': os.fstat(f.fileno()).st_size, **headers})
            if self.command != 'HEAD':
                shutil.copyfileobj(f, self.wfile)

    def do_GET(self):
        path = urlsplit(self.path).path.lstrip('/')
        if path == 'api/ping':
            return self.json(200, {'app': 'mp4-a-gif'})
        m = re.fullmatch(r'api/videos/([\w-]+)(/file)?', path)
        job = m and jobs.get(m[1])
        if job and not m[2]:
            return self.json(200, job.state)
        if job and job.state['status'] == 'ready':
            return self.send_path(job.file, {
                'Cache-Control': 'no-store',
                'Content-Disposition': "attachment; filename*=UTF-8''" + quote(f"{job.state['title']}{job.file.suffix}", safe='')})
        path = path or 'index.html'
        if path in STATIC:
            return self.send_path(ROOT / path, {'Cache-Control': 'no-cache'})
        self.json(404, {'error': 'No encontrado.'})

    do_HEAD = do_GET

    def do_OPTIONS(self):
        self.start(204 if self.allowed_origin() else 403, {
            'Access-Control-Allow-Methods': 'GET, POST, DELETE', 'Access-Control-Allow-Headers': 'Content-Type',
            'Access-Control-Max-Age': 600, 'Content-Length': 0})

    def do_POST(self):
        length = self.headers.get('Content-Length', '')
        if not length.isdecimal() or int(length) > 10000:
            self.close_connection = True
            return self.json(400, {'error': 'Petición no válida.'})
        body = self.rfile.read(int(length))
        if self.allowed_origin() is None:
            return self.json(403, {'error': 'Esta web no puede usar el servidor.'})
        path = urlsplit(self.path).path
        picked = re.fullmatch(r'/api/videos/([\w-]+)/pick', path)
        if picked:
            return self.pick(jobs.get(picked[1]), body)
        if path != '/api/videos':
            return self.json(404, {'error': 'No encontrado.'})
        try:
            url = json.loads(body)['url'].strip()
            parts = urlsplit(url)
            valid = parts.scheme in ('http', 'https') and parts.hostname and not re.search(r'\s', url)
        except (ValueError, KeyError, TypeError, AttributeError):
            valid = False
        if not valid:
            return self.json(400, {'error': 'Eso no parece un enlace. Tiene que empezar por http:// o https://.'})
        job = create_job(url)
        if not job:
            return self.json(429, {'error': BUSY})
        self.json(201, {'id': job.id})

    def pick(self, job, body):
        if not job:
            return self.json(404, {'error': 'El vídeo ya no está disponible. Vuelve a intentarlo.'})
        try:
            data = json.loads(body)
            item, height = int(data['item']), int(data['height'])
        except (ValueError, KeyError, TypeError):
            return self.json(400, {'error': 'Petición no válida.'})
        status = pick_video(job, item, height)
        self.json(status, {429: {'error': BUSY}, 400: {'error': 'Ese vídeo no se puede elegir.'}}.get(status, {}))

    def do_DELETE(self):
        if self.allowed_origin() is None:
            return self.json(403, {'error': 'Esta web no puede usar el servidor.'})
        m = re.fullmatch(r'/api/videos/([\w-]+)', self.path)
        found = m and remove_job(m[1])
        self.json(200 if found else 404, {})

    def log_message(self, *args):
        pass  # no se guardan los enlaces que pega cada persona


def main():
    if not shutil.which('ffmpeg'):
        print('Aviso: no se encuentra ffmpeg. Muchos vídeos no se podrán extraer sin él.', file=sys.stderr)
    threading.Thread(target=clean_forever, daemon=True).start()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f'MP4 a GIF en http://{"localhost" if HOST in ("127.0.0.1", "0.0.0.0") else HOST}:{PORT}', flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        for job_id in list(jobs):
            remove_job(job_id)


if __name__ == '__main__':
    if sys.argv[1:2] == ['--step']:
        run_step(sys.argv[2], json.load(sys.stdin))
    else:
        main()
