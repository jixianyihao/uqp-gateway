# E05 局部修复的上游产物证明

局部修复需要复用原运行的成功产物时，Workspace 调用企业提供的 [RepairEvidence 接口](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/RepairEvidence.java)。仓库只提供接口、核验逻辑和契约测试，企业的执行记录与产物目录由现场接入。

## 何时需要证明

假设任务图是 `加载 → 清洗 → 汇总`，另有一个独立的审计分支。清洗失败后，若计划仅重跑清洗与汇总，需要证明加载节点原先的输入和产物仍可用。独立审计分支不进入证明范围。若所有必要节点都在重跑范围内，就无需调用企业接口。

| 场景 | Workspace 行为 |
| --- | --- |
| 需要继承的节点集合为空 | 不发现、不实例化适配器，按本次运行绑定生成确定性指纹 |
| 集合非空，只有一个实现且全部核验通过 | 返回 64 位小写十六进制指纹，供修复流程比对 |
| 缺少实现、发现多个不同实现、适配器异常、证明过期或任何字段不符 | 拒绝本次继承，返回 HTTP 409 和 `REPAIR_EVIDENCE_UNAVAILABLE` |

修复服务负责校验操作者的作业运行权、原运行状态和冻结发布版本，从任务图计算**范围外且必须复用的全部祖先**。不可把浏览器提交的列表或全部范围外节点直接用于核验。已失败、被跳过或状态未知的必要祖先应按阻塞项处理。证明只用于核实成功祖先的复用条件，不授予运行权限。

## 部署适配器

1. 在独立的企业实现 JAR 中实现 `io.uqp.workspace.domain.engineering.RepairEvidence`。实现类应公开，提供无参构造器。
2. 在 JAR 内建立 UTF-8 文件 `META-INF/services/io.uqp.workspace.domain.engineering.RepairEvidence`，文件内写入企业实现类的完整类名，一行一个。每个 Workspace 实例的应用类路径只能部署一个实现。若使用合并 JAR，请保留服务声明。
3. 由运维为适配器配置产物目录和执行记录的只读服务凭据、连接与查询超时。禁止从用户请求中选择实现、服务地址或凭据。不要用发布人的个人账号，也不要在此重查个人表权限。
4. 让所有实例使用相同的清单规范、可信来源和校时服务。重启后以具备可核验祖先的测试运行验收。仅测试空继承无法验证插件已经安装。

## 一次读取的契约

```java
List<Proof> inspect(Scope scope, List<String> inheritedKeys) throws Exception
```

每次需要继承时，适配器收到一次批量调用。键列表按自然顺序排序、不可修改，返回顺序任意。适配器必须为每个键返回一条证明。多余、缺失、重复、空记录均使整批无效。不得根据请求参数原样构造成功证明。

| 字段 | 可信数据来源与核验要求 |
| --- | --- |
| `scope.tenant`、`scope.jobId`、`scope.sourceRunId` | 原始执行记录中的租户、作业和 Workspace 原运行编号。Airflow 的父子运行编号需由现场系统关联到该编号 |
| `scope.approvalId`、`scope.payloadSha256` | 原执行绑定的审批编号和冻结发布载荷摘要。不可替换为最新草稿或最新审批 |
| `scope.clientId` | 原发布服务主体的 OAuth 客户端标识，须与可信执行记录一致 |
| `scope.businessDate` | 原运行使用的实际业务日期，格式为 `YYYY-MM-DD`。未启用业务日期时传空字符串 |
| `taskKey`、`succeeded`、`reusable` | 原执行的稳定节点标识。须证明确已执行成功，产物已完整提交且当前执行身份仍可复用 |
| `originalInputSha256`、`currentInputSha256` | 原运行使用的输入清单与当前修复将使用的输入清单各自的 SHA-256，必须相同 |
| `originalOutputSha256`、`currentOutputSha256` | 原成功产物清单与现场复查到的可用产物清单各自的 SHA-256，必须相同 |
| `validFrom`、`validUntil` | 使用 `Instant` 表示证明的生效和失效时刻。Workspace 在收到整批证明后按同一时刻检查，包含起点，不包含终点 |

所有 SHA-256 使用 64 位小写十六进制。企业适配器负责验证清单来源、签名或等效的完整性保障，以及实际的可读性与留存期。以 Iceberg 为例，清单可覆盖表 UUID、分区、快照 ID、提交版本与内容摘要，按固定编码和顺序计算。快照过期、分区被覆盖、产物已清理、原清单缺失或无法定位原运行时应拒绝复用。不能只比较表名、路径、行数或 Airflow 成功状态。

## 指纹与失效

核验通过后，Workspace 按以下顺序构造规范 JSON 数组，使用 UTF-8 编码计算 SHA-256。节点字典按节点标识排序。

```text
["uqp-repair-evidence-v1", tenant, jobId, sourceRunId, approvalId, payloadSha256, clientId, businessDate,
 {taskKey: [originalInputSha256, originalOutputSha256], ...}]
```

外部只使用最终指纹。指纹不携带明文清单、路径、SQL、凭据或有效期，也不能单独授权复用。重新签发证明但清单不变时指纹稳定。执行前应重新读取有效证明并与已确认的指纹核对。原运行、节点集合、审批、主体、业务日期或清单变化时应停止本次修复并重新评估。

## 验收

[RepairEvidenceTest](../../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/domain/engineering/RepairEvidenceTest.java) 覆盖固定摘要、无继承、证明续期、绑定错配、重复与遗漏、输入或产物变化、过期证明及错误脱敏。现场还应使用真实适配器核实以下行为。

- 首次核验与重新核验时调换证明的返回次序，或只续期，指纹保持一致。
- 替换测试分区或清理测试快照，核验返回 409，不能静默切换为整单重跑。
- 在隔离环境中移除实现或同时装载两个实现，非空继承返回 409，空继承仍可生成指纹。
- 断开测试服务，确认调用在现场配置的超时内结束。响应及日志不应出现原始错误、凭据、SQL 或产物路径。
