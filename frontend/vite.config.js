import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
export default defineConfig({
  plugins: [vue()],
  server: { proxy: { '/api': 'http://127.0.0.1:17836' } },
  build: { chunkSizeWarningLimit: 720, rollupOptions: { output: { manualChunks(id) {
    if (/node_modules\/(echarts|zrender)\//.test(id)) return 'plots'
  } } } }
})
