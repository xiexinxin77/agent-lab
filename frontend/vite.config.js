import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  build: {
    rollupOptions: { output: { manualChunks: { echarts: ['echarts/core', 'echarts/charts', 'echarts/components', 'echarts/renderers', 'echarts/features'] } } },
    chunkSizeWarningLimit: 800
  },
  server: {
    port: 5173,
    // 开发时把 /api 转发到 Spring Boot 后端
    proxy: { '/api': 'http://localhost:18080' }
  }
})
