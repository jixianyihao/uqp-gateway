#!/usr/bin/env python3
"""
Creates the local cluster's keys, certificates, tokens and passwords, and renders them as one Secret bundle
(.generated/00-secrets.yaml, applied by deploy.sh).

All material lives in .generated/, which is kept out of git and Docker build contexts. A run only creates what
is missing, so re-running never replaces a key that stored data or issued tokens depend on. Replacing an item is
explicit: --rotate NAME (see --help for the names).
"""
from __future__ import annotations

import argparse
import base64
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

DEFAULT_DIR = Path(__file__).resolve().parent.parent / ".generated"
NAMESPACE = "uqp"
SAFE_VALUE = re.compile(r"^[A-Za-z0-9_-]{16,}$")  # values are spliced into SQL and shell, so no quotes

GATEWAY_SAN = ",".join([
    "DNS:uqp-gateway.uqp.svc.cluster.local",
    "DNS:uqp-gateway.uqp.svc",
    "DNS:uqp-gateway",
    "DNS:uqp-gateway-serving.uqp.svc.cluster.local",
    "DNS:uqp-gateway-serving.uqp.svc",
    "DNS:uqp-gateway-serving",
    "DNS:localhost",
    "IP:127.0.0.1",
])

# The console's own HTTPS certificate (port 8443, LLD 8.2)
CONSOLE_SAN = ",".join([
    "DNS:uqp-console",
    "DNS:uqp-console.uqp",
    "DNS:uqp-console.uqp.svc",
    "DNS:uqp-console.uqp.svc.cluster.local",
    "DNS:localhost",
    "IP:127.0.0.1",
])

WORKSPACE_SAN = ",".join([
    "DNS:uqp-workspace",
    "DNS:uqp-workspace.uqp",
    "DNS:uqp-workspace.uqp.svc",
    "DNS:uqp-workspace.uqp.svc.cluster.local",
    "DNS:localhost",
    "IP:127.0.0.1",
])

# 5-year leaf certificates signed by the internal CA: name -> (CN, SAN, workloads to restart after rotation)
LEAVES = {
    "gateway-tls": ("uqp-gateway.uqp.svc.cluster.local", GATEWAY_SAN, ["deploy/uqp-gateway", "deploy/uqp-gateway-serving"]),
    "console-tls": ("uqp-console.uqp.svc.cluster.local", CONSOLE_SAN, ["deploy/uqp-console"]),
    "workspace-tls": ("uqp-workspace.uqp.svc.cluster.local", WORKSPACE_SAN, ["deploy/uqp-workspace"]),
    "relay-a-mtls": ("cluster-a-relay", None, []),
    "relay-b-mtls": ("cluster-b-relay", None, []),
}

# RSA signing key families; rotation adds the next kid and keeps the old ones until they are retired by hand.
SIGNING = {
    "forward-sign": "k",   # gateway -> Trino/adapters forward JWT
    "console-sign": "c",   # console-issued service-account tokens
}


def _token() -> str:
    return secrets.token_urlsafe(32)


def _password() -> str:
    return secrets.token_urlsafe(24)


# Single random values: name -> (generator, workloads to restart after rotation)
VALUES = {
    # One console token per caller (the console accepts each only on its own path)
    "internal-token-serving": (_token, ["deploy/uqp-console", "deploy/uqp-gateway-serving"]),
    "internal-token-adapter": (_token, ["deploy/uqp-console", "deploy/uqp-db-adapter-analytic",
                                        "deploy/uqp-db-adapter-serving"]),
    "internal-token-workspace": (_token, ["deploy/uqp-console", "deploy/uqp-workspace"]),
    "session-key": (_token, ["deploy/uqp-console", "deploy/uqp-workspace"]),
    "workspace-db-password": (_password, ["deploy/uqp-workspace"]),
    "airflow-db-password": (_password, ["deploy/uqp-airflow3"]),
    "airflow-api-password": (_password, ["deploy/uqp-airflow3", "deploy/uqp-workspace"]),
    "airflow-webserver-secret": (_token, ["deploy/uqp-airflow3"]),
    "jupyter-token": (_token, ["deploy/uqp-jupyter", "deploy/uqp-workspace"]),
    "scs-token": (_token, ["deploy/uqp-workspace", "deploy/uqp-spark-connect"]),
    "serving-hmac": (lambda: secrets.token_hex(32), []),
    "redis-password": (_password, ["statefulset/uqp-redis", "deploy/uqp-gateway", "deploy/uqp-usage-meter"]),
    "trino-shared-secret": (_token, ["deploy/uqp-trino"]),
    "trino-rg-password": (_password, ["deploy/uqp-trino"]),
    "console-trino-rg-password": (_password, ["deploy/uqp-console"]),
    "postgres-admin-password": (_password, ["deploy/uqp-console", "deploy/uqp-gateway"]),
    # PostgreSQL keeps its superuser password in the data volume: the setup job moves it over (see KEEP_PREVIOUS).
    "postgres-superuser-password": (_password, []),
    "biz-mysql-root-password": (_password, ["deploy/uqp-biz-mysql"]),
}

# Rotation keeps the replaced value as values/<name>.previous; the bundle carries it as previous-<key> so the
# deploy-time job can log in with it once and switch to the new value.
KEEP_PREVIOUS = {"postgres-superuser-password"}

# The console's own role on Trino's resource-group database, where it writes each cluster's backstop tree
# (Trino creates the tables). uqp-postgres-setup creates the role with SELECT, INSERT, UPDATE and DELETE on trino_rg.
CONSOLE_TRINO_RG = {"url": b"jdbc:postgresql://uqp-postgres.uqp.svc.cluster.local:5432/trino_rg?sslmode=disable",
                    "user": b"uqp_console_rg"}

# Values no longer used; a run deletes them from .generated.
RETIRED_VALUES = {
    "internal-api-token": "已由 uqp-internal-tokens 的 serving / adapter 两个 token 取代",
    "mysql-admin-password": "平台配置库已切换为 PostgreSQL 15（uqp-postgres-secret）",
    "mysql-root-password": "平台配置库已切换为 PostgreSQL 15（uqp-postgres-secret）",
    "mysql-root-password.previous": "平台配置库已切换为 PostgreSQL 15（uqp-postgres-secret）",
}

ROTATABLE = sorted([*LEAVES, *SIGNING, "master-key", *VALUES])

# Live Secrets that stored data or issued credentials depend on; --check-live compares them before every deploy.
# name -> keys that must not change (a declared rotation may leave the live value in previous-<key>),
# or None for a versioned family (master-key versions, console-sign kids).
GUARDED = {
    "uqp-console-master-key": None,               # decrypts the stored datasource passwords
    "uqp-console-sign-private": None,             # signed the service-account tokens in use
    "uqp-postgres-secret": ["superuser-password"],  # PostgreSQL keeps it in its data volume
    "uqp-gateway-tls": ["ca.crt"],                # the internal CA every client trusts
}
VERSIONED_KEY = re.compile(r"[a-z]+(\d+)\.(?:key|pem)")


def find_openssl() -> str:
    env_bin = os.environ.get("OPENSSL_BIN")
    if env_bin and Path(env_bin).exists():
        return env_bin
    candidate = shutil.which("openssl")
    if candidate and Path(candidate).exists():
        return candidate
    raise RuntimeError("找不到 openssl：请安装 OpenSSL 或用环境变量 OPENSSL_BIN 指定路径")


class Generator:
    def __init__(self, out_dir: Path, openssl: str):
        self.dir = out_dir
        self.openssl = openssl
        self.created: list[str] = []
        self.rotated: list[str] = []
        self.retired: list[str] = []
        self.restarts: list[str] = []
        self.notes: list[str] = []

    # ---- helpers -------------------------------------------------------------------------------------------
    def run_openssl(self, *args: object) -> None:
        res = subprocess.run([self.openssl, *map(str, args)], capture_output=True, text=True)
        if res.returncode != 0:
            raise RuntimeError(f"openssl {args[0]} 失败：\n{res.stderr}")

    @staticmethod
    def write_private(path: Path, data: bytes) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_name(path.name + ".tmp")
        tmp.write_bytes(data)
        os.chmod(tmp, 0o600)
        os.replace(tmp, path)

    # ---- internal CA (10 years; never rotated by this script) ----------------------------------------------
    def ensure_ca(self) -> bool:
        key, crt = self.dir / "ca.key", self.dir / "ca.crt"
        if key.exists() and crt.exists():
            return False
        if key.exists() or crt.exists():
            raise RuntimeError("ca.key 与 ca.crt 只剩其一，请先恢复缺失的文件再运行")
        self.run_openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key)
        os.chmod(key, 0o600)
        self.run_openssl("req", "-x509", "-new", "-key", key, "-sha256", "-days", 3650,
                         "-subj", "/O=UQP Platform/CN=UQP Internal CA",
                         "-addext", "basicConstraints=critical,CA:TRUE",
                         "-addext", "keyUsage=critical,keyCertSign,cRLSign",
                         "-out", crt)
        self.created.append("ca")
        return True

    # ---- leaf certificates --------------------------------------------------------------------------------
    def make_leaf(self, name: str) -> None:
        cn, san, _ = LEAVES[name]
        tmp = {s: self.dir / f"{name}.tmp{s}" for s in (".ec.key", ".key", ".csr", ".ext", ".crt")}
        try:
            self.run_openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", tmp[".ec.key"])
            # PKCS#8 without a passphrase, which the Airlift/Java PEM readers load directly
            self.run_openssl("pkcs8", "-topk8", "-nocrypt", "-in", tmp[".ec.key"], "-out", tmp[".key"])
            self.run_openssl("req", "-new", "-key", tmp[".key"], "-subj", f"/O=UQP Platform/CN={cn}", "-out", tmp[".csr"])
            ext = ["basicConstraints=CA:FALSE",
                   "keyUsage=critical,digitalSignature,keyEncipherment",
                   "extendedKeyUsage=serverAuth,clientAuth"]
            if san:
                ext.append(f"subjectAltName={san}")
            tmp[".ext"].write_bytes(("\n".join(ext) + "\n").encode("ascii"))
            self.run_openssl("x509", "-req", "-in", tmp[".csr"], "-CA", self.dir / "ca.crt",
                             "-CAkey", self.dir / "ca.key", "-CAcreateserial", "-out", tmp[".crt"],
                             "-days", 1825, "-sha256", "-extfile", tmp[".ext"])
            key, crt = tmp[".key"].read_bytes(), tmp[".crt"].read_bytes()
            self.write_private(self.dir / f"{name}.key", key)
            (self.dir / f"{name}.crt").write_bytes(crt)
            self.write_private(self.dir / f"{name}.pem", crt + key)  # keystore for the HTTPS server
        finally:
            for p in tmp.values():
                p.unlink(missing_ok=True)

    def ensure_leaf(self, name: str, force: bool) -> None:
        present = all((self.dir / f"{name}{s}").exists() for s in (".key", ".crt", ".pem"))
        if present and not force:
            return
        self.make_leaf(name)
        (self.rotated if present else self.created).append(name)
        if present:
            self.restarts += LEAVES[name][2]

    # ---- RSA signing keys (<prefix><n>.key private, <prefix><n>.pem public) -------------------------------
    def kids(self, prefix: str) -> list[int]:
        found = [re.fullmatch(rf"{prefix}(\d+)\.key", p.name) for p in self.dir.glob(f"{prefix}*.key")]
        return sorted(int(m.group(1)) for m in found if m)

    def ensure_signing(self, family: str, add_next: bool) -> None:
        prefix = SIGNING[family]
        kids = self.kids(prefix)
        for k in kids:
            if not (self.dir / f"{prefix}{k}.pem").exists():
                self.run_openssl("pkey", "-in", self.dir / f"{prefix}{k}.key", "-pubout", "-out", self.dir / f"{prefix}{k}.pem")
        if kids and not add_next:
            return
        kid = f"{prefix}{(kids[-1] if kids else 0) + 1}"
        priv, pub = self.dir / f"{kid}.key", self.dir / f"{kid}.pem"
        tmp = self.dir / f"{kid}.tmp.key"
        try:
            self.run_openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", tmp)
            self.run_openssl("pkey", "-in", tmp, "-pubout", "-out", pub)
            self.write_private(priv, tmp.read_bytes())
        finally:
            tmp.unlink(missing_ok=True)
        if kids:
            self.rotated.append(f"{family} ({kid})")
            switch = ("两个网关配置里的 uqp.forward-sign.active-kid（apps/01、02）" if family == "forward-sign"
                      else "console 的 UQP_CONSOLE_SIGN_KID（apps/03-console.yaml）")
            self.notes.append(f"{family}：已新增 {kid}，旧的 {prefix}{kids[-1]} 保留。先部署让各方拿到新公钥，"
                              f"再把 {switch} 改成 {kid} 并部署；旧密钥不再使用后删掉 .generated/{prefix}{kids[-1]}.* 再部署。")
        else:
            self.created.append(f"{family} ({kid})")

    # ---- console master key (versions are kept forever; rotation adds the next one) ------------------------
    def master_versions(self) -> list[int]:
        found = [re.fullmatch(r"v(\d+)\.key", p.name) for p in (self.dir / "master-key").glob("v*.key")]
        return sorted(int(m.group(1)) for m in found if m)

    def ensure_master_key(self, rotate: bool) -> None:
        mk = self.dir / "master-key"
        versions = self.master_versions()
        active = mk / "active-version"
        if versions and not rotate:
            if not active.exists():
                active.write_bytes(str(versions[-1]).encode("ascii"))
            elif int(active.read_text(encoding="ascii").strip()) not in versions:
                raise RuntimeError("master-key/active-version 指向一个不存在的密钥版本")
            return
        n = (versions[-1] if versions else 0) + 1
        self.write_private(mk / f"v{n}.key", base64.b64encode(secrets.token_bytes(32)))
        active.write_bytes(str(n).encode("ascii"))
        if versions:
            self.rotated.append(f"master-key (v{n})")
            self.restarts.append("deploy/uqp-console")
            self.notes.append(f"master-key：新数据用 v{n} 加密，旧版本 v{versions[-1]} 等仍保留用于解密，"
                              "确认 console 已把旧密文重加密后才能删除旧版本文件。")
        else:
            self.created.append("master-key (v1)")

    # ---- single random values -----------------------------------------------------------------------------
    def value(self, name: str) -> bytes:
        data = (self.dir / "values" / name).read_bytes().strip()
        if not SAFE_VALUE.match(data.decode("ascii", errors="replace")):
            raise RuntimeError(f"values/{name} 含有不允许的字符（只允许字母、数字、- 和 _，至少 16 位）")
        return data

    def ensure_value(self, name: str, rotate: bool) -> None:
        path = self.dir / "values" / name
        existed = path.exists()
        if existed and not rotate:
            return
        if existed and name in KEEP_PREVIOUS:
            self.write_private(path.with_name(f"{name}.previous"), path.read_bytes())
            self.notes.append(f"{name}：旧值留在 values/{name}.previous，部署时 uqp-postgres-setup 用它登录一次并把 PostgreSQL "
                              "改成新值；部署完成前不要再轮换这一项。")
        self.write_private(path, VALUES[name][0]().encode("ascii"))
        if existed:
            self.rotated.append(name)
            self.restarts += VALUES[name][1]
        else:
            self.created.append(name)

    def retire_values(self) -> None:
        for name, reason in RETIRED_VALUES.items():
            path = self.dir / "values" / name
            if path.exists():
                path.unlink()
                self.retired.append(f"{name}（{reason}）")

    def previous_value(self, name: str) -> bytes | None:
        """The value the last rotation replaced (KEEP_PREVIOUS only), or None."""
        if not (self.dir / "values" / f"{name}.previous").exists():
            return None
        return self.value(f"{name}.previous")

    # ---- bundle -------------------------------------------------------------------------------------------
    def secrets_data(self) -> dict[str, dict[str, bytes]]:
        d = self.dir
        ca = (d / "ca.crt").read_bytes()
        fwd, con = self.kids("k"), self.kids("c")
        master = {f"v{v}.key": (d / "master-key" / f"v{v}.key").read_bytes() for v in self.master_versions()}
        master["active-version"] = (d / "master-key" / "active-version").read_bytes().strip()
        postgres = {"superuser-password": self.value("postgres-superuser-password"),
                    "user": b"uqp_admin",
                    "password": self.value("postgres-admin-password")}
        previous_superuser = self.previous_value("postgres-superuser-password")
        if previous_superuser is not None:
            postgres["previous-superuser-password"] = previous_superuser  # uqp-postgres-setup logs in with it once
        return {
            "uqp-gateway-tls": {"tls.crt": (d / "gateway-tls.crt").read_bytes(),
                                "tls.key": (d / "gateway-tls.key").read_bytes(),
                                "server.pem": (d / "gateway-tls.pem").read_bytes(),
                                "ca.crt": ca},
            "uqp-console-tls": {"tls.crt": (d / "console-tls.crt").read_bytes(),
                                "tls.key": (d / "console-tls.key").read_bytes()},
            "uqp-workspace-tls": {"tls.crt": (d / "workspace-tls.crt").read_bytes(),
                                  "tls.key": (d / "workspace-tls.key").read_bytes()},
            **{f"uqp-{n}": {"tls.crt": (d / f"{n}.crt").read_bytes(),
                            "tls.key": (d / f"{n}.key").read_bytes(),
                            "ca.crt": ca} for n in ("relay-a-mtls", "relay-b-mtls")},
            "uqp-forward-sign-private": {f"k{k}{s}": (d / f"k{k}{s}").read_bytes() for k in fwd for s in (".key", ".pem")},
            "uqp-forward-sign-public": {f"k{k}.pem": (d / f"k{k}.pem").read_bytes() for k in fwd},
            "uqp-console-sign-private": {f"c{k}{s}": (d / f"c{k}{s}").read_bytes() for k in con for s in (".key", ".pem")},
            "uqp-console-sign-public": {f"c{k}.pem": (d / f"c{k}.pem").read_bytes() for k in con},
            "uqp-console-master-key": master,
            "uqp-serving-hmac": {"key": self.value("serving-hmac")},
            "uqp-scs-token": {"token": self.value("scs-token")},
            # Each caller mounts only its own key; the console mounts all.
            "uqp-internal-tokens": {"serving": self.value("internal-token-serving"),
                                    "adapter": self.value("internal-token-adapter"),
                                    "workspace": self.value("internal-token-workspace")},
            "uqp-session-secret": {"session-key": self.value("session-key")},
            "uqp-workspace-db-secret": {"user": b"uqp_workspace_app",
                                        "password": self.value("workspace-db-password")},
            "uqp-airflow-secret": {"db-password": self.value("airflow-db-password"),
                                   "api-user": b"uqp_airflow",
                                   "api-password": self.value("airflow-api-password"),
                                   "webserver-secret": self.value("airflow-webserver-secret")},
            "uqp-jupyter-secret": {"token": self.value("jupyter-token")},
            "uqp-redis-secret": {"password": self.value("redis-password")},
            "uqp-postgres-secret": postgres,
            "uqp-trino-secret": {"shared-secret": self.value("trino-shared-secret"),
                                 "rg-db-password": self.value("trino-rg-password")},
            "uqp-console-trino-rg": {**CONSOLE_TRINO_RG, "password": self.value("console-trino-rg-password")},
            "uqp-biz-mysql-secret": {"root-password": self.value("biz-mysql-root-password")},
        }

    def render(self) -> str:
        docs = [configmap("uqp-ca-bundle", {"ca.crt": (self.dir / "ca.crt").read_bytes().decode("ascii")})]
        docs += [secret(name, data) for name, data in self.secrets_data().items()]
        return "\n---\n".join(docs) + "\n"

    def run(self, rotate: set[str]) -> Path:
        self.dir.mkdir(parents=True, exist_ok=True)
        new_ca = self.ensure_ca()
        for name in LEAVES:
            # a new CA invalidates every existing leaf, so they are re-signed with it
            self.ensure_leaf(name, force=new_ca or name in rotate)
        for family in SIGNING:
            self.ensure_signing(family, add_next=family in rotate)
        self.ensure_master_key(rotate="master-key" in rotate)
        for name in VALUES:
            self.ensure_value(name, rotate=name in rotate)
        self.retire_values()
        bundle = self.dir / "00-secrets.yaml"
        self.write_private(bundle, self.render().encode("ascii"))
        return bundle


def b64(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def secret(name: str, data: dict[str, bytes]) -> str:
    lines = ["apiVersion: v1", "kind: Secret", "metadata:", f"  name: {name}", f"  namespace: {NAMESPACE}",
             "type: Opaque", "data:"]
    lines += [f"  {k}: {b64(v)}" for k, v in data.items()]
    return "\n".join(lines)


def configmap(name: str, data: dict[str, str]) -> str:
    lines = ["apiVersion: v1", "kind: ConfigMap", "metadata:", f"  name: {name}", f"  namespace: {NAMESPACE}", "data:"]
    for k, v in data.items():
        lines.append(f"  {k}: |")
        lines += [f"    {line}" for line in v.splitlines()]
    return "\n".join(lines)


# ---- deploy-time check against the cluster -------------------------------------------------------------------
def live_conflicts(live: dict[str, dict[str, bytes]], local: dict[str, dict[str, bytes]]) -> tuple[list[str], list[str]]:
    """Compares the guarded Secrets on the cluster with the local bundle; returns (conflicts, retired).

    A versioned family may gain versions and drop old ones, but a version present on both sides must be identical
    and the newest live one must stay: a .generated lost and re-created, or restored from an older backup, breaks
    one of those. Other keys, such as master-key/active-version, may change. A guarded key may differ only when a
    declared rotation kept the live value as previous-<key>.
    """
    conflicts: list[str] = []
    retired: list[str] = []
    for name, keys in GUARDED.items():
        have, mine = live.get(name) or {}, local.get(name) or {}
        if keys is not None:
            conflicts += [f"{name}/{k}" for k in keys
                          if k in have and have[k] not in (mine.get(k), mine.get(f"previous-{k}"))]
            continue
        versions = {k: int(m.group(1)) for k in have if (m := VERSIONED_KEY.fullmatch(k))}
        newest = max(versions.values(), default=0)
        for k, v in sorted(versions.items()):
            if (k in mine and mine[k] != have[k]) or (k not in mine and v == newest):
                conflicts.append(f"{name}/{k}")
            elif k not in mine:
                retired.append(f"{name}/{k}")
    return conflicts, retired


def fetch_live(context: str, run=subprocess.run) -> dict[str, dict[str, bytes]]:
    """The guarded Secrets as the cluster holds them now; missing ones are left out."""
    res = run(["kubectl", "--context", context, "-n", NAMESPACE, "get", "secret", *GUARDED, "--ignore-not-found", "-o", "json"],
              capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.returncode != 0:
        raise RuntimeError(f"读取集群 {context} 里的 Secret 失败：\n{res.stderr}")
    if not res.stdout.strip():
        return {}
    doc = json.loads(res.stdout)
    items = (doc.get("items") or []) if doc.get("kind") == "List" else [doc]
    return {i["metadata"]["name"]: {k: base64.b64decode(v) for k, v in (i.get("data") or {}).items()} for i in items}


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(errors="replace")  # never fail on a console that cannot show Chinese
    parser = argparse.ArgumentParser(description="生成或轮换本地集群的证书、密钥、token 和数据库密码（已有的一律保留）。")
    parser.add_argument("--dir", type=Path, default=DEFAULT_DIR, help="密钥材料目录（默认 deploy/k8s-local/.generated）")
    parser.add_argument("--rotate", nargs="+", default=[], choices=ROTATABLE, metavar="NAME",
                        help="要更换的项目：" + ", ".join(ROTATABLE))
    parser.add_argument("--check-live", metavar="CONTEXT",
                        help="部署前用：核对这个 kubectl 上下文里正在用的主密钥、console 签发私钥、PostgreSQL 超级用户密码和内部 CA，"
                             "本地的会把它们换掉或丢掉时报错退出")
    args = parser.parse_args(argv)

    gen = Generator(args.dir, find_openssl())
    bundle = gen.run(set(args.rotate))
    print(f"新生成：{', '.join(gen.created) if gen.created else '无（已有的全部保留）'}")
    for item in gen.retired:
        print(f"已删除退役的：{item}")
    if gen.rotated:
        print(f"已轮换：{', '.join(gen.rotated)}")
        for note in gen.notes:
            print(f"  - {note}")
        restarts = sorted(set(gen.restarts))
        if restarts:
            print("下一步：运行 scripts/deploy.sh，然后重启用到它的服务：")
            print(f"  kubectl --context docker-desktop -n uqp rollout restart {' '.join(restarts)}")
    print(f"Secret 清单：{bundle}")
    if args.check_live:
        conflicts, retired = live_conflicts(fetch_live(args.check_live), gen.secrets_data())
        for item in retired:
            print(f"注意：集群里的 {item} 在本地已删除，部署后会从集群移除（旧版本退役）")
        if conflicts:
            print(f"集群里正在用的 {', '.join(conflicts)} 和本地 .generated 里的不一致（或本地没有）。"
                  ".generated 可能丢失、被重新生成或换成了旧备份；继续部署会让已加密的数据源密码、PostgreSQL 数据或已签发的 token 失效。"
                  "请先恢复原来的 .generated 再部署。", file=sys.stderr)
            return 2
        print("已核对集群里正在用的主密钥、签发私钥、PostgreSQL 超级用户密码和内部 CA：本地都保留着")
    return 0


if __name__ == "__main__":
    sys.exit(main())
