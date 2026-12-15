"""Exercise the ConfigMap's actual HTTP handler without opening a port or contacting an IdP."""
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.client import parse_headers
from io import BytesIO
import json
from pathlib import Path
from threading import Barrier
from types import SimpleNamespace
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit

import yaml


CLIENT = "uqp-workspace"
CALLBACK = "https://localhost:8444/ws/api/v1/auth/oidc/callback"
VERIFIER = "abc_123-" * 8


def challenge(verifier):
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).decode("ascii").rstrip("=")


class MockOidcTest(unittest.TestCase):
    def setUp(self):
        path = Path(__file__).resolve().parents[2] / "infra/05-mock-enterprise.yaml"
        manifest = next(doc for doc in yaml.safe_load_all(path.read_text(encoding="utf-8"))
                        if doc["kind"] == "ConfigMap" and doc["metadata"]["name"] == "uqp-mock-enterprise-code")
        scope = {"__name__": "local_mock_enterprise"}
        exec(compile(manifest["data"]["server.py"], "server.py", "exec"), scope)
        self.now = 1_800_000_000
        scope["time"] = SimpleNamespace(time=lambda: self.now)

        class MemoryHandler(scope["Handler"]):
            def setup(self):
                self.rfile = BytesIO(self.request)
                self.wfile = BytesIO()

            def finish(self):
                pass  # Leave the response available for assertions.

        self.handler = MemoryHandler

    def request(self, path, form=None):
        payload = urlencode(form).encode("ascii") if form is not None else b""
        method = "POST" if form is not None else "GET"
        request = (f"{method} {path} HTTP/1.0\r\nHost: localhost\r\n"
                   "Content-Type: application/x-www-form-urlencoded\r\n"
                   f"Content-Length: {len(payload)}\r\n\r\n").encode("ascii") + payload
        handler = self.handler(request, ("127.0.0.1", 0), None)
        response = BytesIO(handler.wfile.getvalue())
        status = int(response.readline().split()[1])
        headers = parse_headers(response)
        return status, headers, json.loads(response.read() or b"{}")

    def authorize(self, **changes):
        params = dict(response_type="code", client_id=CLIENT, nonce="n1", state="s1", redirect_uri=CALLBACK,
                      code_challenge_method="S256", code_challenge=challenge(VERIFIER), login_hint="person-vip")
        return self.request("/oidc/authorize?" + urlencode({**params, **changes}))

    def code(self, state="s1", nonce="n1", verifier=VERIFIER):
        status, headers, _ = self.authorize(state=state, nonce=nonce, code_challenge=challenge(verifier))
        self.assertEqual(status, 302)
        redirect = urlsplit(headers["Location"])
        self.assertEqual(redirect._replace(query="").geturl(), CALLBACK)
        params = parse_qs(redirect.query)
        self.assertEqual(params["state"], [state])
        self.assertEqual(set(params), {"state", "code"})
        return params["code"][0]

    def exchange(self, code, **changes):
        form = dict(grant_type="authorization_code", client_id=CLIENT, redirect_uri=CALLBACK,
                    code=code, code_verifier=VERIFIER)
        return self.request("/oidc/token", {**form, **changes})

    def redeem(self, code, nonce="n1", verifier=VERIFIER):
        status, _, body = self.exchange(code, code_verifier=verifier)
        self.assertEqual(status, 200)
        self.assertEqual(body["token_type"], "Bearer")
        self.assertEqual(body["expires_in"], 1800)
        encoded = body["id_token"].split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
        self.assertEqual((claims["sub"], claims["nonce"]), ("vip_admin", nonce))
        token = body["access_token"]
        self.assertTrue(isinstance(token, str) and token and "." not in token)
        self.assertTrue("person-vip" not in token and "vip_admin" not in token and token != code)
        return token

    def introspect(self, token):
        status, _, body = self.request("/sso/introspect", {"token": token})
        self.assertEqual(status, 200)
        return body

    def test_two_authorizations_have_distinct_opaque_tokens_and_fixed_expiries(self):
        first = self.code()
        second = self.code(state="s2", nonce="n2", verifier=VERIFIER[::-1])
        self.assertTrue(first != second)
        self.now += 5
        token1 = self.redeem(first)
        expiry1 = self.now + 1800
        self.now += 20
        token2 = self.redeem(second, nonce="n2", verifier=VERIFIER[::-1])
        expiry2 = self.now + 1800
        self.assertTrue(token1 != token2)
        for now in (self.now, expiry1 - 1):
            self.now = now
            for token, exp in ((token1, expiry1), (token2, expiry2)):
                info = self.introspect(token)
                self.assertTrue(info["active"])
                self.assertEqual((info["sub"], info["aud"], info["exp"]), ("vip_admin", "uqp-gateway", exp))
        self.now = expiry1
        self.assertEqual(self.introspect(token1), {"active": False})
        self.assertEqual(self.introspect(token2)["exp"], expiry2)
        self.now = expiry2
        self.assertEqual(self.introspect(token2), {"active": False})

    def test_codes_are_single_use_and_expire_at_120_seconds(self):
        active, expired = self.code(), self.code()
        self.now += 119
        self.redeem(active)
        self.assert_rejected(self.exchange(active))
        self.now += 1
        self.assert_rejected(self.exchange(expired))

    def test_simultaneous_exchanges_can_redeem_the_code_only_once(self):
        code = self.code()
        start = Barrier(2, timeout=5)

        def exchange_once():
            start.wait()
            return self.exchange(code)

        with ThreadPoolExecutor(max_workers=2) as pool:
            requests = [pool.submit(exchange_once) for _ in range(2)]
            responses = [request.result() for request in requests]
        winner, rejected = sorted(responses, key=lambda response: response[0])
        self.assertEqual(winner[0], 200)
        self.assertTrue(self.introspect(winner[2]["access_token"])["active"])
        self.assert_rejected(rejected)

    def assert_rejected(self, response):
        status, headers, body = response
        self.assertTrue(400 <= status < 500)
        self.assertTrue("Location" not in headers and "access_token" not in body and "id_token" not in body)

    def test_rejects_unbound_authorization_or_unknown_hint(self):
        for invalid in ({"client_id": ""}, {"redirect_uri": ""}, {"response_type": "token"},
                        {"nonce": ""}, {"state": ""}, {"login_hint": "unknown-user"},
                        {"code_challenge_method": "plain"}, {"code_challenge": ""}):
            with self.subTest(field=next(iter(invalid))):
                self.assert_rejected(self.authorize(**invalid))

    def test_token_requires_original_client_redirect_and_pkce_proof(self):
        for invalid in ({"grant_type": "client_credentials"}, {"client_id": "other"},
                        {"redirect_uri": CALLBACK + "/other"}, {"code_verifier": ""},
                        {"code_verifier": VERIFIER[::-1]}, {"code_verifier": "非ASCII"}):
            with self.subTest(field=next(iter(invalid))):
                self.assert_rejected(self.exchange(self.code(), **invalid))
