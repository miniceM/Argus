<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { api, describeError } from "../api/client";
import type { AgentVersionView, AgentView, CredentialView } from "../api/types";

const agents = ref<AgentView[]>([]);
const credentials = ref<CredentialView[]>([]);
const selected = ref<AgentView | null>(null);
const versions = ref<AgentVersionView[]>([]);
const detail = ref<AgentVersionView | null>(null);

const error = ref<string | null>(null);
const notice = ref<string | null>(null);
const loading = ref(false);

const agentForm = ref({ id: "", name: "", description: "" });
const savingAgent = ref(false);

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

async function createAgent() {
  savingAgent.value = true;
  error.value = null;
  notice.value = null;
  try {
    const body: { id?: string; name: string; description?: string } = {
      name: agentForm.value.name.trim(),
    };
    if (agentForm.value.id.trim() !== "") body.id = agentForm.value.id.trim();
    if (agentForm.value.description.trim() !== "") body.description = agentForm.value.description.trim();
    const created = await api.createAgent(body);
    notice.value = `已注册 Agent ${created.id}`;
    agentForm.value = { id: "", name: "", description: "" };
    await loadAgents();
    await select(created);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    savingAgent.value = false;
  }
}

async function select(agent: AgentView) {
  selected.value = agent;
  detail.value = null;
  notice.value = null;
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

onMounted(loadAgents);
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
