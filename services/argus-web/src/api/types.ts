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
