# UQP 开发指南

平台模块使用本目录的父 POM；网关源码位于相邻的 `trino-gateway/`。生产安装、升级与切主验收见 [Helm 发布手册](deploy/k8s-production/README.md)。开发机的搭建、联调和排障见[本机运行手册](deploy/k8s-local/README.md)。

## 代码目录

| 位置 | 内容 |
|---|---|
| `../trino-gateway/` | 基于开源 `trino-gateway` 的网关工程（含 `gateway-ha` 扩展点与 `uqp-gateway-plugin` 模块）；上游自带网页界面不构建、不使用 |
| `../trino-gateway/gateway-ha/` | 上游内核，加了扩展点：`io.trino.gateway.proxyserver.extension` 包和几处内核改动（见[网关扩展点](../docs/unified-query-gateway-design.md#gateway-extension-points)），扩展点有契约测试 |
| `../trino-gateway/uqp-gateway-plugin/` | 平台模块（入口 `io.trino.gateway.uqp.UqpGatewayModule`）：认证、表权限、租户与资源组、Redis 并发占位、选路、在线模式；按配置里的 `uqp.mode` 跑成分析网关（`uqp-gateway`）或在线网关（`uqp-gateway-serving`） |
| `uqp-console/` | console：管理接口和网页（前端源码位于 `web/`，基于 React 19 + TypeScript + Vite 7，构建产物输出至 `src/main/resources/ui/`） |
| `uqp-adapter/` | Proxy 组（Adapter），一个镜像两种用法：Spark Proxy（`spark-adapter`）、DB Proxy（`db-adapter`） |
| `uqp-usage-meter/` | 计量服务：读 Kafka 里的完成记录，补放没释放的并发占位，把用量记进 Redis |
| `uqp-sql-parser/` | SQL 解析服务（Python + sqlglot），只给分析网关解析非 Trino 的 SQL |
| `bd-cli/` | 命令行工具，基于官方 trino-cli 484，生产客户端通过 `BD_CLI_CA_FILE` 或显式 truststore 信任网关，用 `--cid` 选数据源 |
| `deploy/k8s-local/` | 本机 K8s 部署：`infra/` 中间件和模拟的企业系统，`apps/` 平台服务，`docker/` Dockerfile，`scripts/` 构建、部署、测试脚本 |

Java 模块用 JDK 25（bd-cli 编译成 Java 11 字节码），本目录的 `pom.xml` 是它们的父工程；网关是单独的 Maven 工程。

## 单元测试

以下命令从 `uqp-platform/` 目录运行，使用本机构建流程准备的 `uqp-maven-builder:25` 和 Maven 缓存卷单独运行测试。

```bash
# Java 模块：把 uqp-console 换成 uqp-adapter、uqp-usage-meter 或 bd-cli
docker run --rm -v uqp-m2-cache:/root/.m2 -v "$PWD:/src:ro" uqp-maven-builder:25 sh -c 'set -e; mkdir -p /b; tar -C /src --exclude=target --exclude=.generated -cf - . | tar -C /b -xf -; cd /b; mvn -B -T 1 -pl uqp-console -am test'

# SQL 解析服务
docker run --rm -v "$PWD/uqp-sql-parser:/src:ro" python:3.12-slim-bookworm sh -c 'cp -r /src /t && cd /t && pip install -q --require-hashes -r requirements-test.txt && python -m pytest -q'

# 部署脚本和清单
docker run --rm -v "$PWD/deploy/k8s-local:/src:ro" python:3.12 sh -c 'mkdir /t && tar -C /src --exclude=.generated --exclude=__pycache__ -cf - . | tar -C /t -xf - && cd /t/scripts && pip install -q pytest pyyaml && python -m pytest -q tests'
```

从本目录运行 `./deploy/k8s-local/scripts/build.sh --only gateway` 会测试 `uqp-gateway-plugin` 和网关扩展点契约，随后构建本机网关镜像。上游测试另使用 Docker Testcontainers。
