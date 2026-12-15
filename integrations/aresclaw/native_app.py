"""Launch the installed Web client with a process-local plugin and no separate UI."""
import argparse
from contextlib import contextmanager
from getpass import getpass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
import threading
import webbrowser

from native_review import Review
from runtime import entrypoint, overlay, web_overlay
from workspace import Workspace, WorkspaceError, configured_space

PLUGIN = Path(__file__).resolve().parent / "native" / "host.mjs"


@contextmanager
def bridge(review):
    """Private host-to-Python IPC. No browser endpoints or CORS."""
    key = secrets.token_urlsafe(40)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            if (self.path != "/review" or self.headers.get("Origin") is not None
                    or self.headers.get("Host") != self.server.url
                    or self.headers.get("Content-Type") != "application/json"
                    or not secrets.compare_digest(self.headers.get("Authorization", "").encode(), b"Bearer " + key.encode())):
                self.send_error(403)
                return
            try:
                n = int(self.headers["Content-Length"])
                if not 0 < n <= 16384:
                    raise ValueError()
                msg = json.loads(self.rfile.read(n))
                if msg["action"] != "ask" and n > 4096:
                    raise ValueError()
                result = review.handle(msg["session"], msg["action"], msg["body"])
            except WorkspaceError as exc:
                result = {"error": str(exc)}
            except Exception:
                result = {"error": "参数或响应异常，请在 Workspace 核对。不要重试写入。"}
            data = json.dumps(result, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.url = "127.0.0.1:" + str(server.server_port)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            pipe = {"UQP_NATIVE_URL": "http://" + server.url + "/review", "UQP_NATIVE_KEY": key}
            if review.questions:
                pipe["UQP_NATIVE_ASK"] = "1"
                if review.questions.can_save:
                    pipe["UQP_ASK_SAVE_QUERY"] = "1"
            if review.ask_only:
                pipe["UQP_NATIVE_ASK_ONLY"] = "1"
            yield pipe
        finally:
            server.shutdown()
            thread.join()


def launch_config(folder, cwd, pipe, port, executable):
    cmd = entrypoint(executable)
    if "--expose-internals" not in cmd:
        raise ValueError("需要已配置 Web 会话的 Windows 桌面运行时")
    patch = Path(folder) / "native.yml"
    disabled = json.loads(overlay("", ""))[:-1]
    plugin = {"id": "uqp-aresclaw", "name": PLUGIN.as_uri()}
    display = {"id": "ui-chat", "config": {"transcriptView": "compact", "performanceUsage": "compact"}}
    # The external model is already configured. Do not invite API-key entry in an ephemeral profile.
    models = {"id": "ui-settings-models", "config": {"credentialOnboarding": False}}
    # Let the installed credential provider resolve the model's named reference itself.
    # Do not copy credentials, profile storage or conversations into this temporary home.
    credentials = {"id": "credentials", "config": {
        "dshHome": str(Path(os.environ.get("DSH_HOME", Path.home() / ".dsh")).resolve()), "watch": False}}
    patch.write_text(json.dumps([*disabled, display, models, credentials, {"insert": [plugin]}]), encoding="utf-8")
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("UQP_", "BD_CLI_"))}
    # Use only the model configuration rows, without importing any personal sessions.
    profile = Path(folder) / "profile"
    web = profile / "profiles" / "web"
    web.mkdir(parents=True, exist_ok=True)
    web_overlay(folder).replace(web / "cordis.patch.yml")
    env.update(pipe, UQP_NATIVE_CWD=str(cwd), ELECTRON_RUN_AS_NODE="1", DSH_HOME=str(profile))
    return cmd + ["web", "--patch", str(patch), "--host", "127.0.0.1", "--port", str(port), "--no-open"], env


def serve(review, directory, port=29759, executable=None):
    cwd = Path(directory).resolve(strict=True)
    if not cwd.is_dir() or not 1024 <= port <= 65535:
        raise ValueError("请指定独立的工作区目录和有效端口")
    executable = executable or shutil.which("dsh.cmd")
    if not executable:
        raise ValueError("没有找到本机智能体的命令行入口")
    with tempfile.TemporaryDirectory() as folder, bridge(review) as pipe:
        cmd, env = launch_config(folder, cwd, pipe, port, executable)
        with subprocess.Popen(cmd, env=env, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              creationflags=subprocess.CREATE_NO_WINDOW) as proc:
            opened = False
            try:
                for raw in proc.stdout:
                    match = re.search(rf"http://127\.0\.0\.1:{port}/[^\s]*", raw.decode("utf8", "ignore"))
                    if match and not opened:
                        opened = True
                        print(f"请新建会话，选择工作区 {cwd.name}。按 Ctrl+C 退出。")
                        webbrowser.open(match[0])
                if not opened or proc.wait() != 0:
                    raise WorkspaceError("原生宿主未启动，请确认端口、运行时和模型配置")
            finally:
                if proc.poll() is None:
                    proc.terminate()


def open_review(args):
    ask_only = args.query is None and args.service is None
    if ask_only:
        if not configured_space() or args.job is not None or args.approval is not None:
            raise WorkspaceError("单独问数需将 UQP_GENIE_SPACE_ID 设为专家 ID，且不能指定作业或审批")
    elif not args.query or not args.service:
        raise WorkspaceError("ETL 模式请同时提供 --query 和 --service")
    ws = Workspace(args.base, getpass("Workspace 登录令牌 "), args.query or "", args.service or "",
                   local=True, ask_only=ask_only, native_reports=not ask_only)
    return Review(ws, args.job, args.approval)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for param in ("base", "directory"):
        parser.add_argument("--" + param, required=True)
    parser.add_argument("--query")
    parser.add_argument("--service")
    parser.add_argument("--job")
    parser.add_argument("--approval")
    parser.add_argument("--port", type=int, default=29759)
    args = parser.parse_args()
    try:
        serve(open_review(args), args.directory, args.port)
    except KeyboardInterrupt:
        pass
    except (WorkspaceError, ValueError) as err:
        raise SystemExit(str(err))
