import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Descriptions, Form, Input, Modal, Select, Skeleton, Space, Switch, Tag, Typography } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import type { LlmApi, Provider } from '../llm-data';
import {
  maxProviderAccountKeyLength,
  providerAccountsPath,
  readProviderAccounts,
  updateSecondaryAccount,
  validNewProviderAccountKey,
  type AccountEditorFields,
  type ProviderAccount,
  type ProviderAccounts,
} from '../llm-provider-accounts';

type Translate = (key: MessageKey) => string;
type Props = {
  api: LlmApi;
  provider: Provider;
  t: Translate;
  close: () => void;
  editPrimary: () => void;
  refreshAccess: (message: string) => void;
};

export function LlmProviderAccounts({ api, provider, t, close, editPrimary, refreshAccess }: Props) {
  const [snapshot, setSnapshot] = useState<ProviderAccounts>();
  const [editing, setEditing] = useState(false);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const [saving, setSaving] = useState(false);
  const active = useRef<AbortController | null>(null);
  const writing = useRef(false);
  const { id, name } = provider;
  const path = providerAccountsPath(id);

  useEffect(() => {
    const controller = new AbortController();
    active.current = controller;
    const signal = controller.signal;
    void api(path, { signal, cache: 'no-store' }).then((response) => {
      if (!signal.aborted) setSnapshot(readProviderAccounts(response, id));
    }).catch((cause: unknown) => {
      if (signal.aborted) return;
      if (cause instanceof ApiHttpError && [401, 403, 404].includes(cause.status)) {
        refreshAccess(t('llmAccountsUnavailable'));
        return;
      }
      setError(t('llmAccountsFailed'));
    });
    return () => controller.abort();
  }, [api, id, path, revision, t, refreshAccess]);

  function reload(message = '') {
    active.current?.abort();
    setSnapshot(undefined);
    setEditing(false);
    setError(message);
    setRevision((value) => value + 1);
  }

  async function save(payload: ReturnType<typeof updateSecondaryAccount>) {
    const signal = active.current?.signal;
    if (!signal || signal.aborted || writing.current) return;
    writing.current = true;
    setSaving(true);
    setError('');
    try {
      const updated = await api(path + '/secondary', {
        method: 'PUT', signal, cache: 'no-store', body: JSON.stringify(payload),
      });
      if (!signal.aborted) {
        setSnapshot(readProviderAccounts(updated, id));
        setEditing(false);
      }
    } catch (cause: unknown) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && [401, 403, 404].includes(cause.status)) {
          refreshAccess(t('llmAccountsUnavailable'));
        } else {
          reload(t(cause instanceof ApiHttpError && cause.status === 409 ? 'llmConflict' : 'llmAccountsWriteFailed'));
        }
      }
    } finally {
      writing.current = false;
      setSaving(false);
    }
  }

  return (
    <Modal open width={editing ? 560 : 780} title={t('llmProviderAccounts') + ' · ' + name}
      onCancel={() => { if (!writing.current) { if (editing) setEditing(false); else close(); } }}
      footer={editing ? null : <Button onClick={() => reload()}>{t('refreshView')}</Button>}>
      <Space orientation="vertical" style={{ width: '100%' }}>
        {error && <Alert showIcon type="error" title={error} />}
        {!snapshot && !error && <Skeleton active />}
        {snapshot && (editing
          ? <SecondaryAccountEditor snapshot={snapshot} t={t} saving={saving} submit={save} cancel={() => setEditing(false)} />
          : <>
            <AccountCard account={snapshot.primary} t={t} edit={editPrimary} />
            <AccountCard account={snapshot.secondary} t={t} edit={() => setEditing(true)} />
          </>)}
      </Space>
    </Modal>
  );
}

function AccountCard({ account, t, edit }: { account: ProviderAccount; t: Translate; edit: () => void }) {
  const primary = account.slot === 'primary';
  const title = t(primary ? 'llmAccountPrimary' : 'llmAccountSecondary');
  const date = (value: number | null) => value === null ? t('llmAccountNoEvent') : new Date(value).toLocaleString();
  const count = (value: string | null) => value ?? t('llmUnknown');
  const missing = account.id === null;
  const reason = account.lastReason === null ? t('llmAccountNoEvent')
    : t(account.lastReason === 'quota_exhausted' ? 'llmAccountQuotaExhausted' : 'llmAccountRateLimited');

  return (
    <Card size="small" title={title} extra={<Button onClick={edit}>
      {t(primary ? 'llmAccountEditPrimary' : missing ? 'llmAccountAddSecondary' : 'llmAccountEditSecondary')}
    </Button>}>
      {missing ? <Typography.Text type="secondary">{t('llmAccountSecondaryUnconfigured')}</Typography.Text>
        : <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
          { key: 'id', label: t('llmAccountId'), children: <Typography.Text copyable>{account.id}</Typography.Text> },
          { key: 'version', label: t('llmAccountVersion'), children: account.version },
          { key: 'status', label: t('llmAccountStatus'), children: <Space wrap>
            <Tag color={account.enabled ? 'green' : undefined}>{t(account.enabled ? 'llmOn' : 'llmOff')}</Tag>
            {account.needsRotation && <Tag color="gold">{t('llmAccountNeedsRotation')}</Tag>}
          </Space> },
          { key: 'secret', label: t('llmCredential'), children: t(account.hasSecret ? 'llmStored' : 'llmEmpty') },
          { key: 'cooldown', label: t('llmAccountCooldown'), children: date(account.cooldownUntil) },
          { key: 'last-rate-limit', label: t('llmAccountLastRateLimit'), children: date(account.lastRateLimitAt) },
          { key: 'rate-limit-count', label: t('llmAccountRateLimitCount'), children: count(account.rateLimitCount) },
          { key: 'last-reason', label: t('llmAccountLastReason'), children: reason },
          { key: 'attempts', label: t('llmAccountAttempts24h'), children: count(account.attempts24h) },
          { key: 'input', label: t('llmAccountInput24h'), children: count(account.inputTokens24h) },
          { key: 'output', label: t('llmAccountOutput24h'), children: count(account.outputTokens24h) },
        ]} />}
    </Card>
  );
}

function SecondaryAccountEditor({ snapshot, t, saving, submit, cancel }: {
  snapshot: ProviderAccounts;
  t: Translate;
  saving: boolean;
  submit: (payload: ReturnType<typeof updateSecondaryAccount>) => void;
  cancel: () => void;
}) {
  const account = snapshot.secondary;
  const [form] = Form.useForm<AccountEditorFields>();
  const credential = Form.useWatch('credential', form);
  const enabled = Form.useWatch('enabled', form) ?? account.enabled;
  const requiresKey = account.id === null || !account.hasSecret;
  const replace = requiresKey || credential === 'replace';
  const cannotSave = !replace && (enabled === account.enabled || (enabled && account.needsRotation));
  return (
    <Form<AccountEditorFields> form={form} preserve={false} layout="vertical" disabled={saving}
      initialValues={{ enabled: account.enabled, credential: 'keep' }} onFinish={(values) => {
        const payload = updateSecondaryAccount(snapshot, values);
        form.setFieldValue('secret', undefined);
        submit(payload);
      }}>
      {account.needsRotation && <Alert showIcon type="warning" title={t('llmAccountNeedsRotation')} />}
      <Form.Item name="enabled" valuePropName="checked" label={t('llmEnabled')}>
        <Switch />
      </Form.Item>
      {!requiresKey && <Form.Item name="credential" label={t('llmCredential')}>
        <Select options={[
          { value: 'keep', label: t('llmKeep') }, { value: 'replace', label: t('llmReplace') },
        ]} onChange={() => form.setFieldValue('secret', undefined)} />
      </Form.Item>}
      {replace && <Form.Item name="secret" label={t('llmNewSecret')} rules={[{
        validator: (_, value: unknown) => validNewProviderAccountKey(value)
          ? Promise.resolve() : Promise.reject(new Error(t('llmAccountInvalidKey'))),
      }]}>
        <Input.Password autoComplete="new-password" spellCheck={false} visibilityToggle={false}
          maxLength={maxProviderAccountKeyLength} />
      </Form.Item>}
      <Space>
        <Button onClick={cancel}>{t('cancel')}</Button>
        <Button type="primary" htmlType="submit" loading={saving} disabled={cannotSave}>
          {t('llmAccountSave')}
        </Button>
      </Space>
    </Form>
  );
}
