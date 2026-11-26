import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import { agentPayload, invokePayload, normalizedAuth, readAgents, type Agent, type AgentFields } from '../a2a-data';
import type { MessageKey } from '../i18n';
import { a2aInvokeGuard, displayA2AInvocation, isA2AInvocationSuccess } from '../a2a-invoke-guard';
import { versionedDeletePath } from '../versioned-delete';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };
type Invocation = { method?: string; parameters: string };

export function A2APage({ api, authenticated, t }: Props) {
  const [agents, setAgents] = useState<Agent[]>([]);
  const [editor, setEditor] = useState<Agent | 'new' | null>(null);
  const [target, setTarget] = useState<Agent | null>(null);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [response, setResponse] = useState<string | null>(null);
  const [invokeUnknown, setInvokeUnknown] = useState(() => a2aInvokeGuard.needsReview());
  const [invokeStorageUnavailable, setInvokeStorageUnavailable] = useState(() => !a2aInvokeGuard.storageAvailable());
  const [invokeReviewed, setInvokeReviewed] = useState(false);
  const pendingInvoke = useRef<number | null>(null);
  const [revision, setRevision] = useState(0);
  const [form] = Form.useForm<AgentFields>();
  const [invokeForm] = Form.useForm<Invocation>();
  const lifecycle = useRef<AbortController | null>(null);
  const visibility = Form.useWatch('visibility', form);
  const authType = Form.useWatch('auth_type', form);

  useEffect(() => {
    const controller = new AbortController();
    lifecycle.current = controller;
    setAgents([]); setEditor(null); setTarget(null); setResponse(null); setError(null); setBusy(false); setInvokeUnknown(a2aInvokeGuard.needsReview()); setInvokeStorageUnavailable(!a2aInvokeGuard.storageAvailable()); setInvokeReviewed(false);
    form.resetFields(); invokeForm.resetFields();
    if (!authenticated) return () => controller.abort();
    setLoading(true);
    void api('/a2a?include_inactive=true', { signal: controller.signal, cache: 'no-store' })
      .then(data => { if (!controller.signal.aborted) setAgents(readAgents(data)); })
      .catch(cause => { if (!controller.signal.aborted) setError(cause instanceof Error && cause.message === 'invalid_response' ? t('a2aInvalidResponse') : cause instanceof Error ? cause.message : String(cause)); })
      .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => {
      if (pendingInvoke.current !== null) { a2aInvokeGuard.unknown(pendingInvoke.current); pendingInvoke.current = null; }
      controller.abort(); if (lifecycle.current === controller) lifecycle.current = null;
    };
  }, [api, authenticated, revision, form, invokeForm]);

  function openEditor(agent?: Agent) {
    form.resetFields();
    setEditor(agent ?? 'new');
    form.setFieldsValue(agent ? {
      ...agent, description: agent.description ?? '', team_id: agent.team_id ?? '',
      passthrough_headers: agent.passthrough_headers.join(', '), tags: agent.tags.join(', '),
      auth_type: normalizedAuth(agent.auth_type) ?? 'none',
    } : { agent_type: 'jsonrpc', protocol_version: '1.0', visibility: 'private', enabled: true, auth_type: 'none' });
  }

  async function save(fields: AgentFields) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !editor) return;
    setBusy(true); setError(null);
    try {
      const current = editor === 'new' ? undefined : editor;
      const payload = agentPayload(fields, current);
      await api(current ? '/a2a/' + encodeURIComponent(current.id) : '/a2a', {
        method: current ? 'PUT' : 'POST', body: JSON.stringify(payload), signal,
      });
      if (signal.aborted) return;
      form.resetFields(); setEditor(null); setBusy(false); setNotice(current ? 'a2aUpdated' : 'a2aCreated'); setRevision(v => v + 1);
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof Error && cause.message === 'credential_required') setError(t('a2aCredentialRequired'));
        else if (cause instanceof ApiHttpError && cause.status === 409) {
          form.resetFields(); setEditor(null); setBusy(false); setNotice('a2aConflict'); setRevision(v => v + 1);
        } else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }

  async function mutate(agent: Agent, deleting: boolean) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy) return;
    setBusy(true); setError(null);
    try {
      await api(deleting ? versionedDeletePath('a2a', agent.id, agent.version) : '/a2a/' + encodeURIComponent(agent.id), {
        method: deleting ? 'DELETE' : 'PUT', signal,
        body: deleting ? undefined : JSON.stringify({ version: agent.version, enabled: !agent.enabled }),
      });
      if (!signal.aborted) { setBusy(false); setNotice(deleting ? 'a2aDeleted' : 'a2aUpdated'); setRevision(v => v + 1); }
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 409) { setBusy(false); setNotice('a2aConflict'); setRevision(v => v + 1); }
        else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }

  async function invoke(fields: Invocation) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !target || a2aInvokeGuard.blocked()) return;
    let payload: string;
    try { payload = invokePayload(fields.method, fields.parameters); }
    catch { setError(t('a2aInvalidParameters')); return; }
    const ticket = a2aInvokeGuard.begin();
    if (ticket === null) { setInvokeUnknown(a2aInvokeGuard.needsReview()); setInvokeStorageUnavailable(!a2aInvokeGuard.storageAvailable()); return; }
    pendingInvoke.current = ticket;
    setBusy(true); setError(null); setResponse(null);
    try {
      const result = await api('/a2a/' + encodeURIComponent(target.name) + '/invoke', { method: 'POST', body: payload, signal });
      const text = displayA2AInvocation(result);
      if (!signal.aborted) {
        if (isA2AInvocationSuccess(result)) a2aInvokeGuard.succeeded(ticket);
        else a2aInvokeGuard.unknown(ticket);
        pendingInvoke.current = null; setInvokeStorageUnavailable(!a2aInvokeGuard.storageAvailable());
        setInvokeUnknown(a2aInvokeGuard.needsReview()); setInvokeReviewed(false); setResponse(text);
      }
    } catch (cause) {
      a2aInvokeGuard.unknown(ticket);
      if (pendingInvoke.current === ticket) pendingInvoke.current = null;
      if (!signal.aborted) { setInvokeUnknown(true); setInvokeReviewed(false); setError(cause instanceof Error ? cause.message : String(cause)); }
    } finally { if (!signal.aborted) setBusy(false); }
  }

  const columns: TableProps<Agent>['columns'] = [
    { title: t('name'), dataIndex: 'name' },
    { title: t('a2aEndpoint'), dataIndex: 'endpoint_url', ellipsis: true },
    { title: t('a2aProtocol'), dataIndex: 'protocol_version' },
    { title: t('visibility'), dataIndex: 'visibility', render: (value: Agent['visibility']) => t(value) },
    { title: t('a2aActive'), key: 'enabled', render: (_, agent) => <Tag color={agent.enabled ? 'green' : 'default'}>{t(agent.enabled ? 'a2aEnabled' : 'a2aDisabled')}</Tag> },
    { title: t('actions'), key: 'actions', render: (_, agent) => <Space wrap>
      <Button disabled={busy || normalizedAuth(agent.auth_type) === null} onClick={() => openEditor(agent)}>{t('a2aEdit')}</Button>
      <Button disabled={busy} onClick={() => void mutate(agent, false)}>{t(agent.enabled ? 'a2aDisable' : 'a2aEnable')}</Button>
      <Button disabled={busy || !agent.enabled} onClick={() => { invokeForm.resetFields(); invokeForm.setFieldsValue({ parameters: '{}' }); setResponse(null); setError(null); setTarget(agent); }}>{t('a2aInvoke')}</Button>
      <Popconfirm title={t('a2aDeleteConfirm')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate(agent, true)}><Button danger disabled={busy}>{t('delete')}</Button></Popconfirm>
    </Space> },
  ];
  return <Card title={t('a2aTitle')} className="console-card">
    <Typography.Paragraph type="secondary">{t('a2aDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}
    {invokeStorageUnavailable && <Alert type="error" showIcon message={t('a2aInvokeStorageUnavailable')} />}
    {invokeUnknown && <Alert type="warning" showIcon message={t('a2aInvokeUnknown')} description={<Space direction="vertical"><Checkbox checked={invokeReviewed} onChange={e => setInvokeReviewed(e.target.checked)}>{t('a2aInvokeReviewed')}</Checkbox><Button disabled={!invokeReviewed || busy || invokeStorageUnavailable} onClick={() => { if (a2aInvokeGuard.acknowledge()) { setInvokeUnknown(false); setInvokeReviewed(false); } else setInvokeStorageUnavailable(!a2aInvokeGuard.storageAvailable()); }}>{t('a2aInvokeAcknowledge')}</Button></Space>} />}
    {notice && <Alert type={notice === 'a2aConflict' ? 'warning' : 'success'} showIcon message={t(notice)} />}
    <Space className="identity-toolbar"><Button onClick={() => setRevision(v => v + 1)} disabled={loading || busy}>{t('refreshView')}</Button><Button type="primary" onClick={() => openEditor()} disabled={busy || !authenticated}>{t('a2aAdd')}</Button></Space>
    <Table<Agent> rowKey="id" dataSource={agents} columns={columns} loading={loading} scroll={{ x: 900 }} locale={{ emptyText: t('a2aEmpty') }} />
    <Modal open={editor !== null} title={t(editor === 'new' ? 'a2aAdd' : 'a2aEdit')} onCancel={() => { form.resetFields(); setEditor(null); setError(null); }} footer={null} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Form<AgentFields> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="endpoint_url" label={t('a2aEndpoint')} rules={[{ required: true }, { type: 'url' }]}><Input /></Form.Item>
        <Form.Item name="description" label={t('identityDescriptionField')}><Input /></Form.Item>
        <Form.Item name="agent_type" label={t('a2aAgentType')} rules={[{ required: true }]}><Select options={[{ value: 'jsonrpc', label: 'JSON-RPC' }, { value: 'generic', label: 'Generic' }]} /></Form.Item>
        <Form.Item name="protocol_version" label={t('a2aProtocol')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="passthrough_headers" label={t('a2aHeaders')} extra={t('a2aCommaSeparated')}><Input /></Form.Item>
        <Form.Item name="tags" label={t('a2aTags')} extra={t('a2aCommaSeparated')}><Input /></Form.Item>
        <Form.Item name="timeout_ms" label={t('a2aTimeout')}><InputNumber min={1} precision={0} style={{ width: '100%' }} /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')} rules={[{ required: true }]}><Select options={(['private', 'team', 'public'] as const).map(value => ({ value, label: t(value) }))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required: true }]}><Input /></Form.Item>}
        <Form.Item name="enabled" label={t('a2aActive')} valuePropName="checked"><Switch /></Form.Item>
        <Form.Item name="auth_type" label={t('a2aAuthentication')}><Select options={(['none', 'bearer', 'basic', 'api_key'] as const).map((value, i) => ({ value, label: t((['a2aNoAuth', 'a2aBearer', 'a2aBasic', 'a2aApiKey'] as const)[i]) }))} /></Form.Item>
        {editor !== 'new' && editor?.auth_configured && authType !== 'none' && normalizedAuth(editor.auth_type) === authType && <Typography.Paragraph type="secondary">{t('a2aCredentialHint')}</Typography.Paragraph>}
        {authType === 'bearer' && <Form.Item name="token" label={t('a2aToken')} preserve={false}><Input.Password autoComplete="off" /></Form.Item>}
        {authType === 'basic' && <><Form.Item name="username" label={t('a2aUsername')} preserve={false}><Input autoComplete="off" /></Form.Item><Form.Item name="password" label={t('a2aPassword')} preserve={false}><Input.Password autoComplete="new-password" /></Form.Item></>}
        {authType === 'api_key' && <><Form.Item name="api_header" label={t('a2aApiKeyHeader')} preserve={false}><Input /></Form.Item><Form.Item name="api_value" label={t('a2aApiKeyValue')} preserve={false}><Input.Password autoComplete="off" /></Form.Item></>}
        <Button htmlType="submit" type="primary" loading={busy}>{t('a2aSave')}</Button>
      </Form>
    </Modal>
    <Modal open={target !== null} title={t('a2aInvoke')} closable={!busy} maskClosable={!busy} keyboard={!busy} onCancel={() => { if (busy) return; invokeForm.resetFields(); setTarget(null); setResponse(null); setError(null); }} footer={null} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      {invokeUnknown && <Alert type="warning" showIcon message={t('a2aInvokeUnknown')} description={<Space direction="vertical"><Checkbox checked={invokeReviewed} onChange={e => setInvokeReviewed(e.target.checked)}>{t('a2aInvokeReviewed')}</Checkbox><Button disabled={!invokeReviewed || busy || invokeStorageUnavailable} onClick={() => { if (a2aInvokeGuard.acknowledge()) { setInvokeUnknown(false); setInvokeReviewed(false); } else setInvokeStorageUnavailable(!a2aInvokeGuard.storageAvailable()); }}>{t('a2aInvokeAcknowledge')}</Button></Space>} />}
      <Typography.Paragraph>{target?.name}</Typography.Paragraph>
      <Alert type="warning" showIcon message={t('a2aInvokeCorrelationLimit')} />
      <Form<Invocation> form={invokeForm} layout="vertical" onFinish={invoke}>
        <Form.Item name="method" label={t('a2aMethod')} extra={t('a2aOptional')}><Input /></Form.Item>
        <Form.Item name="parameters" label={t('a2aParameters')} extra={t('a2aParametersHint')} rules={[{ required: true }]}><Input.TextArea rows={8} style={{ fontFamily: 'monospace' }} /></Form.Item>
        <Button htmlType="submit" type="primary" loading={busy} disabled={invokeUnknown || invokeStorageUnavailable}>{t('a2aCall')}</Button>
      </Form>
      {response !== null && <><Typography.Title level={5}>{t('a2aResponse')}</Typography.Title><pre style={{ overflow: 'auto', whiteSpace: 'pre-wrap' }}>{response}</pre></>}
    </Modal>
  </Card>;
}
