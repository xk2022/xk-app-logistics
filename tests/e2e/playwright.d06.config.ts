import { defineConfig, devices } from '@playwright/test'
import { fileURLToPath } from 'node:url'

// This explicit local acceptance configuration is never part of the ordinary
// forty-case config, a product build, Showcase, or a CI activation switch.
if (process.env.CI) throw new Error('D06 isolated acceptance is a locally authorized run only')
const baseURL = process.env.E2E_BASE_URL ?? 'https://localhost:8443'
const target = new URL(baseURL)
if (target.protocol !== 'https:' || !['localhost', '127.0.0.1'].includes(target.hostname)) {
  throw new Error('D06 browser acceptance requires owned loopback HTTPS')
}

export default defineConfig({
  testDir: '.',
  testMatch: 'production-dispatch.d06.ts',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list'], ['html', { open: 'never' }], ['json', { outputFile: fileURLToPath(new URL('../../artifacts/d06-browser-results.json', import.meta.url)) }]],
  use: {
    baseURL,
    ignoreHTTPSErrors: true, // Restricted above to the generated local DEV TLS boundary.
    trace: 'off',
    screenshot: 'off', // Explicit safe post-login screenshots are captured by the case.
    video: 'off',
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'mobile-chromium', use: { ...devices['Pixel 7'] } },
  ],
})
