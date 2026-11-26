import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import { gatewayAuth, gatewayPayload, isValidGatewayEndpoint, normalizeGatewayEndpoint, readGateways, type Gateway, type GatewayAuth, type GatewayFields } from '../gateway-data';
import { MapEntriesEditor } from '../map-entries-editor';
import { versionedDeletePath } from '../versioned-delete';
import type { MessageKey } from '../i18n';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };
const authKeys: Record<GatewayAuth, MessageKey> = {
  open: 'gatewayAuthOpen', 'static-bearer': 'gatewayAuthStaticBearer', 'static-api-key': 'gatewayAuthStaticKey',
  'vault-bearer': 'gatewayAuthVaultBearer', 'vault-api-key': 'gatewayAuthVaultKey', oauth: 'gatewayAuthOAuth',
};
export function GatewayPage({ api, authenticated, t }: Props) {
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [editor, setEditor] = useState<Gateway | 'new' | null>(null);
  const [oauthGateway, setOauthGateway] = useState<Gateway | null>(null);
  const [authUrl, setAuthUrl] = useState<string | null>(null);
  const [oauthStatus, setOauthStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [revision, setRevision] = useState(0);
  const [form] = Form.useForm<GatewayFields>();
  const lifecycle = useRef<AbortController | null>(null);
  const visibility = Form.useWatch('visibility', form);
  const authType = Form.useWatch('auth_type', form);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    setGateways([]); setEditor(null); setOauthGateway(null); setAuthUrl(null); setOauthStatus(null); setError(null); setBusy(false); form.resetFields();
    if (!authenticated) return () => controller.abort();
    setLoading(true);
    void api('/gateways?include_inactive=true', { signal: controller.signal, cache: 'no-store' })
      .then(value => { if (!controller.signal.aborted) setGateways(readGateways(value)); })
      .catch(cause => { if (!controller.signal.aborted) setError(cause instanceof Error && cause.message === 'invalid_response' ? t('gatewayInvalidResponse') : cause instanceof Error ? cause.message : String(cause)); })
      .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => { controller.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, authenticated, revision, form]);
  function openEditor(gateway?: Gateway) {
    form.resetFields(); setError(null); setEditor(gateway ?? 'new');
    form.setFieldsValue({
      ...(gateway ? { ...gateway, team_id: gateway.team_id ?? '', auth_type: gatewayAuth(gateway.auth_type) ?? 'open' } : {
        transport: 'STREAMABLEHTTP', gateway_mode: 'catalog', auth_type: 'open', enabled: true, visibility: 'private',
      }),
      header_entries: [],
      header_removals: [],
    });
    if (gateway) form.setFieldValue('header_entries', Object.keys(gateway.add_headers).map(name => ({ name, value: '', original_name: name })));
  }
  async function save(fields: GatewayFields) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !editor) return;
    setBusy(true); setError(null);
    try {
      const current = editor === 'new' ? undefined : editor;
      const payload = gatewayPayload(fields, current);
      await api(current ? '/gateways/' + encodeURIComponent(current.id) : '/gateways', { method: current ? 'PUT' : 'POST', body: JSON.stringify(payload), signal });
      if (signal.aborted) return;
      form.resetFields(); setEditor(null); setBusy(false); setNotice('gatewayOperationComplete'); setRevision(v => v + 1);
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 409) { form.resetFields(); setEditor(null); setBusy(false); setNotice('gatewayConflict'); setRevision(v => v + 1); }
        else if (cause instanceof Error && cause.message === 'invalid_json') setError(t('gatewayInvalidJson'));
        else if (cause instanceof Error && cause.message === 'invalid_headers') setError(t('gatewayInvalidHeaders'));
        else if (cause instanceof Error && cause.message === 'secret_required') setError(t('gatewaySecretRequired'));
        else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }
  async function mutate(gateway: Gateway, action: 'toggle' | 'delete' | 'refresh') {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy) return;
    setBusy(true); setError(null);
    try {
      const path = action === 'delete' ? versionedDeletePath('gateways', gateway.id, gateway.version)
        : '/gateways/' + encodeURIComponent(gateway.id) + (action === 'refresh' ? '/refresh' : '');
      await api(path, { method: action === 'delete' ? 'DELETE' : action === 'toggle' ? 'PUT' : 'POST',
        body: action === 'toggle' ? JSON.stringify({ version: gateway.version, enabled: !gateway.enabled }) : action === 'refresh' ? '{}' : undefined, signal });
      if (!signal.aborted) { setBusy(false); setNotice('gatewayOperationComplete'); setRevision(v => v + 1); }
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 409 && action !== 'refresh') { setBusy(false); setNotice('gatewayConflict'); setRevision(v => v + 1); }
        else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }
  async function oauthAction(action: 'authorize' | 'status' | 'revoke' | 'fetch') {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !oauthGateway) return;
    setBusy(true); setError(null); setAuthUrl(null);
    try {
      const path = ({ authorize: '/oauth/authorize/', status: '/oauth/status/', revoke: '/oauth/authorization/', fetch: '/oauth/fetch-tools/' })[action] + encodeURIComponent(oauthGateway.id) + (action === 'authorize' ? '?format=json' : '');
      const value = await api(path, { method: action === 'revoke' ? 'DELETE' : action === 'fetch' ? 'POST' : 'GET', signal, cache: 'no-store' });
      if (signal.aborted) return;
      if (action === 'authorize') {
        const url = value && typeof value === 'object' && 'authorization_url' in value ? String(value.authorization_url) : '';
        const parsed = new URL(url);
        if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') throw new Error('Invalid authorization URL');
        setAuthUrl(parsed.href);
      } else setOauthStatus(JSON.stringify(value, null, 2));
    } catch (cause) { if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause)); }
    finally { if (!signal.aborted) setBusy(false); }
  }
  const columns: TableProps<Gateway>['columns'] = [
    { title: t('gateway'), key: 'name', render: (_, gateway) => <Space orientation="vertical" size={0}><Typography.Text strong>{gateway.name}</Typography.Text><Typography.Text type="secondary">{gateway.url}</Typography.Text></Space> },
    { title: t('visibility'), dataIndex: 'visibility', render: (v: Gateway['visibility']) => t(v) },
    { title: t('tools'), dataIndex: 'tool_count' }, { title: t('resources'), dataIndex: 'resource_count' }, { title: t('prompts'), dataIndex: 'prompt_count' },
    { title: t('gatewayStatus'), key: 'enabled', render: (_, gateway) => <Tag color={gateway.enabled ? 'green' : 'default'}>{t(gateway.enabled ? 'gatewayEnabled' : 'gatewayDisabled')}</Tag> },
    { title: t('actions'), key: 'actions', render: (_, gateway) => <Space wrap>
      <Button disabled={busy || gatewayAuth(gateway.auth_type) === null} onClick={() => openEditor(gateway)}>{t('gatewayEdit')}</Button>
      <Button disabled={busy} onClick={() => void mutate(gateway, 'toggle')}>{t(gateway.enabled ? 'gatewayDisable' : 'gatewayEnable')}</Button>
      <Button disabled={busy || !gateway.enabled || gateway.gateway_mode === 'direct_proxy'} onClick={() => void mutate(gateway, 'refresh')}>{t('discover')}</Button>
      {gateway.auth_type === 'oauth' && <Button disabled={busy} onClick={() => { setError(null); setAuthUrl(null); setOauthStatus(null); setOauthGateway(gateway); }}>{t('gatewayAuthOAuth')}</Button>}
      <Popconfirm title={t('deleteGateway')} description={t('deleteGatewayDescription')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate(gateway, 'delete')}><Button danger disabled={busy}>{t('delete')}</Button></Popconfirm>
    </Space> },
  ];
  return <Card title={t('gatewayTitle')} className="console-card">
    <Typography.Paragraph type="secondary">{t('gatewayDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}{notice && <Alert type={notice === 'gatewayConflict' ? 'warning' : 'success'} showIcon message={t(notice)} />}
    <Space className="identity-toolbar"><Button disabled={busy || loading} onClick={() => setRevision(v => v + 1)}>{t('refreshView')}</Button><Button type="primary" disabled={busy || !authenticated} onClick={() => openEditor()}>{t('gatewayAdd')}</Button></Space>
    <Table<Gateway> rowKey="id" dataSource={gateways} columns={columns} loading={loading} scroll={{ x: 1000 }} locale={{ emptyText: t('emptyRegistry') }} />
    <Modal open={editor !== null} title={t(editor === 'new' ? 'gatewayAdd' : 'gatewayEdit')} onCancel={() => { form.resetFields(); setEditor(null); setError(null); }} footer={null} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Form<GatewayFields> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item
          name="url"
          label={t('endpoint')}
          rules={[
            { required: true },
            {
              validator: (_, value) => !value?.trim() || isValidGatewayEndpoint(value)
                ? Promise.resolve()
                : Promise.reject(new Error(t('endpointInvalid'))),
            },
          ]}
        >
          <Input onBlur={event => form.setFieldValue('url', normalizeGatewayEndpoint(event.currentTarget.value))} />
        </Form.Item>
        <Form.Item name="transport" label={t('gatewayTransport')}><Select options={[{ value: 'STREAMABLEHTTP', label: 'Streamable HTTP' }]} /></Form.Item>
        <Form.Item name="gateway_mode" label={t('gatewayMode')} extra={editor !== 'new' ? t('gatewayModeImmutable') : undefined}><Select disabled={editor !== 'new'} options={[{ value: 'catalog', label: 'Catalog' }, { value: 'direct_proxy', label: 'Direct Proxy' }]} /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')}><Select options={(['private', 'team', 'public'] as const).map(value => ({ value, label: t(value) }))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required: true }]}><Input /></Form.Item>}
        <Form.Item name="enabled" label={t('gatewayStatus')} valuePropName="checked"><Switch /></Form.Item>
        <Form.Item name="auth_type" label={t('gatewayAuth')}><Select options={(Object.keys(authKeys) as GatewayAuth[]).map(value => ({ value, label: t(authKeys[value]) }))} /></Form.Item>
        <Form.Item label={t('gatewayHeaders')} extra={t('gatewayHeadersHint')}>
          <MapEntriesEditor
            form={form}
            listField="header_entries"
            removeField="header_removals"
            namePlaceholder={t('gatewayHeaderName')}
            valuePlaceholder={t('gatewayHeaderValue')}
            preserveValuePlaceholder={t('gatewayKeepHeaderValue')}
            removeLabel={t('delete')}
            addLabel={t('gatewayAddHeader')}
            clearLabel={t('gatewayClearHeaders')}
            invalidMessage={t('gatewayInvalidHeaders')}
            validateName={name => /^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(name)}
            validateValue={(_, value) => !/[\r\n]/.test(value)}
          />
        </Form.Item>
        <Form.Item name="remove_headers" label={t('gatewayRemoveHeaders')} extra={t('gatewayRemoveHeadersHint')}>
          <Select mode="tags" tokenSeparators={[',']} options={[]} />
        </Form.Item>
        {authType === 'oauth' && <Form.Item name="oauth_json" label={t('gatewayOAuthConfig')} extra={t('gatewayOAuthHint')} preserve={false}><Input.Password autoComplete="off" /></Form.Item>}
        <Button htmlType="submit" type="primary" loading={busy}>{t('gatewaySave')}</Button>
      </Form>
    </Modal>
    <Modal open={oauthGateway !== null} title={t('gatewayAuthOAuth')} onCancel={() => { setOauthGateway(null); setOauthStatus(null); setAuthUrl(null); setError(null); }} footer={null} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Space wrap><Button disabled={busy} onClick={() => void oauthAction('authorize')}>{t('gatewayAuthorize')}</Button><Button disabled={busy} onClick={() => void oauthAction('status')}>{t('gatewayOAuthStatus')}</Button><Button disabled={busy || oauthGateway?.gateway_mode === 'direct_proxy' || !oauthGateway?.enabled} onClick={() => void oauthAction('fetch')}>{t('gatewayOAuthFetch')}</Button><Popconfirm title={t('gatewayOAuthRevokeConfirm')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => oauthAction('revoke')}><Button danger disabled={busy}>{t('gatewayOAuthRevoke')}</Button></Popconfirm></Space>
      {authUrl && <p><a href={authUrl} target="_blank" rel="noopener noreferrer">{t('gatewayOpenAuthorization')}</a></p>}
      {oauthStatus !== null && <pre style={{ overflow: 'auto', whiteSpace: 'pre-wrap' }}>{oauthStatus}</pre>}
    </Modal>
  </Card>;
}
