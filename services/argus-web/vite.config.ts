import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";

// 前端只与 B 模块（Java）通信；Langfuse 访问由 B → Bridge 完成。
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: process.env.ARGUS_JAVA_URL ?? "http://127.0.0.1:8090",
        changeOrigin: true,
      },
    },
  },
  test: {
    environment: "jsdom",
    globals: true,
  },
});
