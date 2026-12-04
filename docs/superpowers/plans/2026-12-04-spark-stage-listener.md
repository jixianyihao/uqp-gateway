# Spark Connect 按 stage 采集 executor CPU

目标是在查询结束时把可归属的 executor CPU 毫秒异步送入 Kafka，在 Iceberg 与 Adapter 完成记录关联，并用同一负载测量本地 P95 和 Driver CPU。

- [x] 在 `uqp-platform/uqp-spark-stage-listener/` 构建与 Spark 4.0.5、Scala 2.13 匹配的 Driver JAR。仅处理带平台查询标签的操作和实际执行过的 stage，累加纳秒，完成时换算一次。异常事件、队列拥塞和 Kafka 不可用时，查询可继续执行。
- [x] 在 `uqp-platform/deploy/usage-archive/` 给独立 Kafka 主题增加可选的 Iceberg 指标表。用环境、Spark 池、账号、查询 ID 关联基础明细，使先后顺序和重复投递不影响最终读数。基础完成事件和配额继续用已有接口。
- [x] 通过真实 Spark Connect 发起有 task 的查询，从运行中的服务采集 Kafka 记录并由归档作业写 Iceberg。按查询与原生 task 事件独立求和，核对毫秒、覆盖范围、去重及身份隔离。
- [x] 在隔离的 Driver 和 Executor 进程上交替开关 listener，对同一组预热后的查询保留原始时延、样本数、P95 和 Driver 进程 CPU 秒。记录环境、并发、差值和可外推的范围。
- [ ] 以生产目标 Spark Connect 4.3.0 的官方发行包单独验证外置 JAR、查询到 Kafka/Iceberg 的读数和开关性能。历史归档进程可继续使用已验证的 Spark 4.0.5/Iceberg 组合，两套 Connect 测量分开记录。
