import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError, api, describeError } from "../src/api/client";
import { useCredentials } from "../src/stores/credentials";

const credentials = useCredentials();

function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

describe("api client", () => {
  beforeEach(() => {
    credentials.reset();
    credentials.state.baseUrl = "https://lf.example";
    credentials.state.publicKey = "pk-1";
    credentials.state.secretKey = "sk-1";
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("forwards credential headers on every request", async () => {
    const spy = vi.fn().mockResolvedValue(jsonResponse(200, { count: 0, environment: "poc", candidates: [] }));
    vi.stubGlobal("fetch", spy);

    await api.candidates("poc");

    const [, init] = spy.mock.calls[0];
    expect(init.headers["X-Langfuse-Public-Key"]).toBe("pk-1");
    expect(init.headers["X-Langfuse-Secret-Key"]).toBe("sk-1");
  });

  it("encodes query parameters", async () => {
    const spy = vi.fn().mockResolvedValue(jsonResponse(200, { count: 0, observations: [] }));
    vi.stubGlobal("fetch", spy);

    await api.observations("trace/with space");

    expect(spy.mock.calls[0][0]).toBe("/api/v1/bridge/observations?trace_id=trace%2Fwith%20space");
  });

  it("maps the bridge error envelope to a stable code", async () => {
    // 每次调用都返回新的 Response：响应体只能被读一次。
    vi.stubGlobal(
      "fetch",
      vi.fn().mockImplementation(() =>
        Promise.resolve(jsonResponse(503, { error: { code: "BRIDGE_NOT_CONFIGURED", message: "未配置" } })),
      ),
    );

    let captured: unknown;
    try {
      await api.connection();
    } catch (error) {
      captured = error;
    }

    expect(captured).toBeInstanceOf(ApiError);
    expect((captured as ApiError).code).toBe("BRIDGE_NOT_CONFIGURED");
    expect(describeError(captured)).toContain("BRIDGE_NOT_CONFIGURED");
  });
});
