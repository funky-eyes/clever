# Console documentation fixtures

This directory is a browser-test harness, not a console feature. It intercepts the
console's HTTP requests in Playwright and serves in-memory fictional responses;
it does not write to a Clever server. The script accepts only a loopback HTTP
Vite URL, blocks external origins, fails on unhandled API calls, and implements
only the two mock mutations needed by its registration scenarios. Reloading the
script starts from a fresh fixture. Password and import/export screens are forms,
so they do not have list data to seed.

From the frontend directory, install the existing locked dependencies with
`npm ci`, then run `npm run dev -- --host 127.0.0.1 --port 5178 --strictPort`.
In another terminal, provide Playwright (version 1.57.0 was used for these
images) and a compatible local Chromium executable, then run:

```sh
CLEVER_PLAYWRIGHT_MODULE=/absolute/path/to/playwright \
CLEVER_CHROMIUM_EXECUTABLE=/absolute/path/to/chromium \
node demo/capture.mjs
```

Add `CLEVER_DEMO_INTERACTIVE=1` to open a browsable mock preview instead of
capturing screenshots. Only Gateway and Virtual Service creation have mock
writes; other mutations deliberately return 501. The preview is ephemeral.

The script visits every main menu, verifies representative mock content, exercises
MCP service and virtual-service creation, checks their request payloads and writes
screenshots to `docs/guide/images`. It is a UI demonstration, not evidence of
backend persistence, authentication, authorization or release readiness. The
example values, including the mock session, are never production credentials.
