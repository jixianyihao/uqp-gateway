"""Benchmark a real Spark Connect Driver against a separate two-core standalone executor.

Run with Python 3.10+ and Docker, after building the stage listener JAR. The Spark image must
include Spark Connect, kafka-clients and a JDK. The isolated
network publishes no host ports. Every block starts a new Driver and executor.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
from pathlib import Path
import shutil
import statistics
import subprocess
import time
import uuid


HERE = Path(__file__).resolve().parent
DEFAULT_JAR = HERE.parents[2] / "uqp-spark-stage-listener/target/uqp-spark-stage-listener.jar"
TOPIC = "uqp-spark-stage-cpu"


def docker(*args, check=True, timeout=300):
    result = subprocess.run(["docker", *map(str, args)], capture_output=True, text=True,
                            encoding="utf-8", errors="replace", timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"docker {args[0]} failed: {(result.stdout + result.stderr)[-4800:]}")
    return result


def bind(path, destination, readonly=True):
    return ["--mount", f"type=bind,source={path},target={destination}" + (",readonly" if readonly else "")]


def percentile(values, fraction):
    return sorted(values)[math.ceil(len(values) * fraction) - 1]  # nearest rank


def summary(blocks):
    samples = [ms for b in blocks for ms in b["queryMs"]]
    cpu = sum(b["driverUserPlusSystemTicks"] / b["driverTicksPerSecond"] for b in blocks)
    return {"queries": len(samples), "p50Ms": statistics.median(samples), "p95Ms": percentile(samples, .95),
            "driverCpuMsPerQuery": 1000 * cpu / len(samples),
            "driverAverageCores": cpu / sum(b["windowSeconds"] for b in blocks)}


class Run:
    def __init__(self, args):
        self.args = args
        self.network = "uqp-stage-bench-" + uuid.uuid4().hex[:12]
        self.containers = set()
        self.broker = self.network + "-broker"
        self.worker = self.network + "-worker"

    def start(self, role, image, options, command=()):
        name = self.network + "-" + role
        docker("run", "-d", "--name", name, "--network", self.network, "--network-alias", role,
               *options, image, *command)
        self.containers.add(name)
        return name

    def remove(self, name):
        if name in self.containers:
            try:
                docker("rm", "-f", "-v", name)
            finally:
                self.containers.discard(name)

    def wait_log(self, name, marker):
        for _ in range(100):
            inspect = docker("inspect", "-f", "{{.State.Running}}", name).stdout.strip()
            logs = docker("logs", "--tail", "150", name)
            output = logs.stdout + logs.stderr
            if inspect != "true":
                raise RuntimeError(f"{name} exited during startup: {output[-4000:]}")
            if marker in output:
                return
            time.sleep(1)
        raise TimeoutError(f"Waiting for {marker!r}: {output[-4000:]}")

    def setup(self):
        args = self.args
        self.start("broker", args.kafka_image, ["--cpus", "1", "-e", "KAFKA_NODE_ID=1", "-e",
                   "KAFKA_PROCESS_ROLES=broker,controller", "-e",
                   "KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093", "-e",
                   "KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://broker:9092", "-e",
                   "KAFKA_CONTROLLER_QUORUM_VOTERS=1@broker:9093", "-e",
                   "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER", "-e",
                   "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT", "-e",
                   "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "-e", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0"])
        self.wait_log(self.broker, "Kafka Server started")
        docker("exec", self.broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
               "--create", "--topic", TOPIC, "--partitions", "1", "--replication-factor", "1")
        spark_class = "/opt/spark/bin/spark-class"
        common = ["--entrypoint", spark_class]
        master = self.start("master", args.spark_image, ["--cpus", "1", *common],
                            ["org.apache.spark.deploy.master.Master", "--host", "master", "--port", "7077"])
        self.wait_log(master, "ALIVE")
        self.start("worker", args.spark_image, ["--cpus", "2", "--memory", "3g", *common],
                   ["org.apache.spark.deploy.worker.Worker", "--host", "worker", "--cores", "2", "--memory", "1536m",
                    "--work-dir", "/tmp/spark-work", "spark://master:7077"])
        self.wait_log(self.worker, "Successfully registered")
        source = HERE / "benchmark_stage_listener_client.java"
        classes = args.output / "classes"
        classes.mkdir()
        docker("run", "--rm", "--network", "none", *bind(source, "/tmp/client.java"),
               *bind(classes, "/build", False), "--entrypoint", "javac", args.spark_image,
               "-cp", "/opt/spark/jars/*", "-d", "/build", "/tmp/client.java")

    def kafka_ids(self):
        # The benchmark owns this one-partition topic. Read up to the observed end without a consumer group.
        endpoint = ["--bootstrap-server", "broker:9092"]
        text = docker("exec", self.broker, "/opt/kafka/bin/kafka-get-offsets.sh", *endpoint,
                      "--topic", TOPIC, "--time", "latest").stdout.strip()
        count = int(text.split(":")[-1])
        if not count:
            return {}
        result = docker("exec", self.broker, "/opt/kafka/bin/kafka-console-consumer.sh", *endpoint,
                        "--topic", TOPIC, "--partition", "0", "--offset", "0", "--max-messages", count,
                        "--timeout-ms", "15000")
        messages = [json.loads(line) for line in result.stdout.splitlines() if line.strip()]
        return {m["queryId"]: m["sparkExecutorCpuMs"] for m in messages
                if m["recordType"] == "SPARK_STAGE_CPU" and m["sourceId"] == "bench"
                and m["sparkPool"] == "bench-pool" and m["account"] == "bench-account"}

    def measure(self, index, mode):
        args = self.args
        conf = ["spark.driver.host=driver", "spark.driver.bindAddress=0.0.0.0",
                "spark.cores.max=2", "spark.executor.cores=2", "spark.executor.memory=1g",
                "spark.ui.enabled=false", "spark.sql.adaptive.enabled=false", "spark.sql.shuffle.partitions=2",
                "spark.sql.catalogImplementation=in-memory", "spark.sql.warehouse.dir=/tmp/bench-warehouse",
                "spark.connect.grpc.binding.port=15002", "spark.uqp.stageCpu.sourceId=bench",
                "spark.uqp.stageCpu.sparkPool=bench-pool", "spark.uqp.stageCpu.bootstrapServers=broker:9092",
                f"spark.uqp.stageCpu.topic={TOPIC}"]
        options = ["--cpus", "2", "--memory", "3g", "--entrypoint", "/opt/spark/bin/spark-submit"]
        if args.jar.is_file():
            options += bind(args.jar, "/bench/listener.jar")
        submit = ["--master", "spark://master:7077", "--driver-memory", "1536m"]
        if args.jar.is_file():
            submit += ["--driver-class-path", "/bench/listener.jar"]
        if mode == "on":
            conf.append("spark.extraListeners=io.uqp.spark.StageCpuListener")
        for c in conf:
            submit += ["--conf", c]
        submit += ["--class", "org.apache.spark.sql.connect.service.SparkConnectServer", "spark-internal"]
        driver = self.start("driver", args.spark_image, options, submit)
        try:
            self.wait_log(driver, "Spark Connect server started at:")
            ticks = docker("exec", driver, "getconf", "CLK_TCK").stdout.strip()
            source = args.output / "classes"
            client_start = datetime.now(timezone.utc).isoformat()
            sample = docker("run", "--rm", "--cpus", "1", "--pid", f"container:{driver}",
                            "--network", self.network, *bind(source, "/bench/classes"),
                            "--entrypoint", "java", args.spark_image, "-cp", "/bench/classes:/opt/spark/jars/*",
                            "StageBenchmarkClient", index, args.warmup, args.queries, ticks, timeout=900)
            output = next(line for line in sample.stdout.splitlines() if line.startswith("BENCHMARK_RESULT="))
            block = json.loads(output.split("=", 1)[1])
            top = docker("top", self.worker, "-eo", "pid,args").stdout
            if "org.apache.spark.executor.CoarseGrainedExecutorBackend" not in top:
                raise RuntimeError("A separate executor JVM on the worker was not observed")
            cpu_by_id = self.kafka_ids()
            measured = {qid: cpu_by_id[qid] for qid in block["queryIds"] if qid in cpu_by_id}
            block.update(index=index, mode=mode, kafkaCpuMs=measured, separateExecutorJvm=True,
                         clientStartedAtUtc=client_start)
            block["summary"] = summary([block])
            print(f"block {index} {mode}: {block['summary']}; Kafka={len(measured)}/{args.queries}", flush=True)
            if (mode == "on") != bool(measured):
                raise RuntimeError("Kafka observation does not agree with listener configuration")
            return block
        finally:
            logs = docker("logs", driver)
            (args.output / f"driver-{index}-{mode}.log").write_text(logs.stdout + logs.stderr, encoding="utf-8")
            self.remove(driver)

    def execute(self):
        args = self.args
        docker("network", "create", "--internal", self.network)
        try:
            self.setup()
            release = docker("exec", self.worker, "cat", "/opt/spark/RELEASE").stdout.splitlines()[0]
            info = {"clock": "Linux Driver JVM PID 1 user+system ticks; child processes excluded",
                    "protocol": "Spark Connect ExecutePlan through final response, fresh session per query, concurrency 1",
                    "cpuWindow": "All measured RPCs plus per-query ReleaseSession; excludes warmup, startup and Kafka inspection",
                    "p95": "Nearest-rank; raw latency from ExecutePlan through final response before ReleaseSession",
                    "resources": {"driverCpuLimit": 2, "driverHeap": "1536m", "workerCpuLimit": 2,
                                  "executorCores": 2, "executorHeap": "1g", "clientCpuLimit": 1},
                    "sqlResultCheck": "16 rows per query", "warmupPerBlock": args.warmup,
                    "sparkDistribution": release,
                    "jarSha256": hashlib.sha256(args.jar.read_bytes()).hexdigest() if args.jar.is_file() else None,
                    "sparkImage": docker("image", "inspect", "-f", "{{.Id}}", args.spark_image).stdout.strip(),
                    "kafkaImage": docker("image", "inspect", "-f", "{{.Id}}", args.kafka_image).stdout.strip(),
                    "blocks": []}
            for index, mode in enumerate(args.order, start=1):
                info["blocks"].append(self.measure(index, mode))
                info["summary"] = {name: summary([b for b in info["blocks"] if b["mode"] == name])
                                   for name in dict.fromkeys(b["mode"] for b in info["blocks"])}
                if len(info["summary"]) == 2:
                    off, on = (info["summary"][mode] for mode in ("off", "on"))
                    info["onMinusOff"] = {k: {"absolute": on[k] - off[k], "percent": (on[k] / off[k] - 1) * 100}
                                           for k in ("p95Ms", "driverCpuMsPerQuery", "driverAverageCores")}
                (args.output / "result.json").write_text(json.dumps(info, indent=2), encoding="utf-8")
        finally:
            for name in list(self.containers):
                self.remove(name)
            docker("network", "rm", self.network)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="New output directory")
    parser.add_argument("--jar", type=Path, default=DEFAULT_JAR)
    parser.add_argument("--spark-image", default="uqp-usage-archive:query-resources-20261203")
    parser.add_argument("--kafka-image", default="apache/kafka:3.9.0")
    parser.add_argument("--order", nargs="+", choices=["off", "on"], default=["off", "on", "on", "off"])
    parser.add_argument("--warmup", type=int, default=24)
    parser.add_argument("--queries", type=int, default=60)
    args = parser.parse_args()
    args.jar = args.jar.resolve()
    args.output = args.output.resolve()
    if (args.queries < 1 or args.warmup < 1 or ("on" in args.order and not args.jar.is_file())):
        parser.error("Require positive counts and a built listener JAR for listener-on blocks")
    args.output.mkdir(parents=True, exist_ok=False)
    if args.jar.is_file():
        measured_jar = args.output / "listener.jar"
        shutil.copyfile(args.jar, measured_jar)
        args.jar = measured_jar
    Run(args).execute()
