# D06 与 E05 数据库变更与回退

**两张表均已获批。** V7 对应 D06 质量回执，V8 对应 E05 局部修复。下文使用 PostgreSQL 和现有全局唯一的 `ws_job_run.id`。以各版本迁移脚本为准，本次只在隔离测试库执行。

## 已落地版本的存储影响

| 能力 | 已有位置 | 变化 |
| --- | --- | --- |
| E01 任务图、E03 业务日 | 作业任务和冻结审批的 JSON | 新任务可带节点标识、依赖和业务日偏移。旧任务继续按原顺序执行。 |
| E04 区间补数、G03 时间线 | `ws_job_run` 及 `task_results_json` | 每个实际排队日对应一条运行记录。沿用现有审批关联，保存业务日、批次、投递状态和版本摘要。直连节点附实际启动偏移。Airflow 实例按需查询，不在此保存远端明细。 |
| D05 质量规则 | `ws_prep_flow.steps_json` 与已编译定义 | 规则保存为步骤。预览统计没有形成长期历史。 |
| A03 追问、A04 评测 | 会话内存和用户主动导出的本地文件 | 不新增服务端题库，不将问数结果行写入专家配置。 |
| A05 个人查询 | `ws_query`、`ws_query_version`、`ws_audit_log` | 用户确认后写查询、初始版本和创建审计。复用已有请求键和摘要列。不会自动新增共享授权。 |

以上既有功能沿用原存储。新增两表不回填存量记录。升级前应让旧调度实例停止领取新任务，防止旧代码忽略依赖或新排队状态。回退应用前核对在途补数和新格式任务。

## D06 · 按任务、规则和批次查看质量趋势

建议只持久化受信执行器回传的聚合计数，逐条对应某次真实运行、冻结规则和尝试。开发预览不混入已发布生产曲线。按规则版本分段，分母为 0 单独展示，未知计数不按 0 计算。阻断失败可能没有完整计数，必须显示“不可用”。

```sql
CREATE TABLE ws_quality_observation (
    run_id varchar(40) NOT NULL REFERENCES ws_job_run(id) ON DELETE CASCADE,
    task_key varchar(64) NOT NULL,
    rule_key varchar(64) NOT NULL,
    rule_sha256 varchar(64) NOT NULL CHECK (rule_sha256 ~ '^[0-9a-f]{64}$'),
    attempt integer NOT NULL CHECK (attempt > 0),
    policy varchar(8) NOT NULL CHECK (policy IN ('KEEP','DROP','FAIL')),
    outcome varchar(12) NOT NULL CHECK (outcome IN ('PASSED','VIOLATIONS','BLOCKED','UNAVAILABLE')),
    input_count bigint,
    invalid_count bigint,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id, task_key, rule_key, attempt),
    CHECK ((input_count IS NULL AND invalid_count IS NULL AND outcome IN ('BLOCKED','UNAVAILABLE'))
        OR (input_count IS NOT NULL AND invalid_count IS NOT NULL
            AND input_count >= 0 AND invalid_count BETWEEN 0 AND input_count
            AND ((outcome = 'PASSED' AND invalid_count = 0)
              OR (outcome IN ('VIOLATIONS','BLOCKED') AND invalid_count > 0)))),
    CHECK (outcome <> 'BLOCKED' OR policy = 'FAIL')
);
```

- 只接收与租户执行身份、运行 ID、已投递版本、节点和规则摘要完全匹配的回执。同一次尝试重复回传相同数据不新增记录，不同数据产生冲突审计。不能从任意任务的 SELECT 输出、日志或客户端提交的计数推断质量。
- 读取时先通过现有作业权限获取本租户运行记录，再以运行 ID 连接明细。建议计数仅开放给有该作业日志查看权的用户。无日志权的运行查看者仅看是否阻断。这里只读历史，不在租户调度阶段复查个人表权限。
- 先按作业和运行时间缩小范围，再用主键前缀读对应规则。默认每次展示最近 30 次，查询上限建议 100 次。每条规则每次尝试一行，容量随运行次数增长。初期建议跟随运行记录保留，删除运行时级联清理。不存异常样本、SQL、原始数据或凭证。

## E05 · 失败节点与受影响下游的修复

建议修复创建新运行，保留原运行与原结果。只允许在已发布显式任务图上选择确实失败的节点，服务端从冻结图计算受影响的下游。未重跑的上游只有在输入、业务日、版本及已成功产物可复用时才继承。缺少依据时不允许局部重放。不能用普通手工提交参数跳过质量门禁。

```sql
CREATE TABLE ws_job_repair (
    repair_run_id varchar(40) PRIMARY KEY REFERENCES ws_job_run(id) ON DELETE CASCADE,
    source_run_id varchar(40) NOT NULL REFERENCES ws_job_run(id) ON DELETE CASCADE,
    request_key uuid NOT NULL,
    request_sha256 varchar(64) NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    selected_keys jsonb NOT NULL,
    effective_keys jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (repair_run_id <> source_run_id),
    CHECK (jsonb_typeof(selected_keys) = 'array' AND jsonb_array_length(selected_keys) > 0),
    CHECK (jsonb_typeof(effective_keys) = 'array' AND jsonb_array_length(effective_keys) > 0),
    CHECK (effective_keys @> selected_keys),
    UNIQUE (source_run_id, request_key)
);
```

- 建议沿用作业运行权。预览和确认时分别校验当前操作人，并锁定同一租户和作业。两个运行必须同属该租户、作业、发布摘要和业务日。外键只能保证记录存在，不能单独保证上述业务约束。请求摘要绑定操作者、原运行、版本、日期和节点范围。
- 在同一事务内创建新运行及修复关联，复用现有同日期互斥与回执对账。发布产物必须明确支持受控局部执行。运行实例不能自行扩大、缩小范围或替换 SQL。旧 DAG 不具备该协议，需重新走 Git 审核后才支持。调度器仍用租户身份。
- 关联记录不保存日志与 SQL。与原始运行共同保留，清理时按整条修复链处理，避免仅删除父记录造成追溯中断。

## 上线与撤回条件

1. Flyway 升级前备份并核对迁移顺序，确认服务主体与回执配置。回退脚本放在 [ops/rollback](../../uqp-platform/uqp-workspace/ops/rollback) 下，不自动运行。仅允许停写后从最后一个已成功迁移的空表开始倒序回退。
2. 先在临时数据库验证重复回执、并发确认、跨租户及跨作业拒绝、旧记录缺失、清理与查询计划，再在非生产 Airflow 验证真实执行。无历史回填。
3. 回退先关闭新功能入口和新回执写入，等在途任务结束后保留只读数据。只有完成归档并核对无引用后再评估删表。
