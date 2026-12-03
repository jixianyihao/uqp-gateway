# 成熟组件替换计划

范围：网关插件、管理台、执行代理、计量服务、命令行、解析服务里自己写的基础设施。每项只换实现；接口路径、返回格式、错误码、中文提示和配置项都不变，除非该项写明要改。

## 约定

- 代码位置（下文只写文件名）：
  - 网关插件：`trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/`
  - 管理台：`uqp-platform/uqp-console/src/main/java/io/uqp/console/`
  - 执行代理：`uqp-platform/uqp-adapter/src/main/java/io/uqp/adapter/`
  - 计量服务：`uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/`
  - 命令行：`uqp-platform/bd-cli/src/main/java/io/trino/cli/bd/`
- 选库顺序：先用已在依赖里的，再用广泛使用的库。网关里已有 Airlift（含 PemReader、units）、Jackson、Guava、Jdbi、Caffeine、Bouncy Castle、Flyway、Hibernate Validator；管理台和执行代理已有 Jackson、HikariCP、java-jwt，管理台还有 Jdbi。
- 版本向网关看齐。网关：Jackson 2.22.4、Jdbi 3.55.0、HikariCP 7.1.0、Flyway 13.13.0、Hibernate Validator 9.1.6.Final、Bouncy Castle 1.87、Jetty 12.1。平台父 pom 现在是 Jackson 2.18.2、Jdbi 3.47.0、HikariCP 6.2.1，先在 `uqp-platform/pom.xml` 对齐，新库的版本也只写在这里。
- 工作量：小 ≤ 半天，中 1–2 天，大 3–5 天（一个人，含测试）。风险：换坏了影响多大、多难发现。
- 每项做完的标准：本模块单测全过，加上该项列出的端到端分段通过（分段名取自 `verify-all-e2e.py`）。

## 总表（风险高、价值大的在前）

| # | 自己写的部分 | 模块 | 换成 | 工作量 | 风险 |
|---|---|---|---|---|---|
| 1 | Web 层：路由、请求、响应、静态文件、HTTPS | 管理台 | Javalin 7.3 + javalin-ssl | 大 | 高 |
| 2 | HTTP 层和 Trino 协议拼装 | 执行代理 | Javalin 7.3 + trino-client 484 | 大 | 高 |
| 3 | 建表与升级（SchemaInitializer） | 管理台 | Flyway 13.13 | 中 | 中 |
| 4 | 输入校验与字段合并 | 管理台 | Hibernate Validator 9.1 | 大 | 中 |
| 5 | 审计发送前的自建队列 | 网关插件、执行代理 | Kafka 生产者自带的缓冲 | 小 | 中 |
| 6 | PEM 密钥读取 | 网关插件、管理台、执行代理 | Airlift PemReader / Bouncy Castle | 小 | 低 |
| 7 | 网段（CIDR）解析与匹配 | 管理台、网关插件 | IPAddress 5.6 | 小 | 低 |
| 8 | 登录会话 cookie | 管理台 | java-jwt | 小 | 低 |
| 9 | 时长、容量字符串解析 | 执行代理、管理台、计量服务 | Airlift units 1.13 | 小 | 低 |
| 10 | 指标输出 | 计量服务 | Prometheus Java 客户端 1.10 | 小 | 低 |
| 11 | 合并信任（内置 CA + JVM 默认） | 命令行 | ayza 10.1 | 小 | 低 |
| 12 | pom 里的 gson、org.json | 网关插件 | 删掉显式声明 | 极小 | 极低 |

执行代理的 Spark Connect 客户端评估后建议不换，见「评估后不换」。

## 逐项说明

### 1 管理台 Web 层 → Javalin 7.3

- **现在**：在 JDK 自带的简易 HTTP 服务（`com.sun.net.httpserver`）上自写一层：`http/Router.java`（300 行）、`http/Request.java`（171）、`http/Response.java`（96）、`http/StaticFiles.java`（101）、`http/TlsContext.java`（74），加 `auth/AccessGuard.java`（44）和 `ConsoleApp.java` 里起 HTTPS 的一段，共约 800 行，承载 16 个处理器、约 90 条路由。
- **换成**：`io.javalin:javalin:7.3.0`（底层 Jetty 12.1，与网关同一个 HTTP 引擎）+ `io.javalin.community.ssl:javalin-ssl:7.3.0`；测试用 `io.javalin:javalin-testtools:7.3.0`。
- **为什么更好**：
  - 路由的 `{name}` 写法、按路由的访问级别、异常转 JSON、类路径静态文件、请求体上限、虚拟线程、请求日志都是现成的；长连接、HEAD、超大请求这些 HTTP 细节交给 Jetty。
  - HTTPS 由插件直接读 Secret 里的 `tls.crt`、`tls.key`，`TlsContext` 删掉；私钥不再只认未加密的 PKCS#8。
  - 不选 Jetty + Jersey（网关的写法）：Jersey 要把处理器改成注解资源类，PEM 证书还得自己转成密钥库；Javalin 保持现在"一张路由表 + 处理器函数"的写法（Javalin 7 也是在启动配置里集中登记路由），处理器基本不动。
- **要点**：
  - 留一个很薄的 `Request`（`json`、`path`、`query`、`user` 等现有方法，包在 Javalin 的 Context 外），处理器只改登记那几行。`Json`、`ApiException` 保留，接到 Javalin 的 JSON 映射和异常处理上。
  - 五种访问级别（PUBLIC、ADMIN、PLATFORM_ADMIN 和两种内部令牌）做成路由角色，在一个"路由匹配后、处理前"的检查里判断。
  - 错误仍是 `{code, message, field}`；404、未知方法的 405、超大请求的 413、500 走同一个出口。请求体上限设为现在的 1 MiB。
  - `/ui` 从类路径提供，保留 `no-cache` 和 `X-Frame-Options: DENY`；所有响应照旧带 `nosniff`。
  - 代价：多带 Jetty 和 Kotlin 标准库。
- **保护测试**：`RouterTest`、`StaticFilesTest`、`HttpsServerTest`（改成启动 Javalin 服务再发请求）、`UiApiContractTest`（改成"页面用到的每个地址在测试服务上不回 404/405"）、`InternalHandlerTest` 和各处理器测试；端到端 console、e7、e4、networks、serving、e3 段。

### 2 执行代理 HTTP 层与 Trino 协议 → Javalin 7.3 + trino-client 484

- **现在**：`AdapterServer.java`（1083 行）里约 320 行是 JDK 简易 HTTP 服务上的手写分发、请求头解析、拼对外地址（`externalBase`）和手拼返回 JSON（`results`、`stats`、`errorJson`）；`TrinoType.java`（549 行）里约 40 行手拼列类型描述（`typeSignature`）。
- **换成**：与第 1 项同一套 Javalin 7.3（明文 HTTP，不用 SSL 插件）；协议对象用 `io.trino:trino-client:484` 的 `QueryResults`、`Column`、`ClientTypeSignature`、`StatementStats`、`QueryError`。
- **为什么更好**：
  - 返回给客户端的是 Trino 客户端自己的类，字段名、类型、错误结构天然一致；这也是已定的"执行代理协议层复用 Trino 客户端类"。
  - `X-Forwarded-*` 交给 Jetty 自带的转发头处理，`nextUri` 的对外地址不再手拼。
  - 管理台和执行代理是同一套 Web 写法。
- **要点**：
  - 网关只在返回体前 4KB 里找 `nextUri`。按 Trino 类的字段顺序（id、infoUri、partialCancelUri、nextUri、columns、data…），`nextUri` 仍在 `columns`、`data` 之前。
  - 先验证一件事：484 版把 `data` 抽象成 `QueryData`，要确认它能直接按 Trino 格式写出行数据；不能就只用 `Column`、`StatementStats`、`QueryError`，顶层仍按现在的顺序拼。
  - 值的编码（日期、小数、二进制等）是我们自己的映射，留在 `TrinoType`。
  - 长轮询（最多等 1 秒）、HEAD 心跳不带正文、429 的 `Retry-After`、单页 1MB 上限照旧。第 9 项在执行代理里的部分（`parseDurationSec`）一起做。
- **保护测试**：`AdapterServerTest`、`TrinoJdbcClientTest`（官方 trino-jdbc 484 读执行代理的返回）、`QuerySessionTest`、`TrinoTypeTest`、`SparkConnectDriverTest`；设了 `UQP_TEST_SPARK_CONNECT` 时的 `SparkConnectRealServerTest`；端到端 spark、e1、serving、negative、e2、e4 段。

### 3 管理台建表 → Flyway 13.13

- **现在**：`SchemaInitializer.java`（559 行）每次启动对 23 张表执行 `CREATE TABLE IF NOT EXISTS`，升级靠 5 处"缺列就补"，再写必需的数据行和本地演示数据。网关插件的 MySQL 测试（`TestUqpAnalyticConfigStoreOnMysql`）里另有一份 16 张表的建表语句。
- **换成**：`org.flywaydb:flyway-core` + `flyway-mysql` 13.13.0（网关同版本），SQL 脚本放 `uqp-console/src/main/resources/db/migration/`。
- **为什么更好**：
  - 表结构的每次变化是一个带版本号的脚本，库里有执行记录；能改列、删列、补数据，不再只能"缺了就加"。
  - 多个副本同时启动由 Flyway 加锁，不用自己处理"别的副本刚加过这一列"。
  - 网关插件的 MySQL 测试可以直接执行这套脚本，表结构只留一份。
- **要点**：
  - 历史表用自己的名字（如 `uqp_schema_history`）：同一个库 `uqp_gateway` 里，trino-gateway 自己的 Flyway 已经占用默认的 `flyway_schema_history`，两套迁移不能混。
  - V1 是现在的完整表结构（保留 `IF NOT EXISTS`）；已有的库用 `baselineOnMigrate` 接管，不会重复建表。
  - 必需的数据行（`svc_uqp_console` 账号、公共租户、单查询上限那一行）写进迁移脚本；本地演示数据放单独目录，只在 `UQP_SEED_DEMO=true` 时加入；"等网关建好 `gateway_backend` 再登记本地 Trino"仍由定时任务做。
  - 启动时给公共租户补允许清单的那段（面向租户功能上线前建的库）改成一次性迁移。以接线完成后的 `SchemaInitializer` 为准拆分。
  - Trino 资源组库的表由 Trino 自己建，不归这里管。
- **保护测试**：`TenancyMySqlTest`、`MaintenanceTest`（设 `UQP_TEST_MYSQL_URL` 连真 MySQL）、网关插件 `TestUqpAnalyticConfigStoreOnMysql`；新增两条：空库从零迁移、已有库接管后表结构不变；端到端 console、e7 段，并在现有的本地库上重新部署一次。

### 4 管理台手写校验 → Hibernate Validator 9.1

- **现在**：`validation/Validation.java`（289 行）、`validation/Fields.java`（51 行）逐字段手写检查和"没传就保持原值"的合并；`db/Rows.java`（170 行）、`db/Sql.java`（67 行）手写列名转换和拼 INSERT/UPDATE。
- **换成**：`org.hibernate.validator:hibernate-validator:9.1.6.Final`（Jakarta Validation 3.1，网关同版本），用参数插值器 `ParameterMessageInterpolator`，不必带 EL 包。
- **为什么更好**：规则写在请求对象的字段上（`@NotBlank`、`@Size`、`@Pattern`、`@Min`、`@Max`），一眼看全；常用规则不再自己写，自定义规则也有标准写法（`@Cidr` 用第 7 项的库、`@TimeWindow`、取值范围）。
- **要点**：
  - "没传的字段保持原值，传了（哪怕是 null）就校验并写入"：用 Jackson 把"当前对象的 JSON + 请求体"合并，转成请求对象后再校验，不再逐字段手写。
  - 失败仍回 400 `VALIDATION_FAILED` + `field` + 中文提示（提示写在 `ValidationMessages.properties`），页面不用改。
  - 要查库的规则（名称唯一、允许清单、默认资源组、优先级冲突）留在处理器里。
  - 数字规则（数字字符串、带小数的数是否接受）以现有 `ValidationTest` 为准对齐。
  - 可以一个处理器一个处理器地换，新旧并存。`Rows`、`Sql` 的列名转换和拼 SQL 可同时换成 Jackson 的 snake_case 命名和 Jdbi 的 `bindMethods` / `ConstructorMapper`（可选）。
- **保护测试**：`ValidationTest`、`HandlerRulesTest`、`TenantHandlerInputTest`、`ApiMappingTest`、`RowsTest`、`CidrTest`、`TenancyMySqlTest`；端到端 console（校验）、e7 段。

### 5 审计发送的自建队列 → Kafka 生产者自带的缓冲（需用户确认）

- **现在**：网关插件 `spi/KafkaAuditPublisher.java`（257 行）和执行代理 `AuditPublisher.java`（170 行）各自在 Kafka 生产者前面再加一层有界队列和发送线程；网关那份积压过半时还会截短长 SQL。
- **换成**：直接调用 Kafka 生产者的异步发送（它自带 32MB 发送缓冲和后台发送线程），丢弃计数放在发送回调里。
- **为什么更好**：Kafka 客户端本身就是异步、有界的，再包一层是重复造；这层队列是为 Kafka 出故障准备的缓冲，正是"中间件现成可用、不做故障缓冲"要去掉的东西。两个模块各少一个线程和大部分代码。
- **要点**：
  - 设计文档一起改：删掉配置 `uqp.kafka.queue-size` 和指标 `uqp_audit_queue_size`、`uqp_audit_queued_bytes`；`uqp_audit_dropped_total` 保留。
  - 代价：Kafka 长时间连不上、32MB 缓冲写满后，发送会让查询线程最多等 `max.block.ms`（默认 60 秒）。按约定接受；不接受就只调小这个值，不再自建队列。
- **保护测试**：`TestKafkaAuditPublisher`、`AuditPublisherTest`；端到端 e2（计量服务消费这些记录）、spark（用量）段。

### 6 PEM 密钥读取 → Airlift PemReader（网关插件）、Bouncy Castle（其余）

- **现在**：去掉 BEGIN/END 行再 Base64 解码，只认 PKCS#8 私钥和 X.509 公钥：网关插件 `auth/PemKeyLoader.java`（88 行）；管理台 `http/TlsContext.java`（74 行）和 `ServiceTokenService.java` 读私钥的一段；执行代理 `GatewayKeyStore.java` 读公钥的一段。
- **换成**：网关插件用 Airlift 的 `io.airlift.security.pem.PemReader`（网关里已有，不加包）；管理台和执行代理用 `org.bouncycastle:bcpkix-jdk18on:1.87` 的 `PEMParser` + `JcaPEMKeyConverter`，与上游 trino-gateway 的 `LbKeyProvider` 同一写法（管理台引入 javalin-ssl 后本来就带它）。`TlsContext` 随第 1 项删掉。
- **为什么更好**：PKCS#1、PKCS#8、EC 私钥和一个文件里多段内容都能读，公司签发的证书和密钥不用先转格式；全平台读密钥只剩两种成熟写法。JDK 25 自带的 PEM 接口还是预览功能，不用。
- **保护测试**：网关插件 `TestUqpForwardJwtSigner`、`TestUqpAuthService`、`TestServingGatewayBoot`；管理台 `HttpsServerTest`、`GatewayClientTest`；执行代理 `GatewayKeyStoreTest`；各加一条"PKCS#1 格式也能读"；端到端 m1、console、e1、spark 段。

### 7 网段（CIDR）→ IPAddress 5.6

- **现在**：管理台 `validation/Cidr.java`（216 行）手写 IPv4/IPv6 解析和简写格式；网关插件 `auth/CidrMatcher.java`（158 行）用 Guava 解析地址、手写按位比对。
- **换成**：两边都用 `com.github.seancfoley:ipaddress:5.6.2`（纯 Java，无其他依赖，不查 DNS）。
- **为什么更好**：管理台"规整写法"和网关"判断是否命中"用同一个库，管理台收下的写法网关一定能匹配；IPv6 简写、去掉主机位都是现成的。不选 commons-net：它的 `SubnetUtils` 只支持 IPv4；Guava 没有网段包含判断。
- **要点**：现有规则逐条保留：`0.0.0.0/0` 和 `::/0` 对两个地址族都算全放行；IPv6 回环按 `127.0.0.1`；带方括号的 IPv6；不收前导零（`010`）；管理台拒收 `::ffff:a.b.c.d`。解析参数关掉前导零、inet_aton 这类宽松写法。
- **保护测试**：`TestCidrMatcher`、`CidrTest`、`TestUqpAuthService`（来源网段检查）；端到端 networks 段。

### 8 管理台登录会话 → java-jwt

- **现在**：`auth/SessionService.java`（120 行）自定 cookie 格式，手写 HMAC 签名、过期判断和常量时间比较。
- **换成**：管理台已有的 `com.auth0:java-jwt`（HS256）。密钥仍由主密钥派生；cookie 名、8 小时有效期、`Secure; HttpOnly; SameSite=Strict` 不变。
- **为什么更好**：签名、过期、防篡改由成熟库处理，少一种自定格式。
- **代价**：上线后所有人重新登录一次。
- **保护测试**：`SessionServiceTest`、`RouterTest`；端到端 console 段（会话登录）。

### 9 时长和容量字符串 → Airlift units 1.13

- **现在**：三处各写一份：执行代理 `AdapterServer.parseDurationSec`（`300s`、`5m`）；管理台 `tenant/TrinoBackstop.java` 里的内存大小和百分比解析（约 40 行）；计量服务 `MeterEvent.textDurationMs`（约 30 行）。
- **换成**：`io.airlift:units:1.13`（`Duration`、`DataSize`，没有必需依赖，网关里已有）。
- **为什么更好**：Trino 自己就用它解析这些字符串，单位、大小写、溢出规则自动一致，不会出现"管理台说行、Trino 不认"。
- **要点**：无单位数字按秒、ISO-8601 写法、百分比这几条约定仍由我们处理。
- **保护测试**：`TrinoBackstopTest`、`TrinoBackstopPlanTest`、`AdapterServerTest`、`TestMeterEvent`；端到端 backstop、spark 段。

### 10 计量服务的指标输出 → Prometheus Java 客户端 1.10

- **现在**：`MeterMetrics.java`（111 行）手拼 Prometheus 文本；`UsageMeterApp.java` 用 JDK 简易 HTTP 服务提供 `/metrics` 和 `/livez`。
- **换成**：`io.prometheus:prometheus-metrics-core` + `prometheus-metrics-exporter-httpserver` 1.10.0：带标签的计数器，积压秒数用仪表，`/metrics` 用它自带的处理器，`/livez` 保留。
- **为什么更好**：输出格式（转义、类型声明）由官方库保证，还顺带拿到 JVM 指标；指标名不变，抓取配置不用改。
- **另外**：设计文档列给执行代理的指标（`uqp_adapter_running_queries`、`uqp_adapter_rejected_total`、`uqp_adapter_draining`、`uqp_audit_dropped_total`）执行代理现在一个都没输出，可用同一个库补上（属于补功能，不在本计划内）。
- **保护测试**：`TestMeterLoop`（计数断言改读新计数器），新增一条抓取 `/metrics` 的测试；端到端 e2 段。

### 11 命令行的合并信任 → ayza 10.1

- **现在**：`BdTlsSupport.java`（288 行）手写一个 JCA Provider 和"任一信任即通过"的信任管理器，把内置 CA、CA 文件和 JVM 默认信任合起来。
- **换成**：`io.github.hakky54:ayza` + `ayza-for-pem` 10.1.2（原 SSLContext-Kickstart），组合信任和读 PEM 都是现成功能。
- **前提**：命令行按 Java 11 编译，并靠"设为 JVM 默认信任"让 trino-client 的 OkHttp 用上它。两点都先确认 ayza 支持；任一不支持就保留现状。`--truststore-path` 等上游选项的行为不变。
- **保护测试**：`TestBdTlsSupport`、`TestCerts`、`TestBdCliQueries`；端到端 e6 段。

### 12 网关插件 pom 里的 gson、org.json → 删掉显式声明

- **现在**：插件 pom 显式声明 gson 2.11.0、org.json 20240303，并从 Jedis 里排除 gson 再加回。插件代码一处都没用它们：它们是 Jedis 5.2.0 自己的依赖（版本一样），最新的 Jedis 8.1.0 也还依赖它们，所以谈不上"换成 Jackson"。
- **做法**：删掉这两个声明和对 gson 的排除，让 Jedis 自己带；运行时的包不变，代码不动。
- **保护测试**：`TestRedisQuotaManager`（jedis-mock 上跑真 Jedis）、`TestServingGatewayBoot`；端到端 e2 段。

## 评估后不换：执行代理的 Spark Connect 客户端（需用户拍板）

- 现在用的已是官方部件：Spark 官方协议类（`spark-connect-common`，只打包生成的协议类）、官方 gRPC、官方 Arrow 读取。手写的只有 `SparkConnectDriver.java`（684 行）里约 300 行驱动逻辑：发请求、中断、释放会话、错误映射、Arrow 值转 Trino 值；换了官方客户端，后两样还得自己写。
- 官方 JVM 客户端（`spark-connect-client-jvm_2.13`）是 Scala 写的，离不开 Scala：4.2.1 版有 51 个编译期依赖，包括 scala-library、scala-reflect、scala-compiler、json4s、kryo 和 log4j2（自带 SLF4J 绑定，和我们的 slf4j-simple 冲突）；主 jar 就有 25.8 MB。
- JDK 25：Spark 4.2.0 才正式支持（SPARK-51167）；官方客户端在 JDK 25 上 Arrow/Netty 内存分配报错，也是 4.2.0 才修（SPARK-56955）。本地 Spark Connect 服务端是 4.0.5，企业的服务端归 Spark 平台团队、版本不由我们定，用 4.2 客户端连它们都要另外实测。
- 结论：做不到"不带 Scala"，建议保持现状。

## 保留不换的手写部分

- 管理台 `SecretCrypto.java`（135 行）：用的是 JDK 标准的 AES-GCM，自写的只有按版本取密钥；换 Tink 要把库里所有数据源密码重新加密、改密钥格式，内部系统收益小。
- 管理台 `Maintenance.java` 和 `tenant/TrinoBackstopWriter.java` 用的 MySQL `GET_LOCK`：MySQL 自带的命名锁就是成熟机制，ShedLock 要多一张表做同样的事。
- 管理台 `ConsoleConfig.java`（读环境变量）、`auth/InternalTokens.java`（读内部令牌文件）：二十来个变量、两个文件，换配置库不会更简单。
- 执行代理 `ConcurrencyLimiter.java`（103 行）：按数据源和整个实例两级占位、可等待，现成限流组件做不到两级一次占好。
- 执行代理 `ConnectionCache.java`（252 行）：Caffeine 是"访问时才刷新"，和"定时刷新全部已知数据源、支持 304"不一样，换了反要补代码。
- 网关插件 `routing/HeadlessAdapterDiscovery.java`（295 行）：设计文档定的 DNS + `/readyz` 方案；改成监听 K8s 接口要给网关开集群读权限、加 K8s 客户端库。
- 网关插件 `policy/LexicalReadOnlyGuard.java`（233 行）：网站入口（扩展）的只读快检，真正的保护是只读数据库账号和 Trino 解析器；以后要换可用 JSqlParser 或已部署的解析服务。
- 网关插件 `serving/UqpServingQueryResource.java` 里的查询号签名：自定义同步/异步接口默认关闭，启用时再换成 java-jwt。
- 计量服务 `MeterLoop.java` 的退避重试，网关插件和计量服务里 Redis 脚本的 EVALSHA 失败改 EVAL：Kafka 和 Jedis 的标准用法，各几行。
- `SparkConnectDriver.java` 的会话语句检查（只看开头几个词）：Spark 的解析器在 Scala 里，拿不来用。
- 命令行里的 trino-cli 源码副本：trino-cli 在 Maven Central 上最后一版是 476，484 只能带源码（改过的 5 个文件都有标记）。
- 解析服务（Python）：gunicorn + sqlglot 已是成熟组件。
- 各处调用外部服务用的 JDK `HttpClient`：JDK 自带的客户端，不算自造。
- 管理台页面（原生 JS）不在本计划内，等用户看过页面再定。

## 顺序与并行

- **开工前提**：本轮接线和集成的全套端到端已通过（HANDOFF 第 5 节第 2 步）。执行代理是 Spark 主线，这一条对它尤其要守住。
- **第 0 步**（任一线先做，小）：`uqp-platform/pom.xml` 把 Jackson、Jdbi、HikariCP 升到网关的版本，把本计划用到的新库统一写进 `dependencyManagement`，跑一遍各模块单测。
- **四条线按模块分，彼此并行**；同一条线内按顺序做，不让两个人同时改一个模块：

| 线 | 模块 | 顺序 | 说明 |
|---|---|---|---|
| 甲 | 管理台 | 1 和 3 → 7 → 4 → 6、8、9 | 1 和 3 可两人并行（只在 `ConsoleApp` 启动处和 pom 有重叠）；4 要等 1 合入（都改处理器），并用上 7 的库 |
| 乙 | 执行代理 | 2（含 9）→ 6 → 5 | |
| 丙 | 网关插件 | 12 → 7 → 6 → 5 | 都是小项，一次做完 |
| 丁 | 计量服务、命令行 | 10 → 9；11 | 与其他线没有交集 |

- **跨模块的项**（5、6、7、9）：各线只改自己的模块，做法以本文为准；第 7 项两边用同一版本、同一套解析参数；第 5 项两边一起改，设计文档改一次。
- **验收**：1、2、3 三个大项各自单独部署一次，跑对应端到端分段；其余攒在一起部署；全部做完再跑一遍全套端到端。

## 需要用户确认

- 第 5 项：去掉审计的进程内队列，连同一个配置项和两个指标。
- 执行代理继续用官方协议包 + gRPC，不换官方 JVM 客户端。
