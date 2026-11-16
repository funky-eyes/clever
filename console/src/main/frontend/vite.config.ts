import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const licenseReport = 'assets/third-party-licenses.json';
// These exact npm versions omit a LICENSE file; retain their upstream terms.
const licenseFallbacks: Record<string, string> = {
  '@ant-design/icons-svg@4.6.0': 'ant-design-icons-svg-4.6.0-LICENSE.txt',
  'is-mobile@5.0.0': 'is-mobile-5.0.0-LICENSE.txt'
};

export default defineConfig({
  plugins: [react(), {
    name: 'clever-bundled-license-texts',
    apply: 'build',
    generateBundle: {
      // Vite's built-in license collector runs as a normal generateBundle hook.
      order: 'post',
      handler(_options, bundle) {
        const report = bundle[licenseReport];
        if (!report || report.type !== 'asset' || typeof report.source !== 'string') {
          this.error('Bundled dependency license report is missing');
        }
        const entries = JSON.parse(report.source);
        if (!Array.isArray(entries) || entries.length === 0) {
          this.error('Bundled dependency license report is empty');
        }
        for (const entry of entries) {
          const key = `${entry.name}@${entry.version}`;
          if (typeof entry.text !== 'string' || !entry.text.trim()) {
            const fallback = licenseFallbacks[key];
            if (fallback) {
              entry.text = readFileSync(resolve(import.meta.dirname,
                '../../../../LICENSES/third-party', fallback), 'utf8').trim();
            }
          }
          if (typeof entry.text !== 'string' || !entry.text.trim()) {
            this.error(`Missing bundled dependency license text: ${key}`);
          }
        }
        report.source = JSON.stringify(entries, null, 2);
      }
    }
  }],
  base: '/console/',
  build: {
    outDir: resolve(import.meta.dirname, '../../../target/frontend-dist'),
    emptyOutDir: true,
    license: { fileName: licenseReport },
    sourcemap: true
  }
});
