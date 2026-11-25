import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import { grpcPayload, readGrpcServices, type GrpcFields, type GrpcService } from '../grpc-data';
import type { MessageKey } from '../i18n';
import { MapEntriesEditor } from '../map-entries-editor';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };
type Method = { full_name: string; input_type: string; output_type: string; client_streaming: boolean; server_streaming: boolean; input_schema?: unknown; output_schema?: unknown };
export function GrpcPage({ api, authenticated, t }: Props) {
  const [services, setServices] = useState<GrpcService[]>([]);
  const [editor, setEditor] = useState<GrpcService | 'new' | null>(null);
  const [methodTarget, setMethodTarget] = useState<GrpcService | null>(null);
  const [methods, setMethods] = useState<Method[]>([]);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [revision, setRevision] = useState(0);
  const [form] = Form.useForm<GrpcFields>();
  const lifecycle = useRef<AbortController | null>(null);
  const methodsRequest = useRef<AbortController | null>(null);
  const visibility = Form.useWatch('visibility', form);
  const tls = Form.useWatch('tls_enabled', form);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    methodsRequest.current?.abort(); setServices([]); setEditor(null); setMethodTarget(null); setMethods([]); setError(null); setBusy(false); form.resetFields();
    if (!authenticated) return () => controller.abort();
    setLoading(true);
    void api('/grpc?include_inactive=true', { signal: controller.signal, cache: 'no-store' })
      .then(value => { if (!controller.signal.aborted) setServices(readGrpcServices(value)); })
      .catch(cause => { if (!controller.signal.aborted) setError(cause instanceof Error && cause.message === 'invalid_response' ? t('grpcInvalidResponse') : cause instanceof Error ? cause.message : String(cause)); })
      .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => { controller.abort(); methodsRequest.current?.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, authenticated, revision, form, t]);
  function openEditor(service?: GrpcService) {
    form.resetFields(); setError(null); setEditor(service ?? 'new');
    form.setFieldsValue(service ? {
      ...service,
      description: service.description ?? '', tls_cert_path: service.tls_cert_path ?? '', tls_key_path: service.tls_key_path ?? '',
      team_id: service.team_id ?? '', tags: service.tags.join(', '),
      metadata_entries: (service.grpc_metadata_names ?? []).map(name => ({ name, value: '', original_name: name })),
      metadata_removals: [], replace_metadata: false,
    } : {
      reflection_enabled: true, tls_enabled: false, enabled: true, visibility: 'private', timeout_ms: 30000, max_message_bytes: 4194304,
      metadata_entries: [], metadata_removals: [], replace_metadata: false,
    });
  }
  async function save(fields: GrpcFields) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !editor) return;
    setBusy(true); setError(null);
    try {
      const current = editor === 'new' ? undefined : editor;
      const payload = grpcPayload(fields, current);
      await api(current ? '/grpc/' + encodeURIComponent(current.id) : '/grpc', { method: current ? 'PUT' : 'POST', body: JSON.stringify(payload), signal });
      if (signal.aborted) return;
      form.resetFields(); setEditor(null); setBusy(false); setNotice('grpcOperationComplete'); setRevision(v => v + 1);
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 409) { form.resetFields(); setEditor(null); setBusy(false); setNotice('grpcConflict'); setRevision(v => v + 1); }
        else if (cause instanceof Error && cause.message === 'metadata_invalid') setError(t('grpcMetadataInvalid'));
        else if (cause instanceof Error && cause.message === 'tls_invalid') setError(t('grpcTlsInvalid'));
        else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }
  async function mutate(service: GrpcService, action: 'toggle' | 'delete' | 'reflect') {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy) return;
    setBusy(true); setError(null);
    try {
      const path = '/grpc/' + encodeURIComponent(service.id) + (action === 'reflect' ? '/reflect' : '');
      await api(path, { method: action === 'delete' ? 'DELETE' : action === 'toggle' ? 'PUT' : 'POST',
        body: action === 'toggle' ? JSON.stringify({ version: service.version, enabled: !service.enabled }) : action === 'reflect' ? '{}' : undefined, signal });
      if (!signal.aborted) { setBusy(false); setNotice('grpcOperationComplete'); setRevision(v => v + 1); }
    } catch (cause) {
      if (!signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 409 && action !== 'reflect') { setBusy(false); setNotice('grpcConflict'); setRevision(v => v + 1); }
        else setError(cause instanceof Error ? cause.message : String(cause));
      }
    } finally { if (!signal.aborted) setBusy(false); }
  }
  async function showMethods(service: GrpcService) {
    methodsRequest.current?.abort();
    const controller = new AbortController(); methodsRequest.current = controller;
    setMethodTarget(service); setMethods([]); setError(null); setLoading(true);
    try {
      const result = await api('/grpc/' + encodeURIComponent(service.id) + '/methods', { signal: controller.signal, cache: 'no-store' });
      if (controller.signal.aborted) return;
      if (!result || typeof result !== 'object' || !('methods' in result) || !Array.isArray(result.methods)
        || result.methods.some((method: unknown) => {
          if (!method || typeof method !== 'object' || Array.isArray(method)) return true;
          const m = method as Record<string, unknown>;
          return typeof m.full_name !== 'string' || typeof m.input_type !== 'string' || typeof m.output_type !== 'string'
            || typeof m.client_streaming !== 'boolean' || typeof m.server_streaming !== 'boolean';
        })) throw new Error(t('grpcInvalidResponse'));
      setMethods(result.methods as Method[]);
    } catch (cause) { if (!controller.signal.aborted) setError(cause instanceof Error ? cause.message : String(cause)); }
    finally { if (!controller.signal.aborted) setLoading(false); }
  }
  const columns: TableProps<GrpcService>['columns'] = [
    { title: t('name'), dataIndex: 'name' }, { title: t('grpcTarget'), dataIndex: 'target' },
    { title: t('visibility'), dataIndex: 'visibility', render: (value: GrpcService['visibility']) => t(value) },
    { title: t('grpcReachability'), key: 'reachable', render: (_, service) => <Tag color={service.reachable ? 'green' : 'default'}>{t(service.reachable ? 'grpcReachable' : 'grpcUnreachable')}</Tag> },
    { title: t('grpcMethods'), dataIndex: 'method_count' },
    { title: t('a2aActive'), key: 'enabled', render: (_, service) => <Tag color={service.enabled ? 'green' : 'default'}>{t(service.enabled ? 'a2aEnabled' : 'a2aDisabled')}</Tag> },
    { title: t('actions'), key: 'actions', render: (_, service) => <Space wrap>
      <Button disabled={busy} onClick={() => openEditor(service)}>{t('grpcEdit')}</Button>
      <Button disabled={busy} onClick={() => void mutate(service, 'toggle')}>{t(service.enabled ? 'a2aDisable' : 'a2aEnable')}</Button>
      <Button disabled={busy || !service.enabled || !service.reflection_enabled} onClick={() => void mutate(service, 'reflect')}>{t('grpcReflect')}</Button>
      <Button disabled={busy} onClick={() => void showMethods(service)}>{t('grpcMethods')}</Button>
      <Popconfirm title={t('grpcDeleteConfirm')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate(service, 'delete')}><Button danger disabled={busy}>{t('delete')}</Button></Popconfirm>
    </Space> },
  ];
  return <Card title={t('grpcTitle')} className="console-card">
    <Typography.Paragraph type="secondary">{t('grpcDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}{notice && <Alert type={notice === 'grpcConflict' ? 'warning' : 'success'} showIcon message={t(notice)} />}
    <Space className="identity-toolbar"><Button disabled={loading || busy} onClick={() => setRevision(v => v + 1)}>{t('refreshView')}</Button><Button disabled={busy || !authenticated} type="primary" onClick={() => openEditor()}>{t('grpcAdd')}</Button></Space>
    <Table<GrpcService> rowKey="id" dataSource={services} columns={columns} loading={loading} scroll={{ x: 1000 }} locale={{ emptyText: t('grpcEmpty') }} />
    <Modal open={editor !== null} title={t(editor === 'new' ? 'grpcAdd' : 'grpcEdit')} onCancel={() => { form.resetFields(); setEditor(null); setError(null); }} footer={null} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Form<GrpcFields> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="target" label={t('grpcTarget')} extra={t('grpcTargetHint')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="description" label={t('identityDescriptionField')}><Input /></Form.Item>
        <Form.Item name="reflection_enabled" label={t('grpcReflection')} valuePropName="checked"><Switch /></Form.Item>
        <Form.Item name="tls_enabled" label={t('grpcTls')} valuePropName="checked"><Switch /></Form.Item>
        {tls && <><Form.Item name="tls_cert_path" label={t('grpcCertPath')}><Input /></Form.Item><Form.Item name="tls_key_path" label={t('grpcKeyPath')}><Input /></Form.Item></>}
        <Form.Item label={t('grpcMetadata')} extra={t('grpcMetadataHint')}>
          <MapEntriesEditor
            form={form}
            listField="metadata_entries"
            replaceField="replace_metadata"
            removeField="metadata_removals"
            namePlaceholder={t('grpcMetadataName')}
            valuePlaceholder={t('grpcMetadataValue')}
            preserveValuePlaceholder={t('grpcKeepMetadata')}
            removeLabel={t('delete')}
            addLabel={t('grpcAddMetadata')}
            clearLabel={t('grpcClearMetadata')}
            invalidMessage={t('grpcMetadataInvalid')}
            maxEntries={64}
            validateName={name => /^[0-9a-z_.-]{1,128}$/.test(name) && !name.startsWith('grpc-')}
            validateValue={(name, value) => name.endsWith('-bin')
              ? /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}(?:==)?|[A-Za-z0-9+/]{3}=?)?$/.test(value)
              : [...value].every(char => char.charCodeAt(0) >= 0x20 && char.charCodeAt(0) <= 0x7e)}
          />
        </Form.Item>
        <Form.Item name="tags" label={t('grpcTags')} extra={t('a2aCommaSeparated')}><Input /></Form.Item>
        <Form.Item name="timeout_ms" label={t('grpcTimeout')} rules={[{ required: true }]}><InputNumber min={1} max={300000} precision={0} style={{ width: '100%' }} /></Form.Item>
        <Form.Item name="max_message_bytes" label={t('grpcMaxMessage')} rules={[{ required: true }]}><InputNumber min={1} max={67108864} precision={0} style={{ width: '100%' }} /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')}><Select options={(['private', 'team', 'public'] as const).map(value => ({ value, label: t(value) }))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required: true }]}><Input /></Form.Item>}
        <Form.Item name="enabled" label={t('a2aActive')} valuePropName="checked"><Switch /></Form.Item>
        <Button htmlType="submit" type="primary" loading={busy}>{t('grpcSave')}</Button>
      </Form>
    </Modal>
    <Modal open={methodTarget !== null} title={t('grpcMethods')} onCancel={() => { methodsRequest.current?.abort(); setMethodTarget(null); setMethods([]); setError(null); setLoading(false); }} footer={null} destroyOnHidden width={900}>
      {error && <Alert type="error" showIcon message={error} />}
      <Typography.Paragraph>{methodTarget?.name}</Typography.Paragraph>
      <Table<Method> rowKey="full_name" dataSource={methods} loading={loading} scroll={{ x: 700 }} locale={{ emptyText: t('grpcNoMethods') }} columns={[
        { title: t('name'), dataIndex: 'full_name' }, { title: t('grpcInput'), dataIndex: 'input_type' }, { title: t('grpcOutput'), dataIndex: 'output_type' },
        { title: t('grpcStreaming'), render: (_, method) => method.client_streaming || method.server_streaming ? t('grpcStreaming') : t('grpcUnary') },
      ]} expandable={{ expandedRowRender: method => <pre style={{ overflow: 'auto', whiteSpace: 'pre-wrap' }}>{JSON.stringify({ input_schema: method.input_schema, output_schema: method.output_schema }, null, 2)}</pre> }} />
    </Modal>
  </Card>;
}
