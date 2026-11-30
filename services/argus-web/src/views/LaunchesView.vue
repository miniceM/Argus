<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { api, describeError } from "../api/client";
import type {
  AgentView,
  BaselineView,
  ComparisonResult,
  EvaluatorSummary,
  ExecutionStatus,
  LaunchView,
} from "../api/types";

const agents = ref<AgentView[]>([]);
const versions = ref<string[]>([]);
const evaluators = ref<EvaluatorSummary[]>([]);
const launches = ref<LaunchView[]>([]);
const detail = ref<LaunchView | null>(null);

const execution = ref<ExecutionStatus | null>(null);
let pollTimer: number | null = null;

// 横向对比：勾选 2–5 个任务，后端先校验可比性再比数值
const selected = ref<string[]>([]);
const comparison = ref<ComparisonResult | null>(null);
const comparing = ref(false);

// 固化基线：Agent + 环境只保留一条，便于多轮对比有稳定参照
const baselineLaunchIds = ref<string[]>([]);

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

/**
 * 选中的 Agent 是否已绑定 Langfuse。
 *
 * Langfuse 绑定在 Agent 上（注册时绑定），评测直接复用；未绑定时后端会拒绝，
 * 前端提前拦下来，省的填完表单才报错。
 */
const selectedAgent = computed(() => agents.value.find((item) => item.id === form.value.agentId) ?? null);
const agentUnbound = computed(() => selectedAgent.value !== null && !selectedAgent.value.langfuse_bound);

const canSubmit = computed(
  () =>
    form.value.agentId !== "" &&
    form.value.agentVersion !== "" &&
    form.value.datasetName.trim() !== "" &&
    !agentUnbound.value,
);

async function bootstrap() {
  loading.value = true;
  error.value = null;
  try {
    agents.value = (await api.agents()).agents;
    evaluators.value = (await api.evaluators()).evaluators;
    form.value.selected = evaluators.value.filter((item) => item.default_selected).map((item) => item.id);
    launches.value = (await api.launches()).launches;
    await loadBaselines();
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}

async function loadBaselines() {
  try {
    const result = await api.baselines(form.value.environment || "poc");
    baselineLaunchIds.value = result.baselines.map((row: BaselineView) => row.launch_id);
  } catch {
    // 基线读不到不影响主流程：对比仍可显式指定基线
    baselineLaunchIds.value = [];
  }
}

function isBaseline(id: string): boolean {
  return baselineLaunchIds.value.includes(id);
}

async function markBaseline(item: LaunchView) {
  error.value = null;
  notice.value = null;
  try {
    await api.setBaseline(item.agent_id, item.environment, item.id);
    await loadBaselines();
    notice.value = `已把 ${item.name} 设为 ${item.agent_id} / ${item.environment} 的基线`;
  } catch (cause) {
    error.value = describeError(cause);
  }
}

async function unmarkBaseline(item: LaunchView) {
  error.value = null;
  try {
    await api.clearBaseline(item.agent_id, item.environment);
    await loadBaselines();
    notice.value = "已取消基线";
  } catch (cause) {
    error.value = describeError(cause);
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
  stopPolling();
  execution.value = null;
  try {
    detail.value = await api.launch(item.id);
    await refreshExecution(item.id);
  } catch (cause) {
    error.value = describeError(cause);
  }
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

async function refreshExecution(id: string) {
  execution.value = await api.execution(id);
  if (["QUEUED", "RUNNING", "CANCELLING"].includes(execution.value.status) && pollTimer === null) {
    pollTimer = window.setInterval(() => {
      void refreshExecution(id).catch(() => stopPolling());
    }, 800);
  }
  if (!["QUEUED", "RUNNING", "CANCELLING"].includes(execution.value.status)) {
    stopPolling();
  }
}

async function run() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  try {
    await api.executeLaunch(detail.value.id);
    notice.value = "已开始执行，正在轮询状态…";
    await refreshExecution(detail.value.id);
    launches.value = (await api.launches()).launches;
  } catch (cause) {
    error.value = describeError(cause);
  }
}

async function cancel() {
  if (!detail.value) return;
  error.value = null;
  try {
    await api.cancelLaunch(detail.value.id);
    await refreshExecution(detail.value.id);
    launches.value = (await api.launches()).launches;
  } catch (cause) {
    error.value = describeError(cause);
  }
}

/**
 * 只重跑失败项：成功条目与它们的评分保留，不重调 Agent。
 * 后端在一个事务里完成"终态 → QUEUED、清旧评分、失败项重置"。
 */
async function retryFailed() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  saving.value = true;
  try {
    await api.retryFailedLaunch(detail.value.id);
    notice.value = "已重新入队失败项，正在轮询状态…";
    await refreshExecution(detail.value.id);
    launches.value = (await api.launches()).launches;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

/**
 * 恢复被取消的一轮：只补跑没跑完的条目，成功条目与评分保留。
 * 冻结后直接取消（没有任何条目）时后端会回到 FROZEN，提示重新执行。
 */
async function resumeLaunch() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  saving.value = true;
  try {
    const result = await api.resumeLaunch(detail.value.id);
    notice.value =
      result.status === "FROZEN"
        ? "该轮没有执行条目，已恢复到可执行状态，请重新点「执行」"
        : "已重新入队被取消的条目，正在轮询状态…";
    await refreshExecution(detail.value.id);
    launches.value = (await api.launches()).launches;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

/**
 * 只重评不重调：复用已落库的输出重算评分与结论，不调用 Agent。
 * 评测器/策略口径修正后用，避免重调导致"不再是同一次执行"。
 */
async function reevaluate() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  saving.value = true;
  try {
    const result = await api.reevaluateLaunch(detail.value.id);
    notice.value =
      `已重评 ${String(result.evaluated_items ?? 0)} 条（共 ${String(result.evaluations ?? 0)} 个评分），未调用 Agent`;
    await refreshExecution(detail.value.id);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

/**
 * 发布门禁：fail-closed。候选轮必须有基线且可比、结论 pass、无回归、无新增 unknown，
 * 否则一律拦截并把理由全部列出（不是只给第一条）。
 */
async function runReleaseGate() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  saving.value = true;
  try {
    const gate = await api.releaseGate(detail.value.id);
    const reasons = Array.isArray(gate.reasons) ? (gate.reasons as string[]).join("；") : "";
    notice.value =
      gate.decision === "PASSED"
        ? "发布门禁：通过（与基线可比、结论 pass、无回归）"
        : `发布门禁：拦截 —— ${reasons || "原因未返回"}`;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

/**
 * 手动同步到 Langfuse：自动同步失败（Bridge 不可用、凭据临时失效）后的补救入口。
 * 同一轮重复同步是覆盖而不是新增，所以可以放心重试。
 */
async function syncLangfuse() {
  if (!detail.value) return;
  error.value = null;
  notice.value = null;
  saving.value = true;
  try {
    const result = await api.syncLaunchToLangfuse(detail.value.id, true);
    const mode = String(result.experiment_sync ?? result.sync_mode ?? "SYNCED");
    const scores = Number(result.scores_written ?? 0);
    notice.value =
      mode === "SYNCED" || mode === "EXPERIMENT"
        ? `已同步到 Langfuse：${String(result.traces ?? 0)} 条 trace、${scores} 条分数（摄入需数秒，稍后点链接即可看到）`
        : `已写入 trace，但当前 Langfuse 无法给出实验详情（${mode}）`;
    await refreshExecution(detail.value.id);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

function experimentLinkLabel(): string {
  const lf = execution.value?.langfuse;
  if (!lf) return "";
  if (lf.is_baseline) return "在 Langfuse 看本轮（它就是基线）↗";
  return lf.baseline_experiment_id ? "在 Langfuse 看与基线的对比 ↗" : "在 Langfuse 看本轮实验 ↗";
}

function experimentHint(): string {
  const lf = execution.value?.langfuse;
  if (!lf) return "";
  if (lf.experiment_url) {
    if (lf.is_baseline) {
      return "本轮就是固化基线，只显示自己；看对比请从其他轮点开（会自动带上本轮作基线）。";
    }
    return lf.baseline_experiment_id
      ? "已带上基线，打开即为对比视图；Langfuse 摄入有数秒延迟。"
      : "还没有基线实验可带（基线轮未同步），打开只显示本轮。";
  }
  return "尚未同步到 Langfuse，可点「同步到 Langfuse」。";
}

function toggleCompare(id: string) {
  const list = selected.value;
  selected.value = list.includes(id) ? list.filter((value) => value !== id) : [...list, id];
}

async function compareSelected() {
  comparing.value = true;
  error.value = null;
  try {
    comparison.value = await api.compareLaunches({ launch_ids: [...selected.value] });
  } catch (cause) {
    comparison.value = null;
    error.value = describeError(cause);
  } finally {
    comparing.value = false;
  }
}

function conclusionClass(conclusion: string): string {
  if (conclusion === "pass") return "ok";
  if (conclusion === "fail") return "warn";
  return "muted";
}

function baselineName(): string {
  const baseline = comparison.value?.launches.find(
    (item) => item.launch_id === comparison.value?.baseline_launch_id,
  );
  return baseline ? `${baseline.name}（${baseline.agent_version}）` : "—";
}

onUnmounted(stopPolling);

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
      <p v-if="agentUnbound" class="muted" style="margin: 0; flex: 1; color: #b45309">
        该 Agent 还没绑定 Langfuse，先去「Agent 与版本」里绑定后才能发起评测。
      </p>
      <p v-else class="muted" style="margin: 0; flex: 1">
        需要 Runner 身份可用（<code>ARGUS_BUILD_ID</code> 不能是 dev/latest）。
      </p>
    </div>
  </div>

  <div class="card">
    <h2>已冻结（{{ launches.length }}）</h2>
    <p v-if="loading" class="muted">加载中…</p>
    <p v-else-if="launches.length === 0" class="muted">还没有评测任务。</p>
    <template v-else>
      <div class="row" style="align-items: center; margin-bottom: 8px">
        <button :disabled="selected.length < 2 || selected.length > 5 || comparing" @click="compareSelected">
          {{ comparing ? "对比中…" : `对比选中（${selected.length}）` }}
        </button>
        <p class="muted" style="margin: 0; flex: 1">
          勾选 2–5 个同一 Agent 的任务；数据集快照、环境、指标集合不同会被拒绝——不可比的数字不并排展示。
        </p>
      </div>
      <table>
        <thead>
          <tr>
            <th style="width: 36px"></th>
            <th>名称</th>
            <th>Agent</th>
            <th>环境</th>
            <th>状态</th>
            <th>结论</th>
            <th>基线</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in launches" :key="item.id">
            <td>
              <input
                type="checkbox"
                :checked="selected.includes(item.id)"
                :aria-label="`选择 ${item.name}`"
                @change="toggleCompare(item.id)"
              />
            </td>
            <td>{{ item.name }}</td>
            <td class="mono">{{ item.agent_id }}:{{ item.agent_version }}</td>
            <td>{{ item.environment }}</td>
            <td><span class="badge ok">{{ item.status }}</span></td>
            <td><span class="badge muted">{{ item.quality_conclusion }}</span></td>
            <td>
              <span v-if="isBaseline(item.id)" class="badge ok" style="margin-right: 4px">基线</span>
              <button
                v-if="isBaseline(item.id)"
                class="ghost"
                @click="unmarkBaseline(item)"
              >取消基线</button>
              <button v-else class="ghost" @click="markBaseline(item)">设为基线</button>
            </td>
            <td><button class="ghost" @click="open(item)">查看冻结</button></td>
          </tr>
        </tbody>
      </table>
    </template>
  </div>

  <div v-if="comparison" class="card">
    <div class="row" style="align-items: center; margin-bottom: 6px">
      <h2 style="margin: 0; flex: 1">
        横向对比 · {{ comparison.agent_id }} · {{ comparison.dataset_name }}
      </h2>
      <span class="badge muted">环境 {{ comparison.environment }}</span>
    </div>
    <p class="muted" style="margin-top: 0">
      基线 {{ baselineName() }}
      <span v-if="comparison.baseline_source === 'stored'">（固化基线）</span>
      <span v-if="comparison.baseline_note">· {{ comparison.baseline_note }}</span>
      · 快照 {{ comparison.snapshot_digest.slice(0, 12) }}… ·
      回归 {{ comparison.summary.regressed.length }} 条 · 改善 {{ comparison.summary.improved.length }} 条 ·
      新增证据不足 {{ comparison.summary.newly_unknown.length }} 条
    </p>
    <p class="muted" style="margin-top: 0">
      每轮的 Langfuse 实验（点开即与该轮基线对比）：
      <template v-for="launch in comparison.launches" :key="launch.launch_id">
        <span v-if="launch.experiment_url">
          · <a :href="launch.experiment_url" target="_blank" rel="noreferrer">{{ launch.agent_version }} ↗</a>
        </span>
        <span v-else>· {{ launch.agent_version }}（未同步）</span>
      </template>
      <span v-if="comparison.langfuse_project_url">
        · <a :href="comparison.langfuse_project_url" target="_blank" rel="noreferrer">
          在 Langfuse 里多选对比
        </a>
        <span class="muted">（三方以上需在实验列表勾选）</span>
      </span>
    </p>
    <p v-if="comparison.launches.every((launch) => !launch.experiment_url)" class="muted">
      Langfuse 对比详情：{{
        comparison.launches.some((launch) => launch.experiment_sync === "TRACES_ONLY")
          ? "当前 Langfuse 已移除 dataset run 接口（v4），trace 已同步但没有详情页可跳。"
          : "尚未同步到 Langfuse，可在评测详情里触发同步。"
      }}
    </p>
    <table>
      <thead>
        <tr>
          <th>用例</th>
          <th v-for="launch in comparison.launches" :key="launch.launch_id">
            {{ launch.agent_version }}
            <span class="muted" style="font-weight: normal">
              · {{ launch.pass }}P/{{ launch.fail }}F/{{ launch.unknown }}U · {{ launch.quality_conclusion }}
            </span>
          </th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in comparison.items" :key="row.dataset_item_id">
          <td class="mono">{{ row.dataset_item_id }}</td>
          <td v-for="cell in row.cells" :key="cell.launch_id">
            <span class="badge" :class="conclusionClass(cell.conclusion)">{{ cell.conclusion }}</span>
            <span
              v-if="cell.delta !== 'baseline' && cell.delta !== 'same'"
              class="muted"
              style="margin-left: 4px"
            >
              {{ cell.delta === "regressed" ? "↓ 回归" : cell.delta === "improved" ? "↑ 改善" : "? 不可判" }}
            </span>
          </td>
        </tr>
      </tbody>
    </table>
  </div>

  <div v-if="detail" class="card">
    <div class="row" style="align-items: center; margin-bottom: 8px">
      <h2 style="margin: 0; flex: 1">冻结内容 · {{ detail.name }}</h2>
      <div style="flex: 0">
        <button v-if="execution === null || execution.status === 'FROZEN'" @click="run">
          执行
        </button>
        <button
          v-if="execution && ['QUEUED', 'RUNNING', 'CANCELLING'].includes(execution.status)"
          class="ghost"
          @click="cancel"
        >
          取消
        </button>
        <button
          v-if="execution && execution.status === 'CANCELLED'"
          :disabled="saving"
          @click="resumeLaunch"
        >
          继续执行
        </button>
        <button
          v-if="execution && execution.failed > 0 && ['COMPLETED', 'FAILED', 'PARTIAL_FAILED'].includes(execution.status)"
          :disabled="saving"
          @click="retryFailed"
        >
          重跑失败项（{{ execution.failed }}）
        </button>
        <button
          v-if="execution && execution.succeeded > 0
            && ['COMPLETED', 'PARTIAL_FAILED'].includes(execution.status)"
          class="ghost"
          :disabled="saving"
          @click="reevaluate"
        >
          重评（不重调）
        </button>
        <button
          v-if="execution && ['COMPLETED', 'PARTIAL_FAILED', 'FAILED'].includes(execution.status)"
          class="ghost"
          :disabled="saving"
          @click="runReleaseGate"
        >
          发布门禁
        </button>
        <button
          v-if="execution && ['COMPLETED', 'FAILED', 'PARTIAL_FAILED'].includes(execution.status)
            && execution.langfuse && !execution.langfuse.experiment_url"
          class="ghost"
          :disabled="saving"
          @click="syncLangfuse"
        >
          同步到 Langfuse
        </button>
      </div>
    </div>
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
    <div v-if="execution" style="margin-top: 16px">
      <h2>
        执行状态 · <span class="badge" :class="execution.status === 'COMPLETED' ? 'ok' : 'warn'">{{ execution.status }}</span>
        · 质量结论
        <span
          class="badge"
          :class="
            execution.quality_conclusion === 'pass'
              ? 'ok'
              : execution.quality_conclusion === 'fail'
                ? 'warn'
                : 'muted'
          "
        >{{ execution.quality_conclusion }}</span>
      </h2>
      <p class="muted" style="margin-top: 0">
        成功 {{ execution.succeeded }} / 失败 {{ execution.failed }} / 取消 {{ execution.cancelled }}
        · 评分 {{ execution.evaluation_count }} 条
        · 「失败」含超时；重试只增 Attempt，不增样本。
      </p>
      <p v-if="execution.quality_decision && execution.quality_decision.unknown_reasons.length" class="muted">
        证据不足：{{ execution.quality_decision.unknown_reasons.join("；") }}
      </p>
      <p v-if="execution.langfuse" class="muted">
        Langfuse：
        <a :href="execution.langfuse.project_url" target="_blank" rel="noreferrer">项目</a>
        <span v-if="execution.langfuse.dataset_url">
          · <a :href="execution.langfuse.dataset_url" target="_blank" rel="noreferrer">本轮数据集</a>
        </span>
        <span v-if="execution.langfuse.experiment_url">
          · <a :href="execution.langfuse.experiment_url" target="_blank" rel="noreferrer">
            {{ experimentLinkLabel() }}
          </a>
        </span>
        <span class="muted">
          （{{ execution.langfuse.experiment_note ?? experimentHint() }}）
        </span>
      </p>
      <table>
        <thead>
          <tr>
            <th>用例</th>
            <th>状态</th>
            <th>尝试</th>
            <th>耗时</th>
            <th>trace</th>
            <th>评分</th>
            <th>错误</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in execution.items" :key="item.dataset_item_id">
            <td class="mono">{{ item.dataset_item_id }}</td>
            <td>
              <span class="badge" :class="item.status === 'succeeded' ? 'ok' : 'warn'">{{ item.status }}</span>
            </td>
            <td>{{ item.attempts }}</td>
            <td>{{ item.duration_ms ?? "—" }} ms</td>
            <td class="mono">
              <a v-if="item.trace_url" :href="item.trace_url" target="_blank" rel="noreferrer">
                {{ item.trace_id ? item.trace_id.slice(0, 12) + "…" : "trace" }} ↗
              </a>
              <span v-else>{{ item.trace_id ? item.trace_id.slice(0, 12) + "…" : "—" }}</span>
            </td>
            <td>
              <span v-for="score in item.evaluations ?? []" :key="score.evaluator_id" class="badge muted"
                    style="margin-right: 4px">
                {{ score.evaluator_id }}={{ score.value }}
              </span>
              <span v-if="!(item.evaluations ?? []).length" class="muted">—</span>
            </td>
            <td class="muted">{{ item.error_code ?? "—" }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <pre class="pre mono" style="margin-top: 12px">{{ JSON.stringify(detail.manifest, null, 2) }}</pre>
  </div>
</template>
