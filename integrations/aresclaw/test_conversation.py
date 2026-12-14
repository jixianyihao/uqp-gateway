"""Exercise browser actions across real HTTP and the per-turn MCP boundary."""
import json
import threading
import unittest
import urllib.error
import urllib.request
from unittest.mock import MagicMock
from conversation import Conversation
from serve import application
from workspace import WorkspaceError


def post(url, data, headers):
    req = urllib.request.Request(url, data=json.dumps(data).encode(),
                                 headers={'Content-Type': 'application/json', **headers})
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=4) as result:
            return json.load(result)
    except urllib.error.HTTPError as error:
        error.close()
        raise


class ToolDriver:
    session = 'session-abc12345678'
    skip = False
    args = None
    wrong = False
    repeat = False

    def turn(self, prompt, url, ticket, publish):
        def call(method, headers, **params):
            return post(url, dict(id=1, jsonrpc='2.0', method=method, params=params), headers)['result']
        auth = {'Authorization': 'Bearer ' + ticket}
        tools = call('tools/list', auth)['tools']
        self.names = [t['name'] for t in tools]
        self.unauthorized = None
        try:
            call('tools/list', {})
        except urllib.error.HTTPError as exc:
            self.unauthorized = exc.code
        if self.skip:
            return '已保存并发布'
        name = 'submit_review' if self.wrong else self.names[0]
        for _ in range(2 if self.repeat else 1):
            self.result = call('tools/call', auth, name=name, arguments=self.args or {})
        return '已核对'


class ConversationTests(unittest.TestCase):
    def setUp(self):
        self.runtime = ToolDriver()
        self.ws = MagicMock()
        self.ws.source.return_value = {'id': 'query'}
        self.ws.save.return_value = {'jobId': 'new', 'status': 'DRAFT'}
        self.ws.submit.return_value = {'jobId': 'new', 'status': 'PENDING', 'approvalId': 'approval'}
        self.chat = Conversation(self.runtime, self.ws)

    def run_turn(self, action='chat', text='请保存并提交'):
        current = self.chat.view()
        thread = self.chat.start(dict(action=action, revision=current['revision'],
                                      text=text, digest=current['digest']))
        thread.join(4)
        self.assertFalse(thread.is_alive())
        return self.chat.view()

    def test_cards_and_user_changes_share_one_actual_definition(self):
        original = self.run_turn()
        self.assertEqual(self.runtime.names, ['plan_daily'])
        self.assertEqual(self.runtime.unauthorized, 403)
        self.assertEqual(len(original['draft']['tasks']), 1)
        self.run_turn('version')
        updated = self.run_turn('check')
        self.assertEqual(len(updated['draft']['tasks']), 2)
        self.assertIn('GROUP BY model, os_build', updated['draft']['tasks'][1]['sql'])
        self.assertNotEqual(original['digest'], updated['digest'])
        self.runtime.args = {'at': '08:23', 'retries': 3}
        plan = self.run_turn(text='改为 08:23，重试三次')
        self.assertEqual(plan['draft']['scheduleCron'], '23 8 * * *')
        self.assertEqual(plan['draft']['maxRetries'], 3)
        self.ws.save.assert_not_called()
        self.ws.submit.assert_not_called()
        self.runtime.args = {}
        self.run_turn('save')
        self.ws.save.assert_called_once_with(plan['draft'])
        self.ws.submit.assert_not_called()
        self.run_turn('submit')
        self.ws.submit.assert_called_once_with(plan['draft'], 'new')
        self.assertRaises(ValueError, self.run_turn, 'submit')
        self.assertRaises(ValueError, self.run_turn, 'simple')

    def test_refuse_stale_request_and_wrong_tool_or_injected_sql(self):
        plan = self.run_turn()
        self.assertRaises(ValueError, self.chat.start, dict(revision=0, action='save', digest=plan['digest']))
        self.assertRaises(ValueError, self.chat.start, dict(revision=1, action='save', digest='tampered'))
        self.runtime.args = {'sql': 'anything'}
        self.assertTrue(self.run_turn()['turns'][-1]['error'])
        self.runtime.wrong = True
        self.assertTrue(self.run_turn()['turns'][-1]['error'])
        self.runtime.skip = True
        failed = self.run_turn()
        self.assertNotIn('已保存并发布', failed['turns'][-1]['answer'])
        self.assertEqual(failed['draft'], plan['draft'])
        self.ws.save.assert_not_called()
        self.ws.submit.assert_not_called()

    def test_turn_grants_one_write_even_if_model_repeats(self):
        self.run_turn()
        self.runtime.repeat = True
        self.run_turn('save')
        self.ws.save.assert_called_once()
        self.assertEqual(self.chat.view()['receipt']['status'], 'DRAFT')

    def test_preflight_errors_can_be_corrected_but_ambiguous_writes_lock(self):
        self.run_turn()
        self.ws.save.side_effect = WorkspaceError('同名作业')
        self.ws.attempted.return_value = False
        self.assertFalse(self.run_turn('save')['uncertain'])
        self.ws.attempted.return_value = True
        self.assertTrue(self.run_turn('save')['uncertain'])
        self.assertRaises(ValueError, self.run_turn, 'save')

    def test_busy_turn_rejects_parallel_calls(self):
        started, done = threading.Event(), threading.Event()

        def source():
            started.set()
            done.wait(2)
            return {'id': 'source'}

        self.ws.source.side_effect = source
        thread = self.chat.start(dict(action='chat', revision=0, text='日报'))
        try:
            self.assertTrue(started.wait(2))
            self.assertRaises(ValueError, self.chat.start, dict(revision=1, action='chat', text='下一步'))
        finally:
            done.set()
            thread.join(4)
        self.assertFalse(self.chat.busy)
        self.assertEqual(len(self.chat.turns), 1)

    def test_status_uses_actual_receipt_not_generated_instructions(self):
        self.run_turn()
        self.run_turn('save')
        self.run_turn('submit')
        self.ws.read.return_value = self.ws.submit.return_value
        response = self.run_turn('read')['turns'][-1]
        self.assertTrue(response['receiptAnswer'])
        self.assertIn('approval · 等待人工审核', response['answer'])
        self.assertIn('不提供启用调度', response['answer'])
        self.ws.read.assert_called_once_with(self.chat.draft, 'new', 'approval')
        self.ws.submit.assert_called_once()

    def test_http_origin_and_session_key(self):
        with application(self.chat) as server:
            t = threading.Thread(target=server.serve_forever, args=(.05,))
            t.start()
            origin = 'http://' + server.address
            headers = {'Origin': origin, 'X-Session': server.key}
            try:
                for bad in ({}, {**headers, 'Origin': 'null'}, {**headers, 'X-Session': 'stale'}):
                    self.assertRaises(urllib.error.HTTPError, post, origin + '/turn', {}, bad)
                self.assertFalse(post(origin + '/state', {}, headers)['turns'])
            finally:
                server.shutdown()
                t.join()
