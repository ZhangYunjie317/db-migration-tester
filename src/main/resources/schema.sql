CREATE TABLE IF NOT EXISTS kv_meta (
    meta_key VARCHAR(128) PRIMARY KEY,
    meta_value CLOB
);

CREATE TABLE IF NOT EXISTS drivers (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(512) NOT NULL,
    driver_class VARCHAR(512) NOT NULL,
    file_name VARCHAR(256) NOT NULL,
    created_at VARCHAR(32)
);

CREATE TABLE IF NOT EXISTS data_sources (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(256) NOT NULL,
    driver_id VARCHAR(64) NOT NULL,
    role VARCHAR(32),
    url VARCHAR(2048) NOT NULL,
    username VARCHAR(256),
    encrypted_password CLOB,
    created_at VARCHAR(32)
);

ALTER TABLE data_sources ADD COLUMN IF NOT EXISTS schema_name VARCHAR(128);

CREATE TABLE IF NOT EXISTS repos (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(256) NOT NULL,
    project VARCHAR(256),
    path VARCHAR(2048) NOT NULL,
    source_id VARCHAR(64),
    target_id VARCHAR(64),
    created_at VARCHAR(32)
);

ALTER TABLE repos ADD COLUMN IF NOT EXISTS api_env VARCHAR(4096);

CREATE TABLE IF NOT EXISTS test_cases (
    id VARCHAR(64) PRIMARY KEY,
    seq BIGINT AUTO_INCREMENT,
    payload_json CLOB NOT NULL,
    service VARCHAR(256),
    status VARCHAR(128),
    pending BOOLEAN DEFAULT FALSE,
    group_key VARCHAR(512),
    scan_id VARCHAR(64),
    updated_at VARCHAR(32)
);

CREATE INDEX IF NOT EXISTS idx_cases_seq ON test_cases(seq);
CREATE INDEX IF NOT EXISTS idx_cases_group ON test_cases(group_key);
CREATE INDEX IF NOT EXISTS idx_cases_pending ON test_cases(pending);
CREATE INDEX IF NOT EXISTS idx_cases_service ON test_cases(service);

CREATE TABLE IF NOT EXISTS test_runs (
    id VARCHAR(64) PRIMARY KEY,
    seq BIGINT AUTO_INCREMENT,
    case_id VARCHAR(64),
    batch_id VARCHAR(64),
    summary_json CLOB NOT NULL,
    detail_json CLOB NOT NULL,
    created_at VARCHAR(32)
);

CREATE INDEX IF NOT EXISTS idx_runs_seq ON test_runs(seq);
CREATE INDEX IF NOT EXISTS idx_runs_case ON test_runs(case_id);
CREATE INDEX IF NOT EXISTS idx_runs_case_seq ON test_runs(case_id, seq DESC);
CREATE INDEX IF NOT EXISTS idx_runs_batch ON test_runs(batch_id);
ALTER TABLE test_runs ADD COLUMN IF NOT EXISTS service VARCHAR(256);
ALTER TABLE test_runs ADD COLUMN IF NOT EXISTS status VARCHAR(128);
ALTER TABLE test_runs ADD COLUMN IF NOT EXISTS passed BOOLEAN;
CREATE INDEX IF NOT EXISTS idx_runs_service_seq ON test_runs(service, seq DESC);
CREATE INDEX IF NOT EXISTS idx_runs_status_seq ON test_runs(status, seq DESC);

CREATE TABLE IF NOT EXISTS api_cases (
    id VARCHAR(64) PRIMARY KEY,
    seq BIGINT AUTO_INCREMENT,
    payload_json CLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS batches (
    id VARCHAR(64) PRIMARY KEY,
    seq BIGINT AUTO_INCREMENT,
    name VARCHAR(512) NOT NULL,
    note CLOB,
    time_str VARCHAR(32)
);

CREATE TABLE IF NOT EXISTS presets (
    id VARCHAR(64) PRIMARY KEY,
    scope VARCHAR(512) NOT NULL,
    params_json CLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS async_tasks (
    id VARCHAR(64) PRIMARY KEY,
    epoch BIGINT NOT NULL,
    type VARCHAR(32) NOT NULL,
    state VARCHAR(64) NOT NULL,
    info_json CLOB NOT NULL,
    request_json CLOB
);

CREATE INDEX IF NOT EXISTS idx_tasks_epoch ON async_tasks(epoch DESC);

CREATE TABLE IF NOT EXISTS task_scan_files (
    task_id VARCHAR(64) NOT NULL,
    file_key VARCHAR(64) NOT NULL,
    seq BIGINT AUTO_INCREMENT,
    result_json CLOB NOT NULL,
    PRIMARY KEY (task_id, file_key)
);

CREATE TABLE IF NOT EXISTS mcp_config (
    id INT PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    encrypted_token CLOB,
    guide CLOB,
    rules_json CLOB,
    audit_json CLOB,
    max_response_chars INT DEFAULT 12000,
    compact_catalog BOOLEAN DEFAULT TRUE,
    disabled_tools_json CLOB,
    meta_cache_ttl_seconds INT DEFAULT 300,
    audit_retention_count INT DEFAULT 1000
);

ALTER TABLE mcp_config ADD COLUMN IF NOT EXISTS max_response_chars INT DEFAULT 12000;
ALTER TABLE mcp_config ADD COLUMN IF NOT EXISTS compact_catalog BOOLEAN DEFAULT TRUE;
ALTER TABLE mcp_config ADD COLUMN IF NOT EXISTS disabled_tools_json CLOB;
ALTER TABLE mcp_config ADD COLUMN IF NOT EXISTS meta_cache_ttl_seconds INT DEFAULT 300;
ALTER TABLE mcp_config ADD COLUMN IF NOT EXISTS audit_retention_count INT DEFAULT 1000;

CREATE TABLE IF NOT EXISTS mcp_audit_log (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    created_at VARCHAR(32) NOT NULL,
    tool VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL,
    ok BOOLEAN NOT NULL DEFAULT TRUE,
    ms BIGINT NOT NULL DEFAULT 0,
    response_chars INT NOT NULL DEFAULT 0,
    raw_chars INT NOT NULL DEFAULT 0,
    budget_chars INT NOT NULL DEFAULT 0,
    approx_tokens INT NOT NULL DEFAULT 0,
    truncated BOOLEAN NOT NULL DEFAULT FALSE,
    fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
    omitted_items INT NOT NULL DEFAULT 0,
    cache_hit BOOLEAN,
    client_ip VARCHAR(64),
    protocol_version VARCHAR(32),
    args_summary VARCHAR(512),
    error_code VARCHAR(64),
    error_category VARCHAR(64),
    error_message VARCHAR(512)
);

CREATE INDEX IF NOT EXISTS idx_mcp_audit_tool ON mcp_audit_log(tool, status);
CREATE INDEX IF NOT EXISTS idx_mcp_audit_created ON mcp_audit_log(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_mcp_audit_created_status ON mcp_audit_log(created_at DESC, status, tool);
