import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import fs from 'node:fs'
import path from 'node:path'

function copyCesiumAssets() {
  return {
    name: 'copy-cesium-assets',
    closeBundle() {
      const srcRoot = path.resolve(__dirname, 'node_modules/cesium/Build/Cesium')
      const dstRoot = path.resolve(__dirname, 'dist/cesium')
      fs.mkdirSync(dstRoot, { recursive: true })
      for (const dir of ['Workers', 'ThirdParty', 'Assets', 'Widgets']) {
        fs.cpSync(path.join(srcRoot, dir), path.join(dstRoot, dir), { recursive: true, force: true })
      }
    }
  }
}

export default defineConfig({
  define: {
    CESIUM_BASE_URL: JSON.stringify('/cesium')
  },
  plugins: [vue(), copyCesiumAssets()],
  server: {
    proxy: {
      '/api': 'http://localhost:18081',
      '/open-api': 'http://localhost:18081',
      '/ws': {
        target: 'ws://localhost:18081',
        ws: true
      }
    }
  }
})
