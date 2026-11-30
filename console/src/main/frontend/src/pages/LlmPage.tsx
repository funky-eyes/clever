import { useEffect, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Card,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Typography,
} from 'antd';
import type { MessageKey } from '../i18n';
import { readTeams, type TeamRecord } from '../identity-data';
import { ApiHttpError } from '../api-error';
import {
  llmPath,
  registryPage,
  registryPayload,
  type Collection,
  type LlmApi,
  type Model,
  type Provider,
  type RegistryFields,
  type RegistryRow,
} from '../llm-data';
import { TokensPage } from './TokensPage';
import { LlmFallbacks } from './LlmFallbacks';
import { LlmQuotaPanel, LlmUsagePanel } from './LlmReports';

export type LlmProps = { api: LlmApi; t: (key: MessageKey) => string };
const enc = encodeURIComponent;
const err = (cause: unknown, fallback: string) => (cause instanceof ApiHttpError ? cause.message : fallback);

export function LlmPage({ api, t }: LlmProps) {
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [draft, setDraft] = useState('');
  const [team, setTeam] = useState('');
  useEffect(() => {
    const c = new AbortController();
    void api('/teams', { signal: c.signal })
      .then((r) => {
        if (!c.signal.aborted) setTeams(readTeams(r));
      })
      .catch(() => {
        /* A scoped token may know the team ID without permission to list teams. */
      });
    return () => c.abort();
  }, [api]);
  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Space wrap>
        <AutoComplete
          aria-label={t('llmTeam')}
          placeholder={t('llmTeam')}
          value={draft}
          onChange={setDraft}
          style={{ width: 340 }}
          options={teams.map((v) => ({ value: v.id, label: v.name + ' · ' + v.id }))}
          filterOption={(s, v) => String(v?.label).toLowerCase().includes(s.toLowerCase())}
          onSelect={(id) => {
            setDraft(id);
            setTeam(id);
          }}
        />
        <Button onClick={() => setTeam(draft.trim())} disabled={!draft.trim()}>
          {t('llmOpenTeam')}
        </Button>
      </Space>
      {team && <TeamWorkspace key={team} team={team} api={api} t={t} />}
    </Space>
  );
}

type Pages = Record<Collection, ReturnType<typeof registryPage>>;
function TeamWorkspace({ team, api, t }: LlmProps & { team: string }) {
  const root = llmPath(team);
  const [pages, setPages] = useState<Pages>();
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const [loadingMore, setLoadingMore] = useState(false);
  const active = useRef<AbortController | null>(null);
  function refresh(reason = '') {
    active.current?.abort();
    setPages(undefined);
    setError(reason);
    setRevision((v) => v + 1);
  }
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
  const [tab, setTab] = useState('providers');
  return (
    <Card
      title={<Typography.Text copyable>{team}</Typography.Text>}
      extra={<Button onClick={() => refresh()}>{t('refreshView')}</Button>}
    >
      {error && <Alert type="error" title={error} showIcon />}
      {pages && (
        <Tabs
          activeKey={tab}
          onChange={setTab}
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
                  next={Boolean(pages[kind].next)}
                  more={() => void more(kind)}
                  loading={loadingMore}
                  refresh={refresh}
                />
              ),
            })),
            {
              key: 'callers',
              label: t('llmCallers'),
              children: <TokensPage authenticated api={api} t={t} llm={{ team, models }} />,
            },
            {
              key: 'quotas',
              label: t('llmQuotas'),
              children: (
                <LlmQuotaPanel api={api} t={t} team={team} models={models} providers={providers} manage={manage} />
              ),
            },
            {
              key: 'usage',
              label: t('llmUsage'),
              children: <LlmUsagePanel api={api} t={t} team={team} models={models} providers={providers} />,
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
  next: boolean;
  more: () => void;
  loading: boolean;
  refresh: (reason?: string) => void;
};
const adapterLabels = {
  openai: 'llmAdapterOpenAi',
  anthropic: 'llmAdapterAnthropic',
} as const;

const capabilityLabels = {
  chat: 'llmCapabilityChat',
  embeddings: 'llmCapabilityEmbeddings',
  responses: 'llmCapabilityResponses',
} as const;

function RegistryPanel({ api, t, root, kind, rows, providers, manage, next, more, loading, refresh }: RegistryProps) {
  const [routing, setRouting] = useState<Model>();
  const isProvider = kind === 'providers';
  const [form] = Form.useForm<RegistryFields>();
  const secretMode = Form.useWatch('secretMode', form);
  const capability = Form.useWatch('capability', form) ?? 'chat';
  const adapter = Form.useWatch('adapter', form) ?? 'openai';
  const [editor, setEditor] = useState<RegistryRow | 'new'>();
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
    form.setFieldsValue({
      name: row?.name ?? '',
      enabled: row?.enabled ?? true,
      secretMode: !row && isProvider ? 'replace' : 'keep',
      base_url: row && 'base_url' in row ? row.base_url : undefined,
      adapter: row && 'adapter' in row ? row.adapter : 'openai',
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
      await api(path, {
        method,
        signal: c.signal,
        body: values ? JSON.stringify(registryPayload(kind, values, row)) : undefined,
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
      {manage && (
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
                ? t(row.has_secret ? 'llmStored' : 'llmEmpty')
                : (providers.find((v) => v.id === row.provider_id)?.name ?? row.provider_id),
          },
          { title: t('llmEnabled'), render: (_, row) => t(row.enabled ? 'llmOn' : 'llmOff') },
          {
            title: t('actions'),
            render: (_, row) => (
              <Space>
                {'provider_id' in row && <Button onClick={() => setRouting(row)}>{t('llmFallbacks')}</Button>}
                {manage && (
                  <>
                    <Button onClick={() => open(row)}>{t('llmEdit')}</Button>
                    <Popconfirm title={t('llmDeleteConfirm')} onConfirm={() => write('DELETE', row)}>
                      <Button danger disabled={busy}>
                        {t('llmDelete')}
                      </Button>
                    </Popconfirm>
                  </>
                )}
              </Space>
            ),
          },
        ]}
      />
      {routing && (
        <LlmFallbacks
          key={routing.id}
          model={routing}
          providers={providers}
          api={api}
          t={t}
          path={root + 'models/' + encodeURIComponent(routing.id) + '/fallbacks'}
          manage={manage}
          close={() => setRouting(undefined)}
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
            rules={[{ required: true }, ...(!isProvider ? [{ pattern: /^[a-z0-9][a-z0-9._-]{0,127}$/ }] : [])]}
          >
            <Input maxLength={128} disabled={!isProvider && editor !== 'new'} />
          </Form.Item>
          {isProvider ? (
            <>
              <Form.Item label={t('llmAdapter')} name="adapter" rules={[{ required: true }]}>
                <Select
                  disabled={editor !== 'new'}
                  options={(['openai', 'anthropic'] as const).map((value) => ({
                    value,
                    label: t(adapterLabels[value]),
                  }))}
                />
              </Form.Item>
              <Form.Item label={t('llmBaseUrl')} name="base_url" rules={[{ required: true }]}>
                <Input maxLength={2048} placeholder={adapter === 'anthropic' ? 'https://api.anthropic.com/v1' : undefined} />
              </Form.Item>
              <Form.Item label={t('llmCredential')} name="secretMode">
                <Select
                  options={(['keep', 'replace', 'clear'] as const).map((value) => ({
                    value,
                    label: t(value === 'keep' ? 'llmKeep' : value === 'clear' ? 'llmClear' : 'llmReplace'),
                  }))}
                />
              </Form.Item>
              {secretMode === 'replace' && (
                <Form.Item label={t('llmNewSecret')} name="secret" rules={[{ required: true }]}>
                  <Input.Password autoComplete="new-password" maxLength={8192} />
                </Form.Item>
              )}
            </>
          ) : (
            <>
              <Form.Item label={t('llmProvider')} name="provider_id" rules={[{ required: true }]}>
                <Select
                  showSearch
                  optionFilterProp="label"
                  options={providers.filter((p) => p.adapter === 'openai' || capability === 'chat').map((p) => ({ value: p.id, label: p.name }))}
                />
              </Form.Item>
              <Form.Item label={t('llmCapability')} name="capability" rules={[{ required: true }]}>
                <Select
                  options={[
                    { value: 'chat', label: t('llmCapabilityChat') },
                    { value: 'embeddings', label: t('llmCapabilityEmbeddings') },
                    { value: 'responses', label: t('llmCapabilityResponses') },
                  ]}
                />
              </Form.Item>
              <Form.Item label={t('llmUpstreamModel')} name="provider_model" rules={[{ required: true }]}>
                <Input maxLength={255} />
              </Form.Item>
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
