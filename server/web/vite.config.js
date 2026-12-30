import { defineConfig } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'

export default defineConfig({
  plugins: [svelte()],
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    // 默认 cssTarget 跟随现代基线,压缩时会把 (max-width:640px) 压成范围语法 (width<=640px),
    // 而 Safari<16.4 / Chrome<104 / 部分内置浏览器不支持 → 整块移动端样式失效(实测 5 处断点)。
    cssTarget: ['chrome87', 'safari14', 'firefox78', 'edge88'],
  },
  server: {
    port: 5173,
    proxy: {
      '/webhook': 'http://localhost:9090',
      '/messages': 'http://localhost:9090',
      '/api': 'http://localhost:9090',
      '/status': 'http://localhost:9090',
      '/health': 'http://localhost:9090',
    }
  }
})
