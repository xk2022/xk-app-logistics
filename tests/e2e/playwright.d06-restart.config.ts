import { defineConfig } from '@playwright/test'
import { fileURLToPath } from 'node:url'
import acceptance from './playwright.d06.config'

// Invoke only after the owner has actually restarted the backend JVM and waited
// for health. This suite does not simulate a process restart or reset the data.
export default defineConfig(acceptance, {
  testMatch: 'production-dispatch-restart.d06.ts',
  reporter: [['list'], ['html', { open: 'never' }], ['json', { outputFile: fileURLToPath(new URL('../../artifacts/d06-restart-results.json', import.meta.url)) }]],
})
