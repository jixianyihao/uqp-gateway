"""Isolated Spark Connect fixture for SparkScanKafkaTest and real_spark_task_e2e.py.

Start with spark-submit, local[2], a fresh spark.sql.warehouse.dir and the following Spark settings:
spark.eventLog.enabled=true, spark.eventLog.compress=false, spark.eventLog.rolling.enabled=false,
spark.eventLog.dir=<writable log URI>, spark.connect.grpc.binding.port=15002.
Supply a test-only SPARK_CONNECT_AUTHENTICATE_TOKEN. Pass a private writable control directory as
the sole script argument. Run SparkScanKafkaTest once its 'ready' file exists. Save the query's
Kafka completion, then create the 'stop' file to let Spark write the ApplicationEnd event.
"""

import argparse
import time
from pathlib import Path

from pyspark.sql import SparkSession


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("control", type=Path)
    control = parser.parse_args().control
    if not control.is_dir() or any((control / name).exists() for name in ("ready", "stop")):
        raise ValueError("provide a fresh control directory")
    spark = SparkSession.builder.getOrCreate()
    try:
        spark.sql("CREATE TABLE default.fixture_scan USING parquet AS SELECT id FROM range(0,37)")
        context = spark.sparkContext
        context._jvm.org.apache.spark.sql.connect.service.SparkConnectService.start(context._jsc.sc())
        (control / "ready").touch()
        while not (control / "stop").is_file():
            time.sleep(1)
    finally:
        spark.stop()
