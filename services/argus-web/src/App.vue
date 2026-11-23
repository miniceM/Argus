<script setup lang="ts">
import { useCredentials } from "./stores/credentials";

const { complete, partial } = useCredentials();
</script>

<template>
  <div class="shell">
    <aside class="sidebar">
      <div class="brand">
        Argus 控制台
        <small>Java 控制面 · 桥接模式</small>
      </div>
      <RouterLink class="nav-item" to="/connection">连接与凭据</RouterLink>
      <RouterLink class="nav-item" to="/launches">评测任务</RouterLink>
      <RouterLink class="nav-item" to="/agents">Agent 与版本</RouterLink>
      <RouterLink class="nav-item" to="/credentials">凭据</RouterLink>
      <RouterLink class="nav-item" to="/candidates">Score 候选</RouterLink>
      <RouterLink class="nav-item" to="/dataset">数据集快照</RouterLink>
      <RouterLink class="nav-item" to="/observations">观测摘要</RouterLink>
      <p class="muted" style="padding: 16px 10px 0; font-size: 12px">
        <span v-if="complete" class="badge ok">凭据已就绪</span>
        <span v-else-if="partial" class="badge warn">凭据不完整</span>
        <span v-else class="badge muted">未提供凭据</span>
      </p>
    </aside>

    <main class="content">
      <RouterView />
    </main>
  </div>
</template>
