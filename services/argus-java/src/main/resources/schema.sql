-- Argus Java 控制面 schema（P2-a：凭据 + Registry）
-- 不使用 Flyway：项目尚未投产，测试环境允许全量重建。
-- 全部 DDL 必须同时兼容 PostgreSQL 与 H2(MODE=PostgreSQL)，因此只使用 ANSI 类型与 IF NOT EXISTS。

CREATE TABLE IF NOT EXISTS agents (
    id          VARCHAR(64)   PRIMARY KEY,
    name        VARCHAR(200)  NOT NULL,
    description VARCHAR(2000),
    status      VARCHAR(32)   NOT NULL,
    created_at  TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_versions (
    id          VARCHAR(36)   PRIMARY KEY,
    agent_id    VARCHAR(64)   NOT NULL,
    version     VARCHAR(64)   NOT NULL,
    spec_json   VARCHAR(1000000) NOT NULL,
    spec_digest VARCHAR(64)   NOT NULL,
    endpoint    VARCHAR(2000) NOT NULL,
    environment VARCHAR(64),
    -- 单独成列而非只留在 spec_json 里：删除凭据前要能精确统计引用，不能靠字符串模糊匹配。
    credential_id VARCHAR(64),
    created_at  TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_agent_version UNIQUE (agent_id, version)
);

CREATE INDEX IF NOT EXISTS idx_agent_versions_agent ON agent_versions (agent_id);
CREATE INDEX IF NOT EXISTS idx_agent_versions_credential ON agent_versions (credential_id);

-- 凭据只存引用：密文 + nonce + 可展示提示，明文永不落库、永不出现在响应里。
CREATE TABLE IF NOT EXISTS credentials (
    id         VARCHAR(64)  PRIMARY KEY,
    name       VARCHAR(200) NOT NULL,
    kind       VARCHAR(32)  NOT NULL,
    ciphertext VARCHAR(100000) NOT NULL,
    nonce      VARCHAR(64)  NOT NULL,
    hint       VARCHAR(64),
    status     VARCHAR(32)  NOT NULL,
    created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_credentials_status ON credentials (status);
