import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 开发服务器只做两件事：跑 Vue，以及把 /api 转发给本机 kb-java。
//
// 为什么要有这个代理：前端代码里统一写相对路径 /api/**，
// 这样开发期走 Vite 代理、生产期走 nginx 反代，前端代码一个字都不用改。
// 如果写成 http://127.0.0.1:8081/api/**，就会撞上浏览器的跨域限制，
// 还得让后端去配 CORS —— 而生产环境根本不需要 CORS（同源）。
export default defineConfig({
  plugins: [vue()],

  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },

  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true,
      },
      // 自检接口，开发时也顺手代理过来，方便在浏览器里直接看 db 状态
      '/actuator': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true,
      },
    },
  },

  build: {
    outDir: 'dist',
    // 生产不带 sourcemap：源码不暴露给浏览器
    sourcemap: false,
    chunkSizeWarningLimit: 1500,
  },
})
