"""Local Streamable HTTP endpoint for a single authorized agent turn."""
import hmac
import json
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def send(handler, status, body=None, content_type='application/json; charset=utf-8'):
    raw = (json.dumps(body, ensure_ascii=False).encode() if body is not None else b'')
    handler.send_response(status)
    handler.send_header('Content-Type', content_type)
    handler.send_header('Cache-Control', 'no-store')
    handler.send_header('X-Content-Type-Options', 'nosniff')
    handler.send_header('Content-Length', str(len(raw)))
    handler.end_headers()
    handler.wfile.write(raw)


def packet(handler):
    length = int(handler.headers.get('Content-Length', '0'))
    if not 0 < length <= 32768 or handler.headers.get_content_type() != 'application/json':
        raise ValueError()
    body = json.loads(handler.rfile.read(length))
    if not isinstance(body, dict):
        raise ValueError()
    return body


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(10)

    def log_message(self, *args):
        pass

    def do_GET(self):
        send(self, 405)

    def do_POST(self):
        if (self.path != '/mcp' or self.headers.get('Origin')
                or self.headers.get('Host') != '127.0.0.1:' + str(self.server.server_port)
                or not hmac.compare_digest(self.headers.get('Authorization', ''), self.server.authorization)):
            return send(self, 403)
        try:
            msg = packet(self)
            method = msg['method']
            if 'id' not in msg:
                return send(self, 202)
            envelope = {'jsonrpc': '2.0', 'id': msg['id']}
            if method == 'initialize':
                result = {'protocolVersion': '2025-06-18', 'capabilities': {'tools': {}},
                          'serverInfo': {'name': 'uqp-workspace', 'version': '1.0'}}
            elif method == 'tools/list':
                result = {'tools': [self.server.tool]}
            elif method == 'ping':
                result = {}
            elif method == 'tools/call':
                params = msg['params']
                if params['name'] != self.server.tool['name']:
                    return send(self, 403)
                with self.server.lock:
                    if self.server.used:
                        raise ValueError()
                    args = params.get('arguments', {})
                    if not isinstance(args, dict):
                        raise ValueError()
                    self.server.used = True
                    data = self.server.execute(args)
                result = {'content': [{'type': 'text', 'text': json.dumps(data, ensure_ascii=False)}]}
            else:
                return send(self, 200, {**envelope, 'error': {'code': -32601, 'message': 'Method not found'}})
            send(self, 200, {**envelope, 'result': result})
        except Exception:
            send(self, 400)


def run_tool(runtime, prompt, tool, execute, publish):
    ticket = secrets.token_urlsafe(32)
    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        # Wait for a dispatched call even if the agent exits or times out first.
        server.daemon_threads = False
        server.tool = tool
        server.execute = execute
        server.lock = threading.Lock()
        server.used = False
        server.authorization = 'Bearer ' + ticket
        thread = threading.Thread(target=server.serve_forever, args=(0.07,), daemon=True)
        thread.start()
        try:
            url = 'http://127.0.0.1:%s/mcp' % server.server_port
            return runtime.turn(prompt, url, ticket, publish)
        finally:
            server.shutdown()
            thread.join()
