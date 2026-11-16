import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';

const licenseReport = 'assets/third-party-licenses.json';
// These exact npm versions omit a LICENSE file; retain their upstream terms.
const licenseFallbacks: Record<string, string> = {
  '@ant-design/icons-svg@4.6.0': 'ant-design-icons-svg-4.6.0-LICENSE.txt',
  'is-mobile@5.0.0': 'is-mobile-5.0.0-LICENSE.txt'
};

export function retainBundledLicenseTexts(
  entries: { name: string; version: string; text?: string }[],
  frontendRoot = import.meta.dirname
) {
  const lock = JSON.parse(readFileSync(resolve(frontendRoot, 'package-lock.json'), 'utf8'));
  const packages = Object.entries(lock.packages) as [string, { name?: string; version?: string }][];
  for (const entry of entries) {
    const key = `${entry.name}@${entry.version}`;
    if (typeof entry.text !== 'string' || !entry.text.trim()) {
      const fallback = licenseFallbacks[key];
      if (fallback) {
        entry.text = readFileSync(resolve(frontendRoot,
          '../../../../LICENSES/third-party', fallback), 'utf8').trim();
      }
    }
    if (typeof entry.text !== 'string' || !entry.text.trim()) {
      throw new Error(`Missing bundled dependency license text: ${key}`);
    }
    const paths = packages.filter(([path, metadata]) =>
      path.includes('node_modules/') && metadata.version === entry.version &&
      (metadata.name ?? path.split('node_modules/').at(-1)) === entry.name
    ).map(([path]) => path).sort();
    if (!paths.length) throw new Error(`Bundled dependency is absent from npm lockfile: ${key}`);
    const texts = new Set([entry.text.trim()]);
    for (const path of paths) {
      const directory = resolve(frontendRoot, path);
      const installed = JSON.parse(readFileSync(resolve(directory, 'package.json'), 'utf8'));
      if (installed.name !== entry.name || installed.version !== entry.version) {
        throw new Error(`Installed bundled dependency differs from npm lockfile: ${key}`);
      }
      // Vite reads only the first license file. Preserve additional authors and notices.
      const files = readdirSync(directory, { withFileTypes: true }).filter(file =>
        file.isFile() && /^(?:licen[cs]e|copying|notice|copyright)(?:$|[._-])/i.test(file.name)
      ).map(file => file.name).sort();
      for (const file of files) {
        const text = readFileSync(resolve(directory, file), 'utf8').trim();
        if (text) texts.add(text);
      }
    }
    entry.text = [...texts].join('\n\n');
  }
}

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
        retainBundledLicenseTexts(entries);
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
