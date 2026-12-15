# UQP 使用指南：Workspace、bd-cli 智能体与 Console 治理

本指南涵盖日常分析使用（Workspace + `bd-cli` / 智能体）与平台/租户管理员在 Console 的核心运维操作（架构、概念与权限模型见 [平台设计](design.md)）。

---

## 1. 智能体 / `bd-cli` 与 Workspace 跨端分析

员工通过智能体或 `bd-cli` 以**本人身份**执行只读分析并保存至 Workspace 后，可在网页端（`#/queries`）查看、参数化只读运行、制作图表或在 SQL 编辑器保存新版本；分享链接仅共享定义，不共享结果。

### 在 Workspace 一键分析

1. 在 SQL 编辑器点 **智能问数**。窗口较窄时，打开 **更多操作** 即可找到。原来的 SQL 草稿留在编辑器里。
2. 在提问框左上角选择专家。首次打开优先选取可见、已绑定表且未弃用的认证专家，没有认证专家时选最近更新的可用专家。可按专家名称、领域或负责人切换。页面下方还可以按表名或指标搜索专家。
3. 直接输入问题，按 Enter 发送，按 Shift + Enter 换行。也可以选 **上周**、**近7天** 或 **近30天**，点一张指标卡直接查询。时间选择只影响指标卡。点击 **常用问题** 会按该问题原文提问。
4. 从 **应用活跃设备数 Top 5** 开始，结果出来后点 **同一时间段的 APR 呢？**，核对周结束日、分组和统计口径。可在图表与表格间切换，展开 **查看 SQL** 检查明细。需要复用时，在支持保存的回答中点 **保存为个人查询** 并确认。离开专家对话页会清空本页对话。

| 专家绑定的表 | 可直接分析的指标 |
| --- | --- |
| `datalake.terminal_ops.device_activation` | OPPO 最新上市产品的激活量，按机型统计去重设备 |
| `datalake.terminal_ops.fold_fingerprint` | 折叠屏指纹解锁率，按机型和系统版本分组 |
| `datalake.terminal_ops.app_weekly` | 应用活跃设备数 Top 5、APR 异常设备占比，按周结束日筛选 |

打开页面、刷新、切换专家或选择时间都不会提交查询。卡片根据绑定表名推荐，执行时还会核对字段和本人的表级读权限。若没有可选专家，请联系专家的维护者确认共享范围和绑定表。其他业务表可使用专家配置的常用问题，或从统计表行数开始。

### 1.1 客户端环境变量与快速验证

| 环境变量 | 说明 |
| --- | --- |
| `BD_CLI_SERVER` | 分析网关 HTTPS 地址（执行 SQL 入口） |
| `BD_CLI_WORKSPACE_URL` | 可信 Workspace HTTPS 根地址（如 `https://workspace.example.com`）；配置后 `save`/`run` 默认走工作台，未配置或加 `--local` 使用本机书签 |
| `BD_CLI_TOKEN` | 企业登录注入的个人凭据（CLI 个人资产接口拒绝服务账号） |
| `BD_CLI_CA_FILE` | 信任网关与工作台证书的私有 CA PEM 文件（禁用重定向与跳过校验） |

```powershell
bd-cli catalogs --output-format JSON
$sql = 'SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus ORDER BY orderstatus'
bd-cli --catalog tpch --agent --execute $sql
$saved = bd-cli save 订单状态分布 --workspace --agent --catalog tpch --schema tiny --sql $sql --desc '按状态计数' | ConvertFrom-Json
bd-cli workspace list --agent
bd-cli workspace get $saved.id --agent --sql
bd-cli run $saved.id --workspace --agent
```

- **智能体规范**：`--agent` 输出 JSONL，须读完末行摘要；`truncated=true` 时应下推聚合重查。完整智能体调用规范见 [uqp-query Skill](../.agents/skills/uqp-query/SKILL.md)。
- **幂等重试**：`save --workspace --request-id <key>` 对同租户同账号同键只创建一次（首次 201、重放 200、内容冲突 409）。
- **参数化查询（`${var}`）**：Workspace 与 `bd-cli run --workspace` 统一执行严格校验——裸占位符 `${rk}` 仅接受数值，单引号内 `'${region}'` 接受文本（自动转义），拒绝缺失/多余变量、分号、注释标记与超 1,024 字符值（`--local` 本地书签使用轻量替换）。示例：`bd-cli run <id> --workspace --var rk=1 --agent`；网页 SQL 编辑器与只读运行页同步支持 `${name}` 参数面板。

### 1.2 跨端查询接口与常见排障

- **CLI 个人资产接口**（个人 Bearer，由 `security.cliQueriesEnabled: true` 控制，默认关闭）：`POST/GET /ws/api/v1/cli/queries`、`GET /ws/api/v1/cli/queries/{id}`。
- **网页端接口**（浏览器会话 + CSRF Origin 校验）：`GET/POST /ws/api/v1/queries`、`GET/PUT/DELETE /ws/api/v1/queries/{id}`、`POST /ws/api/v1/queries/{id}/run`（强制只读，跳过结果缓存）。

| 现象 | 排查方向 |
| --- | --- |
| 返回 `target=local` | 核对 `BD_CLI_WORKSPACE_URL` 与是否误传 `--local` |
| HTTP 400 | 确认单条只读 SQL；多 Catalog 数据源须显式传 `--catalog` |
| HTTP 401 / 403 | 核对个人 Token 是否过期/吊销；区分查询资产权限与底层表 `READ` 权限 |
| HTTP 404 / 409 | 404 核对开关、当前租户与查询 ID；409 表示 `--request-id` 已绑定其他内容 |

### 1.3 Workspace 数据变更审批与 OAuth2.0 账号主体（`#/approvals`）

工作台统一复用企业 OAuth2.0 / OIDC 身份认证，**零独立本地密码**；进入左侧导航「数据工程 → **审批与主体**」（`#/approvals`）可一站式处理以下四类生产数据审批与主体台账：

1. **生产库表变更（含 Iceberg）**：在「SQL 编辑器」对沙箱库（`sandbox*`/`tmp*`/`temp*`/`dev*`）可直接建表演进；对生产库执行 `CREATE`/`ALTER`/`DROP`/Iceberg 分区与属性演进、维护或快照回滚将提示 `DDL_APPROVAL_REQUIRED`，点击「发起表变更审批」提交，管理员在「待我审批」批准后（启用职责分离时不可自批），本人在「我的申请」点击「一键执行」完成变更。
2. **数据入湖（小文件 + 批处理管道）**：在「数据接入」上传或粘贴 CSV/TSV/JSON（≤ 5,000 行），点击「提交入湖审批」选择目标库表与写入模式（`CREATE`/`APPEND`/`OVERWRITE`），获批后一键真实写入目标表；外部同步管道在「连接与管道」绑定企业 OAuth2 服务主体并通过上线审批后点击「触发同步」。
3. **大批量数据出湖**：结果集不超过免批阈值（默认 1,000 行）可直接在结果栏受审计导出；超出阈值时自动弹出「大批量数据出湖审批」填写用途，获批后在「我的申请」点击「凭票下载」（一次性核销，重放返回 409）。
4. **ETL 发布与服务主体交接**。先在「作业调度」核对实际任务、读写方式、排期和运行身份，填写变更影响。提交后在「审批与主体」查看送审记录与当前作业的差异。管理员可在主体台账办理人员交接。已发布的版本仍按租户服务主体执行，修改草稿不会直接替换生产版本。

### 1.4 从问数到送审

| 当前要做的事 | 入口和核对内容 |
|---|---|
| 追问指标 | [连续问数](superpowers/plans/2026-12-14-agent-analysis.md)支持核对日期、分组、口径、结果和 SQL。[AresClaw 原生配置](../integrations/aresclaw/README.md)支持仅问数模式。 |
| 设定周期 | [查询调度](superpowers/plans/2026-12-14-query-schedules.md)允许同一已保存查询建立多个计划。分别核对时区、触发时间和启用状态。 |
| 检查转换步骤 | [数据准备](superpowers/plans/2026-12-14-prep-preview.md)展示每步输入输出。核对的是正式作业 SQL，确认后保存停用的只读作业草稿。 |
| 复核发布版本 | [ETL 送审核对](superpowers/plans/2026-12-14-etl-review.md)说明如何查看送审节点，以及哪些情况下只能看到摘要。 |

---

## 2. Console 治理台操作指南

通过 `https://<console-host>/ui/` 登录（支持 OIDC PKCE 与受控 SSO Token）；**平台管理员**拥有「平台治理 + 租户治理」全量视图，**租户管理员**仅管理授权租户，并可通过页面 `?` 帮助浮层或直接访问 `#/gov-guide` 查阅「平台模型说明」。

### 2.1 平台管理员核心页面

| 页面路径 | 核心职责与要点 |
| --- | --- |
| 概览（`#/gov-overview`） | 全平台待审批/待交付工单、租户配额、Trino 实时并发与 CPU 用量水位 |
| 租户管理（`#/gov-tenants`） | 新建/编辑租户、分配 Trino/Spark 总配额与允许清单、管理默认资源组、配置部门/个人归属与租户管理员、登记/解绑**独占分析网关入口** |
| 资源池管理（`#/gov-resources`） | 登记 Trino Engine 与路由组、配置并同步 **Trino Engine 保护上限**（新 Trino 未配保护上限前会拒单）、查看 Spark Engine 与全平台资源组 |
| 路由与分组（`#/gov-routing`） | 维护全平台资源组分组规则、配置 Trino 动态路由策略（`OFF`/`SHADOW`/`CANARY`/`ACTIVE`）与规则/路由试算 |
| 数据源管理（`#/gov-datasources`） | 登记 Trino 数据源（`cid`）、Catalog 列表与企业权限名（`permissionName`）；外部数据库须先挂载为 Trino Catalog |
| 服务账号（`#/gov-accounts`） | 管理 `ETL`/`AGENT` 服务账号与签发/吊销 `standard`/`trusted` Token、查询个人 HR 部门归属、执行**按人吊销** |
| 查询安全红线（`#/gov-query-guards`） | 设置全局与租户级单查询最长运行时长红线（与资源组上限取较小值） |
| 用量审计（`#/gov-usage`） | 查看实时并发占位与 1d/7d CPU 用量、导出 CSV、**用量清零**、**强制释放异常滞留占位** |
| 审批与变更（`#/gov-changes`） | 审批租户配额/临时额外并发/隔离升级/扩容工单、登记交付单号、查看字段 Diff 与一键回滚 |
| 系统运维（`#/gov-system`） | 检查 PG 与网关同步延迟、维护分析入口允许网段 CIDR |

### 2.2 租户管理员核心页面

- **概览（`#/gov-overview`）**：查看本租户 VIP、配额、待办申请与各资源组水位。
- **我的资源与配额（`#/gov-my-resources`）**：查看只读租户总配额与默认组、在租户预算内维护**自定义资源组**、免审批给自定义资源组做**临时提额**、发起三类平台审批（配额调整 / 临时额外并发 / 扩容与隔离升级）并支持撤回。
- **路由与分组 / 服务账号 / 用量审计 / 审批与变更**：均自动限定在本租户范围，支持维护本租户分组规则与试算、服务账号普通 Token、自助清零本租户用量。

---

## 3. 典型运维场景 SOP

1. **接入新业务线租户**：平台管理员在「租户管理」建租户（配总配额、允许清单与默认资源组）→ 绑定部门编码并指定租户管理员 → 在「路由与分组」用真实账号试算 → 用获准测试表验证 Trino 查询与表权限。
2. **租户内隔离 ETL / Agent 与人工查数**：租户管理员在「我的资源」建自定义资源组，在「路由与分组」按 `workload`（`ETL` / `AGENT`）匹配；员工通过智能体以个人身份查数仍走 `ADHOC`。
3. **大促 / 高峰三级提额**：① 租户管理员在配额内对自定义组做「临时提额」（即时生效）；② 申请「临时额外并发」（平台批准自动生效、到期回收）；③ 申请「调整租户配额」或「资源池扩容」。
4. **开通独占分析网关**：租户发起「隔离升级」审批 → 运维在 [生产部署手册](deploy.md#helm-release) 的 `dedicatedGateways` 追加实例并验证 `/uqp/readyz` → 平台管理员在控制台「标记已交付 / 登记独占入口」填入真实 `https://...` → 共享网关拦截返回 `403 USE_DEDICATED_GATEWAY` 指引切流，下线时先解绑再缩容。
5. **开通 Workspace Spark Connect**：平台管理员给租户配非零 Spark 配额 → 运维在 [生产部署手册](deploy.md#helm-release) 配置 `sparkConnect.url`、`tokenSecretName`、`catalogPermissions` 与 `authz.url` → 用有权/无权表双验权限与并发上限。
6. **线上安全应急止血**：
   - 人员离职/Token 泄露 → 「服务账号 → 按人吊销」设定吊销时刻（服务账号直接吊销 Token 或停用）；
   - 异常滞留占位 → 先在引擎确认查询已终止，再由平台管理员在「用量审计」按 `queryId` 强制释放；
   - 误触累计用量 → 在「用量审计」执行对应周期用量清零；
   - 误改配置 → 在「审批与变更 → 变更记录」核对 Diff 一键回滚。
