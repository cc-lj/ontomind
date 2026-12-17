import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

// https://vitejs.dev/config/
export default defineConfig({
  base: '/ontomind/',
  plugins: [react()],
  resolve: {
    alias: [
      // @workshop/* 别名 — 引用独立 workshop 包
      { find: '@workshop', replacement: path.resolve(__dirname, '../ontomind-workshop/src') },
      // @/* 别名 — 主应用
      { find: '@', replacement: path.resolve(__dirname, './src') },
    ],
  },
  optimizeDeps: {
    include: ['mermaid', '@mermaid-js/parser'],
  },
  server: {
    port: 3000,
    proxy: {
      // 后端 API 代理
      '/ontomind/api': {
        target: 'http://localhost:17387',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/ontomind/, ''),
        timeout: 0,
        proxyTimeout: 0,
      },
      // Agent 服务代理
      '/ontomind/agent': {
        target: 'http://localhost:8000',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/ontomind/, ''),
        timeout: 0,
        proxyTimeout: 0,
      },
    },
  },
  build: {
    outDir: 'dist',
    sourcemap: false,
    chunkSizeWarningLimit: 1500,
    rollupOptions: {
      output: {
        manualChunks: {
          vendor: ['react', 'react-dom', 'react-router-dom'],
          antd: ['antd', '@ant-design/icons'],
          charts: ['vis-network', '@ant-design/charts'],
        },
      },
    },
  },
});
