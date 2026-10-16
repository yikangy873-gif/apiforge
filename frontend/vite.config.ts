import { defineConfig, type Plugin } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
import { shouldBypassProxy } from './src/endpointRoute'
import { createAdminGuardMiddleware } from './src/adminProxyGuard'

/** 业务管理 API 与自定义业务路径均同源转发到灵页服务；公共 Agent 管理 API 转发到公共 Agent 服务。 */
const apiTarget = process.env.LINGYE_API_TARGET || 'http://127.0.0.1:18080'
const agentAdminTarget = process.env.AGENT_SERVICE_TARGET || 'http://127.0.0.1:18180'

function adminGuardPlugin(): Plugin {
  return {
    name: 'admin-guard-middleware',
    configureServer(server) {
      server.middlewares.use(createAdminGuardMiddleware())
    },
  }
}

export default defineConfig({
  plugins: [vue(), adminGuardPlugin()],
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy: {
      '^/admin/v1': {
        target: agentAdminTarget,
        changeOrigin: false,
      },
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
