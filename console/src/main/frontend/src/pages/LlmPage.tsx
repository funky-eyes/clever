import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Card,
  Empty,
  Flex,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Skeleton,
  Space,
  Switch,
  Table,
  Tabs,
  Typography,
} from 'antd';
import type { MessageKey } from '../i18n';
import { resourceTagsFromRows } from '../llm-spend-data';
import { LlmResourceTagFields } from './LlmResourceTagFields';
import { readTeams, type TeamRecord } from '../identity-data';
import { ApiHttpError } from '../api-error';
import {
  llmPath,
  modelTeamPage,
  providerAdapters,
  registryPage,
  registryPayload,
  supportsModelCapability,
  type Collection,
  type LlmApi,
  type Model,
  type Provider,
  type RegistryFields,
  type RegistryRow,
} from '../llm-data';
import { adapterCredentialHelp, adapterEndpointHelp, adapterLabels, upstreamModelHelp } from '../llm-provider-help';
import { clientForAlias } from '../llm-client-setup';
import { supportsProviderAccounts } from '../llm-provider-accounts';
import { TokensPage } from './TokensPage';
import { LlmClientSetup } from './LlmClientSetup';
import { LlmFallbacks } from './LlmFallbacks';
import { LlmChatPolicy } from './LlmChatPolicy';
import { LlmQuotaPanel, LlmUsagePanel } from './LlmReports';
import { LlmRequestExplanation } from './LlmRequestExplanation';
import { LlmProviderAccounts } from './LlmProviderAccounts';
import { LlmSpendPanel } from './LlmSpend';

export type LlmProps = { api: LlmApi; t: (key: MessageKey) => string };
type EntryProps = LlmProps & { onOpenTeams: () => void };
type TeamList = { status: 'loading' | 'forbidden' | 'error' } | { status: 'ready'; teams: TeamRecord[] };
const enc = encodeURIComponent;
const err = (cause: unknown, fallback: string) => (cause instanceof ApiHttpError ? cause.message : fallback);

export function LlmPage({ api, t, onOpenTeams }: EntryProps) {
  const [platformAccess, setPlatformAccess] = useState<boolean>();
  const [platformFailed, setPlatformFailed] = useState(false);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const c = new AbortController();
    void api('/llm/providers', { signal: c.signal, cache: 'no-store' })
      .then((body) => {
        registryPage('providers', null, body);
        if (!c.signal.aborted) setPlatformAccess(true);
      })
      .catch((cause: unknown) => {
        if (c.signal.aborted) return;
        if (!(cause instanceof ApiHttpError && cause.status === 403)) {
          setPlatformFailed(true);
        }
        setPlatformAccess(false);
      });
    return () => c.abort();
  }, [api, revision]);
  const teamAccess = <TeamAccess api={api} t={t} onOpenTeams={onOpenTeams} />;
  if (platformAccess === undefined) return <Card><Skeleton active /></Card>;
  if (platformFailed) return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Alert type="error" showIcon title={t('llmCatalogFailed')} action={<Button onClick={() => {
        setPlatformFailed(false);
        setPlatformAccess(undefined);
        setRevision((n) => n + 1);
      }}>{t('refreshView')}</Button>} />
      {teamAccess}
    </Space>
  );
  if (!platformAccess) return teamAccess;
  return (
    <Tabs destroyOnHidden defaultActiveKey="platform" items={[
      { key: 'platform', label: t('llmPlatformCatalog'), children: <Workspace api={api} t={t} team={null} /> },
      { key: 'teams', label: t('llmTeamAccess'), children: teamAccess },
    ]} />
  );
}

function TeamAccess({ api, t, onOpenTeams }: EntryProps) {
  const [list, setList] = useState<TeamList>({ status: 'loading' });
  const [listRevision, setListRevision] = useState(0);
  const [manualOpen, setManualOpen] = useState(false);
  const [draft, setDraft] = useState('');
  const [team, setTeam] = useState('');
  useEffect(() => {
    const c = new AbortController();
    void api('/teams', { signal: c.signal, cache: 'no-store' })
      .then((r) => {
        if (c.signal.aborted) return;
        const teams = readTeams(r);
        setList({ status: 'ready', teams });
        if (teams.length === 1) setTeam((current) => current || teams[0].id);
      })
      .catch((cause: unknown) => {
        if (!c.signal.aborted) {
          setList({ status: cause instanceof ApiHttpError && cause.status === 403 ? 'forbidden' : 'error' });
        }
      });
    return () => c.abort();
  }, [api, listRevision]);
  const teams = list.status === 'ready' ? list.teams : [];
  const teamName = teams.find((row) => row.id === team)?.name;

  function openManualTeam() {
    const id = draft.trim();
    if (!id) return;
    setTeam(id);
    setManualOpen(false);
  }

  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Card size="small">
        <Space orientation="vertical" style={{ width: '100%' }}>
          {list.status === 'loading' && <Skeleton active title={false} paragraph={{ rows: 1 }} />}
          {list.status === 'error' && (
            <Alert showIcon type="error" title={t('llmTeamsFailed')}
              action={<Button onClick={() => {
                setList({ status: 'loading' });
                setListRevision((n) => n + 1);
              }}>{t('refreshView')}</Button>} />
          )}
          {list.status === 'forbidden' && <Alert showIcon type="info" title={t('llmTeamsForbidden')} />}
          {list.status === 'ready' && !teams.length && !team && (
            <Empty description={t('llmNoTeams')} image={Empty.PRESENTED_IMAGE_SIMPLE}>
              <Button type="primary" onClick={onOpenTeams}>{t('navIdentity')}</Button>
            </Empty>
          )}
          {list.status !== 'loading' && (
            <Flex align="center" gap={12} wrap="wrap">
              {teams.length > 0 && <>
                <Typography.Text strong>{t('llmTeam')}</Typography.Text>
                <Select
                  aria-label={t('llmTeam')}
                  placeholder={t('llmSelectTeam')}
                  value={team || undefined}
                  onChange={setTeam}
                  style={{ width: 'min(320px, 100%)' }}
                  options={teams.map(({ id, name }) => ({ value: id, label: name }))}
                  showSearch={{ filterOption: (query, option) =>
                    `${option?.label} ${option?.value}`.toLowerCase().includes(query.toLowerCase()) }}
                  optionRender={({ data }) => (
                    <Space orientation="vertical" size={0}>
                      {data.label}
                      <Typography.Text type="secondary">{data.value}</Typography.Text>
                    </Space>
                  )}
                />
              </>}
              <Button type="link" onClick={() => { setDraft(''); setManualOpen(true); }}>{t('llmOpenById')}</Button>
            </Flex>
          )}
        </Space>
      </Card>
      <Modal title={t('llmOpenById')} open={manualOpen} okText={t('llmOpenTeam')} cancelText={t('cancel')}
        onCancel={() => setManualOpen(false)} onOk={openManualTeam} okButtonProps={{ disabled: !draft.trim() }}>
        <Input aria-label={t('teamId')} placeholder={t('teamId')} value={draft} autoComplete="off"
          onChange={(event) => setDraft(event.target.value)} onPressEnter={openManualTeam} />
      </Modal>
      {team && <Workspace key={team} team={team} teamName={teamName} api={api} t={t} />}
    </Space>
  );
}

type Pages = Record<Collection, ReturnType<typeof registryPage>>;
function Workspace({ team, teamName, api, t }: LlmProps & { team: string | null; teamName?: string }) {
  const root = team === null ? '/llm/' : llmPath(team);
  const [pages, setPages] = useState<Pages>();
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const [loadingMore, setLoadingMore] = useState(false);
  const active = useRef<AbortController | null>(null);
  const refresh = useCallback((reason = '') => {
    active.current?.abort();
    setPages(undefined);
    setError(reason);
    setRevision((v) => v + 1);
  }, []);
  useEffect(() => {
    const c = new AbortController();
    active.current = c;
    setLoadingMore(false);
    void Promise.all(
      (['providers', 'models'] as const).map(async (k) =>
        registryPage(k, team, await api(root + k, { signal: c.signal, cache: 'no-store' })),
      ),
    )
      .then(([providers, models]) => {
        if (!c.signal.aborted) setPages({ providers, models });
      })
      .catch((e) => {
        if (!c.signal.aborted) setError(err(e, t('llmInvalidResponse')));
      });
    return () => c.abort();
  }, [api, root, team, revision, t]);
  async function more(kind: Collection) {
    const c = active.current;
    const after = pages?.[kind].next;
    if (!pages || !after || !c || c.signal.aborted || loadingMore) return;
    setLoadingMore(true);
    try {
      const page = registryPage(kind, team, await api(root + kind + '?after=' + enc(after), { signal: c.signal }));
      if ((page.next && page.next <= after) || page.rows.some((row) => row.id <= after))
        throw new Error('invalid_registry_cursor');
      if (!c.signal.aborted)
        setPages(
          (current) => current && { ...current, [kind]: { ...page, rows: [...current[kind].rows, ...page.rows] } },
        );
    } catch (e) {
      if (!c.signal.aborted) {
        setPages(undefined);
        setError(err(e, t('llmInvalidResponse')));
      }
    } finally {
      if (!c.signal.aborted) setLoadingMore(false);
    }
  }
  const models = (pages?.models.rows ?? []) as Model[];
  const providers = (pages?.providers.rows ?? []) as Provider[];
  const manage = pages?.providers.canManage === true;
  const hasLocalProviders = pages?.providers.hasOwnedProviders ?? providers.some((provider) => !provider.shared);
  const [tab, setTab] = useState<string>();
  const [preferredCallerModelId, setPreferredCallerModelId] = useState<string>();
  const activeTab = tab ?? (team === null || hasLocalProviders ? 'providers' : 'models');

  function openClientCallers(modelId: string) {
    setPreferredCallerModelId(modelId);
    setTab('callers');
  }

  return (
    <Card
      title={team && <Typography.Text copyable={{ text: team }}>{teamName ?? team}</Typography.Text>}
      extra={<Button onClick={() => refresh()}>{t('refreshView')}</Button>}
    >
      {error && <Alert type="error" title={error} showIcon />}
      {!pages && !error && <Skeleton active />}
      {pages && <Space wrap>
        {pages.providers.next && activeTab !== 'providers' && <Button loading={loadingMore} onClick={() => void more('providers')}>{t('llmMoreProviders')}</Button>}
        {pages.models.next && activeTab !== 'models' && <Button loading={loadingMore} onClick={() => void more('models')}>{t('llmMoreModels')}</Button>}
      </Space>}
      {pages && (
        <Tabs
          activeKey={activeTab}
          onChange={(key) => {
            setPreferredCallerModelId(undefined);
            setTab(key);
          }}
          destroyOnHidden
          items={[
            ...(['providers', 'models'] as const).map((kind) => ({
              key: kind,
              label: t(kind === 'providers' ? 'llmProviders' : 'llmModels'),
              children: (
                <RegistryPanel
                  kind={kind}
                  api={api}
                  t={t}
                  root={root}
                  rows={pages[kind].rows}
                  providers={providers}
                  manage={manage}
                  allowCreate={team === null || hasLocalProviders}
                  platform={team === null}
                  next={Boolean(pages[kind].next)}
                  more={() => void more(kind)}
                  loading={loadingMore}
                  refresh={refresh}
                  openClientCallers={team !== null && kind === 'models' ? openClientCallers : undefined}
                  moreProvidersAvailable={Boolean(pages.providers.next)}
                />
              ),
            })),
            {
              key: 'callers',
              label: t('llmCallers'),
              children: <TokensPage authenticated api={api} t={t} llm={{
                team, models, loadingMore,
                preferredModelId: preferredCallerModelId,
                moreModels: pages.models.next ? () => void more('models') : undefined,
              }} />,
            },
            {
              key: 'quotas',
              label: t('llmQuotas'),
              children: (
                <LlmQuotaPanel api={api} t={t} team={team} models={models} providers={providers} manage={manage} refresh={refresh} />
              ),
            },
            {
              key: 'spend',
              label: t('llmSpendTab'),
              children: <LlmSpendPanel api={api} t={t} root={root} team={team} models={models} providers={providers} manage={manage} refreshAccess={refresh} />,
            },
            {
              key: 'usage',
              label: t('llmUsage'),
              children: <LlmUsagePanel api={api} t={t} team={team} models={models} providers={providers} />,
            },
            {
              key: 'request-explanation',
              label: t('llmExplain'),
              children: <LlmRequestExplanation api={api} teamId={team} t={t} />,
            },
          ]}
        />
      )}
    </Card>
  );
}

type RegistryProps = LlmProps & {
  root: string;
  kind: Collection;
  rows: RegistryRow[];
  providers: Provider[];
  manage: boolean;
  allowCreate: boolean;
  platform: boolean;
  next: boolean;
  more: () => void;
  loading: boolean;
  refresh: (reason?: string) => void;
  openClientCallers?: (modelId: string) => void;
  moreProvidersAvailable: boolean;
};

function ModelTeamGrants({ api, t, model, close, accessDenied }: LlmProps & {
  model: Model; close: () => void; accessDenied: (message: string) => void;
}) {
  const path = '/llm/models/' + enc(model.id) + '/teams';
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [granted, setGranted] = useState<string[]>();
  const [selected, setSelected] = useState<string>();
  const [revision, setRevision] = useState(0);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const request = useRef<AbortController | null>(null);
  useEffect(() => {
    const c = new AbortController();
    request.current = c;
    async function load() {
      const rows = readTeams(await api('/teams', { signal: c.signal, cache: 'no-store' }));
      const ids: string[] = [];
      let after: string | undefined;
      do {
        const page = modelTeamPage(await api(path + (after ? '?after=' + enc(after) : ''), {
          signal: c.signal, cache: 'no-store',
        }));
        if (page.next && (ids.length > 50_000 || (after && page.next <= after))) {
          throw new Error('invalid_team_grant_cursor');
        }
        ids.push(...page.items);
        after = page.next;
      } while (after);
      if (!c.signal.aborted) {
        setTeams(rows);
        setGranted(ids);
      }
    }
    void load().catch((cause) => {
      if (!c.signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 403) accessDenied(cause.message);
        else setError(err(cause, t('llmGrantFailed')));
      }
    });
    return () => c.abort();
  }, [accessDenied, api, path, revision, t]);

  async function change(teamId: string, method: 'PUT' | 'DELETE') {
    const c = request.current;
    if (!c || c.signal.aborted || !granted || busy) return;
    setBusy(true);
    setError('');
    try {
      await api(path + '/' + enc(teamId), {
        method, signal: c.signal, body: method === 'PUT' ? '{}' : undefined,
      });
      if (!c.signal.aborted) setSelected(undefined);
    } catch (cause) {
      if (!c.signal.aborted) {
        if (cause instanceof ApiHttpError && cause.status === 403) accessDenied(cause.message);
        else setError(err(cause, t('llmGrantFailed')));
      }
    } finally {
      if (!c.signal.aborted) {
        setBusy(false);
        setGranted(undefined);
        setRevision((n) => n + 1);
      }
    }
  }
  const assigned = new Set(granted);
  const names = new Map(teams.map((team) => [team.id, team.name]));
  return (
    <Modal title={t('llmGrantTeams') + ' · ' + model.name} open onCancel={close} footer={null}
      mask={{ closable: false }}>
      <Space orientation="vertical" style={{ width: '100%' }}>
        {error && <Alert type="error" title={error} showIcon action={
          <Button disabled={busy} onClick={() => {
            setError('');
            setGranted(undefined);
            setRevision((n) => n + 1);
          }}>{t('refreshView')}</Button>
        } />}
        <Flex align="center" gap={8}>
          <Select<string> aria-label={t('llmTeam')} placeholder={t('llmSelectTeam')} value={selected}
            style={{ flex: 1 }} onChange={setSelected} disabled={!granted || busy}
            showSearch={{ optionFilterProp: 'label' }}
            getPopupContainer={(trigger) => trigger.parentElement ?? document.body}
            options={teams.filter((team) => !assigned.has(team.id)).map((team) => ({
              value: team.id, label: team.name + ' · ' + team.id,
            }))} />
          <Button type="primary" disabled={!selected || !granted || assigned.has(selected)}
            loading={busy} onClick={() => selected && void change(selected, 'PUT')}>{t('llmGrantTeam')}</Button>
        </Flex>
        <Table rowKey="id" size="small" loading={!granted && !error} dataSource={
          (granted ?? []).map((id) => ({ id, name: names.get(id) ?? id }))
        } columns={[
          { title: t('llmTeam'), dataIndex: 'name' },
          { title: t('actions'), render: (_, row) => (
            <Popconfirm title={t('llmRevokeTeamConfirm')} onConfirm={() => change(row.id, 'DELETE')}>
              <Button danger disabled={busy}>{t('llmRevokeTeam')}</Button>
            </Popconfirm>
          ) },
        ]} />
      </Space>
    </Modal>
  );
}

const capabilityLabels = {
  chat: 'llmCapabilityChat',
  gemini_generate: 'llmCapabilityGeminiGenerate',
  video: 'llmCapabilityVideo',
  realtime: 'llmCapabilityRealtime',
  fun_asr: 'llmCapabilityFunAsr',
  passthrough: 'llmCapabilityPassthrough',
  chat_audio_input: 'llmCapabilityChatAudioInput',
  chat_audio_output: 'llmCapabilityChatAudioOutput',
  embeddings: 'llmCapabilityEmbeddings',
  decisions: 'llmCapabilityDecisions',
  semantic_classifier: 'llmCapabilitySemanticClassifier',
  files: 'llmCapabilityFiles',
  batch: 'llmCapabilityBatch',
  fine_tuning: 'llmCapabilityFineTuning',
  rerank: 'llmCapabilityRerank',
  speech: 'llmCapabilitySpeech',
  image_generation: 'llmCapabilityImageGeneration',
  image_editing: 'llmCapabilityImageEditing',
  transcription: 'llmCapabilityAudioTranscription',
  translation: 'llmCapabilityAudioTranslation',
  responses: 'llmCapabilityResponses',
  responses_bridge: 'llmCapabilityResponsesBridge',
  responses_auto: 'llmCapabilityResponsesAuto',
  responses_state: 'llmCapabilityResponsesStateful',
  completions: 'llmCapabilityCompletions',
} as const;

function RegistryPanel({
  api, t, root, kind, rows, providers, manage, allowCreate, platform, next, more, loading, refresh,
  openClientCallers, moreProvidersAvailable,
}: RegistryProps) {
  const [routing, setRouting] = useState<Model>();
  const [clientModel, setClientModel] = useState<Model>();
  const [accountProvider, setAccountProvider] = useState<Provider>();
  const [chatPolicy, setChatPolicy] = useState<Model>();
  const closeChatPolicy = useCallback(() => setChatPolicy(undefined), []);
  const [granting, setGranting] = useState<Model>();
  const handleGrantAccessDenied = useCallback((message: string) => {
    setGranting(undefined);
    refresh(message);
  }, [refresh]);
  const handleAccountAccessDenied = useCallback((message: string) => {
    setAccountProvider(undefined);
    refresh(message);
  }, [refresh]);
  const isProvider = kind === 'providers';
  const [form] = Form.useForm<RegistryFields>();
  const secretMode = Form.useWatch('secretMode', form);
  const capability = Form.useWatch('capability', form) ?? 'chat';
  const adapter = Form.useWatch('adapter', form) ?? 'openai';
  const providerId = Form.useWatch('provider_id', form);
  const selectedProvider = providers.find((provider) => provider.id === providerId);
  const upstreamModel = Form.useWatch('provider_model', form);
  const promptCacheEnabled = Form.useWatch('promptCacheEnabled', form);
  const cacheEligible = selectedProvider?.adapter === 'anthropic' &&
    typeof upstreamModel === 'string' && upstreamModel.startsWith('claude-') && upstreamModel.length > 7;
  const endpointHelp = adapterEndpointHelp[adapter];
  const credentialHelp = adapterCredentialHelp[adapter];
  const modelHelp = upstreamModelHelp(selectedProvider?.adapter, capability);
  const [editor, setEditor] = useState<RegistryRow | 'new'>();
  const hasSavedCache = !!(editor && typeof editor !== 'string' && 'anthropic_prompt_cache' in editor
    && editor.anthropic_prompt_cache);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const lifecycle = useRef<AbortController | null>(null);
  useEffect(() => {
    const c = new AbortController();
    lifecycle.current = c;
    return () => c.abort();
  }, [api, root]);
  function close() {
    setEditor(undefined);
    form.resetFields();
  }
  function open(row?: RegistryRow) {
    setError('');
    form.resetFields();
    const cache = row && 'anthropic_prompt_cache' in row ? row.anthropic_prompt_cache : undefined;
    form.setFieldsValue({
      promptCacheEnabled: !!cache,
      promptCacheTtl: cache?.ttl ?? '5m',
      promptCacheBreakpoints: cache?.max_breakpoints ?? 2,
      name: row?.name ?? '',
      enabled: row?.enabled ?? true,
      secretMode: !row && isProvider ? 'replace' : 'keep',
      base_url: row && 'base_url' in row ? row.base_url : undefined,
      adapter: row && 'adapter' in row ? row.adapter : 'openai',
      tagRows: row && 'adapter' in row ? Object.entries(row.tags ?? {}).map(([key, value]) => ({ key, value })) : [],
      provider_id: row && 'provider_id' in row ? row.provider_id : undefined,
      provider_model: row && 'provider_model' in row ? row.provider_model : undefined,
      capability: !isProvider && row && 'capability' in row ? row.capability : 'chat',
    });
    setEditor(row ?? 'new');
  }
  async function write(method: 'DELETE' | 'POST' | 'PUT', row?: RegistryRow, values?: RegistryFields) {
    const c = lifecycle.current;
    if (!manage || !c || c.signal.aborted || busy) return;
    setBusy(true);
    setError('');
    try {
      const path =
        root + kind + (row ? '/' + enc(row.id) : '') + (method === 'DELETE' ? '?version=' + row!.version : '');
      let payload = values;
      if (values && isProvider) {
        const tags = resourceTagsFromRows(values.tagRows ?? []);
        if (Object.keys(tags).length || (row && 'adapter' in row && row.tags)) payload = { ...values, tags };
      }
      await api(path, {
        method,
        signal: c.signal,
        body: payload ? JSON.stringify(registryPayload(kind, payload, row)) : undefined,
      });
      if (!c.signal.aborted) {
        close();
        refresh();
      }
    } catch (e) {
      if (!c.signal.aborted) {
        if (e instanceof ApiHttpError && (e.status === 409 || e.status === 403 || e.status === 404)) {
          close();
          refresh(e.status === 409 ? t('llmConflict') : e.message);
        } else setError(err(e, t('llmWriteFailed')));
      }
    } finally {
      if (!c.signal.aborted) setBusy(false);
    }
  }
  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      {error && <Alert type="error" title={error} showIcon />}
      {manage && allowCreate && (
        <Button type="primary" onClick={() => open()}>
          {t(isProvider ? 'llmAddProvider' : 'llmAddModel')}
        </Button>
      )}
      <Table<RegistryRow>
        rowKey="id"
        dataSource={rows}
        scroll={{ x: 800 }}
        columns={[
          {
            title: t('name'),
            render: (_, row) => (
              <Space orientation="vertical">
                {row.name}
                <Typography.Text type="secondary" copyable>
                  {row.id}
                </Typography.Text>
              </Space>
            ),
          },
          {
            title: t(isProvider ? 'llmBaseUrl' : 'llmUpstreamModel'),
            render: (_, row) =>
              'base_url' in row ? (
                <Space orientation="vertical" size={0}>
                  {row.base_url}
                  <Typography.Text type="secondary">{t(adapterLabels[row.adapter])}</Typography.Text>
                  {Object.entries(row.tags ?? {}).map(([key, value]) => (
                    <Typography.Text key={key} type="secondary">{key} = {value}</Typography.Text>
                  ))}
                </Space>
              ) : (
                <Space direction="vertical" size={0}>
                  {row.provider_model}
                  <Typography.Text type="secondary">
                    {t(capabilityLabels[row.capability])}
                  </Typography.Text>
                </Space>
              ),
          },
          {
            title: t(isProvider ? 'llmCredential' : 'llmProvider'),
            render: (_, row) =>
              'has_secret' in row
                ? t(row.shared ? 'llmPlatformManaged' : row.has_secret ? 'llmStored' : 'llmEmpty')
                : (providers.find((v) => v.id === row.provider_id)?.name ?? row.provider_id),
          },
          { title: t('llmEnabled'), render: (_, row) => t(row.enabled ? 'llmOn' : 'llmOff') },
          {
            title: t('actions'),
            render: (_, row) => {
              const model = 'provider_id' in row ? row : undefined;
              const provider = 'adapter' in row ? row : undefined;
              const primary = model && providers.find(({ id }) => id === model.provider_id);
              const canLookupPrimary = !primary && moreProvidersAvailable && model?.enabled && model.capability === 'chat';
              return <Space wrap>
                {model && openClientCallers && (clientForAlias(model, primary) || canLookupPrimary) && (
                  <Button onClick={() => setClientModel(model)}>{t('llmClientSetup')}</Button>
                )}
                {provider && platform && manage && supportsProviderAccounts(provider) && (
                  <Button onClick={() => setAccountProvider(provider)}>{t('llmProviderAccounts')}</Button>
                )}
                {'catalog_model_id' in row && row.catalog_model_id ? (
                  <Typography.Text type="secondary">{t('llmPlatformManaged')}</Typography.Text>
                ) : model && model.capability !== 'realtime' && model.capability !== 'fun_asr' && model.capability !== 'passthrough' && (
                  <Button onClick={() => setRouting(model)}>{t('llmFallbacks')}</Button>
                )}
                {manage && 'capability' in row && ['chat', 'chat_audio_input', 'chat_audio_output', 'gemini_generate', 'responses', 'responses_bridge', 'responses_auto', 'responses_state'].includes(row.capability) && (
                  <Button onClick={() => setChatPolicy(row)}>
                    {t(['responses', 'responses_bridge', 'responses_auto', 'responses_state'].includes(row.capability) ? 'llmHeadroomPolicy' : 'llmChatPolicy')}
                  </Button>
                )}
                {platform && manage && 'provider_id' in row && (
                  <Button onClick={() => setGranting(row)}>{t('llmGrantTeams')}</Button>
                )}
                {manage && !('shared' in row && row.shared) && !('catalog_model_id' in row && row.catalog_model_id) && (
                  <>
                    <Button onClick={() => open(row)}>{t('llmEdit')}</Button>
                    <Popconfirm title={t('llmDeleteConfirm')} onConfirm={() => write('DELETE', row)}>
                      <Button danger disabled={busy}>
                        {t('llmDelete')}
                      </Button>
                    </Popconfirm>
                  </>
                )}
              </Space>;
            },
          },
        ]}
      />
      {clientModel && openClientCallers && (
        <LlmClientSetup key={clientModel.id} model={clientModel}
          provider={providers.find(({ id }) => id === clientModel.provider_id)} api={api} root={root} t={t}
          close={() => setClientModel(undefined)} openCallers={() => openClientCallers(clientModel.id)} />
      )}
      {platform && manage && accountProvider && (
        <LlmProviderAccounts key={accountProvider.id} api={api} provider={accountProvider} t={t}
          close={() => setAccountProvider(undefined)} refreshAccess={handleAccountAccessDenied}
          primaryTagsSaved={() => refresh()}
          editPrimary={() => { setAccountProvider(undefined); open(accountProvider); }} />
      )}
      {granting && (
        <ModelTeamGrants api={api} t={t} model={granting} close={() => setGranting(undefined)}
          accessDenied={handleGrantAccessDenied} />
      )}
      {routing && (
        <LlmFallbacks
          key={routing.id}
          model={routing}
          providers={providers.filter((provider) => !provider.shared)}
          api={api}
          t={t}
          path={root + 'models/' + encodeURIComponent(routing.id) + '/fallbacks'}
          manage={manage}
          close={() => setRouting(undefined)}
          refresh={refresh}
        />
      )}
      {manage && chatPolicy && (
        <LlmChatPolicy
          key={chatPolicy.id}
          api={api}
          t={t}
          path={root + 'models/' + enc(chatPolicy.id) + '/chat-policy'}
          modelName={chatPolicy.name}
          headroomOnly={['responses', 'responses_bridge', 'responses_auto', 'responses_state'].includes(chatPolicy.capability)}
          statefulResponses={chatPolicy.capability === 'responses_state'}
          bridgeResponses={['responses_bridge', 'responses_auto'].includes(chatPolicy.capability)}
          primaryProviderId={chatPolicy.provider_id}
          fallbackPath={root + 'models/' + enc(chatPolicy.id) + '/fallbacks'}
          providers={providers}
          models={rows.filter((row): row is Model => 'capability' in row)}
          moreModels={next ? more : undefined}
          loadingModels={loading}
          close={closeChatPolicy}
          refresh={refresh}
        />
      )}
      {next && (
        <Button loading={loading} onClick={more}>
          {t('llmMore')}
        </Button>
      )}
      <Modal
        open={editor !== undefined}
        title={t(isProvider ? 'llmProvider' : 'llmModel')}
        onCancel={close}
        onOk={() => form.submit()}
        confirmLoading={busy}
        destroyOnHidden
      >
        {error && <Alert type="error" title={error} />}
        <Form
          form={form}
          layout="vertical"
          preserve={false}
          onFinish={(v) => write(editor === 'new' ? 'POST' : 'PUT', editor === 'new' ? undefined : editor, v)}
        >
          <Form.Item
            label={t('name')}
            name="name"
            rules={[{ required: true }, ...(!isProvider ? [{ pattern: /^(?=[a-z0-9*])[a-z0-9._/-]*\*?[a-z0-9._/-]*$/ }] : [])]}
          >
            <Input maxLength={128} disabled={!isProvider && editor !== 'new'} />
          </Form.Item>
          {isProvider ? (
            <>
              <Form.Item label={t('llmAdapter')} name="adapter" rules={[{ required: true }]}>
                <Select
                  disabled={editor !== 'new'}
                  onChange={() => form.setFieldValue('secret', '')}
                  options={providerAdapters.map((value) => ({
                    value,
                    label: t(adapterLabels[value]),
                  }))}
                />
              </Form.Item>
              <Form.Item label={t('llmBaseUrl')} name="base_url" rules={[{ required: true }]}
                extra={endpointHelp && t(endpointHelp)}>
                <Input maxLength={2048} placeholder={adapter === 'anthropic' ? 'https://api.anthropic.com/v1' : undefined} />
              </Form.Item>
              <LlmResourceTagFields name="tagRows" t={t} />
              <Form.Item label={t('llmCredential')} name="secretMode">
                <Select
                  options={(['keep', 'replace', 'clear'] as const).map((value) => ({
                    value,
                    label: t(value === 'keep' ? 'llmKeep' : value === 'clear' ? 'llmClear' : 'llmReplace'),
                  }))}
                />
              </Form.Item>
              {secretMode === 'replace' && (
                <Form.Item label={t('llmNewSecret')} name="secret" rules={[{ required: true }]}
                  extra={credentialHelp && t(credentialHelp)}>
                  <Input.Password key={adapter} autoComplete="new-password" maxLength={8192}
                    visibilityToggle={adapter !== 'bedrock' && adapter !== 'vertex'} />
                </Form.Item>
              )}
            </>
          ) : (
            <>
              <Form.Item label={t('llmProvider')} name="provider_id" rules={[{ required: true }]}>
                <Select
                  showSearch
                  optionFilterProp="label"
                  options={providers.filter((p) => !p.shared && supportsModelCapability(p.adapter, capability))
                    .map((p) => ({ value: p.id, label: p.name }))}
                />
              </Form.Item>
              <Form.Item label={t('llmCapability')} name="capability" rules={[{ required: true }]}>
                <Select
                  onChange={(value) => {
                    const provider = providers.find((item) => item.id === form.getFieldValue('provider_id'));
                    if (provider && !supportsModelCapability(provider.adapter, value)) {
                      form.setFieldValue('provider_id', undefined);
                    }
                  }}
                  options={[
                    { value: 'chat', label: t('llmCapabilityChat') },
                    { value: 'gemini_generate', label: t('llmCapabilityGeminiGenerate') },
                    { value: 'video', label: t('llmCapabilityVideo') },
                    { value: 'realtime', label: t('llmCapabilityRealtime') },
                    { value: 'fun_asr', label: t('llmCapabilityFunAsr') },
                    { value: 'passthrough', label: t('llmCapabilityPassthrough') },
                    { value: 'chat_audio_input', label: t('llmCapabilityChatAudioInput') },
                    { value: 'chat_audio_output', label: t('llmCapabilityChatAudioOutput') },
                    { value: 'embeddings', label: t('llmCapabilityEmbeddings') },
                    { value: 'decisions', label: t('llmCapabilityDecisions') },
                    { value: 'semantic_classifier', label: t('llmCapabilitySemanticClassifier') },
                    { value: 'files', label: t('llmCapabilityFiles') },
                    { value: 'batch', label: t('llmCapabilityBatch') },
                    { value: 'fine_tuning', label: t('llmCapabilityFineTuning') },
                    { value: 'rerank', label: t('llmCapabilityRerank') },
                    { value: 'speech', label: t('llmCapabilitySpeech') },
                    { value: 'image_generation', label: t('llmCapabilityImageGeneration') },
                    { value: 'image_editing', label: t('llmCapabilityImageEditing') },
                    { value: 'transcription', label: t('llmCapabilityAudioTranscription') },
                    { value: 'translation', label: t('llmCapabilityAudioTranslation') },
                    { value: 'responses', label: t('llmCapabilityResponses') },
                    { value: 'responses_bridge', label: t('llmCapabilityResponsesBridge') },
                    { value: 'responses_auto', label: t('llmCapabilityResponsesAuto') },
                    { value: 'responses_state', label: t('llmCapabilityResponsesStateful') },
                    { value: 'completions', label: t('llmCapabilityCompletions') },
                  ]}
                />
              </Form.Item>
              <Form.Item label={t(capability === 'passthrough' ? 'llmPassthroughOperation' : 'llmUpstreamModel')} name="provider_model" rules={[{ required: true }]}
                extra={modelHelp && t(modelHelp)}>
                <Input maxLength={255} />
              </Form.Item>
              {(cacheEligible || hasSavedCache) && (
                <>
                  <Form.Item label={t('llmAnthropicPromptCache')} name="promptCacheEnabled"
                    valuePropName="checked" extra={t('llmAnthropicPromptCacheHelp')}>
                    <Switch disabled={!cacheEligible && !promptCacheEnabled} />
                  </Form.Item>
                  {promptCacheEnabled && (
                    <>
                      <Form.Item label={t('llmAnthropicCacheTtl')} name="promptCacheTtl">
                        <Select options={[
                          { value: '5m', label: t('llmAnthropicCacheFiveMinutes') },
                          { value: '1h', label: t('llmAnthropicCacheOneHour') },
                        ]} />
                      </Form.Item>
                      <Form.Item label={t('llmAnthropicCacheBreakpoints')} name="promptCacheBreakpoints">
                        <Select options={[{ value: 1, label: '1' }, { value: 2, label: '2' }]} />
                      </Form.Item>
                    </>
                  )}
                </>
              )}
            </>
          )}
          <Form.Item label={t('llmEnabled')} name="enabled" valuePropName="checked">
            <Switch />
          </Form.Item>
        </Form>
      </Modal>
    </Space>
  );
}
