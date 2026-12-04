"""Build the standalone Spark usage archive image from checksum-locked JARs."""

import argparse
import hashlib
import shutil
import subprocess
import tempfile
from pathlib import Path
from urllib.request import urlopen


HERE = Path(__file__).resolve().parent
CENTRAL = "https://repo.maven.apache.org/maven2"
# Maven group, artifact, version and SHA-256 (or, for the Iceberg AWS bundle, SHA-512).
# Iceberg's AWS bundle already supplies the AWS SDK v2. Hadoop S3A additionally
# uses the S3 transfer-manager API; it must match the SDK version in that bundle.
LOCK = (
    ("org.apache.iceberg", "iceberg-spark-runtime-4.0_2.13", "1.10.2",
     "7124a5da756f69c815f3f778691167ed00dfd813dde2c26025278aa35f35abb8"),
    ("org.apache.iceberg", "iceberg-aws-bundle", "1.10.2",
     "ee5942e089fdc685389d28724b455c5031e97a628ef332cbb1f43fe226d0225d7c29f6c7669db0a5fa741fe6e693f1f36f94ec69a745baf8062275bbff47b9d6"),
    ("software.amazon.awssdk", "s3-transfer-manager", "2.33.0",
     "bebdf9c498828b8b07117887bf5fb9caa380a67f8406fa7598469e9b5c54cc43"),
    ("org.apache.hadoop", "hadoop-aws", "3.4.1",
     "01334a07e179cae2b7e251f24857f11e3759108c9d6a79dcbe362a4295227da2"),
    ("org.apache.spark", "spark-hadoop-cloud_2.13", "4.0.5",
     "41da369bb12e3d816f5d64404dc05680ff44534033f0aa65274af90f2ae6fae5"),
    ("org.apache.spark", "spark-sql-kafka-0-10_2.13", "4.0.5",
     "01b7d9f88a3b8c7ea5420c5ef590a63766d46054440049c8cddd07eb9e77255d"),
    ("org.apache.spark", "spark-token-provider-kafka-0-10_2.13", "4.0.5",
     "c3bb84a40564bebb5c21bdcd0d75687fcdfc419ce5aae03bd19e6707b01009a6"),
    ("org.apache.kafka", "kafka-clients", "3.9.1",
     "7568b998572d256f0b7bc0afdc1b7a2588b8b08415c62ce314c864a6851ae9d9"),
    ("org.apache.commons", "commons-pool2", "2.12.0",
     "6d3bd18df8410f3e31b031aca582cc109342358a62a2759ebd0c4cdf30d06f8b"),
)


def verify(path, expected):
    digest = hashlib.sha512() if len(expected) == 128 else hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != expected:
        raise ValueError(f"checksum mismatch for {path.name}")


def stage_files(context, cache, offline):
    jars = context / "jars"
    jars.mkdir()
    for group, artifact, version, expected in LOCK:
        name = f"{artifact}-{version}.jar"
        target = jars / name
        cached = cache / name
        if cached.is_file():
            shutil.copyfile(cached, target)
            verify(target, expected)
            continue
        if offline:
            raise FileNotFoundError(f"offline JAR cache missing {name}")
        url = f"{CENTRAL}/{group.replace('.', '/')}/{artifact}/{version}/{name}"
        with urlopen(url, timeout=90) as source, target.open("wb") as dest:
            shutil.copyfileobj(source, dest)
        verify(target, expected)
        # Publish only complete, verified downloads, even if two builds share a cache.
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as part:
            pending = Path(part.name)
        try:
            shutil.copyfile(target, pending)
            pending.replace(cached)
        finally:
            pending.unlink(missing_ok=True)
    for name in ("Dockerfile", "usage_archive.py", "usage_events.py", "jdbc_profile.py", "spark_task_profile.py",
                 "stage_cpu.py", "spark-stage-cpu-history.sql"):
        shutil.copyfile(HERE / name, context / name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True, help="local image tag for this release")
    parser.add_argument("--cache", required=True, type=Path,
                        help="directory of pinned Maven JARs; verified downloads are cached here")
    parser.add_argument("--offline", action="store_true",
                        help="require all JARs in the cache and the pinned Spark base image locally")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    if args.offline:
        base = (HERE / "Dockerfile").read_text(encoding="utf-8").splitlines()[0].split()[1]
        subprocess.run(["docker", "image", "inspect", base], check=True, stdout=subprocess.DEVNULL)
    with tempfile.TemporaryDirectory(prefix="uqp-archive-image-") as tmp:
        context = Path(tmp)
        stage_files(context, args.cache, args.offline)
        subprocess.run(["docker", "build", "--platform", "linux/amd64", "--network=none",
                        "--pull=false", "--tag", args.tag, str(context)], check=True)


if __name__ == "__main__":
    main()
