"""Single-user, loopback-only live ETL workbench. Python 3.11+."""
import argparse
from getpass import getpass
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import secrets
import shutil

from bridge import packet, send
from conversation import Conversation
from runtime import Runtime, entrypoint
from workspace import Workspace

ROOT = Path(__file__).resolve().parent
ASSETS = {'/': ('index.html', 'text/html'), '/ui.js': ('ui.js', 'text/javascript'),
          '/style.css': ('style.css', 'text/css')}


class Web(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def trusted(self):
        return self.headers.get('Host') == self.server.address

    def do_GET(self):
        if not self.trusted() or self.path not in ASSETS:
            return send(self, 404)
        name, mime = ASSETS[self.path]
        content = (ROOT / name).read_bytes()
        self.send_response(200)
        self.send_header('Content-Type', mime + '; charset=utf-8')
        self.send_header('Content-Length', str(len(content)))
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Referrer-Policy', 'no-referrer')
        self.send_header('Content-Security-Policy', "default-src 'self'; frame-ancestors 'none'; "
                            "base-uri 'none'; form-action 'none'; object-src 'none'")
        self.end_headers()
        self.wfile.write(content)

    def do_POST(self):
        if (not self.trusted() or self.headers.get('Origin') != 'http://' + self.server.address
                or not hmac.compare_digest(self.headers.get('X-Session', ''), self.server.key)):
            return send(self, 403)
        try:
            data = packet(self)
            if self.path == '/turn':
                self.server.chat.start(data)
            elif self.path != '/state':
                return send(self, 404)
            send(self, 200, self.server.chat.view())
        except (ValueError, TypeError, KeyError, AttributeError):
            send(self, 409)


def application(chat):
    server = ThreadingHTTPServer(('127.0.0.1', 0), Web)
    server.address = '127.0.0.1:' + str(server.server_port)
    server.key = secrets.token_urlsafe(32)
    server.chat = chat
    server.local_url = 'http://' + server.address + '/#' + server.key
    return server


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--base', required=True, help='Workspace HTTPS origin')
    parser.add_argument('--query', required=True)
    parser.add_argument('--service', required=True)
    parser.add_argument('--runtime', default='dsh')
    model = parser.add_mutually_exclusive_group()
    model.add_argument('--model-patch', type=Path)
    model.add_argument('--web-model', action='store_true', help='reuse compatible local Web model settings')
    parser.add_argument('--job', help='reopen a previously saved, unsubmitted local draft')
    parser.add_argument('--approval', help='check a matching existing local approval without submitting')
    parser.add_argument('--local', action='store_true', help='allow a local TLS test certificate')
    args = parser.parse_args()
    if args.approval and not args.job:
        parser.error('--approval 需要同时提供 --job')
    command = shutil.which(args.runtime)
    if not command:
        parser.error('请提供已安装的智能体程序路径')
    token = os.environ.pop('UQP_WORKSPACE_TOKEN', None) or getpass('Workspace 登录令牌（不回显） ')
    ws = Workspace(args.base, token, args.query, args.service, local=args.local)
    del token
    runtime = Runtime(entrypoint(command), args.model_patch.resolve() if args.model_patch else None,
                      web_model=args.web_model)
    chat = Conversation(runtime, ws)
    if args.job:
        chat.reopen(args.job, args.approval)
    with application(chat) as app:
        print('请在本机打开此临时地址。请勿转发。', app.local_url, flush=True)
        try:
            app.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            runtime.close()
