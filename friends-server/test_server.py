import hashlib
import http.client
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

import server


class FriendsServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        server.DATA = Path(cls.temp.name)
        server.MAX_FILE = 1024 * 1024
        server.MAX_STORAGE = 2 * 1024 * 1024
        server.MAX_USER_STORAGE = 1024 * 1024
        server.init_storage()
        cls.httpd = server.Server(('127.0.0.1', 0), server.Handler)
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown(); cls.httpd.server_close(); cls.thread.join(); cls.temp.cleanup()

    def call(self, method, path, body=None, token=None, binary=False):
        conn = http.client.HTTPConnection('127.0.0.1', self.port, timeout=5)
        headers = {}
        if token: headers['Authorization'] = 'Bearer ' + token
        if body is not None:
            if binary: headers['Content-Type'] = 'application/zip'
            else: headers['Content-Type'] = 'application/json'; body = json.dumps(body).encode()
        conn.request(method, path, body=body, headers=headers)
        res = conn.getresponse(); raw = res.read(); status = res.status; conn.close()
        return status, (raw if res.getheader('Content-Type') == 'application/zip' else json.loads(raw))

    @unittest.skipUnless(os.environ.get('NEXUS_JAVA') and os.environ.get('NEXUS_FRIENDS_TEST_CLASSPATH'), 'Java integration classpath not supplied')
    def test_java_client(self):
        result = subprocess.run([os.environ['NEXUS_JAVA'], '-cp', os.environ['NEXUS_FRIENDS_TEST_CLASSPATH'],
                                 'dev.nexus.launcher.friends.FriendsClientIntegrationTest',
                                 f'http://127.0.0.1:{self.port}'], capture_output=True, text=True, timeout=90)
        self.assertEqual(result.returncode, 0, result.stdout + '\n' + result.stderr)
        self.assertIn('Java friends client integration passed', result.stdout)

    def test_end_to_end(self):
        alice = self.call('POST', '/v1/register', {'name': 'Alice'})[1]
        bob = self.call('POST', '/v1/register', {'name': 'Bob'})[1]
        eve = self.call('POST', '/v1/register', {'name': 'Eve'})[1]
        a, b, e = alice['token'], bob['token'], eve['token']
        ai, bi, ei = alice['id'], bob['id'], eve['id']
        self.assertNotEqual(ai,bi)
        self.assertEqual(self.call('GET', '/v1/me')[0], 401)
        self.assertEqual(self.call('GET', '/v1/me', token='bad')[0], 401)
        self.assertEqual(self.call('POST', '/v1/messages/'+bi, {'text':'private'}, a)[0], 403)
        self.assertEqual(self.call('POST', '/v1/requests', {'id':bi}, a)[0], 201)
        self.assertEqual(self.call('POST', '/v1/requests/'+ai+'/accept', {}, e)[0], 404)
        self.assertEqual(self.call('GET', '/v1/friends', token=b)[1]['incoming'][0]['id'], ai)
        self.assertEqual(self.call('POST', '/v1/requests/'+ai+'/accept', {}, b)[0], 200)
        self.assertEqual(self.call('GET', '/v1/friends', token=a)[1]['friends'][0]['id'], bi)
        self.assertEqual(self.call('POST', '/v1/messages/'+bi, {'text':'Привет'}, a)[0], 201)
        self.assertEqual(self.call('GET', '/v1/messages/'+ai, token=b)[1]['messages'][-1]['text'], 'Привет')
        self.assertEqual(self.call('GET', '/v1/messages/'+ai, token=e)[0], 403)
        data = b'PK\x03\x04some zip content'
        self.assertEqual(self.call('POST', '/v1/files/'+bi, data, a, True)[0], 201)
        msg = self.call('GET', '/v1/messages/'+ai, token=b)[1]['messages'][-1]
        self.assertEqual(msg['sha256'], hashlib.sha256(data).hexdigest())
        self.assertEqual(self.call('GET', '/v1/download/'+msg['file_id'], token=e)[0], 404)
        self.assertEqual(self.call('GET', '/v1/download/'+msg['file_id'], token=b), (200,data))
        self.assertEqual(self.call('POST', '/v1/files/'+bi, b'not a zip', a, True)[0], 400)
        self.assertEqual(self.call('POST', '/v1/files/'+bi, b'PK\x03\x04'+bytes(1024*1024), a, True)[0], 413)
        self.assertEqual(list((server.DATA/'files').glob('*.part')), [])
        self.assertEqual(self.call('GET','/v1/download/../../etc/passwd',token=b)[0],404)
        with server.db() as d:
            d.execute('UPDATE messages SET created=0 WHERE file_id=?', (msg['file_id'],))
        self.assertEqual(self.call('GET', '/v1/download/'+msg['file_id'], token=b)[0], 404)
        self.assertFalse((server.DATA/'files'/msg['file_id']).exists())
        self.assertNotIn(a, (server.DATA/'friends.sqlite3').read_bytes().decode('latin1'))
        self.assertEqual(self.call('POST', '/v1/files/'+bi, data, a, True)[0], 201)
        other_file = self.call('GET', '/v1/messages/'+ai, token=b)[1]['messages'][-1]['file_id']
        self.assertEqual(self.call('POST', '/v1/friends/'+bi+'/remove', {}, a)[0], 200)
        self.assertEqual(self.call('GET', '/v1/download/'+other_file, token=b)[0], 404)
        self.assertEqual(self.call('POST', '/v1/messages/'+bi, {'text':'after removal'}, a)[0], 403)
        self.assertEqual(self.call('POST', '/v1/requests', {'id':ei}, a)[0], 201)
        self.assertEqual(self.call('POST', '/v1/requests/'+ai+'/decline', {}, e)[0], 200)
        self.assertEqual(self.call('GET', '/v1/friends', token=e)[1]['incoming'], [])
        self.assertEqual(self.call('POST', '/v1/requests', {'id':ei}, a)[0], 201)
        self.assertEqual(self.call('POST', '/v1/requests/'+ei+'/cancel', {}, a)[0], 200)
        self.assertEqual(self.call('GET', '/v1/friends', token=e)[1]['incoming'], [])
        self.assertEqual(server.RESERVED_TOTAL, 0)


if __name__ == '__main__':
    unittest.main()
