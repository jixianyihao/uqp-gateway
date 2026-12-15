# E03 作业业务日期

同一个业务日贯穿作业的所有节点。适用于每天产出一次的维测报表。从「作业」进入编辑器，打开「启用业务日期」，选择作业时区和自然日偏移，复制日期字面量到需要限制分区的节点。保存只改草稿，需重新提审并发布才会影响企业调度。

```sql
SELECT model, SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0) AS fingerprint_rate
FROM datalake.terminal_ops.fold_fingerprint
WHERE dt = DATE '${business_date}'
GROUP BY model
```

| 场景 | 日期来源 |
| --- | --- |
| Git 发布的 Airflow 3 定时运行 | [数据区间结束时间](https://airflow.apache.org/docs/apache-airflow/3.0.6/templates-ref.html)转换到批准时区，再按日历偏移。例如上海 3 月 1 日 08:00、偏移 -1，2024 年取 2 月 29 日。缺少带时区的区间时失败。 |
| Workspace 立即运行 | 在服务端按生效版本的时区取当天并偏移。显式日期是最终业务日，不再偏移。 |
| 从记录重跑 | 默认选原业务日期，但执行当前生效版本。可改成作业默认或指定日期。历史日期冲突或新版本已取消日期时不直接重跑。 |
| 直接在企业 Airflow 手动触发参数化 DAG | 必须通过受控通道给出最终 `businessDate`。计划触发不接受日期覆盖。 |

## 接口与权限

- 作业启用时，所有内联任务都设置相同的整数 `businessDateOffsetDays`，范围 -31 到 0。至少一个节点使用完整日期字面量。支持多个日期槽位，但不支持替换表名、字符串、标识符、注释或查询引用。未启用的旧任务不改写。
- `POST /ws/api/v1/jobs/{id}/run` 可传 `{"triggerType":"MANUAL","businessDate":"2024-02-29"}`。只接受 1900 至 9999 年间真实存在的 ISO 日期。不得给未启用的作业强加日期。
- 开发和提审固定代入 2000-01-01 探测表访问。保存的 SQL 模板及偏移参与审批摘要。个人直连仍按本人授权执行。已发布企业任务仅校验运行权、版本和租户服务身份，撤销申请人的个人表权限不改变运行。
- 投递到 Git 的任务由批准 DAG 绑定，其他通道只在执行副本代入。发布后草稿可独立编辑。运行弹窗根据 `runTimezone` 与 `runBusinessDateOffsetDays` 展示 Git 版本，无需返回审批 SQL。

## 存储和限制

继续使用 `ws_job.tasks_json`、`ws_approval.payload_json` 和 `ws_job_run.task_results_json`。运行摘要的 `businessDate` 是该次实际选择，旧数据无此字段。无 DDL、迁移、回填。旧 DAG 字节保持兼容。外部 Airflow 自动产生的记录不会因此自动回流。生产需用实际企业 runner 核对日期、执行身份与发布摘要，尤其要核对目标 Iceberg 分区可否重复写入。
