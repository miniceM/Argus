<script setup lang="ts">
import { ref } from "vue";
import { api, describeError } from "../api/client";
import type { CandidateList } from "../api/types";

const environment = ref("poc");
const result = ref<CandidateList | null>(null);
const error = ref<string | null>(null);
const loading = ref(false);

async function load() {
  loading.value = true;
  error.value = null;
  result.value = null;
  try {
    result.value = await api.candidates(environment.value);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}
</script>

<template>
  <h1>Score 候选</h1>
  <p class="subtitle">
    只读发现：列出可被本次评测引用的托管 Score。候选不等于采纳资格，执行后仍会按 Score 来源逐字校验。
  </p>

  <div class="card">
    <div class="row">
      <div>
        <label for="env">Environment</label>
        <input id="env" v-model="environment" placeholder="poc" />
      </div>
      <div style="flex: 0">
        <button :disabled="loading || environment.trim() === ''" @click="load">
          {{ loading ? "查询中…" : "查询候选" }}
        </button>
      </div>
    </div>
  </div>

  <div v-if="error" class="alert error">{{ error }}</div>

  <div v-if="result" class="card">
    <h2>共 {{ result.count }} 条 · environment {{ result.environment }}</h2>
    <p v-if="result.count === 0" class="muted">
      没有匹配的 Rule。请确认 Rule 已启用、采样率大于 0，且 filter 同时包含
      <span class="mono">name=remote-agent-http</span> 与当前 environment。
    </p>
    <table v-else>
      <thead>
        <tr>
          <th>Score 名称</th>
          <th>类型</th>
          <th>Rule / Evaluator</th>
          <th>验证状态</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="item in result.candidates" :key="item.rule_id + item.evaluator_id">
          <td>
            <span v-if="item.score_name" class="mono">{{ item.score_name }}</span>
            <span v-else class="muted">（需人工填写）</span>
          </td>
          <td>{{ item.data_type ?? "—" }}</td>
          <td class="mono">
            {{ item.rule_id }}<br />
            <span class="muted">{{ item.evaluator_name }} · {{ item.evaluator_type }}</span>
          </td>
          <td>
            <span v-if="item.verified" class="badge ok">已验证</span>
            <span v-else class="badge warn">未产生过 Score</span>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
