import { useCallback, useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import {
  Alert, App as AntApp, Button, Card, ConfigProvider, Form, Input,
  Layout, Popconfirm, Select, Space, Table, Tabs, Tag, Typography, theme
} from 'antd';
import type { TableProps } from 'antd';
import enUS from 'antd/locale/en_US';
import zhCN from 'antd/locale/zh_CN';
import { resolveLocale, translate, type ConsoleLocale, type MessageKey } from './i18n';
import { ApiHttpError } from './api-error';
import { AuditPage } from './pages/AuditPage';
import { IdentityPage } from './pages/IdentityPage';
import { SessionsPage } from './pages/SessionsPage';
import './style.css';

type Visibility = 'public' | 'private' | 'team';
type Gateway = {
  id: string; name: string; url: string; transport: string;
  enabled: boolean; visibility: Visibility; team_id: string | null;
  version: number; tool_count: number; prompt_count: number; resource_count: number;
};
type LoginFields = { username: string; password: string };
type CreateFields = { name: string; url: string; visibility: Visibility; team_id?: string };
type LoginResponse = { access_token: string; token_type: string; token_use: 'session'; expires_in: number };
type Status = { type: 'info' | 'success' | 'error'; key?: MessageKey; text?: string };
const visibilityColors: Record<Visibility, string> = {
  public: 'green', private: 'gold', team: 'blue'
};

function Console({ locale, onLocaleChange }: {
  locale: ConsoleLocale;
  onLocaleChange: (value: ConsoleLocale) => void;
}) {
  const t = useCallback((key: MessageKey) => translate(locale, key), [locale]);
  const [loginForm] = Form.useForm<LoginFields>();
  const [createForm] = Form.useForm<CreateFields>();
  const visibility = Form.useWatch('visibility', createForm);
  const [token, setToken] = useState('');
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [activeSection, setActiveSection] = useState<'gateways' | 'audit' | 'identity' | 'sessions'>('gateways');
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Status>({ type: 'info', key: 'authIntro' });

  const api = useCallback(async (path: string, init: RequestInit = {}) => {
    if (!token) throw new Error(t('authRequired'));
    const response = await fetch(path, {
      ...init,
      headers: {
        'content-type': 'application/json',
        authorization: 'Bearer ' + token,
        ...(init.headers ?? {})
      }
    });
    if (response.status === 204) return null;
    const raw = await response.text();
    let body: unknown = null;
    try { body = raw ? JSON.parse(raw) : null; } catch { body = raw; }
    if (!response.ok) {
      const detail = body && typeof body === 'object' && 'detail' in body
        ? String((body as { detail: unknown }).detail)
        : response.status + ' ' + response.statusText;
      throw new ApiHttpError(response.status, detail);
    }
    return body;
  }, [token, t]);

  const onCurrentRevoked = useCallback(() => {
    setToken('');
    setGateways([]);
    setActiveSection('gateways');
    setStatus({ type: 'info', key: 'sessionsCurrentRevoked' });
  }, []);

  const refresh = useCallback(async () => {
    setBusy(true);
    try {
      setGateways(await api('/gateways') as Gateway[]);
      setStatus({ type: 'success', key: 'registryRefreshed' });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      setBusy(false);
    }
  }, [api]);

  async function login(fields: LoginFields) {
    setBusy(true);
    try {
      const response = await fetch('/auth/login', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(fields)
      });
      const body = await response.json() as LoginResponse | { detail?: string };
      if (!response.ok || !('access_token' in body)) {
        throw new Error('detail' in body ? body.detail ?? t('loginFailed') : t('loginFailed'));
      }
      setToken(body.access_token);
      setGateways([]);
      setActiveSection('gateways');
      setStatus({ type: 'success', key: 'sessionEstablished' });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      // Never retain the submitted login password on either success or failure.
      loginForm.setFieldValue('password', '');
      setBusy(false);
    }
  }

  async function create(fields: CreateFields) {
    setBusy(true);
    try {
      const payload: Record<string, unknown> = {
        name: fields.name, url: fields.url, transport: 'streamable-http',
        enabled: true, visibility: fields.visibility
      };
      if (fields.visibility === 'team') payload.team_id = fields.team_id;
      await api('/gateways', { method: 'POST', body: JSON.stringify(payload) });
      createForm.resetFields(['name', 'url', 'team_id']);
      setGateways(await api('/gateways') as Gateway[]);
      setStatus({ type: 'success', key: 'gatewayRegistered' });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      setBusy(false);
    }
  }

  async function mutate(path: string, method: 'POST' | 'DELETE') {
    setBusy(true);
    try {
      await api(path, { method, body: method === 'POST' ? '{}' : undefined });
      setGateways(await api('/gateways') as Gateway[]);
      setStatus({ type: 'success', key: 'operationCompleted' });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      setBusy(false);
    }
  }

  const columns: TableProps<Gateway>['columns'] = [
    {
      title: t('gateway'), key: 'name',
      render: (_value: unknown, gateway: Gateway) => (
        <Space orientation="vertical" size={0} className="gateway-identity">
          <Typography.Text strong>{gateway.name}</Typography.Text>
          <Typography.Text type="secondary" ellipsis={{ tooltip: gateway.url }} className="gateway-url">
            {gateway.url}
          </Typography.Text>
        </Space>
      )
    },
    {
      title: t('visibility'), dataIndex: 'visibility', key: 'visibility',
      render: (value: Visibility) => <Tag color={visibilityColors[value]}>{t(value)}</Tag>
    },
    { title: t('tools'), dataIndex: 'tool_count', key: 'tools' },
    { title: t('prompts'), dataIndex: 'prompt_count', key: 'prompts' },
    { title: t('resources'), dataIndex: 'resource_count', key: 'resources' },
    {
      title: t('actions'), key: 'actions',
      render: (_value: unknown, gateway: Gateway) => (
        <Space size="small">
          <Button disabled={busy || !token}
            onClick={() => { void mutate('/gateways/' + gateway.id + '/refresh', 'POST'); }}>
            {t('discover')}
          </Button>
          <Popconfirm title={t('deleteGateway')} description={t('deleteGatewayDescription')}
            okText={t('delete')} cancelText={t('cancel')} okButtonProps={{ danger: true, loading: busy }}
            onConfirm={() => mutate('/gateways/' + gateway.id, 'DELETE')}>
            <Button danger disabled={busy || !token}>{t('delete')}</Button>
          </Popconfirm>
        </Space>
      )
    }
  ];

  return (
    <Layout className="console-layout">
      <Layout.Header className="console-header">
        <Space align="center">
          <Typography.Text strong className="brand">CLEVER</Typography.Text>
          <Tag color="cyan">MCP 2026-07-28</Tag>
        </Space>
        <Space size="middle" className="header-actions">
          <Typography.Text type="secondary">{t('subtitle')}</Typography.Text>
          <Select<ConsoleLocale> aria-label={t('language')} className="language-selector"
            value={locale} onChange={onLocaleChange}
            options={[{ label: '简体中文', value: 'zh-CN' }, { label: 'English', value: 'en-US' }]} />
        </Space>
      </Layout.Header>
      <Layout.Content className="console-content">
        <div className="page-heading">
          <Typography.Title level={1}>{t('pageTitle')}</Typography.Title>
          <Typography.Paragraph type="secondary">
            {t('pageDescription')}
          </Typography.Paragraph>
        </div>
        <Card title={t('loginTitle')} className="console-card">
          <Form<LoginFields> form={loginForm} layout="vertical" onFinish={login}>
            <div className="login-grid">
              <Form.Item name="username" label={t('username')}
                rules={[{ required: true, message: t('usernameRequired') }]}>
                <Input autoComplete="username" />
              </Form.Item>
              <Form.Item name="password" label={t('password')}
                rules={[{ required: true, message: t('passwordRequired') }]}>
                <Input.Password autoComplete="current-password" />
              </Form.Item>
              <Form.Item className="form-action">
                <Button htmlType="submit" type="primary" loading={busy}>{t('signIn')}</Button>
              </Form.Item>
            </div>
          </Form>
          <Typography.Text type="secondary" className="credential-caption">
            {t('credentialsHint')}
          </Typography.Text>
          <div className="token-grid">
            <Input.Password aria-label={t('tokenAria')} value={token}
              autoComplete="off" onChange={event => {
                setToken(event.target.value);
                setGateways([]);
                setActiveSection('gateways');
              }}
              placeholder={t('tokenPlaceholder')} />
            <Button onClick={() => { void refresh(); }} disabled={busy || !token}>{t('loadRegistry')}</Button>
            <Button disabled={busy || !token} onClick={() => {
              setToken('');
              setGateways([]);
              setActiveSection('gateways');
              setStatus({ type: 'info', key: 'credentialsCleared' });
            }}>{t('clearCredentials')}</Button>
          </div>
        </Card>
        <Tabs className="console-navigation" activeKey={activeSection}
          onChange={key => {
            if (key === 'gateways' || key === 'audit' || key === 'identity' || key === 'sessions') setActiveSection(key);
          }}
          items={[
            { key: 'gateways', label: t('navGateways') },
            { key: 'audit', label: t('navAudit'), disabled: !token },
            { key: 'identity', label: t('navIdentity'), disabled: !token },
            { key: 'sessions', label: t('navSessions'), disabled: !token }
          ]} />
        {activeSection === 'gateways' ? (
          <>
        <Card title={t('registryTitle')} className="console-card"
          extra={<Button onClick={() => { void refresh(); }} disabled={busy || !token}>{t('refreshView')}</Button>}>
          <Table<Gateway> rowKey="id" columns={columns} dataSource={gateways} loading={busy}
            pagination={{ pageSize: 10, hideOnSinglePage: true }} scroll={{ x: 780 }}
            locale={{ emptyText: t('emptyRegistry') }} />
        </Card>
        <Card title={t('addBackend')} className="console-card">
          <Form<CreateFields> form={createForm} layout="vertical"
            initialValues={{ visibility: 'public' }} onFinish={create}>
            <div className="create-grid">
              <Form.Item name="name" label={t('name')}
                rules={[{ required: true, message: t('nameRequired') }]}>
                <Input placeholder="payments-mcp" />
              </Form.Item>
              <Form.Item name="url" label={t('endpoint')} rules={[
                { required: true, message: t('endpointRequired') },
                { type: 'url', message: t('endpointInvalid') }
              ]}>
                <Input placeholder="https://mcp.example.com/mcp" />
              </Form.Item>
              <Form.Item name="visibility" label={t('visibility')} rules={[{ required: true }]}>
                <Select options={[
                  { label: t('public'), value: 'public' },
                  { label: t('private'), value: 'private' },
                  { label: t('team'), value: 'team' }
                ]} />
              </Form.Item>
              {visibility === 'team' && (
                <Form.Item name="team_id" label={t('teamId')}
                  rules={[{ required: true, message: t('teamIdRequired') }]}>
                  <Input placeholder={t('teamIdentifier')} />
                </Form.Item>
              )}
            </div>
            <Button htmlType="submit" type="primary" loading={busy} disabled={!token}>
              {t('registerDiscover')}
            </Button>
          </Form>
        </Card>
          </>
        ) : activeSection === 'audit' ? (
          <AuditPage api={api} authenticated={Boolean(token)} locale={locale} t={t} />
        ) : activeSection === 'identity' ? (
          <IdentityPage api={api} authenticated={Boolean(token)} locale={locale} t={t} />
        ) : (
          <SessionsPage api={api} authenticated={Boolean(token)} locale={locale} t={t}
            onCurrentRevoked={onCurrentRevoked} />
        )}
        <Alert showIcon type={status.type} message={status.key ? t(status.key) : status.text ?? ''} />
      </Layout.Content>
      <Layout.Footer className="console-footer">
        <Typography.Text type="secondary">{t('footer')}</Typography.Text>
      </Layout.Footer>
    </Layout>
  );
}

function Root() {
  const [locale, setLocale] = useState<ConsoleLocale>(() => {
    let preference: string | null = null;
    try { preference = window.localStorage.getItem('clever.console.locale'); }
    catch { /* Browser storage may be disabled; use browser language. */ }
    return resolveLocale(preference, window.navigator.languages);
  });

  useEffect(() => {
    document.documentElement.lang = locale;
    try { window.localStorage.setItem('clever.console.locale', locale); }
    catch { /* Never block the console if browser storage is disabled. */ }
  }, [locale]);

  return (
    <ConfigProvider locale={locale === 'zh-CN' ? zhCN : enUS} theme={{
      algorithm: theme.darkAlgorithm,
      token: {
        colorPrimary: '#59d5b2', colorBgBase: '#090d14',
        colorTextBase: '#e8edf7', borderRadius: 10
      }
    }}>
      <AntApp><Console locale={locale} onLocaleChange={setLocale} /></AntApp>
    </ConfigProvider>
  );
}

createRoot(document.getElementById('root')!).render(<Root />);
