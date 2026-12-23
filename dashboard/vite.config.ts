import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  plugins: [react()],
  server: {
    // 계약 스키마와 예시를 저장소 루트의 contracts/에서 직접 읽는다.
    fs: { allow: ['..'] },
    proxy: { '/api': { target: process.env.API_PROXY_TARGET ?? 'http://localhost:8000', changeOrigin: true } },
  },
  test: { environment: 'jsdom', include: ['tests/**/*.test.{ts,tsx}'] },
})
