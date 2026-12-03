import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'
import { isAbsolute, relative } from 'node:path'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const frontend = fileURLToPath(new URL('.', import.meta.url))
function moduleId(id: string) {
  const virtual = id.startsWith('\0')
  let value = id.replace(/^\0+/, '').replaceAll('\\', '/')
  if (isAbsolute(value)) value = relative(frontend, value).replaceAll('\\', '/')
  if (isAbsolute(value) || value.split('/').includes('..')) throw new Error('Driver acceptance module is outside the isolated frontend tree')
  return `${virtual ? 'virtual:' : ''}${value}`
}
export default defineConfig({
  root: fileURLToPath(new URL('./driver-acceptance', import.meta.url)), base: '/__005__/', publicDir: false,
  cacheDir: process.env.LG_005_FRONTEND_CACHE ?? join(tmpdir(), `xk-driver005-vite-${process.pid}`),
  resolve: { preserveSymlinks: true },
  plugins: [react(), {
    name: 'driver-005-acceptance-module-provenance',
    generateBundle(_options, bundle) {
      const modules = [...new Set(Object.values(bundle).filter((output) => output.type === 'chunk').flatMap((output) => Object.keys(output.modules)).map(moduleId))].sort()
      this.emitFile({ type: 'asset', fileName: 'driver-acceptance-build.json', source: JSON.stringify({ entry: 'driver-acceptance/main.tsx', base: '/__005__/', modules }, null, 2) + '\n' })
    },
  }],
  build: { outDir: fileURLToPath(new URL('./dist-driver-acceptance', import.meta.url)), emptyOutDir: true, target: 'es2022', assetsInlineLimit: 0, sourcemap: false, modulePreload: { polyfill: false }, cssCodeSplit: false },
})
