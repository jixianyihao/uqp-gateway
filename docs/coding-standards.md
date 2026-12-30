# UQP 增量编码约定（一页纸）

> **原则**：只约束**新增与修改的代码**，不搞全仓无意义重格式化；所有约定以“防安全绕过、防 OOM/锁表、防静默漂移”为唯一目标。

---

## 1. Java 后端（JDK 25）

1. **安全与 SQL 判定禁手写空格前缀**：DDL / 表权限 / 只读 SQL 判定优先走 `io.trino.sql.parser.SqlParser` AST（无法解析的 Spark/Iceberg 扩展再退到折叠空白符 `\\s+` 的白名单规则）；沙箱库匹配只认精确名或 `prefix_`，禁止裸 `startsWith(prefix)`。
2. **外部 HTTP 必带三件套**：`OutboundUrlGuard.validate(...)`（云元数据域名与 `169.254.0.0/16` / `fd00:ec2::/32` 无论白名单一律拦截）+ 显式 `.timeout(...)` + 响应体上限（忽略正文用 `BodyHandlers.discarding()`，需读正文用 `BodyHandlers.limiting(..., maxBytes)`）。
3. **落盘/批量缓冲必设字节上限**：禁止在请求线程或虚拟线程中对不可控数据使用无上限 `ByteArrayOutputStream` / 整包反序列化；达到行或字节上限立即截断并向远端发 `DELETE` 释放并发槽。
4. **并发、异常与敏感信息**：
   - 捕获 `InterruptedException` 必须 `Thread.currentThread().interrupt()`；禁止空 `catch (Exception ignored)`；
   - 大小写转换一律 `Locale.ROOT`；新增 DTO/配置优先用 `record`，含密钥字段必须覆写 `toString()` 脱敏；
   - HTTP 错误响应不直接透传原始 `e.getMessage()`；不向 Airflow 传递个人 SSO Token。

## 2. 前端（TypeScript / React）

1. **零逃逸类型与架构边界**：保持 `0 any`、`0 @ts-ignore`、`0 dangerouslySetInnerHTML`；修改后必须通过 `node ../../check-web-boundaries.mjs`、`pnpm lint`、`pnpm typecheck`、`pnpm test`、`pnpm build`（确保 `src/main/resources/ui` 同步）。
2. **异步 `useEffect` 防竞态**：新增或改动的数据拉取 `useEffect` 必须带取消标记或请求序号（`let cancelled = false; return () => { cancelled = true; };`），切换租户/对象时清理旧状态；写操作失败不得静默 `.catch(() => undefined)`。
3. **全局副作用必配清理**：绑定 `window`/`document` 监听或修改 `document.body.style` 时，`useEffect` 清理函数必须成对复原。

## 3. Python（Airflow 集成与运维脚本）

1. **TLS 与分页防 SSRF**：携带 Bearer/JWT 的生产调用默认强制 `https://` 且支持 `UQP_CA_CERT_FILE`；跟随 Trino `nextUri` 必须校验同源、`/v1/statement/` 路径、无 `..`、`queryId` 一致与防死循环；超时或异常必须发 `DELETE` 取消远端查询，遇到 `503` 做有界重试。
2. **有界读取与单测入 CI**：所有 `resp.read(max_bytes)` 必须设字节上限；新增 `integrations/airflow/` 逻辑须带 `test_*.py` 单测并由 `.github/workflows/uqp.yml` 自动执行。

## 4. Flyway SQL 与 Helm Chart

1. **迁移红线**：外键/关联列宽度必须与主键一致；新增 `REFERENCES` 列必须同步建前导索引；给已有表追加 `CHECK`/FK 优先用 `NOT VALID` + `VALIDATE CONSTRAINT`；新增列涉及互斥 `CHECK` 时须同步更新约束。
2. **Helm 模板红线**：所有工作负载（含 `dedicatedGateways` 等动态派生对象）必须继承统一安全策略（如 `networkPolicyEgress`、不可变 `@sha256` 镜像与跨平面 Secret 黑名单），每次改 Chart 模板须在对应 `test_helm_chart.py` 补断言。
