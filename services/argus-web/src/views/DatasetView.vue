<script setup lang="ts">
import { ref } from "vue";
import { api, describeError } from "../api/client";
import type { DatasetSnapshot } from "../api/types";

const name = ref("");
const version = ref("");
const result = ref<DatasetSnapshot | null>(null);
const error = ref<string | null>(null);
const loading = ref(false);

async function load() {
  loading.value = true;
  error.value = null;
  result.value = null;
  try {
    result.value = await api.dataset(name.value.trim(), version.value);
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}

function preview(value: unknown): string {
  const text = JSON.stringify(value);
  return text.length > 160 ? text.slice(0, 160) + "…" : text;
}
</script>

<template>
  <h1>数据集快照</h1>
  <p class="subtitle">
    读取即冻结：返回的 snapshot_digest 与 Runner 口径一致（items 按 id 升序 + 排序键 + 紧凑分隔）。
    它后续会进入 Manifest 与基准比较，口径不可单方面修改。
  </p>

  <div class="card">
    <div class="row">
      <div>
        <label for="ds-name">数据集名称</label>
        <input id="ds-name" v-model="name" placeholder="ard-jarvis-test" />
      </div>
      <div>
        <label for="ds-version">版本（可选，ISO-8601 UTC）</label>
        <input id="ds-version" v-model="version" placeholder="2026-11-01T00:00:00Z" />
      </div>
      <div style="flex: 0">
        <button :disabled="loading || name.trim() === ''" @click="load">
          {{ loading ? "读取中…" : "读取快照" }}
        </button>
      </div>
    </div>
    <p class="muted" style="margin: 10px 0 0">
      版本留空表示冻结"当前时刻"；正式发布场景应显式固定时间戳。
    </p>
  </div>

  <div v-if="error" class="alert error">{{ error }}</div>

  <div v-if="result" class="card">
    <h2>{{ result.dataset_name }}</h2>
    <p class="muted mono">
      id {{ result.dataset_id }} · version {{ result.dataset_version }}
    </p>
    <p class="muted">
      digest <span class="mono">{{ result.snapshot_digest }}</span> · {{ result.items_count }} 条
    </p>

    <table>
      <thead>
        <tr>
          <th style="width: 28%">id</th>
          <th>input</th>
          <th>expected_output</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="item in result.items" :key="item.id">
          <td class="mono">{{ item.id }}</td>
          <td class="mono">{{ preview(item.input) }}</td>
          <td class="mono">{{ preview(item.expected_output) }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
