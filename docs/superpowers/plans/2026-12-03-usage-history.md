# 用量持久化实施计划

目标是从真实终态事件生成可按租户对账的 Iceberg 明细，并给 Kafka 漏投的完成事件一条独立恢复路径。归档与在线配额使用独立消费进度。沿用 Spark 4.0.5、Iceberg 1.10.2、已有 Kafka、Hive Metastore 和 S3。

1. 在 `uqp-platform/deploy/usage-archive/usage_events.py` 识别 Trino listener 与 Adapter 的终态事件，与现有 `MeterEvent` 的计量单位和舍入规则核对。在 Gateway 和 Adapter 的真实入口传递执行时的租户；对缺少租户的老事件保留未知值。
2. 在同目录的 `usage_archive.py` 用持久 checkpoint 跟踪 Kafka，并用 Iceberg MERGE 合并可信完成记录。相同来源和查询的回放只留一笔；两份证据的非空用量冲突应报错。归档要处理超过 Redis 七日窗口的历史数据。
3. 同一归档入口接收从权威终态来源补录的 JSONL。可选收据接收器鉴别来源、去掉 SQL 等无关字段，写入现有 S3 后才确认。验证 Adapter 未能投递 Kafka 的路径，并记录外部 Trino 配合条件。
4. 在隔离环境通过真实 Kafka 和 Spark/Iceberg 运行写入、跨进程重放与漏投补录，按查询 ID、日期、租户、单位和金额核对。发布文档给出运行、回放、对账命令以及没有可信终态证据时的处理。

已在隔离环境完成四项验收。真实 Trino 484 的 3,455 CPU 毫秒，以及 Kafka 拒连时真实 Spark Connect 4.0.5 查询的 976 占用毫秒，均由原始 S3 收据补入 Iceberg。新进程重放后每个查询保留一行。向在线 Meter 重投同一 Trino 收据，两次之后 Redis 的资源组和账号日桶仍各为 3,455 毫秒。现场部署参数、SeaweedFS 3.93 的 checkpoint 限制和复跑入口已写入[用量归档手册](../../../uqp-platform/deploy/usage-archive/README.md)。
