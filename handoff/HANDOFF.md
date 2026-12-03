# UQP 工作交接记录（持续更新）

最后更新：2026-12-02 10:00（本机时间）。接手的人或工具先读完本文件，再按「接下来做什么」往下推进。

## 1 东西都在哪
- **设计文档（基线）**：最新定稿，涵盖租户模型、成熟组件选型与 PostgreSQL 15 配置库。
  - 概要设计：`D:\code\bigdataprj\trino-gateway\unified-query-gateway-hld-v2.md`
  - 详细设计：`D:\code\bigdataprj\trino-gateway\unified-query-gateway-lld-v2.md`
- **网关代码**：`D:\code\bigdataprj\trino-gateway\trino-gateway`，git 分支 `feat/uqp-gateway`，改动都没提交，用户没要求就不要提交。
  - `gateway-ha` 是上游内核，加了扩展点（允许改）；
  - `uqp-gateway-plugin` 是平台模块。
- **平台其余代码**：`D:\code\bigdataprj\trino-gateway\uqp-platform`，不在 git 里。
  - `uqp-console`：管理台，后端加页面；
  - `uqp-adapter`：spark/db 执行代理；
  - `uqp-usage-meter`：Kafka 计量；
  - `uqp-sql-parser`：Python sqlglot；
  - `bd-cli`：命令行工具；
  - `deploy/k8s-local`：本地 K8s 的 infra、apps、docker、scripts。
- **本地集群**：Docker Desktop 的 kind 集群，context `docker-desktop`，命名空间 `uqp`。
- **构建方式**：
  - 在 Docker 构建镜像 `uqp-maven-builder:25` 里构建，Maven 缓存卷用 `uqp-m2-cache`；
  - 源码用 tar 拷进容器（排除 `target/` 和 `.generated`），加 `-T 1`。
- **一键脚本**（在 `uqp-platform/deploy/k8s-local/scripts/`）：
  - `build.ps1`：构建所有镜像，每次打不同的标签；
  - `deploy.ps1`：部署；
  - `init-certs-and-secrets.py`：生成证书和密钥；
  - `verify-all-e2e.py`：端到端测试，在 `uqp-client` Pod 里跑。
  - 说明见同目录的 `README.md`。
- **本目录**：
  - `briefs/`：每轮的任务说明；
  - `results/`：每轮的完整结果（JSON）；
  - `owner-decisions/`：用户定下的规矩，必须遵守。

## 2 必须遵守的规矩（详见 owner-decisions/）
- **安全与沟通**：
  - 企业内部用，安全只求身份可信，不做防攻击。
  - 不要瞎编，拿不准就问用户。
  - 回复用户要用大白话中文。
- **架构**：
  - Trino、Spark 是主线；MySQL/CK/Doris 的 db-adapter 和网站入口只是扩展。
  - 网关是唯一管事的地方：认证、权限、租户、资源组、限额、选路都在网关。Trino 和 Spark 只管执行。
  - 计量走 Kafka，由 `uqp-usage-meter` 消费。
  - 网站入口先走标准 Trino 协议；自定义的同步/异步接口默认关闭，以后再做。
  - Spark 接真实的 Spark Connect 驱动。
  - 允许改上游 trino-gateway，保留扩展点、修它们的 bug。
- **配置与运维**：
  - 所有限额都在 console 页面上在线改，热生效、不重启，并留痕。
  - 本地 K8s 要精简：网关 1 副本，Trino 堆 1g。
- **设计文档**：精简，不写过程信息；一个概念只用一个名字。
- **Java 实现**：尽量用成熟组件，不要自己造轮子（2026-12-01 用户新要求，见 `prefer-mature-components.md`）。
- **git**：GitHub 只读；不提交、不推送，除非用户要求。

- **用户优先要求（22:45）**：先保证 Spark 数据面在本地集群上端到端跑通（真实 Spark Connect）；console 页面能用即可，用户看过页面后再调整逻辑。

- **新版 console 已先行部署（00:16）**：镜像 `uqp-console:20261202-001454`，HTTPS 8443。本地看页面：`kubectl -n uqp port-forward svc/uqp-console 18443:8443`，打开 https://localhost:18443，浏览器提示证书不受信任时点继续访问；用模拟统一登录里 vip_admin 那一项的令牌登录。新网关上线前，总览里各租户的在跑数、用量页会提示网关还没有按租户计数。console 复核（`wf_9ec28a6e-bf4` 的 check 步骤）还在跑，若有改动，最终集成时一起重新部署。

## 3 进度
| 事项 | 状态 | 细节在哪 |
|---|---|---|
| 第一轮 + 第二轮 + 租户接线 + UI 整理 | 全部已完成并验收通过 | `results/round1-fix-results.json`、`results/final-integration-results.json`、`results/console-ui-polish-results.json` |
| 成熟组件替换（11/12 完成，#11 `bd-cli` 按前提保留；Spark Connect 保持官方协议包 + gRPC） | 已完成并验收通过 | `results/mature-components-results.json` |
| 平台配置库与 Trino 资源组库切换为 PostgreSQL 15（保留 `uqp-biz-mysql` 作为演示外部业务库 `cid=48`） | 已完成并全量验收通过（全模块单测 + 真实 PG 15 + 96 项部署测试 + 17/17 E2E 全绿） | `results/mature-components-results.json` |

## 4 租户：Fable 复审后定下的改动（还要写进文档和代码）
1. **Trino 自带资源组只做整集群兜底**：每个集群一棵树，`global` 下分 `analytic`、`serving`、`other`。选择器把 `uqp.wl=ETL/ADHOC/AGENT` 落到 analytic，`SERVING` 落到 serving，其余落到 other。不再按负载类型细分；租户内要按负载分开，就建不同的资源组。Trino 转发组的总并发等于组内各集群 analytic 部分之和。
2. **租户的整个生命周期**：
   - 新建：一次保存建好租户、管理员、至少一份份额和默认资源组（预填）。
   - 归属：人员和服务账号只能指向已有默认资源组的租户。
   - 迁移：平台管理员可以把服务账号、资源组（连同规则）迁到别的租户。
   - 删除：没有人员和服务账号后才能删，删的时候一并删掉规则、资源组、份额、管理员；原成员按上级部门的租户或公共租户重新归属。
3. **配额与物理资源脱钩**（2026-12-01 22:35 用户定：「配额不要和物理资源强绑定」「大道至简，不要过度抽象过度管理」）：
   - 每个租户在每种引擎上只有一个配额数：Trino 最多同时跑几个、Spark 最多同时跑几个，不跟具体集群、池挂钩；整数 ≥ 0，0 或没配就不能跑业务表查询（和资源组并发里 0 表示不限是两回事）。
   - 租户能用哪些 Trino 转发组和 Spark 池，单独配一张允许清单，只配能不能用、不配数；只给一家用就是独占，给几家用就是共用。资源组只能选清单里的。
   - 物理容量另外保护：Trino 靠各集群自带资源组（第 1 条），Spark 池总并发由网关计。配额和容量不对账，没有保底，也没有合计和总量的比对。
   - 网关按租户、按引擎计数：Redis 键 `uqp:conc:tenant_z:{tenant}:<trino|spark>`，用 `{tenant}` 脚本判断，满了回 429 `TENANT_QUOTA_FULL`；占位记录存 `tenant` 和 `engine`，计量服务兜底释放时一并清掉。
   - 表与接口约定（与 console 接线商定，具有约束力）：见 `briefs/wiring-brief.md` 末尾「Table and API contract」。配额直接放在 `uqp_tenant` 的 `trino_quota`、`spark_quota` 两列，允许清单是 `uqp_tenant_allow`。
   - 每个资源组都必须指定 Trino 转发组；删掉 `uqp.default-trino-group`。只用 Spark 的租户也要把一个 Trino 转发组放进允许清单（Trino 配额可以是 0），结构探测不占配额。
4. **租户之间只看份额和平台单查询上限**。1 天/7 天用量限额归各租户自己的资源组管。
5. **平台单查询上限只留运行时长两项**（Trino、Spark，Spark 为 3 小时）。网关取「资源组的值」和「上限」中较小的那个，资源组没填就用上限。上限放进网关快照，在 console 的保护上限页面上改。CPU、扫描量、内存不设平台上限，由各集群自己兜底。
6. **回滚按对象做**：用 console 已有的变更记录（改前改后的值），能编辑这个对象的人就能恢复它；租户管理员能看到本租户的变更记录。删掉全局版本表 `uqp_config_version` 和 `uqp_config_active`。
7. **HR 查不到人时**：有 PERSON 归属就按 PERSON 归属走，否则归公共租户。文档里写明。
8. **手动释放占位只有平台管理员能做**。要说明释放只清计数，不会停掉查询。
9. **接口里的租户**：
   - 列表和新建：在路径或参数里写明租户；
   - 修改和删除：以库里那一行的租户为准；
   - 服务端检查调用者是不是这个租户的管理员；
   - 不在会话里保存「当前租户」。
10. **文档整理**：
    - 第 11 章只放租户独有的内容：表、怎么定租户、角色和页面；
    - 份额计数并进 §3.3，别处只写一句指向第 11 章；
    - 统一用词：「总并发」「Trino 转发组」「平台单查询上限」「租户」；
    - 术语表补上「Spark 池」和「份额」两条。
11. **兜底资源组表 `uqp_trino_backstop` 加 `environment` 列**：
    - 新集群的组和选择器一起写入；
    - `environment` 不能重复；
    - console 要能访问 Trino 的 `/v1/info`。
12. 「保底 + 上限」不做：配额与物理资源脱钩后不需要（见第 3 条）。

## 5 接下来做什么
- 当前主线（成熟组件替换 + PostgreSQL 15 切换 + 本地集群全量部署与 17/17 E2E）已全部完成。
- 待用户拍板项见第 8 节；用户确认后按需收口或提交 git（目前未 commit/push）。

## 6 已知的未决事项（摘要）
- `.generated/`（含现网密钥）不在 git 里，需用户另行备份。
- 第 8 节的若干产品/运维细节待用户确认。

## 7 后台任务（本会话的工作流；换工具后以文件状态为准）
- `wf_1286bf17-5a9` 第二轮：**已停**（23:15）。五条线都写完了；执行代理、console、部署、命令行四条线已复核；网关两遍写完，但它自带的网关复核和集成没跑，由下面两个工作流接替。各代理结果在 `results/round2-partial-results.json`。
- `wf_c69d0c45-1dd` 租户先行：已完成，结果在 `results/tenancy-groundwork-results.json`（按「每个集群/池一个份额」写的，接线时改成最终模型）。
- `wf_d9e52b3a-484`：**已完成**。概要/详细设计已按最终模型改好（结果 `results/tenancy-docs-meter-results.json`）；计量服务已改成按租户、按引擎释放（99+ 个测试通过）。文档代理留下的待用户确认项：Trino 平台单查询上限的默认值；公司 Redis 是单入口还是直连集群节点。
- `wf_0dd5a1d2-864`：**已完成**。部署侧接线：Trino 兜底初始配置改为 global → analytic/serving/other；console 访问 Trino 资源组库用 Secret `uqp-console-trino-rg`（url/user/password），MySQL 账号 `uqp_console_rg` 只有 trino_rg.* 的增删改查；放通 console → Trino:8080。87 个测试全过。结果 `results/tenancy-wire-deploy-results.json`。
- **console 冲突（23:06，已解决）**：起初怀疑是 Codex，查实是本会话 console 接线代理的第二份副本（给运行中的工作流代理发消息时被拉起的），两份同时写 `uqp-console`。两份和原工作流 `wf_f273d65b-be3` 都已停掉，换成新工作流 `wf_9ec28a6e-bf4`：先把两份写到一半的代码合成一份，再做完并复核。经验：不要给运行中的工作流代理发消息。
- `wf_f273d65b-be3`：已停（出现重复副本）。
- `wf_9ec28a6e-bf4` console 接线：**已完成并复核**（结果 `results/tenancy-wire-console-results.json`）。257 个测试全过；运行时 143 项租户隔离检查全过；兜底资源组在真实 Trino 484 上验证；平台管理员和租户管理员两种视角的页面都能用。复核修了 1 个缺陷（租户 id 大小写）。最终集成时 e2e 要在 serving-disable 段给服务账号请求体加 `"tenant": "public"`，租户 id 一律小写。未实现：离职流程的专用凭据（目前按人吊销只有平台管理员能做）。
- `wf_a8fd9cba-946` 网关接线：**已完成并复核**（结果 `results/tenancy-wire-gateway-results.json`）。第二轮网关两遍和租户接线逐项确认；gateway-ha 32/32、插件 190+ 测试通过；复核修了启动日志打出 Redis 密码的问题并补了测试。
- `wf_e95cdd2a-a84` 最终集成：**已完成，端到端 17/17 全部通过**（含 spark、e7 租户、e3 console 宕机演练；结果 `results/final-integration-results.json`）。镜像：网关 `uqp-gateway:20261202-014225`、console `uqp-console:20261202-012313`，其余见 `.generated/image-tags.json`。修了：trino-cli 带的 X-Trino-Original-User 导致 Trino 冒充检查失败（网关现在把它设成已验证账号）；网关滚动发布加 maxUnavailable 0 和 25 秒 preStop；网关镜像加 --enable-native-access；删掉旧密钥 uqp-internal-api-token；收回 uqp_admin 对 trino_rg 的权限。遗留：`.generated`（含现网密钥）要用户自己找地方另存；uqp-mysql-secret 里旧 root 密码可删；平台 MySQL 上 biz_ro/biz_rw 用户和 uqp_biz 库可手工删；旧镜像约 13.9 GB 可清。
- `wf_698d4134-2da` 集成预备：**已完成**（结果 `results/integration-prep-results.json`）。
  - 已部署：密钥轮换、Redis/Kafka 有状态部署、Kafka 审计主题、Trino 兜底资源组、真实 Spark Connect 4.0.5、执行代理、解析服务、计量服务、客户端（新 bd-cli）。镜像标签记在 `uqp-platform/deploy/k8s-local/.generated/image-tags.json`。
  - Spark 数据面已在集群上直接验证：令牌认证、类型、28 万行多页无上限、取消、计量都通过（用网关签名密钥直连执行代理，12/12）。
  - 测试脚本 `verify-all-e2e.py` 已重写：17 段，各段单独报通过/失败/跳过；租户 E7 用 `--tenancy` 打开。
  - 旧网关和旧 console 暂时和新部署的部分对不上：Redis 密码、console 的 HTTPS、db 执行代理取凭据。换上新镜像就好。
  - 密钥现值在 `uqp-platform/deploy/k8s-local/.generated/`（不进 git）；轮换前后的备份在临时目录，全部通过后要另存一份。
  - 最终集成只剩：`.\build.ps1 -Only gateway,console`，然后 `.\deploy.ps1`，再跑 `python verify-all-e2e.py --tenancy`，修到全绿。网关要给 `UqpAirConfig.setRedisUri` 加 `@ConfigSecuritySensitive`，否则启动日志会打出 Redis 密码。
- `wf_524e0f6d-57d`：**已完成**。`uqp-platform/README.md`（151 行）；前几轮的文档修正已并进概要/详细设计（网站入口走 Trino 协议、console HTTPS 与按调用方拆令牌、取凭据接口、Spark 执行代理、完成记录、计量服务、部署与网络、解析服务、bd-cli 等）；成熟组件替换计划 `briefs/mature-components-plan.md`（12 项，按风险和价值排序；Spark 官方客户端评估后不换）。结果 `results/parallel-deliverables-results.json`。
- **界面方向（用户 01:00）**：操作流程尽量简化；流程申请、审计记录等管理灵活性功能以后再做，本期只优化 UI。约束写在 `owner-decisions/console-ui-direction.md`，界面整理工作流会读到。
- `wf_9fa4b0f2-b8d` console 界面整理：**已完成并已部署**（console `uqp-console:20261202-030446`；结果 `results/console-ui-polish-results.json`，截图 `scratchpad/ui-polish/final/`）。只改了 `ui/**`，79 处接口调用前后一致；去掉大段说明，改成小问号；每页统一「标题 + 一句用途 + 一个主按钮」；不能做的操作提前置灰并写明原因；窄窗口不横向滚动。部署后 e2e 的 console、serving、e7 三段复跑全部通过。
- 第二轮已完成各代理的结果：`results/round2-partial-results.json`。逐个代理结果都在 `C:/Users/ouyan/.claude/projects/D--code-bigdataprj-trino-gateway/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/subagents/workflows/<run>/journal.jsonl`。

- `wf_1274196e-3af` + 接手收尾 — **成熟组件替换已完成并全量部署验收（08:26）**：
  - 按 `briefs/mature-components-plan.md` 完成 12 项中的 11 项（#1 管理台 Web 层 → Javalin 7.3 + javalin-ssl；#2 执行代理 HTTP 与协议 → Javalin 7.3 + `trino-client` 484；#3 管理台建表 → Flyway 13.13 + `uqp_schema_history` + V1/V2/demo SQL，同步去掉网关测试里重复的 16 表 DDL；#4 管理台校验与字段合并 → Hibernate Validator 9.1 + Jackson 合并；#5 网关与执行代理去掉审计自建队列与发送线程、直连 Kafka 异步发送并同步清理 `gateway-jmx-exporter.yaml` 与文档；#6 PEM 读取 → Airlift `PemReader` / Bouncy Castle 1.87；#7 网段 CIDR → IPAddress 5.6.2；#8 管理台会话 → `java-jwt`；#9 时长与容量解析 → Airlift `units` 1.13；#10 计量服务指标 → Prometheus Java 客户端 1.10；#12 网关插件 pom 去掉显式 gson/org.json）。#11 命令行 `BdTlsSupport` 因 ayza 覆盖 `SSLContext`、无视 `--truststore-path`/`--keystore-path` 按前提保留现状，并清掉了 `bd-cli/pom.xml` 与 `uqp-platform/pom.xml` 未用的 `ayza` 依赖（jar 缩小约 9 MB）；Spark Connect 保持官方协议包 + gRPC。
  - **测试**：全模块单元测试 + 真实 MySQL 8.4 测试全过（`uqp-console` 265/265 含 26 条 MySQL/Flyway 测试、`uqp-adapter` 100/100 执行通过、`uqp-usage-meter` 105/105、`bd-cli` 192/192、`gateway-ha` 扩展点 15/15、`uqp-gateway-plugin` 202/202 含 Flyway 真实 MySQL 测试、部署清单 pytest 96/96）。
  - **部署与端到端**：新镜像标签 `20261202-080856`（`uqp-gateway`、`uqp-adapter`、`uqp-console`、`uqp-usage-meter`、`uqp-client`；`uqp-sql-parser` 保持 `int-20261201-232957`），`deploy.ps1` 一次滚动成功（管理台 Flyway 自动接管已有 `uqp_gateway` 库到 v2），`verify-all-e2e.py --tenancy` **17/17 PASS（0 FAIL、0 SKIP）**；已确认 `uqp-usage-meter` `/metrics` 输出 Prometheus Java 客户端指标，`uqp-gateway` 9404 已移除 `uqp_audit_queue_size`/`uqp_audit_queued_bytes`。
  - **文档与界面**：`unified-query-gateway-lld-v2.md`（LF 行尾）与 `uqp-platform/deploy/k8s-local/README.md` 已同步更新；`uqp-console/src/main/resources/ui/**` 未改动；`trino-gateway` 未提交/未推送。上线后管理员需重新登录一次 console（会话 cookie 已换标准 JWT）。
- **平台配置库切换为 PostgreSQL 15 并全量验收（10:00）**：
  - `uqp_gateway`（网关 + console）与 `trino_rg`（Trino 484 兜底资源组）全部从 MySQL 8.4 切换至 `postgres:15@sha256:868b5ee219026c0f34c99d696d4494ccb3705cf1a18bed1e0b9de64d9c011ccd`（`org.postgresql:postgresql:42.7.15` + `flyway-database-postgresql:13.13.0`）；演示外部业务库 `uqp-biz-mysql`（`cid=48`）保留 MySQL。
  - 关键适配：网关配置加载事务内按表 `SAVEPOINT` 防单表失败触发 PG `25P02` 中止整事务；维护任务与 Trino 兜底改用 PG 咨询锁（`pg_try_advisory_lock`/`pg_advisory_xact_lock`）与 `ctid` 分批删除；UTC `TIMESTAMP(3)` 统一用 `CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'`；`uqp-postgres-setup` 显式配置 PG 15 `public` schema 归属与最小权限（`uqp_admin` 仅限 `uqp_gateway`，`uqp_console_rg` 仅限 `trino_rg` 的表 DML 与序列）；PG JDBC 超时改为秒（`connectTimeout=1&socketTimeout=3`）；老 `uqp-mysql` / `uqp-mysql-secret` / `data-uqp-mysql-0` 已在部署时自动清理。
  - **测试与验收**：真实 PostgreSQL 15.20 上 `uqp-console` 267/267、`uqp-gateway-plugin` 203/203、`gateway-ha` 15/15、`uqp-adapter` 100/100（+ 真实 Spark Connect 4.0.5 IT 7/7）、`uqp-usage-meter` 105/105、`bd-cli` 192/192、`uqp-sql-parser` 240/240、部署 pytest 96/96 全绿；新镜像 `uqp-gateway:20261202-094408`、`uqp-console:20261202-094408` 部署后 `verify-all-e2e.py --tenancy` **17/17 PASS（0 FAIL、0 SKIP）**；结果已写入 `results/mature-components-results.json`。

## 8 待用户拍板的小事（集成完成后一并问；括号里是我的建议）
1. Trino 平台单查询上限的默认值（console 现在先填了 1 天）。
2. 公司 Redis 是单入口还是直连集群节点（决定网关和计量服务要不要换集群客户端）。
3. 网站入口接多个 Trino 集群时，翻页只能回到同一个 Pod，和「网站组完全无状态」不符（建议：网站入口只配一个 Trino 集群，文档写明）。
4. 网站入口对受信 token 也查网段（建议：文档写明网站入口对所有 token 都查网段，简单）。
5. 护库兜底的 `*` 行：console 没预置，网关用内置默认值（建议：console 启动时预置一行，和网关默认值一致）。
6. Spark 执行代理被强杀时，Spark 上的作业会跑到结束（建议：先接受，文档写明）。
7. 设计文档 §9.1 里不少指标代码还没出（建议：只保留已实现的，其余从文档删掉，需要时再加）。
8. ~~审计发送前自建的队列换成 Kafka 生产者自带缓冲~~（**已完成**：网关与执行代理均已改直连 Kafka 异步发送并删掉对应配置与指标）。
9. Spark SQL 的 reflect()/java_method() 能在共享 Spark 服务上调任意 Java 方法（建议：按「不做防恶意攻击」不拦，文档写明）。
10. bd-cli 的几处细节和文档不一致：截断按每条语句算、配置文件不合并等（建议：按代码改文档）。
11. 界面结构的几处小决定（界面整理留下的，建议都按现状）：Trino 集群兜底是否并进 Trino 转发组页；登记的端点统一叫「Trino 集群」（不叫「后端」）；临时提额「提前恢复」改叫「提前结束」；清零和释放占位只在弹窗里确认一次；分组规则的数据源条件改为从列表勾选。
12. 只验证了平台管理员视角的截图，租户管理员视角的页面要请用户用租户管理员账号看一眼（e7 已验证接口层面的权限）。
