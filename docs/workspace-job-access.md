# 工作台作业、运行记录与日志授权

面向项目负责人、普通成员及平台运维。适用于工作台数据库 V4。生产架构沿用[共享 Airflow 接入设计](architecture/airflow-integration.md)，本轮实现其中的作业权限和运行可见性。未改变企业 DAG、调度时钟、原生 Kubernetes Spark 或 Trino 集群。

本文说明当前版本的实际权限。目标业务角色和负责人交接规则见[租户角色与数据权限规格](architecture/workspace-permissions.md)。当前作业 VIEWER 只约束该作业，无法替代租户级只读限制。

## 给作业负责人

新建作业后，只有创建者可以看到。先在 **作业调度 → 授权** 添加账号或明确授权全租户。绑定项目时，“全体”仅覆盖该项目内的本租户成员。项目成员名单和作业授权取交集。加入项目本身没有作业权限。

| 想让同事做什么 | 在授权窗口中设置 | 可以看到什么 |
| --- | --- | --- |
| 查看进度 | 查看者 VIEWER | 作业摘要、历史状态、触发人、节点状态与耗时。不会返回任务 SQL、原始错误或日志 |
| 帮忙排障 | 查看者，另选 LOG | 在运行详情查看经过脱敏的 Airflow 日志。不能运行或编辑 |
| 维护任务 | 编辑者 EDITOR | 拥有引用查询的读取权时可编辑任务，运行和查看日志分别勾选 |
| 执行与重跑 | 编辑者，另选 RUN | 用当前登录人的权限提交。所有 SQL 节点必须先通过[表级读写权限检查](table-authorization.md)。重跑需要同样的 RUN 授权，不能利用触发人身份读取日志 |
| 委托管理 | 指定个人为 OWNER | 可授权、编辑、运行、看日志和删除。只有原始创建者能更改项目绑定。当前删除作业会同时删除其运行记录 |

同一人可同时匹配个人与全体授权，有效权限取并集。撤销个人授权时仍应核查全体授权。清空授权保存后恢复为仅原始创建者可见。租户管理员和平台管理员可以管理本租户项目名单，查看作业、运行及日志仍需业务授权。平台管理员的共享 DAG 运维权限独立管理。

**项目示例**　租户管理员在 **作业调度 → 项目成员** 输入项目 ID `retail`，点击加载，填写每行一个账号，第一次保存即创建项目。项目 ID 最长 64 位，以英文字母或数字开头，可含点、下划线和短横线。名单包含创建者 alice、排障人员 bob 和业务人员 carol。alice 在作业授权中绑定 `retail`，全体授予查看者，另给 bob 查看者和 LOG。carol 能看到状态，bob 还能看脱敏日志，其他项目成员看不到该作业。

**变更与撤权**

- 移除项目成员会同时清理该成员在项目作业上的个人授权。重新加入不会自动恢复这类授权。项目成员限制对原始创建者也生效，误移除需管理员恢复其项目成员资格。删除或清空之前先确认仍有人能管理作业。
- 从项目解除绑定之前先检查全体授权。保留全体授权并解绑会把可见范围扩大到整个租户。
- 新提交、查看历史运行、读取缓存日志都按当前授权判断。已交付 Airflow 的任务不再回查提交者的表权限，排队和自动重试沿用同一份任务内容。个人撤权不会自动停掉已发布的计划。紧急停跑要在调度平台暂停对应计划并单独取消在途运行。已收到的页面副本、导出数据不会被远程收回。
- 网页保存时提交加载时的版本。收到 409 时，关闭弹窗，重新加载并核对他人的变更。不得沿用旧名单直接覆盖。
- 若作业引用的已保存查询被撤权或删除，工作台隐藏任务定义和 SQL 副本，拒绝编辑与运行。恢复原查询权限后可以继续。原始创建者也可通过 `PUT /ws/api/v1/jobs/{id}` 提供完整的非空新任务列表修复引用，无须删除运行历史。

## 给接口和运维人员

所有路径相对 `/ws/api/v1`。浏览器使用当前用户会话及已有请求保护。租户、账号和实际所有者由服务端解析。客户端传入的 owner 无法授予访问权。下例中的 revision 仅示意，实际请使用对应 GET 返回的原始字符串。

| 接口 | 权限与行为 |
| --- | --- |
| `GET /jobs`、`GET /jobs/{id}` | 按当前权限返回 `canEdit`、`canRun`、`canDelete`、`canManageAcl`、`canBindProject`、`canViewLogs` 和可空的 `projectId`。无编辑资格时 tasks 为空 |
| `GET /jobs/{id}/runs`、`GET /runs?jobId=…&limit=…`、`GET /runs/{id}` | 按作业当前权限过滤，limit 在过滤后生效。作业运行响应、历史列表、详情及计算概览均不提供缓存原文、SQL、调度器链接和原始错误 |
| `GET /compute/overview` | recentJobRuns 仅包含当前账号可见的最近 20 条运行 |
| `POST /jobs/{id}/run` | 要求 RUN 及有效的任务引用权限。当前沿用已有手动运行协议，不接收指向其他 DAG 的控制指令 |
| `GET /runs/{id}/airflow-logs` | 要求 LOG，按所属作业检查权限。使用持久化的运行绑定，要求匹配配置的 DAG 和 `uqp_运行ID`。未核实的历史绑定不转发也不返回缓存。实时日志来自该次运行实际节点和尝试次数 |
| `GET/PUT /acl/job/{id}` | 仅创建者或个人 OWNER 管理，PUT 整体替换。省略 projectId 保留原项目，null 解除绑定。省略 actions 不授予扩展操作。显式空数组 entries 表示清空共享 |
| `GET/PUT /job-projects/{projectId}/members` | 仅平台管理员和当前租户管理员。GET 未建项目返回空名单及版本 0。PUT 整体替换，空数组会清空成员 |

**项目成员请求示例**

```json
{"revision":"0","members":["alice","bob","carol"]}
```

**作业授权请求示例**　租户的实际 ID 是 sales，项目 ID 是 retail。

```json
{
  "revision": "0:0",
  "projectId": "retail",
  "entries": [
    {"granteeKind":"TENANT","granteeId":"sales","permission":"VIEWER","actions":[]},
    {"granteeKind":"USER","granteeId":"bob","permission":"VIEWER","actions":["LOG"]}
  ]
}
```

- 401 表示未登录，404 表示资源不存在或不可见，403 表示可见但缺少动作授权。400 表示非法对象、角色或动作，409 表示版本冲突。为兼容原接口，未提供 revision 的客户端仍按全量替换处理。自动化调用也应先读后写并保留版本。
- 运行列表通过 canRun、canViewLogs、hasAirflowLogs 控制操作。仅授权日志接口返回诊断内容，客户端禁止复用上一条记录的响应。日志读取不缓存。每段输出最多 8,000 个字符，常见授权头、Cookie、令牌、密码和明显的 SQL 片段将被遮盖。多行 SQL 之后缺少日志前缀的文本可能一并省略。脱敏规则不能识别所有业务敏感值，仍需限制 LOG 授权。
- 通过工作台以外的 Airflow 原生 UI、对象存储、外部日志平台或原用户查询历史访问时，继续服从各自的独立授权与留存策略。本轮没有修改外部平台账号、已保存的历史原文或调度端的执行身份。

## 升级和回退

1. 在与生产隔离的副本上核对备份可恢复，检查作业 owner、空 ACL、既有租户级 EDITOR 或 OWNER 以及未登记的账号。以下只读查询列出迁移前需要确认的可见范围。

```sql
SELECT j.tenant, j.id, j.owner,
       COUNT(a.id) AS explicit_grants,
       COUNT(a.id) FILTER (WHERE a.grantee_kind = 'TENANT') AS tenant_grants
FROM ws_job j
LEFT JOIN ws_acl a ON a.tenant = j.tenant
                  AND a.resource_kind = 'job' AND a.resource_id = j.id
GROUP BY j.tenant, j.id, j.owner
ORDER BY j.tenant, j.id;
```

2. [V4 迁移](../uqp-platform/uqp-workspace/src/main/resources/db/migration/V4__job_access.sql) 保留原租户与所有者，不按部门分配项目。过去未配置 ACL 的作业收紧为仅创建者可见。既有显式编辑者保留 RUN，不自动获得 LOG。个人 OWNER 保留管理能力。旧的全租户 OWNER 不再作为全员管理授权生效，升级前由创建者重新指定个人负责人。
3. 在旧副本上先停止对外开放作业、运行、计算概览与授权接口，保留已接收的任务。使用包含新 UI 的工作台包，启动时由 Flyway 执行 V4。所有提供这些接口的副本升级完成后再开放，避免旧副本继续使用旧的租户可见性规则。
4. 用同租户两个项目、一个外租户和一个已撤权账号复测表中操作。确认未授权请求不读取 Airflow，撤权后历史列表与详情一致，项目名相同的其他租户不可见。对照工作台审计中的 RESOURCE_ACL_UPDATE 和 JOB_PROJECT_MEMBERS_UPDATE，确认操作者及受影响资源。
5. 回退时先冻结相关入口，保留 V4 数据和最近授权快照。旧程序不理解新项目和动作权限，不能直接恢复其对外服务。先验证兼容修复或恢复隔离备份，重新核对撤权记录后再恢复流量，避免重新开放已收回的作业。

自动化用例见 [JobAccessTest](../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/JobAccessTest.java)、[日志脱敏测试](../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/domain/engineering/JobLogRedactorTest.java) 和[网页授权测试](../uqp-platform/uqp-sql-editor/src/pages/lakehouse/jobAccess.test.ts)。测试场景包含本地 PostgreSQL、Redis、模拟的 Console 和 Airflow。真实生产 DAG 绑定属于[下一项验收](superpowers/plans/2026-12-12-airflow-governance.md)。
