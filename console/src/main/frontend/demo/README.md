# Console documentation fixtures

The Playwright scripts here run against a loopback Vite server. They intercept
console requests, serve fictional responses in memory and block external
origins. Each browser context starts with fresh fixtures. Do not supply real
credentials or an upstream endpoint.

In `console/src/main/frontend`, install the locked dependencies and start Vite.

```sh
npm ci
npm run dev -- --host 127.0.0.1 --port 5178 --strictPort
```

In a second terminal in the same directory, point the harness at an existing
Playwright installation. The captures use playwright-core 1.57.0 and its
matching Chromium. Set `CLEVER_CHROMIUM_EXECUTABLE` only if the browser is
outside the default installation path.

```sh
export CLEVER_PLAYWRIGHT_MODULE=/absolute/path/to/playwright-core
node demo/check-start.mjs
node demo/capture.mjs
```

- `check-start.mjs` signs in with a mock session. It checks all three entry
  points, returning visits, restricted team access, a failed read and retry,
  a narrow screen and an expired session.
- `capture.mjs` visits every main menu, checks representative content and
  saves English and Simplified Chinese screenshots to `docs/guide/images`.
  It registers an MCP service, discovers a tool, creates a virtual service
  and previews an OpenAPI operation. It also inspects a routing policy, client
  setup, quotas, budget, usage and the attempts behind one model request.
  Set `CLEVER_DEMO_LOCALE=en-US` or `zh-CN` to capture just one locale.
- `CLEVER_DEMO_INTERACTIVE=1 node demo/capture.mjs` opens a temporary browsable
  preview on a machine with a display. Only the listed MCP creation and
  discovery steps and the sample OpenAPI dry run have simulated POST handlers.
  Unsupported operations return 501. Capture exits with an error for unexpected
  requests. Password and import/export screens are forms with no saved data.

These images demonstrate console operations. Verify authentication,
authorization, persistence and real upstream calls separately on the installed
gateway before releasing it.
