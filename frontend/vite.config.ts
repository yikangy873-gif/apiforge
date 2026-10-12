import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

/** 后端没有 CORS。页面仍请求 /api，开发服务器转到契约入口。 */
const apiTarget = process.env.LINGYE_API_TARGET || 'http://127.0.0.1:18080'

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: {
      '/api': { target: apiTarget },
    },
  },
  test: {
    environment: 'node',
    include: ['src/**/*.test.ts'],
  },
})
