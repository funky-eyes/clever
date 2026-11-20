import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import type { ConsoleLocale, MessageKey } from '../i18n';
import { readCredentials, readWorkloads, workloadPayload, type Credential, type Workload, type WorkloadForm, type WorkloadKind } from '../workload-data';
import { workloadIssueGuard } from '../workload-issue-guard';
import { workloadMutationGuard } from '../workload-mutation-guard';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string; locale: ConsoleLocale };
type IssueForm = { name: string; ttl_seconds: number };
const kinds: [WorkloadKind, MessageKey][] = [['agent', 'workloadAgent'], ['application', 'workloadApplication'], ['service_account', 'workloadServiceAccount']];
const workloadsScope = 'workloads';
const credentialsScope = (id: string) => 'credentials:' + id;
export function WorkloadsPage({ api, authenticated, t, locale }: Props) {
  const [form] = Form.useForm<WorkloadForm>();
  const [issueForm] = Form.useForm<IssueForm>();
  const allTeams = Form.useWatch('all_teams', form);
  const allServers = Form.useWatch('all_servers', form);
  const [items, setItems] = useState<Workload[]>([]);
  const [editing, setEditing] = useState<Workload | 'new' | null>(null);
  const [selected, setSelected] = useState<Workload | null>(null);
  const [credentials, setCredentials] = useState<Credential[]>([]);
  const [token, setToken] = useState('');
  const [issueUncertain, setIssueUncertain] = useState(false);
  const [issueBlocked, setIssueBlocked] = useState(true);
  const [listVerified, setListVerified] = useState(false);
  const [issueUnavailable, setIssueUnavailable] = useState(false);
  const [reviewAcknowledged, setReviewAcknowledged] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [revision, setRevision] = useState(0);
  const [credentialRevision, setCredentialRevision] = useState(0);
  const generation = useRef(0);
  const pending = useRef(new Set<AbortController>());
  const inFlight = useRef(false);
  const issuingId = useRef<string | null>(null);
  const undisclosedId = useRef<string | null>(null);
  const guard = workloadIssueGuard(api);
  const mutationGuard = workloadMutationGuard(api);
  const currentMutation = useRef<string | null>(null);
  const [, setGuardRevision] = useState(0);
  const repaint = () => setGuardRevision(value => value + 1);
  const deny = useCallback((reason: unknown, scope: string, permission?: string) => {
    if (!(reason instanceof ApiHttpError) || (reason.status !== 401 && reason.status !== 403)) return false;
    if (reason.status === 401) {
      mutationGuard.denySession();
      if (undisclosedId.current) { guard.lost(undisclosedId.current); undisclosedId.current = null; }
      setItems([]); setCredentials([]); setSelected(null); setEditing(null); setToken(''); setListVerified(false);
      form.resetFields(); issueForm.resetFields();
    } else {
      mutationGuard.denyRead(scope);
      if (permission) mutationGuard.denyWrite(permission);
      if (scope === workloadsScope) {
        if (undisclosedId.current) { guard.lost(undisclosedId.current); undisclosedId.current = null; }
        setItems([]); setEditing(null); setSelected(null); setCredentials([]); setToken(''); setListVerified(false);
        form.resetFields(); issueForm.resetFields();
      }
      else {
        if (undisclosedId.current) { guard.lost(undisclosedId.current); undisclosedId.current = null; }
        setCredentials([]); setToken(''); setListVerified(false);
      }
    }
    setError(t('workloadAccessLost'));
    return true;
  }, [mutationGuard, guard, form, issueForm, t]);
  const request = useCallback(async (path: string, init: RequestInit = {}) => {
    const controller = new AbortController(); pending.current.add(controller);
    try { return await api(path, { ...init, cache: 'no-store', signal: controller.signal }); }
    finally { pending.current.delete(controller); }
  }, [api]);
  useEffect(() => {
    const controller = new AbortController();
    setItems([]); setToken(''); setSelected(null); setEditing(null); setCredentials([]);
    if (mutationGuard.denied()) setError(t('workloadAccessLost'));
    if (authenticated && !mutationGuard.denied()) {
      setBusy(true);
      const epoch = mutationGuard.readStarted(workloadsScope);
      void api('/workloads?include_disabled=true', { cache: 'no-store', signal: controller.signal })
        .then(value => {
          if (controller.signal.aborted || mutationGuard.denied()) return;
          const records = readWorkloads(value);
          if (mutationGuard.readFinished(workloadsScope, epoch)) setItems(records);
        })
        .catch(reason => { if (!controller.signal.aborted && !deny(reason, workloadsScope)) setError(reason instanceof Error ? reason.message : t('workloadInvalidResponse')); })
        .finally(() => { if (!controller.signal.aborted) setBusy(false); });
    } else setBusy(false);
    return () => {
      generation.current++;
      if (issuingId.current) { guard.unknown(issuingId.current); issuingId.current = null; }
      if (undisclosedId.current) { guard.lost(undisclosedId.current); undisclosedId.current = null; }
      if (currentMutation.current) { mutationGuard.unknown(currentMutation.current); currentMutation.current = null; }
      controller.abort(); for (const item of pending.current) item.abort(); pending.current.clear(); inFlight.current = false;
    };
  }, [api, authenticated, revision, t, guard, mutationGuard, deny]);
  useEffect(() => {
    const controller = new AbortController(); setCredentials([]); setListVerified(false);
    if (selected) { setIssueBlocked(guard.blocked(selected.id)); setIssueUncertain(guard.needsReview(selected.id)); }
    const epoch = selected ? guard.listStarted(selected.id) : 0;
    const scope = selected ? credentialsScope(selected.id) : '';
    const mutationEpoch = selected ? mutationGuard.readStarted(scope) : 0;
    if (selected && !mutationGuard.denied()) void api('/workloads/' + encodeURIComponent(selected.id) + '/credentials', { cache: 'no-store', signal: controller.signal })
      .then(value => {
        if (controller.signal.aborted || mutationGuard.denied()) return;
        const records = readCredentials(value);
        if (records.some(record => record.workload_id !== selected.id)) throw new TypeError(t('workloadInvalidResponse'));
        if (!mutationGuard.readFinished(scope, mutationEpoch) || !guard.listLoaded(selected.id, epoch)) return;
        setCredentials(records); setListVerified(true); setIssueBlocked(guard.blocked(selected.id));
        setIssueUncertain(guard.needsReview(selected.id));
      })
      .catch(reason => { if (!controller.signal.aborted && !deny(reason, scope)) setError(reason instanceof Error ? reason.message : t('workloadInvalidResponse')); });
    return () => controller.abort();
  }, [api, selected, credentialRevision, t, guard, mutationGuard, deny]);
  function open(row: Workload | 'new') {
    setError(null); setEditing(row); form.resetFields();
    if (row === 'new') form.setFieldsValue({ kind: 'agent', permissions: [], all_teams: false, teams: [], all_servers: false, servers: [], enabled: true });
    else form.setFieldsValue({ name: row.name, kind: row.kind, permissions: row.permissions, all_teams: row.all_teams, teams: row.teams ?? [], all_servers: row.all_servers, servers: row.servers ?? [], enabled: row.enabled });
  }
  async function mutate(path: string, init: RequestInit, permission: string, refreshCredentials = false) {
    const scope = refreshCredentials && selected ? credentialsScope(selected.id) : workloadsScope;
    if (inFlight.current || !mutationGuard.begin(scope, permission)) return;
    currentMutation.current = scope;
    inFlight.current = true; const current = generation.current; setBusy(true); setError(null);
    try {
      await request(path, init);
      if (current !== generation.current) return;
      if (mutationGuard.denied()) { mutationGuard.unknown(scope); currentMutation.current = null; return; }
      mutationGuard.accepted(scope); currentMutation.current = null;
      setEditing(null); form.resetFields();
      if (refreshCredentials) setCredentialRevision(x => x + 1); else { setSelected(null); setRevision(x => x + 1); }
    } catch (reason) {
      if (current !== generation.current) return;
      mutationGuard.unknown(scope); currentMutation.current = null;
      setEditing(null); form.resetFields();
      if (!deny(reason, scope, permission)) {
        setError(t('workloadMutationReview'));
        if (refreshCredentials) setCredentialRevision(x => x + 1); else { setSelected(null); setRevision(x => x + 1); }
      }
    } finally { if (current === generation.current) { inFlight.current = false; setBusy(false); repaint(); } }
  }
  function save(values: WorkloadForm) {
    if (!editing) return;
    const creating = editing === 'new';
    void mutate(creating ? '/workloads' : '/workloads/' + encodeURIComponent(editing.id), { method: creating ? 'POST' : 'PUT', body: JSON.stringify(workloadPayload(values, creating ? undefined : editing.version)) }, creating ? 'workloads.create' : 'workloads.update');
  }
  async function issue(values: IssueForm) {
    if (!selected || inFlight.current || !listVerified || issueUnavailable || token || !mutationGuard.canWrite(credentialsScope(selected.id), 'workloads.credentials.create') || (issueUncertain && !reviewAcknowledged) || !guard.begin(selected.id)) return;
    const issuedFor = selected.id;
    issuingId.current = issuedFor; setIssueBlocked(true); setListVerified(false);
    inFlight.current = true; const current = generation.current; setBusy(true); setError(null); setToken('');
    try {
      const response = await request('/workloads/' + encodeURIComponent(selected.id) + '/credentials/issue-versioned', { method: 'POST', body: JSON.stringify({ ...values, expected_version: selected.version }) });
      if (current !== generation.current) return;
      if (mutationGuard.denied()) { guard.unknown(issuedFor); issuingId.current = null; return; }
      if (!response || typeof response !== 'object' || !('token' in response) || typeof response.token !== 'string' || !response.token.startsWith('cwk_')) throw new TypeError();
      guard.succeeded(issuedFor); issuingId.current = null; undisclosedId.current = issuedFor; setIssueUncertain(false);
      setToken(response.token); issueForm.resetFields(); setCredentialRevision(x => x + 1);
    } catch (reason) {
      if (current === generation.current) {
        guard.unknown(issuedFor); issuingId.current = null;
        setIssueUncertain(true); setReviewAcknowledged(false); setIssueBlocked(true);
        if (deny(reason, credentialsScope(issuedFor), 'workloads.credentials.create')) return;
        if (reason instanceof ApiHttpError && reason.status === 404) { setIssueUnavailable(true); setError(t('workloadVersionedUnavailable')); }
        else if (reason instanceof ApiHttpError && reason.status === 409) { setSelected(null); setRevision(x => x + 1); setError(t('workloadConflict')); }
        else setError(t('workloadIssueUncertain'));
        setCredentialRevision(x => x + 1);
      }
    }
    finally { if (current === generation.current) { inFlight.current = false; setBusy(false); } }
  }
  function review(scope: string) {
    return mutationGuard.needsReview(scope) && <Space orientation="vertical">
      <Alert type="warning" showIcon message={t('workloadMutationReview')} />
      <Checkbox disabled={busy || mutationGuard.blocked(scope)} checked={mutationGuard.acknowledged(scope)} onChange={event => { mutationGuard.acknowledge(scope, event.target.checked); repaint(); }}>{t('workloadMutationReviewed')}</Checkbox>
    </Space>;
  }
  const columns: TableProps<Workload>['columns'] = [
    { title: t('name'), key: 'name', render: (_: unknown, row: Workload) => <Space orientation="vertical" size={0}><Typography.Text strong>{row.name}</Typography.Text><Typography.Text copyable type="secondary">{row.id}</Typography.Text></Space> },
    { title: t('workloadKind'), dataIndex: 'kind', render: (value: WorkloadKind) => t(kinds.find(([kind]) => kind === value)?.[1] ?? 'workloadKind') },
    { title: t('workloadPermissions'), dataIndex: 'permissions', render: (value: string[]) => value.join(', ') || '—' },
    { title: t('workloadTeams'), key: 'teams', render: (_: unknown, row: Workload) => row.all_teams ? t('workloadAllTeams') : row.teams?.join(', ') || '—' },
    { title: t('workloadServers'), key: 'servers', render: (_: unknown, row: Workload) => row.all_servers ? t('workloadAllServers') : row.servers?.join(', ') || '—' },
    { title: t('workloadEnabled'), key: 'enabled', render: (_: unknown, row: Workload) => <Tag color={row.enabled ? 'success' : 'default'}>{t(row.enabled ? 'workloadEnabled' : 'workloadDisabled')}</Tag> },
    { title: t('actions'), key: 'actions', render: (_: unknown, row: Workload) => <Space wrap>
      <Button disabled={busy || !mutationGuard.canWrite(workloadsScope, 'workloads.update')} onClick={() => open(row)}>{t('workloadEdit')}</Button>
      <Button disabled={busy || !mutationGuard.canWrite(workloadsScope, 'workloads.update')} onClick={() => void mutate('/workloads/' + encodeURIComponent(row.id), { method: 'PUT', body: JSON.stringify({ enabled: !row.enabled, version: row.version }) }, 'workloads.update')}>{t(row.enabled ? 'workloadDisable' : 'workloadEnable')}</Button>
      <Button disabled={busy || mutationGuard.denied()} onClick={() => { setError(null); setToken(''); setIssueUnavailable(false); setReviewAcknowledged(false); setListVerified(false); setIssueBlocked(guard.blocked(row.id)); setIssueUncertain(guard.needsReview(row.id)); setSelected(row); }}>{t('workloadCredentialTitle')}</Button>
      <Popconfirm title={t('workloadDeleteConfirm')} description={t('workloadNoVersionDelete')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate('/workloads/' + encodeURIComponent(row.id), { method: 'DELETE' }, 'workloads.delete')}><Button danger disabled={busy || !mutationGuard.canWrite(workloadsScope, 'workloads.delete')}>{t('delete')}</Button></Popconfirm>
    </Space> },
  ];
  return <Card title={t('workloadTitle')} extra={<Space><Button disabled={busy || mutationGuard.denied()} onClick={() => setRevision(x => x + 1)}>{t('refreshView')}</Button><Button type="primary" disabled={busy || !authenticated || !mutationGuard.canWrite(workloadsScope, 'workloads.create')} onClick={() => open('new')}>{t('workloadCreate')}</Button></Space>}>
    <Typography.Paragraph type="secondary">{t('workloadDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} closable={!mutationGuard.denied()} onClose={() => setError(null)} />}
    {review(workloadsScope)}
    {['workloads.create', 'workloads.update', 'workloads.delete'].some(permission => mutationGuard.writeDenied(permission)) && <Alert type="warning" showIcon message={t('workloadWriteDenied')} />}
    <Table<Workload> rowKey="id" columns={columns} dataSource={items} loading={busy} scroll={{ x: 1200 }} />
    <Modal title={t(editing === 'new' ? 'workloadCreate' : 'workloadEdit')} open={editing !== null} onCancel={() => { setEditing(null); form.resetFields(); }} onOk={() => form.submit()} confirmLoading={busy} okButtonProps={{ disabled: !mutationGuard.canWrite(workloadsScope, editing === 'new' ? 'workloads.create' : 'workloads.update') }} okText={t('serverSave')} cancelText={t('cancel')} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Form<WorkloadForm> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true, whitespace: true }]}><Input maxLength={512} /></Form.Item>
        <Form.Item name="kind" label={t('workloadKind')} rules={[{ required: true }]}><Select options={kinds.map(([value, label]) => ({ value, label: t(label) }))} /></Form.Item>
        <Form.Item name="permissions" label={t('workloadPermissions')} extra={t('workloadPermissionsHint')}><Select mode="tags" tokenSeparators={[',']} maxCount={256} /></Form.Item>
        <Typography.Paragraph type="secondary">{t('workloadScopeHint')}</Typography.Paragraph>
        <Form.Item name="all_teams" valuePropName="checked"><Checkbox>{t('workloadAllTeams')}</Checkbox></Form.Item>
        {!allTeams && <Form.Item name="teams" label={t('workloadTeams')}><Select mode="tags" tokenSeparators={[',']} maxCount={256} /></Form.Item>}
        <Form.Item name="all_servers" valuePropName="checked"><Checkbox>{t('workloadAllServers')}</Checkbox></Form.Item>
        {!allServers && <Form.Item name="servers" label={t('workloadServers')}><Select mode="tags" tokenSeparators={[',']} maxCount={256} /></Form.Item>}
        <Form.Item name="enabled" label={t('workloadEnabled')} valuePropName="checked"><Switch /></Form.Item>
      </Form>
    </Modal>
    <Modal title={t('workloadCredentialTitle')} open={selected !== null} closable={!busy} keyboard={!busy} maskClosable={!busy} onCancel={() => { if (!busy) { if (undisclosedId.current) guard.lost(undisclosedId.current); undisclosedId.current = null; setSelected(null); setToken(''); issueForm.resetFields(); } }} footer={null} width={800} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      {selected && review(credentialsScope(selected.id))}
      {['workloads.credentials.create', 'workloads.credentials.revoke'].some(permission => mutationGuard.writeDenied(permission)) && <Alert type="warning" showIcon message={t('workloadWriteDenied')} />}
      <Button disabled={busy || mutationGuard.denied()} onClick={() => setCredentialRevision(value => value + 1)}>{t('refreshView')}</Button>
      {issueUncertain && <Alert type="warning" showIcon message={t('workloadIssueUncertain')} />}
      {issueUncertain && <Checkbox disabled={!listVerified || issueBlocked || busy} checked={reviewAcknowledged} onChange={event => setReviewAcknowledged(event.target.checked)}>{t('workloadIssueReviewed')}</Checkbox>}
      {selected && <><Alert type="warning" showIcon message={t('workloadCredentialDynamicScope')} /><Typography.Paragraph>{t('workloadPermissions')}: {selected.permissions.join(', ') || '—'}<br />{t('workloadTeams')}: {selected.all_teams ? t('workloadAllTeams') : selected.teams?.join(', ') || '—'}<br />{t('workloadServers')}: {selected.all_servers ? t('workloadAllServers') : selected.servers?.join(', ') || '—'}</Typography.Paragraph></>}
      {token && <Alert type="warning" showIcon message={t('workloadTokenOnce')} description={<Space orientation="vertical"><Typography.Text code copyable>{token}</Typography.Text><Button onClick={() => { undisclosedId.current = null; setToken(''); }}>{t('workloadTokenDismiss')}</Button></Space>} />}
      <Form<IssueForm> form={issueForm} layout="vertical" onFinish={issue} initialValues={{ ttl_seconds: 2592000 }}>
        <Form.Item name="name" label={t('workloadCredentialName')} rules={[{ required: true, whitespace: true }]}><Input maxLength={255} /></Form.Item>
        <Form.Item name="ttl_seconds" label={t('workloadCredentialTtl')} rules={[{ required: true, type: 'number', min: 1, max: 315360000 }]}><InputNumber min={1} max={315360000} precision={0} /></Form.Item>
        <Button htmlType="submit" type="primary" disabled={busy || issueBlocked || issueUnavailable || !listVerified || Boolean(token) || (issueUncertain && !reviewAcknowledged) || !selected?.enabled || !mutationGuard.canWrite(credentialsScope(selected?.id ?? ''), 'workloads.credentials.create')}>{t('workloadCredentialCreate')}</Button>
      </Form>
      <Table<Credential> rowKey="id" dataSource={credentials} pagination={false} columns={[
        { title: t('workloadCredentialName'), dataIndex: 'name' },
        { title: t('workloadCredentialExpiry'), dataIndex: 'expires_at', render: (value: number) => new Date(value * 1000).toLocaleString(locale) },
        { title: t('workloadCredentialRevoked'), key: 'state', render: (_: unknown, value: Credential) => t(value.revoked_at !== null ? 'workloadCredentialRevoked' : value.expires_at <= Date.now() / 1000 ? 'workloadCredentialExpired' : 'workloadCredentialActive') },
        { title: t('actions'), key: 'action', render: (_: unknown, value: Credential) => <Popconfirm title={t('workloadCredentialRevokeConfirm')} okText={t('workloadCredentialRevoke')} cancelText={t('cancel')} onConfirm={() => mutate('/workloads/' + encodeURIComponent(value.workload_id) + '/credentials/' + encodeURIComponent(value.id), { method: 'DELETE' }, 'workloads.credentials.revoke', true)}><Button disabled={busy || value.revoked_at !== null || !mutationGuard.canWrite(credentialsScope(value.workload_id), 'workloads.credentials.revoke')} danger>{t('workloadCredentialRevoke')}</Button></Popconfirm> },
      ]} />
    </Modal>
  </Card>;
}
