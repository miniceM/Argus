<script setup lang="ts">
import { onMounted, ref } from "vue";
import { api, describeError } from "../api/client";
import type { BridgeHealth, ConnectionView, JavaHealth } from "../api/types";
import { useCredentials } from "../stores/credentials";

const { state, complete, partial, reset } = useCredentials();

const javaHealth = ref<JavaHealth | null>(null);
const bridgeHealth = ref<BridgeHealth | null>(null);
const healthError = ref<string | null>(null);

const connection = ref<ConnectionView | null>(null);
const connectionError = ref<string | null>(null);
const checking = ref(false);

async function loadHealth() {
  healthError.value = null;
  try {
    javaHealth.value = await api.health();
    bridgeHealth.value = await api.upstreamHealth();
  } catch (error) {
    healthError.value = describeError(error);
  }
}

async function testConnection() {
  checking.value = true;
  connection.value = null;
  connectionError.value = null;
  try {
    connection.value = await api.connection();
  } catch (error) {
    connectionError.value = describeError(error);
  } finally {
    checking.value = false;
  }
}

onMounted(loadHealth);
</script>

<template>
  <h1>连接与凭据</h1>
  <p class="subtitle">
    这里填写的 pk/sk 只存在于当前页面内存，随请求转发给 Bridge；Bridge 不持久化、不回显。
    留空则使用 Bridge 自身的环境配置。
  </p>

  <div v-if="healthError" class="alert error">链路不可达：{{ healthError }}</div>
  <div v-else class="card">
    <h2>链路状态</h2>
    <p class="muted">
      Java 模块：
      <span v-if="javaHealth" class="badge ok">{{ javaHealth.module }} · {{ javaHealth.status }}</span>
      <span v-else class="badge muted">检测中…</span>
    </p>
    <p class="muted">
      Bridge：
      <template v-if="bridgeHealth">
        <span class="badge ok">{{ bridgeHealth.bridge_version }}</span>
        <span v-if="bridgeHealth.configured" class="badge ok">环境凭据已配置</span>
        <span v-else class="badge warn">环境凭据未配置（需在本页填写）</span>
      </template>
      <span v-else class="badge muted">检测中…</span>
    </p>
  </div>

  <div class="card">
    <h2>Langfuse 连接</h2>
    <div class="grid" style="margin-bottom: 12px">
      <div>
        <label for="base-url">Base URL（纯 origin）</label>
        <input id="base-url" v-model="state.baseUrl" placeholder="https://cloud.langfuse.com" />
      </div>
      <div>
        <label for="project-id">Project ID（可选）</label>
        <input id="project-id" v-model="state.projectId" placeholder="p-xxxxxxxx" />
      </div>
      <div>
        <label for="public-key">Public Key</label>
        <input id="public-key" v-model="state.publicKey" autocomplete="off" placeholder="pk-lf-..." />
      </div>
      <div>
        <label for="secret-key">Secret Key</label>
        <input id="secret-key" v-model="state.secretKey" type="password" autocomplete="off" placeholder="sk-lf-..." />
      </div>
    </div>

    <div class="row">
      <button :disabled="!complete || checking" @click="testConnection">
        {{ checking ? "验证中…" : "测试连接" }}
      </button>
      <button class="ghost" @click="reset">清空</button>
      <span v-if="partial" class="badge warn">三项必填（Base URL / Public / Secret）</span>
    </div>

    <div v-if="connectionError" class="alert error" style="margin-top: 12px">{{ connectionError }}</div>
    <div v-else-if="connection" class="alert info" style="margin-top: 12px">
      连接成功 · project <span class="mono">{{ connection.project_id }}</span> · {{ connection.base_url }}
    </div>
  </div>
</template>
