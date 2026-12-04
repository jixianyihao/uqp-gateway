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
                        help="3.9.1 driver JAR, if not already installed in Spark's jars/")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    jars = args.spark_home / "jars"
    if not (jars / "spark-connect_2.13-4.0.5.jar").is_file():
        parser.error("Spark Connect 4.0.5 (Scala 2.13) is required")
    classpath = str(jars / "*")
    if args.kafka_clients:
        classpath += os.pathsep + str(args.kafka_clients)
    src = root / "src/main/java"
    test = root / "src/test/java"
    target = root / "target/uqp-spark-stage-listener.jar"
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
    print(target)


if __name__ == "__main__":
    main()
