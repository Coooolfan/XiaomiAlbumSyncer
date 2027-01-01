import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import tailwindcss from '@tailwindcss/vite'

const devServer = process.env.VITE_DEV_SERVER ?? 'http://localhost:8080'

// https://vite.dev/config/
export default defineConfig({
  base: './',
  plugins: [vue(), tailwindcss()],
  build: {
    // Match Tailwind CSS v4's browser baseline for UGOS WebViews.
    target: ['chrome111', 'safari16.4'],
  },
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    proxy: {
      '/api': {
        target: devServer,
      },
    },
  },
})
