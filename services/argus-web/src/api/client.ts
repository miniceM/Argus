import { useCredentials } from "../stores/credentials";
import type {
  BaselineView,
  ComparisonResult,
  AgentList,
  AgentVersionList,
  AgentVersionView,
  AgentView,
  BridgeHealth,
  CandidateList,
  ConnectionView,
  CredentialList,
  CredentialView,
  DatasetSnapshot,
  EvaluatorCatalog,
  ExecutionStatus,
  JavaHealth,
  LangfuseBinding,
  LaunchList,
  LaunchView,
  ObservationList,
} from "./types";

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const response = await fetch(path, {
    ...init,
    headers: {
      Accept: "application/json",
      ...(init.headers ?? {}),
      ...useCredentials().headers(),
    },
  });

  if (!response.ok) {
    let code = "HTTP_" + response.status;
    let message = "请求失败（HTTP " + response.status + "）";
    try {
      const body = await response.json();
      if (body && body.error && body.error.code) {
        code = body.error.code;
        message = body.error.message ?? message;
      }
    } catch {
      // 非 JSON 错误体：保留状态码推出的默认文案
    }
    throw new ApiError(response.status, code, message);
  }

  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}

function encode(value: string): string {
  return encodeURIComponent(value);
}

function json<T>(path: string, method: string, body: unknown): Promise<T> {
  return request<T>(path, {
    method,
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
}

export const api = {
  health: () => request<JavaHealth>("/api/v1/bridge/health"),
  upstreamHealth: () => request<BridgeHealth>("/api/v1/bridge/health/upstream"),
  connection: () => request<ConnectionView>("/api/v1/bridge/connection"),
  candidates: (environment: string) =>
    request<CandidateList>("/api/v1/bridge/candidates?environment=" + encode(environment)),
  dataset: (name: string, version?: string) => {
    const trimmed = (version ?? "").trim();
    const query = trimmed === "" ? "" : "?version=" + encode(trimmed);
    return request<DatasetSnapshot>("/api/v1/bridge/datasets/" + encode(name) + query);
  },
  observations: (traceId: string) =>
    request<ObservationList>("/api/v1/bridge/observations?trace_id=" + encode(traceId)),

  credentials: () => request<CredentialList>("/api/v1/credentials"),
  createCredential: (body: { name: string; kind: string; secret: Record<string, string> }) =>
    json<CredentialView>("/api/v1/credentials", "POST", body),
  deleteCredential: (id: string) => request<void>("/api/v1/credentials/" + encode(id), { method: "DELETE" }),

  agents: () => request<AgentList>("/api/v1/agents"),
  createAgent: (body: {
    id?: string;
    name: string;
    description?: string;
    langfuse?: LangfuseBinding;
  }) => json<AgentView>("/api/v1/agents", "POST", body),
  /** 绑定或换绑 Agent 的 Langfuse：只影响之后新发起的评测 */
  bindAgentLangfuse: (agentId: string, body: LangfuseBinding) =>
    json<AgentView>("/api/v1/agents/" + encode(agentId) + "/langfuse", "PUT", body),
  /** 解绑：之后无法发起新评测，历史轮次不受影响 */
  unbindAgentLangfuse: (agentId: string) =>
    json<AgentView>("/api/v1/agents/" + encode(agentId) + "/langfuse", "DELETE", {}),
  versions: (agentId: string) =>
    request<AgentVersionList>("/api/v1/agents/" + encode(agentId) + "/versions"),
  createVersion: (agentId: string, body: Record<string, unknown>) =>
    json<AgentVersionView>("/api/v1/agents/" + encode(agentId) + "/versions", "POST", body),
  version: (versionId: string) => request<AgentVersionView>("/api/v1/agent-versions/" + encode(versionId)),

  evaluators: () => request<EvaluatorCatalog>("/api/v1/evaluators"),
  launches: () => request<LaunchList>("/api/v1/experiment-launches"),
  launch: (id: string) => request<LaunchView>("/api/v1/experiment-launches/" + encode(id)),
  createLaunch: (body: Record<string, unknown>) =>
    json<LaunchView>("/api/v1/experiment-launches", "POST", body),
  executeLaunch: (id: string) =>
    json<Record<string, unknown>>("/api/v1/experiment-launches/" + encode(id) + "/execute", "POST", {}),
  cancelLaunch: (id: string) =>
    json<Record<string, unknown>>("/api/v1/experiment-launches/" + encode(id) + "/cancel", "POST", {}),
  /** 手动把本轮同步到 Langfuse（自动同步失败后重试用）；force 会重新提交条目 */
  syncLaunchToLangfuse: (id: string, force = false) =>
    json<Record<string, unknown>>(
      "/api/v1/experiment-launches/" + encode(id) + "/langfuse-sync?force=" + (force ? "true" : "false"),
      "POST",
      {},
    ),
  retryFailedLaunch: (id: string) =>
    json<Record<string, unknown>>(
      "/api/v1/experiment-launches/" + encode(id) + "/retry-failed",
      "POST",
      {},
    ),
  /** 恢复被取消的一轮：接着跑没跑完的条目，成功条目与评分保留 */
  resumeLaunch: (id: string) =>
    json<Record<string, unknown>>(
      "/api/v1/experiment-launches/" + encode(id) + "/resume",
      "POST",
      {},
    ),
  /** 只重评不重调：复用已落库输出重跑评分，不调用 Agent */
  reevaluateLaunch: (id: string) =>
    json<Record<string, unknown>>(
      "/api/v1/experiment-launches/" + encode(id) + "/reevaluate",
      "POST",
      {},
    ),
  execution: (id: string) =>
    request<ExecutionStatus>("/api/v1/experiment-launches/" + encode(id) + "/execution"),
  /** 发布门禁：候选轮必须有基线且可比、结论 pass、无回归、无新增 unknown，否则拦截 */
  releaseGate: (candidateLaunchId: string) =>
    json<Record<string, unknown>>("/api/v1/release-gates", "POST", {
      candidate_launch_id: candidateLaunchId,
    }),
  /** 同 Agent 多轮横评；后端会先校验可比性（数据集快照/环境/指标集合） */
  compareLaunches: (body: { launch_ids: string[]; baseline_launch_id?: string }) =>
    json<ComparisonResult>("/api/v1/launch-comparisons", "POST", body),
  /** 某环境下的全部基线（一次拿齐，列表页逐行标记） */
  baselines: (environment: string) =>
    request<{ environment: string; baselines: BaselineView[] }>(
      "/api/v1/baselines?environment=" + encode(environment),
    ),
  setBaseline: (agentId: string, environment: string, launchId: string) =>
    json<BaselineView>("/api/v1/agents/" + encode(agentId) + "/baselines", "PUT", {
      environment,
      launch_id: launchId,
    }),
  clearBaseline: (agentId: string, environment: string) =>
    request<Record<string, unknown>>(
      "/api/v1/agents/" + encode(agentId) + "/baselines?environment=" + encode(environment),
      { method: "DELETE" },
    ),
};

export function describeError(error: unknown): string {
  if (error instanceof ApiError) {
    return error.code + "：" + error.message;
  }
  return error instanceof Error ? error.message : "未知错误";
}
