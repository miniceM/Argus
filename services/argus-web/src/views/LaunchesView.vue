<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { api, describeError } from "../api/client";
import type { AgentView, EvaluatorSummary, LaunchView } from "../api/types";

const agents = ref<AgentView[]>([]);
const versions = ref<string[]>([]);
const evaluators = ref<EvaluatorSummary[]>([]);
const launches = ref<LaunchView[]>([]);
const detail = ref<LaunchView | null>(null);

const error = ref<string | null>(null);
const notice = ref<string | null>(null);
const loading = ref(false);
const saving = ref(false);

const form = ref({
  agentId: "",
  agentVersion: "",
  datasetName: "",
  datasetVersion: "",
  environment: "poc",
  selected: [] as string[],
});

const canSubmit = computed(
  () =>
    form.value.agentId !== "" &&
    form.value.agentVersion !== "" &&
    form.value.datasetName.trim() !== "",
);

async function bootstrap() {
  loading.value = true;
  error.value = null;
  try {
    agents.value = (await api.agents()).agents;
    evaluators.value = (await api.evaluators()).evaluators;
    form.value.selected = evaluators.value.filter((item) => item.default_selected).map((item) => item.id);
    launches.value = (await api.launches()).launches;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}

async function pickAgent() {
  form.value.agentVersion = "";
  versions.value = [];
  if (form.value.agentId === "") return;
  try {
    versions.value = (await api.versions(form.value.agentId)).versions.map((item) => item.version);
    const first = versions.value[0];
    if (first) form.value.agentVersion = first;
  } catch (cause) {
    error.value = describeError(cause);
  }
}

function toggle(id: string) {
  const list = form.value.selected;
  form.value.selected = list.includes(id) ? list.filter((value) => value !== id) : [...list, id];
}

async function create() {
  saving.value = true;
  error.value = null;
  notice.value = null;
  try {
    const body: Record<string, unknown> = {
      agent_id: form.value.agentId,
      agent_version: form.value.agentVersion,
      dataset_name: form.value.datasetName.trim(),
      environment: form.value.environment.trim(),
      evaluator_ids: form.value.selected,
    };
    if (form.value.datasetVersion.trim() !== "") {
      body.dataset_version = form.value.datasetVersion.trim();
    }
    const created = await api.createLaunch(body);
    notice.value = `已冻结 ${created.name}｜measurement ${created.measurement_digest.slice(0, 19)}…`;
    launches.value = (await api.launches()).launches;
    detail.value = created;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

async function open(item: LaunchView) {
  error.value = null;
  try {
    detail.value = await api.launch(item.id);
  } catch (cause) {
    error.value = describeError(cause);
  }
}

onMounted(bootstrap);
</script>

<template>
  <h1>评测任务</h1>
  <p class="subtitle">
    创建即冻结：Dataset 快照、AgentVersion、评测指标与质量策略会被固定进 Manifest。
    三个契约摘要分开记录，改阈值只动 policy，不会误报成 Agent 回归。
  </p>

  <div v-if="error" class="alert error">{{ error }}</div>
  <div v-if="notice" class="alert ok">{{ notice }}</div>

  <div class="card">
    <h2>发起评测</h2>
    <div class="grid">
      <div>
        <label for="l-agent">Agent</label>
        <select id="l-agent" v-model="form.agentId" @change="pickAgent">
          <option value="">请选择</option>
          <option v-for="agent in agents" :key="agent.id" :value="agent.id">{{ agent.id }}</option>
        </select>
      </div>
      <div>
        <label for="l-version">版本</label>
        <select id="l-version" v-model="form.agentVersion">
          <option value="">请选择</option>
          <option v-for="version in versions" :key="version" :value="version">{{ version }}</option>
        </select>
      </div>
      <div>
        <label for="l-dataset">数据集名称</label>
        <input id="l-dataset" v-model="form.datasetName" placeholder="jarvis-smoke" />
      </div>
      <div>
        <label for="l-ds-version">数据集版本（可选，ISO-8601 UTC）</label>
        <input id="l-ds-version" v-model="form.datasetVersion" placeholder="留空=当前时刻" />
      </div>
      <div>
        <label for="l-env">Environment</label>
        <input id="l-env" v-model="form.environment" placeholder="poc" />
      </div>
    </div>

    <div style="margin-top: 14px">
      <label>评测指标（默认选中四项诊断指标）</label>
      <div class="row" style="gap: 8px; margin-top: 6px">
        <label
          v-for="item in evaluators"
          :key="item.id"
          class="badge"
          :class="form.selected.includes(item.id) ? 'ok' : 'muted'"
          style="cursor: pointer"
          @click.prevent="toggle(item.id)"
        >
          {{ item.id }} · {{ item.result_type }}
        </label>
      </div>
      <p class="muted" style="margin: 8px 0 0">
        数值指标按各自冻结方向判为必要规则；文本/无序分类只作证据。
      </p>
    </div>

    <div class="row" style="margin-top: 14px">
      <div style="flex: 0">
        <button :disabled="saving || !canSubmit" @click="create">
          {{ saving ? "冻结中…" : "创建并冻结" }}
        </button>
      </div>
      <p class="muted" style="margin: 0; flex: 1">
        需要 Runner 身份可用（<code>ARGUS_BUILD_ID</code> 不能是 dev/latest）。
      </p>
    </div>
  </div>

  <div class="card">
    <h2>已冻结（{{ launches.length }}）</h2>
    <p v-if="loading" class="muted">加载中…</p>
    <p v-else-if="launches.length === 0" class="muted">还没有评测任务。</p>
    <table v-else>
      <thead>
        <tr>
          <th>名称</th>
          <th>Agent</th>
          <th>环境</th>
          <th>状态</th>
          <th>结论</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="item in launches" :key="item.id">
          <td>{{ item.name }}</td>
          <td class="mono">{{ item.agent_id }}:{{ item.agent_version }}</td>
          <td>{{ item.environment }}</td>
          <td><span class="badge ok">{{ item.status }}</span></td>
          <td><span class="badge muted">{{ item.quality_conclusion }}</span></td>
          <td><button class="ghost" @click="open(item)">查看冻结</button></td>
        </tr>
      </tbody>
    </table>
  </div>

  <div v-if="detail" class="card">
    <h2>冻结内容 · {{ detail.name }}</h2>
    <table>
      <tbody>
        <tr>
          <th>Manifest</th>
          <td class="mono">{{ detail.manifest_digest }}</td>
        </tr>
        <tr>
          <th>Measurement</th>
          <td class="mono">{{ detail.measurement_digest }}</td>
        </tr>
        <tr>
          <th>Quality Policy</th>
          <td class="mono">{{ detail.quality_policy_digest }}</td>
        </tr>
        <tr>
          <th>Aggregation</th>
          <td class="mono">{{ detail.aggregation_digest }}</td>
        </tr>
        <tr>
          <th>Dataset 快照</th>
          <td class="mono">{{ detail.snapshot_digest }}</td>
        </tr>
      </tbody>
    </table>
    <pre class="pre mono" style="margin-top: 12px">{{ JSON.stringify(detail.manifest, null, 2) }}</pre>
  </div>
</template>
