-- Argus Java 控制面 schema（P2-a：凭据 + Registry）
-- 不使用 Flyway：项目尚未投产，测试环境允许全量重建。
-- 全部 DDL 必须同时兼容 PostgreSQL 与 H2(MODE=PostgreSQL)，因此只使用 ANSI 类型与 IF NOT EXISTS。

CREATE TABLE IF NOT EXISTS agents (
    id          VARCHAR(64)   PRIMARY KEY,
    name        VARCHAR(200)  NOT NULL,
    description VARCHAR(2000),
    status      VARCHAR(32)   NOT NULL,
    created_at  TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    -- Agent 级 Langfuse 绑定：pk/sk 用 AES-GCM 加密，base_url/project_id 非密文（拼深链用）。
    langfuse_ciphertext VARCHAR(8000),
    langfuse_nonce      VARCHAR(64),
    langfuse_base_url   VARCHAR(2000),
    langfuse_project_id VARCHAR(200)
);

-- 老库补列：绑定从"每轮评测"上移到"Agent"后新增（幂等）。
ALTER TABLE agents ADD COLUMN IF NOT EXISTS langfuse_ciphertext VARCHAR(8000);
ALTER TABLE agents ADD COLUMN IF NOT EXISTS langfuse_nonce VARCHAR(64);
ALTER TABLE agents ADD COLUMN IF NOT EXISTS langfuse_base_url VARCHAR(2000);
ALTER TABLE agents ADD COLUMN IF NOT EXISTS langfuse_project_id VARCHAR(200);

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

-- 冻结的评测任务。manifest_json 是权威内容；摘要列只是便于检索与比较的投影，
-- 任何列与 manifest 不一致时以 manifest 为准（并用 manifest_digest 校验）。
CREATE TABLE IF NOT EXISTS experiment_launches (
    id                    VARCHAR(36)  PRIMARY KEY,
    name                  VARCHAR(200) NOT NULL,
    status                VARCHAR(32)  NOT NULL,
    quality_conclusion    VARCHAR(32)  NOT NULL,
    agent_id              VARCHAR(64)  NOT NULL,
    agent_version         VARCHAR(64)  NOT NULL,
    agent_version_id      VARCHAR(36)  NOT NULL,
    dataset_name          VARCHAR(200) NOT NULL,
    dataset_version       VARCHAR(64)  NOT NULL,
    dataset_id            VARCHAR(200) NOT NULL,
    snapshot_digest       VARCHAR(64)  NOT NULL,
    environment           VARCHAR(64)  NOT NULL,
    manifest_json         VARCHAR(10000000) NOT NULL,
    manifest_digest       VARCHAR(80)  NOT NULL,
    measurement_digest    VARCHAR(80)  NOT NULL,
    quality_policy_digest VARCHAR(80)  NOT NULL,
    aggregation_digest    VARCHAR(80)  NOT NULL,
    idempotency_key       VARCHAR(200),
    created_at            TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_launch_idempotency UNIQUE (idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_launches_agent ON experiment_launches (agent_id, agent_version);

-- 执行代际：取消时 +1，用于隔离"迟到结果"——旧代际的写入一律丢弃。
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS generation INT NOT NULL DEFAULT 0;

-- 每个 DatasetItem 一条逻辑执行；重试只增 attempt，不增样本。
CREATE TABLE IF NOT EXISTS execution_items (
    id                VARCHAR(36)  PRIMARY KEY,
    launch_id         VARCHAR(36)  NOT NULL,
    dataset_item_id   VARCHAR(200) NOT NULL,
    status            VARCHAR(32)  NOT NULL,
    attempt_count     INT          NOT NULL DEFAULT 0,
    error_code        VARCHAR(64),
    error_message     VARCHAR(2000),
    output_json       VARCHAR(5000000),
    trace_id          VARCHAR(32),
    duration_ms       INT,
    started_at        TIMESTAMP(6) WITH TIME ZONE,
    finished_at       TIMESTAMP(6) WITH TIME ZONE,
    CONSTRAINT uq_execution_item UNIQUE (launch_id, dataset_item_id)
);

CREATE INDEX IF NOT EXISTS idx_execution_items_launch ON execution_items (launch_id);

-- 每次真实调用一行：技术重试与逻辑样本分离，审计时能逐次追溯。
CREATE TABLE IF NOT EXISTS execution_attempts (
    id                VARCHAR(36)  PRIMARY KEY,
    item_id           VARCHAR(36)  NOT NULL,
    attempt_no        INT          NOT NULL,
    status            VARCHAR(32)  NOT NULL,
    http_status       INT,
    error_code        VARCHAR(64),
    duration_ms       INT,
    traceparent       VARCHAR(80),
    started_at        TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    finished_at       TIMESTAMP(6) WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_execution_attempts_item ON execution_attempts (item_id, attempt_no);

-- 租约队列：执行项在数据库里排队，worker 用条件更新抢占。
-- 不引入 Redis 的取舍：抢占与状态写入在同一事务里完成，避免"队列已消费但状态没落库"；
-- 进程崩溃后靠 lease_expires_at 过期 + 回收器接管。
ALTER TABLE execution_items ADD COLUMN IF NOT EXISTS lease_token VARCHAR(64);
ALTER TABLE execution_items ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMP(6) WITH TIME ZONE;
ALTER TABLE execution_items ADD COLUMN IF NOT EXISTS worker_id VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_execution_items_claim ON execution_items (status, lease_expires_at);

-- 类型化评测结果：每个 (launch, item, evaluator) 一条，重评是新增 revision 而非覆盖（此处先保证唯一）。
-- 值按类型分列存放：布尔 false 与"没有值"必须能区分，不能都变成 0。
CREATE TABLE IF NOT EXISTS evaluation_results (
    id             VARCHAR(36)  PRIMARY KEY,
    launch_id      VARCHAR(36)  NOT NULL,
    dataset_item_id VARCHAR(200) NOT NULL,
    evaluator_id   VARCHAR(64)  NOT NULL,
    value_type     VARCHAR(16)  NOT NULL,
    numeric_value  DOUBLE PRECISION,
    text_value     VARCHAR(100000),
    boolean_value  BOOLEAN,
    comment        VARCHAR(2000),
    binding_id     VARCHAR(80),
    created_at     TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_evaluation_result UNIQUE (launch_id, dataset_item_id, evaluator_id)
);

CREATE INDEX IF NOT EXISTS idx_evaluation_results_launch ON evaluation_results (launch_id, dataset_item_id);

-- 质量结论的完整判定过程（逐规则结论 + 原因），供审计；conclusion 仍单独存便于检索。
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS quality_decision_json VARCHAR(100000);

-- 持久化基线：按 Agent + 环境只保留一个"当前基线"，便于多轮对比有稳定参照。
-- 基线只是指向某个 Launch 的引用，不放结论/评分——那些仍以该 Launch 的证据为准。
CREATE TABLE IF NOT EXISTS agent_baselines (
    agent_id    VARCHAR(64) NOT NULL,
    environment VARCHAR(64) NOT NULL,
    launch_id   VARCHAR(36) NOT NULL,
    updated_at  TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    PRIMARY KEY (agent_id, environment)
);

-- Langfuse Dataset Run 同步结果：只存 id/路径，完整 URL 在读取时用当前 base_url 拼。
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_run_id VARCHAR(64);
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_run_path VARCHAR(1024);

ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_sync_mode VARCHAR(32);

-- Langfuse v4 的实验 id：experiments/results?c=<id> 用它拼链接
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_experiment_id VARCHAR(64);

-- 每轮评测绑定的 Langfuse 连接：pk/sk 用 AES-GCM 加密随 Launch 冻结，
-- 后台同步与 Managed 采纳解密后透传给 A（A 不再读环境凭据）。
-- base_url / project_id 是非密文标识，仅用于拼深链与展示。
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_ciphertext VARCHAR(8000);
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_nonce VARCHAR(64);
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_base_url VARCHAR(2000);
ALTER TABLE experiment_launches ADD COLUMN IF NOT EXISTS langfuse_project_id VARCHAR(200);

-- 不可变数据集快照修订：同一 digest 只存一份。
-- Launch 只引用 snapshot_digest；即使 Langfuse 上的数据集后来被改，这一轮到底用了哪份内容仍可追溯。
CREATE TABLE IF NOT EXISTS dataset_snapshots (
    snapshot_digest VARCHAR(64) PRIMARY KEY,
    dataset_name    VARCHAR(200) NOT NULL,
    dataset_id      VARCHAR(200) NOT NULL,
    dataset_version VARCHAR(64) NOT NULL,
    item_count      INT NOT NULL,
    dataset_json    VARCHAR(10000000) NOT NULL,
    created_at      TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

-- 发布门禁：fail-closed。结论与理由一起落库，能回答"为什么放行/拦截"。
CREATE TABLE IF NOT EXISTS release_gates (
    id                  VARCHAR(36) PRIMARY KEY,
    agent_id            VARCHAR(64) NOT NULL,
    environment         VARCHAR(64) NOT NULL,
    candidate_launch_id VARCHAR(36) NOT NULL,
    baseline_launch_id  VARCHAR(36),
    snapshot_digest     VARCHAR(64) NOT NULL,
    decision            VARCHAR(16) NOT NULL,
    reasons_json        VARCHAR(100000) NOT NULL,
    created_at          TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_release_gates_agent ON release_gates (agent_id, environment, created_at);
