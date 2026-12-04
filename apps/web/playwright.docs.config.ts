import { defineConfig, devices } from '@playwright/test'
export default defineConfig({
  testDir: './tests/e2e',
  testMatch: 'developer-docs.spec.ts',
  workers: 1,
  retries: 0,
  reporter: 'list',
  use: {
    ...devices['Desktop Chrome'],
    baseURL: 'http://127.0.0.1:5190',
    locale: 'fr-FR',
    timezoneId: 'Europe/Paris',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  webServer: {
    // Keep the output outside dist so a parallel main build cannot erase this preview.
    // The dedicated output and strict port isolate it from Vite's other CLI processes.
    command:
      'npm run docs:check && npx vite build --outDir dist-docs-browser --bypass-lock && npx vite preview --outDir dist-docs-browser --host 127.0.0.1 --port 5190 --strictPort --bypass-lock',
    env: {
      VITE_ENABLE_MSW: '1',
      VITE_AUTH_MODE: 'mock',
      VITE_MOCK_UNSERVED: '1',
      VITE_CORE_API_URL: 'http://127.0.0.1:5190/api/v1',
      VITE_KEYCLOAK_URL: 'http://127.0.0.1:5190/auth',
      VITE_OIDC_CLIENT_ID: 'console',
      VITE_TENANT_DOMAIN: 'kodera.io',
    },
    url: 'http://127.0.0.1:5190',
    reuseExistingServer: false,
    timeout: 60_000,
  },
})
