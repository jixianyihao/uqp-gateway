# Airflow 3.4.1 自建集成（动态 DAG Factory + Listener）与企业回调

## 自建 Airflow 3.4.1 极简集成（推荐：2 文件、零 Sidecar）

针对自建 Apache Airflow 3.4.1，直接将本目录的两个标准文件放入 Airflow 即可，**无需额外 Sidecar 容器，也无需往磁盘批量生成 `uqp_*.py`**：

1. **`dags/` 目录放入 [uqp_dag_factory.py](uqp_dag_factory.py)**：
   - 按 `ETag` / `If-None-Match`（默认每 30s）从 Workspace `POST /ws/api/v1/internal/etl/hosted/releases` 拉取本租户已审批快照并在内存中动态注册**每作业独立 DAG**；Workspace 短暂重启时自动容错沿用本地缓存（默认 `UQP_FACTORY_MAX_STALE_SEC=600`）。
   - 同一独立 DAG 统一支持 **手动（`uqp_run-*` / `manual__`，含参数覆盖与下游 `Asset` 触发）、定时（`scheduled__`）、表更新（`asset_triggered__`）与 Airflow 3 原生补数（`backfill__`）** 四种运行方式。
2. **`plugins/` 目录放入 [uqp_listener.py](uqp_listener.py)**：
   - 监听 Airflow 3 `DAG Run` 与 `Task Instance` 状态变化，仅提取标量元数据（不含 SQL、日志或个人凭据），以 3 秒短超时秒级推送到 `POST /ws/api/v1/internal/etl/events`，驱动 Workspace 实时刷新进度与 Webhook 告警（推送失败绝不影响 Airflow 执行，Workspace 后台 `HostedRunSync` 提供 60s 低频兜底对账）。
   - 如需同步回推被 Workspace 纳管的团队既有原生外部 DAG，设置 `UQP_LISTENER_ALL_DAGS=true`。
3. **环境变量**：`UQP_WORKSPACE_URL`、`UQP_RUNNER_TOKEN_FILE`（对应 Workspace `UQP_ETL_RUNNER_CREDENTIALS` 中的 SHA-256 摘要）、`UQP_RUNNER_SCOPE_DIR`（含 `tenant`/`principal-id`/`client-id`/`token`）、`UQP_GATEWAY_ANALYTIC_URL`（+ 可选 `UQP_CA_CERT_FILE`）。

---

## 企业 Git 发布回调接口（质量检查、定时登记与节点修复）

本目录同时提供企业 Git 发布后的回调接口。共享托管与企业 Git 模式配置见 [Workspace Helm 部署说明](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md)。

[uqp_quality.py](uqp_quality.py) 处理由 Workspace 数据准备流程生成、审批发布后带有 `quality` 的只读节点。父 DAG 用 `TriggerDagRunOperator` 等待企业执行 DAG。检查未通过或回执未确认时，执行 DAG 必须失败，后续 `all_success` 节点才会被阻断。

## 接入现有执行 DAG

1. 将 `uqp_quality.py` 放进受信 worker 的 Python 搜索路径。企业执行 DAG 应限制触发者和修改者，只有其受信代码可以访问专用凭据。共享 Airflow 时按执行身份限制密钥和连接访问，避免其他 DAG 读取同一凭据。
2. 在密钥管理系统内用 `secrets.token_urlsafe(32)` 生成独立随机令牌。令牌只允许 32 至 256 个英文字母、数字、下划线或短横线。将原值写入执行器专用的 Airflow Connection 密码字段，将 `hashlib.sha256(token.encode("ascii")).hexdigest()` 写入 Workspace 配置。配置和轮换期间均不要打印原值。
3. Workspace 服务端环境变量 `UQP_ETL_RUNNER_CREDENTIALS` 是 JSON 数组。将下方占位内容替换为真实摘要。每个租户与服务主体组合、每个摘要都只能出现一次。未配置时服务拒绝回调。

   使用 [Workspace 生产 Helm 模板](../../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) 时，在 `gitRelease.secretName` 指向的专用 Secret 中增加 `runner-credentials` 键，内容是下面的摘要数组。确认 `gitRelease.enabled=true` 后设置 `gitRelease.runnerCallbacks=true`。默认关闭，不影响已有安装。开启但缺少该键时 Pod 无法启动。轮换摘要后须滚动更新 Workspace，原始令牌只交给执行器。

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

调用使用 [Airflow 3 任务上下文与 Connection 接口](https://airflow.apache.org/docs/apache-airflow/3.4.1/public-airflow-interface.html)。永久拒绝会抛出 [AirflowFailException](https://github.com/apache/airflow/blob/3.4.1/airflow-core/src/airflow/exceptions.py)，请保留其失败语义。任务超时与重试上限按审批配置设置，避免由无条件成功的末尾任务掩盖失败。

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

## 定时运行登记参考接口

[uqp_schedule.py](uqp_schedule.py) 与 [uqp_quality.py](uqp_quality.py) 同目录部署。此接口供企业自行接入，生成的 Git DAG 不自动安装回调。使用已发布版本绑定的元数据和上文的专用服务凭据，禁止从 `dag_run.conf`、任务参数或当前可变草稿选择身份及版本。

```python
from airflow.sdk import Connection
from uqp_schedule import ScheduledRunNotifier


def scheduled_notifier(release):
    return ScheduledRunNotifier(
        workspace_url="https://workspace.internal",
        tenant=release["tenant"],
        job_id=release["jobId"],
        approval_id=release["approvalId"],
        payload_sha256=release["payloadSha256"],
        service_principal_client_id=release["servicePrincipalClientId"],
        read_secret=lambda: Connection.get("uqp_terminal_quality").password,
    )
```

现场提供与该次运行对应的受信发布快照 `release`。仅为周期运行调用，可选两种接法。

- 在父 DAG 的首个任务执行前，以及父 DAG 成功或失败时，调用 `scheduled_notifier(release)(context)`。首个任务使用 `on_execute_callback`，DAG 结束使用 `on_success_callback` 和 `on_failure_callback`。按 [Airflow 3 回调说明](https://airflow.apache.org/docs/apache-airflow/3.4.1/administration-and-deployment/logging-monitoring/callbacks.html)，手工修改状态可能不会触发回调。现场需要监控回调失败并补发原事件。
- 已有受信调度事件通道时，直接调用 `scheduled_notifier(release).notify(dag_id=parent_dag_id, source_run_id=parent_run_id)`。这两个值取自已核验的父 DAG 事件。外部进程可将 `read_secret` 替换为企业密钥管理器的读取函数。

开始、成功和失败统一 POST `/ws/api/v1/internal/etl/scheduled/runs`，只发送 `tenant, jobId, approvalId, payloadSha256, servicePrincipalClientId, sourceRunId`。仅接受父 DAG 的 `scheduled__` 编号。Workspace 向 Airflow 核实实际状态，请求不携带运行状态、SQL、表数据或个人令牌。仅当 HTTP 200 响应只包含与本次运行对应的 `runId` 时确认登记。返回编号使用上文周期运行的哈希规则。超时重发保持原绑定和原运行编号，不触发作业重跑。

## 节点修复参考适配器

新审批的显式任务图可冻结 `repairProtocol: "uqp-repair-v1"`。旧审批保留原始 DAG 字节，需要重新发布才能启用节点修复。普通运行不加载修复模块，也不请求修复接口。修复从父 DAG 的真实运行编号 `uqp_run-fix-` 加 12 位小写十六进制识别，要求手动触发且请求摘要匹配已批准版本。

将 [uqp_repair.py](uqp_repair.py) 和 [uqp_quality.py](uqp_quality.py) 放到**运行父 DAG 节点的受信 worker** 的 Python 搜索路径中。适配器只需现场配置，无须在 Git DAG、作业参数或 `dag_run.conf` 中放连接标识或凭据。企业可以用遵守同一约定的本地适配器替换它。配置前先限制对受保护 DAG 和 Connection 的访问。

在模块所在目录计算连接 ID，参数取已发布 DAG 冻结的租户与服务主体客户端 ID。输出仅为连接名称。

```shell
python -c "from uqp_repair import connection_id; print(connection_id('terminal', 'etl.quality'))"
```

| Airflow Connection 字段 | 绑定值 |
| --- | --- |
| Connection ID | 上述结果，按租户和服务主体区分 |
| Host | Workspace 的 DNS 名，不带 URL、路径或端口 |
| Schema | 固定为 `https` |
| Port | 企业 HTTPS 端口，留空默认 443 |
| Login | 同一服务主体的客户端 ID，如 `etl.quality` |
| Password | 与上文 Workspace 摘要对应的专用令牌，通过密钥管理系统注入 |
| Extra | 仅绑定本租户，如 `{"tenant":"terminal"}` |

父 DAG 的 [TriggerDagRunOperator](https://airflow.apache.org/docs/apache-airflow-providers-standard/stable/_modules/airflow/providers/standard/operators/trigger_dagrun.html) 子类在 `execute` 内完成核验。每个节点单独 POST `/ws/api/v1/internal/etl/repair/decision`，使用与质量接口相同的 HTTPS 身份验证。请求严格包含 `tenant, jobId, approvalId, payloadSha256, servicePrincipalClientId, taskKey, sourceRunId, businessDate`。其中 `taskKey` 来自当前算子绑定的已发布节点，`sourceRunId` 为本次修复的 Airflow 父 DAG 运行编号。日期作业使用已绑定的最终业务日期，其他作业传空字符串。用户传入的执行范围、节点选择和身份不参与决策。

响应只能包含 `action, taskKey, sourceRunId`，后两项必须与请求完全一致。

| 决策 | 父 DAG 节点行为 |
| --- | --- |
| `EXECUTE` | 按冻结配置触发企业执行 DAG 并等待结果。质量回执记录在新的 `run-fix-…` 下 |
| `INHERIT` | 复用服务端确认的成功结果，直接正常返回，不启动执行 DAG |
| `EXCLUDE` | 当前节点不在修复范围内，直接正常返回，不启动执行 DAG |

后两种决策均保留 `all_success` 依赖语义，因此要从 Workspace 的修复范围判断实际执行了哪些节点。连接缺失、摘要冲突、响应异常或短暂重试后仍无确认时停止触发。禁止在异常处理分支中改为全图重跑。

## 离线验证

在仓库根目录用 Python 3.11 或更新版本执行以下命令。单测模拟 Airflow、HTTPS 和 SQL 返回值，现场上线前仍需用受信测试 DAG 核验真实连接、服务主体、异常阻断与 Workspace 回执。

```shell
python -B -m unittest discover -s integrations/airflow -v
```
