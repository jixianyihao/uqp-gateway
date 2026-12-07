# 持久化查询用量

五种引擎通过平台执行的查询，均可按查询 ID 记录输入、输出和计算资源。从可信完成事件生成的 Iceberg 明细同时保存入口、租户和数据源。在线 Meter 继续按分析 Trino 的 CPU 毫秒、分析 Spark 的占用毫秒把近期配额用量写入 Redis。历史记录的保留期由表和对象存储决定。

| 来源 | 用量含义 | 恢复途径 |
| --- | --- | --- |
| Trino coordinator 的完成事件 | 引擎统计的 CPU 毫秒，包含实际消耗了 CPU 的失败查询 | 原有 Kafka listener；再启用独立 HTTP listener 向 S3 留存收据 |
| 分析入口 Spark Proxy（`uqp-spark-adapter`）的完成事件 | Adapter 记录的占用毫秒，可包含等待或拉取结果的时间 | 原有 Kafka 审计；独立 HTTPS 收据可在 Kafka 故障时送达 |
| MySQL、Doris、ClickHouse 和在线服务流量 | 保存实际可观察的资源指标，`meter`、`usage_ms` 留空 | 对应引擎的 Kafka 完成事件和独立 HTTPS 收据 |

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

有真实计算 stage 的平台查询可以在 Connect 服务仍运行时得到 executor CPU。生产目标 Spark Engine 使用 Spark 4.3.0，对应的 Driver classpath 包含用 4.3.0 编译的 `uqp-spark-stage-listener.jar` 和 Kafka clients 3.9.2。在租户 Spark Engine 启用 `io.uqp.spark.StageCpuListener`。实际 SQL 请求已包含 `uqp-<queryId>` 标签。Driver 累加实际执行的 stage CPU 纳秒，每个查询最多异步发送一条毫秒总值。归档将它与 Adapter 的完成记录关联，Spark 占用毫秒继续由 Adapter 提供。[租户池配置](../../../docs/production-deployment.md#5-租户-spark-connect-池) · [listener 构建说明](../../uqp-spark-stage-listener/README.md)

首次启用时排空并重启 Driver。之后单条 SQL 成功完成、相关 stage 结束即可发送 Kafka。报表在归档消费 CPU 和完成事件后可见，默认调度间隔五分钟，积压和作业耗时会增加可见延迟。本地验收采用真实 Spark Connect 4.3.0、Kafka broker 3.9.0、Spark 4.0.5 归档作业和 Iceberg 1.10.2。扫描查询的 2 个 stage、7 个 task 合计 245,597,800 ns，shuffle 查询的 3 个 stage、10 个 task 合计 432,207,182 ns；换算后 **246 ms 和 432 ms** 均与 Kafka 及 Iceberg 读数相符。两条查询的 Adapter 占用时长分别为 2,508 ms 和 1,836 ms。验收在 Connect 运行期间读回两条记录，并覆盖 CPU 先到、后到、重复和错误账号。保留的 4.0.5 Connect 对照值为 255 ms、436 ms。[端到端验收脚本](tests/real_stage_cpu_e2e.py)

本地性能对照使用 Spark standalone 的独立 Driver 和 Executor JVM，单客户端串行查询 25 万行并分组聚合。每个 Spark 版本分别按「关/开/开/关」和反向顺序启动 8 个 Driver，每块预热 24 次、计时 60 次，每种模式各 240 条。P95 取客户端从发起执行到读完结果的墙钟时长；CPU ms/查询用计时区间内 Driver 进程的用户态和内核态 CPU 时间除以查询数。该区间含逐查询会话释放，排除启动、预热和 Kafka 检查。平均核数用同一段累计 CPU 秒除以墙钟秒，各版本的归档作业在性能实验之外运行。[复现脚本](tests/benchmark_stage_listener.py)

| Connect 版本 | 客户端 P95，关 → 开 | Driver CPU ms/查询，关 → 开 | Driver 平均核数，关 → 开 | 开启组有 CPU 指标的查询 |
| --- | ---: | ---: | ---: | ---: |
| **4.3.0，生产目标** | **385.00 → 379.32 ms（−1.48%）** | **351.46 → 353.58（+0.60%）** | **1.145 → 1.174** | 240/240 |
| 4.0.5，历史对照 | 423.82 → 425.56 ms（+0.41%） | 387.21 → 363.38（−6.16%） | 1.245 → 1.226 | 240/240 |

4.3.0 的 4 对相邻区块中，P95 差值从 −13.13% 到 +1.18%，Driver CPU ms/查询从 −4.79% 到 +6.74%。关停组 240 条查询均未产生监听器消息。单机串行数据说明这次负载上总体差值较小；生产峰值并发和 stage 完成速率需在目标池观测。

在本目录复现 4.3.0 时，端到端脚本的 `--connect-image` 使用目标 Connect 镜像，`--expect-connect-version 4.3.0` 核对原生事件里的版本，`--spark-image` 使用带 Iceberg 和 Kafka connector 的归档镜像。性能脚本的 `--spark-image` 则使用 Connect 镜像，Driver 和 standalone Executor 将采用同一发行包。两个脚本均以 `--jar` 指向本次 4.3.0 编译件，以 `--output` 指向新的证据目录。依次运行端到端、性能对照，避免两个作业同时争用同一台机器。

**Kafka 冷启动会影响 CPU 指标覆盖。** 在 Spark Connect 4.3.0 与 Redis 归属联测中，首条 SQL 已正常返回，原生事件日志也记录了该查询的完整 ID。Driver 后台发布器采用默认 `max.block.ms=1000`，等待 Kafka 首次返回主题元数据时超时，记录 `Dropped UQP stage CPU summaries: total=1, reason=TimeoutException`。这笔 CPU 未进入 Kafka。归属记录与查询结果仍可用。

在 `spark.uqp.stageCpu.kafkaProperties` 指定的 Kafka 客户端属性文件中增加 `max.block.ms=10000`，可给首次获取元数据及等待发送缓冲多留时间。等待发生在后台发送线程。长时间不可用或发送队列满仍可能丢汇总，应同时报告查询数和有 CPU 的查询数。用端到端脚本的 `--redis-image redis:7-alpine --producer-max-block-ms 10000` 可复现该配置。上表的 P95 和 Driver CPU 数据来自独立的开关对照测试，其计时区间在预热之后。

同机以 10 秒配置重跑，两条查询的 97 字符新 ID 均满足 Redis 归属值等于执行 Adapter 的 `/livez.bootId`。扫描聚合的 7 个 task 共 552,291,729 ns，分组聚合的 10 个 task 共 750,404,871 ns。Driver 仍在运行时，Kafka 和 Iceberg 分别读到 552 ms 与 750 ms。Iceberg 元数据确认 CPU 表物理分区为 `query_day=20261204`，基础表分区为 `ended_at_day=2026-12-04`。[复现脚本](tests/real_stage_cpu_e2e.py)

启用前先创建仅供该来源使用的 Kafka 主题，授予可信 Driver 写权限以及归档角色读权限。在 `uqp-usage-archive-settings` 中配置下列变量，由现有归档 CronJob 消费。为每个输入保留独立的持久 checkpoint。共享主题的所有写者必须处于同一信任边界；单池独立授权可配专用主题和 `UQP_STAGE_CPU_POOL`。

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

使用与 ClickHouse 相同的 `jdbc-profile` 命令，分别传 `--engine DORIS`、`--engine MYSQL` 以及自己的 CID 和输入路径。导入器要求完成事件中确实存在匹配的 `jdbc_trace_id`，不会按 SQL 内容或相邻时间猜测。CPU 可用性不明的原生零计数保持 NULL；源头有正数、但换算后不足一毫秒时可以得到 0。未打标的老查询、审计未开启或语句未被引擎确认的情况仍可查到 Adapter 结果量和墙钟用时。实测环境为 Doris 4.1.3 与 MySQL 8.4.13，覆盖普通语句和现场默认 Connector/J 客户端预处理。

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

使用现有 Kafka、Hive Metastore（HMS）及 S3。为归档服务分配独立账号。提前创建 HMS namespace，例如 `ice.billing`，授权在其中创建和更新指定用量表。对象权限分开授予：

- 表数据和元数据使用专用 warehouse，Iceberg 写者需要读写权限。查询者通过授权的 catalog/视图只读访问，租户间的行可见性由数据平台落实。
- Spark checkpoint 使用独立的持久前缀，例如 `s3a://uqp-ops/checkpoints/prod-a/usage-v1`，作业需能列举、读写和清理其中的状态。CronJob 对 S3A 显式指定 `org.apache.spark.internal.io.cloud.AbortableStreamBasedCheckpointFileManager`，通过可中止写入提交 checkpoint。不要并行复用或自动清理运行中的 checkpoint。自行改用支持原子重命名的 HDFS 时移除清单里的这项 `--conf`。[Spark 对象存储 checkpoint 说明](https://spark.apache.org/docs/4.0.5/cloud-integration.html#spark-streaming-and-object-storage)
- 收据前缀例如 `s3a://uqp-ops/receipts/prod-a`。接收器需要条件创建和读回对象，且首次读取不存在的键必须返回 404。某些 S3 权限配置会对不存在的对象返回 403，应授予满足此检查的 `s3:ListBucket` 或供应商等效权限，必要时分配专用 bucket。归档账号列举和读取这个前缀，两者使用独立凭据。首次运行前以 Hadoop 文件系统创建输入目录，或先通过接收器落入一笔收据。补录目录仅接纳可信来源的 UTF-8 JSONL，每行一条引擎完成记录。
- Kafka 给归档客户端开放两个完成主题的读取和描述权限，按现场授权机制放行 Spark 的 `uqp-history` 前缀消费组。归档会给本次输入统一加上 `source_id`，因此共享 broker 的各环境要使用独立主题和收据目录。默认主题是 `uqp-audit-trino,uqp-audit-adapter`，现场可在 CronJob 参数增加 `--topics` 指定。在线 Meter 使用自己的进度。新 checkpoint 从还保留的最早 offset 开始；已被 Kafka 删除且无独立完成记录的历史无法追回。

**自建 S3 需单独验收 checkpoint。** 本地 SeaweedFS 3.93 上，真实 Trino 和 Spark 收据写入、HMS 建表、Iceberg 数据写读均成功，但其无尾斜线目录的 HEAD 返回 `application/x-directory`，Hadoop 3.4.1 误判为文件，Spark 创建 checkpoint 的 `metadata` 时失败。更换 checkpoint manager 也会遇到这个问题。遇到同一行为时，收据与数仓仍可使用该端点，位点可放到另一个已验证的 S3A 端点或现有 HDFS。本地另外验证了 MinIO `RELEASE.2025-09-07T16-13-09Z`：同一 checkpoint 连续运行三次，分别消费第一条、仅消费第二条、空跑，两个批次的 offset 和 commit 文件均可回读。上线前在现场端点重复这一检查。Pod 临时盘仅适于隔离验收。

## 部署归档作业

在本目录构建归档镜像，推送到现场镜像仓库并在 CronJob 中使用镜像摘要。已验证的归档运行时为 Spark 4.0.5、Scala 2.13、Iceberg 1.10.2；Connect 4.3.0 Driver 通过 Kafka 与此作业交互。构建脚本校验依赖摘要，已有完整 JAR 缓存和基础镜像时可加 `--offline`。同时部署包含租户标签和 Spark 收据发送逻辑的当次 Gateway、Adapter 构建。[归档 CronJob](cronjob.yaml)

```sh
python build_image.py --tag uqp-usage-archive:site --cache /var/cache/uqp-archive-jars
```

在同一命名空间提供以下对象：

| K8s 对象 | 内容 |
| --- | --- |
| ConfigMap `uqp-usage-archive-settings` | `ARCHIVE_SOURCE_ID=prod-a`、`ARCHIVE_TABLE=ice.billing.usage_history`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`、`ARCHIVE_RECONCILE_DIR`。后两项使用上述两个不同的 `s3a://` 地址 |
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

```sh
kubectl -n "$NAMESPACE" apply -f cronjob.yaml
kubectl -n "$NAMESPACE" get cronjob uqp-usage-archive
kubectl -n "$NAMESPACE" get pods -l app=uqp-usage-archive
```

默认每 5 分钟启动一个作业，处理启动时可见的 Kafka 消息和 S3 收据后退出。清单用单个 Pod 的 `local[2]` 运行 Spark，限制为 2 CPU、3 GiB。收据接收器另占两个常驻 Pod。每批默认最多 100,000 个 Kafka offset、1,000 个收据文件，可通过 `--max-offsets`、`--max-files` 调整。每张目标表只允许一个写者。`Forbid` 只约束该 CronJob；其他命名空间、手工 Job、其他集群同样要避开并发写入。生产按 Kafka 积压、最早未入账收据的年龄和一次作业耗时调资源。

## 启用 Kafka 故障时的独立收据

从本目录构建接收器，再按现场的私有 HTTPS 入口配置命名空间和 Pod 选择器。入口到后端的链路按现场要求采用受限网络或服务网格 mTLS。Trino 原生完成事件在传输中含 SQL，应关闭请求体日志；只有最小计量字段被写进 S3。接收器验证来源令牌，先 GET 核对内容哈希对应的对象；未找到时才进行条件 PUT。纳入计量的事件确认持久化后返回 204。在接收器独占写入的前缀内，相同内容可安全重试；已存在的内容有异时返回 503 并保留原件。[接收器配置和 S3 语义](receipts/README.md) · [接收器 K8s 清单](receipts/k8s.yaml)

```sh
docker build -f receipts/Dockerfile -t uqp-usage-receipts:site .
```

- 接收器设置 `UQP_RECEIPT_SOURCE_ID=prod-a`、`UQP_RECEIPT_BUCKET=uqp-ops`、`UQP_RECEIPT_PREFIX=receipts` 和自建 S3 的 HTTPS endpoint、区域、CA 及写入凭据；产生的文件在 `receipts/prod-a/<sha256>.jsonl`。Adapter 和 Trino 的令牌至少 32 个可打印 ASCII 字符，各自使用不同令牌。滚动更新接收器使其重新读取轮换后的 Secret。
- 清单读取 ConfigMap `uqp-usage-receipts`、存放 `ca.crt` 的 `uqp-usage-receipt-s3-ca` 以及 Secret `uqp-usage-receipt-tokens` 下的 `trino.token`、`adapter.token`。S3 账号可通过 `uqp-usage-receipt-s3` 注入。将私有 HTTPS 入口转发到 ClusterIP `uqp-usage-receipts:8080` 并限制入口来源，替换镜像摘要后应用清单。
- 三个 Adapter 工作负载在 `uqp-production-settings` 读取 `UQP_USAGE_RECEIPT_URL=https://receipts.example.internal/v1/receipts/adapter`。在 `uqp-usage-receipt-adapter` Secret 提供 `token`；若使用私有 CA，将 PEM 挂载到 Adapter 并设置 `UQP_USAGE_RECEIPT_CA_FILE`。HTTP 发送与 Kafka 分开排队，监控 `uqp_usage_receipt_failed_total` 的增量。失败、重试耗尽或队列满时对账告警，查询线程继续返回。
- Trino coordinator 在 `etc/config.properties` 使用 `event-listener.config-files=etc/event-listener.properties,etc/uqp-usage-http.properties`，第一项换成现场实际的 Kafka 配置路径。增加以下 HTTP listener 文件，令牌从仅属于 Trino 的 Secret 注入；coordinator 的 JVM 必须信任接收器 TLS 证书。[Trino HTTP listener 文档](https://trino.io/docs/current/admin/event-listeners-http.html)

```properties
event-listener.name=http
http-event-listener.log-completed=true
http-event-listener.connect-ingest-uri=https://receipts.example.internal/v1/receipts/trino
http-event-listener.connect-http-headers=Authorization:Bearer ${ENV:UQP_TRINO_RECEIPT_TOKEN}
http-event-listener.connect-retry-count=3
```

两个出口都在完成事件生成后异步投递。Kafka 漏投、有独立收据时，下一次成功的归档会补入历史表。Kafka 持续不可用时，定时任务也会等待或失败；如需在故障期间入湖，暂停定时任务后用下节的 `reconcile` 仅从 S3 读取。两个出口确认前生产者崩溃，或都失败且没有持久引擎日志时，该笔实际用量无法从提交记录、SQL 或分页次数推算。两路均告警时保留引擎终态日志，按来源、查询 ID 和时间窗核对缺口。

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

开启双路收据后，首次接收一笔计量查询会增加一次 HTTP 投递、一次 S3 GET 检查空键、一次条件 PUT 和一个小对象。按相同内容顺序重试只需一次 GET 核对原件。S3 实现若忽略条件写，两个合法接收器并发写同一个内容哈希时会写入相同字节；内容不符的既有对象会报警。命名空间只授权接收器写入，监管要求的 WORM 需由存储系统另外提供。归档还会产生 LIST/GET，开销按**完成查询数**估算，与结果行数无关。Iceberg MERGE 会比对历史查询 ID，并可能扫描多日数据。大量小对象和小文件时，以现场峰值验证完成率、对象请求成本和历史表扫描量。已有按批可靠采集完成事件的系统也可投递不可变多行 JSONL。收据保留窗需覆盖约定的故障发现及对账周期；表数据、快照和 checkpoint 分开设置维护策略。

以下是 v2 已实测的单查询读数，每行对应独立查询。在线完成事件与原生日志在 Iceberg 中按同一查询汇合。Doris 的扫描统计可能包含缓存读取。MySQL 的行数表示服务器检查的行数。实际启用随 SQL 变化的 JDBC 注释时，应验证预编译和按 SQL 文本缓存的命中率。

| 引擎 | 查询输入 | 结果输出 | CPU |
| --- | --- | --- | --- |
| Trino 484 | 15,000 行，物理读取 19,815 B、处理 135,000 B | 引擎 1 行、18 B | 165 ms |
| Spark Connect 4.0.5 | task 输入 37 行、2,482 B，所选 Parquet 文件 1,142 B | Adapter 1 行、6 B | executor 516 ms；该笔占用 5,141 ms |
| Doris 4.1.3 | 扫描 1,000,000 行、8,006,592 B | 1 行 | 46 ms |
| MySQL 8.4.13 | 检查 100,000 行；扫描字节未知 | 1 行 | 16 ms |
| ClickHouse | 处理 1,000,000 行、8,000,000 B | 引擎 2 行、256 B；Adapter 2 行、10 B | 92 ms |

上线验收至少对齐同一个真实查询 ID 的引擎终态、Iceberg 明细与在线用量，再在隔离环境验证 Kafka 漏投和重复消费。一笔记录通过两个来源各送一次、再重放一次，仍应只查到一行；人为提供不同的用量应使批次失败并保留原值。按环境监控失败 Job、归档延迟、Kafka 位点差、收据非 2xx、Adapter 收据丢弃以及持久层容量。

在本目录运行快速检查。已有 Docker 镜像与构建时 JAR 缓存时，第三条命令会在隔离环境启动 Kafka 和 Spark，通过多个 Spark 进程验证写入、重放、维度补齐和冲突拒绝。

```sh
python -B -m unittest discover -s . -p 'test_usage*.py'
python -B -m unittest discover -s receipts -p test_receipt_app.py
python tests/real_archive_e2e.py --jars-dir /var/cache/uqp-archive-jars --evidence ./archive-proof.json
```

本地隔离验收使用真实远程 HMS、SeaweedFS 的 S3 接口及 Iceberg 1.10.2。归档输入的两个 Kafka 主题末位点均为 0。两个查询直接从 S3 收据入表，新 Spark 进程重放后各保留一行：

| 查询 ID | 生产者与故障条件 | 按该 ID 从 Iceberg 读回 |
| --- | --- | --- |
| `20261204_022305_00000_2q4v5` | Trino 484，coordinator 只启用 HTTP 完成事件 listener | `TRINO / cpu / 3455 ms`，租户 `receipt-tenant`、CID `10`、`FINISHED` |
| `20261204_023440_00001_dbag1x0` | 真实 Spark Connect 4.0.5，Adapter 分页返回 `73`，Kafka Producer 无法连接 | `SPARK / spark / 976 ms`，租户 `receipt-e2e`、CID `30`、`FINISHED` |

用同一份 3,455 ms 的 Trino 收据验证专用 Kafka 在线恢复主题，实际 Meter 处理两次后，资源组和账号的当日 Redis 用量均为 `0 → 3455 → 3455`。另一次整链路测试将收据和 Iceberg 数仓保存在 SeaweedFS，将持久 checkpoint 保存在独立 MinIO；跨进程重放结束后，两条真实查询的维度和用量均与源事件相符。生产峰值吞吐及现场访问控制仍需验收。[Trino 独立收据探针](tests/real_trino_receipt_e2e.py) · [HMS/S3 全链路验收脚本](tests/real_receipt_storage_e2e.py) · [在线恢复主题探针](tests/real_meter_recovery_e2e.py)
