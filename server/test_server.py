"""Pruebas del servidor de enlaces, sin salir a internet: python -m unittest discover server"""
import functools
import http.server
import json
import os
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

import server


def serve(handler):
    s = http.server.ThreadingHTTPServer(('127.0.0.1', 0), handler)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    return s, f'http://127.0.0.1:{s.server_port}'


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        web = Path(cls.tmp.name)
        source = ['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc=s=320x180:r=25:d=2',
                  '-f', 'lavfi', '-i', 'sine=d=2', '-shortest', '-pix_fmt', 'yuv420p', '-c:a', 'aac']
        subprocess.run([*source, str(web / 'clip.mp4')], check=True)
        subprocess.run([*source, '-hls_time', '1', '-hls_list_size', '0', str(web / 'list.m3u8')], check=True)
        (web / 'page.html').write_text('<title>Mi vídeo</title><video><source src="clip.mp4" type="video/mp4"></video>', encoding='utf-8')
        (web / 'hls.html').write_text('<title>HLS</title><video src="list.m3u8" type="application/x-mpegURL"></video>', encoding='utf-8')
        (web / 'master.m3u8').write_text(
            '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=320x180,CODECS="avc1.64000d,mp4a.40.2"\nlist.m3u8\n'
            '#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.64001e,mp4a.40.2"\nbig.m3u8\n')
        subprocess.run([*source, '-s', '640x360', '-hls_list_size', '0', str(web / 'big.m3u8')], check=True)
        (web / 'several.html').write_text(
            '<title>Varios</title><video src="ad.mp4"></video><video src="master.m3u8" type="application/x-mpegURL"></video>', encoding='utf-8')
        (web / 'empty.html').write_text('<title>Nada</title><p>Sin vídeo</p>', encoding='utf-8')
        cls.site, cls.web = serve(functools.partial(Quiet, directory=str(web)))
        cls.app, cls.api = serve(server.Handler)

    @classmethod
    def tearDownClass(cls):
        cls.site.shutdown()
        cls.app.shutdown()
        cls.tmp.cleanup()

    def request(self, path, method='GET', data=None, origin=None):
        body = None if data is None else json.dumps(data).encode()
        req = urllib.request.Request(self.api + path, body, {'Origin': origin} if origin else {}, method=method)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(req) as r:
                return r.status, r.headers, r.read()
        except urllib.error.HTTPError as e:
            with e:
                return e.code, e.headers, e.read()

    def extract(self, url, private='1', item=0, height=0):
        env = {'ALLOW_PRIVATE': private, 'NO_PROXY': '*', 'no_proxy': '*'}
        with mock.patch.dict(os.environ, env):
            status, _, body = self.request('/api/videos', 'POST', {'url': url})
            self.assertEqual(status, 201)
            path = '/api/videos/' + json.loads(body)['id']
            self.addCleanup(self.request, path, 'DELETE')
            state = self.wait(path)
            if state['status'] != 'choose':
                return path, state
            self.videos = state['videos']
            self.assertEqual(self.request(path + '/pick', 'POST', {'item': item, 'height': height})[0], 200)
            return path, self.wait(path)

    def wait(self, path):
        for _ in range(300):
            state = json.loads(self.request(path)[2])
            if state['status'] != 'working':
                return state
            time.sleep(0.2)
        self.fail('la extracción no termina')

    def test_page_with_video(self):
        path, state = self.extract(self.web + '/page.html')
        self.assertEqual((state['status'], state['ext']), ('ready', 'mp4'))
        self.assertTrue(state['title'].startswith('Mi vídeo'))
        status, headers, body = self.request(path + '/file')
        self.assertEqual((status, headers['Content-Type'], body[4:8]), (200, 'video/mp4', b'ftyp'))
        folder = server.jobs[path.split('/')[-1]].folder
        self.assertEqual(self.request(path, 'DELETE')[0], 200)
        self.assertFalse(folder.exists())
        self.assertEqual(self.request(path)[0], 404)

    def test_hls(self):
        path, state = self.extract(self.web + '/hls.html')
        self.assertEqual((state['status'], state.get('ext')), ('ready', 'mp4'), state)
        self.assertEqual(self.request(path + '/file')[2][4:8], b'ftyp')

    def test_choose_video_and_resolution(self):
        for height in (180, 360):
            path, state = self.extract(self.web + '/several.html', item=1, height=height)
            self.assertEqual(state['status'], 'ready', state)
            self.assertEqual([v['heights'] for v in self.videos], [[], [360, 180]])
            self.assertEqual(self.videos[0]['preview'], self.web + '/ad.mp4')
            with tempfile.NamedTemporaryFile(suffix='.mp4') as f:
                f.write(self.request(path + '/file')[2])
                f.flush()
                out = subprocess.check_output(['ffprobe', '-v', 'error', '-select_streams', 'v', '-show_entries',
                                               'stream=height', '-of', 'csv=p=0', f.name], text=True)
            self.assertEqual(int(out.strip().strip(',')), height)
            self.assertEqual(self.request(path + '/pick', 'POST', {'item': 0, 'height': 0})[0], 400)

    def test_page_without_video(self):
        _, state = self.extract(self.web + '/empty.html')
        self.assertEqual(state, {'status': 'error', 'error': 'No se ha encontrado ningún vídeo en ese enlace.'})

    def test_private_network_is_blocked(self):
        _, state = self.extract(self.web + '/clip.mp4', private='0')
        self.assertEqual(state, {'status': 'error', 'error': 'No se ha podido conectar con esa web.'})

    def test_public_addresses(self):
        for ip in ('127.0.0.1', '10.0.0.1', '169.254.169.254', '::1', '::ffff:127.0.0.1', 'fe80::1%eth0', '224.0.0.1'):
            self.assertFalse(server.is_public(ip), ip)
        self.assertTrue(server.is_public('93.184.216.34'))

    def test_invalid_links(self):
        for data in ({'url': 'file:///etc/passwd'}, {'url': '--exec=x'}, {'url': 'https://a b.c'}, {'url': 5}, {}, []):
            self.assertEqual(self.request('/api/videos', 'POST', data)[0], 400, data)

    def test_origins(self):
        self.assertEqual(self.request('/api/videos', 'POST', {'url': 'https://a.b'}, 'https://otra.example')[0], 403)
        headers = self.request('/api/ping', origin='https://mr-santazos.github.io')[1]
        self.assertEqual(headers['Access-Control-Allow-Origin'], 'https://mr-santazos.github.io')

    def test_static_files(self):
        self.assertIn(b'MP4 a GIF', self.request('/')[2])
        for path in ('/server/server.py', '/../server/server.py', '/.git/config', '/README.md'):
            self.assertEqual(self.request(path)[0], 404, path)

    def test_busy(self):
        with mock.patch.object(server, 'MAX_JOBS', 0):
            self.assertEqual(self.request('/api/videos', 'POST', {'url': 'https://a.b'})[0], 429)


if __name__ == '__main__':
    unittest.main()
