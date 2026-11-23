import { beforeEach, describe, expect, it } from "vitest";
import { useCredentials } from "../src/stores/credentials";

const credentials = useCredentials();

describe("credential forwarding", () => {
  beforeEach(() => {
    credentials.reset();
  });

  it("sends no headers when nothing is filled (bridge uses env config)", () => {
    expect(credentials.complete.value).toBe(false);
    expect(credentials.headers()).toEqual({});
  });

  it("flags partially filled credentials instead of silently forwarding", () => {
    credentials.state.baseUrl = "https://lf.example";
    expect(credentials.partial.value).toBe(true);
    expect(credentials.complete.value).toBe(false);
    expect(credentials.headers()).toEqual({});
  });

  it("sends the three required headers once complete", () => {
    credentials.state.baseUrl = " https://lf.example ";
    credentials.state.publicKey = "pk-1";
    credentials.state.secretKey = "sk-1";

    expect(credentials.complete.value).toBe(true);
    expect(credentials.headers()).toEqual({
      "X-Langfuse-Base-Url": "https://lf.example",
      "X-Langfuse-Public-Key": "pk-1",
      "X-Langfuse-Secret-Key": "sk-1",
    });
  });

  it("adds the optional project header only when provided", () => {
    credentials.state.baseUrl = "https://lf.example";
    credentials.state.publicKey = "pk-1";
    credentials.state.secretKey = "sk-1";
    credentials.state.projectId = "p-1";

    expect(credentials.headers()["X-Langfuse-Project-Id"]).toBe("p-1");
  });
});
