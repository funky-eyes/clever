import test from 'node:test';
import assert from 'node:assert/strict';
import { providerAccountsPath, readProviderAccounts, supportsProviderAccounts, updateSecondaryAccount } from '../src/llm-provider-accounts.ts';

const provider = 'provider-id';
const account = {
  id: provider, slot: 'primary', version: 7, enabled: true, has_secret: true, needs_rotation: false,
  cooldown_until_ms: 1760000700123, last_rate_limit_at_ms: 1760000600123, rate_limit_count: 1,
  attempts_24h: 2, input_tokens_24h: 123, output_tokens_24h: 0, last_reason: 'quota_exhausted',
};
const empty = {
  id: null, slot: 'secondary', version: 0, enabled: false, has_secret: false, needs_rotation: false,
  cooldown_until_ms: null, last_rate_limit_at_ms: null, rate_limit_count: 0,
  attempts_24h: 0, input_tokens_24h: null, output_tokens_24h: null, last_reason: null,
};
const summary = { provider_id: provider, provider_version: 7, accounts: [account, empty] };

test('only platform OpenAI and Anthropic adapters support the account-management action', () => {
  for (const adapter of ['openai', 'anthropic']) {
    assert.ok(supportsProviderAccounts({ team_id: null, adapter }));
    assert.equal(supportsProviderAccounts({ team_id: 'team', adapter }), false);
    assert.equal(supportsProviderAccounts({ team_id: null, adapter, shared: true }), false);
  }
  for (const adapter of ['azure-openai', 'bedrock', 'vertex']) {
    assert.equal(supportsProviderAccounts({ team_id: null, adapter }), false);
  }
  assert.equal(providerAccountsPath('provider/safe'), '/llm/providers/provider%2Fsafe/accounts');
});

test('reads a scoped summary without secrets or rounded, invented usage', () => {
  const raw = JSON.stringify({ ...summary, accounts: [{ ...account, secret: 'do-not-retain' }, empty] })
    .replace('"input_tokens_24h":123', '"input_tokens_24h":900719925474099555');
  const { primary, secondary } = readProviderAccounts(raw, provider);
  assert.equal(primary.inputTokens24h, '900719925474099555');
  assert.equal(primary.outputTokens24h, '0');
  assert.equal(secondary.inputTokens24h, null);
  assert.equal(primary.cooldownUntil, 1760000700123);
  assert.equal(primary.lastReason, 'quota_exhausted');
  assert.equal('secret' in primary, false);
  assert.throws(() => readProviderAccounts(raw, 'another-provider'));
  assert.throws(() => readProviderAccounts(raw.replace('"provider_version":7', '"provider_version":9007199254740993'), provider));
  assert.throws(() => readProviderAccounts(raw.replace('"provider_version":7', '"provider_version":9007199254740990.9'), provider));
  assert.throws(() => readProviderAccounts(JSON.stringify({ ...summary, accounts: [account, account] }), provider));
  assert.throws(() => readProviderAccounts(JSON.stringify({ ...summary, accounts: [account, { ...empty, enabled: true }] }), provider));
});

test('adds, rotates and disables the secondary key with exact versions and optional credential', () => {
  const initial = readProviderAccounts(JSON.stringify(summary), provider);
  assert.throws(() => updateSecondaryAccount(initial, { enabled: false }));
  assert.throws(() => updateSecondaryAccount(initial, { enabled: true, secret: 'bad\r\nkey' }));
  assert.deepEqual(updateSecondaryAccount(initial, { enabled: false, secret: 'first-key' }),
    { version: 0, provider_version: 7, enabled: false, secret: 'first-key' });

  const secondary = { ...empty, id: 'secondary-id', version: 3, enabled: true, has_secret: true };
  const stored = readProviderAccounts(JSON.stringify({ ...summary, accounts: [account, secondary] }), provider);
  assert.deepEqual(updateSecondaryAccount(stored, { enabled: false, credential: 'keep', secret: 'stale-draft' }),
    { version: 3, provider_version: 7, enabled: false });
  assert.deepEqual(updateSecondaryAccount(stored, { enabled: true, credential: 'replace', secret: 'new-key' }),
    { version: 3, provider_version: 7, enabled: true, secret: 'new-key' });
  const unbound = readProviderAccounts(JSON.stringify({ ...summary, accounts: [account, {
    ...secondary, enabled: false, needs_rotation: true,
  }] }), provider);
  assert.throws(() => updateSecondaryAccount(unbound, { enabled: true, credential: 'keep' }));
  assert.deepEqual(updateSecondaryAccount(unbound, { enabled: true, credential: 'replace', secret: 'bound-key' }),
    { version: 3, provider_version: 7, enabled: true, secret: 'bound-key' });
});

test('reads and clears credential-account tags without moving the secondary key', () => {
  const backup = { ...empty, id: 'secondary-id', version: 3, enabled: true, has_secret: true, tags: { region: '华东' } };
  const configured = { ...summary, accounts: [{ ...account, tags: { region: 'CN' } }, backup] };
  const snapshot = readProviderAccounts(JSON.stringify(configured), provider);
  assert.deepEqual(snapshot.primary.tags, { region: 'CN' });
  assert.deepEqual(snapshot.secondary.tags, { region: '华东' });
  assert.deepEqual(updateSecondaryAccount(snapshot, { enabled: true, tagRows: [] }),
    { version: 3, provider_version: 7, enabled: true, tags: {} });
  assert.throws(() => readProviderAccounts(JSON.stringify({
    ...summary, accounts: [{ ...account, tags: { region: 1 } }, backup],
  }), provider));
});
