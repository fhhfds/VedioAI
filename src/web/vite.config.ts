import { Agent } from 'node:http'
import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Reuse upstream sockets; connection-per-request hit Windows loopback ETIMEDOUT during large uploads.
const backendAgent = new Agent({ keepAlive: true, maxSockets: 64 })

// https://vite.dev/config/
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:9090',
        agent: backendAgent,
      },
    },
  },
})
