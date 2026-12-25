"""A minimal WebSocket client (RFC 6455), standard library only: text frames in and out, ping/pong, close.

Enough for Segno's `GET /api/v1/events`. No extensions, no compression; frames from the server are unmasked, ours are
masked as the RFC requires.
"""
import base64
import hashlib
import os
import socket
import ssl
import struct
import urllib.parse

_GUID = b'258EAFA5-E914-47DA-95CA-C5AB0DC85B11'


class WebSocketClosed(Exception):
    pass


class WebSocket:
    def __init__(self, url, headers=None, timeout=10.0):
        u = urllib.parse.urlsplit(url)
        secure = u.scheme in ('wss', 'https')
        port = u.port or (443 if secure else 80)
        sock = socket.create_connection((u.hostname, port), timeout=timeout)
        if secure:
            sock = ssl.create_default_context().wrap_socket(sock, server_hostname=u.hostname)
        self.sock = sock
        self._buf = b''
        key = base64.b64encode(os.urandom(16)).decode()
        path = (u.path or '/') + (f'?{u.query}' if u.query else '')
        lines = [f'GET {path} HTTP/1.1', f'Host: {u.hostname}:{port}', 'Upgrade: websocket', 'Connection: Upgrade',
                 f'Sec-WebSocket-Key: {key}', 'Sec-WebSocket-Version: 13']
        lines += [f'{k}: {v}' for k, v in (headers or {}).items()]
        sock.sendall(('\r\n'.join(lines) + '\r\n\r\n').encode())
        head = self._read_until(b'\r\n\r\n').decode('latin-1')
        status = head.split('\r\n', 1)[0]
        if ' 101 ' not in status + ' ':
            sock.close()
            raise WebSocketClosed(f'handshake refused: {status}')
        accept = base64.b64encode(hashlib.sha1(key.encode() + _GUID).digest()).decode()
        if accept.lower() not in head.lower():
            sock.close()
            raise WebSocketClosed('handshake: bad Sec-WebSocket-Accept')

    def _read_until(self, marker):
        while marker not in self._buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise WebSocketClosed('closed during handshake')
            self._buf += chunk
        head, self._buf = self._buf.split(marker, 1)
        return head

    def _read(self, n):
        while len(self._buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise WebSocketClosed('connection closed')
            self._buf += chunk
        out, self._buf = self._buf[:n], self._buf[n:]
        return out

    def _send(self, opcode, payload=b''):
        head = bytes([0x80 | opcode])
        n = len(payload)
        if n < 126:
            head += bytes([0x80 | n])
        elif n < 65536:
            head += bytes([0x80 | 126]) + struct.pack('!H', n)
        else:
            head += bytes([0x80 | 127]) + struct.pack('!Q', n)
        mask = os.urandom(4)
        self.sock.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))

    def send_text(self, text):
        self._send(0x1, text.encode())

    def recv(self, timeout=None):
        """The next text message (str). Answers pings; raises WebSocketClosed on close, socket.timeout on [timeout]."""
        self.sock.settimeout(timeout)
        parts = []
        while True:
            b0, b1 = self._read(2)
            fin, opcode, n = b0 & 0x80, b0 & 0x0F, b1 & 0x7F
            if n == 126:
                n = struct.unpack('!H', self._read(2))[0]
            elif n == 127:
                n = struct.unpack('!Q', self._read(8))[0]
            mask = self._read(4) if b1 & 0x80 else None
            payload = self._read(n)
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 0x9:
                self._send(0xA, payload)
            elif opcode == 0xA:
                pass
            elif opcode == 0x8:
                try:
                    self._send(0x8, payload[:2])
                except OSError:
                    pass
                raise WebSocketClosed(f'closed by server {struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else ""}'.strip())
            else:
                parts.append(payload)
                if fin:
                    return b''.join(parts).decode('utf-8', 'replace')

    def ping(self):
        self._send(0x9, b'p')

    def close(self, code=1000):
        try:
            self._send(0x8, struct.pack('!H', code))
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    def abort(self):
        """Drop the TCP connection without a close frame (a device that vanished)."""
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
