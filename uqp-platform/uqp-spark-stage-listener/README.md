# Spark Connect stage CPU listener

Build the Driver JAR against the Spark distribution installed in the Connect pool. The verified combinations are Spark Connect 4.3.0 with Kafka clients 3.9.2 and Spark Connect 4.0.5 with Kafka clients 3.9.1. Both use Scala 2.13 and compile on JDK 17. The build runs the stage attribution tests and produces `target/uqp-spark-stage-listener.jar`. Pass `--output` to keep separate artifacts for different pools. [Apache Spark 4.3.0 release](https://spark.apache.org/releases/spark-release-4-3-0.html) · [Spark 4.3.0 Kafka dependency](https://repo.maven.apache.org/maven2/org/apache/spark/spark-sql-kafka-0-10_2.13/4.3.0/spark-sql-kafka-0-10_2.13-4.3.0.pom)

```sh
python3 build.py --spark-home /opt/spark
```

Apache's Spark 4.3.0 Hadoop binary distribution includes the Connect server. Supply the matching Kafka clients JAR through `--kafka-clients` if it is outside the Spark distribution. Include the resulting plugin, Kafka clients and its runtime dependencies on the Connect Driver classpath. Enable it in the per-pool Spark properties before starting the Driver. Keep any other required listeners in the comma-separated `spark.extraListeners` list. The production-target test used a 4.3.0 Connect Driver and a separate Spark 4.0.5 / Iceberg 1.10.2 archive. Two queries produced 246 and 432 executor CPU milliseconds in Iceberg while the Driver was running, matching independent task totals. [E2E test and performance measurements](../deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)

```properties
spark.extraListeners io.uqp.spark.StageCpuListener
spark.uqp.stageCpu.sourceId prod-a
spark.uqp.stageCpu.sparkPool analytic-pool-a
spark.uqp.stageCpu.bootstrapServers kafka.internal:9093
spark.uqp.stageCpu.topic uqp-spark-stage-cpu
spark.uqp.stageCpu.kafkaProperties /run/secrets/uqp-stage-cpu/producer.properties
```

Use the same source and pool names as the Adapter completion's archive source and Spark pool. Mount the production TLS/SASL client properties in the Driver and grant its principal write access to the dedicated profile topic. The properties file is optional for isolated plaintext tests. Removing the listener from `spark.extraListeners` disables it on the next Driver start.

On each tagged Connect operation the listener collects the Spark-reported CPU nanos of stages actually submitted for that operation. It sums nanos before rounding once to milliseconds. Successful operations with at least one observed stage may produce one version-1 `SPARK_STAGE_CPU` message containing `sourceId`, `sparkPool`, `account`, `queryId` and `sparkExecutorCpuMs`. Operations with failed/retried stages, ambiguous active owners, missing metrics or no observed work are skipped. A reused but unsubmitted stage contributes nothing. Spark accounts for the task work it observes; missing scheduler events or a lost Driver can leave profiles unavailable or incomplete.

The listener stores only query, job and stage state. A Driver tracks up to 4,096 simultaneous operations and 65,536 reference entries per job/stage map. Stale operations expire after six hours, checked on subsequent tagged starts. A bounded 1,024-message queue feeds a single Kafka worker. Kafka delays do not block the Spark listener thread. Kafka delivery failures and queue overflows emit rate-limited warnings, and the shutdown summary includes skipped operations and dropped messages. Monitor external listener-bus drops and compare profile counts against Adapter completions when measuring coverage. The history archive can still receive an Adapter completion when its CPU profile is unavailable.
