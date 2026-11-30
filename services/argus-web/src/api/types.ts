export interface JavaHealth {
  status: string;
  module: string;
}

export interface BridgeHealth {
  status: string;
  bridge_version: string;
  configured: boolean;
}

export interface ConnectionView {
  verified: boolean;
  project_id: string | null;
  base_url: string | null;
  checked_at: string;
}

export interface ScoreCandidate {
  rule_id: string;
  evaluator_id: string;
  evaluator_name: string;
  evaluator_type: string;
  data_type: string | null;
  score_name: string | null;
  verified: boolean;
  enabled: boolean;
  sampling: number;
}

export interface CandidateList {
  environment: string;
  count: number;
  candidates: ScoreCandidate[];
}

export interface DatasetItem {
  id: string;
  input: unknown;
  expected_output: unknown;
  metadata: unknown;
}

export interface DatasetSnapshot {
  dataset_name: string;
  dataset_id: string;
  dataset_version: string;
  snapshot_digest: string;
  items_count: number;
  items: DatasetItem[];
}

export interface ObservationRow {
  observation_id: string;
  trace_id: string | null;
  name: string | null;
  type: string | null;
  parent_observation_id: string | null;
  start_time: string | null;
  end_time: string | null;
  level: string | null;
  environment: string | null;
}

export interface ObservationList {
  count: number;
  observations: ObservationRow[];
}

export interface CredentialView {
  id: string;
  name: string;
  kind: string;
  hint: string | null;
  status: string;
  created_at: string;
}

export interface CredentialList {
  count: number;
  credentials: CredentialView[];
}

export interface AgentView {
  id: string;
  name: string;
  description: string | null;
  status: string;
  version_count: number;
  created_at: string;
  /** 是否已绑定 Langfuse；未绑定的 Agent 不能发起评测 */
  langfuse_bound: boolean;
  /** 绑定的 Langfuse 地址（标识，非密钥） */
  langfuse_base_url: string | null;
  langfuse_project_id: string | null;
}

/** Agent 级 Langfuse 绑定载荷；密钥只在提交时出现，响应里永不回显。 */
export interface LangfuseBinding {
  base_url: string;
  public_key: string;
  secret_key: string;
  project_id?: string;
}

export interface AgentList {
  count: number;
  agents: AgentView[];
}

export interface AgentVersionView {
  id: string;
  agent_id: string;
  version: string;
  spec_digest: string;
  endpoint: string;
  environment: string | null;
  credential_id: string | null;
  created_at: string;
  /** 列表不返回 spec，详情才返回 */
  spec?: Record<string, unknown> | null;
}

export interface AgentVersionList {
  count: number;
  versions: AgentVersionView[];
}

export interface EvaluatorSummary {
  id: string;
  name: string;
  version: string;
  result_type: string;
  scope: string;
  threshold: number;
  direction: string;
  critical: boolean;
  default_selected: boolean;
  definition_digest: string;
  description: string;
}

export interface EvaluatorCatalog {
  count: number;
  catalog_source: string;
  evaluators: EvaluatorSummary[];
}

export interface LaunchView {
  id: string;
  name: string;
  status: string;
  quality_conclusion: string;
  agent_id: string;
  agent_version: string;
  dataset_name: string;
  dataset_version: string;
  dataset_id: string;
  snapshot_digest: string;
  environment: string;
  manifest_digest: string;
  measurement_digest: string;
  quality_policy_digest: string;
  aggregation_digest: string;
  created_at: string;
  manifest?: Record<string, unknown> | null;
}

export interface LaunchList {
  count: number;
  launches: LaunchView[];
}

export interface EvaluationResultView {
  evaluator_id: string;
  value_type: string;
  value: unknown;
  comment: string | null;
}

export interface ExecutionItem {
  dataset_item_id: string;
  status: string;
  attempts: number;
  error_code: string | null;
  error_message: string | null;
  duration_ms: number | null;
  trace_id: string | null;
  /** Langfuse trace 深链；Bridge 未配置/不可用时为 null */
  trace_url?: string | null;
  output: unknown;
  evaluations?: EvaluationResultView[];
}

export interface ExecutionStatus {
  launch_id: string;
  status: string;
  items: ExecutionItem[];
  succeeded: number;
  failed: number;
  cancelled: number;
  pending: number;
  evaluation_count: number;
  quality_conclusion: string;
  quality_decision: {
    conclusion: string;
    decided: boolean;
    unknown_reasons: string[];
    violations: string[];
  } | null;
  /** 仅当 Bridge 能解析出 Langfuse 项目时出现 */
  langfuse?: {
    base_url: string;
    project_id: string;
    project_url: string;
    dataset_url: string | null;
    /** 本轮在 Langfuse 的实验链接；v4 形如 experiments/results?c=<实验 id>（带 baseline 即对比视图） */
    experiment_url: string | null;
    /** 本轮实验 id（v4） */
    experiment_id?: string | null;
    /** 已拼进链接的基线实验 id；没有基线/基线未同步时为 null */
    baseline_experiment_id?: string | null;
    /** 本轮自己就是固化基线（此时不该提示"未设置基线"） */
    is_baseline?: boolean;
    /** SYNCED / TRACES_ONLY / NOT_SYNCED */
    experiment_sync: string;
    experiment_note?: string | null;
  } | null;
}

/** 同 Agent 多次评测横评：一个单元格 = 某条用例在某轮的表现 */
export interface ComparisonCell {
  launch_id: string;
  status: string | null;
  conclusion: string;
  scores: Record<string, unknown>;
  delta: "baseline" | "same" | "regressed" | "improved" | "unknown";
}

export interface ComparisonLaunch {
  launch_id: string;
  name: string;
  agent_version: string;
  status: string;
  quality_conclusion: string;
  pass: number;
  fail: number;
  unknown: number;
  score_means: Record<string, number>;
  /** 该轮在 Langfuse 的实验链接（已带 baseline 参数，点开即对比） */
  experiment_url: string | null;
  experiment_id?: string | null;
  experiment_sync: string;
}

export interface BaselineView {
  agent_id: string;
  environment: string;
  launch_id: string;
  name?: string;
  agent_version?: string;
  status?: string;
  quality_conclusion?: string;
  dataset_name?: string;
  snapshot_digest?: string;
  updated_at?: string;
  missing?: boolean;
}

export interface ComparisonResult {
  agent_id: string;
  dataset_name: string;
  snapshot_digest: string;
  environment: string;
  baseline_launch_id: string;
  /** explicit（请求指定）/ stored（固化基线）/ selection（首个选中） */
  baseline_source: "explicit" | "stored" | "selection";
  /** Langfuse 项目首页：三方以上对比要在那边手动多选 */
  langfuse_project_url?: string | null;
  stored_baseline_launch_id: string | null;
  baseline_note?: string;
  launches: ComparisonLaunch[];
  items: { dataset_item_id: string; cells: ComparisonCell[] }[];
  summary: {
    regressed: string[];
    improved: string[];
    newly_unknown: string[];
    evaluators: string[];
  };
}
