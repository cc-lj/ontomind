import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

export default defineConfig({
  base: '/ontomind/workshop/',
  plugins: [react()],
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
  server: {
    port: 3001,
    proxy: {
      '/ontomind/workshop/api': {
        target: 'http://localhost:17387',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/ontomind\/workshop/, ''),
        timeout: 0,
        proxyTimeout: 0,
      },
    },
  },
  build: {
    outDir: '../ontomind-web/public/workshop',
    emptyOutDir: true,
    sourcemap: false,
    chunkSizeWarningLimit: 1500,
    rollupOptions: {
      output: {
        manualChunks: {
          vendor: ['react', 'react-dom', 'react-router-dom'],
          antd: ['antd', '@ant-design/icons'],
          charts: ['@ant-design/charts'],
        },
      },
    },
  },
});
