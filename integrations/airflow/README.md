# Airflow 3 企业执行器的质量检查

[uqp_quality.py](uqp_quality.py) 处理由 Workspace 数据准备流程生成、审批发布后带有 `quality` 的只读节点。父 DAG 用 `TriggerDagRunOperator` 等待企业执行 DAG。检查未通过或回执未确认时，执行 DAG 必须失败，后续 `all_success` 节点才会被阻断。

## 接入现有执行 DAG

1. 将 `uqp_quality.py` 放进受信 worker 的 Python 搜索路径。企业执行 DAG 应限制触发者和修改者，只有其受信代码可以访问专用凭据。共享 Airflow 时按执行身份限制密钥和连接访问，避免其他 DAG 读取同一凭据。
2. 在密钥管理系统内用 `secrets.token_urlsafe(32)` 生成独立随机令牌。令牌只允许 32 至 256 个英文字母、数字、下划线或短横线。将原值写入执行器专用的 Airflow Connection 密码字段，将 `hashlib.sha256(token.encode("ascii")).hexdigest()` 写入 Workspace 配置。配置和轮换期间均不要打印原值。
3. Workspace 服务端环境变量 `UQP_ETL_RUNNER_CREDENTIALS` 是 JSON 数组。将下方占位内容替换为真实摘要。每个租户与服务主体组合、每个摘要都只能出现一次。未配置时服务拒绝回调。

```json
[{"tenant":"terminal","servicePrincipalClientId":"etl.quality","tokenSha256":"<64 位小写 SHA-256 十六进制摘要>"}]
```

4. 在企业执行 DAG **已核验发布身份的任务分派逻辑**中调用下方函数。只将单个质量节点交给它。普通任务和 `prepared_result` 继续走原执行路径。质量分支失败时禁止退回通用 SQL 执行。将下方四个绑定值替换为现场固定配置，连接名称、服务地址、执行身份和密钥都不得从 `dag_run.conf` 或模板参数获取。

```python
from airflow.sdk import Connection
from uqp_quality import QualityRunner


def run_quality(open_readonly_cursor):
    def execute_sql(*, engine, cid, catalog, schema, sql):
        with open_readonly_cursor(
            engine=engine, cid=cid, catalog=catalog, schema=schema
        ) as cursor:
            cursor.execute(sql)
            columns = [{"name": col[0]} for col in cursor.description]
            rows = [list(row) for row in cursor.fetchmany(2)]
            return dict(status="SUCCEEDED", truncated=False, rowCount=len(rows),
                        columns=columns, rows=rows)

    QualityRunner(
        workspace_url="https://workspace.internal",
        tenant="terminal",
        service_principal_client_id="etl.quality",
        runner_dag_id="terminal_etl_runner",
        read_secret=lambda: Connection.get("uqp_terminal_quality").password,
        execute_sql=execute_sql,
    )()
```

在已有 Python 任务中执行 `run_quality(open_readonly_cursor)`。示例的 `open_readonly_cursor` 由现场注入，须以配置绑定的租户服务主体为 TRINO 或 SPARK 打开只读游标，校验允许的集群与路由，执行单条查询并等待完成。接入异步 Spark 时适配器须等到成功终态，并能识别截断和失败。不要用个人账号兜底，也不要重新检查发布人的表权限。禁止将凭据、请求头、完整上下文、SQL 或结果明细写到日志或 XCom。

调用使用 [Airflow 3 任务上下文与 Connection 接口](https://airflow.apache.org/docs/apache-airflow/3.0.6/public-airflow-interface.html)。永久拒绝会抛出 [AirflowFailException](https://github.com/apache/airflow/blob/3.0.6/airflow-core/src/airflow/exceptions.py#L105)，请保留其失败语义。任务超时与重试上限按审批配置设置，避免由无条件成功的末尾任务掩盖失败。

## 执行与回执

两个接口都通过固定的 HTTPS 根地址 POST JSON，使用专用的 `Authorization: Bearer <token>`，校验证书和主机名，不跟随跳转。不要附带浏览器 Cookie 或个人令牌。

1. `/ws/api/v1/internal/etl/quality/resolve` 接收 `tenant, jobId, approvalId, payloadSha256, servicePrincipalClientId, taskKey, sourceRunId, runnerRunId`。后两项分别取父 DAG 传入的原运行编号和当前执行 DAG 的实际 `dag_run.run_id`。本地先核对 DAG、运行、节点及绑定身份，服务端再核对发布版本和原运行。手动或补数从 `uqp_run-…` 去掉 `uqp_` 即得 Workspace 运行编号。定时运行以 `scheduled__` 开头，编号为 `run-` 加租户、作业、原运行编号组成的紧凑 UTF-8 JSON 数组的 SHA-256 前 36 位小写十六进制。
2. 服务端返回 `runId, ruleKey, ruleSha256, policy, countSql, engine, cid, catalog, schema`。执行器比对运行编号、规则、摘要和策略，仅执行服务端从审批快照重建的计数 SQL。查询的列顺序必须为 `checked_rows, failed_rows`，必须成功且完整返回一行。两列只接受非负 64 位有符号范围整数或规范十进制字符串，异常数不能超过总数。未确认运行或规则身份时，既不执行查询也不写入回执。
3. `/ws/api/v1/internal/etl/quality/observations` 接收 `tenant, jobId, runId, approvalId, payloadSha256, servicePrincipalClientId, taskKey, ruleKey, ruleSha256, attempt, policy, outcome`。计数可用时另附十进制字符串 `inputCount, invalidCount`，分别对应上述两列。尝试序号取真实 `ti.try_number`，从 1 起算，最多为已审批的 `maxRetries + 1`，且不超过 6。

| 检查结果 | 回执 | 执行行为 |
| --- | --- | --- |
| 异常数为零，包括空表 | `PASSED` | 继续 |
| KEEP 或 DROP 有异常 | `VIOLATIONS` | 继续，DROP 的过滤由已发布数据处理 SQL 执行 |
| FAIL 有异常 | `BLOCKED` | 确认回执后永久失败 |
| 查询异常、统计缺失或结果不可信 | `UNAVAILABLE` | 不带计数，确认回执后失败，可按审批策略重试 |

新回执返回 HTTP 201 和 `{"created":true}`，同内容重发返回 HTTP 200 和 `{"created":false}`。同一运行、节点、规则和尝试的内容冲突时，HTTP 409 `QUALITY_RECEIPT_CONFLICT` 将终止任务。连接超时、HTTP 408、429、5xx 或 409 `QUALITY_RUN_NOT_READY` 等短暂失败在本次请求内最多发送 3 次，等待间隔为 0.25 秒和 1 秒。回执重发复用原始字节，不重新查询。始终未获确认则任务失败。若调度器启动下一次尝试，会用新的尝试序号重新核验并查询。

## 离线验证

在仓库根目录用 Python 3.11 或更新版本执行以下命令。单测模拟 Airflow、HTTPS 和 SQL 返回值，现场上线前仍需用受信测试 DAG 核验真实连接、服务主体、异常阻断与 Workspace 回执。

```shell
python -B -m unittest discover -s integrations/airflow -v
```
