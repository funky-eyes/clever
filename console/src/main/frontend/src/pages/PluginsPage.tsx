import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Table, Tag, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { createRequestScope, type RequestScope } from '../request-scope';
import { bindingRequest, type BindingForm, type BindingKind } from '../plugin-data';
import { ApiHttpError } from '../api-error';
import { pluginWriteGuard } from '../plugin-write-guard';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; t: (key: MessageKey) => string };
type Plugin = { name: string; mode: string; status: string; hooks: string[]; description: string };
type Binding = { id: string; team_id: string; tool_name?: string; agent_name?: string; plugin_id: string; mode: string; priority: number; config: unknown };
const urls: Record<BindingKind, string> = { tool: '/v1/tools/plugin_bindings', agent: '/v1/a2a-agents/plugin-bindings' };
const modes = ['enforce', 'enforce_ignore_error', 'permissive', 'disabled'].map(value => ({ value, label: value }));
const aborted = (e: unknown) => e instanceof DOMException && e.name === 'AbortError';
const message = (e: unknown) => e instanceof Error ? e.message : String(e);
const bindingDomain = (team: string, kind: BindingKind) => JSON.stringify([kind, team]);
const globalDomain = 'global';

export function PluginsPage({ api, t }: Props) {
  const [plugins, setPlugins] = useState<Plugin[]>([]);
  const [globalEnabled, setGlobalEnabled] = useState<boolean | null>(null);
  const [team, setTeam] = useState('');
  const [selectedTeam, setSelectedTeam] = useState('');
  const [kind, setKind] = useState<BindingKind>('tool');
  const [bindings, setBindings] = useState<Binding[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  const [form] = Form.useForm<BindingForm>();
  const scopeRef = useRef<RequestScope | null>(null);
  const inFlight = useRef(false);
  const currentWrite = useRef<string | null>(null);
  const guard = pluginWriteGuard(api);
  const [, setGuardRevision] = useState(0);
  const repaint = () => setGuardRevision(value => value + 1);
  const deny = useCallback((e: unknown, domain: string, writing: boolean) => {
    if (!(e instanceof ApiHttpError) || (e.status !== 401 && e.status !== 403)) return false;
    if (e.status === 401) {
      guard.denySession(); setPlugins([]); setGlobalEnabled(null); setBindings([]); setSelectedTeam(''); setOpen(false); form.resetFields();
    } else {
      if (writing) guard.denyWrite(domain); else guard.denyRead(domain);
      if (domain === globalDomain) { setPlugins([]); setGlobalEnabled(null); }
      else { setBindings([]); setSelectedTeam(''); setOpen(false); form.resetFields(); }
    }
    setError(t('pluginsAccessLost'));
    return true;
  }, [guard, form, t]);
  const loadPlugins = useCallback(async (scope: RequestScope) => {
    const epoch = guard.readStarted(globalDomain);
    const result = await scope.request('/v1/plugins') as { plugins: Plugin[]; plugins_globally_enabled: boolean };
    scope.ensureActive();
    if (!result || !Array.isArray(result.plugins) || typeof result.plugins_globally_enabled !== 'boolean' ||
        result.plugins.some(row => !row || typeof row.name !== 'string' || typeof row.mode !== 'string' ||
          typeof row.status !== 'string' || !Array.isArray(row.hooks) || row.hooks.some(hook => typeof hook !== 'string'))) {
      throw new TypeError('Invalid plugin response');
    }
    if (!guard.readFinished(globalDomain, epoch)) return;
    setPlugins(result.plugins); setGlobalEnabled(result.plugins_globally_enabled);
  }, [guard]);
  const loadBindings = useCallback(async (scope: RequestScope, teamId: string, target: BindingKind) => {
    if (!teamId.trim()) return;
    const epoch = guard.readStarted(bindingDomain(teamId, target));
    const result = await scope.request(urls[target] + '/' + encodeURIComponent(teamId)) as { bindings: Binding[] };
    scope.ensureActive();
    if (!result || !Array.isArray(result.bindings) || result.bindings.some(row => !row || row.team_id !== teamId ||
        typeof row.id !== 'string' || typeof row.plugin_id !== 'string' || typeof row.mode !== 'string' ||
        typeof row.priority !== 'number' || typeof (target === 'tool' ? row.tool_name : row.agent_name) !== 'string')) {
      throw new TypeError('Invalid binding response');
    }
    if (!guard.readFinished(bindingDomain(teamId, target), epoch)) return;
    setBindings(result.bindings); setSelectedTeam(teamId);
  }, [guard]);
  useEffect(() => {
    const scope = createRequestScope(api); scopeRef.current = scope;
    setError(guard.denied() ? t('pluginsAccessLost') : ''); setPlugins([]); setGlobalEnabled(null); setBindings([]); setSelectedTeam(''); setTeam(''); setOpen(false); setBusy(true);
    form.resetFields();
    if (!guard.denied()) {
      inFlight.current = true;
      void loadPlugins(scope).catch(e => { if (scope.isActive() && !aborted(e) && !deny(e, globalDomain, false)) setError(message(e)); })
        .finally(() => { if (scope.isActive()) { inFlight.current = false; setBusy(false); } });
    } else setBusy(false);
    return () => {
      if (currentWrite.current) { guard.unknown(currentWrite.current); currentWrite.current = null; }
      inFlight.current = false; scope.dispose(); if (scopeRef.current === scope) scopeRef.current = null;
    };
  }, [api, loadPlugins, form, guard, deny, t]);
  async function run(domain: string, action: (scope: RequestScope) => Promise<void>) {
    const scope = scopeRef.current; if (!scope || !scope.isActive() || inFlight.current || guard.denied()) return;
    inFlight.current = true;
    setBusy(true); setError('');
    try { await action(scope); } catch (e) { if (scope.isActive() && !aborted(e) && !deny(e, domain, false)) setError(message(e)); }
    finally { if (scope.isActive()) { inFlight.current = false; setBusy(false); repaint(); } }
  }
  async function write(domain: string, action: (scope: RequestScope) => Promise<void>, reload: (scope: RequestScope) => Promise<void>) {
    const scope = scopeRef.current;
    if (!scope || !scope.isActive() || inFlight.current || !guard.begin(domain)) return;
    inFlight.current = true; currentWrite.current = domain; setBusy(true); setError(''); repaint();
    try {
      await action(scope); scope.ensureActive(); guard.accepted(domain);
      await reload(scope); scope.ensureActive(); currentWrite.current = null;
    } catch (e) {
      if (scope.isActive()) {
        guard.unknown(domain); currentWrite.current = null;
        if (!deny(e, domain, true)) {
          setError(t('pluginsWriteUnknown'));
          try { await reload(scope); } catch (readError) { if (scope.isActive()) deny(readError, domain, false); }
        }
      }
    } finally { if (scope.isActive()) { inFlight.current = false; setBusy(false); repaint(); } }
  }
  const selectedDomain = bindingDomain(selectedTeam, kind);
  function review(domain: string) {
    return guard.needsReview(domain) && <Space orientation="vertical">
      <Alert type="warning" showIcon message={t('pluginsWriteUnknown')} />
      <Checkbox disabled={busy || guard.blocked(domain)} checked={guard.acknowledged(domain)} onChange={event => { guard.acknowledge(domain, event.target.checked); repaint(); }}>{t('pluginsReviewed')}</Checkbox>
    </Space>;
  }

  return <Space orientation="vertical" size="large" style={{ width: '100%' }}>
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError('')} />}
    <Card title={t('pluginsTitle')} extra={<Space>{globalEnabled !== null && <Tag color={globalEnabled ? 'green' : 'default'}>{t('pluginsGlobal')}: {t(globalEnabled ? 'catalogEnabled' : 'catalogDisabled')}</Tag>}
      <Popconfirm title={t('pluginsManageHint')} onConfirm={() => write(globalDomain, async scope => {
        await scope.request('/admin/plugins', { method: 'PUT', body: JSON.stringify({ enabled: !globalEnabled }) });
      }, loadPlugins)} okText={t('catalogSave')} cancelText={t('cancel')}><Button disabled={busy || globalEnabled === null || !guard.canWrite(globalDomain)} loading={busy}>{t(globalEnabled ? 'catalogDisabled' : 'catalogEnabled')}</Button></Popconfirm>
      <Button disabled={guard.denied()} loading={busy} onClick={() => void run(globalDomain, scope => loadPlugins(scope))}>{t('refreshView')}</Button></Space>}>
      <Typography.Paragraph type="secondary">{t('pluginsDescription')}</Typography.Paragraph>
      {guard.writeDenied(globalDomain) && <Alert type="warning" showIcon message={t('pluginsWriteDenied')} />}
      {review(globalDomain)}
      <Table<Plugin> rowKey="name" dataSource={plugins} columns={[
        { title: t('name'), dataIndex: 'name' }, { title: t('identityDescriptionField'), dataIndex: 'description' },
        { title: t('pluginsHooks'), render: (_: unknown, row: Plugin) => row.hooks.join(', ') },
        { title: t('catalogStatus'), dataIndex: 'status' },
        { title: t('pluginsMode'), render: (_: unknown, row: Plugin) => <Select value={row.mode} options={modes} style={{minWidth: 160}} disabled={busy || !guard.canWrite(globalDomain)}
          onChange={value => void write(globalDomain, async scope => { await scope.request('/admin/plugins/' + encodeURIComponent(row.name), {
            method:'PUT', body:JSON.stringify({ mode:value }) }); }, loadPlugins)} /> },
      ]} />
    </Card>
    <Card title={t('pluginsBindings')} extra={<Button type="primary" disabled={!selectedTeam || busy || !guard.canWrite(selectedDomain)} onClick={() => {
      form.setFieldsValue({ target:'', plugin_id:'', mode:'enforce', priority:50, config:'{}', on_error:'fail' }); setOpen(true);
    }}>{t('pluginsAddBinding')}</Button>}>
      <Typography.Paragraph type="secondary">{t('pluginsTeamRequired')}</Typography.Paragraph>
      {selectedTeam && review(selectedDomain)}
      {selectedTeam && guard.writeDenied(selectedDomain) && <Alert type="warning" showIcon message={t('pluginsWriteDenied')} />}
      <Space wrap><Input disabled={busy} value={team} aria-label={t('teamId')} placeholder={t('teamId')} onChange={event => {
        setTeam(event.target.value); setSelectedTeam(''); setBindings([]);
      }} /><Select disabled={busy} value={kind} options={[{value:'tool',label:t('tools')},{value:'agent',label:t('pluginsAgent')}]} onChange={value => {
        setKind(value); setSelectedTeam(''); setBindings([]);
      }} /><Button disabled={!team.trim() || guard.denied()} loading={busy} onClick={() => void run(bindingDomain(team.trim(), kind), scope => loadBindings(scope, team.trim(), kind))}>{t('refreshView')}</Button></Space>
      <Table<Binding> rowKey="id" dataSource={bindings} columns={[
        { title: t('pluginsTarget'), render: (_: unknown, row: Binding) => row.tool_name ?? row.agent_name },
        { title: t('pluginsPlugin'), dataIndex: 'plugin_id' }, { title: t('pluginsMode'), dataIndex: 'mode' },
        { title: t('pluginsPriority'), dataIndex: 'priority' },
        { title: t('pluginsConfig'), render: (_: unknown, row: Binding) => <Typography.Text code>{JSON.stringify(row.config)}</Typography.Text> },
        { title: t('actions'), render: (_: unknown, row: Binding) => <Popconfirm title={t('pluginsDeleteBinding')}
          okText={t('delete')} cancelText={t('cancel')} onConfirm={() => write(selectedDomain, async scope => {
            await scope.request(urls[kind] + '/' + encodeURIComponent(row.id), { method:'DELETE' });
          }, scope => loadBindings(scope, selectedTeam, kind))}><Button danger disabled={busy || !guard.canWrite(selectedDomain)}>{t('delete')}</Button></Popconfirm> },
      ]} />
    </Card>
    <Modal open={open} title={t('pluginsAddBinding')} onCancel={() => {setOpen(false);form.resetFields();}}
      onOk={() => form.submit()} okText={t('catalogSave')} cancelText={t('cancel')} confirmLoading={busy} okButtonProps={{ disabled: !guard.canWrite(selectedDomain) }}>
      {error && <Alert type="error" showIcon message={error} />}
      <Typography.Paragraph>{t('teamId')}: {selectedTeam}</Typography.Paragraph>
      <Form<BindingForm> form={form} layout="vertical" onFinish={values => {
        let body: ReturnType<typeof bindingRequest>;
        try { body = bindingRequest(kind, selectedTeam, values); } catch (e) { setError(message(e)); return; }
        void write(selectedDomain, async scope => {
          await scope.request(body.path, { method:'POST', body: JSON.stringify(body.body) });
          scope.ensureActive(); setOpen(false); form.resetFields();
        }, scope => loadBindings(scope, selectedTeam, kind));
      }}>
        <Form.Item name="target" label={t('pluginsTarget')} rules={[{ required:true }]}><Input /></Form.Item>
        <Form.Item name="plugin_id" label={t('pluginsPlugin')} rules={[{ required:true }]}><Select showSearch options={plugins.map(plugin => ({value:plugin.name,label:plugin.name}))} /></Form.Item>
        <Form.Item name="mode" label={t('pluginsMode')} rules={[{ required:true }]}><Select options={modes.filter(option => option.value !== 'enforce_ignore_error')} /></Form.Item>
        <Form.Item name="priority" label={t('pluginsPriority')} rules={[{ required:true }]}><InputNumber min={1} max={1000} precision={0} /></Form.Item>
        <Form.Item name="config" label={t('pluginsConfig')} extra={t('pluginsConfigHint')} rules={[{ required:true }]}><Input.TextArea rows={4} style={{ fontFamily: 'monospace' }} /></Form.Item>
        {kind === 'agent' && <Form.Item name="on_error" label={t('pluginsOnError')}><Select options={['fail','ignore','disable'].map(value => ({value,label:value}))} /></Form.Item>}
      </Form>
    </Modal>
  </Space>;
}
