import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Form, Input, InputNumber, Modal, Popconfirm, Popover, Select, Space, Table, Tag, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { readCallerToken, readTokens, tokenPayload, type Token, type TokenFields } from '../token-data';
import type { Model } from '../llm-data';
import { ApiHttpError } from '../api-error';
import { createTokenAccessGuard, isTokenAccessDenied, shouldHandleTokenListFailure, tokenIssueGuard } from '../token-issue-guard';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Fields = TokenFields & { modelIds?: string[] };
type Props = {
  api: Api;
  authenticated: boolean;
  llm?: { team: string | null; models: Model[]; preferredModelId?: string; moreModels?: () => void; loadingMore: boolean };
  t: (key: MessageKey) => string;
};

function visibleTokens(body: unknown, team?: string | null) {
  const tokens = readTokens(body);
  if (team === undefined) return tokens;
  if (team === null) return tokens.filter(token => token.teams?.length === 0 && token.permissions.includes('llm.invoke'));
  return tokens.filter(token => token.teams?.length === 1 && token.teams[0] === team &&
    (token.permissions.includes('llm.invoke') || token.permissions.includes('*')));
}

export function TokensPage({ api, authenticated, t, llm }: Props) {
  const [form] = Form.useForm<Fields>();
  const [tokens, setTokens] = useState<Token[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [grants, setGrants] = useState<ReturnType<typeof readCallerToken> | null>(null);
  const [modelIds, setModelIds] = useState<string[]>([]);
  const [suspended, setSuspended] = useState(false);
  const detailRead = useRef(0);
  const team = llm?.team;
  const [revision, setRevision] = useState(0);
  const [open, setOpen] = useState(false);
  const [secret, setSecret] = useState('');
  const guard = tokenIssueGuard(api);
  const access = useMemo(createTokenAccessGuard, [api, authenticated]);
  const [issueBlocked, setIssueBlocked] = useState(() => guard.blocked());
  const [needsReview, setNeedsReview] = useState(() => guard.needsReview());
  const [reviewed, setReviewed] = useState(false);
  const [listVerified, setListVerified] = useState(false);
  const lifecycle = useRef<AbortController | null>(null);
  const pendingIssue = useRef<number | null>(null);
  function showFailure(cause: unknown) {
    if (cause instanceof ApiHttpError && isTokenAccessDenied(cause.status)) {
      access.deny(); setListVerified(false); setTokens([]); setGrants(null); detailRead.current++; setSecret(''); setOpen(false); form.resetFields();
    }
    setError(cause instanceof Error ? cause.message : String(cause));
  }
  useEffect(() => {
    const controller = new AbortController();
    lifecycle.current = controller;
    setTokens([]); setGrants(null); detailRead.current++; setError(''); setSecret(''); setOpen(false); setBusy(false); setIssueBlocked(guard.blocked()); setNeedsReview(guard.needsReview()); setReviewed(false); setListVerified(false); form.resetFields();
    if (authenticated) {
      const generation = access.startRead();
      void api(team ? '/tokens?team_id=' + encodeURIComponent(team) : '/tokens', { signal: controller.signal, cache: 'no-store' }).then(body => {
        if (!controller.signal.aborted && access.isCurrent(generation)) {
          const rows = visibleTokens(body, team);
          if (access.loaded(generation)) { guard.listLoaded(); setIssueBlocked(guard.blocked()); setTokens(rows); setListVerified(true); }
        }
      }).catch(cause => { if (!controller.signal.aborted && shouldHandleTokenListFailure(access.isCurrent(generation), cause instanceof ApiHttpError ? cause.status : undefined)) showFailure(cause); });
    }
    return () => { if (pendingIssue.current !== null) guard.unknown(pendingIssue.current); pendingIssue.current = null; controller.abort(); access.deny(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, authenticated, form, guard, access, team]);
  useEffect(() => {
    if (!revision || !lifecycle.current || lifecycle.current.signal.aborted) return;
    const signal = lifecycle.current.signal;
    const generation = access.startRead();
    void api(team ? '/tokens?team_id=' + encodeURIComponent(team) : '/tokens', { signal, cache: 'no-store' }).then(body => {
      if (!signal.aborted && access.isCurrent(generation)) {
        const rows = visibleTokens(body, team);
        if (access.loaded(generation)) { guard.listLoaded(); setIssueBlocked(guard.blocked()); setTokens(rows); setListVerified(true); }
      }
    }).catch(cause => { if (!signal.aborted && shouldHandleTokenListFailure(access.isCurrent(generation), cause instanceof ApiHttpError ? cause.status : undefined)) showFailure(cause); });
  }, [revision, api, guard, access, team]);
  async function create(values: Fields) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !listVerified || !access.canManage() || guard.needsReview()) return;
    let payload: ReturnType<typeof tokenPayload>;
    try { payload = tokenPayload(llm ? {...values, permissions:"llm.invoke",teams:llm.team ?? ''} : values); } catch (cause) { setError(t(cause instanceof Error && cause.message === 'invalid_token_validity' ? 'tokensValidityInvalid' : 'tokensPermissionsRequired')); return; }
    const issue = guard.begin();
    if (issue === null) return;
    pendingIssue.current = issue;
    access.invalidateReads();
    setBusy(true); setIssueBlocked(true); setError('');
    try {
      const result = await api('/tokens', { method: 'POST', signal, cache: 'no-store', body: JSON.stringify(llm ? {...payload, allowed_model_ids:values.modelIds ?? []} : payload) }) as { access_token?: unknown };
      if (signal.aborted) return;
      if (typeof result?.access_token !== 'string' || !result.access_token) throw new Error(t('tokensInvalidResponse'));
      if (!access.canManage()) { guard.unknown(issue); pendingIssue.current = null; setIssueBlocked(true); setNeedsReview(true); setReviewed(false); return; }
      guard.success(issue); pendingIssue.current = null; setIssueBlocked(guard.blocked()); setSecret(result.access_token); setOpen(false); form.resetFields(); setRevision(v => v + 1);
    } catch (cause) {
      guard.unknown(issue);
      if (!signal.aborted) { pendingIssue.current = null; setIssueBlocked(true); setNeedsReview(true); setReviewed(false); setOpen(false); showFailure(cause); setRevision(v => v + 1); }
    }
    finally { if (!signal.aborted) setBusy(false); }
  }
  async function revoke(token: Token) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !listVerified || !access.canManage()) return;
    setBusy(true); setError('');
    try { await api('/tokens/' + encodeURIComponent(token.id), { method: 'DELETE', signal, cache: 'no-store' }); if (!signal.aborted) setRevision(v => v + 1); }
    catch (cause) { if (!signal.aborted) showFailure(cause); }
    finally { if (!signal.aborted) setBusy(false); }
  }
  async function viewGrants(token: Token) {
    const signal = lifecycle.current?.signal;
    const read = ++detailRead.current;
    if (!llm || !signal || signal.aborted || !listVerified || !access.canManage()) return;
    setGrants(null);
    setError('');
    try {
      const body = await api('/tokens/' + encodeURIComponent(token.id), { signal, cache: 'no-store' });
      if (signal.aborted || read !== detailRead.current || !access.canManage()) return;
      let detail;
      try {
        detail = readCallerToken(body, token.id, llm.team);
      } catch {
        throw new Error(t('tokensInvalidResponse'));
      }
      setModelIds(detail.ids);
      setSuspended(detail.suspended);
      setGrants(detail);
    } catch (cause) {
      if (!signal.aborted && read === detailRead.current) showFailure(cause);
    }
  }
  const editable = !!grants && !grants.token.is_revoked && grants.token.expires_at > Date.now() / 1000;
  const changedGrants = !!grants &&
    (modelIds.length !== grants.ids.length || modelIds.some(id => !grants.ids.includes(id)));
  const changedStatus = !!grants && suspended !== grants.suspended;

  async function saveGrants() {
    const signal = lifecycle.current?.signal;
    if (!grants || !editable || !signal || signal.aborted || busy || !listVerified || !access.canManage()) return;
    if (!changedGrants && !changedStatus) return;
    access.invalidateReads();
    setBusy(true);
    setError('');
    try {
      await api('/tokens/' + encodeURIComponent(grants.token.id), {
        method: 'PATCH',
        signal,
        cache: 'no-store',
        body: JSON.stringify({
          version: grants.version,
          ...(changedGrants ? { allowed_model_ids: modelIds } : {}),
          ...(changedStatus ? { suspended } : {}),
        }),
      });
      if (!signal.aborted) {
        setGrants(null);
        setRevision(v => v + 1);
      }
    } catch (cause) {
      if (!signal.aborted) {
        setGrants(null);
        showFailure(cause);
        if (!(cause instanceof ApiHttpError && isTokenAccessDenied(cause.status))) setRevision(v => v + 1);
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  const modelOptions = new Map(llm?.models.map(model => [model.id, model.name]));
  for (const id of grants?.ids ?? []) {
    if (!modelOptions.has(id)) modelOptions.set(id, id);
  }
  function openCreate() {
    guard.reviewed();
    setNeedsReview(false);
    setReviewed(false);
    const modelId = llm?.preferredModelId;
    form.setFieldValue('modelIds', modelId && llm?.models.some(model => model.id === modelId && model.enabled)
      ? [modelId] : undefined);
    setOpen(true);
  }
  return <Card title={t(llm?'llmCallers':'tokensTitle')} extra={<Space><Button disabled={!authenticated || busy} onClick={() => setRevision(v => v + 1)}>{t('refreshView')}</Button><Button type="primary" disabled={!authenticated || !listVerified || busy || issueBlocked || (needsReview && !reviewed) || Boolean(secret)} onClick={openCreate}>{t('tokensCreate')}</Button></Space>}>
    <Typography.Paragraph>{t(llm?'llmCallerHint':'tokensDescription')}</Typography.Paragraph>
    {error && <Alert showIcon type="error" message={error} />}
    {needsReview && <Alert showIcon type="warning" message={t('workloadIssueUncertain')} />}
    {needsReview && <Checkbox checked={reviewed} disabled={issueBlocked || !listVerified} onChange={event => setReviewed(event.target.checked)}>{t('workloadIssueReviewed')}</Checkbox>}
    {secret && <Alert showIcon type="warning" message={t('tokensOneTime')} description={<Space direction="vertical"><Typography.Text copyable code>{secret}</Typography.Text><Button onClick={() => setSecret('')}>{t('tokensDismiss')}</Button></Space>} />}
    {llm && grants && <Modal open title={t('llmGrants')}
      onCancel={() => { if (!busy) setGrants(null); }}
      onOk={() => void saveGrants()}
      okButtonProps={{ disabled: !editable || !listVerified || (!changedGrants && !changedStatus) }}
      cancelButtonProps={{ disabled: busy }} confirmLoading={busy}>
      <Typography.Paragraph copyable>{grants.token.id}</Typography.Paragraph>
      <Space orientation="vertical" style={{ display: 'flex' }}>
        <Select aria-label={t('llmGrants')} mode="multiple" maxCount={100} optionFilterProp="label"
          value={modelIds} onChange={setModelIds} disabled={!editable || busy} placeholder={t('llmNoGrants')}
          options={Array.from(modelOptions, ([value, label]) => ({ value, label }))} />
        {llm.moreModels && editable && <Button loading={llm.loadingMore} disabled={busy}
          onClick={llm.moreModels}>{t('llmMoreModels')}</Button>}
        <Checkbox checked={suspended} disabled={!editable || busy}
          onChange={event => setSuspended(event.target.checked)}>{t('llmSuspendCaller')}</Checkbox>
      </Space>
    </Modal>}
    <Table<Token> rowKey="id" dataSource={tokens} scroll={{ x: 850 }} columns={[
      { title: t('name'), dataIndex: 'name' }, ...(llm ? [{title:t('llmCallerId'),render:(_v:unknown,row:Token)=><Space orientation="vertical"><Typography.Text copyable>{row.id}</Typography.Text><Button onClick={()=>void viewGrants(row)}>{t('llmGrants')}</Button></Space>}] : []), { title: t('tokensOwner'), dataIndex: 'subject' },
      { title: t('tokensPermissions'), render: (_v, row) => row.permissions?.join(', ') },
      { title: t('tokensTeams'), render: (_v, row) => row.teams === null ? t('tokensUnrestricted') : row.teams?.join(', ') },
      { title: t('tokensExpires'), render: (_v, row) => { const date = new Date(row.expires_at * 1000); return Number.isNaN(date.getTime()) ? `${t('tokensExpiresEpoch')} ${row.expires_at}` : date.toLocaleString(); } },
      { title: t('tokensStatus'), render: (_v, row) => <Tag color={row.is_active ? 'green' : 'default'}>{t(row.is_active ? 'tokensActive' : row.suspended && !row.is_revoked ? 'llmCallerSuspended' : 'tokensInactive')}</Tag> },
      { title: t('actions'), render: (_v, row) => <Popconfirm title={t('tokensRevokeConfirm')} onConfirm={() => revoke(row)}><Button danger disabled={!authenticated || !listVerified || row.is_revoked || (!row.is_active && !row.suspended) || busy}>{t('tokensRevoke')}</Button></Popconfirm> }
    ]} />
    <Modal open={open} title={t('tokensCreate')} onCancel={() => { setOpen(false); form.resetFields(); }} onOk={() => form.submit()} confirmLoading={busy} destroyOnHidden>
      <Form<Fields> form={form} layout="vertical" onFinish={create} initialValues={{ validity: 30, validityUnit: 'days' }}>
        <Form.Item name="name" label={t('name')} rules={[{ required: true }]}><Input /></Form.Item>
        {llm ? <Form.Item name="modelIds" label={t('llmGrants')}><Select mode="multiple" maxCount={100} optionFilterProp="label" options={llm.models.map(m=>({value:m.id,label:m.name}))}/></Form.Item> : <><Form.Item name="permissions" label={<Space>{t('tokensPermissions')}<Popover trigger="click" title={t('tokensPermissionsHelpTitle')} content={<div style={{ maxWidth: 360 }}><Typography.Paragraph>{t('tokensPermissionsHelp')}</Typography.Paragraph><Typography.Paragraph>{t('tokensPermissionsDefinitions')}</Typography.Paragraph><Typography.Paragraph><Typography.Text strong>{t('tokensPermissionsExampleRead')}</Typography.Text><br /><Typography.Text code>tools.read, servers.use</Typography.Text></Typography.Paragraph><Typography.Paragraph><Typography.Text strong>{t('tokensPermissionsExampleCall')}</Typography.Text><br /><Typography.Text code>tools.read, tools.execute, servers.use</Typography.Text></Typography.Paragraph><Typography.Text type="secondary">{t('tokensPermissionsExampleNote')}</Typography.Text></div>}><Button type="text" size="small" shape="circle" aria-label={t('tokensPermissionsHelpTitle')}>?</Button></Popover></Space>} rules={[{ required: true }]} extra={t('tokensComma')}><Input /></Form.Item>
        <Form.Item name="teams" label={t('tokensTeams')} extra={t('tokensTeamHint')}><Input /></Form.Item></>}
        <Form.Item label={t('tokensValidity')} required extra={t('tokensValidityHint')}><Space.Compact block><Form.Item name="validity" noStyle rules={[{ required: true, type: 'number', min: 1 }]}><InputNumber min={1} precision={0} style={{ width: '65%' }} /></Form.Item><Form.Item name="validityUnit" noStyle rules={[{ required: true }]}><Select aria-label={t('tokensValidityUnit')} style={{ width: '35%' }} options={[{ value: 'minutes', label: t('tokensMinutes') }, { value: 'hours', label: t('tokensHours') }, { value: 'days', label: t('tokensDayUnit') }, { value: 'years', label: t('tokensYears') }]} /></Form.Item></Space.Compact></Form.Item>
      </Form>
    </Modal>
  </Card>;
}
