import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
import { shouldBypassProxy } from './src/endpointRoute'

/** 管理 API 与自定义业务路径均同源转发；前端页面、静态资源和 HMR 由 Vite 处理。 */
const apiTarget = process.env.LINGYE_API_TARGET || 'http://127.0.0.1:18080'

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy: {
      '^/': {
        target: apiTarget,
        bypass(req) {
          if (shouldBypassProxy(req.url ?? '/')) return req.url
        },
      },
    },
  },
  test: {
    environment: 'node',
    include: ['src/**/*.test.ts'],
  },
})
