# 用量收据接收器

这是可选的内网服务。Trino HTTP listener、Spark Proxy（`uqp-spark-adapter`）和三种数据库的 DB Proxy（`uqp-db-adapter`）可以把完成事件直接发到这里。接收器与归档作业使用同一套规则，保留查询 ID、身份维度、状态、已报告的资源指标、配额用量和结束时间。接入 Adapter 和 Trino 两类生产者的配置见[启用独立收据](../README.md#启用-kafka-故障时的独立收据)。

## 部署和权限

从 `deploy/usage-archive` 执行 `docker build -f receipts/Dockerfile -t <registry>/uqp-usage-receipts:<version> .`，推送后在 [Kubernetes 清单](k8s.yaml) 固定该版本的镜像摘要。清单创建两个副本、ClusterIP、探针、资源限制、PodDisruptionBudget 和入站 NetworkPolicy。将策略中的命名空间和 Pod 标签替换为现场的内部 TLS Ingress Controller，确认 CNI 执行该策略。入口域名、TLS 证书和上游网络范围由现场配置。Ingress 将请求转发至 `uqp-usage-receipts:8080`，应关闭请求体和 Authorization 日志。

| 配置 | 现场值 |
|---|---|
| ConfigMap `uqp-usage-receipts` | 设置桶、前缀、稳定的 `UQP_RECEIPT_SOURCE_ID`、S3 区域和 HTTPS endpoint。归档作业使用同一个 source-id，并读取 `s3a://<bucket>/<prefix>/<source-id>/`。 |
| Secret `uqp-usage-receipt-tokens` | `trino.token` 和 `adapter.token` 各用一个由至少 32 个可打印 ASCII 字符组成的独立随机值。每个发送方只拿自己的值。接收器启动时读取，轮换时协调两端发布并监控 401。 |
| ConfigMap `uqp-usage-receipt-s3-ca` | 将 S3 私有 CA 链的 PEM 放在 `ca.crt`，由 `AWS_CA_BUNDLE` 指向。使用系统公共 CA 时可同时移除该挂载和变量。 |
| S3 身份 | 优先给清单中同名 ServiceAccount 绑定站点的工作负载身份，并按供应商要求投射专用令牌。使用 AK/SK 时，提供可选的 `uqp-usage-receipt-s3` Secret，键为 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`，临时凭据另加 `AWS_SESSION_TOKEN`。 |

授予该身份收据前缀的 `s3:GetObject`、`s3:PutObject`，并保证对桶内缺失收据的 GET 返回 `404 NoSuchKey`。AWS 在调用者缺少 `s3:ListBucket` 时会对缺失对象返回 403，按桶策略验证所需权限。新来源上线前，使用部署身份验证空键返回 404、实际写入后可读、其他身份无法写入该命名空间。使用 SSE-KMS 时同时提供相应的 KMS 权限。通过 S3 服务端加密、备份和生命周期策略设置保留期，并覆盖最长补录窗口。

## 请求与存储

| 请求结果 | 行为 |
|---|---|
| `POST /v1/receipts/trino` | 原生 QueryCompletedEvent，`Content-Type: application/json`，带 Trino 专用 `Authorization: Bearer …`。 |
| `POST /v1/receipts/adapter` | Adapter 原生 COMPLETED JSON，带 Adapter 专用令牌。 |
| 204 | 已写入完整对象，或已经读回并逐字节核实相同对象。 |
| 200 | 原生完成事件不属于平台采集范围，例如没有治理标签的外部 Trino 查询。已识别的在线服务查询进入资源明细。 |
| 400、401、413、415 | 分别表示输入不合法、令牌错误、请求过大、错误媒体类型。检查现场配置或独立留存的事件。 |
| 503 | 存储出错、权限不满足，或内容寻址键上的既有对象不一致。保留来源事件并重试。日志只记录来源和异常类别，`ReceiptConflictError` 需及时排查。 |

新事件先 GET 内容键 `<prefix>/<source-id>/<sha256>.jsonl`，收到 404 后发出一次带 `If-None-Match: *` 和内容校验的原子 PUT。顺序重投只需一次 GET。若并发创建时 S3 返回 412，接收器再 GET 核实完整内容。若自建 S3 忽略该条件（本次 SeaweedFS 3.93 实测如此），并发请求可以多次向同一键写入相同字节。成立条件是存储提供原子 PUT 和读后写一致性，且接收器独占这些内容键的写权限。已有不同内容会返回 503。监管要求的物理不可变性应由存储端 Object Lock、版本和访问策略保障。

独立的批量审计归档也可以向同一来源目录写新文件，使用独立文件名前缀（如 `batch-<uuid>.jsonl`）、标准原生终态 JSONL 和原子发布。Iceberg 用来源、引擎、查询 ID 去重。原始 Trino HTTP 请求可能含 SQL、计划和会话属性；接收器只把白名单字段落盘。

## 容量与运维

每一百万条不同的计量完成事件会创建一百万个小文件，至少产生一百万次接收端 GET 和一百万次 PUT。归档读取及 LIST、S3 版本、SDK 重试和复制另计。副本默认最多同时处理 8 个请求，连接池和请求体大小均有上限。8 MiB 默认请求体限制按整个原始 Trino 事件计算。按现场最大执行计划和并发内存调节 `UQP_RECEIPT_MAX_BYTES`，Ingress 应启用请求体缓冲、上传超时和相应的大小限制。S3 客户端连接超时 2 秒，单次读取超时 4 秒，标准重试至多两次 SDK 尝试；单请求可能涉及多次 S3 调用。

低流量场景可以逐事件直投。高流量场景可让已有的可靠审计采集器批量生成同格式 JSONL。监控 Ingress 的状态码和延迟、生产端未收到确认次数、S3 请求量和归档滞后。探针 `/livez` 表示进程可接请求，真实 S3 持久化能力应通过成功收据和错误指标观察。

## 验证

本地运行 `python -B -m unittest discover -s receipts -p 'test_*.py' -v`。真实对象存储测试只在专用测试桶执行，需提供 `UQP_RECEIPT_E2E_URL`、部署配置中的桶和前缀、相同的 Adapter token 文件以及可读该前缀的测试凭据，并使 `usage_events.py` 与 `receipt_app.py` 在 Python 搜索路径中可见。测试向服务投递两次相同的唯一查询，随后用独立 S3 GET 核对完整明细。现场还应确认使用错误 S3 密钥时服务返回 503，以及缺失时长的 Spark 事件返回 400。

配置额外的可写 `UQP_RECEIPT_E2E_SCRATCH_PREFIX` 后，第二项集成测试会记录初次和重复投递的 S3 操作、预置冲突字节并注入 PUT 签名错误。该前缀必须单独分配在归档读取目录之外。测试保留样本以便核对，由测试桶生命周期清理。
