import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import { ServerAssociationsModal } from './ServerAssociationsModal';
import { canSafelyDeleteServer, readServers, safeServerDeletePath, serverPayload, type ServerForm, type ServerRecord } from '../server-data';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };

/** Association reads are permission-filtered. Updates must not replace that incomplete set. */
export function ServersPage({ api, authenticated, t }: Props) {
  const [form] = Form.useForm<ServerForm>();
  const visibility = Form.useWatch('visibility', form);
  const [items, setItems] = useState<ServerRecord[]>([]);
  const [editing, setEditing] = useState<ServerRecord | 'new' | null>(null);
  const [associating, setAssociating] = useState<ServerRecord | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [revision, setRevision] = useState(0);
  const active = useRef(new Set<AbortController>());
  const generation = useRef(0);

  const request = useCallback(async (path: string, init: RequestInit = {}) => {
    const controller = new AbortController();
    active.current.add(controller);
    try { return await api(path, { ...init, signal: controller.signal }); }
    finally { active.current.delete(controller); }
  }, [api]);

  // A credential change is a separate lifecycle from an ordinary list refresh.
  useLayoutEffect(() => {
    setEditing(null); setAssociating(null); form.resetFields(); setItems([]); setError(null); setBusy(false);
    return () => {
      generation.current++;
      for (const item of active.current) item.abort();
      active.current.clear();
    };
  }, [api, authenticated, form]);
  useEffect(() => {
    const controller = new AbortController();
    const current = generation.current;
    setItems([]);
    if (authenticated) {
      setBusy(true);
      void api('/servers?include_inactive=true', { signal: controller.signal })
        .then(value => { if (!controller.signal.aborted && current === generation.current) setItems(readServers(value)); })
        .catch(reason => { if (!controller.signal.aborted && current === generation.current) setError(reason instanceof Error ? reason.message : String(reason)); })
        .finally(() => { if (!controller.signal.aborted && current === generation.current) setBusy(false); });
    }
    return () => { generation.current++; controller.abort(); for (const pending of active.current) pending.abort(); active.current.clear(); };
  }, [api, authenticated, revision]);

  function open(record: ServerRecord | 'new') {
    setError(null);
    setEditing(record);
    form.resetFields();
    if (record === 'new') form.setFieldsValue({ enabled: true, visibility: 'private' });
    else form.setFieldsValue({ name: record.name, description: record.description ?? '', icon: record.icon ?? '',
      tags: record.tags.join(', '), enabled: record.enabled, visibility: record.visibility, team_id: record.team_id ?? '' });
  }
  async function mutate(path: string, init: RequestInit) {
    const current = generation.current;
    setBusy(true);
    setError(null);
    try {
      await request(path, init);
      if (generation.current !== current) return;
      setEditing(null);
      form.resetFields();
      setRevision(value => value + 1);
    } catch (reason) {
      if (generation.current !== current) return;
      if (reason instanceof DOMException && reason.name === 'AbortError') return;
      if (reason instanceof ApiHttpError && reason.status === 409) {
        setEditing(null);
        setRevision(value => value + 1);
        setError(t('serverConflict'));
      } else if (init.method === 'DELETE' && reason instanceof ApiHttpError && (reason.status === 404 || reason.status === 503)) {
        // Old replicas and unsupported stores cannot guarantee this endpoint; never retry the legacy delete.
        setRevision(value => value + 1);
        setError(t('serverSafeDeleteUnavailable'));
      } else if (init.method === 'PUT' && reason instanceof ApiHttpError && reason.status === 400) {
        // Server validation may mention an association the caller cannot see.
        setError(t('serverUpdateRejected'));
      } else setError(reason instanceof Error ? reason.message : String(reason));
    } finally { if (generation.current === current) setBusy(false); }
  }
  function save(values: ServerForm) {
    const isNew = editing === 'new';
    if (!editing) return;
    const version = isNew ? undefined : editing.version;
    void mutate(isNew ? '/servers' : '/servers/' + encodeURIComponent(editing.id), {
      method: isNew ? 'POST' : 'PUT', body: JSON.stringify(serverPayload(values, version))
    });
  }
  const columns: TableProps<ServerRecord>['columns'] = [
    { title: t('name'), key: 'name', render: (_: unknown, row: ServerRecord) => <Space orientation="vertical" size={0}><Typography.Text strong>{row.name}</Typography.Text><Typography.Text type="secondary" copyable>{row.id}</Typography.Text><Typography.Text code copyable>{'/servers/' + row.id + '/mcp'}</Typography.Text></Space> },
    { title: t('visibility'), dataIndex: 'visibility', render: (value: ServerRecord['visibility']) => <Tag>{t(value)}</Tag> },
    { title: t('serverEnabled'), key: 'enabled', render: (_: unknown, row: ServerRecord) => <Tag color={row.enabled ? 'success' : 'default'}>{t(row.enabled ? 'serverEnabled' : 'serverDisabled')}</Tag> },
    { title: t('serverVisibleAssociations'), key: 'associations', render: (_: unknown, row: ServerRecord) => <Space orientation="vertical" size={0}>{([['serverTools', row.associated_tools], ['serverResources', row.associated_resources], ['serverPrompts', row.associated_prompts], ['serverAgents', row.associated_a2a_agents], ['serverGrpc', row.associated_grpc_services]] as [MessageKey, string[]][]).map(([label, values]) => <Typography.Text key={label}>{t(label)}: {values.length ? values.join(', ') : '—'}</Typography.Text>)}</Space> },
    { title: t('actions'), key: 'actions', render: (_: unknown, row: ServerRecord) => <Space wrap>
      <Button disabled={busy} onClick={() => open(row)}>{t('serverEdit')}</Button>
      <Button disabled={busy} onClick={() => { setError(null); setAssociating(row); }}>{t('serverManageAssociations')}</Button>
      <Button disabled={busy} onClick={() => void mutate('/servers/' + encodeURIComponent(row.id), { method: 'PUT', body: JSON.stringify({ version: row.version, enabled: !row.enabled }) })}>{t(row.enabled ? 'serverDisable' : 'serverEnable')}</Button>
      <Popconfirm title={t('serverDeleteConfirm')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate(safeServerDeletePath(row), { method: 'DELETE' })}><Button danger disabled={busy || !canSafelyDeleteServer(row)}>{t('delete')}</Button></Popconfirm>
    </Space> },
  ];
  return <Card title={t('serversTitle')} extra={<Space><Button disabled={busy} onClick={() => setRevision(value => value + 1)}>{t('refreshView')}</Button><Button type="primary" disabled={busy} onClick={() => open('new')}>{t('serverCreate')}</Button></Space>}>
    <Typography.Paragraph type="secondary">{t('serversDescription')}</Typography.Paragraph>
    <Alert type="info" showIcon message={t('serverAssociationSafety')} />
    {items.some(item => !canSafelyDeleteServer(item)) && <Alert type="warning" showIcon message={t('serverSafeDeleteUnavailable')} />}
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError(null)} />}
    <Table<ServerRecord> rowKey="id" columns={columns} dataSource={items} loading={busy} scroll={{ x: 850 }} />
    {associating && <ServerAssociationsModal api={api} server={associating} t={t} onClose={() => setAssociating(null)}
      onFinished={notice => { setAssociating(null); setError(notice ? t(notice) : null); setRevision(value => value + 1); }} />}
    <Modal title={t(editing === 'new' ? 'serverCreate' : 'serverEdit')} open={editing !== null} onCancel={() => { setEditing(null); form.resetFields(); }} onOk={() => form.submit()} okText={t('serverSave')} cancelText={t('cancel')} confirmLoading={busy} destroyOnHidden>
      <Form<ServerForm> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true, whitespace: true }]}><Input maxLength={200} /></Form.Item>
        <Form.Item name="description" label={t('serverDescription')}><Input.TextArea /></Form.Item>
        <Form.Item name="icon" label={t('serverIcon')}><Input /></Form.Item>
        <Form.Item name="tags" label={t('serverTags')}><Input /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')} rules={[{ required: true }]}><Select options={(['private', 'team', 'public'] as const).map(value => ({ value, label: t(value) }))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required: true, whitespace: true }]}><Input /></Form.Item>}
        <Form.Item name="enabled" label={t('serverEnabled')} valuePropName="checked"><Switch /></Form.Item>
        {editing === 'new' && <><Typography.Title level={5}>{t('serverAssociations')}</Typography.Title><Typography.Paragraph type="secondary">{t('serverAssociationHint')}</Typography.Paragraph>
          {([['associated_tools', 'serverTools'], ['associated_resources', 'serverResources'], ['associated_prompts', 'serverPrompts'], ['associated_a2a_agents', 'serverAgents'], ['associated_grpc_services', 'serverGrpc']] as const).map(([field, label]) => <Form.Item key={field} name={field} label={t(label)} extra={t('serverIdsHint')}><Input.TextArea autoSize={{ minRows: 1, maxRows: 3 }} /></Form.Item>)}
        </>}
      </Form>
    </Modal>
  </Card>;
}
