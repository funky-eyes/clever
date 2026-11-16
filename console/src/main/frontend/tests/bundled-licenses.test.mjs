import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve } from 'node:path';
import { retainBundledLicenseTexts } from '../vite.config.ts';

function fixture(t, packages) {
  const root = mkdtempSync(resolve(tmpdir(), 'clever-licenses-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const frontend = resolve(root, 'console/src/main/frontend');
  mkdirSync(frontend, { recursive: true });
  const lock = { packages: {} };
  for (const [path, { name, version, files = {} }] of Object.entries(packages)) {
    const directory = resolve(frontend, path);
    mkdirSync(directory, { recursive: true });
    writeFileSync(resolve(directory, 'package.json'), JSON.stringify({ name, version }));
    lock.packages[path] = { version };
    for (const [file, text] of Object.entries(files)) writeFileSync(resolve(directory, file), text);
  }
  writeFileSync(resolve(frontend, 'package-lock.json'), JSON.stringify(lock));
  return { root, frontend };
}

test('all distinct root license and notice texts survive without copying similarly named source', t => {
  const { frontend } = fixture(t, {
    'node_modules/@example/package': {
      name: '@example/package', version: '1.0.0', files: {
        LICENSE: 'Original author and full license\n',
        'LICENSE.md': 'Earlier author and full license\n',
        'COPYING.txt': 'Original author and full license\n',
        NOTICE: 'Additional attribution\n',
        'CopyrightCircle.js': 'export const icon = "not a legal file";'
      }
    }
  });
  const entries = [{ name: '@example/package', version: '1.0.0', text: 'Original author and full license' }];
  retainBundledLicenseTexts(entries, frontend);
  assert.equal(entries[0].text,
    'Original author and full license\n\nEarlier author and full license\n\nAdditional attribution');
});

test('nested lockfile paths use exact versions and exclude dependencies absent from the bundle', t => {
  const { frontend } = fixture(t, {
    'node_modules/shared': { name: 'shared', version: '1.0.0', files: { LICENSE: 'Wrong version' } },
    'node_modules/parent/node_modules/shared': {
      name: 'shared', version: '2.0.0', files: { LICENSE: 'Bundled license', NOTICE: 'Bundled attribution' }
    },
    'node_modules/other/node_modules/shared': {
      name: 'shared', version: '2.0.0', files: { LICENSE: 'Bundled license', 'LICENSE.md': 'Other copy attribution' }
    },
    'node_modules/build-tool': { name: 'build-tool', version: '1.0.0', files: { LICENSE: 'Build tool only' } }
  });
  const entries = [{ name: 'shared', version: '2.0.0', text: 'Bundled license' }];
  retainBundledLicenseTexts(entries, frontend);
  assert.equal(entries.length, 1);
  assert.equal(entries[0].text, 'Bundled license\n\nOther copy attribution\n\nBundled attribution');
  assert.throws(() => retainBundledLicenseTexts([
    { name: 'shared', version: '3.0.0', text: 'Unresolved license' }
  ], frontend), /absent from npm lockfile/);
  writeFileSync(resolve(frontend, 'node_modules/parent/node_modules/shared/package.json'),
    JSON.stringify({ name: 'shared', version: '9.0.0' }));
  assert.throws(() => retainBundledLicenseTexts([
    { name: 'shared', version: '2.0.0', text: 'Bundled license' }
  ], frontend), /differs from npm lockfile/);
});

test('pinned fallbacks fill only missing license text and retain existing text', t => {
  const { root, frontend } = fixture(t, {
    'node_modules/@ant-design/icons-svg': { name: '@ant-design/icons-svg', version: '4.6.0' },
    'node_modules/is-mobile': { name: 'is-mobile', version: '5.0.0' }
  });
  const licenseRoot = resolve(root, 'LICENSES/third-party');
  mkdirSync(licenseRoot, { recursive: true });
  writeFileSync(resolve(licenseRoot, 'ant-design-icons-svg-4.6.0-LICENSE.txt'), 'Icons original license\n');
  writeFileSync(resolve(licenseRoot, 'is-mobile-5.0.0-LICENSE.txt'), 'Mobile original license\n');
  const entries = [
    { name: '@ant-design/icons-svg', version: '4.6.0' },
    { name: 'is-mobile', version: '5.0.0', text: ' ' }
  ];
  retainBundledLicenseTexts(entries, frontend);
  assert.deepEqual(entries.map(entry => entry.text), ['Icons original license', 'Mobile original license']);
  const existing = [{ name: 'is-mobile', version: '5.0.0', text: 'Existing complete license' }];
  retainBundledLicenseTexts(existing, frontend);
  assert.equal(existing[0].text, 'Existing complete license');
  assert.throws(() => retainBundledLicenseTexts([
    { name: 'is-mobile', version: '5.0.1' }
  ], frontend), /Missing bundled dependency license text/);
});

test('a NOTICE alone cannot substitute for missing license text', t => {
  const { frontend } = fixture(t, {
    'node_modules/example': { name: 'example', version: '1.0.0', files: { NOTICE: 'Attribution only' } }
  });
  assert.throws(() => retainBundledLicenseTexts([
    { name: 'example', version: '1.0.0', text: '' }
  ], frontend), /Missing bundled dependency license text/);
});
