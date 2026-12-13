# 持久化查询用量

归档作业根据已接入的完成事件生成 Iceberg 明细，记录查询、租户、入口和资源消耗。当前分析网关执行 Trino SQL，外部数据库通过 Trino Catalog 访问时按 Trino 查询计量。在线 Meter 按完成事件更新 Redis 用量，归档保留期由表和对象存储决定。

**先确认事件来源。** 下表和后文保留旧版 Adapter、在线入口和跨版本补录的字段说明，用于解释存量数据。当前核心部署不包含这些代理。Workspace 直连 Spark Connect 与企业 Airflow 调度的 Kubernetes Spark 有各自的执行记录。核实实际投递和运行标识关联后，才能统计其用量，不能从旧代理的占用时长推算。详见[平台架构](../../../docs/unified-query-gateway-design.md#architecture-overview)。

| 来源 | 用量含义 | 恢复途径 |
| --- | --- | --- |
| Trino coordinator 的完成事件 | 引擎统计的 CPU 毫秒，包含实际消耗了 CPU 的失败查询 | 原有 Kafka listener；再启用独立 HTTP listener 向 S3 留存收据 |
| 历史 Spark Proxy（`uqp-spark-adapter`）的完成事件 | Adapter 记录的占用毫秒，可包含等待或拉取结果的时间 | 历史 Kafka 审计或已留存的独立 HTTPS 收据 |
| 历史直连 MySQL、Doris、ClickHouse 和在线服务流量 | 保存实际可观察的资源指标，`meter`、`usage_ms` 留空 | 对应引擎的 Kafka 完成事件和独立 HTTPS 收据 |

多次收到同一 `(source_id, engine, query_id)` 只记一笔。老事件缺少的租户、资源指标等可由同一查询的可信记录补齐。两个非空值有分歧会中止该批，保留原值和可重试进度。旧记录的租户保持 NULL，直到有当时的凭据可以确定归属。

## 指标口径与历史升级

字段值为 `NULL` 表示源头没有报告；真实的 `0` 会落成整数零。同一查询可能有多种输入或输出字节值，分别用于衡量存储读取、算子处理、数据库执行和 Adapter 分页。汇总时按引擎和指标分别统计，同时保留有值查询数。

| 观察点 | 字段与单位 | 如何解释 |
| --- | --- | --- |
| Trino 引擎输入 | `physical_input_rows/bytes`、`processed_input_rows/bytes` | connector 报告的物理输入，以及引擎报告的已处理输入；两者各有行数与字节数 |
| 引擎输出和写表 | `output_rows/bytes`、`written_rows/bytes` | 返回结果与写入目标表分列；具体字节口径按引擎。ClickHouse 可通过下述原生日志补齐 |
| 引擎计算 | `cpu_ms`、`execution_ms`、`wall_ms`、`queued_ms` | CPU、引擎执行、总历时、排队时间分别记录。Trino 另有 `peak_user_memory_bytes` 与 `spilled_bytes`。Adapter 的 `wall_ms` 为提交到终态的耗时 |
| 四种 Adapter 的结果 | `adapter_result_rows`、`adapter_result_bytes` | 成功进入 Adapter 缓冲区的行及按 UTF-8 行 JSON 加分隔符计的字节，可包含客户端尚未取走的行；分页重试不会再算一次。实际 HTTP 流量受分页包装、压缩及重试影响 |
| Spark Connect 扫描 | `spark_scan_output_rows`、`spark_scan_file_bytes` | 可信扫描算子的输出行数、选中文件长度。过滤条件、压缩、列裁剪等均可使所选文件大小与真实读取量不同 |
| Spark 任务进度 | `spark_observed_stage_input_bytes` | 根据 Connect 实际报告的阶段进度按阶段去重。进度消息可以缺失。查询的 `usage_ms` 仍表示占用时长 |
| Spark 执行器 | `spark_executor_cpu_ms`、`spark_task_input_rows`、`spark_task_input_bytes` | 可选从完整 Spark 事件日志按查询汇总实际 task CPU 纳秒、输入行和字节。CPU 仅覆盖执行器任务；不会把 driver 用时或墙钟时间加进去 |
| ClickHouse 服务端 | `backend_query_id`，可补充 `processed_input_*`、`output_*`、`written_*`、`execution_ms`、`cpu_ms` | 通过 JDBC 执行语句的原生查询 ID 关联发起节点的 `system.query_log`。read_bytes 属于表处理字节；CPU 需要有用户态和系统态两项计数 |
| Doris、MySQL 服务端 | `doris_scan_rows`、`doris_scan_bytes` 或 `mysql_rows_examined`，以及可用的 `output_rows`、`cpu_ms`、`execution_ms` | 按受信任的 JDBC 跟踪 ID 补充。MySQL examined rows 是服务器检查的行数，其标准语句事件没有物理读取字节 |

**升级顺序。** 在指定历史表授权 ALTER，暂停旧归档并等活动 Job 退出，更新镜像和收据服务，再启动新版归档。写者识别 v1 后通过 Iceberg 元数据变更增加可空列、放宽未计费查询的字段约束，最后将表属性 `uqp.usage.schema-version` 改为 `2`。已有查询 ID 和用量保留，重试可继续尚未完成的 v1 迁移。旧写者无法写入 v2。原 checkpoint 继续向前消费；有旧 Kafka 原文或保留指标的独立终态时，按下节回放补齐历史。旧精简收据中未保存的扫描量保持未知。

### ClickHouse 原生日志补录

用只读运维账号在该 CID 的各个发起节点读取 `system.query_log`，按 UTC 窗口导出终态。提供的 SQL 只选择计数、范围标识和引擎查询 ID。查询日志是异步写入的，迟到时可重跑重叠窗口。只取初始查询，避免把各副本的子查询再累加一遍。服务器没有同时报告用户态和系统态 CPU 时间时，导出的 CPU 保持为空。[导出 SQL](clickhouse-profile.sql) · [ClickHouse 字段定义](https://clickhouse.com/docs/operations/system-tables/query_log)

```sh
clickhouse-client --config-file /run/secrets/clickhouse-readonly.xml \
  --param_source_id=prod-a --param_cid=60 \
  --param_since='2026-12-03 00:00:00' --param_until='2026-12-04 00:00:00' \
  --queries-file clickhouse-profile.sql > profiles.jsonl
```

将导出文件放到该来源的专用补录路径。确认常规归档已收到 Adapter 完成事件，暂停同表写者，再运行下列命令。作业按来源、CID、引擎及 `backend_query_id` 精确关联，只更新既有行。同一原生 ID 对应多个平台查询时会报错；找不到原始完成事件时报告 unmatched 数，可在完成事件入库后重跑。

```sh
/opt/spark/bin/spark-submit --master 'local[2]' --properties-file /etc/uqp/archive/spark-defaults.conf \
  /opt/uqp/usage-archive/usage_archive.py jdbc-profile --engine CLICKHOUSE --source-id prod-a --cid 60 \
  --table ice.billing.usage_history --input s3a://uqp-ops/trusted-profiles/prod-a/clickhouse/60/
```

### Spark Connect 在线 stage CPU

平台查询带有 `uqp-<queryId>` 标签。对于成功且有实际计算 stage 的查询，可在 Connect 服务运行时用 Driver listener 采集 executor CPU。它将该查询实际提交的 stage CPU 纳秒累加一次，再换算为毫秒，最多向 Kafka 写一条 v1 `SPARK_STAGE_CPU` 消息，包含 `sourceId`、`sparkPool`、`account`、`queryId`、`sparkExecutorCpuMs`。归档将 CPU 与 Adapter 记录的占用时长按查询关联，默认每五分钟消费一次。[租户池接入](../k8s-production/README.md#external-spark)

<a id="spark-listener-build"></a>

#### 构建并接入 Driver listener

由租户 Spark 池维护人从本目录运行下列命令。构建脚本支持 Scala 2.13 的 Spark Connect 4.3.0 和 4.0.5。使用 JDK 17 或更高版本，取与池一致的 Spark 发行包。Kafka clients 对应版本分别为 3.9.2 和 3.9.1，JAR 未包含在 Spark 的 `jars/` 时通过 `--kafka-clients` 指定。[构建脚本](../../uqp-spark-stage-listener/build.py)

```sh
python3 ../../uqp-spark-stage-listener/build.py --spark-home /opt/spark
```

脚本运行 stage 归属测试，并生成 `../../uqp-spark-stage-listener/target/uqp-spark-stage-listener.jar`。多版本池用 `--output` 分别保存产物。将该 JAR、Kafka clients 及其运行时依赖加入 Connect Driver 的 classpath，在该池的 Spark 配置中设置以下属性。已有 `spark.extraListeners` 时用逗号追加监听器。排空并重启 Driver 后生效，停用时从列表移除并再次重启。

```properties
spark.extraListeners io.uqp.spark.StageCpuListener
spark.uqp.stageCpu.sourceId prod-a
spark.uqp.stageCpu.sparkPool analytic-pool-a
spark.uqp.stageCpu.bootstrapServers kafka.internal:9093
spark.uqp.stageCpu.topic uqp-spark-stage-cpu
spark.uqp.stageCpu.kafkaProperties /run/secrets/uqp-stage-cpu/producer.properties
```

`sourceId` 和 `sparkPool` 必须与归档来源及 Adapter 完成事件中的池名一致。按公共 Kafka 的接入要求给 Driver 挂载生产客户端属性文件。Listener 会跳过失败、重试、无可观察工作、归属不明或指标缺失的查询。复用上游 stage 且本次未提交任务时，该 stage 不计入本次 CPU。

每个 Driver 最多跟踪 4,096 个并发操作，job、stage 引用映射各容纳 65,536 个条目。超过六小时的陈旧操作在后续带标签的查询开始时清理。单个后台发布线程通过 1,024 条有界队列异步写 Kafka。队列满或发布失败会丢弃汇总并记录 `Dropped UQP stage CPU summaries`，关闭时另报告跳过与丢弃数。Kafka 冷启动可能超过默认的 `max.block.ms=1000`，可在 producer 属性文件中设 `max.block.ms=10000`。对照 Adapter 完成数、CPU 记录数及 Spark listener 队列丢弃数核对覆盖率。

在隔离环境运行[端到端探针](tests/real_stage_cpu_e2e.py)，用 `--connect-image` 和 `--expect-connect-version` 指向目标池相同版本的 Connect 镜像，用 `--spark-image` 指向归档镜像。按查询 ID 和 Adapter `/livez` 核实查询归属，对照原生 stage 汇总、Kafka 和 Iceberg 读数。用[性能对照脚本](tests/benchmark_stage_listener.py)单独比较启停监听器时的查询 P95 和 Driver CPU，该脚本的 `--spark-image` 使用 Connect 镜像。两个探针均以 `--jar` 指向该池编译件，以 `--output` 指向新的输出目录。

#### 归档并读取 CPU 指标

启用前向公共 Kafka 管理方申请该来源的专用主题、Driver 的写权限及归档账号的读权限。在 `uqp-usage-archive-settings` 中配置下列变量，由现有归档 CronJob 消费。为每个输入保留独立的持久 checkpoint。共享主题的所有写者必须处于同一信任边界；单池独立授权可配专用主题和 `UQP_STAGE_CPU_POOL`。

```properties
UQP_STAGE_CPU_TABLE=ice.billing.spark_stage_cpu
UQP_STAGE_CPU_CHECKPOINT=s3a://uqp-ops/checkpoints/prod-a/spark-stage-cpu
UQP_STAGE_CPU_TOPIC=uqp-spark-stage-cpu
```

读取时从 `usage_history` 左连接指标表，按照 `source_id`、`spark_pool`、`account`、`query_id` 匹配 `SPARK` 查询。指标总值具有幂等语义，CPU 先于完成事件到达也能在后续读取时匹配。租户和 CID 以基础明细为准。未启用、已识别的事件缺失或归属不明确的查询保留空值，报表可用 `COUNT(spark_executor_cpu_ms)` 报告覆盖数。如果 Spark 的共享监听队列在高压下丢掉一整个 job 的事件，监听器也可能低估该查询的 CPU；应同时观察队列丢弃计数。指标只覆盖执行器计算，Driver CPU 和等待客户端取数的时间分别观测。下方的完整应用日志补录仍可用于任务输入或专项核对。

```sql
SELECT h.query_id, h.tenant, h.cid, h.usage_ms,
       coalesce(h.spark_executor_cpu_ms, c.spark_executor_cpu_ms) AS spark_executor_cpu_ms
FROM ice.billing.usage_history h
LEFT JOIN ice.billing.spark_stage_cpu c
  ON h.source_id = c.source_id AND h.spark_pool = c.spark_pool
 AND h.account = c.account AND h.query_id = c.query_id
WHERE h.engine = 'SPARK' AND h.ended_at >= TIMESTAMP '2026-12-01 00:00:00'
```

完整报告列可直接使用随归档镜像分发的 [Spark SQL 关联模板](spark-stage-cpu-history.sql)，其中包含按查询日期裁剪指标分区的条件。

### Spark 执行器与任务输入

需要用完整应用日志核对执行器 CPU 或补充 task 输入时，在租户自己的 Spark Connect 集群开启 `spark.eventLog.enabled=true`，使 `spark.eventLog.dir` 指向允许持久写入的目录。日志可能包含 SQL 和执行计划，限制读者并制定原始日志保留期。等一个 application attempt 正常关闭后，用原生的单份有序 JSONL；如启用了分段或压缩，应先按分段顺序无损解压合并到受限临时目录。

```sh
/opt/spark/bin/spark-submit --master 'local[2]' --properties-file /etc/uqp/archive/spark-defaults.conf \
  /opt/uqp/usage-archive/usage_archive.py spark-task-profile --source-id prod-a --cid 30 \
  --table ice.billing.usage_history --event-log s3a://uqp-ops/trusted-profiles/prod-a/spark/app-attempt.jsonl
```

与常规写者错开运行。导入器通过 Connect operation 真实标签匹配 job、stage 和 task，按任务汇总原生 `Executor CPU Time`、`Input Metrics.Records Read`、`Bytes Read`。出现不完整日志、任务重试、推测执行或无法归属的共享 stage 时，可能拒绝输入或跳过该查询；不分摊一个 stage 的用量给多个查询。只能为同来源、CID 和查询 ID 的既有 Spark 明细补值。代价是一份完整事件日志的顺序扫描和重建关联所需的内存，日志越大、原生指标入账越晚。

### Doris 与 MySQL 原生审计

将生产 ConfigMap `uqp-production-settings` 的 `UQP_JDBC_RESOURCE_TRACE_ENABLED` 设为 `true`，滚动更新对应的 DB Proxy（`uqp-db-adapter`）。启用后，它在提交给 Doris/MySQL 的用户 SQL 最前面放置平台生成的 `/*uqp:<queryId>*/`，并在后端已响应后把 `jdbc_trace_id` 记入完成事件。正常执行路径无需额外查询。使用这个选项会改变服务端见到的 SQL 文本，需要用现场代理、日志保留长度、语句归一化与预处理设置验证标记仍在。只有平台专用数据库账号的事件可以用于补录，每个 CID 的来源和数据库账号应可唯一确定。

| 引擎 | 导出位置及要求 | 能恢复的指标 |
| --- | --- | --- |
| Doris | 开启 FE 内置审计写入 `__internal_schema.audit_log`，覆盖全部发起 FE，按 FE 时区给出时间窗；审计异步到达，使用重叠窗口 | 实际 scan_rows、scan_bytes、return_rows、query_time、可用的 cpu_time_ms |
| MySQL | 启用 Performance Schema 语句历史长环、所需 statement instruments 与 CPU 采样。在记录被覆盖、原连接从 `threads` 消失前，按专用账号采集 | ROWS_EXAMINED、ROWS_SENT、语句时间及可用的 CPU_TIME。物理读取字节保持 NULL |

在只读运维连接中先设定字符串 `@source_id`、`@cid` 和 `@resource_account`；Doris 同时设置 `@since`、`@until`。使用 `mysql --batch --raw --skip-column-names` 导出 JSONL 到对应环境、引擎、CID 的受限前缀。下面的示例从本地 Secret 管理的客户端配置取连接信息，用 `SET` 和导出 SQL 共用同一个连接，避免泄露密码或原 SQL。[Doris 导出](doris-profile.sql) · [MySQL 导出](mysql-profile.sql)

```sh
{ echo "SET @source_id='prod-a', @cid='50', @resource_account='uqp_doris_ro', @since='2026-12-03 00:00:00', @until='2026-12-04 00:00:00';"; cat doris-profile.sql; } \
  | mysql --defaults-extra-file=/run/secrets/doris-export.cnf --batch --raw --skip-column-names > doris-profiles.jsonl
{ echo "SET @source_id='prod-a', @cid='48', @resource_account='uqp_mysql_ro';"; cat mysql-profile.sql; } \
  | mysql --defaults-extra-file=/run/secrets/mysql-export.cnf --batch --raw --skip-column-names > mysql-profiles.jsonl
```

使用与 ClickHouse 相同的 `jdbc-profile` 命令，分别传 `--engine DORIS`、`--engine MYSQL` 以及自己的 CID 和输入路径。导入器要求完成事件中确实存在匹配的 `jdbc_trace_id`，不会按 SQL 内容或相邻时间猜测。CPU 可用性不明的原生零计数保持 NULL；源头有正数、但换算后不足一毫秒时可以得到 0。未打标的老查询、审计未开启或语句未被引擎确认的情况仍可查到 Adapter 结果量和墙钟用时。

### 让定时归档自动补充原生指标

在已有 `uqp-usage-archive-config` 中增加 `profiles.json`，再将 `uqp-usage-archive-settings` 的 `UQP_ARCHIVE_PROFILE_PLAN` 设为 `/etc/uqp/archive/profiles.json`。归档每次先提交可用 Kafka 和收据记录，再在同一 Spark 作业内按清单依次补录。补录失败会使 Job 失败，已经提交的在线事件位点仍然保留；修复导出后沿用原 checkpoint 重跑。无需启动第二个表写者。未配置清单时，归档只处理完成事件。

```json
[
  {"engine":"DORIS","cid":"50","input":"s3a://uqp-ops/trusted-profiles/prod-a/doris/50/ready/"},
  {"engine":"MYSQL","cid":"48","input":"s3a://uqp-ops/trusted-profiles/prod-a/mysql/48/ready/"},
  {"engine":"CLICKHOUSE","cid":"60","input":"s3a://uqp-ops/trusted-profiles/prod-a/clickhouse/60/ready/"},
  {"engine":"SPARK","cid":"30","input":"s3a://uqp-ops/trusted-profiles/prod-a/spark/closed-app.jsonl"}
]
```

数据库端需要由有权的采集方定时运行相应导出，发布已写完的 JSONL。为 `ready/` 设置能覆盖审计延迟的滚动窗口，保留长期原件时应另放归档前缀；清单中的输入会随每次调度重新读取。Spark 每项指定一份已关闭的应用日志，采集方轮换已就绪的清单。补录与新查询分开，不需要在 Gateway 热路径访问引擎审计库。

## 准备现场资源

启用归档时使用现场已有的 Kafka、Hive Metastore（HMS）和 S3。向数据平台申请独立归档账号、HMS namespace（如 `ice.billing`）以及其中指定用量表的创建与更新权限。在已有对象存储中按以下用途申请访问权限。

- 表数据和元数据使用专用 warehouse，Iceberg 写者需要读写权限。查询者通过授权的 catalog/视图只读访问，租户间的行可见性由数据平台落实。
- Spark checkpoint 使用独立的持久前缀，例如 `s3a://uqp-ops/checkpoints/prod-a/usage-v1`，作业需能列举、读写和清理其中的状态。CronJob 对 S3A 显式指定 `org.apache.spark.internal.io.cloud.AbortableStreamBasedCheckpointFileManager`，通过可中止写入提交 checkpoint。不要并行复用或自动清理运行中的 checkpoint。自行改用支持原子重命名的 HDFS 时移除清单里的这项 `--conf`。[Spark 对象存储 checkpoint 说明](https://spark.apache.org/docs/4.0.5/cloud-integration.html#spark-streaming-and-object-storage)
- 归档需要读取 S3 收据时，给归档账号授予来源前缀（如 `s3a://uqp-ops/receipts/prod-a`）的列举和读取权限。首次读取前创建输入目录或先写入一笔收据。补录目录仅接纳可信来源的 UTF-8 JSONL，每行一条引擎完成记录。接收器使用单独的写入身份。[接收器权限](#receipt-permissions)
- Kafka 给归档客户端开放两个完成主题的读取和描述权限，按现场授权机制放行 Spark 的 `uqp-history` 前缀消费组。归档会给本次输入统一加上 `source_id`，因此共享 broker 的各环境要使用独立主题和收据目录。默认主题是 `uqp-audit-trino,uqp-audit-adapter`，现场可在 CronJob 参数增加 `--topics` 指定。在线 Meter 使用自己的进度。新 checkpoint 从还保留的最早 offset 开始；已被 Kafka 删除且无独立完成记录的历史无法追回。

**自建 S3 需单独验收 checkpoint。** 若端点对无尾斜线目录的 HEAD 返回 `application/x-directory`，Hadoop 3.4.1 可能将目录判成文件，使 Spark 创建 checkpoint 的 `metadata` 失败。可将 checkpoint 放在另一个兼容的 S3A 端点或现有 HDFS，收据和数仓仍可使用原端点。上线前用同一持久 checkpoint 连续运行三次，分别核对首批消费、仅消费新增记录和空跑，并回读 offset 与 commit 文件。Pod 临时盘仅用于隔离验收。

## 部署归档作业

生产发布由同一份现场 `release.yaml` 配置。每张目标表只能有一个活跃写者，在 Helm 与独立清单中选择一种部署方式。[生产 Helm 入口](../k8s-production/README.md#helm-发布)

| 部署方式 | 定时作业的数据来源 |
| --- | --- |
| Helm | 设置 `archive.enabled: true` 和 `archive.image` 的现场镜像 digest 后，默认只读取 Kafka。若还需自动读取 S3 收据，在同一份 values 设置 `archive.reconcileDir` 为该来源的 `s3a://` 目录。 |
| 独立 Kubernetes 清单 | [cronjob.yaml](cronjob.yaml) 同时读取 Kafka 和 `ARCHIVE_RECONCILE_DIR` 指定的 S3 收据。适用于由现场直接管理清单的环境。 |

改变启用的输入前，暂停调度并等待活动 Job 退出。保留旧 checkpoint，为新的输入组合分配新 checkpoint，核实来源、历史表和可重放窗口。[查询与恢复](#查询与恢复)

从本目录构建归档镜像后推送现场仓库。归档运行时使用 Spark 4.0.5、Scala 2.13 和 Iceberg 1.10.2，通过 Kafka 接收 Driver 的指标。全套依赖和基础镜像已缓存时可用 `--offline`。归档配套使用能附带租户标签、投递完成收据的 Gateway 和 Adapter 版本。

```sh
python build_image.py --tag uqp-usage-archive:site --cache /var/cache/uqp-archive-jars
```

在同一命名空间提供以下对象：

| K8s 对象 | 内容 |
| --- | --- |
| ConfigMap `uqp-usage-archive-settings` | 两种部署均提供 `ARCHIVE_SOURCE_ID=prod-a`、`ARCHIVE_TABLE=ice.billing.usage_history`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`。独立清单另读取 `ARCHIVE_RECONCILE_DIR`。收据输入目录与 checkpoint 使用不同的地址。 |
| Secret `uqp-usage-archive-s3` | `access-key`、`secret-key`，用于归档写者，以 Secret 引用注入，无须把 AK/SK 写进 Spark 参数 |
| Secret `uqp-usage-archive-config` | `spark-defaults.conf`、`kafka-security.json`，以及所需的信任库/客户端证书；挂载路径是 `/etc/uqp/archive/` |

`spark-defaults.conf` 的示例使用 HMS catalog。表文件由 Iceberg S3FileIO 读写，收据和 checkpoint 由 Hadoop S3A 访问，因此两处都要设置自建端点、区域、寻址方式和 CA 信任。现场为 HMS 开启的认证、传输加密及所需配置文件也要提供给此作业。

```properties
spark.sql.extensions                             org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions
spark.sql.catalog.ice                            org.apache.iceberg.spark.SparkCatalog
spark.sql.catalog.ice.type                       hive
spark.sql.catalog.ice.uri                        thrift://hms.example.internal:9083
spark.sql.catalog.ice.warehouse                  s3://warehouse/uqp-usage/
spark.sql.catalog.ice.io-impl                    org.apache.iceberg.aws.s3.S3FileIO
spark.sql.catalog.ice.s3.endpoint                https://s3.example.internal
spark.sql.catalog.ice.s3.path-style-access       true
spark.sql.catalog.ice.client.region              us-east-1
spark.hadoop.fs.s3a.endpoint                     https://s3.example.internal
spark.hadoop.fs.s3a.endpoint.region              us-east-1
spark.hadoop.fs.s3a.path.style.access            true
spark.hadoop.fs.s3a.aws.credentials.provider     software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider
spark.sql.shuffle.partitions                     8
```

若 checkpoint 存放在另一 S3 端点，为它使用与数仓、收据不同的 bucket 名，例如 `uqp-checkpoints`。在以上配置中增加 `spark.hadoop.fs.s3a.bucket.uqp-checkpoints.endpoint`、`spark.hadoop.fs.s3a.bucket.uqp-checkpoints.endpoint.region` 和按需的 `spark.hadoop.fs.s3a.bucket.uqp-checkpoints.path.style.access`，并使 driver 信任两个端点的 CA。凭据不同的端点需使用各 bucket 对应的 Hadoop 凭据提供链或由 Secret 管理的配置；共享环境变量 AK/SK 仅适用于同一凭据对两个端点均有授权的环境。

`kafka-security.json` 是对象，键使用 `kafka.security.protocol`、`kafka.sasl.mechanism`、`kafka.sasl.jaas.config`、`kafka.ssl.truststore.location` 等真实客户端属性，值均为字符串。由 Secret 系统生成，文件路径需指向容器内挂载。私有 CA 的 Java 信任库同时配置给启动 Spark driver 的 JVM。容器的可写临时目录必须允许 JVM 加载 Parquet 压缩用的本地库；现场将 `/tmp` 强制挂成 `noexec` 时应提供允许加载这些库的临时目录，并实际写读一行。[Spark Kafka 配置](https://spark.apache.org/docs/4.0.5/streaming/structured-streaming-kafka-integration.html) · [Iceberg 写入配置](https://iceberg.apache.org/docs/1.10.2/spark-writes/)

采用独立清单时，从本目录发布已配置现场镜像摘要的 CronJob。

```sh
kubectl -n "$NAMESPACE" apply -f cronjob.yaml
kubectl -n "$NAMESPACE" get cronjob uqp-usage-archive
kubectl -n "$NAMESPACE" get pods -l app=uqp-usage-archive
```

默认每 5 分钟运行一次，处理启动时可见且已配置的输入后退出。独立清单使用单个 `local[2]` Pod，限制为 2 CPU、3 GiB。每批默认最多 100,000 个 Kafka offset，启用收据时每批最多 1,000 个收据文件，可通过 `--max-offsets` 和 `--max-files` 调整。`Forbid` 只约束本 CronJob，其他命名空间或集群的任务以及手工补录也应与它错开。按积压和单次耗时决定现场资源。

<a id="receipt-service"></a>

## 启用 Kafka 故障时的独立收据

需要在 Kafka 漏投后补录历史时，可让 Trino coordinator 和三个 Proxy 工作负载向内网收据接收器异步投递完成事件。接收器沿用归档规则，只将查询 ID、身份维度、状态、已报告的资源指标、配额用量和结束时间等白名单字段落盘。原始 Trino HTTP 请求可能包含 SQL、执行计划及会话属性。

<a id="receipt-permissions"></a>

### 部署收据服务与配置权限

从本目录构建收据镜像并推送现场仓库，在 [Kubernetes 清单](receipts/k8s.yaml)填入镜像摘要。清单包含两个副本、ClusterIP、探针、资源限制、PodDisruptionBudget 和入站 NetworkPolicy。按现场内部 Ingress Controller 设置命名空间、Pod 选择标签和网络范围，确认 CNI 执行策略。Ingress 使用现场 TLS 证书，向 `uqp-usage-receipts:8080` 转发 HTTP，关闭请求体和 Authorization 日志。

```sh
docker build -f receipts/Dockerfile -t "${RECEIPT_IMAGE:?设置收据镜像地址和标签}" .
```

| 对象 | 配置与权限 |
|---|---|
| ConfigMap `uqp-usage-receipts` | 设置桶、前缀、稳定的 `UQP_RECEIPT_SOURCE_ID` 和 S3 区域。归档使用相同的来源标识读取 `s3a://<bucket>/<prefix>/<source-id>/`。自定义 S3 endpoint 默认要求 HTTPS，现场明确使用 HTTP 时需设 `UQP_RECEIPT_ALLOW_HTTP_S3=1`。 |
| Secret `uqp-usage-receipt-tokens` | `trino.token`、`adapter.token` 各使用至少 32 个可打印 ASCII 字符的独立随机值，仅分发给相应的调用方。接收器在启动时读取，轮换时协调两端发布并监控 401。 |
| ConfigMap `uqp-usage-receipt-s3-ca` | 使用私有 CA 时提供 `ca.crt` 并由 `AWS_CA_BUNDLE` 引用，使用系统公共 CA 时可去掉挂载和变量。 |
| S3 身份 | 绑定接收器 ServiceAccount 的工作负载身份，按提供方要求投射令牌。使用 AK/SK 时，由 `uqp-usage-receipt-s3` Secret 提供 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`，临时凭据另加 `AWS_SESSION_TOKEN`。 |

收据写入身份需要来源前缀的 `s3:GetObject`、`s3:PutObject`。缺失对象的 GET 必须返回 404。AWS 在缺少 `s3:ListBucket` 时可能返回 403，需结合桶策略验证该条件。上线前用该身份检查空键返回 404、写后可读、其他身份无法改写其内容键。启用 SSE-KMS 需另授相应 KMS 权限。存储端加密、备份和生命周期保留期须覆盖最长补录窗口。

<a id="receipt-api"></a>

### 接入生产者与核对响应

| 接口或状态 | 语义 |
|---|---|
| `POST /v1/receipts/trino` | 发送原生 QueryCompletedEvent JSON，携带 Trino 专用 Bearer 令牌。 |
| `POST /v1/receipts/adapter` | 发送原生 Adapter COMPLETED JSON，携带 Adapter 专用 Bearer 令牌。两类请求均使用 `Content-Type: application/json`。 |
| 204 | 已写入对象，或已逐字节核实相同对象。 |
| 200 | 完成事件不属于平台采集范围，例如缺少治理标签的外部 Trino 查询。已识别的在线服务查询仍进入明细。 |
| 400、401、413、415 | 分别表示输入不合法、令牌错误、请求过大、媒体类型错误。 |
| 503 | 存储或授权出错，或同键内容冲突。保留事件供重试，日志中的 `ReceiptConflictError` 表示要核查已有对象。 |

- 三个 Adapter 工作负载在 `uqp-production-settings` 读取 `UQP_USAGE_RECEIPT_URL=https://receipts.example.internal/v1/receipts/adapter`。在 `uqp-usage-receipt-adapter` Secret 提供 `token`；若使用私有 CA，将 PEM 挂载到 Adapter 并设置 `UQP_USAGE_RECEIPT_CA_FILE`。HTTP 发送与 Kafka 分开排队，监控 `uqp_usage_receipt_failed_total` 的增量。失败、重试耗尽或队列满时对账告警，查询线程继续返回。
- Trino coordinator 在 `etc/config.properties` 使用 `event-listener.config-files=etc/event-listener.properties,etc/uqp-usage-http.properties`，第一项换成现场实际的 Kafka 配置路径。增加以下 HTTP listener 文件，令牌从仅属于 Trino 的 Secret 注入；coordinator 的 JVM 必须信任接收器 TLS 证书。[Trino HTTP listener 文档](https://trino.io/docs/current/admin/event-listeners-http.html)

```properties
event-listener.name=http
http-event-listener.log-completed=true
http-event-listener.connect-ingest-uri=https://receipts.example.internal/v1/receipts/trino
http-event-listener.connect-http-headers=Authorization:Bearer ${ENV:UQP_TRINO_RECEIPT_TOKEN}
http-event-listener.connect-retry-count=3
```

完成事件生成后，Kafka 与收据由两个出口异步投递。Kafka 漏投且 S3 已收到该事件时，配置了收据输入的归档作业会在下次成功运行时补录。仅订阅 Kafka 的 CronJob 需要暂停调度，等活动写者退出，再按[查询与恢复](#查询与恢复)中的 `reconcile` 从 S3 补录。Kafka 持续不可用时也可用此方法入湖。两路均未完成持久化时，从引擎终态日志按来源、查询 ID 和时间窗核对缺口。

<a id="receipt-capacity"></a>

### 收据存储和容量

每条新事件先 GET `<prefix>/<source-id>/<sha256>.jsonl`，收到 404 后用 `If-None-Match: *` 和内容校验进行原子 PUT。顺序重投只需一次 GET。并发创建遇到 412 时再 GET 比对内容。部分 S3 兼容端点会忽略条件写，同键可能重复写入相同字节，需要原子 PUT、读后写一致性及内容键的独占写权限。已有不同内容会返回 503。需物理不可变时使用存储端 Object Lock、版本和访问策略。

每百万条不同的完成事件会产生一百万个小对象，至少各一百万次 GET 和 PUT，另计归档读取、LIST、重试、版本和复制。吞吐量大时，可由既有审计采集器用独立文件名（如 `batch-<uuid>.jsonl`）向同一来源目录原子发布批量原生终态 JSONL。Iceberg 按来源、引擎和查询 ID 去重。

每个副本默认最多同时处理 8 个请求。默认 8 MiB 请求体上限按整个 Trino 原生事件计算，按实际计划大小调整 `UQP_RECEIPT_MAX_BYTES` 和容器内存。Ingress 设置相应的请求体缓冲、大小和上传超时。S3 连接超时 2 秒、单次读取超时 4 秒，标准重试最多两次 SDK 尝试。监控 Ingress 状态码与延迟、生产端未确认数、S3 请求量和归档滞后。`/livez` 只检查进程，持久化要核对成功收据和 S3 错误。

<a id="receipt-check"></a>

### 验收收据

在本目录运行 `python -B -m unittest discover -s receipts -p 'test_*.py' -v`。真实 S3 往返测试使用专用桶，提供 `UQP_RECEIPT_E2E_URL`、桶、前缀、Adapter token 文件及可读该前缀的凭据。保证 Python 可导入本目录的 `usage_events.py` 和 `receipts/receipt_app.py`。重复投递同一查询，用独立 GET 核对内容。验收时还要核对错误 S3 凭据返回 503、缺少时长的 Spark 事件返回 400。

为额外集成测试设置可写的 `UQP_RECEIPT_E2E_SCRATCH_PREFIX`，使用归档输入目录以外的独立前缀。测试会检查首次及重复投递的 S3 操作、既有对象冲突和 PUT 签名错误，测试桶的生命周期策略负责清理样本。[S3 往返测试](receipts/test_s3_roundtrip.py)

## 查询与恢复

```sql
SELECT source_id, engine, query_id, tenant, cid, entry, state,
       physical_input_rows, physical_input_bytes, processed_input_rows, processed_input_bytes,
       output_rows, output_bytes, adapter_result_rows, adapter_result_bytes,
       cpu_ms, execution_ms, wall_ms, meter, usage_ms, ended_at
FROM ice.billing.usage_history
WHERE source_id = 'prod-a' AND query_id = '<实际查询 ID>';
```

可按租户、引擎、`meter` 和业务日汇总 `SUM(usage_ms)`。表按 UTC 完成日分区，业务日统计用约定时区转换 `ended_at`。CPU 毫秒与 Spark 占用毫秒分开汇总。历史金额换算、单价和发票归财务规则管理。

1. **正常重启**保留同一个 checkpoint，作业会续跑。进行 Kafka 或存储迁移前停止调度、等待活动 Job 退出，核实原始数据可回读。同一 checkpoint 会校验来源标识、broker、主题、收据目录和目标表。确需重新扫描时用新前缀，保持同一事实来源的 `source_id` 和目标表，已有明细会幂等合并。
2. **补录历史**优先把可信原生完成事件导出为不可变 JSONL，按原始来源放入对应收据目录。也可暂停 CronJob，确认活动写者退出后，在同一镜像与 Spark 配置下运行下面的离线命令。核对查询 ID、用量和结束时间后恢复调度。跨来源文件应先分开；不要手工构造缺失用量。
3. **补近期在线配额**是独立操作。历史归档不会写 Redis。若需恢复 Kafka 漏投期间的在线用量，可让现有 Meter 订阅经过 ACL 限制的专用恢复主题，将已核对的原生完成事件逐行发送到该主题。在在线窗口内且去重键完整时，相同查询不会重复扣用量；超过窗口的补录只影响历史。Redis 丢失去重键或期间执行过清零时应先核对备份及管理记录，不能用历史总量直接覆盖实时配额。

在线补录时，给 Meter 的主题读取 ACL 加入 `uqp-usage-recovery`，将生产 ConfigMap `uqp-production-settings` 的 `UQP_KAFKA_TOPICS` 设为完整列表 `uqp-audit-trino,uqp-audit-adapter,uqp-usage-recovery` 后滚动更新 Meter。仅恢复操作员可写该主题。对已核对、属于当前环境的 JSONL，可在 Kafka 客户端运行：

```sh
kafka-console-producer.sh --bootstrap-server "$BROKERS" --topic uqp-usage-recovery \
  --producer.config /run/secrets/recovery-producer.properties --producer-property acks=all --sync \
  < verified-native-completions.jsonl
```

离线补录历史使用：

```sh
/opt/spark/bin/spark-submit --master 'local[2]' --properties-file /etc/uqp/archive/spark-defaults.conf \
  --py-files /opt/uqp/usage-archive/usage_events.py /opt/uqp/usage-archive/usage_archive.py \
  reconcile --source-id prod-a --table ice.billing.usage_history --input s3a://uqp-ops/verified-repairs/incident-001/
```

**异常记录会阻止该批提交。** 缺少有效时长时，错误会给出 Kafka 主题/分区/位点或补录文件位置。两份终态证据冲突时，错误会给出查询标识。保存两份输入，核实引擎事实后再恢复。若原主题含无法解析的不可变消息，可暂停原作业，保留原 checkpoint，使用独立主题暂存已核对的事件并从新 checkpoint 回放。迁移时须逐分区覆盖停机期间的消息及后续新流量，并验证目标表计数；直接从旧主题的 latest 开始会跳过尚未归档的消息。已归档用量要更正时，需要授权的人工数据修复和变更留痕。

## 运行成本和验收

归档产生的 S3 LIST/GET 和小对象数量取决于完成查询数及收据批量大小。按峰值完成率测量对象请求成本、Iceberg MERGE 扫描范围及最早未入账收据的年龄。收据保留期覆盖故障发现和对账窗口，表数据、快照及 checkpoint 分开维护。接收器侧的单笔写入与重试成本见[容量与运维](#receipt-capacity)。

Doris 的扫描统计可能包含缓存读取。启用随 SQL 变化的 JDBC 跟踪注释时，在目标环境核对预编译和按 SQL 文本缓存的命中率。

上线验收至少对齐同一个真实查询 ID 的引擎终态、Iceberg 明细与在线用量，再在隔离环境验证 Kafka 漏投和重复消费。一笔记录通过两个来源各送一次、再重放一次，仍应只查到一行；人为提供不同的用量应使批次失败并保留原值。按环境监控失败 Job、归档延迟、Kafka 位点差、收据非 2xx、Adapter 收据丢弃以及持久层容量。

在本目录运行归档单测。已有 Docker 镜像与构建时 JAR 缓存时，可在隔离环境启动 Kafka 和 Spark，验证跨进程写入、重放、维度补齐和冲突拒绝。

```sh
python -B -m unittest discover -s . -p 'test_usage*.py'
python tests/real_archive_e2e.py --jars-dir /var/cache/uqp-archive-jars --evidence ./archive-proof.json
```

现场验收还应覆盖峰值吞吐和访问控制。可分别验证 Trino 独立收据、HMS/S3 跨进程重放，以及恢复主题重投后 Meter 只计一次。[Trino 收据探针](tests/real_trino_receipt_e2e.py) · [HMS/S3 验收脚本](tests/real_receipt_storage_e2e.py) · [在线恢复主题探针](tests/real_meter_recovery_e2e.py)
