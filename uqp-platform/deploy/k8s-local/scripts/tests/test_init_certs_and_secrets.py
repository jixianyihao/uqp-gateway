"""Tests for init-certs-and-secrets.py: re-runs never replace material, rotation is explicit and scoped."""
import base64
import hashlib
import importlib.util
import json
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

SCRIPT = Path(__file__).resolve().parent.parent / "init-certs-and-secrets.py"
_spec = importlib.util.spec_from_file_location("init_certs_and_secrets", SCRIPT)
mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(mod)

# Literals the old script and manifests hard-coded; none may come back.
OLD_LITERALS = [b"uqp-local-internal-api-token-2026", b"uqp-local-scs-shared-token-2026", b"uqp_root_pass_2026",
                b"uqp_admin_pass_2026", b"uqp-local-trino-internal-shared-secret-2026", b"biz_root_pass_2026"]

EXPECTED_SECRETS = {
    "uqp-gateway-tls", "uqp-console-tls", "uqp-workspace-tls", "uqp-relay-a-mtls", "uqp-relay-b-mtls", "uqp-forward-sign-private",
    "uqp-forward-sign-public", "uqp-console-sign-private", "uqp-console-sign-public", "uqp-console-master-key",
    "uqp-session-secret", "uqp-serving-hmac", "uqp-scs-token", "uqp-internal-tokens", "uqp-redis-secret", "uqp-postgres-secret",
    "uqp-trino-secret", "uqp-console-trino-rg", "uqp-workspace-db-secret", "uqp-airflow-secret", "uqp-jupyter-secret",
    "uqp-biz-mysql-secret",
}
# The console certificate answers to these names.
CONSOLE_NAMES = ["DNS:uqp-console", "DNS:uqp-console.uqp", "DNS:uqp-console.uqp.svc",
                 "DNS:uqp-console.uqp.svc.cluster.local", "DNS:localhost", "IP Address:127.0.0.1"]


def run(d: Path, *rotate: str) -> None:
    args = ["--dir", str(d)] + (["--rotate", *rotate] if rotate else [])
    assert mod.main(args) == 0


def material(d: Path) -> dict[str, str]:
    """sha256 of every generated file except the rendered bundle and the CA serial counter."""
    return {str(p.relative_to(d)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(d.rglob("*")) if p.is_file() and p.name not in ("00-secrets.yaml", "ca.srl")}


def bundle(d: Path) -> dict[str, dict[str, bytes]]:
    out = {}
    for doc in yaml.safe_load_all((d / "00-secrets.yaml").read_text(encoding="ascii")):
        if doc["kind"] == "Secret":
            out[doc["metadata"]["name"]] = {k: base64.b64decode(v) for k, v in doc["data"].items()}
    return out


def verify_chain(d: Path, leaf: str) -> str:
    res = subprocess.run(["openssl", "verify", "-CAfile", str(d / "ca.crt"), str(d / f"{leaf}.crt")],
                         capture_output=True, text=True)
    return res.stdout + res.stderr


def cert_text(d: Path, leaf: str) -> str:
    return subprocess.run(["openssl", "x509", "-noout", "-text", "-in", str(d / f"{leaf}.crt")],
                          capture_output=True, text=True).stdout


def subject_alt_names(d: Path, leaf: str) -> set[str]:
    lines = cert_text(d, leaf).splitlines()
    i = next(n for n, line in enumerate(lines) if "Subject Alternative Name" in line)
    return {name.strip() for name in lines[i + 1].split(",")}


def test_first_run_creates_every_secret_with_random_values(tmp_path):
    run(tmp_path)
    b = bundle(tmp_path)
    assert set(b) == EXPECTED_SECRETS
    raw = (tmp_path / "00-secrets.yaml").read_bytes()
    every_value = b"".join(v for s in b.values() for v in s.values())
    for literal in OLD_LITERALS:
        assert literal not in every_value and literal not in raw
    for name in mod.VALUES:
        assert mod.SAFE_VALUE.match((tmp_path / "values" / name).read_text(encoding="ascii"))
    tokens = b["uqp-internal-tokens"]
    assert set(tokens) == {"serving", "adapter", "workspace"}
    assert len({tokens["serving"], tokens["adapter"], tokens["workspace"], b["uqp-scs-token"]["token"]}) == 4
    assert set(b["uqp-redis-secret"]) == {"password"}
    assert len(base64.b64decode(b["uqp-console-master-key"]["v1.key"])) == 32
    assert b["uqp-console-master-key"]["active-version"] == b"1"
    assert set(b["uqp-postgres-secret"]) == {"superuser-password", "user", "password"}  # no rotation pending
    assert b["uqp-postgres-secret"]["user"] == b"uqp_admin"
    assert set(b["uqp-trino-secret"]) == {"shared-secret", "rg-db-password"}
    rg = b["uqp-console-trino-rg"]
    assert set(rg) == {"url", "user", "password"} and rg["user"] == b"uqp_console_rg"
    assert rg["url"] == b"jdbc:postgresql://uqp-postgres.uqp.svc.cluster.local:5432/trino_rg?sslmode=disable"
    assert rg["password"] not in (b["uqp-trino-secret"]["rg-db-password"], b["uqp-postgres-secret"]["password"])
    assert "OK" in verify_chain(tmp_path, "gateway-tls")
    gw = b["uqp-gateway-tls"]
    assert gw["server.pem"] == gw["tls.crt"] + gw["tls.key"]
    assert b"\r" not in gw["server.pem"]
    assert not any("uqp-console" in n for n in subject_alt_names(tmp_path, "gateway-tls"))  # console has its own


def test_console_certificate_follows_c1(tmp_path):
    run(tmp_path)
    assert "OK" in verify_chain(tmp_path, "console-tls")
    assert subject_alt_names(tmp_path, "console-tls") == set(CONSOLE_NAMES)
    assert set(bundle(tmp_path)["uqp-console-tls"]) == {"tls.crt", "tls.key"}
    # tls.key belongs to tls.crt
    cert_pub = subprocess.run(["openssl", "x509", "-noout", "-pubkey", "-in", str(tmp_path / "console-tls.crt")],
                              capture_output=True, text=True).stdout
    key_pub = subprocess.run(["openssl", "pkey", "-pubout", "-in", str(tmp_path / "console-tls.key")],
                             capture_output=True, text=True).stdout
    assert cert_pub and cert_pub == key_pub


def test_console_certificate_is_added_to_an_existing_directory(tmp_path):
    run(tmp_path)
    for suffix in (".key", ".crt", ".pem"):
        (tmp_path / f"console-tls{suffix}").unlink()  # a bundle from before the console served HTTPS
    before = material(tmp_path)
    run(tmp_path)
    after = material(tmp_path)
    assert {k for k in after if before.get(k) != after[k]} == {"console-tls.key", "console-tls.crt", "console-tls.pem"}
    assert "OK" in verify_chain(tmp_path, "console-tls")


def test_console_trino_rg_account_is_added_to_an_existing_directory(tmp_path):
    run(tmp_path)
    (tmp_path / "values" / "console-trino-rg-password").unlink()  # a bundle from before the console had it
    before = material(tmp_path)
    run(tmp_path)
    after = material(tmp_path)
    assert {k for k in after if before.get(k) != after[k]} == {str(Path("values") / "console-trino-rg-password")}
    password = bundle(tmp_path)["uqp-console-trino-rg"]["password"]
    assert mod.SAFE_VALUE.match(password.decode())  # spliced into uqp-mysql-setup's SQL
    run(tmp_path)  # a plain re-run keeps it
    assert bundle(tmp_path)["uqp-console-trino-rg"]["password"] == password


def test_console_trino_rg_rotation_restarts_only_the_console(tmp_path):
    run(tmp_path)
    before = material(tmp_path)
    gen = mod.Generator(tmp_path, mod.find_openssl())
    gen.run({"console-trino-rg-password"})
    after = material(tmp_path)
    assert {k for k in before if before[k] != after[k]} == {str(Path("values") / "console-trino-rg-password")}
    assert gen.rotated == ["console-trino-rg-password"] and gen.restarts == ["deploy/uqp-console"]


def test_retired_internal_api_token_is_removed(tmp_path):
    run(tmp_path)
    old = tmp_path / "values" / "internal-api-token"
    old.write_text("old_shared_internal_token_123", encoding="ascii")
    run(tmp_path)
    assert not old.exists()
    raw = (tmp_path / "00-secrets.yaml").read_bytes()
    assert b"uqp-internal-api-token" not in raw
    assert base64.b64encode(b"old_shared_internal_token_123") not in raw


def test_rerun_keeps_every_key_and_renders_the_same_bundle(tmp_path):
    run(tmp_path)
    before, text = material(tmp_path), (tmp_path / "00-secrets.yaml").read_bytes()
    run(tmp_path)
    assert material(tmp_path) == before
    assert (tmp_path / "00-secrets.yaml").read_bytes() == text


def test_master_key_rotation_adds_a_version_and_keeps_the_old_one(tmp_path):
    run(tmp_path)
    v1 = (tmp_path / "master-key" / "v1.key").read_bytes()
    run(tmp_path, "master-key")
    mk = bundle(tmp_path)["uqp-console-master-key"]
    assert mk["v1.key"] == v1
    assert mk["v2.key"] != v1 and len(base64.b64decode(mk["v2.key"])) == 32
    assert mk["active-version"] == b"2"
    run(tmp_path)  # a plain re-run must not add v3
    assert sorted(bundle(tmp_path)["uqp-console-master-key"]) == ["active-version", "v1.key", "v2.key"]


def test_leaf_rotation_reissues_only_that_leaf(tmp_path):
    run(tmp_path)
    before = material(tmp_path)
    run(tmp_path, "gateway-tls")
    after = material(tmp_path)
    changed = {k for k in before if before[k] != after[k]}
    assert changed == {"gateway-tls.key", "gateway-tls.crt", "gateway-tls.pem"}
    assert "OK" in verify_chain(tmp_path, "gateway-tls")
    text = subprocess.run(["openssl", "x509", "-noout", "-text", "-in", str(tmp_path / "gateway-tls.crt")],
                          capture_output=True, text=True).stdout
    assert "uqp-gateway-serving.uqp.svc.cluster.local" in text


def test_value_rotation_changes_only_that_value(tmp_path):
    run(tmp_path)
    before = material(tmp_path)
    run(tmp_path, "internal-token-serving")
    after = material(tmp_path)
    assert {k for k in before if before[k] != after[k]} == {str(Path("values") / "internal-token-serving")}
    assert set(after) == set(before)


def test_signing_rotation_adds_the_next_kid_and_keeps_the_old_one(tmp_path):
    run(tmp_path)
    k1 = (tmp_path / "k1.key").read_bytes()
    run(tmp_path, "forward-sign")
    b = bundle(tmp_path)
    assert b["uqp-forward-sign-private"]["k1.key"] == k1
    assert set(b["uqp-forward-sign-public"]) == {"k1.pem", "k2.pem"}
    assert set(b["uqp-console-sign-public"]) == {"c1.pem"}


def test_root_password_rotation_hands_the_old_one_to_the_setup_job(tmp_path):
    run(tmp_path)
    old = bundle(tmp_path)["uqp-postgres-secret"]["superuser-password"]
    run(tmp_path, "postgres-superuser-password")
    pg = bundle(tmp_path)["uqp-postgres-secret"]
    assert pg["superuser-password"] != old and mod.SAFE_VALUE.match(pg["superuser-password"].decode())
    assert pg["previous-superuser-password"] == old
    run(tmp_path)  # a plain re-run keeps both
    assert bundle(tmp_path)["uqp-postgres-secret"] == pg


def test_unknown_rotation_name_is_refused(tmp_path):
    with pytest.raises(SystemExit):
        mod.main(["--dir", str(tmp_path), "--rotate", "internal-api-token"])  # retired


def test_existing_values_are_adopted_not_replaced(tmp_path):
    (tmp_path / "values").mkdir(parents=True)
    (tmp_path / "values" / "postgres-superuser-password").write_text("kept_superuser_pass_123", encoding="ascii")
    (tmp_path / "master-key").mkdir()
    (tmp_path / "master-key" / "v1.key").write_bytes(base64.b64encode(b"\x01" * 32))
    run(tmp_path)
    b = bundle(tmp_path)
    assert b["uqp-postgres-secret"]["superuser-password"] == b"kept_superuser_pass_123"
    assert b["uqp-console-master-key"]["v1.key"] == base64.b64encode(b"\x01" * 32)
    assert b["uqp-console-master-key"]["active-version"] == b"1"


def test_a_new_ca_reissues_the_leaves(tmp_path):
    run(tmp_path)
    (tmp_path / "ca.key").unlink()
    (tmp_path / "ca.crt").unlink()
    run(tmp_path)
    for leaf in mod.LEAVES:
        assert "OK" in verify_chain(tmp_path, leaf)


def test_half_a_ca_is_refused(tmp_path):
    run(tmp_path)
    (tmp_path / "ca.key").unlink()
    with pytest.raises(RuntimeError):
        run(tmp_path)


def test_unsafe_value_is_refused(tmp_path):
    (tmp_path / "values").mkdir(parents=True)
    (tmp_path / "values" / "scs-token").write_text("it's-not-safe-for-sql", encoding="ascii")
    with pytest.raises(RuntimeError):
        run(tmp_path)


# ---- deploy-time check (--check-live) ------------------------------------------------------------------------
def deployed(d: Path) -> dict[str, dict[str, bytes]]:
    """The guarded Secrets as the cluster holds them after d's bundle was applied."""
    return {n: v for n, v in bundle(d).items() if n in mod.GUARDED}


def test_check_passes_every_rotation(tmp_path):
    run(tmp_path)
    live = deployed(tmp_path)
    run(tmp_path, *mod.ROTATABLE)  # master-key v2 becomes active, console-sign adds c2, leaves and values change
    assert mod.live_conflicts(live, bundle(tmp_path)) == ([], [])
    assert mod.live_conflicts({}, bundle(tmp_path)) == ([], [])
    assert mod.live_conflicts(deployed(tmp_path), bundle(tmp_path)) == ([], [])  # the next deploy


def test_check_refuses_a_root_password_the_server_never_got(tmp_path):
    run(tmp_path)
    live = deployed(tmp_path)
    run(tmp_path, "postgres-superuser-password")
    run(tmp_path, "postgres-superuser-password")  # rotated twice before deploying: the live one is lost locally
    assert mod.live_conflicts(live, bundle(tmp_path))[0] == ["uqp-postgres-secret/superuser-password"]


def test_check_refuses_a_regenerated_directory(tmp_path):
    run(tmp_path / "old")
    run(tmp_path / "new")
    conflicts, _ = mod.live_conflicts(deployed(tmp_path / "old"), bundle(tmp_path / "new"))
    assert set(conflicts) == {"uqp-console-master-key/v1.key", "uqp-console-sign-private/c1.key",
                              "uqp-console-sign-private/c1.pem", "uqp-postgres-secret/superuser-password",
                              "uqp-gateway-tls/ca.crt"}


def test_check_refuses_an_old_backup_that_lacks_the_newest_version(tmp_path):
    d = tmp_path / "g"
    run(d)
    shutil.copytree(d, tmp_path / "backup")
    run(d, "master-key", "console-sign")
    conflicts, _ = mod.live_conflicts(deployed(d), bundle(tmp_path / "backup"))
    assert conflicts == ["uqp-console-master-key/v2.key", "uqp-console-sign-private/c2.key",
                         "uqp-console-sign-private/c2.pem"]


def test_check_lets_old_versions_retire(tmp_path):
    run(tmp_path)
    run(tmp_path, "master-key", "console-sign")
    live = deployed(tmp_path)
    for name in ("master-key/v1.key", "c1.key", "c1.pem"):
        (tmp_path / name).unlink()
    run(tmp_path)
    assert mod.live_conflicts(live, bundle(tmp_path)) == (
        [], ["uqp-console-master-key/v1.key", "uqp-console-sign-private/c1.key", "uqp-console-sign-private/c1.pem"])


def test_check_live_exit_code(tmp_path, monkeypatch):
    run(tmp_path / "a")
    run(tmp_path / "b")
    live = deployed(tmp_path / "a")
    monkeypatch.setattr(mod, "fetch_live", lambda context: live)
    assert mod.main(["--dir", str(tmp_path / "a"), "--check-live", "ctx"]) == 0
    assert mod.main(["--dir", str(tmp_path / "a"), "--check-live", "ctx", "--rotate", "master-key"]) == 0
    assert mod.main(["--dir", str(tmp_path / "b"), "--check-live", "ctx"]) == 2


def test_fetch_live_reads_kubectl_output():
    calls = []

    def kubectl(stdout, code=0):
        def fake(cmd, **kwargs):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, code, stdout=stdout, stderr="error from kubectl")
        return fake

    listed = {"kind": "List", "items": [{"metadata": {"name": "uqp-postgres-secret"},
                                         "data": {"superuser-password": base64.b64encode(b"pw").decode()}}]}
    assert mod.fetch_live("ctx", run=kubectl(json.dumps(listed))) == {"uqp-postgres-secret": {"superuser-password": b"pw"}}
    assert calls[0][:6] == ["kubectl", "--context", "ctx", "-n", "uqp", "get"]
    assert set(mod.GUARDED) <= set(calls[0]) and "--ignore-not-found" in calls[0]
    assert mod.fetch_live("ctx", run=kubectl("")) == {}  # nothing deployed yet
    with pytest.raises(RuntimeError):
        mod.fetch_live("ctx", run=kubectl("", code=1))
