import { createRouter, createWebHistory } from "vue-router";
import AgentsView from "./views/AgentsView.vue";
import CandidatesView from "./views/CandidatesView.vue";
import CredentialsView from "./views/CredentialsView.vue";
import ConnectionView from "./views/ConnectionView.vue";
import DatasetView from "./views/DatasetView.vue";
import LaunchesView from "./views/LaunchesView.vue";
import ObservationsView from "./views/ObservationsView.vue";

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: "/", redirect: "/connection" },
    { path: "/connection", component: ConnectionView, meta: { title: "连接与凭据" } },
    { path: "/launches", component: LaunchesView, meta: { title: "评测任务" } },
    { path: "/agents", component: AgentsView, meta: { title: "Agent 与版本" } },
    { path: "/credentials", component: CredentialsView, meta: { title: "凭据" } },
    { path: "/candidates", component: CandidatesView, meta: { title: "Score 候选" } },
    { path: "/dataset", component: DatasetView, meta: { title: "数据集快照" } },
    { path: "/observations", component: ObservationsView, meta: { title: "观测摘要" } },
  ],
});
