-- Flyway V2: Full Enterprise Lakehouse Platform tables (100% tenant-isolated)
-- Covers: Notebooks, BI Dashboards, SQL Alerts, Jobs & Pipelines & Runs,
-- Visual Data Prep, Data Ingestion, Genie Controlled NL2SQL, Discover/Marketplace,
-- AI Gateway, Playground, Agents, ML Experiments/Runs, Feature Store, Model Registry, Model Serving.

/* ==================== 0. Data Domains (for Discover / Dashboards / Models / Prep / Genie) ==================== */
CREATE TABLE ws_domain (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(120) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (tenant, name)
);
CREATE INDEX idx_ws_domain_tenant ON ws_domain (tenant, name ASC);

/* ==================== 1. Interactive Notebooks ==================== */
CREATE TABLE ws_notebook (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    folder_id       VARCHAR(40),
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    default_cid     VARCHAR(64),
    default_engine  VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    default_catalog VARCHAR(128) NOT NULL DEFAULT '',
    default_schema  VARCHAR(128) NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_notebook_tenant ON ws_notebook (tenant, updated_at DESC);

CREATE TABLE ws_notebook_cell (
    id              VARCHAR(40)  PRIMARY KEY,
    notebook_id     VARCHAR(40)  NOT NULL REFERENCES ws_notebook (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    position        INTEGER      NOT NULL,
    cell_type       VARCHAR(16)  NOT NULL, -- SQL | MARKDOWN
    title           VARCHAR(200) NOT NULL DEFAULT '',
    content         TEXT         NOT NULL DEFAULT '',
    cid             VARCHAR(64),
    engine          VARCHAR(32),
    catalog         VARCHAR(128) NOT NULL DEFAULT '',
    schema_name     VARCHAR(128) NOT NULL DEFAULT '',
    read_only       BOOLEAN      NOT NULL DEFAULT TRUE,
    last_status     VARCHAR(16),
    last_duration_ms BIGINT,
    last_row_count  BIGINT,
    last_result_json TEXT,
    last_error_json TEXT,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_notebook_cell_nb ON ws_notebook_cell (notebook_id, position ASC);

/* ==================== 2. BI Dashboards ==================== */
CREATE TABLE ws_dashboard (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    domain          VARCHAR(120) NOT NULL DEFAULT '',
    certified       BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated      BOOLEAN      NOT NULL DEFAULT FALSE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    published       BOOLEAN      NOT NULL DEFAULT FALSE,
    refresh_cron    VARCHAR(64)  NOT NULL DEFAULT '',
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_dashboard_tenant ON ws_dashboard (tenant, updated_at DESC);

CREATE TABLE ws_dashboard_widget (
    id              VARCHAR(40)  PRIMARY KEY,
    dashboard_id    VARCHAR(40)  NOT NULL REFERENCES ws_dashboard (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    title           VARCHAR(200) NOT NULL,
    widget_type     VARCHAR(24)  NOT NULL, -- KPI | BAR | LINE | AREA | PIE | SCATTER | TABLE | TEXT
    position        INTEGER      NOT NULL DEFAULT 0,
    col_span        INTEGER      NOT NULL DEFAULT 6, -- out of 12 columns
    query_id        VARCHAR(40),
    sql_text        TEXT         NOT NULL DEFAULT '',
    cid             VARCHAR(64),
    engine          VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    catalog         VARCHAR(128) NOT NULL DEFAULT '',
    schema_name     VARCHAR(128) NOT NULL DEFAULT '',
    config_json     TEXT         NOT NULL DEFAULT '{}',
    markdown_text   TEXT         NOT NULL DEFAULT '',
    last_result_json TEXT,
    last_error      TEXT,
    last_refreshed_at TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_dashboard_widget_db ON ws_dashboard_widget (dashboard_id, position ASC);

/* ==================== 3. SQL Alerts ==================== */
CREATE TABLE ws_alert (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    query_id        VARCHAR(40),
    sql_text        TEXT         NOT NULL,
    cid             VARCHAR(64)  NOT NULL,
    engine          VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    catalog         VARCHAR(128) NOT NULL DEFAULT '',
    schema_name     VARCHAR(128) NOT NULL DEFAULT '',
    value_column    VARCHAR(128) NOT NULL DEFAULT '',
    operator        VARCHAR(16)  NOT NULL DEFAULT 'GT', -- GT | GTE | LT | LTE | EQ | NEQ | ROW_COUNT_GT
    threshold       DOUBLE PRECISION NOT NULL DEFAULT 0,
    severity        VARCHAR(16)  NOT NULL DEFAULT 'WARNING', -- INFO | WARNING | CRITICAL
    schedule_cron   VARCHAR(64)  NOT NULL DEFAULT '0 */1 * * *',
    webhook_url     TEXT         NOT NULL DEFAULT '',
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    state           VARCHAR(24)  NOT NULL DEFAULT 'UNKNOWN', -- OK | TRIGGERED | ERROR | UNKNOWN
    last_value      TEXT,
    last_checked_at TIMESTAMPTZ,
    last_triggered_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_alert_tenant ON ws_alert (tenant, updated_at DESC);

CREATE TABLE ws_alert_event (
    id              BIGSERIAL    PRIMARY KEY,
    alert_id        VARCHAR(40)  NOT NULL REFERENCES ws_alert (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    triggered_by    VARCHAR(128) NOT NULL,
    state           VARCHAR(24)  NOT NULL, -- OK | TRIGGERED | ERROR
    observed_value  TEXT,
    threshold_text  TEXT,
    message         TEXT         NOT NULL DEFAULT '',
    webhook_status  VARCHAR(64),
    duration_ms     BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_alert_event_alert ON ws_alert_event (alert_id, created_at DESC);
CREATE INDEX idx_ws_alert_event_tenant ON ws_alert_event (tenant, created_at DESC);

/* ==================== 4. Jobs & Pipelines + Runs ==================== */
CREATE TABLE ws_job (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    schedule_cron   VARCHAR(64)  NOT NULL DEFAULT '',
    timezone        VARCHAR(64)  NOT NULL DEFAULT 'Asia/Shanghai',
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    max_retries     INTEGER      NOT NULL DEFAULT 0,
    timeout_sec     INTEGER      NOT NULL DEFAULT 300,
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    tasks_json      TEXT         NOT NULL DEFAULT '[]',
    last_run_status VARCHAR(24),
    last_run_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_job_tenant ON ws_job (tenant, updated_at DESC);

CREATE TABLE ws_job_run (
    id              VARCHAR(40)  PRIMARY KEY,
    job_id          VARCHAR(40)  NOT NULL REFERENCES ws_job (id) ON DELETE CASCADE,
    job_name        VARCHAR(200) NOT NULL,
    tenant          VARCHAR(32)  NOT NULL,
    trigger_type    VARCHAR(24)  NOT NULL DEFAULT 'MANUAL', -- MANUAL | SCHEDULED | RETRY
    triggered_by    VARCHAR(128) NOT NULL,
    status          VARCHAR(24)  NOT NULL, -- RUNNING | SUCCESS | FAILED | CANCELLED
    started_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at     TIMESTAMPTZ,
    duration_ms     BIGINT       NOT NULL DEFAULT 0,
    task_results_json TEXT       NOT NULL DEFAULT '[]',
    error_message   TEXT
);
CREATE INDEX idx_ws_job_run_tenant ON ws_job_run (tenant, started_at DESC);
CREATE INDEX idx_ws_job_run_job ON ws_job_run (job_id, started_at DESC);

/* ==================== 5. Visual Data Prep ==================== */
CREATE TABLE ws_prep_flow (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    domain          VARCHAR(120) NOT NULL DEFAULT '',
    certified       BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated      BOOLEAN      NOT NULL DEFAULT FALSE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    source_cid      VARCHAR(64)  NOT NULL,
    source_engine   VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    source_catalog  VARCHAR(128) NOT NULL DEFAULT '',
    source_schema   VARCHAR(128) NOT NULL DEFAULT '',
    source_table    VARCHAR(200) NOT NULL DEFAULT '',
    steps_json      TEXT         NOT NULL DEFAULT '[]',
    compiled_sql    TEXT         NOT NULL DEFAULT '',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_prep_flow_tenant ON ws_prep_flow (tenant, updated_at DESC);

/* ==================== 6. Data Ingestion ==================== */
CREATE TABLE ws_ingestion_pipeline (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    connector_type  VARCHAR(32)  NOT NULL, -- CSV_UPLOAD | MYSQL_SYNC | TRINO_SYNC | SPARK_BATCH | S3_OBJECT
    source_config_json TEXT      NOT NULL DEFAULT '{}',
    target_cid      VARCHAR(64)  NOT NULL DEFAULT '',
    target_engine   VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    target_catalog  VARCHAR(128) NOT NULL DEFAULT '',
    target_schema   VARCHAR(128) NOT NULL DEFAULT '',
    target_table    VARCHAR(200) NOT NULL DEFAULT '',
    schedule_cron   VARCHAR(64)  NOT NULL DEFAULT '',
    status          VARCHAR(24)  NOT NULL DEFAULT 'READY', -- READY | RUNNING | SUCCESS | FAILED
    last_run_at     TIMESTAMPTZ,
    last_rows       BIGINT       NOT NULL DEFAULT 0,
    last_message    TEXT         NOT NULL DEFAULT '',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_ingestion_tenant ON ws_ingestion_pipeline (tenant, updated_at DESC);

/* ==================== 7. Genie Controlled NL2SQL Spaces ==================== */
CREATE TABLE ws_genie_space (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    domain          VARCHAR(120) NOT NULL DEFAULT '',
    certified       BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated      BOOLEAN      NOT NULL DEFAULT FALSE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    cid             VARCHAR(64)  NOT NULL DEFAULT '',
    engine          VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    catalog         VARCHAR(128) NOT NULL DEFAULT '',
    schema_name     VARCHAR(128) NOT NULL DEFAULT '',
    tables_json     TEXT         NOT NULL DEFAULT '[]',
    instructions    TEXT         NOT NULL DEFAULT '',
    sample_questions_json TEXT   NOT NULL DEFAULT '[]',
    ai_endpoint_id  VARCHAR(40),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_genie_space_tenant ON ws_genie_space (tenant, updated_at DESC);

CREATE TABLE ws_genie_message (
    id              VARCHAR(40)  PRIMARY KEY,
    space_id        VARCHAR(40)  NOT NULL REFERENCES ws_genie_space (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    account         VARCHAR(128) NOT NULL,
    question        TEXT         NOT NULL,
    answer_text     TEXT         NOT NULL DEFAULT '',
    generated_sql   TEXT         NOT NULL DEFAULT '',
    engine_mode     VARCHAR(32)  NOT NULL DEFAULT 'SCHEMA_RULE', -- AI_GATEWAY | SCHEMA_RULE
    status          VARCHAR(24)  NOT NULL DEFAULT 'SUCCESS',
    result_json     TEXT,
    error_message   TEXT,
    duration_ms     BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_genie_msg_space ON ws_genie_message (space_id, created_at DESC);

/* ==================== 8. Enterprise Marketplace ==================== */
CREATE TABLE ws_marketplace_listing (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL, -- '*' for built-in enterprise templates visible to all tenants, or tenant id
    title           VARCHAR(200) NOT NULL,
    summary         TEXT         NOT NULL DEFAULT '',
    category        VARCHAR(64)  NOT NULL DEFAULT '分析模板', -- 数据产品 | 分析模板 | 指标套件 | 特征包
    provider        VARCHAR(128) NOT NULL,
    asset_kind      VARCHAR(32)  NOT NULL DEFAULT 'QUERY_PACK', -- QUERY_PACK | DASHBOARD_TEMPLATE | NOTEBOOK_TEMPLATE
    engine          VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    payload_json    TEXT         NOT NULL DEFAULT '{}',
    install_count   INTEGER      NOT NULL DEFAULT 0,
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_marketplace_tenant ON ws_marketplace_listing (tenant, created_at DESC);

CREATE TABLE ws_marketplace_install (
    id              VARCHAR(40)  PRIMARY KEY,
    listing_id      VARCHAR(40)  NOT NULL REFERENCES ws_marketplace_listing (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    account         VARCHAR(128) NOT NULL,
    installed_asset_id VARCHAR(40) NOT NULL,
    installed_asset_kind VARCHAR(32) NOT NULL,
    installed_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_marketplace_inst_tenant ON ws_marketplace_install (tenant, installed_at DESC);

/* ==================== 9. AI Gateway, Playground & Agents ==================== */
CREATE TABLE ws_ai_endpoint (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    provider        VARCHAR(64)  NOT NULL DEFAULT 'OPENAI_COMPATIBLE', -- OPENAI_COMPATIBLE | VLLM | OLLAMA | DEEPSEEK | QWEN
    task_type       VARCHAR(32)  NOT NULL DEFAULT 'CHAT', -- CHAT | EMBEDDING | COMPLETIONS
    base_url        TEXT         NOT NULL,
    model_name      VARCHAR(200) NOT NULL,
    api_key_enc     TEXT,        -- AES-256-GCM encrypted, never returned in plaintext
    api_key_hint    VARCHAR(32)  NOT NULL DEFAULT '',
    rate_limit_rpm  INTEGER      NOT NULL DEFAULT 60,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    owner           VARCHAR(128) NOT NULL,
    last_probe_status VARCHAR(32),
    last_probe_ms   BIGINT,
    last_probe_at   TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_ai_endpoint_tenant ON ws_ai_endpoint (tenant, updated_at DESC);

CREATE TABLE ws_ai_usage_log (
    id              BIGSERIAL    PRIMARY KEY,
    endpoint_id     VARCHAR(40),
    endpoint_name   VARCHAR(200) NOT NULL DEFAULT '',
    tenant          VARCHAR(32)  NOT NULL,
    account         VARCHAR(128) NOT NULL,
    source          VARCHAR(32)  NOT NULL DEFAULT 'PLAYGROUND', -- PLAYGROUND | GENIE | AGENT | PROBE
    status_code     INTEGER      NOT NULL DEFAULT 200,
    prompt_tokens   INTEGER      NOT NULL DEFAULT 0,
    completion_tokens INTEGER    NOT NULL DEFAULT 0,
    latency_ms      BIGINT       NOT NULL DEFAULT 0,
    error_message   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_ai_usage_tenant ON ws_ai_usage_log (tenant, created_at DESC);

CREATE TABLE ws_playground_session (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    account         VARCHAR(128) NOT NULL,
    title           VARCHAR(200) NOT NULL,
    endpoint_id     VARCHAR(40),
    system_prompt   TEXT         NOT NULL DEFAULT '',
    temperature     DOUBLE PRECISION NOT NULL DEFAULT 0.2,
    max_tokens      INTEGER      NOT NULL DEFAULT 1024,
    messages_json   TEXT         NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_playground_tenant ON ws_playground_session (tenant, account, updated_at DESC);

CREATE TABLE ws_agent (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    endpoint_id     VARCHAR(40),
    system_prompt   TEXT         NOT NULL DEFAULT '',
    tools_json      TEXT         NOT NULL DEFAULT '["uqp_sql_query","catalog_probe"]',
    default_cid     VARCHAR(64)  NOT NULL DEFAULT '',
    default_engine  VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    default_catalog VARCHAR(128) NOT NULL DEFAULT '',
    status          VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    run_count       INTEGER      NOT NULL DEFAULT 0,
    last_run_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_agent_tenant ON ws_agent (tenant, updated_at DESC);

/* ==================== 10. ML Experiments, Features, Models & Serving ==================== */
CREATE TABLE ws_ml_experiment (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    exp_type        VARCHAR(32)  NOT NULL DEFAULT 'ML', -- ML | AGENT | FORECASTING
    description     TEXT         NOT NULL DEFAULT '',
    artifact_location TEXT       NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    tags_json       TEXT         NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_ml_exp_tenant ON ws_ml_experiment (tenant, updated_at DESC);

CREATE TABLE ws_ml_run (
    id              VARCHAR(40)  PRIMARY KEY,
    experiment_id   VARCHAR(40)  NOT NULL REFERENCES ws_ml_experiment (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    run_name        VARCHAR(200) NOT NULL,
    owner           VARCHAR(128) NOT NULL,
    status          VARCHAR(24)  NOT NULL DEFAULT 'FINISHED', -- RUNNING | FINISHED | FAILED
    params_json     TEXT         NOT NULL DEFAULT '{}',
    metrics_json    TEXT         NOT NULL DEFAULT '{}',
    tags_json       TEXT         NOT NULL DEFAULT '{}',
    artifact_uri    TEXT         NOT NULL DEFAULT '',
    duration_ms     BIGINT       NOT NULL DEFAULT 0,
    started_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at     TIMESTAMPTZ
);
CREATE INDEX idx_ws_ml_run_exp ON ws_ml_run (experiment_id, started_at DESC);

CREATE TABLE ws_feature_table (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    cid             VARCHAR(64)  NOT NULL,
    engine          VARCHAR(32)  NOT NULL DEFAULT 'TRINO',
    catalog         VARCHAR(128) NOT NULL DEFAULT '',
    schema_name     VARCHAR(128) NOT NULL DEFAULT '',
    table_name      VARCHAR(200) NOT NULL,
    primary_keys_json TEXT       NOT NULL DEFAULT '[]',
    timestamp_col   VARCHAR(128) NOT NULL DEFAULT '',
    features_json   TEXT         NOT NULL DEFAULT '[]',
    online_store    VARCHAR(128) NOT NULL DEFAULT '未启用',
    comment         TEXT         NOT NULL DEFAULT '',
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    last_profile_json TEXT,
    last_profiled_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_feature_tenant ON ws_feature_table (tenant, updated_at DESC);

CREATE TABLE ws_registered_model (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    domain          VARCHAR(120) NOT NULL DEFAULT '',
    certified       BOOLEAN      NOT NULL DEFAULT FALSE,
    deprecated      BOOLEAN      NOT NULL DEFAULT FALSE,
    favorite        BOOLEAN      NOT NULL DEFAULT FALSE,
    registry_scope  VARCHAR(32)  NOT NULL DEFAULT 'CATALOG', -- CATALOG | WORKSPACE
    aliases_json    TEXT         NOT NULL DEFAULT '[]',
    framework       VARCHAR(64)  NOT NULL DEFAULT 'PyTorch',
    tags_json       TEXT         NOT NULL DEFAULT '[]',
    latest_version  INTEGER      NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (tenant, name)
);
CREATE INDEX idx_ws_model_tenant ON ws_registered_model (tenant, updated_at DESC);

CREATE TABLE ws_model_version (
    id              VARCHAR(40)  PRIMARY KEY,
    model_id        VARCHAR(40)  NOT NULL REFERENCES ws_registered_model (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    version_num     INTEGER      NOT NULL,
    stage           VARCHAR(24)  NOT NULL DEFAULT 'DEVELOPMENT', -- DEVELOPMENT | STAGING | PRODUCTION | ARCHIVED
    source_run_id   VARCHAR(40),
    artifact_uri    TEXT         NOT NULL DEFAULT '',
    metrics_json    TEXT         NOT NULL DEFAULT '{}',
    description     TEXT         NOT NULL DEFAULT '',
    created_by      VARCHAR(128) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (model_id, version_num)
);
CREATE INDEX idx_ws_model_ver_model ON ws_model_version (model_id, version_num DESC);

CREATE TABLE ws_serving_endpoint (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant          VARCHAR(32)  NOT NULL,
    name            VARCHAR(200) NOT NULL,
    description     TEXT         NOT NULL DEFAULT '',
    owner           VARCHAR(128) NOT NULL,
    model_id        VARCHAR(40),
    model_name      VARCHAR(200) NOT NULL DEFAULT '',
    model_version   INTEGER,
    target_url      TEXT         NOT NULL,
    traffic_pct     INTEGER      NOT NULL DEFAULT 100,
    auth_header_enc TEXT,
    status          VARCHAR(24)  NOT NULL DEFAULT 'READY', -- READY | DEGRADED | STOPPED
    request_count   BIGINT       NOT NULL DEFAULT 0,
    avg_latency_ms  BIGINT       NOT NULL DEFAULT 0,
    last_invoked_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_serving_tenant ON ws_serving_endpoint (tenant, updated_at DESC);

CREATE TABLE ws_serving_invoke_log (
    id              BIGSERIAL    PRIMARY KEY,
    endpoint_id     VARCHAR(40)  NOT NULL REFERENCES ws_serving_endpoint (id) ON DELETE CASCADE,
    tenant          VARCHAR(32)  NOT NULL,
    account         VARCHAR(128) NOT NULL,
    status_code     INTEGER      NOT NULL,
    latency_ms      BIGINT       NOT NULL DEFAULT 0,
    request_preview TEXT         NOT NULL DEFAULT '',
    response_preview TEXT        NOT NULL DEFAULT '',
    error_message   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ws_serving_log_ep ON ws_serving_invoke_log (endpoint_id, created_at DESC);

/* Built-in enterprise marketplace templates (visible to all tenants via tenant='*'; installing clones real assets into the user's own tenant!) */
INSERT INTO ws_marketplace_listing (id, tenant, title, summary, category, provider, asset_kind, engine, payload_json, tags_json)
VALUES
  ('mkt-trino-tpch-overview', '*', 'Trino 湖仓区域与订单分析套件', '基于标准 TPC-H 目录的多维区域聚合查询与可视化模板，安装后即可在当前租户 Trino 数据源一键运行。', '分析模板', 'UQP 平台数据团队', 'QUERY_PACK', 'TRINO',
   '{"name":"TPC-H 区域与国家分布分析","catalog":"tpch","schema":"tiny","sql":"SELECT r.name AS region_name, COUNT(n.nationkey) AS nation_count\nFROM tpch.tiny.region r\nJOIN tpch.tiny.nation n ON r.regionkey = n.regionkey\nGROUP BY r.name\nORDER BY nation_count DESC"}',
   '["Trino","湖仓分析","即开即用"]'),
  ('mkt-trino-bi-board', '*', '湖仓经营总览 BI 仪表板模板', '含 KPI 汇总指标卡、区域分布柱状图与明细表的企业级 BI 看板模板，安装后自动创建真实可刷新的仪表板。', '指标套件', 'UQP 平台数据团队', 'DASHBOARD_TEMPLATE', 'TRINO',
   '{"name":"湖仓经营总览看板","description":"由企业模板市场一键安装，直连当前租户 Trino 网关实时刷新","widgets":[{"title":"区域总数","widgetType":"KPI","colSpan":4,"catalog":"tpch","schema":"tiny","sql":"SELECT COUNT(*) AS region_total FROM tpch.tiny.region"},{"title":"国家总数","widgetType":"KPI","colSpan":4,"catalog":"tpch","schema":"tiny","sql":"SELECT COUNT(*) AS nation_total FROM tpch.tiny.nation"},{"title":"各区域国家分布","widgetType":"BAR","colSpan":12,"catalog":"tpch","schema":"tiny","sql":"SELECT r.name AS region_name, COUNT(n.nationkey) AS nation_count FROM tpch.tiny.region r JOIN tpch.tiny.nation n ON r.regionkey = n.regionkey GROUP BY r.name ORDER BY nation_count DESC"}]}',
   '["仪表板","BI","Trino"]'),
  ('mkt-spark-notebook', '*', 'Spark SQL 探索式分析笔记本模板', '多步骤 Markdown + Spark SQL 交互式笔记本，包含库表探测与指标探索单元，适合批处理与特征探索。', '分析模板', 'UQP 数据工程团队', 'NOTEBOOK_TEMPLATE', 'SPARK',
   '{"name":"Spark SQL 交互式探索笔记本","description":"多步骤 Spark 分析模板","cells":[{"cellType":"MARKDOWN","title":"分析目标","content":"### Spark SQL 交互式探索\n本笔记本通过 UQP 统一网关将 SQL 路由至 Spark Connect 引擎，受租户并发配额与表权限管控。"},{"cellType":"SQL","title":"查看可用库","content":"SHOW DATABASES"},{"cellType":"SQL","title":"快速验证计算","content":"SELECT 1 AS status, current_timestamp() AS ts"}]}',
   '["Spark","Notebook","数据工程"]'),
  ('mkt-mysql-biz-health', '*', '业务库 MySQL 直连巡检查询模板', '面向 MySQL 直连数据源的只读巡检模板，受直连库保护规则（行/字节/超时红线）自动守护。', '数据产品', 'UQP 业务分析组', 'QUERY_PACK', 'MYSQL',
   '{"name":"MySQL 业务库表结构巡检","catalog":"c48","schema":"uqp_biz","sql":"SHOW TABLES"}',
   '["MySQL","直连保护","只读巡检"]');
