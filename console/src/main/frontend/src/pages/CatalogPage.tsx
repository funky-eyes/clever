import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Collapse, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table, Tabs, Tag, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { ToolInvoke } from './ToolInvoke';
import { createRequestScope, type RequestScope } from '../request-scope';
import { ApiHttpError } from '../api-error';
import { catalogImportGuard, readOpenApiImportResult } from '../catalog-import-guard';
import { catalogPayload, parseJsonShape, readCatalog, readPromptArguments, toolInvocationTarget, type CatalogEntry, type CatalogForm, type CatalogKind } from '../catalog-data';
import { MapEntriesEditor } from '../map-entries-editor';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; t: (key: MessageKey) => string };
const pretty = (value: unknown, fallback: string) => value == null ? fallback : JSON.stringify(value, null, 2);
const errorText = (error: unknown) => error instanceof Error ? error.message : String(error);
const isAbort = (error: unknown) => error instanceof DOMException && error.name === 'AbortError';

export function CatalogPage({ api, t }: Props) {
  const [kind, setKind] = useState<CatalogKind>('tools');
  const [rows, setRows] = useState<CatalogEntry[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [editing, setEditing] = useState<CatalogEntry | null | undefined>(undefined);
  const [invokeTarget, setInvokeTarget] = useState<{ api: Api; tool: { name: string; inputSchema: object } } | null>(null);
  const [preview, setPreview] = useState<CatalogEntry | null>(null);
  const [previewInput, setPreviewInput] = useState('{}');
  const [previewResult, setPreviewResult] = useState('');
  const [importOpen, setImportOpen] = useState(false);
  const [importSpec, setImportSpec] = useState('');
  const [importBase, setImportBase] = useState('');
  const [importResult, setImportResult] = useState('');
  const [importBlocked, setImportBlocked] = useState(() => catalogImportGuard.blocked());
  const [importUnknown, setImportUnknown] = useState(() => catalogImportGuard.needsReview());
  const [importReviewReady, setImportReviewReady] = useState(() => catalogImportGuard.reviewReady());
  const [importStorageAvailable, setImportStorageAvailable] = useState(() => catalogImportGuard.storageAvailable());
  const [readDenied, setReadDenied] = useState(false);
  const [deniedWrites, setDeniedWrites] = useState<Set<string>>(() => new Set());
  const [form] = Form.useForm<CatalogForm>();
  const visibility = Form.useWatch('visibility', form);
  const scopeRef = useRef<RequestScope | null>(null);
  const pendingImport = useRef<number | null>(null);
  const accessEpoch = useRef(0);
  const denied = (key: string) => deniedWrites.has(kind + ':' + key);
  function syncImportGuard() {
    setImportBlocked(catalogImportGuard.blocked()); setImportUnknown(catalogImportGuard.needsReview());
    setImportReviewReady(catalogImportGuard.reviewReady()); setImportStorageAvailable(catalogImportGuard.storageAvailable());
  }
  function clearReadAccess() {
    accessEpoch.current++; setReadDenied(true); setRows([]); setEditing(undefined); setPreview(null); setInvokeTarget(null);
    setImportOpen(false); setPreviewInput('{}'); setPreviewResult(''); setImportSpec(''); setImportBase(''); setImportResult(''); form.resetFields();
  }
  const load = useCallback(async (scope: RequestScope, preserveError = false) => {
    if (!scope.isActive()) return;
    const epoch = accessEpoch.current;
    const importEpoch = catalogImportGuard.readStarted();
    setBusy(true); if (!preserveError) setError('');
    try {
      const result = await scope.request('/' + kind + '?include_inactive=true'); scope.ensureActive();
      const entries = readCatalog(result);
      if (epoch !== accessEpoch.current) return;
      setReadDenied(false); setRows(entries);
      if (kind === 'tools') { catalogImportGuard.listLoaded(importEpoch); syncImportGuard(); }
    }
    catch (e) { if (scope.isActive() && !isAbort(e)) { if (e instanceof ApiHttpError && (e.status === 401 || e.status === 403)) clearReadAccess(); setError(errorText(e)); } }
    finally { if (scope.isActive()) setBusy(false); }
  }, [kind]);
  useLayoutEffect(() => {
    const scope = createRequestScope(api);
    scopeRef.current = scope;
    accessEpoch.current++; setReadDenied(false); if (kind === 'tools') catalogImportGuard.resetListReview(); syncImportGuard();
    setRows([]); setEditing(undefined); setPreview(null); setInvokeTarget(null); setImportOpen(false);
    setPreviewInput('{}'); setPreviewResult(''); setImportSpec(''); setImportBase(''); setImportResult('');
    form.resetFields(); setBusy(false);
    void load(scope);
    return () => { if (pendingImport.current !== null) { catalogImportGuard.unknown(pendingImport.current); pendingImport.current = null; } scope.dispose(); if (scopeRef.current === scope) scopeRef.current = null; };
  }, [api, kind, load, form]);
  useLayoutEffect(() => { setDeniedWrites(new Set()); }, [api]);

  async function writeFailure(e: unknown, scope: RequestScope, key: string) {
    if (!scope.isActive() || isAbort(e)) return;
    if (e instanceof ApiHttpError && e.status === 401) { clearReadAccess(); setError(errorText(e)); return; }
    if (e instanceof ApiHttpError && (e.status === 403 || e.status === 409)) {
      if (e.status === 403) setDeniedWrites(previous => new Set(previous).add(kind + ':' + key));
      setEditing(undefined); setPreview(null); form.resetFields();
      setError(e.status === 409 ? t('catalogVersionConflict') : errorText(e));
      await load(scope, true); return;
    }
    if (e instanceof Error && e.message === 'invalid_headers') { setError(t('gatewayInvalidHeaders')); return; }
    if (e instanceof Error && e.message === 'invalid_prompt_arguments') { setError(t('catalogArgumentInvalid')); return; }
    setError(errorText(e));
  }

  async function edit(row?: CatalogEntry) {
    const scope = scopeRef.current; if (!scope || !scope.isActive()) return;
    setBusy(true); setError('');
    try {
      const detail = row ? await scope.request('/' + kind + '/' + encodeURIComponent(row.id)) as Record<string, unknown> : {};
      scope.ensureActive();
      if (row && (typeof detail.version !== 'number' || !Number.isInteger(detail.version))) throw new TypeError('Invalid catalog version');
      const headerNames = detail.headers && typeof detail.headers === 'object' && !Array.isArray(detail.headers)
        ? Object.keys(detail.headers as Record<string, unknown>) : [];
      form.setFieldsValue({
        name: String(detail.name ?? ''), description: String(detail.description ?? ''),
        visibility: String(detail.visibility ?? 'private'), team_id: String(detail.team_id ?? ''),
        enabled: detail.enabled !== false, url: String(detail.url ?? ''),
        request_type: String(detail.request_type ?? 'POST'), input_schema: pretty(detail.inputSchema, '{"type":"object"}'),
        headers: '',
        header_entries: headerNames.map(name => ({ name, value: '', original_name: name })),
        header_removals: [], replace_headers: false,
        uri: String(detail.uri ?? ''), mime_type: String(detail.mimeType ?? ''),
        content: String(detail.content ?? ''), template: String(detail.template ?? ''),
        prompt_arguments: kind === 'prompts' ? readPromptArguments(detail.arguments ?? []) : [],
      });
      setEditing(row ? { ...row, version: detail.version as number } : null);
    } catch (e) { await writeFailure(e, scope, 'edit:' + (row?.id ?? 'new')); }
    finally { if (scope.isActive()) setBusy(false); }
  }
  async function save(values: CatalogForm) {
    const scope = scopeRef.current; if (!scope || !scope.isActive()) return;
    setBusy(true); setError('');
    try {
      const payload = catalogPayload(kind, values, editing?.version);
      await scope.request('/' + kind + (editing ? '/' + encodeURIComponent(editing.id) : ''), {
        method: editing ? 'PUT' : 'POST', body: JSON.stringify(payload),
      });
      scope.ensureActive(); setEditing(undefined); form.resetFields(); await load(scope);
    } catch (e) { await writeFailure(e, scope, editing ? 'edit:' + editing.id : 'create'); }
    finally { if (scope.isActive()) setBusy(false); }
  }
  async function remove(row: CatalogEntry) {
    const scope = scopeRef.current; if (!scope || !scope.isActive()) return;
    setBusy(true); setError('');
    try { await scope.request('/' + kind + '/' + encodeURIComponent(row.id), { method: 'DELETE' }); await load(scope); }
    catch (e) { await writeFailure(e, scope, 'delete:' + row.id); }
    finally { if (scope.isActive()) setBusy(false); }
  }
  async function runPreview() {
    const scope = scopeRef.current; if (!scope || !scope.isActive() || !preview) return;
    setBusy(true); setError('');
    try {
      const result = await scope.request('/tools/preview/' + encodeURIComponent(preview.name), {
        method: 'POST', body: JSON.stringify({ arguments: parseJsonShape(previewInput, 'object') }),
      });
      scope.ensureActive(); setPreviewResult(pretty(result, ''));
    } catch (e) { await writeFailure(e, scope, 'preview:' + preview.id); }
    finally { if (scope.isActive()) setBusy(false); }
  }
  async function importOpenApi(dryRun: boolean) {
    const scope = scopeRef.current; if (!scope || !scope.isActive() || (!dryRun && (catalogImportGuard.blocked() || denied('openapi')))) return;
    setBusy(true); setError('');
    let issue: number | null = null;
    try {
      const spec = parseJsonShape(importSpec, 'object');
      if (!dryRun) { issue = catalogImportGuard.begin(); if (issue === null) { syncImportGuard(); return; } pendingImport.current = issue; syncImportGuard(); }
      const result = readOpenApiImportResult(await scope.request('/tools/import-openapi', { method: 'POST', body: JSON.stringify({
        spec, ...(importBase.trim() ? { base_url: importBase.trim() } : {}), dry_run: dryRun,
      }) }), dryRun);
      scope.ensureActive();
      if (issue !== null) { catalogImportGuard.complete(issue); pendingImport.current = null; syncImportGuard(); }
      setImportResult(pretty(result, '')); if (!dryRun) await load(scope);
    } catch (e) {
      if (issue !== null) { catalogImportGuard.unknown(issue); if (scope.isActive()) { pendingImport.current = null; syncImportGuard(); } }
      if (scope.isActive() && !isAbort(e)) {
        if (issue !== null) { setImportResult(''); setError(t('catalogImportUnknown')); }
        if (e instanceof ApiHttpError && (e.status === 401 || e.status === 403 || e.status === 409)) { setImportOpen(false); await writeFailure(e, scope, 'openapi'); }
        else if (issue === null) setError(errorText(e));
        else await load(scope, true);
      }
    }
    finally { if (scope.isActive()) setBusy(false); }
  }
  const items = (['tools', 'resources', 'prompts'] as const).map(value => ({ key: value, label: t(value), disabled: busy }));
  return <Card title={t(kind)} extra={<Space><Button onClick={() => { setInvokeTarget(null); const scope = scopeRef.current; if (scope) void load(scope); }} loading={busy}>{t('refreshView')}</Button>
    {kind === 'tools' && <Button disabled={busy || readDenied || denied('openapi')} onClick={() => { setImportResult(''); setImportOpen(true); }}>{t('catalogImport')}</Button>}
    <Button type="primary" disabled={busy || readDenied || denied('create')} onClick={() => void edit()}>{t('catalogNew')}</Button></Space>}>
    <Typography.Paragraph type="secondary">{t('catalogDescription')}</Typography.Paragraph>
    <Tabs activeKey={kind} items={items} onChange={value => { setInvokeTarget(null); setRows([]); setError(''); setKind(value as CatalogKind); }} />
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError('')} />}
    {!importStorageAvailable && kind === 'tools' && <Alert type="error" showIcon message={t('catalogImportStorageUnavailable')} />}
    {importUnknown && kind === 'tools' && <Space orientation="vertical"><Alert type="warning" showIcon message={t('catalogImportUnknown')} /><Checkbox disabled={!importStorageAvailable || !importReviewReady || busy} onChange={event => { if (event.target.checked) { catalogImportGuard.acknowledge(); syncImportGuard(); } }}>{t('catalogImportReviewed')}</Checkbox></Space>}
    <Table<CatalogEntry> rowKey="id" dataSource={rows} loading={busy} columns={[
      { title: t('name'), dataIndex: 'name' },
      ...(kind === 'resources' ? [{ title: t('catalogUri'), dataIndex: 'uri' }] : []),
      { title: t('catalogSource'), render: (_: unknown, row: CatalogEntry) => <Tag>{t(row.gateway_id === null ? 'catalogLocal' : 'catalogFederated')}</Tag> },
      { title: t('catalogStatus'), render: (_: unknown, row: CatalogEntry) => t(row.enabled ? 'catalogEnabled' : 'catalogDisabled') },
      { title: t('actions'), render: (_: unknown, row: CatalogEntry) => <Space>
        {kind === 'tools' && <><Button disabled={busy || readDenied || denied('preview:' + row.id)} onClick={() => { setPreview(row); setPreviewInput('{}'); setPreviewResult(''); }}>{t('catalogPreview')}</Button>
          {toolInvocationTarget(row) ? <Button disabled={busy} onClick={() => {
            const tool = toolInvocationTarget(row); if (tool) setInvokeTarget({ api, tool });
          }}>{t('toolInvokeExecute')}</Button> : <><Button disabled>{t('toolInvokeExecute')}</Button><Typography.Text type="secondary">{t('catalogExecuteUnavailable')}</Typography.Text></>}</>}

        {row.gateway_id === null && <><Button disabled={busy || readDenied || denied('edit:' + row.id)} onClick={() => void edit(row)}>{t('catalogEdit')}</Button>
          <Popconfirm title={t('catalogDeleteConfirm')} onConfirm={() => remove(row)} okText={t('delete')} cancelText={t('cancel')}>
            <Button danger disabled={busy || readDenied || denied('delete:' + row.id)}>{t('delete')}</Button></Popconfirm></>}
      </Space> },
    ]} />
    {kind === 'tools' && invokeTarget?.api === api && <ToolInvoke api={api} t={t} tool={invokeTarget.tool} onClose={() => setInvokeTarget(null)} />}
    <Modal open={editing !== undefined} title={t(editing ? 'catalogEdit' : 'catalogNew')} onCancel={() => { setEditing(undefined); form.resetFields(); }}
      onOk={() => form.submit()} okText={t('catalogSave')} cancelText={t('cancel')} confirmLoading={busy} destroyOnHidden>
      <>{error && <Alert type="error" showIcon message={error} />}<Form<CatalogForm> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="description" label={t('identityDescriptionField')}><Input.TextArea /></Form.Item>
        <Form.Item name="visibility" label={t('visibility')} rules={[{ required: true }]}><Select options={(['private','team','public'] as const).map(value => ({ value, label: t(value) }))} /></Form.Item>
        {visibility === 'team' && <Form.Item name="team_id" label={t('teamId')} rules={[{ required: true }]}><Input /></Form.Item>}
        <Form.Item name="enabled" label={t('catalogStatus')} valuePropName="checked"><Switch /></Form.Item>
        {kind === 'tools' && <><Form.Item name="url" label={t('catalogUrl')} rules={[{ required: true }]}><Input /></Form.Item>
          <Form.Item name="request_type" label={t('catalogMethod')}><Select options={['GET','POST','PUT','PATCH','DELETE'].map(value => ({value,label:value}))} /></Form.Item>
          <Form.Item name="input_schema" label={t('catalogSchema')} extra={t('catalogSchemaHint')} rules={[{ required: true }]}><Input.TextArea rows={4} style={{ fontFamily: 'monospace' }} /></Form.Item>
          <Form.Item label={t('catalogHeaders')} extra={t('catalogHeadersHint')}>
            <MapEntriesEditor
              form={form}
              listField="header_entries"
              replaceField="replace_headers"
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
          </Form.Item></>}
        {kind === 'resources' && <><Form.Item name="uri" label={t('catalogUri')} rules={[{ required: true }]}><Input /></Form.Item>
          <Form.Item name="mime_type" label={t('catalogMimeType')}><Input /></Form.Item>
          <Form.Item name="content" label={t('catalogContent')}><Input.TextArea rows={4} /></Form.Item></>}
        {kind === 'prompts' && <><Form.Item name="template" label={t('catalogTemplate')} rules={[{ required: true }]}><Input.TextArea rows={4} /></Form.Item>
          <Form.Item label={t('catalogArguments')}>
            <Form.List
              name="prompt_arguments"
              rules={[{
                validator: async (_, rows: Array<{ name?: string }> | undefined) => {
                  const names = (rows ?? []).map(argument => argument.name?.trim().toLowerCase()).filter(Boolean);
                  if (new Set(names).size !== names.length) throw new Error(t('catalogArgumentInvalid'));
                },
              }]}
            >
              {(fields, { add, remove }, { errors }) => (
                <Space orientation="vertical" size="small" style={{ width: '100%' }}>
                  {fields.map(({ key, name, ...restField }) => (
                    <Space.Compact block key={key}>
                      <Form.Item {...restField} name={[name, 'name']} rules={[{ required: true, whitespace: true, message: t('catalogArgumentInvalid') }]} style={{ width: '25%', marginBottom: 0 }}>
                        <Input placeholder={t('catalogArgumentName')} />
                      </Form.Item>
                      <Form.Item {...restField} name={[name, 'title']} style={{ width: '25%', marginBottom: 0 }}>
                        <Input placeholder={t('catalogArgumentTitle')} />
                      </Form.Item>
                      <Form.Item {...restField} name={[name, 'description']} style={{ flex: 1, marginBottom: 0 }}>
                        <Input placeholder={t('catalogArgumentDescription')} />
                      </Form.Item>
                      <Form.Item {...restField} name={[name, 'required']} valuePropName="checked" style={{ marginBottom: 0 }}>
                        <Checkbox>{t('catalogArgumentRequired')}</Checkbox>
                      </Form.Item>
                      <Button htmlType="button" danger onClick={() => remove(name)}>{t('delete')}</Button>
                    </Space.Compact>
                  ))}
                  <Button htmlType="button" onClick={() => add({ name: '', title: '', description: '', required: false })}>{t('catalogArgumentAdd')}</Button>
                  <Form.ErrorList errors={errors} />
                </Space>
              )}
            </Form.List>
          </Form.Item></>}
      </Form></>
    </Modal>
    <Modal open={!!preview} title={t('catalogPreview')} onCancel={() => setPreview(null)} onOk={() => void runPreview()}
      okText={t('catalogPreview')} cancelText={t('cancel')} confirmLoading={busy}>
      {error && <Alert type="error" showIcon message={error} />}
      {preview !== null && preview.inputSchema !== null && typeof preview.inputSchema === 'object' && !Array.isArray(preview.inputSchema)
        && <Collapse size="small" items={[{ key: 'schema', label: t('toolInvokeSchema'), children: <pre style={{ overflow: 'auto', whiteSpace: 'pre-wrap', fontFamily: 'monospace' }}>{JSON.stringify(preview.inputSchema, null, 2)}</pre> }]} />}
      <Typography.Paragraph>{t('catalogPreviewArguments')}</Typography.Paragraph>
      <Typography.Paragraph type="secondary">{t('catalogPreviewArgumentsHint')}</Typography.Paragraph>
      <Input.TextArea value={previewInput} onChange={event => setPreviewInput(event.target.value)} rows={4} style={{ fontFamily: 'monospace' }} />
      {previewResult && <><Typography.Paragraph>{t('catalogPreviewResult')}</Typography.Paragraph><pre style={{overflow:'auto'}}>{previewResult}</pre></>}
    </Modal>
    <Modal open={importOpen} title={t('catalogImport')} onCancel={() => { if (!busy) setImportOpen(false); }} closable={!busy} maskClosable={!busy} keyboard={!busy} footer={<Space>
      <Button onClick={() => void importOpenApi(true)} loading={busy}>{t('catalogPreview')}</Button>
      <Button type="primary" disabled={importBlocked || readDenied || denied('openapi')} onClick={() => void importOpenApi(false)} loading={busy}>{t('catalogImport')}</Button></Space>}>
      {error && <Alert type="error" showIcon message={error} />}
      {!importStorageAvailable && <Alert type="error" showIcon message={t('catalogImportStorageUnavailable')} />}
      {importUnknown && <Space orientation="vertical"><Alert type="warning" showIcon message={t('catalogImportUnknown')} /><Button disabled={busy} onClick={() => { const scope = scopeRef.current; if (scope) void load(scope, true); }}>{t('refreshView')}</Button><Checkbox disabled={!importStorageAvailable || !importReviewReady || busy} onChange={event => { if (event.target.checked) { catalogImportGuard.acknowledge(); syncImportGuard(); } }}>{t('catalogImportReviewed')}</Checkbox></Space>}
      <Typography.Paragraph>{t('catalogImportDocument')}</Typography.Paragraph>
      <Typography.Paragraph type="secondary">{t('catalogImportDocumentHint')}</Typography.Paragraph>
      <Input.TextArea value={importSpec} onChange={event => setImportSpec(event.target.value)} rows={6} style={{ fontFamily: 'monospace' }} />
      <Typography.Paragraph>{t('catalogImportBaseUrl')}</Typography.Paragraph><Input value={importBase} onChange={event => setImportBase(event.target.value)} />
      {importResult && <><Typography.Paragraph>{t('catalogImportResult')}</Typography.Paragraph><pre style={{overflow:'auto'}}>{importResult}</pre></>}
    </Modal>
  </Card>;
}
