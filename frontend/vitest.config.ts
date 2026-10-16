import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  // SSR 只检验页面结构；公共图片保持 URL，不让 Windows 测试进程尝试导入 /Icon.png。
  plugins: [vue({ template: { transformAssetUrls: false } })],
  test: { include: ['tests/seckill-*.test.ts'] }
})
