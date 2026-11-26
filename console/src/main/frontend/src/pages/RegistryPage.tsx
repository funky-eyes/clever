import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import { createRequestScope, type RequestScope } from '../request-scope';
import { readRegistryPage, registrationPayload, readRegistrationResult, redactRegistrationError, type RegistryPageData, type RegistryRegistration, type RegistryServer } from '../registry-data';
import type { MessageKey } from '../i18n';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; t: (key: MessageKey) => string };
type Filters = { search: string; category?: string; provider?: string; auth_type?: string; show_available_only: boolean };
const PAGE_SIZE = 50;
const aborted = (error: unknown) => error instanceof DOMException && error.name === 'AbortError';
const errorText = (error: unknown) => error instanceof Error ? error.message : String(error);
const initial: Filters = { search: '', show_available_only: true };

export function RegistryPage({ api, t }: Props) {
  const [filterForm] = Form.useForm<Filters>();
  const [registerForm] = Form.useForm<RegistryRegistration>();
  const visibility = Form.useWatch('visibility', registerForm);
  const [filters, setFilters] = useState<Filters>(initial);
  const [offset, setOffset] = useState(0);
  const [revision, setRevision] = useState(0);
  const [data, setData] = useState<RegistryPageData | null>(null);
  const [selected, setSelected] = useState<RegistryServer | null>(null);
  const [result, setResult] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const scopeRef = useRef<RequestScope | null>(null);

  const load = useCallback(async (scope: RequestScope, preserveError = false) => {
    const params = new URLSearchParams({ limit: String(PAGE_SIZE), offset: String(offset),
      show_available_only: String(filters.show_available_only) });
    for (const key of ['search','category','provider','auth_type'] as const) {
      const value = filters[key]?.trim(); if (value) params.set(key, value);
    }
    setBusy(true); if (!preserveError) setError('');
    try {
      const response = await scope.request('/v1/catalog?' + params.toString()); scope.ensureActive();
      setData(readRegistryPage(response));
    } catch (e) { if (scope.isActive() && !aborted(e)) setError(errorText(e)); }
    finally { if (scope.isActive()) setBusy(false); }
  }, [filters, offset]);

  useLayoutEffect(() => {
    const scope = createRequestScope(api); scopeRef.current = scope;
    setData(null); setSelected(null); registerForm.resetFields();
    void load(scope);
    return () => { scope.dispose(); registerForm.setFieldValue('api_key', ''); if (scopeRef.current === scope) scopeRef.current = null; };
  }, [api, load, revision, registerForm]);
  useLayoutEffect(() => { setResult(''); }, [api]);

  async function register(fields: RegistryRegistration) {
    const scope = scopeRef.current; const target = selected;
    if (!scope || !scope.isActive() || !target) return;
    setBusy(true); setError(''); setResult('');
    try {
      const body = JSON.stringify(registrationPayload(fields));
      registerForm.setFieldValue('api_key', '');
      const response = await scope.request('/v1/catalog/' + encodeURIComponent(target.id) + '/register', {
        method: 'POST', body,
      });
      scope.ensureActive();
      const status = readRegistrationResult(response, target.id);
      setResult(status === 'requires_oauth_config' ? t('registryOauthNotice') : t('operationCompleted'));
      setSelected(null); registerForm.resetFields(); setRevision(value => value + 1);
    } catch (e) {
      if (scope.isActive() && !aborted(e)) {
        const safeError = redactRegistrationError(errorText(e), fields.api_key);
        registerForm.resetFields(); setSelected(null); setError(safeError);
        // A transport failure can occur after a write. Re-read caller-visible state before retrying.
        await load(scope, true);
      }
    } finally { if (scope.isActive()) { registerForm.setFieldValue('api_key', ''); setBusy(false); } }
  }
  const options = (values?: string[]) => (values ?? []).map(value => ({ value, label: value }));
  return <Card title={t('catalogRegistryTitle')} extra={<Button loading={busy} onClick={() => setRevision(value => value + 1)}>{t('refreshView')}</Button>}>
    <Typography.Paragraph type="secondary">{t('registryDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError('')} />}
    {result && <Alert type="success" showIcon message={result} closable onClose={() => setResult('')} />}
    <Form<Filters> form={filterForm} layout="inline" initialValues={initial} onFinish={values => {
      setOffset(0); setFilters({ ...values, search: values.search ?? '', show_available_only: !!values.show_available_only });
    }}>
      <Form.Item name="search" label={t('registrySearch')}><Input disabled={busy} allowClear /></Form.Item>
      <Form.Item name="category" label={t('registryCategory')}><Select disabled={busy} allowClear style={{ minWidth: 130 }} options={options(data?.categories)} /></Form.Item>
      <Form.Item name="provider" label={t('registryProvider')}><Select disabled={busy} allowClear style={{ minWidth: 130 }} options={options(data?.providers)} /></Form.Item>
      <Form.Item name="auth_type" label={t('registryAuth')}><Select disabled={busy} allowClear style={{ minWidth: 130 }} options={options(data?.auth_types)} /></Form.Item>
      <Form.Item name="show_available_only" label={t('registryAvailable')} valuePropName="checked"><Switch disabled={busy} /></Form.Item>
      <Button htmlType="submit" disabled={busy}>{t('registrySearch')}</Button>
    </Form>
    <Table<RegistryServer> rowKey="id" dataSource={data?.servers ?? []} loading={busy} pagination={false} columns={[
      { title: t('name'), render: (_: unknown, row: RegistryServer) => <Space orientation="vertical" size={0}>
        <Typography.Text strong>{row.name}</Typography.Text><Typography.Text type="secondary">{row.description}</Typography.Text>
        <Typography.Text code>{row.url}</Typography.Text></Space> },
      { title: t('registryProvider'), dataIndex: 'provider' }, { title: t('registryCategory'), dataIndex: 'category' },
      { title: t('registryAuth'), dataIndex: 'auth_type' },
      { title: t('registryAvailable'), render: (_: unknown, row: RegistryServer) => <Tag>{t(row.is_available ? 'catalogEnabled' : 'registryUnavailable')}</Tag> },
      { title: t('registryRegistered'), render: (_: unknown, row: RegistryServer) => <Space orientation="vertical" size={0}><Tag>{t(row.is_registered ? 'registryRegistered' : 'registryNotRegistered')}</Tag>{row.requires_oauth_config && <Typography.Text type="warning">{t('registryOauthNotice')}</Typography.Text>}</Space> },
      { title: t('actions'), render: (_: unknown, row: RegistryServer) => <Button disabled={busy || row.is_registered} onClick={() => {
        setError(''); setSelected(row); registerForm.setFieldsValue({name:row.name, visibility:'private', team_id:'', api_key:''});
      }}>{t('registryRegister')}</Button> },
    ]} />
    <Space><Button disabled={busy || offset === 0} onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}>{t('registryPrevious')}</Button>
      <Typography.Text>{t('registryPageCount')}: {offset + (data?.servers.length ? 1 : 0)}–{offset + (data?.servers.length ?? 0)} / {data?.total ?? 0}</Typography.Text>
      <Button disabled={busy || !data || offset + data.servers.length >= data.total} onClick={() => setOffset(offset + PAGE_SIZE)}>{t('registryNext')}</Button></Space>
    <Modal open={!!selected} title={t('registryRegisterConfirm')} onCancel={() => { setSelected(null); registerForm.resetFields(); }}
      onOk={() => registerForm.submit()} okText={t('registryRegister')} cancelText={t('cancel')} confirmLoading={busy}>
      {error && <Alert type="error" showIcon message={error} />}
      {selected?.auth_type?.trim().toLowerCase().startsWith('oauth') && <Alert type="info" showIcon message={t('registryOauthNotice')} />}
      <Form<RegistryRegistration> form={registerForm} layout="vertical" onFinish={register}>
        <Form.Item name="name" label={t('name')} rules={[{ required:true }]}><Input /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')} rules={[{ required:true }]}><Select options={(['private','team','public'] as const).map(value => ({value,label:t(value)}))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required:true }]}><Input /></Form.Item>}
        {(selected?.auth_type ?? 'open').trim().toLowerCase() !== 'open' && <Form.Item name="api_key" label={t('registryApiKey')}><Input.Password autoComplete="off" /></Form.Item>}
      </Form>
    </Modal>
  </Card>;
}
