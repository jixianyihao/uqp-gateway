import type { EngineType } from '../store/types';

export interface DialectRuleGuide {
  engine: EngineType;
  label: string;
  dialect: string;
  metadataProbes: string[];
  tableQualification: string;
  restrictions: string[];
}

/**
 * UQP 统一湖仓方言与安全限制速查（All-in-Trino 统一分析网关 + Spark Connect 直连 ETL 通道）。
 */
export const ENGINE_DIALECT_GUIDES: Record<EngineType, DialectRuleGuide> = {
  TRINO: {
    engine: 'TRINO',
    label: 'Trino 统一联邦分析引擎（ANSI SQL）',
    dialect: 'trino',
    metadataProbes: [
      'SHOW CATALOGS',
      'SHOW SCHEMAS FROM <catalog>',
      'SHOW TABLES FROM <catalog>.<schema>',
      'DESCRIBE <catalog>.<schema>.<table>',
    ],
    tableQualification: '统一使用 Trino ANSI SQL 三段式 catalog.schema.table，支持跨 tpch / mysql / memory 等 Catalog 原生联邦 JOIN。',
    restrictions: [
      '分析型查询统一经 uqp-gateway 原生 Java AST 鉴权与配额护栏放行',
      '只读保护模式下禁止一切 DDL/DML 写语句（READ_ONLY_MODE）',
      '不可在会话参数中调高网关下发的查询安全红线（超时/内存/扫描行数）',
    ],
  },
  SPARK: {
    engine: 'SPARK',
    label: 'Spark Connect 直连 ETL 引擎',
    dialect: 'spark',
    metadataProbes: ['SHOW DATABASES', 'SHOW TABLES', 'DESCRIBE <db>.<table>'],
    tableQualification: '面向数据工程师的 ETL / Iceberg / 大表加工通道（在「作业调度」或「真实 Jupyter 实例」中使用）。',
    restrictions: [
      '工作台直连 Spark Connect，仍强制执行三层零绕过鉴权（统一 SSO 会话 + 租户 Redis 并发槽位 + 同源表级 AuthZ）',
      '禁止 reflect / java_method 等危险反射函数调用',
      '所有 Spark ETL 执行与写入均自动写入审计日志',
    ],
  },
  MYSQL: {
    engine: 'MYSQL',
    label: 'MySQL（通过 Trino mysql Catalog 挂载）',
    dialect: 'trino',
    metadataProbes: ['SHOW SCHEMAS FROM mysql', 'SHOW TABLES FROM mysql.<db>', 'DESCRIBE mysql.<db>.<table>'],
    tableQualification: '已作为 Trino 原生 Catalog（mysql）挂载，直接使用 Trino ANSI SQL 查询 mysql.<db>.<table>。',
    restrictions: ['统一遵循 Trino ANSI SQL 语法与表级鉴权策略'],
  },
  DORIS: {
    engine: 'DORIS',
    label: 'Apache Doris（通过 Trino Catalog 挂载）',
    dialect: 'trino',
    metadataProbes: ['SHOW SCHEMAS FROM doris', 'SHOW TABLES FROM doris.<db>'],
    tableQualification: '通过 Trino Catalog 联邦挂载，统一使用 Trino ANSI SQL。',
    restrictions: ['统一遵循 Trino ANSI SQL 语法与表级鉴权策略'],
  },
  CLICKHOUSE: {
    engine: 'CLICKHOUSE',
    label: 'ClickHouse（通过 Trino Catalog 挂载）',
    dialect: 'trino',
    metadataProbes: ['SHOW SCHEMAS FROM clickhouse', 'SHOW TABLES FROM clickhouse.<db>'],
    tableQualification: '通过 Trino Catalog 联邦挂载，统一使用 Trino ANSI SQL。',
    restrictions: ['统一遵循 Trino ANSI SQL 语法与表级鉴权策略'],
  },
};
