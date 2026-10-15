/// <reference types="vitest/config" />
import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url))
    }
  },
  server: {
    port: 5180,
    strictPort: true,
    proxy: {
      '/admin': {
        target: process.env.AGENT_API_TARGET || 'http://127.0.0.1:18180',
        changeOrigin: true
      },
      '/health': {
        target: process.env.AGENT_API_TARGET || 'http://127.0.0.1:18180',
        changeOrigin: true
      }
    }
  },
  test: {
    environment: 'happy-dom',
    globals: true
  }
})
