import { useCallback, useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import {
  Alert, App as AntApp, Button, Card, ConfigProvider, Form, Input,
  Layout, Menu, Select, Space, Typography
} from 'antd';
import enUS from 'antd/locale/en_US';
import zhCN from 'antd/locale/zh_CN';
import { resolveLocale, translate, type ConsoleLocale, type MessageKey } from './i18n';
import { ApiHttpError } from './api-error';
import { AuditPage } from './pages/AuditPage';
import { IdentityPage } from './pages/IdentityPage';
import { SessionsPage } from './pages/SessionsPage';
import { A2APage } from './pages/A2APage';
import { ServersPage } from './pages/ServersPage';
import { CatalogPage } from './pages/CatalogPage';
import { LlmPage } from './pages/LlmPage';
import { TokensPage } from './pages/TokensPage';
import { GatewayPage } from './pages/GatewayPage';
import { RootsPage } from './pages/RootsPage';
import { PluginsPage } from './pages/PluginsPage';
import { GrpcPage } from './pages/GrpcPage';
import { RegistryPage } from './pages/RegistryPage';
import { ObservabilityPage } from './pages/ObservabilityPage';
import { WorkloadsPage } from './pages/WorkloadsPage';
import { ImportExportPage } from './pages/ImportExportPage';
import { wantsRawApiResponse } from './raw-response';
import { PasswordPage } from './pages/PasswordPage';
import { PasswordRecovery } from './pages/PasswordRecovery';
import { consumeResetToken } from './password-data';
import './style.css';

type LoginFields = { username: string; password: string };
type LoginResponse = { access_token: string; token_type: string; token_use: 'session'; expires_in: number };
let initialResetToken = consumeResetToken(window.location, window.history);
// Persist only interactive session JWTs across reloads; pasted API/workload credentials remain memory-only.
const SESSION_TOKEN_STORAGE_KEY = 'clever.console.session-token';

function readStoredSessionToken(): string {
  try { return window.localStorage.getItem(SESSION_TOKEN_STORAGE_KEY) ?? ''; }
  catch { return ''; }
}

function storeSessionToken(token: string): void {
  try { window.localStorage.setItem(SESSION_TOKEN_STORAGE_KEY, token); }
  catch { /* Keep the console usable when browser storage is unavailable. */ }
}

function clearStoredSessionToken(expectedToken?: string): void {
  try {
    if (expectedToken !== undefined && window.localStorage.getItem(SESSION_TOKEN_STORAGE_KEY) !== expectedToken) return;
    window.localStorage.removeItem(SESSION_TOKEN_STORAGE_KEY);
  }
  catch { /* Keep the console usable when browser storage is unavailable. */ }
}

type Status = { type: 'info' | 'success' | 'error'; key?: MessageKey; text?: string };

function Console({ locale, onLocaleChange }: {
  locale: ConsoleLocale;
  onLocaleChange: (value: ConsoleLocale) => void;
}) {
  const t = useCallback((key: MessageKey) => translate(locale, key), [locale]);
  const tRef = useRef(t);
  tRef.current = t;
  const [loginForm] = Form.useForm<LoginFields>();
  const loginRequest = useRef<AbortController | null>(null);
  useEffect(() => () => loginRequest.current?.abort(), []);
  const [token, setToken] = useState(readStoredSessionToken);
  const [resetToken, setResetToken] = useState(() => { const value = initialResetToken; initialResetToken = null; return value; });
  const [showRecovery, setShowRecovery] = useState(Boolean(resetToken));
  const [tokenDraft, setTokenDraft] = useState('');
  const [activeSection, setActiveSection] = useState<'gateways' | 'audit' | 'identity' | 'sessions' | 'a2a' | 'servers' | 'catalog' | 'tokens' | 'roots' | 'password' | 'plugins' | 'importExport' | 'grpc' | 'registry' | 'observability' | 'workloads' | 'llm'>('gateways');
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Status>({ type: 'info', key: 'authIntro' });

  const api = useCallback(async (path: string, init: RequestInit = {}) => {
    if (!token) throw new Error(tRef.current('authRequired'));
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
    // Export documents and A2A replies can contain 64-bit or precise decimal values.
    // Retain successful response text for the corresponding page to inspect or save.
    const method = (init.method ?? 'GET').toUpperCase();
    if (response.ok && wantsRawApiResponse(path, method)) return raw;
    let body: unknown = null;
    try { body = raw ? JSON.parse(raw) : null; } catch { body = raw; }
    if (!response.ok) {
      if (response.status === 401) {
        clearStoredSessionToken(token);
        setToken(current => current === token ? '' : current);
      }
      const detail = body && typeof body === 'object' && 'detail' in body
        ? String((body as { detail: unknown }).detail)
        : response.status + ' ' + response.statusText;
      throw new ApiHttpError(response.status, detail, path === '/import' ? body : undefined);
    }
    return body;
  }, [token]);

  const onCurrentRevoked = useCallback((allSessions = false) => {
    loginRequest.current?.abort();
    setBusy(false);
    clearStoredSessionToken(allSessions ? undefined : token);
    setToken(current => allSessions || current === token ? '' : current);
    setActiveSection('gateways');
    setStatus({ type: 'info', key: 'sessionsCurrentRevoked' });
  }, [token]);

  async function login(fields: LoginFields) {
    if (loginRequest.current) return;
    const controller = new AbortController();
    loginRequest.current = controller;
    setBusy(true);
    try {
      const response = await fetch('/auth/login', {
        method: 'POST',
        credentials: 'omit',
        signal: controller.signal,
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(fields)
      });
      const body = await response.json() as LoginResponse | { detail?: string };
      if (controller.signal.aborted) return;
      if (!response.ok
        || !('access_token' in body)
        || typeof body.access_token !== 'string'
        || body.token_use !== 'session') {
        throw new Error('detail' in body ? body.detail ?? t('loginFailed') : t('loginFailed'));
      }
      storeSessionToken(body.access_token);
      setToken(body.access_token);
      setTokenDraft('');
      setActiveSection('gateways');
      setStatus({ type: 'success', key: 'sessionEstablished' });
    } catch (error) {
      if (!controller.signal.aborted) setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      if (loginRequest.current === controller) {
        loginRequest.current = null;
        loginForm.setFieldValue('password', '');
        if (!controller.signal.aborted) setBusy(false);
      }
    }
  }

  if (!token) return (
    <Layout className="login-layout">
      <div className="login-top"><Typography.Text strong className="brand">CLEVER</Typography.Text>
        <Select<ConsoleLocale> aria-label={t('language')} className="language-selector" value={locale}
          onChange={onLocaleChange} options={[{ label: '简体中文', value: 'zh-CN' }, { label: 'English', value: 'en-US' }]} />
      </div>
      <main className="login-main">
        <div className="login-intro"><span className="eyebrow">CLEVER · CONTROL PLANE</span>
          <Typography.Title>{t('welcomeTitle')}</Typography.Title>
          <Typography.Paragraph>{t('welcomeDescription')}</Typography.Paragraph>
        </div>
        {showRecovery ? <PasswordRecovery token={resetToken} t={t} onBack={() => { setResetToken(null); setShowRecovery(false); }} /> : <Card className="login-card" bordered={false}>
          <Typography.Title level={3}>{t('signIn')}</Typography.Title>
          <Typography.Paragraph type="secondary">{t('loginSubtitle')}</Typography.Paragraph>
          <Form<LoginFields> form={loginForm} layout="vertical" onFinish={login} requiredMark={false}>
            <Form.Item name="username" label={t('username')} rules={[{ required: true, message: t('usernameRequired') }]}>
              <Input size="large" autoComplete="username" />
            </Form.Item>
            <Form.Item name="password" label={t('password')} rules={[{ required: true, message: t('passwordRequired') }]}>
              <Input.Password size="large" autoComplete="current-password" />
            </Form.Item>
            {status.type === 'error' && <Alert className="login-error" showIcon type="error" message={status.text ?? t('loginFailed')} />}
            {status.key === 'passwordChanged' && <Alert showIcon type="success" message={t('passwordChanged')} />}
            <Button block size="large" htmlType="submit" type="primary" loading={busy}>{t('signIn')}</Button>
          </Form>
          <Button type="link" disabled={busy} onClick={() => { setResetToken(null); setShowRecovery(true); }}>{t('passwordForgot')}</Button>
          <div className="token-login"><Typography.Text type="secondary">{t('credentialsHint')}</Typography.Text>
            <Space.Compact block><Input.Password aria-label={t('tokenAria')} value={tokenDraft} autoComplete="off"
              onChange={event => setTokenDraft(event.target.value)} placeholder={t('tokenPlaceholder')} />
              <Button disabled={busy || !tokenDraft.trim()} onClick={() => { clearStoredSessionToken(); setToken(tokenDraft.trim()); setTokenDraft(''); }}>{t('continueAction')}</Button>
            </Space.Compact>
          </div>
        </Card>}
        <div className="login-footer">{t('footer')}</div>
      </main>
    </Layout>
  );

  return (
    <Layout className="console-layout">
      <Layout.Sider className="console-sidebar" width={224} breakpoint="lg" collapsedWidth="0">
        <div className="sidebar-brand"><span className="brand-mark">C</span><Typography.Text strong className="brand">CLEVER</Typography.Text></div>
        <div className="sidebar-label">{t('workspace')}</div>
        <Menu mode="inline" selectedKeys={[activeSection]} onClick={({ key }) => {
          if (key === 'gateways' || key === 'audit' || key === 'identity' || key === 'sessions' || key === 'a2a' || key === 'servers' || key === 'catalog' || key === 'tokens' || key === 'roots' || key === 'password' || key === 'plugins' || key === 'importExport' || key === 'grpc' || key === 'registry' || key === 'observability' || key === 'workloads' || key === 'llm') setActiveSection(key);
        }} items={[
          { key: 'observability', label: t('navObservability') },
          { key: 'gateways', label: t('navGateways') },
          { key: 'a2a', label: t('navA2a') },
          { key: 'grpc', label: t('navGrpc') },
          { key: 'servers', label: t('navServers') },
          { key: 'catalog', label: t('navCatalog') },
          { key: 'registry', label: t('navRegistry') },
          { key: 'llm', label: t('navLlm') },
          { key: 'tokens', label: t('navTokens') },
          { key: 'workloads', label: t('navWorkloads') },
          { key: 'roots', label: t('navRoots') },
          { key: 'plugins', label: t('navPlugins') },
          { key: 'importExport', label: t('navImportExport') },
          { key: 'password', label: t('navPassword') },
          { key: 'audit', label: t('navAudit') },
          { key: 'identity', label: t('navIdentity') },
          { key: 'sessions', label: t('navSessions') }
        ]} />
      </Layout.Sider>
      <Layout>
        <Layout.Header className="console-header">
          <Typography.Text strong>{t('pageTitle')}</Typography.Text>
          <Space size="middle" className="header-actions">
            <Select<ConsoleLocale> aria-label={t('language')} className="language-selector" value={locale}
              onChange={onLocaleChange} options={[{ label: '简体中文', value: 'zh-CN' }, { label: 'English', value: 'en-US' }]} />
            <Button onClick={() => { setBusy(false); clearStoredSessionToken(); setToken(''); setActiveSection('gateways'); setStatus({ type: 'info', key: 'credentialsCleared' }); }}>{t('clearCredentials')}</Button>
          </Space>
        </Layout.Header>
        <Layout.Content className="console-content">
          <div className="page-heading">
            <Typography.Text type="secondary">{t('workspace')} / {t(activeSection === 'gateways' ? 'navGateways' : activeSection === 'audit' ? 'navAudit' : activeSection === 'identity' ? 'navIdentity' : activeSection === 'a2a' ? 'navA2a' : activeSection === 'servers' ? 'navServers' : activeSection === 'catalog' ? 'navCatalog' : activeSection === 'llm' ? 'navLlm' : activeSection === 'tokens' ? 'navTokens' : activeSection === 'roots' ? 'navRoots' : activeSection === 'password' ? 'navPassword' : activeSection === 'plugins' ? 'navPlugins' : activeSection === 'importExport' ? 'navImportExport' : activeSection === 'grpc' ? 'navGrpc' : activeSection === 'registry' ? 'navRegistry' : activeSection === 'observability' ? 'navObservability' : activeSection === 'workloads' ? 'navWorkloads' : 'navSessions')}</Typography.Text>
            <Typography.Title level={2}>{t(activeSection === 'gateways' ? 'navGateways' : activeSection === 'audit' ? 'navAudit' : activeSection === 'identity' ? 'navIdentity' : activeSection === 'a2a' ? 'navA2a' : activeSection === 'servers' ? 'navServers' : activeSection === 'catalog' ? 'navCatalog' : activeSection === 'llm' ? 'navLlm' : activeSection === 'tokens' ? 'navTokens' : activeSection === 'roots' ? 'navRoots' : activeSection === 'password' ? 'navPassword' : activeSection === 'plugins' ? 'navPlugins' : activeSection === 'importExport' ? 'navImportExport' : activeSection === 'grpc' ? 'navGrpc' : activeSection === 'registry' ? 'navRegistry' : activeSection === 'observability' ? 'navObservability' : activeSection === 'workloads' ? 'navWorkloads' : 'navSessions')}</Typography.Title>
          </div>
        {activeSection === 'gateways' ? (
          <GatewayPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'a2a' ? (
          <A2APage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'servers' ? (
          <ServersPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'catalog' ? (
          <CatalogPage api={api} t={t} />
        ) : activeSection === 'llm' ? (
          <LlmPage key={token} api={api} t={t} onOpenTeams={() => setActiveSection('identity')} />
        ) : activeSection === 'tokens' ? (
          <TokensPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'roots' ? (
          <RootsPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'workloads' ? (
          <WorkloadsPage api={api} authenticated={Boolean(token)} t={t} locale={locale} />
        ) : activeSection === 'observability' ? (
          <ObservabilityPage api={api} t={t} />
        ) : activeSection === 'registry' ? (
          <RegistryPage api={api} t={t} />
        ) : activeSection === 'grpc' ? (
          <GrpcPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'importExport' ? (
          <ImportExportPage api={api} authenticated={Boolean(token)} t={t} />
        ) : activeSection === 'plugins' ? (
          <PluginsPage api={api} t={t} />
        ) : activeSection === 'password' ? (
          <PasswordPage api={api} authenticated={Boolean(token)} t={t} onChanged={() => { onCurrentRevoked(); setStatus({ type: 'success', key: 'passwordChanged' }); }} />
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
      token: { colorPrimary: '#1677ff', borderRadius: 8, fontFamily: 'Inter, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif' }
    }}>
      <AntApp><Console locale={locale} onLocaleChange={setLocale} /></AntApp>
    </ConfigProvider>
  );
}

createRoot(document.getElementById('root')!).render(<Root />);
