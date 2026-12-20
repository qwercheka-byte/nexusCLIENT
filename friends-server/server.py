#!/usr/bin/env python3
"""Nexus friends prototype. Bind locally behind an HTTPS reverse proxy; see README.md."""
import contextlib
import hashlib
import ipaddress
import json
import os
import re
import secrets
import sqlite3
import threading
import time
from collections import defaultdict, deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

DATA = Path(os.environ.get('NEXUS_FRIENDS_DATA', './friends-data')).resolve()
MAX_FILE = int(os.environ.get('NEXUS_MAX_FILE_BYTES', str(1024 * 1024 * 1024)))
MAX_STORAGE = int(os.environ.get('NEXUS_MAX_STORAGE_BYTES', str(10 * 1024 * 1024 * 1024)))
MAX_USER_STORAGE = int(os.environ.get('NEXUS_MAX_USER_STORAGE_BYTES', str(3 * 1024 * 1024 * 1024)))
MAX_AGE = int(os.environ.get('NEXUS_FILE_TTL_SECONDS', str(7 * 24 * 3600)))
MAX_USERS = int(os.environ.get('NEXUS_MAX_USERS', '10000'))
MAX_MESSAGES = int(os.environ.get('NEXUS_MAX_MESSAGES', '50000'))
MAX_FRIENDS = 200
MAX_PENDING = 50
TRUST_PROXY_IPS = frozenset(x.strip() for x in os.environ.get('NEXUS_TRUST_PROXY_IPS', '').split(',') if x.strip())
ID_RE = re.compile(r'NX-[A-F0-9]{12}\Z')
FILE_RE = re.compile(r'[a-f0-9]{32}\Z')
TOKEN_RE = re.compile(r'[A-Za-z0-9_-]{40,64}\Z')
UPLOAD_LOCK = threading.Lock()
RESERVED_TOTAL = 0
RESERVED_USERS = defaultdict(int)
RATE_LOCK = threading.Lock()
RATES = defaultdict(deque)


def init_storage():
    DATA.mkdir(parents=True, exist_ok=True, mode=0o700)
    (DATA / 'files').mkdir(exist_ok=True, mode=0o700)
    with db() as d:
        d.executescript('''
        PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY, name TEXT NOT NULL, token_hash TEXT UNIQUE NOT NULL);
        CREATE TABLE IF NOT EXISTS requests(sender TEXT NOT NULL, recipient TEXT NOT NULL, created INTEGER NOT NULL,
          PRIMARY KEY(sender,recipient));
        CREATE TABLE IF NOT EXISTS friends(a TEXT NOT NULL, b TEXT NOT NULL, PRIMARY KEY(a,b));
        CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL,
          recipient TEXT NOT NULL, text TEXT NOT NULL, created INTEGER NOT NULL, file_id TEXT, size INTEGER, sha256 TEXT);
        CREATE INDEX IF NOT EXISTS messages_pair ON messages(sender,recipient,id);
        ''')
    # Remove abandoned uploads and files that were never committed, only on startup.
    with db() as d:
        known = {r['file_id'] for r in d.execute('SELECT file_id FROM messages WHERE file_id IS NOT NULL')}
    for p in (DATA / 'files').iterdir():
        if p.name.endswith('.part') or (FILE_RE.fullmatch(p.name) and p.name not in known):
            with contextlib.suppress(OSError):
                p.unlink()


@contextlib.contextmanager
def db():
    d = sqlite3.connect(DATA / 'friends.sqlite3', timeout=15)
    d.row_factory = sqlite3.Row
    try:
        yield d
        d.commit()
    except Exception:
        d.rollback()
        raise
    finally:
        d.close()


def pair(a, b):
    return (a, b) if a < b else (b, a)


def clean_expired(d):
    cutoff = int(time.time()) - MAX_AGE
    rows = d.execute('SELECT file_id FROM messages WHERE file_id IS NOT NULL AND created < ?', (cutoff,)).fetchall()
    for row in rows:
        file_id = row['file_id']
        if not FILE_RE.fullmatch(file_id):
            continue
        try:
            (DATA / 'files' / file_id).unlink(missing_ok=True)
        except OSError:
            # A file may still be in use on Windows; retry on a later request.
            continue
        d.execute('UPDATE messages SET file_id=NULL WHERE file_id=?', (file_id,))


def rate(key, limit, period):
    now = time.monotonic()
    with RATE_LOCK:
        # Bound memory for a public service. For Internet deployments use reverse-proxy rate limits too.
        if len(RATES) >= 10000 and key not in RATES:
            for k, q in list(RATES.items()):
                if not q or now - q[-1] > 3600:
                    RATES.pop(k, None)
            if len(RATES) >= 10000:
                return False
        q = RATES[key]
        while q and now-q[0] >= period:
            q.popleft()
        if len(q) >= limit:
            return False
        q.append(now)
        return True


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    server_version = 'NexusFriends/1'
    sys_version = ''

    def setup(self):
        super().setup()
        self.connection.settimeout(45)

    def log_message(self, fmt, *args):
        # Never log Authorization headers, request bodies, names, or message contents.
        pass

    def reply(self, status, value):
        data = json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
        self.send_response(status)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self.close_connection = True
        self.send_header('X-Content-Type-Options', 'nosniff')
        self.end_headers()
        self.wfile.write(data)

    def error_json(self, status, code):
        # On errors close the connection: an unread request body must not become a new request.
        self.close_connection = True
        self.reply(status, {'error': code})

    def body_length(self, maximum):
        if self.headers.get('Transfer-Encoding') is not None:
            raise ValueError('transfer_encoding_not_supported')
        values = self.headers.get_all('Content-Length', [])
        if len(values) != 1 or not values[0].isdigit():
            raise ValueError('content_length_required')
        n = int(values[0])
        if n < 0 or n > maximum:
            raise OverflowError('too_large')
        return n

    def json_body(self):
        if self.headers.get_content_type() != 'application/json':
            raise ValueError('json_required')
        n = self.body_length(8192)
        raw = self.rfile.read(n)
        if len(raw) != n:
            raise ValueError('incomplete_body')
        try:
            obj = json.loads(raw)
        except (UnicodeError, ValueError, RecursionError):
            raise ValueError('invalid_json')
        if not isinstance(obj, dict):
            raise ValueError('invalid_json')
        return obj

    def client_ip(self):
        peer = self.client_address[0]
        # Trust only explicitly configured proxy addresses that overwrite X-Forwarded-For.
        if peer in TRUST_PROXY_IPS:
            forwarded = self.headers.get('X-Forwarded-For', '').split(',')[-1].strip()
            try:
                return str(ipaddress.ip_address(forwarded))
            except ValueError:
                pass
        return peer

    def authenticate(self, d):
        auth = self.headers.get('Authorization', '')
        if not auth.startswith('Bearer '):
            return None
        token = auth[7:]
        if not TOKEN_RE.fullmatch(token):
            return None
        digest = hashlib.sha256(token.encode('ascii')).hexdigest()
        row = d.execute('SELECT id,name FROM users WHERE token_hash=?', (digest,)).fetchone()
        return row

    @staticmethod
    def friend(d, a, b):
        return d.execute('SELECT 1 FROM friends WHERE a=? AND b=?', pair(a, b)).fetchone() is not None

    def dispatch(self):
        global RESERVED_TOTAL
        if not rate(('ip', self.client_ip()), 600, 60):
            self.error_json(429, 'rate_limited'); return
        parts = urlsplit(self.path)
        if parts.query or parts.fragment:
            raise ValueError('invalid_path')
        path = parts.path
        if self.command == 'GET' and path == '/health':
            self.reply(200, {'ok': True}); return
        if self.command == 'POST' and path == '/v1/register':
            # This is per peer. Configure proxy-level per-IP limits when deployed behind a reverse proxy.
            if not rate(('register', self.client_ip()), 10, 3600):
                self.error_json(429, 'rate_limited'); return
            name = self.json_body().get('name')
            if not isinstance(name, str) or not 1 <= len(name.strip()) <= 32 or any(ord(c) < 32 for c in name):
                raise ValueError('invalid_name')
            name = name.strip(); token = secrets.token_urlsafe(32)
            digest = hashlib.sha256(token.encode('ascii')).hexdigest()
            with db() as d:
                d.execute('BEGIN IMMEDIATE')
                if d.execute('SELECT COUNT(*) FROM users').fetchone()[0] >= MAX_USERS:
                    self.error_json(503, 'account_limit'); return
                for _ in range(10):
                    public_id = 'NX-' + secrets.token_hex(6).upper()
                    try:
                        d.execute('INSERT INTO users(id,name,token_hash) VALUES(?,?,?)', (public_id, name, digest)); break
                    except sqlite3.IntegrityError:
                        continue
                else:
                    raise RuntimeError('could not create account')
            self.reply(201, {'id': public_id, 'name': name, 'token': token}); return
        with db() as d:
            user = self.authenticate(d)
            if user is None:
                self.error_json(401, 'unauthorized'); return
            me = user['id']
            if not rate(('user', me), 240, 60):
                self.error_json(429, 'rate_limited'); return
            if self.command == 'GET' and path == '/v1/me':
                self.reply(200, {'id': me, 'name': user['name']}); return
            if self.command == 'GET' and path == '/v1/friends':
                friends = [dict(r) for r in d.execute('SELECT u.id,u.name FROM friends f JOIN users u ON u.id=CASE WHEN f.a=? THEN f.b ELSE f.a END WHERE f.a=? OR f.b=? ORDER BY u.name', (me,me,me))]
                incoming = [dict(r) for r in d.execute('SELECT u.id,u.name FROM requests r JOIN users u ON u.id=r.sender WHERE r.recipient=? ORDER BY r.created', (me,))]
                outgoing = [dict(r) for r in d.execute('SELECT u.id,u.name FROM requests r JOIN users u ON u.id=r.recipient WHERE r.sender=? ORDER BY r.created', (me,))]
                self.reply(200, {'friends': friends, 'incoming': incoming, 'outgoing': outgoing}); return
            if self.command == 'POST' and path == '/v1/requests':
                peer = self.json_body().get('id')
                if not isinstance(peer, str) or not ID_RE.fullmatch(peer) or peer == me:
                    raise ValueError('invalid_id')
                if not rate(('requests', me), 30, 3600):
                    self.error_json(429, 'rate_limited'); return
                d.execute('BEGIN IMMEDIATE')
                if d.execute('SELECT 1 FROM users WHERE id=?', (peer,)).fetchone() is None:
                    self.error_json(404, 'not_found'); return
                if self.friend(d, me, peer) or d.execute('SELECT 1 FROM requests WHERE (sender=? AND recipient=?) OR (sender=? AND recipient=?)', (me,peer,peer,me)).fetchone():
                    self.error_json(409, 'already_requested'); return
                if (d.execute('SELECT COUNT(*) FROM requests WHERE sender=?', (me,)).fetchone()[0] >= MAX_PENDING
                        or d.execute('SELECT COUNT(*) FROM requests WHERE recipient=?', (peer,)).fetchone()[0] >= MAX_PENDING):
                    self.error_json(429, 'request_limit'); return
                d.execute('INSERT INTO requests(sender,recipient,created) VALUES(?,?,?)', (me,peer,int(time.time())))
                d.commit()
                self.reply(201, {'ok': True}); return
            match = re.fullmatch(r'/v1/requests/(NX-[A-F0-9]{12})/cancel', path)
            if self.command == 'POST' and match:
                peer = match.group(1); self.json_body()
                if not d.execute('DELETE FROM requests WHERE sender=? AND recipient=?', (me,peer)).rowcount:
                    self.error_json(404, 'request_not_found'); return
                d.commit(); self.reply(200, {'ok': True}); return
            match = re.fullmatch(r'/v1/requests/(NX-[A-F0-9]{12})/decline', path)
            if self.command == 'POST' and match:
                peer = match.group(1); self.json_body()
                if not d.execute('DELETE FROM requests WHERE sender=? AND recipient=?', (peer,me)).rowcount:
                    self.error_json(404, 'request_not_found'); return
                d.commit(); self.reply(200, {'ok': True}); return
            match = re.fullmatch(r'/v1/friends/(NX-[A-F0-9]{12})/remove', path)
            if self.command == 'POST' and match:
                peer = match.group(1); self.json_body()
                with UPLOAD_LOCK:
                    if not d.execute('DELETE FROM friends WHERE a=? AND b=?', pair(me,peer)).rowcount:
                        self.error_json(404, 'not_friends'); return
                    d.commit()
                self.reply(200, {'ok': True}); return
            match = re.fullmatch(r'/v1/requests/(NX-[A-F0-9]{12})/accept', path)
            if self.command == 'POST' and match:
                peer = match.group(1); self.json_body()
                # Atomic acceptance: only the recipient of an outstanding request can accept it.
                d.execute('BEGIN IMMEDIATE')
                for person in (me, peer):
                    if d.execute('SELECT COUNT(*) FROM friends WHERE a=? OR b=?', (person,person)).fetchone()[0] >= MAX_FRIENDS:
                        self.error_json(429, 'friend_limit'); return
                deleted = d.execute('DELETE FROM requests WHERE sender=? AND recipient=?', (peer,me)).rowcount
                if not deleted:
                    self.error_json(404, 'request_not_found'); return
                d.execute('INSERT OR IGNORE INTO friends(a,b) VALUES(?,?)', pair(me,peer))
                d.commit()
                self.reply(200, {'ok': True}); return
            match = re.fullmatch(r'/v1/messages/(NX-[A-F0-9]{12})', path)
            if match:
                peer = match.group(1)
                if not self.friend(d, me, peer):
                    self.error_json(403, 'not_friends'); return
                if self.command == 'GET':
                    with UPLOAD_LOCK:
                        clean_expired(d)
                        d.commit()
                        rows = d.execute('SELECT id,sender,recipient,text,created,file_id,size,sha256 FROM messages WHERE (sender=? AND recipient=?) OR (sender=? AND recipient=?) ORDER BY id DESC LIMIT 100', (me,peer,peer,me)).fetchall()
                        result = [dict(r) for r in reversed(rows)]
                    self.reply(200, {'messages': result}); return
                if self.command == 'POST':
                    text = self.json_body().get('text')
                    if not isinstance(text, str) or not text.strip() or len(text) > 4000 or '\x00' in text:
                        raise ValueError('invalid_message')
                    with UPLOAD_LOCK:
                        if not self.friend(d, me, peer):
                            self.error_json(403, 'not_friends'); return
                        if d.execute('SELECT COUNT(*) FROM messages').fetchone()[0] >= MAX_MESSAGES:
                            self.error_json(503, 'message_limit'); return
                        d.execute('INSERT INTO messages(sender,recipient,text,created) VALUES(?,?,?,?)', (me,peer,text,int(time.time())))
                        d.commit()
                    self.reply(201, {'ok': True}); return
            match = re.fullmatch(r'/v1/files/(NX-[A-F0-9]{12})', path)
            if self.command == 'POST' and match:
                peer = match.group(1)
                if not self.friend(d, me, peer):
                    self.error_json(403, 'not_friends'); return
                if self.headers.get_content_type() != 'application/zip':
                    raise ValueError('zip_required')
                length = self.body_length(MAX_FILE)
                if length < 4:
                    raise ValueError('zip_required')
                with UPLOAD_LOCK:
                    clean_expired(d); d.commit()
                    total = d.execute('SELECT COALESCE(SUM(size),0) FROM messages WHERE file_id IS NOT NULL').fetchone()[0]
                    own = d.execute('SELECT COALESCE(SUM(size),0) FROM messages WHERE file_id IS NOT NULL AND sender=?', (me,)).fetchone()[0]
                    if total+RESERVED_TOTAL+length > MAX_STORAGE or own+RESERVED_USERS[me]+length > MAX_USER_STORAGE:
                        self.error_json(413, 'storage_limit'); return
                    if d.execute('SELECT COUNT(*) FROM messages').fetchone()[0] >= MAX_MESSAGES:
                        self.error_json(503, 'message_limit'); return
                    RESERVED_TOTAL += length; RESERVED_USERS[me] += length
                file_id = secrets.token_hex(16); tmp = DATA / 'files' / (file_id + '.part'); target = DATA / 'files' / file_id
                digest = hashlib.sha256(); remaining = length
                try:
                    with tmp.open('xb') as out:
                        signature = self.rfile.read(4); remaining -= len(signature)
                        if signature not in (b'PK\x03\x04', b'PK\x05\x06'):
                            raise ValueError('zip_required')
                        out.write(signature); digest.update(signature)
                        deadline = time.monotonic() + 1800
                        while remaining:
                            if time.monotonic() > deadline:
                                raise ValueError('upload_timeout')
                            chunk = self.rfile.read(min(65536, remaining))
                            if not chunk:
                                raise ValueError('incomplete_body')
                            out.write(chunk); digest.update(chunk); remaining -= len(chunk)
                    # Hard-link to a unique destination; unlike replace, this never overwrites a file.
                    os.link(tmp, target)
                    try:
                        with UPLOAD_LOCK:
                            if not self.friend(d, me, peer):
                                raise ValueError('not_friends')
                            if d.execute('SELECT COUNT(*) FROM messages').fetchone()[0] >= MAX_MESSAGES:
                                raise OverflowError('message_limit')
                            d.execute('INSERT INTO messages(sender,recipient,text,created,file_id,size,sha256) VALUES(?,?,?,?,?,?,?)', (me,peer,'',int(time.time()),file_id,length,digest.hexdigest()))
                            d.commit()
                    except Exception:
                        target.unlink(missing_ok=True); raise
                finally:
                    tmp.unlink(missing_ok=True)
                    with UPLOAD_LOCK:
                        RESERVED_TOTAL -= length; RESERVED_USERS[me] -= length
                        if RESERVED_USERS[me] == 0:
                            RESERVED_USERS.pop(me, None)
                self.reply(201, {'ok': True}); return
            match = re.fullmatch(r'/v1/download/([a-f0-9]{32})', path)
            if self.command == 'GET' and match:
                file_id = match.group(1)
                with UPLOAD_LOCK:
                    clean_expired(d); d.commit()
                    row = d.execute('SELECT sender,recipient,size,sha256 FROM messages WHERE file_id=?', (file_id,)).fetchone()
                    if row is None or me not in (row['sender'], row['recipient']) or not self.friend(d, row['sender'], row['recipient']):
                        self.error_json(404, 'not_found'); return
                    file = DATA / 'files' / file_id
                    try:
                        stream = file.open('rb')
                    except FileNotFoundError:
                        self.error_json(404, 'not_found'); return
                with stream:
                    self.send_response(200); self.send_header('Content-Type', 'application/zip')
                    self.send_header('Content-Length', str(row['size'])); self.send_header('Cache-Control', 'no-store')
                    self.send_header('Connection', 'close'); self.close_connection = True
                    self.send_header('X-Content-Type-Options', 'nosniff'); self.end_headers()
                    while chunk := stream.read(65536):
                        self.wfile.write(chunk)
                return
        self.error_json(404, 'not_found')

    def handle_request(self):
        try:
            self.dispatch()
        except OverflowError:
            self.error_json(413, 'too_large')
        except ValueError as e:
            self.error_json(400, str(e))
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except Exception:
            self.error_json(500, 'server_error')

    do_GET = handle_request
    do_POST = handle_request


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, *args, **kwargs):
        self.slots = threading.BoundedSemaphore(64)
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


@contextlib.contextmanager
def exclusive_data_dir():
    DATA.mkdir(parents=True, exist_ok=True, mode=0o700)
    with (DATA / '.lock').open('a+b') as lock:
        lock.seek(0); lock.write(b'0'); lock.flush(); lock.seek(0)
        if os.name == 'nt':
            import msvcrt
            try:
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError as e:
                raise RuntimeError('Another server already uses this data directory') from e
        else:
            import fcntl
            try:
                fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError as e:
                raise RuntimeError('Another server already uses this data directory') from e
        try:
            yield
        finally:
            if os.name == 'nt':
                lock.seek(0); msvcrt.locking(lock.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(lock.fileno(), fcntl.LOCK_UN)


def main():
    os.umask(0o077)
    with exclusive_data_dir():
        init_storage()
        host = os.environ.get('NEXUS_BIND', '127.0.0.1')
        port = int(os.environ.get('PORT', '8765'))
        print(f'Nexus friends listening on {host}:{port}; use an HTTPS reverse proxy for remote access', flush=True)
        Server((host,port),Handler).serve_forever()


if __name__ == '__main__':
    main()
