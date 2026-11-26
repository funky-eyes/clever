import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Form, Input, Popconfirm, Select, Space, Typography, Upload } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import { buildConfigurationImport, exportTypes, hasCompletedAt, importTypes, importApplyGuard, isTerminalImport, parseObject, readConfigurationExport, readImportResult, readImportResultForMode, type ConflictStrategy, type ImportResult, type Selections } from '../import-export-data';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };
const MAX_FILE_SIZE = 2 * 1024 * 1024;
const statusKeys: Record<string, MessageKey> = { validated: 'configStatusValidated', failed: 'configStatusFailed', running: 'configStatusRunning', completed: 'configStatusCompleted', completed_with_errors: 'configStatusPartial' };
const exportTypeKeys: Record<(typeof exportTypes)[number], MessageKey> = {
  gateways: 'gateway', servers: 'serversTitle', tools: 'tools', resources: 'resources', prompts: 'prompts', roots: 'rootsTitle',
};
const selectionTypeKeys: Record<(typeof importTypes)[number], MessageKey> = {
  ...exportTypeKeys, a2a_agents: 'a2aTitle', grpc_services: 'grpcTitle',
};
type SelectionRow = { entity_type?: string; ids?: string[] };
type SelectionEditorProps = {
  allowedTypes: readonly string[]; value?: Selections; disabled: boolean;
  t: (key: MessageKey) => string; onChange: (selection: Selections | undefined, valid: boolean) => void;
};
function selectionFromRows(rows: SelectionRow[] | undefined, allowedTypes: readonly string[]): { selection?: Selections; valid: boolean } {
  if (!rows?.length) return { valid: true };
  const result: Selections = {};
  for (const row of rows) {
    const type = typeof row.entity_type === 'string' ? row.entity_type : '';
    const ids = Array.isArray(row.ids) ? [...new Set(row.ids.map(id => id.trim()).filter(Boolean))] : [];
    if (!allowedTypes.includes(type) || ids.length === 0 || result[type]) return { valid: false };
    result[type] = ids;
  }
  return Object.keys(result).length > 0 ? { selection: result, valid: true } : { valid: false };
}
function SelectionEditor({ allowedTypes, value, disabled, t, onChange }: SelectionEditorProps) {
  const [form] = Form.useForm<{ rows?: SelectionRow[] }>();
  const initialRows = Object.entries(value ?? {}).map(([entity_type, ids]) => ({ entity_type, ids }));
  return <Form form={form} layout="vertical" initialValues={{ rows: initialRows }} disabled={disabled}
    onValuesChange={(_, fields: { rows?: SelectionRow[] }) => {
      const parsed = selectionFromRows(fields.rows, allowedTypes);
      onChange(parsed.selection, parsed.valid);
    }}>
    <Form.List name="rows" rules={[{
      validator: async (_, rows: SelectionRow[] | undefined) => {
        const types = (rows ?? []).map(row => row.entity_type).filter((type): type is string => !!type);
        if (new Set(types).size !== types.length) throw new Error(t('configSelectionDuplicate'));
      },
    }]}>
      {(fields, { add, remove }, { errors }) => <Space orientation="vertical" size="small" style={{ width: '100%' }}>
        {fields.map(({ key, name, ...restField }) => <Space.Compact block key={key}>
          <Form.Item {...restField} name={[name, 'entity_type']} rules={[{ required: true, message: t('configSelectionInvalid') }]} style={{ width: '34%', marginBottom: 0 }}>
            <Select placeholder={t('configSelectionType')} options={allowedTypes.map(type => ({ value: type, label: t(selectionTypeKeys[type as keyof typeof selectionTypeKeys]) }))} />
          </Form.Item>
          <Form.Item {...restField} name={[name, 'ids']} rules={[{ required: true, type: 'array', min: 1, message: t('configSelectionInvalid') }]} style={{ flex: 1, marginBottom: 0 }}>
            <Select mode="tags" tokenSeparators={[',']} placeholder={t('configSelectionIds')} />
          </Form.Item>
          <Button htmlType="button" danger onClick={() => remove(name)}>{t('delete')}</Button>
        </Space.Compact>)}
        <Button htmlType="button" disabled={disabled} onClick={() => add({ ids: [] })}>{t('configSelectionAdd')}</Button>
        <Form.ErrorList errors={errors} />
      </Space>}
    </Form.List>
  </Form>;
}
const progressKeys: [string, MessageKey][] = [
  ['total', 'configCountTotal'], ['processed', 'configCountProcessed'], ['created', 'configCountCreated'],
  ['updated', 'configCountUpdated'], ['skipped', 'configCountSkipped'], ['failed', 'configCountFailed'],
  ['would_create', 'configCountWouldCreate'], ['would_update', 'configCountWouldUpdate'],
  ['would_skip', 'configCountWouldSkip'], ['conflicts', 'configCountConflicts'],
];

export function ImportExportPage({ api, authenticated, t }: Props) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fileName, setFileName] = useState('');
  const [strategy, setStrategy] = useState<ConflictStrategy>('skip');
  const [importSelection, setImportSelection] = useState<Selections | undefined>();
  const [exportSelection, setExportSelection] = useState<Selections | undefined>();
  const [importSelectionValid, setImportSelectionValid] = useState(true);
  const [exportSelectionValid, setExportSelectionValid] = useState(true);
  const [exportTypesValue, setExportTypesValue] = useState<string[]>([]);
  const [selective, setSelective] = useState(false);
  const [inactive, setInactive] = useState(false);
  const [dependencies, setDependencies] = useState(true);
  const [result, setResult] = useState<ImportResult | null>(null);
  const [statusId, setStatusId] = useState('');
  const [previewReady, setPreviewReady] = useState(false);
  const [applyUnknown, setApplyUnknown] = useState(() => importApplyGuard.needsReview());
  const [applyBlocked, setApplyBlocked] = useState(() => importApplyGuard.blocked());
  const [storageAvailable, setStorageAvailable] = useState(() => importApplyGuard.storageAvailable());
  const [knownExecutionId, setKnownExecutionId] = useState(() => importApplyGuard.executionId(api));
  const data = useRef<string | null>(null);
  const draft = useRef(0);
  const generation = useRef(0);
  const inFlight = useRef(false);
  const pendingApply = useRef<number | null>(null);
  const pending = useRef(new Set<AbortController>());
  function syncApplyGuard() {
    setApplyUnknown(importApplyGuard.needsReview()); setApplyBlocked(importApplyGuard.blocked()); setStorageAvailable(importApplyGuard.storageAvailable());
    setKnownExecutionId(importApplyGuard.executionId(api));
  }
  const request = useCallback(async (path: string, init: RequestInit = {}) => {
    const controller = new AbortController();
    pending.current.add(controller);
    try { return await api(path, { ...init, signal: controller.signal }); }
    finally { pending.current.delete(controller); }
  }, [api]);
  useLayoutEffect(() => {
    setFileName(''); setResult(null); setStatusId(importApplyGuard.executionId(api) ?? ''); setPreviewReady(false); setBusy(false); setError(null); syncApplyGuard();
    return () => {
      generation.current++;
      inFlight.current = false;
      if (pendingApply.current !== null) importApplyGuard.unknown(pendingApply.current);
      pendingApply.current = null;
      for (const controller of pending.current) controller.abort();
      pending.current.clear();
      data.current = null;
    };
  }, [api]);

  function invalidate() { draft.current++; setPreviewReady(false); setResult(null); setError(null); }
  async function choose(file: File) {
    const current = generation.current;
    invalidate();
    const currentDraft = draft.current;
    data.current = null;
    setFileName('');
    if (file.size > MAX_FILE_SIZE) { setError(t('configFileTooLarge')); return; }
    try {
      const raw = await file.text();
      parseObject(raw);
      if (generation.current !== current || draft.current !== currentDraft) return;
      data.current = raw;
      setFileName(file.name);
    } catch { if (generation.current === current && draft.current === currentDraft) setError(t('configInvalidJson')); }
  }
  async function exportConfig() {
    if (inFlight.current) return;
    inFlight.current = true;
    const current = generation.current;
    setBusy(true); setError(null);
    try {
      if (selective && !exportSelectionValid) throw new TypeError('selection');
      const selection = selective ? exportSelection : undefined;
      if (selective && !selection) throw new TypeError('selection');
      const params = new URLSearchParams({ include_dependencies: String(dependencies) });
      if (!selective) {
        params.set('include_inactive', String(inactive));
        if (exportTypesValue.length) params.set('types', exportTypesValue.join(','));
      }
      const body = await request((selective ? '/export/selective?' : '/export?') + params.toString(), selective ? { method: 'POST', body: JSON.stringify(selection) } : {});
      if (current !== generation.current) return;
      const raw = readConfigurationExport(body);
      const url = URL.createObjectURL(new Blob([raw], { type: 'application/json' }));
      const link = document.createElement('a');
      link.href = url; link.download = 'clever-configuration.json'; link.click();
      setTimeout(() => URL.revokeObjectURL(url), 0);
    } catch (reason) {
      if (current !== generation.current) return;
      setError(reason instanceof ApiHttpError ? reason.message
        : reason instanceof Error && reason.message === 'selection' ? t('configSelectionInvalid') : t('configInvalidJson'));
    } finally { if (current === generation.current) { inFlight.current = false; setBusy(false); } }
  }
  async function importConfig(dryRun: boolean) {
    if (inFlight.current || importApplyGuard.needsReview() || (!dryRun && importApplyGuard.blocked()) || !data.current || (!dryRun && !previewReady)) return;
    inFlight.current = true;
    const current = generation.current;
    const currentDraft = draft.current;
    setBusy(true); setError(null); setPreviewReady(false); setResult(null);
    let issue: number | null = null;
    try {
      if (!importSelectionValid) throw new TypeError('selection');
      const selection = importSelection;
      const body = buildConfigurationImport(data.current, dryRun, strategy, selection);
      if (!dryRun) {
        issue = importApplyGuard.begin();
        if (issue === null) { syncApplyGuard(); return; }
        pendingApply.current = issue;
        setStatusId('');
      }
      const raw = await request('/import', { method: 'POST', body });
      const parsed = readImportResultForMode(raw, dryRun);
      if (current !== generation.current) return;
      if (issue !== null) {
        if (isTerminalImport(parsed) && hasCompletedAt(raw)) importApplyGuard.complete(issue); else importApplyGuard.running(issue, parsed.import_id, api);
        pendingApply.current = null; syncApplyGuard();
      }
      setResult(parsed); setStatusId(parsed.import_id);
      setPreviewReady(currentDraft === draft.current && dryRun && parsed.dry_run && parsed.status === 'validated' && parsed.errors.length === 0);
    } catch (reason) {
      if (current !== generation.current) return;
      if (reason instanceof ApiHttpError && reason.status === 400) {
        try {
          const parsed = readImportResultForMode(reason.body, dryRun);
          if (issue !== null) {
            if (isTerminalImport(parsed) && hasCompletedAt(reason.body)) importApplyGuard.complete(issue); else importApplyGuard.running(issue, parsed.import_id, api);
            pendingApply.current = null; syncApplyGuard();
          }
          setResult(parsed); setStatusId(parsed.import_id);
        } catch { if (issue !== null) { importApplyGuard.unknown(issue); pendingApply.current = null; syncApplyGuard(); } else setError(t('configInvalidResponse')); }
      } else if (issue !== null) { importApplyGuard.unknown(issue); pendingApply.current = null; syncApplyGuard(); }
      else if (reason instanceof ApiHttpError) setError(t('configInvalidResponse'));
      else setError(reason instanceof Error && reason.message === 'selection' ? t('configSelectionInvalid') : t('configInvalidJson'));
    } finally { if (current === generation.current) { inFlight.current = false; setBusy(false); } }
  }
  async function lookup() {
    if (inFlight.current) return;
    inFlight.current = true;
    const current = generation.current;
    setBusy(true); setError(null); setPreviewReady(false);
    try {
      const requestedId = statusId.trim();
      if (knownExecutionId && requestedId !== knownExecutionId) throw new TypeError('Mismatched import execution');
      const raw = await request('/import/status/' + encodeURIComponent(requestedId));
      const response = readImportResult(raw);
      if (response.import_id !== requestedId) throw new TypeError('Mismatched import execution');
      if (generation.current === current) {
        if (knownExecutionId) { importApplyGuard.completeFromStatus(raw, api); syncApplyGuard(); }
        setResult(response);
      }
    } catch (reason) { if (generation.current === current) setError(reason instanceof ApiHttpError ? reason.message : t('configInvalidResponse')); }
    finally { if (generation.current === current) { inFlight.current = false; setBusy(false); } }
  }
  return <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
    <Card title={t('configExport')}>
      <Typography.Paragraph type="secondary">{t('configExportHint')}</Typography.Paragraph>
      <Space orientation="vertical" style={{ width: '100%' }}>
        <Checkbox checked={selective} onChange={event => setSelective(event.target.checked)}>{t('configSelective')}</Checkbox>
        {selective ? <><Typography.Text>{t('configSelectiveInactive')}</Typography.Text><Typography.Paragraph type="secondary">{t('configSelectionHint')}</Typography.Paragraph>
          <SelectionEditor allowedTypes={exportTypes} value={exportSelection} disabled={busy} t={t}
            onChange={(selection, valid) => { setExportSelection(selection); setExportSelectionValid(valid); }} /></> : <>
          <Select mode="multiple" style={{ width: '100%' }} aria-label={t('configExportTypes')} placeholder={t('configExportTypes')} options={exportTypes.map(value => ({ value, label: t(exportTypeKeys[value]) }))} value={exportTypesValue} onChange={setExportTypesValue} />
          <Checkbox checked={inactive} onChange={event => setInactive(event.target.checked)}>{t('configExportInactive')}</Checkbox>
        </>}
        <Checkbox checked={dependencies} onChange={event => setDependencies(event.target.checked)}>{t('configDependencies')}</Checkbox>
        <Button disabled={!authenticated || busy} onClick={() => void exportConfig()}>{t('configDownload')}</Button>
      </Space>
    </Card>
    <Card title={t('configImport')}>
      <Typography.Paragraph type="secondary">{t('configImportHint')}</Typography.Paragraph>
      <Alert type="warning" showIcon message={t('configPlanWarning')} />
      {!storageAvailable && <Alert type="error" showIcon message={t('configApplyStorageUnavailable')} />}
      {applyUnknown && <><Alert type="warning" showIcon message={t(knownExecutionId ? 'configApplyRunning' : 'configApplyUnknown')} />{!knownExecutionId && <Checkbox disabled={!storageAvailable} onChange={event => { if (event.target.checked) { importApplyGuard.acknowledge(api); syncApplyGuard(); } }}>{t('configApplyReviewed')}</Checkbox>}</>}
      <Space orientation="vertical" style={{ width: '100%' }}>
        <Upload accept=".json,application/json" showUploadList={false} beforeUpload={file => { void choose(file); return Upload.LIST_IGNORE; }} disabled={busy || !authenticated}><Button disabled={busy || !authenticated}>{t('configChooseFile')}</Button></Upload>
        {fileName && <Typography.Text>{fileName}</Typography.Text>}
        <Typography.Text>{t('configConflictStrategy')}</Typography.Text>
        <Select<ConflictStrategy> disabled={busy} value={strategy} style={{ width: '100%' }} onChange={value => { setStrategy(value); invalidate(); }} options={(['skip', 'fail', 'update', 'rename'] as const).map((value, index) => ({ value, label: t((['configSkip', 'configFail', 'configUpdate', 'configRename'] as const)[index]) }))} />
        <Typography.Text>{t('configSelections')}</Typography.Text>
        <Typography.Paragraph type="secondary">{t('configSelectionHint')}</Typography.Paragraph>
        <SelectionEditor allowedTypes={importTypes} value={importSelection} disabled={busy} t={t}
          onChange={(selection, valid) => { setImportSelection(selection); setImportSelectionValid(valid); invalidate(); }} />
        <Space><Button disabled={!authenticated || busy || applyUnknown || !fileName} onClick={() => void importConfig(true)}>{t('configPreview')}</Button>
          <Popconfirm title={t('configApplyConfirm')} okText={t('configApply')} cancelText={t('cancel')} onConfirm={() => importConfig(false)}><Button danger type="primary" disabled={!authenticated || busy || applyBlocked || !previewReady}>{t('configApply')}</Button></Popconfirm></Space>
        <Space.Compact style={{ width: '100%' }}><Input value={statusId} onChange={event => setStatusId(event.target.value)} aria-label={t('configStatusId')} placeholder={t('configStatusId')} maxLength={36} /><Button disabled={!authenticated || busy || !statusId.trim()} onClick={() => void lookup()}>{t('configLookup')}</Button></Space.Compact>
        {result && <Card size="small" title={`${t('configStatus')} · ${t(result.dry_run ? 'configPreview' : 'configApply')}`}><Typography.Paragraph copyable>{result.import_id}</Typography.Paragraph>
          <Typography.Paragraph>{statusKeys[result.status] ? t(statusKeys[result.status]) : t('configInvalidResponse')}</Typography.Paragraph>
          <Typography.Paragraph>{t('configProgress')}: {progressKeys.filter(([key]) => typeof result.progress[key] === 'number').map(([key, label]) => `${t(label)}: ${result.progress[key]}`).join(' · ')}</Typography.Paragraph>
          <Typography.Paragraph>{t('configErrors')}: {result.errors.length} · {t('configWarnings')}: {result.warnings.length}</Typography.Paragraph>
        </Card>}
      </Space>
    </Card>
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError(null)} />}
  </Space>;
}
