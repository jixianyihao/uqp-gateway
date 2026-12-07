"""Build and verify transferable UQP releases from a specific Git commit."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import uuid
import zipfile
from datetime import datetime, timezone
from pathlib import Path


IMAGES = {
    "uqp-gateway": ["/usr/lib/trino-gateway/gateway-ha.jar",
                    "/usr/lib/trino-gateway/plugins/uqp-gateway-plugin-23-SNAPSHOT.jar"],
    "uqp-adapter": ["/app/uqp-adapter.jar"],
    "uqp-console": ["/app/uqp-console.jar"],
    "uqp-usage-meter": ["/app/uqp-usage-meter.jar"],
    "uqp-sql-parser": ["/app/app.py"],
}
PLATFORM = "linux/amd64"
CLI_BUILD = """set -e
mkdir -p /b
tar -C /src --exclude=./trino-gateway --exclude=target --exclude=.generated -cf - . | tar -C /b -xf -
cd /b
mvn -B -ntp -T 1 -pl bd-cli -am package
test ! -e bd-cli/target/classes/uqp-ca.crt
cp bd-cli/target/bd-cli-1.0.0-SNAPSHOT.jar /out/bd-cli.jar
java -jar /out/bd-cli.jar --version
java -jar /out/bd-cli.jar --help >/tmp/cli-help
grep -q -- --access-token /tmp/cli-help
grep -q -- --agent /tmp/cli-help
"""
STOCK_BUILD_SCRIPT = "uqp-platform/deploy/k8s-local/scripts/build.sh"
STOCK_BUILD_COMPONENTS = "gateway,adapter,console,meter,parser"


def run(args, *, capture=False, **kwargs):
    result = subprocess.run([str(a) for a in args], check=True, text=True,
                            encoding="utf-8", errors="replace",
                            stdout=subprocess.PIPE if capture else None, **kwargs)
    return result.stdout.strip() if capture else None


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def save_json(path, obj):
    path.write_text(json.dumps(obj, indent=2) + "\n", encoding="utf-8")


def cli_info(path):
    with zipfile.ZipFile(path) as jar:
        manifest = jar.read("META-INF/MANIFEST.MF").decode()
        if "Main-Class: io.trino.cli.Trino" not in manifest.splitlines():
            raise ValueError("Unexpected CLI main class")
        if any(entry.endswith("uqp-ca.crt") for entry in jar.namelist()):
            raise ValueError("CLI contains an embedded platform CA")
    return {"file": path.name, "bytes": path.stat().st_size, "sha256": sha256(path),
            "mainClass": "io.trino.cli.Trino", "embeddedPlatformCa": False}


def archive_images(path, refs):
    run(["docker", "image", "save", "--platform", PLATFORM, "-o", path, *refs])
    with tarfile.open(path, "r:") as tar:
        entries = json.load(tar.extractfile("manifest.json"))
        index = json.load(tar.extractfile("index.json"))
        manifests = [row["digest"] for row in index["manifests"]]
        archive_refs = [ref for row in entries for ref in row.get("RepoTags", [])]
        if sorted(archive_refs) != sorted(refs) or len(manifests) != len(refs):
            raise ValueError("Image archive does not contain the expected five tagged images")
        selected = {}
        for digest in manifests:
            algo, key = digest.split(":", 1)
            if algo != "sha256" or not re.fullmatch("[a-f0-9]{64}", key):
                raise ValueError("Invalid OCI manifest digest")
            data = tar.extractfile("blobs/sha256/" + key).read()
            if hashlib.sha256(data).hexdigest() != key:
                raise ValueError("Corrupt OCI manifest")
            obj = json.loads(data)
            config = obj["config"]["digest"]
            row = next(r for r in entries if r["Config"] == "blobs/" + config.replace(":", "/"))
            for ref in row["RepoTags"]:
                selected[ref] = {"manifestDigest": digest, "configDigest": config,
                                 "layers": [l["digest"] for l in obj["layers"]]}
    return selected


def toolchain(builder):
    output = run(["docker", "run", "--rm", "--pull", "never", "--network", "none",
                  "--entrypoint", "mvn", builder, "--version"], capture=True)
    maven = re.search(r"Apache Maven ([\w.+-]+)", output)
    java = re.search(r"Java version: ([^,]+), vendor: ([^,]+)", output)
    if not maven or not java:
        raise ValueError("Unable to identify Maven and JDK in the release builder")
    return {"dockerServer": run(["docker", "version", "--format", "{{.Server.Version}}"], capture=True),
            "maven": maven[1], "java": java[1], "jdkVendor": java[2],
            "builderId": run(["docker", "image", "inspect", "--format", "{{.Id}}", builder], capture=True)}


def source_export(repo, rev, work):
    commit = run(["git", "-C", repo, "rev-parse", "--verify", "--end-of-options", rev + "^{commit}"], capture=True)
    tree = run(["git", "-C", repo, "rev-parse", commit + "^{tree}"], capture=True)
    # Export the layout that this commit's build.sh expects, including historical releases.
    gateway_poms = run(["git", "-C", repo, "ls-tree", "--name-only", tree, "--",
                        "trino-gateway/pom.xml", "uqp-platform/trino-gateway/pom.xml"], capture=True).splitlines()
    if not gateway_poms:
        raise ValueError(f"No gateway Maven project in commit {commit}")
    roots = ["uqp-platform"]
    if "trino-gateway/pom.xml" in gateway_poms:
        roots.append("trino-gateway")
    src = work / "source"
    src.mkdir()
    tar_path = work / "source.tar"
    run(["git", "-C", repo, "archive", "--format=tar", "-o", tar_path, commit, "--", *roots])
    with tarfile.open(tar_path) as tar:
        for member in tar:
            if any(segment in {".git", ".generated", "target", "node_modules"} for segment in Path(member.name).parts):
                raise ValueError(f"Generated/private build input is tracked in Git: {member.name}")
            tar.extract(member, path=src, filter="data")
    return src, commit, tree


def image_present(ref):
    return bool(run(["docker", "image", "ls", "--filter", "reference=" + ref, "-q"], capture=True))


def image_info(ref, name):
    local = json.loads(run(["docker", "image", "inspect", ref], capture=True))[0]
    selected = json.loads(run(["docker", "image", "inspect", "--platform", PLATFORM, ref], capture=True))[0]
    if selected["Os"] + "/" + selected["Architecture"] != PLATFORM:
        raise ValueError(f"Wrong platform for {ref}")
    output = run(["docker", "run", "--rm", "--network", "none", "--pull", "never",
                  "--entrypoint", "sha256sum", ref, *IMAGES[name]], capture=True)
    payload = [{"path": line.split(maxsplit=1)[1], "sha256": line.split()[0]} for line in output.splitlines()]
    return {"reference": ref, "localImageId": local["Id"], "platform": PLATFORM,
            "platformManifestDigest": selected.get("Descriptor", {}).get("digest"),
            "runtimeUser": selected["Config"].get("User"), "rootfsDiffIds": selected["RootFS"]["Layers"],
            "verifiedPayload": payload}


def write_checksums(folder):
    inputs = sorted(p for p in folder.iterdir() if p.is_file() and p.name != "SHA256SUMS")
    (folder / "SHA256SUMS").write_bytes("".join(f"{sha256(p)}  {p.name}\n" for p in inputs).encode())


def verify(folder):
    checksums = (folder / "SHA256SUMS").read_text(encoding="ascii").splitlines()
    expected = {}
    for line in checksums:
        match = re.fullmatch(r"([a-f0-9]{64})  ([A-Za-z0-9][A-Za-z0-9._-]*)", line)
        if not match or match[2] in expected or match[2] == "SHA256SUMS":
            raise ValueError("Invalid or duplicate checksum entry")
        expected[match[2]] = match[1]
    allowed = {"release-manifest.json", "bd-cli.jar"} | ({"images.tar"} if (folder / "images.tar").is_file() else set())
    if not allowed <= expected.keys():
        raise ValueError("Required release files are missing from SHA256SUMS")
    for filename, digest in expected.items():
        if sha256(folder / filename) != digest:
            raise ValueError(f"Checksum mismatch: {filename}")
    manifest = json.loads((folder / "release-manifest.json").read_text(encoding="utf-8"))
    cli = cli_info(folder / "bd-cli.jar")
    if any(manifest["cli"].get(key) != value for key, value in cli.items()):
        raise ValueError("CLI does not match manifest")
    refs = {name + ":" + manifest["releaseTag"] for name in IMAGES}
    if {i["reference"] for i in manifest["images"]} != refs or len(manifest["images"]) != len(refs):
        raise ValueError("Unexpected image list")
    listed = set(expected) | {"SHA256SUMS"}
    files = {p.name for p in folder.iterdir() if p.is_file()}
    if files != listed:
        raise ValueError("Checksums do not cover every file in the release folder")
    archive = manifest.get("archive")
    if ("images.tar" in expected) != (archive is not None):
        raise ValueError("Image archive presence differs from manifest")
    if archive is not None and (archive["file"] != "images.tar" or archive["sha256"] != expected.get("images.tar")):
        raise ValueError("Image archive does not match manifest")
    print(f"Verified {len(expected)} files for {manifest['releaseTag']}", flush=True)


def remove_scratch(path, owner, prefix):
    resolved = path.resolve(strict=True)
    if path.is_symlink() or path.is_junction() or resolved.parent != owner.resolve() or not resolved.name.startswith(prefix):
        raise ValueError(f"Unexpected temporary directory: {path}")
    shutil.rmtree(resolved)


def build(args):
    if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}", args.tag):
        raise ValueError("Invalid Docker tag")
    output = args.output.resolve()
    if output.exists():
        raise ValueError(f"Output exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    refs = [name + ":" + args.tag for name in IMAGES]
    if any(image_present(ref) for ref in refs):
        raise ValueError("At least one requested target tag exists")
    started = datetime.now(timezone.utc).isoformat()
    timer = time.monotonic()
    run_id = "uqprel-" + uuid.uuid4().hex
    builder = "uqp-maven-builder:" + run_id
    volume = run_id + "-m2"
    active_lock = None
    own_volume = False
    committed = False
    published = {}
    stage = Path(tempfile.mkdtemp(prefix=".uqp-release-", dir=output.parent))
    work = Path(tempfile.mkdtemp(prefix="uqp-release-work-"))
    try:
        src, commit, tree = source_export(args.repo, args.rev, work)
        print(f"Building {args.tag} from {commit} ({tree})", flush=True)
        docker_src = src / "uqp-platform/deploy/k8s-local/docker"
        run(["docker", "build", "--platform", PLATFORM, "-q", "-t", builder, "-f",
             docker_src / "Dockerfile.builder", docker_src])
        active_lock = run(["docker", "create", "--name", "uqprel-lock-" + args.tag,
                           "--network", "none", "--label", "uqp.release.run=" + run_id, builder, "true"], capture=True)
        if any(image_present(ref) for ref in refs):
            raise ValueError("Final tags appeared while acquiring the release lock")
        run(["docker", "volume", "create", "--label", "uqp.release.run=" + run_id, volume])
        own_volume = True
        if args.seed_cache:
            run(["docker", "volume", "inspect", "--format", "{{.Name}}", args.seed_cache], capture=True)
            seed = ("set -e; tar -C /seed --exclude=repository/io/trino/gateway --exclude=repository/io/uqp "
                    "-cf - repository | tar -C /clean -xf -; test -d /clean/repository; "
                    "test ! -e /clean/repository/io/trino/gateway; test ! -e /clean/repository/io/uqp")
            run(["docker", "run", "--rm", "--network", "none", "--pull", "never",
                 "--mount", f"type=volume,source={args.seed_cache},target=/seed,readonly",
                 "--mount", f"type=volume,source={volume},target=/clean", "--entrypoint", "sh", builder, "-c", seed])
        env = dict(os.environ, DOCKER_DEFAULT_PLATFORM=PLATFORM)
        run(["bash", STOCK_BUILD_SCRIPT, "--only", STOCK_BUILD_COMPONENTS,
             "--tag", run_id, "--builder", builder, "--m2-volume", volume], cwd=src, env=env)
        run(["docker", "run", "--rm", "--pull", "never", "--platform", PLATFORM,
             "--mount", f"type=bind,source={src / 'uqp-platform'},target=/src,readonly",
             "--mount", f"type=volume,source={volume},target=/root/.m2",
             "--mount", f"type=bind,source={stage},target=/out",
             "--entrypoint", "sh", builder, "-c", CLI_BUILD])
        cli = cli_info(stage / "bd-cli.jar")
        built = []
        for name, ref in zip(IMAGES, refs):
            staged_ref = name + ":" + run_id
            info = image_info(staged_ref, name)
            if image_present(ref):
                raise ValueError(f"Refusing to replace existing tag {ref}")
            run(["docker", "image", "tag", staged_ref, ref])
            published[ref] = info["localImageId"]
            info["reference"] = ref
            built.append(info)
        receipt = {"formatVersion": 1, "releaseTag": args.tag, "source": {"commit": commit, "tree": tree},
                   "startedAt": started, "toolchain": toolchain(builder),
                   "images": built, "cli": cli}
        if args.save_images:
            output_tar = stage / "images.tar"
            archive = archive_images(output_tar, refs)
            for image in built:
                entry = archive[image["reference"]]
                if image["platformManifestDigest"] and entry["manifestDigest"] != image["platformManifestDigest"]:
                    raise ValueError(f"Archived manifest differs for {image['reference']}")
                image["archived"] = entry
            receipt["archive"] = {"file": "images.tar", "bytes": output_tar.stat().st_size, "sha256": sha256(output_tar)}
        receipt["builtAt"] = datetime.now(timezone.utc).isoformat()
        receipt["elapsedSeconds"] = round(time.monotonic() - timer, 3)
        save_json(stage / "release-manifest.json", receipt)
        write_checksums(stage)
        verify(stage)
        stage.rename(output)
        committed = True
        print(f"Published local release {output}", flush=True)
    finally:
        if not committed:
            for ref, image_id in published.items():
                if image_present(ref) and run(["docker","image","inspect","--format","{{.Id}}",ref],capture=True) == image_id:
                    subprocess.run(["docker","image","rm","--no-prune",ref],check=False)
        if active_lock:
            subprocess.run(["docker","rm",active_lock],check=False)
        removable = [name + ":" + run_id for name in IMAGES] + [builder]
        for ref in removable:
            if image_present(ref):
                subprocess.run(["docker","image","rm","--no-prune",ref],check=False)
        if own_volume:
            subprocess.run(["docker","volume","rm",volume],check=False)
        remove_scratch(work, Path(tempfile.gettempdir()), "uqp-release-work-")
        if not committed:
            remove_scratch(stage, output.parent, ".uqp-release-")


def main():
    if sys.version_info < (3, 12):
        sys.exit("UQP release requires Python 3.12 or newer")
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command",required=True)
    make = commands.add_parser("build")
    make.add_argument("--repo",type=Path,default=Path.cwd())
    make.add_argument("--rev",required=True,help="Exact commit or tag to archive with git")
    make.add_argument("--tag",required=True,help="New local service image tag")
    make.add_argument("--output",type=Path,required=True,help="New release directory")
    make.add_argument("--seed-cache",help="Optional existing Docker Maven volume to read third-party dependencies from")
    make.add_argument("--save-images",action="store_true",help="Write one portable linux/amd64 images.tar")
    check = commands.add_parser("verify")
    check.add_argument("directory",type=Path)
    args = parser.parse_args()
    if args.command == "verify":
        verify(args.directory)
    else:
        build(args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError, tarfile.TarError, zipfile.BadZipFile) as error:
        sys.exit(str(error))
