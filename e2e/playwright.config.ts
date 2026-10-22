import { defineConfig, devices } from '@playwright/test'

/**
 * 冒烟测试自带一套隔离环境：独立数据目录的后端 + 指向它的 Vite 前端。
 * 端口被占用时直接失败，不复用已有服务，避免误连本机 18080。
 */
const backendPort = process.env.E2E_BACKEND_PORT ?? '28080'
const frontendPort = process.env.E2E_FRONTEND_PORT ?? '25173'
export const backendUrl = `http://127.0.0.1:${backendPort}`
const frontendUrl = `http://127.0.0.1:${frontendPort}`

export default defineConfig({
  testDir: './tests',
  timeout: 120_000,
  expect: { timeout: 15_000 },
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  forbidOnly: !!process.env.CI,
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : [['list']],
  use: {
    baseURL: frontendUrl,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } }],
  webServer: [
    {
      command: 'bash ./start-backend.sh',
      url: `${backendUrl}/actuator/health`,
      env: { E2E_BACKEND_PORT: backendPort },
      timeout: 240_000,
      reuseExistingServer: false,
      gracefulShutdown: { signal: 'SIGTERM', timeout: 15_000 },
      stdout: 'pipe',
    },
    {
      command: `npx vite --host 127.0.0.1 --port ${frontendPort} --strictPort`,
      cwd: '../frontend',
      url: frontendUrl,
      env: { LINGYE_API_TARGET: backendUrl, AGENT_SERVICE_TARGET: 'http://127.0.0.1:9' },
      timeout: 60_000,
      reuseExistingServer: false,
    },
  ],
})
