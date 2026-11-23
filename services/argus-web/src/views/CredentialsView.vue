<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { api, describeError } from "../api/client";
import type { CredentialView } from "../api/types";

const items = ref<CredentialView[]>([]);
const loading = ref(false);
const error = ref<string | null>(null);
const notice = ref<string | null>(null);

const form = ref({
  name: "",
  kind: "bearer_token",
  token: "",
  key: "",
  username: "",
  password: "",
});
const saving = ref(false);

const canSubmit = computed(() => {
  if (form.value.name.trim() === "") return false;
  if (form.value.kind === "bearer_token") return form.value.token.trim() !== "";
  if (form.value.kind === "api_key") return form.value.key.trim() !== "";
  return form.value.username.trim() !== "" && form.value.password !== "";
});

async function load() {
  loading.value = true;
  error.value = null;
  try {
    items.value = (await api.credentials()).credentials;
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    loading.value = false;
  }
}

function secretPayload(): Record<string, string> {
  if (form.value.kind === "bearer_token") return { token: form.value.token };
  if (form.value.kind === "api_key") return { key: form.value.key };
  return { username: form.value.username, password: form.value.password };
}

async function create() {
  saving.value = true;
  error.value = null;
  notice.value = null;
  try {
    const created = await api.createCredential({
      name: form.value.name.trim(),
      kind: form.value.kind,
      secret: secretPayload(),
    });
    notice.value = `已保存 ${created.name}（${created.hint ?? "已加密"}），明文不会再次显示`;
    form.value = { name: "", kind: "bearer_token", token: "", key: "", username: "", password: "" };
    await load();
  } catch (cause) {
    error.value = describeError(cause);
  } finally {
    saving.value = false;
  }
}

async function remove(item: CredentialView) {
  error.value = null;
  notice.value = null;
  try {
    await api.deleteCredential(item.id);
    await load();
  } catch (cause) {
    error.value = describeError(cause);
  }
}

onMounted(load);
</script>

<template>
  <h1>凭据</h1>
  <p class="subtitle">
    凭据以 AES-256-GCM 信封存储，接口只进不出：创建后不回显明文，列表也没有密文。
    AgentVersion 只引用 <code>credential_id</code>，真正的内容在出站调用前于服务端解封。
  </p>

  <div class="card">
    <h2>新增凭据</h2>
    <div class="row">
      <div>
        <label for="cred-name">名称</label>
        <input id="cred-name" v-model="form.name" placeholder="jarvis-prod-token" />
      </div>
      <div>
        <label for="cred-kind">类型</label>
        <select id="cred-kind" v-model="form.kind">
          <option value="bearer_token">bearer_token</option>
          <option value="api_key">api_key</option>
          <option value="basic_auth">basic_auth</option>
        </select>
      </div>
    </div>

    <div v-if="form.kind === 'bearer_token'" class="row" style="margin-top: 12px">
      <div>
        <label for="cred-token">Token</label>
        <input id="cred-token" v-model="form.token" type="password" placeholder="sk-..." />
      </div>
    </div>
    <div v-else-if="form.kind === 'api_key'" class="row" style="margin-top: 12px">
      <div>
        <label for="cred-key">API Key</label>
        <input id="cred-key" v-model="form.key" type="password" placeholder="key-..." />
      </div>
    </div>
    <div v-else class="row" style="margin-top: 12px">
      <div>
        <label for="cred-user">用户名</label>
        <input id="cred-user" v-model="form.username" autocomplete="off" />
      </div>
      <div>
        <label for="cred-pass">密码</label>
        <input id="cred-pass" v-model="form.password" type="password" autocomplete="new-password" />
      </div>
    </div>

    <div class="row" style="margin-top: 14px">
      <div style="flex: 0">
        <button :disabled="saving || !canSubmit" @click="create">
          {{ saving ? "保存中…" : "保存凭据" }}
        </button>
      </div>
      <p class="muted" style="margin: 0; flex: 1">
        密钥由服务端 <code>ARGUS_CREDENTIAL_KEY</code> 管理；页面不落 localStorage。
      </p>
    </div>
  </div>

  <div v-if="error" class="alert error">{{ error }}</div>
  <div v-if="notice" class="alert ok">{{ notice }}</div>

  <div class="card">
    <h2>已有凭据（{{ items.length }}）</h2>
    <p v-if="loading" class="muted">加载中…</p>
    <p v-else-if="items.length === 0" class="muted">还没有凭据。</p>
    <table v-else>
      <thead>
        <tr>
          <th>名称</th>
          <th>类型</th>
          <th>提示</th>
          <th>状态</th>
          <th>创建时间</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="item in items" :key="item.id">
          <td>{{ item.name }}</td>
          <td class="mono">{{ item.kind }}</td>
          <td class="mono">{{ item.hint ?? "—" }}</td>
          <td>
            <span class="badge ok">{{ item.status }}</span>
          </td>
          <td class="muted">{{ new Date(item.created_at).toLocaleString() }}</td>
          <td>
            <button class="ghost" @click="remove(item)">删除</button>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
