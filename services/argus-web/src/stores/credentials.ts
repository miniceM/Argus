import { computed, reactive } from "vue";

/**
 * Langfuse 连接的"转发模式"凭据。
 *
 * 只放在内存中，不写 localStorage / sessionStorage：这些是 pk/sk，
 * 刷新页面即失效是刻意设计，避免浏览器持久化密钥。
 * 正式形态由 B 模块的凭据库提供，此处仅为桥接期的手工输入。
 */
export interface CredentialsState {
  baseUrl: string;
  publicKey: string;
  secretKey: string;
  projectId: string;
}

const state = reactive<CredentialsState>({
  baseUrl: "",
  publicKey: "",
  secretKey: "",
  projectId: "",
});

export function useCredentials() {
  const filled = computed(
    () => [state.baseUrl, state.publicKey, state.secretKey].filter((value) => value.trim() !== "").length,
  );
  const complete = computed(() => filled.value === 3);
  const partial = computed(() => filled.value > 0 && filled.value < 3);

  function headers(): Record<string, string> {
    if (!complete.value) {
      return {};
    }
    const result: Record<string, string> = {
      "X-Langfuse-Base-Url": state.baseUrl.trim(),
      "X-Langfuse-Public-Key": state.publicKey.trim(),
      "X-Langfuse-Secret-Key": state.secretKey.trim(),
    };
    if (state.projectId.trim() !== "") {
      result["X-Langfuse-Project-Id"] = state.projectId.trim();
    }
    return result;
  }

  function reset() {
    state.baseUrl = "";
    state.publicKey = "";
    state.secretKey = "";
    state.projectId = "";
  }

  return { state, filled, complete, partial, headers, reset };
}
