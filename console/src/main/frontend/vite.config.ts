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

// These generators contribute browser code before the first source-map entry.
// Include only the reviewed runtime helpers and the modulepreload polyfill.
const runtimeNotices = [
  { name: 'vite', version: '8.2.2', files: ['vite-8.2.2-LICENSE.txt'] },
  {
    name: 'rolldown', version: '1.2.13',
    files: [
      'rolldown-1.2.13-LICENSE.txt',
      'rolldown-1.2.13-THIRD-PARTY-LICENSE.txt',
      'rolldown-1.2.13-es-module-shims-LICENSE.txt'
    ]
  }
];

type LicenseEntry = { name: string; version: string; identifier?: string; text?: string };
type PackageLock = Record<string, { name?: string; version?: string; license?: string }>;

function lockedPackages(frontendRoot: string): PackageLock {
  return JSON.parse(readFileSync(resolve(frontendRoot, 'package-lock.json'), 'utf8')).packages;
}

export function retainBundledLicenseTexts(
  entries: LicenseEntry[],
  frontendRoot = import.meta.dirname,
  lock = lockedPackages(frontendRoot)
) {
  const packages = Object.entries(lock);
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

export function retainConsoleLicenses(entries: LicenseEntry[], frontendRoot = import.meta.dirname) {
  const lock = lockedPackages(frontendRoot);
  // The full Vite package license includes build-only dependencies.
  const bundled = entries.filter(entry => !runtimeNotices.some(runtime => runtime.name === entry.name));
  retainBundledLicenseTexts(bundled, frontendRoot, lock);
  for (const { name, version, files } of runtimeNotices) {
    const path = `node_modules/${name}`;
    const locked = lock[path];
    const installed = JSON.parse(readFileSync(resolve(frontendRoot, path, 'package.json'), 'utf8'));
    if (locked?.version !== version || (locked.name ?? name) !== name || locked.license !== 'MIT' ||
        installed.name !== name || installed.version !== version || installed.license !== 'MIT') {
      throw new Error(`Review generated runtime notices for ${name}@${version}`);
    }
    const texts = files.map(file => {
      const text = readFileSync(resolve(frontendRoot, '../../../../LICENSES/third-party', file), 'utf8').trim();
      if (!text) throw new Error(`Empty runtime notice: ${file}`);
      return text;
    });
    const text = texts.join('\n\n');
    const matches = entries.filter(entry => entry.name === name);
    const [existing] = matches;
    if (!existing) {
      entries.push({ name, version, identifier: 'MIT', text });
      continue;
    }
    if (matches.length !== 1 || existing.version !== version || existing.identifier !== 'MIT' ||
        (existing.text !== texts[0] && existing.text !== text)) {
      throw new Error(`Unexpected bundled runtime notice: ${name}`);
    }
    existing.text = text;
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
        retainConsoleLicenses(entries);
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
