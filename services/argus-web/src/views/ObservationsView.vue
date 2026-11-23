<script setup lang="ts">
import { ref } from "vue";
import { api, describeError } from "../api/client";
import type { ObservationList } from "../api/types";

const traceId = ref("");
const result = ref<ObservationList | null>(null);
const error = ref<string | null>(null);
const loading = ref(false);

async function load() {
  loading.value = true;
  error.value = null;
  result.value = null;
  try {
    result.value = await api.observations(traceId.value.trim());
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}
</script>

<template>
  <h1>观测摘要</h1>
  <p class="subtitle">
    排查"Rule 为什么没命中"的第一站：确认 observation 的名称是
    <span class="mono">remote-agent-http</span>、类型是 TOOL、environment 与评测一致。
    此处不返回 input/output。
  </p>

  <div class="card">
    <div class="row">
      <div>
        <label for="trace">Trace ID</label>
        <input id="trace" v-model="traceId" placeholder="trace id" />
      </div>
      <div style="flex: 0">
        <button :disabled="loading || traceId.trim() === ''" @click="load">
          {{ loading ? "读取中…" : "读取观测" }}
        </button>
      </div>
    </div>
  </div>

  <div v-if="error" class="alert error">{{ error }}</div>

  <div v-if="result" class="card">
    <h2>共 {{ result.count }} 条</h2>
    <p v-if="result.count === 0" class="muted">该 trace 下没有观测，或 trace 不存在。</p>
    <table v-else>
      <thead>
        <tr>
          <th>名称</th>
          <th>类型</th>
          <th>observation id</th>
          <th>environment</th>
          <th>开始时间</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in result.observations" :key="row.observation_id">
          <td>
            <span :class="row.name === 'remote-agent-http' ? 'badge ok' : ''">{{ row.name ?? "—" }}</span>
          </td>
          <td>{{ row.type ?? "—" }}</td>
          <td class="mono">{{ row.observation_id }}</td>
          <td>{{ row.environment ?? "—" }}</td>
          <td class="mono">{{ row.start_time ?? "—" }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
