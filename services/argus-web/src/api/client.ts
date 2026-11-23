import { useCredentials } from "../stores/credentials";
import type {
  CandidateList,
  ConnectionView,
  DatasetSnapshot,
  BridgeHealth,
  JavaHealth,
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
};

export function describeError(error: unknown): string {
  if (error instanceof ApiError) {
    return error.code + "：" + error.message;
  }
  return error instanceof Error ? error.message : "未知错误";
}
