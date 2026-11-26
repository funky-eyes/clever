import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Modal, Popconfirm, Select, Space, Typography } from 'antd';
import { ApiHttpError } from '../api-error';
import { readCatalog, type CatalogEntry } from '../catalog-data';
import { readGateways, type Gateway } from '../gateway-data';
import type { MessageKey } from '../i18n';
import { associationKinds, associationListPaths, associationPayload, associationKindAvailable, catalogAssociationOptions, readAssociationCandidates, readServers, validateAssociationResult,
  type AssociationCandidate, type AssociationKind, type AssociationOperation, type ServerRecord } from '../server-data';

type Props = {
  api: (path: string, init?: RequestInit) => Promise<unknown>;
  server: ServerRecord;
  t: (key: MessageKey) => string;
  onClose: () => void;
  onFinished: (notice?: MessageKey) => void;
};
const typeLabels: Record<AssociationKind, MessageKey> = {
  tool: 'serverTools', resource: 'serverResources', prompt: 'serverPrompts', a2a: 'serverAgents', grpc: 'serverGrpc',
};

/** A filtered association projection must never be sent back as a replacement set. */
export function ServerAssociationsModal({ api, server, t, onClose, onFinished }: Props) {
  const [kind, setKind] = useState<AssociationKind>('tool');
  const [currentServer, setCurrentServer] = useState(server);
  const [changed, setChanged] = useState(false);
  const [operation, setOperation] = useState<AssociationOperation>('add');
  const [id, setId] = useState<string | undefined>();
  const [candidates, setCandidates] = useState<AssociationCandidate[]>([]);
  const [catalog, setCatalog] = useState<CatalogEntry[]>([]);
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [source, setSource] = useState<string | undefined>();
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [busy, setBusy] = useState(false);
  const inFlight = useRef<AbortController | null>(null);
  const candidateGeneration = useRef(0);
  const live = useRef(true);
  useLayoutEffect(() => { live.current = true; return () => { live.current = false; candidateGeneration.current++; inFlight.current?.abort(); }; }, [api]);

  useEffect(() => {
    const controller = new AbortController();
    const generation = ++candidateGeneration.current;
    setId(undefined); setCandidates([]); setCatalog([]); setGateways([]); setSource(undefined); setLoadError(false);
    const catalogKind = kind === 'tool' || kind === 'resource' || kind === 'prompt';
    if (operation === 'remove' && !catalogKind) { setLoading(false); return () => controller.abort(); }
    setLoading(true);
    const options = { signal: controller.signal, cache: 'no-store' as const };
    void Promise.all([api(associationListPaths[kind], options), ...(catalogKind ? [api('/gateways', options)] : [])])
      .then(([value, services]) => {
        if (controller.signal.aborted || generation !== candidateGeneration.current) return;
        if (catalogKind) { setCatalog(readCatalog(value)); setGateways(readGateways(services)); }
        else setCandidates(readAssociationCandidates(value));
      })
      .catch(() => { if (!controller.signal.aborted && generation === candidateGeneration.current) setLoadError(true); })
      .finally(() => { if (!controller.signal.aborted && generation === candidateGeneration.current) setLoading(false); });
    return () => { candidateGeneration.current++; controller.abort(); };
  }, [api, kind, operation]);

  const visibleIds = currentServer[associationKinds[kind]];
  const catalogKind = kind === 'tool' || kind === 'resource' || kind === 'prompt';
  const options = catalogKind ? catalogAssociationOptions(catalog, source, visibleIds, operation)
    : operation === 'add'
    ? candidates.filter(item => !visibleIds.includes(item.id)).map(item => ({ value: item.id, label: `${item.label} (${item.id})` }))
    : visibleIds.map(value => ({ value, label: value }));

  async function submit() {
    if (!id || !options.some(option => option.value === id) || inFlight.current) return;
    const controller = new AbortController();
    inFlight.current = controller; setBusy(true);
    try {
      const serverPath = '/servers/' + encodeURIComponent(currentServer.id);
      const result = await api(serverPath + '/associations', {
        method: 'POST', signal: controller.signal, cache: 'no-store',
        body: JSON.stringify(associationPayload(kind, operation, id, currentServer.version)),
      });
      validateAssociationResult(result, currentServer.id, currentServer.version);
      const refreshed = readServers([await api(serverPath, { signal: controller.signal, cache: 'no-store' })])[0];
      if (refreshed.id !== currentServer.id || refreshed.version < currentServer.version + 1) throw new TypeError('Invalid server refresh');
      if (live.current && !controller.signal.aborted) { setCurrentServer(refreshed); setChanged(true); setId(undefined); }
    } catch (reason) {
      if (!live.current || controller.signal.aborted) return;
      if (reason instanceof ApiHttpError && reason.status === 409) onFinished('serverConflict');
      else if (reason instanceof ApiHttpError && [401, 403, 404].includes(reason.status)) onFinished('serverAssociationDenied');
      else if (reason instanceof ApiHttpError && reason.status === 400) onFinished('serverUpdateRejected');
      else onFinished('serverAssociationOutcomeUnknown');
    } finally {
      if (inFlight.current === controller) inFlight.current = null;
      if (live.current && !controller.signal.aborted) setBusy(false);
    }
  }
  return <Modal open title={t('serverManageAssociations')} footer={null} destroyOnHidden
    onCancel={() => { if (!inFlight.current) { if (changed) onFinished(); else onClose(); } }} closable={!busy} maskClosable={!busy} keyboard={!busy}>
    <Typography.Paragraph strong>{server.name}</Typography.Paragraph>
    <Alert type="info" showIcon message={t('serverAssociationSafety')} description={t('serverAssociationRestricted')} />
    <Alert type="warning" showIcon message={t('serverAssociationInterrupted')} />
    {changed && <Alert type="success" showIcon message={t('serverAssociationSaved')} />}
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Typography.Text>{t('serverAssociationType')}</Typography.Text>
      <Select<AssociationKind> aria-label={t('serverAssociationType')} style={{ width: '100%' }} value={kind} disabled={busy}
        onChange={value => { candidateGeneration.current++; setId(undefined); setCandidates([]); setLoading(operation === 'add'); setKind(value); }} options={(Object.keys(typeLabels) as AssociationKind[]).map(value => ({ value, label: t(typeLabels[value]), disabled: !associationKindAvailable(value) }))} />
      <Typography.Text>{t('serverAssociationOperation')}</Typography.Text>
      <Select<AssociationOperation> aria-label={t('serverAssociationOperation')} style={{ width: '100%' }} value={operation} disabled={busy}
        onChange={value => { candidateGeneration.current++; setId(undefined); setCandidates([]); setLoading(value === 'add'); setOperation(value); }} options={(['add', 'remove'] as const).map(value => ({ value, label: t(value === 'add' ? 'serverAssociationAdd' : 'serverAssociationRemove') }))} />
      {catalogKind && <><Typography.Text>{t('serverSelectSources')}</Typography.Text>
        <Select<string> aria-label={t('serverSelectSources')} style={{ width: '100%' }} value={source} onChange={value => { setSource(value); setId(undefined); }}
          disabled={busy || loading || loadError} showSearch optionFilterProp="label"
          options={[{ value: '__local__', label: t('catalogLocal') }, ...gateways.map(g => ({ value: g.id, label: `${g.name} (${g.url})` }))]} /></>}
      <Typography.Text>{t('serverAssociationCandidate')}</Typography.Text>
      <Select<string> aria-label={t('serverAssociationCandidate')} style={{ width: '100%' }} value={id} onChange={setId}
        disabled={busy || loading || loadError || options.length === 0} showSearch optionFilterProp="label" loading={loading}
        options={options} notFoundContent={t('serverAssociationNoCandidates')} />
      {loadError && <Alert type="error" showIcon message={t('serverAssociationLoadFailed')} />}
      {!loading && !loadError && options.length === 0 && <Typography.Text type="secondary">{t('serverAssociationNoCandidates')}</Typography.Text>}
      <Popconfirm title={t('serverAssociationChangeConfirm')} okText={t('serverSave')} cancelText={t('cancel')} disabled={!id || busy} onConfirm={submit}>
        <Button type="primary" disabled={!id || busy || loading} loading={busy}>{t(operation === 'add' ? 'serverAssociationAdd' : 'serverAssociationRemove')}</Button>
      </Popconfirm>
    </Space>
  </Modal>;
}
