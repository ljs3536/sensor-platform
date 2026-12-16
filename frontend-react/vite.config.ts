import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// 개발 서버: /api는 로컬 spring-api(개발 Compose 18083)로 넘긴다. 쿠키(JSESSIONID·XSRF-TOKEN)가 같은 오리진으로 보인다.
// 운영: `npm run build` 결과 dist/를 spring-api가 같은 오리진에서 서빙한다(backend-spring/Dockerfile).
const target = process.env.SPRING_URL || "http://127.0.0.1:18083";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { "/api": { target, changeOrigin: false }, "/ws": { target, changeOrigin: false, ws: true } },
  },
  build: {
    outDir: "dist",
    sourcemap: false,
    chunkSizeWarningLimit: 900,
  },
});
