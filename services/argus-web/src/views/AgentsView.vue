<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { api, describeError } from "../api/client";
import { useCredentials } from "../stores/credentials";
import type { AgentVersionView, AgentView, CredentialView } from "../api/types";

const agents = ref<AgentView[]>([]);
const credentials = ref<CredentialView[]>([]);
const selected = ref<AgentView | null>(null);
const versions = ref<AgentVersionView[]>([]);
const detail = ref<AgentVersionView | null>(null);

const error = ref<string | null>(null);
const notice = ref<string | null>(null);
const loading = ref(false);

/** Langfuse 连接的转发凭据：注册 Agent 时顺手带入，避免同一份密钥重复手输。 */
const forwarded = useCredentials();

const agentForm = ref({
  id: "",
  name: "",
  description: "",
  baseUrl: "",
  publicKey: "",
  secretKey: "",
  projectId: "",
});
const savingAgent = ref(false);

/** 换绑表单。密钥不回显，所以 pk/sk 必须重新填写；base_url/project_id 预填当前值。 */
const bindForm = ref({ baseUrl: "", publicKey: "", secretKey: "", projectId: "" });
const savingBind = ref(false);

const versionForm = ref({
  version: "",
  endpoint: "",
  environment: "poc",
  credentialId: "",
  timeout: "30",
  retries: "2",
  concurrency: "4",
  rateLimit: "600",
  mapping: '{\n  "messages": "input.messages",\n  "customer_id": "input.customer_id"\n}',
});
const savingVersion = ref(false);

const canCreateVersion = computed(
  () =>
    selected.value !== null &&
    versionForm.value.version.trim() !== "" &&
    versionForm.value.endpoint.trim() !== "",
);

async function loadAgents() {
  loading.value = true;
  error.value = null;
  try {
    agents.value = (await api.agents()).agents;
    credentials.value = (await api.credentials()).credentials;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}

/** 三项齐全才构成有效绑定；一个都没填表示"先不绑定"。 */
function langfusePayload(form: { baseUrl: string; publicKey: string; secretKey: string; projectId: string }) {
  const baseUrl = form.baseUrl.trim();
  const publicKey = form.publicKey.trim();
  const secretKey = form.secretKey.trim();
  if (baseUrl === "" && publicKey === "" && secretKey === "") {
    return null;
  }
  if (baseUrl === "" || publicKey === "" || secretKey === "") {
    throw new Error("Langfuse 地址 / Public Key / Secret Key 需要同时填写");
  }
  const payload: { base_url: string; public_key: string; secret_key: string; project_id?: string } = {
    base_url: baseUrl,
    public_key: publicKey,
    secret_key: secretKey,
  };
  if (form.projectId.trim() !== "") payload.project_id = form.projectId.trim();
  return payload;
}

async function createAgent() {
  savingAgent.value = true;
  error.value = null;
  notice.value = null;
  try {
    const body: {
      id?: string;
      name: string;
      description?: string;
      langfuse?: { base_url: string; public_key: string; secret_key: string; project_id?: string };
    } = { name: agentForm.value.name.trim() };
    if (agentForm.value.id.trim() !== "") body.id = agentForm.value.id.trim();
    if (agentForm.value.description.trim() !== "") body.description = agentForm.value.description.trim();
    const langfuse = langfusePayload(agentForm.value);
    if (langfuse) body.langfuse = langfuse;

    const created = await api.createAgent(body);
    notice.value = created.langfuse_bound
      ? `已注册 Agent ${created.id}，并绑定 Langfuse（${created.langfuse_base_url}）`
      : `已注册 Agent ${created.id}；未绑定 Langfuse，发起评测前需要先绑定`;
    agentForm.value = { id: "", name: "", description: "", baseUrl: "", publicKey: "", secretKey: "", projectId: "" };
    await loadAgents();
    await select(created);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    savingAgent.value = false;
  }
}

async function bindLangfuse() {
  if (!selected.value) return;
  savingBind.value = true;
  error.value = null;
  notice.value = null;
  try {
    const payload = langfusePayload(bindForm.value);
    if (!payload) {
      throw new Error("换绑需要重新填写 Secret Key（密钥不回显）");
    }
    const updated = await api.bindAgentLangfuse(selected.value.id, payload);
    notice.value = `已为 ${updated.id} 绑定 Langfuse（${updated.langfuse_base_url}）；只影响之后新发起的评测`;
    bindForm.value = { baseUrl: "", publicKey: "", secretKey: "", projectId: "" };
    await loadAgents();
    selected.value = agents.value.find((item) => item.id === updated.id) ?? updated;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    savingBind.value = false;
  }
}

async function unbindLangfuse() {
  if (!selected.value) return;
  savingBind.value = true;
  error.value = null;
  notice.value = null;
  try {
    const updated = await api.unbindAgentLangfuse(selected.value.id);
    notice.value = `已解绑 ${updated.id} 的 Langfuse；历史评测不受影响，但该 Agent 暂时无法发起新评测`;
    await loadAgents();
    selected.value = agents.value.find((item) => item.id === updated.id) ?? updated;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    savingBind.value = false;
  }
}

async function select(agent: AgentView) {
  selected.value = agent;
  detail.value = null;
  // 不清 notice：注册/绑定成功后紧跟着 select，清了用户就看不到结果反馈了。
  // 换绑表单预填标识；密钥不回显，必须重新输入
  bindForm.value = {
    baseUrl: agent.langfuse_base_url ?? "",
    publicKey: "",
    secretKey: "",
    projectId: agent.langfuse_project_id ?? "",
  };
  try {
    versions.value = (await api.versions(agent.id)).versions;
  } catch (cause) {
    error.value = describeError(cause);
  }
}

async function createVersion() {
  if (!selected.value) return;
  savingVersion.value = true;
  error.value = null;
  notice.value = null;
  try {
    let mapping: Record<string, string>;
    try {
      mapping = JSON.parse(versionForm.value.mapping) as Record<string, string>;
    } catch {
      throw new Error("request_mapping 不是合法 JSON");
    }

    const body: Record<string, unknown> = {
      version: versionForm.value.version.trim(),
      endpoint: versionForm.value.endpoint.trim(),
      request_mapping: mapping,
      timeout_seconds: Number(versionForm.value.timeout),
      max_retries: Number(versionForm.value.retries),
      max_concurrency: Number(versionForm.value.concurrency),
      rate_limit_per_minute: Number(versionForm.value.rateLimit),
    };
    if (versionForm.value.environment.trim() !== "") {
      body.environment = versionForm.value.environment.trim();
    }
    if (versionForm.value.credentialId !== "") {
      body.credential_id = versionForm.value.credentialId;
      body.http_auth = { scheme: "bearer" };
    }

    const created = await api.createVersion(selected.value.id, body);
    notice.value = `已冻结 ${created.agent_id}:${created.version}，spec_digest = ${created.spec_digest}`;
    versions.value = (await api.versions(selected.value.id)).versions;
    versionForm.value.version = "";
    versionForm.value.endpoint = "";
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    savingVersion.value = false;
  }
}

async function showDetail(item: AgentVersionView) {
  error.value = null;
  try {
    detail.value = await api.version(item.id);
  } catch (cause) {
    error.value = describeError(cause);
  }
}

onMounted(async () => {
  // 「连接与凭据」里已填过的凭据直接带入注册表单，省去同一份密钥重复手输
  agentForm.value.baseUrl = forwarded.state.baseUrl;
  agentForm.value.publicKey = forwarded.state.publicKey;
  agentForm.value.secretKey = forwarded.state.secretKey;
  agentForm.value.projectId = forwarded.state.projectId;
  await loadAgents();
});
</script>

<template>
  <h1>Agent 与版本</h1>
  <p class="subtitle">
    版本写入即冻结：同版本号不被覆盖，重复提交同规格会幂等返回既有记录。
    <code>spec_digest</code> 与 Python Runner 的算法逐字节一致，可直接对拍。
  </p>

  <div v-if="error" class="alert error">{{ error }}</div>
  <div v-if="notice" class="alert ok">{{ notice }}</div>

  <div class="card">
    <h2>注册 Agent</h2>
    <div class="row">
      <div>
        <label for="agent-id">ID（可选，留空由名称推导）</label>
        <input id="agent-id" v-model="agentForm.id" placeholder="jarvis" />
      </div>
      <div>
        <label for="agent-name">名称</label>
        <input id="agent-name" v-model="agentForm.name" placeholder="Jarvis 客服" />
      </div>
      <div>
        <label for="agent-desc">描述（可选）</label>
        <input id="agent-desc" v-model="agentForm.description" placeholder="AG-UI 网关" />
      </div>
      <div style="flex: 0">
        <button :disabled="savingAgent || agentForm.name.trim() === ''" @click="createAgent">
          {{ savingAgent ? "注册中…" : "注册" }}
        </button>
      </div>
    </div>

    <h3 style="margin: 18px 0 6px">Langfuse 绑定</h3>
    <p class="muted" style="margin: 0 0 10px">
      绑在 Agent 上：之后所有评测、结果同步与深链都用它，不必每轮重复填写。
      已绑定的 Agent 也可以在下方「Langfuse 绑定」卡片里换绑或解绑。
    </p>
    <div class="grid">
      <div>
        <label for="agent-lf-base">Langfuse 地址</label>
        <input id="agent-lf-base" v-model="agentForm.baseUrl" placeholder="https://cloud.langfuse.com" />
      </div>
      <div>
        <label for="agent-lf-pk">Public Key</label>
        <input id="agent-lf-pk" v-model="agentForm.publicKey" placeholder="pk-lf-…" />
      </div>
      <div>
        <label for="agent-lf-sk">Secret Key</label>
        <input id="agent-lf-sk" v-model="agentForm.secretKey" type="password" placeholder="sk-lf-…" />
      </div>
      <div>
        <label for="agent-lf-project">Project ID（可选）</label>
        <input id="agent-lf-project" v-model="agentForm.projectId" placeholder="凭据可访问多个项目时必填" />
      </div>
    </div>
  </div>

  <div class="card">
    <h2>已注册（{{ agents.length }}）</h2>
    <p v-if="loading" class="muted">加载中…</p>
    <p v-else-if="agents.length === 0" class="muted">还没有 Agent。</p>
    <table v-else>
      <thead>
        <tr>
          <th>ID</th>
          <th>名称</th>
          <th>版本数</th>
          <th>Langfuse</th>
          <th>状态</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="agent in agents" :key="agent.id">
          <td class="mono">{{ agent.id }}</td>
          <td>{{ agent.name }}</td>
          <td>{{ agent.version_count }}</td>
          <td>
            <span v-if="agent.langfuse_bound" class="badge ok" :title="agent.langfuse_base_url ?? ''">
              已绑定{{ agent.langfuse_project_id ? " · " + agent.langfuse_project_id : "" }}
            </span>
            <span v-else class="badge warn">未绑定</span>
          </td>
          <td>
            <span class="badge" :class="agent.status === 'active' ? 'ok' : 'muted'">{{ agent.status }}</span>
          </td>
          <td>
            <button class="ghost" @click="select(agent)">查看版本</button>
          </td>
        </tr>
      </tbody>
    </table>
  </div>

  <template v-if="selected">
    <div class="card">
      <h2>Langfuse 绑定 · {{ selected.id }}</h2>
      <p class="muted" style="margin-top: 0">
        当前：
        <span v-if="selected.langfuse_bound" class="badge ok">已绑定</span>
        <span v-else class="badge warn">未绑定（无法发起评测）</span>
        <span v-if="selected.langfuse_base_url" class="mono"> · {{ selected.langfuse_base_url }}</span>
        <span v-if="selected.langfuse_project_id" class="mono"> · {{ selected.langfuse_project_id }}</span>
      </p>
      <p class="muted" style="margin-top: 0">
        换绑只影响之后新发起的评测：已冻结的评测各自保存着当时的凭据快照，历史可追溯性不变。
        密钥不回显，换绑需要重新填写 Secret Key。
      </p>
      <div class="grid">
        <div>
          <label for="bind-base">Langfuse 地址</label>
          <input id="bind-base" v-model="bindForm.baseUrl" placeholder="https://cloud.langfuse.com" />
        </div>
        <div>
          <label for="bind-pk">Public Key</label>
          <input id="bind-pk" v-model="bindForm.publicKey" placeholder="pk-lf-…" />
        </div>
        <div>
          <label for="bind-sk">Secret Key</label>
          <input id="bind-sk" v-model="bindForm.secretKey" type="password" placeholder="sk-lf-…" />
        </div>
        <div>
          <label for="bind-project">Project ID（可选）</label>
          <input id="bind-project" v-model="bindForm.projectId" placeholder="凭据可访问多个项目时必填" />
        </div>
      </div>
      <div class="row" style="margin-top: 12px">
        <div style="flex: 0">
          <button :disabled="savingBind" @click="bindLangfuse">
            {{ savingBind ? "保存中…" : selected.langfuse_bound ? "换绑" : "绑定" }}
          </button>
        </div>
        <div v-if="selected.langfuse_bound" style="flex: 0">
          <button class="ghost" :disabled="savingBind" @click="unbindLangfuse">解绑</button>
        </div>
      </div>
    </div>

    <div class="card">
      <h2>注册新版本 · {{ selected.id }}</h2>
      <div class="grid">
        <div>
          <label for="ver-version">版本号</label>
          <input id="ver-version" v-model="versionForm.version" placeholder="v1.0" />
        </div>
        <div>
          <label for="ver-endpoint">Endpoint</label>
          <input id="ver-endpoint" v-model="versionForm.endpoint" placeholder="http://host:8080/invoke" />
        </div>
        <div>
          <label for="ver-env">Environment</label>
          <input id="ver-env" v-model="versionForm.environment" placeholder="poc" />
        </div>
        <div>
          <label for="ver-cred">凭据（可选）</label>
          <select id="ver-cred" v-model="versionForm.credentialId">
            <option value="">不使用凭据</option>
            <option v-for="cred in credentials" :key="cred.id" :value="cred.id">
              {{ cred.name }}（{{ cred.kind }}）
            </option>
          </select>
        </div>
      </div>

      <div class="grid" style="margin-top: 12px">
        <div>
          <label for="ver-timeout">timeout_seconds</label>
          <input id="ver-timeout" v-model="versionForm.timeout" />
        </div>
        <div>
          <label for="ver-retries">max_retries</label>
          <input id="ver-retries" v-model="versionForm.retries" />
        </div>
        <div>
          <label for="ver-concurrency">max_concurrency</label>
          <input id="ver-concurrency" v-model="versionForm.concurrency" />
        </div>
        <div>
          <label for="ver-rate">rate_limit_per_minute</label>
          <input id="ver-rate" v-model="versionForm.rateLimit" />
        </div>
      </div>

      <div style="margin-top: 12px">
        <label for="ver-mapping">request_mapping（JSON，值必须是字符串）</label>
        <textarea id="ver-mapping" v-model="versionForm.mapping" rows="5"></textarea>
      </div>

      <div class="row" style="margin-top: 14px">
        <div style="flex: 0">
          <button :disabled="savingVersion || !canCreateVersion" @click="createVersion">
            {{ savingVersion ? "冻结中…" : "注册并冻结" }}
          </button>
        </div>
        <p class="muted" style="margin: 0; flex: 1">
          绑定凭据但未声明 environment 时，服务端按 production 冻结（与 Python 一致）。
        </p>
      </div>
    </div>

    <div class="card">
      <h2>版本列表（{{ versions.length }}）</h2>
      <p v-if="versions.length === 0" class="muted">该 Agent 还没有版本。</p>
      <table v-else>
        <thead>
          <tr>
            <th>版本</th>
            <th>Endpoint</th>
            <th>环境</th>
            <th>spec_digest</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in versions" :key="item.id">
            <td class="mono">{{ item.version }}</td>
            <td class="mono">{{ item.endpoint }}</td>
            <td>{{ item.environment ?? "—" }}</td>
            <td class="mono">{{ item.spec_digest.slice(0, 12) }}…</td>
            <td>
              <button class="ghost" @click="showDetail(item)">查看规格</button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="detail" class="card">
      <h2>冻结规格 · {{ detail.agent_id }}:{{ detail.version }}</h2>
      <p class="muted">
        spec_digest = <span class="mono">{{ detail.spec_digest }}</span>
      </p>
      <pre class="pre mono">{{ JSON.stringify(detail.spec, null, 2) }}</pre>
    </div>
  </template>
</template>
