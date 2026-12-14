"""One persisted local agent conversation. No model output is executed as code."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading


def overlay(url, ticket):
    # Keep this extension's agent restricted to the tools offered for this turn.
    disabled = ('bash pwsh jobs fs fs-search skill subagent-control subagent-list-agents '
                'subagent subagent-fork subagent-report workflow todo goal ralph '
                'str-replace-editor web')
    rows = [{'id': 'tool-' + tool, 'disabled': True} for tool in disabled.split()]
    rows.append({'insert': [{
        'id': 'uqp-aresclaw',
        'name': '@deepseek-ai/dsh-mcp-client',
        'config': {'serverName': 'uqp', 'transport': 'streamable-http',
                   'url': url, 'headers': {'Authorization': 'Bearer ' + ticket},
                   'failOnStartupError': True, 'toolCallTimeoutMs': 50000}
    }]})
    return json.dumps(rows)


def entrypoint(command):
    # On Windows launch the packaged CLI itself so a timeout terminates it,
    # rather than terminating only the outer batch file.
    path = Path(command)
    if path.name.lower() == 'dsh.cmd' and len(path.parents) > 4:
        exe = path.parents[4] / 'DeepSeek Harness.exe'
        if exe.is_file() and (exe.parent / 'resources' / 'app.asar').is_file():
            main = (exe.parent / 'resources' / 'app.asar' / 'dsh' / 'node_modules'
                    / '@deepseek-ai' / 'dsh-desktop-host' / 'lib' / 'cli.js')
            return [str(exe), '--expose-internals', str(main)]
    if path.suffix.lower() in ('.bat', '.cmd'):
        raise ValueError('请指定可执行的智能体程序，或使用配套桌面安装中的 CLI')
    return [str(path)]


def web_overlay(folder):
    """Reuse only the user's installed, trusted model rows for this one process."""
    home = Path(os.environ.get('DSH_HOME', Path.home() / '.dsh'))
    profile = (home / 'profiles' / 'web' / 'cordis.patch.yml').read_text('utf-8-sig')
    rows = [part for part in re.split(r'(?m)(?=^- id:)', profile)
            if re.match(r'^- id: (?:llm-pi-ai|agent-default-model)\s*$', part, re.M)]
    if len(rows) != 2:
        raise ValueError('找不到兼容的 Web 模型配置，请使用已配置的命令行运行时')
    text = '\n'.join(rows)
    if re.search(r'(?im)^\s*(?:apiKey|password|token|secret|authorization)\s*:', text):
        raise ValueError('本地演示仅支持从环境引用模型凭据')
    file = Path(folder) / 'provider.yml'
    file.write_text(text, encoding='utf8')
    return file


class Runtime:
    def __init__(self, command, model_patch=None, *, web_model=False):
        self.command = list(command)
        self.model_patch = model_patch
        self.web_model = web_model
        self.session = None
        self.work = tempfile.TemporaryDirectory(prefix='uqp-session-')

    def close(self):
        self.work.cleanup()

    def turn(self, prompt, url, ticket, publish):
        """Consume only public output events. Never log prompts, hidden reasoning or stderr."""
        with tempfile.TemporaryDirectory(prefix='uqp-agent-') as work:
            patch = Path(work) / 'tools.yml'
            patch.write_text(overlay(url, ticket), encoding='utf-8')
            cmd = self.command + ['headless']
            if self.web_model:
                cmd += ['--patch', str(web_overlay(work))]
            elif self.model_patch:
                cmd += ['--patch', str(self.model_patch)]
            cmd += ['--patch', str(patch), '--json']
            if self.session:
                cmd += ['--session-id', self.session]
            # The process sees the configured model, never a Workspace login token.
            env = {k: v for k, v in os.environ.items()
                   if not k.upper().startswith(('UQP_', 'BD_CLI_'))}
            if self.command[0].lower().endswith('.exe') and '--expose-internals' in cmd:
                env['ELECTRON_RUN_AS_NODE'] = '1'
            with subprocess.Popen(cmd + ['-'], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, cwd=self.work.name, env=env,
                                  creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0)) as proc:
                timeout = threading.Timer(105, proc.kill)
                timeout.start()
                try:
                    proc.stdin.write(prompt.encode('utf8'))
                    proc.stdin.close()
                    final = None
                    seen = False
                    for line in proc.stdout:
                        event = json.loads(line)
                        kind = event.get('type')
                        if kind == 'session':
                            sid = event['sessionId']
                            if not re.fullmatch(r'session-[a-zA-Z0-9-]+', sid):
                                raise ValueError('会话编号不符合预期')
                            if self.session and self.session != sid:
                                raise ValueError('运行时未续接同一个会话')
                            self.session = sid
                            seen = True
                            publish('session', sid)
                        elif kind == 'text' and seen:
                            publish('text', event.get('text', ''))
                        elif kind == 'final' and seen and event['sessionId'] == self.session:
                            final = event.get('text')
                    if proc.wait() or not final:
                        raise RuntimeError('智能体没有返回完整答复')
                    return final
                finally:
                    timeout.cancel()
                    if proc.poll() is None:
                        proc.kill()
