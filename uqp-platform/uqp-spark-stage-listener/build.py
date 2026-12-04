"""Build the Driver plugin against the selected Spark installation (JDK 17+)."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--spark-home", type=Path, default=Path(os.environ.get("SPARK_HOME", "/opt/spark")))
    parser.add_argument("--kafka-clients", type=Path,
                        help="matching Kafka client JAR, if not already installed in Spark's jars/")
    parser.add_argument("--output", type=Path,
                        help="write the JAR here to preserve builds for a different Spark version")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    jars = args.spark_home / "jars"
    versions = [version for version in ("4.0.5", "4.3.0")
                if (jars / f"spark-connect_2.13-{version}.jar").is_file()
                and (jars / f"spark-core_2.13-{version}.jar").is_file()]
    if len(versions) != 1:
        parser.error("supply one Spark distribution with matching Connect/core JARs (4.0.5 or 4.3.0, Scala 2.13)")
    classpath = str(jars / "*")
    if args.kafka_clients:
        classpath += os.pathsep + str(args.kafka_clients)
    src = root / "src/main/java"
    test = root / "src/test/java"
    target = args.output.resolve() if args.output else root / "target/uqp-spark-stage-listener.jar"
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as work:
        classes = Path(work) / "classes"
        classes.mkdir()
        subprocess.run(["javac", "--release", "17", "-classpath", classpath, "-d", classes,
                        *sorted(src.rglob("*.java"))], check=True)
        artifact = Path(work) / "listener.jar"
        subprocess.run(["jar", "--create", "--file", artifact, "-C", classes, "."], check=True)
        runtime = str(classes) + os.pathsep + classpath
        subprocess.run(["javac", "--release", "17", "-classpath", runtime, "-d", classes,
                        *sorted(test.rglob("*.java"))], check=True)
        subprocess.run(["java", "-ea", "-classpath", runtime, "io.uqp.spark.StageCpuTrackerTest"], check=True)
        os.replace(artifact, target)
    print(f"Built and tested {target} with Spark {versions[0]}")


if __name__ == "__main__":
    main()
