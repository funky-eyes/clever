import React, { useCallback, useMemo, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import {
  ApiOutlined,
  AppstoreOutlined,
  AuditOutlined,
  DashboardOutlined,
  DeleteOutlined,
  ReloadOutlined,
  SafetyCertificateOutlined,
  SettingOutlined,
  TeamOutlined,
} from '@ant-design/icons';
import { App as AntApp, Button, ConfigProvider, Flex, Input, Space, Tag, Typography, theme } from 'antd';
import {
  ModalForm,
  PageContainer,
  ProColumns,
  ProFormSelect,
  ProFormText,
  ProLayout,
  ProTable,
  StatisticCard,
  type ActionType,
} from '@ant-design/pro-components';
import { AuditPage } from './pages/AuditPage';
import { IdentityPage } from './pages/IdentityPage';
import './style.css';

type Gateway = {
  id: string;
  name: string;
  url: string;
  transport: string;
  enabled: boolean;
  visibility: 'public' | 'private' | 'team';
  team_id: string | null;
  version: number;
  tool_count: number;
  prompt_count: number;
  resource_count: number;
};

type LoginResponse = {
  access_token: string;
  token_type: string;
  token_use: 'session';
  expires_in: number;
};

type GatewayForm = {
  name: string;
  url: string;
  visibility: Gateway['visibility'];
  team_id?: string;
};

const menuRoutes = [
  { path: '/dashboard', name: 'Overview', icon: <DashboardOutlined /> },
  { path: '/gateways', name: 'MCP Gateways', icon: <ApiOutlined /> },
  { path: '/virtual-servers', name: 'Virtual Servers', icon: <AppstoreOutlined />, disabled: true },
  { path: '/identity', name: 'Identity & Access', icon: <TeamOutlined /> },
  { path: '/policy', name: 'Policy & Rate Limit', icon: <SafetyCertificateOutlined />, disabled: true },
  { path: '/audit', name: 'Audit Trail', icon: <AuditOutlined /> },
  { path: '/settings', name: 'Settings', icon: <SettingOutlined />, disabled: true },
];

function ConsoleApp() {
  const { message } = AntApp.useApp();
  const [token, setToken] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [loading, setLoading] = useState(false);
  const [pathname, setPathname] = useState('/gateways');
  const actionRef = useRef<ActionType | undefined>(undefined);

  const api = useCallback(async (path: string, init: RequestInit = {}) => {
    if (!token) throw new Error('Authenticate or enter a bearer credential first.');
    const response = await fetch(path, {
      ...init,
      headers: {
        'content-type': 'application/json',
        authorization: `Bearer ${token}`,
        ...(init.headers ?? {}),
      },
    });
    if (response.status === 204) return null;
    const text = await response.text();
    let body: unknown = null;
    try {
      body = text ? JSON.parse(text) : null;
    } catch {
      body = text;
    }
    if (!response.ok) {
      const detail = typeof body === 'object' && body && 'detail' in body
        ? String((body as { detail: unknown }).detail)
        : `${response.status} ${response.statusText}`;
      throw new Error(detail);
    }
    return body;
  }, [token]);

  const loadGateways = useCallback(async () => {
    setLoading(true);
    try {
      const rows = await api('/gateways') as Gateway[];
      setGateways(rows);
      actionRef.current?.reload();
      return rows;
    } finally {
      setLoading(false);
    }
  }, [api]);

  const login = useCallback(async () => {
    setLoading(true);
    try {
      const response = await fetch('/auth/login', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      const body = await response.json() as LoginResponse | { detail?: string };
      if (!response.ok || !('access_token' in body)) {
        throw new Error('detail' in body ? body.detail ?? 'Login failed' : 'Login failed');
      }
      setToken(body.access_token);
      setPassword('');
      message.success('Management session established');
    } catch (error) {
      message.error(error instanceof Error ? error.message : String(error));
    } finally {
      setLoading(false);
    }
  }, [message, password, username]);

  const createGateway = useCallback(async (values: GatewayForm) => {
    try {
      const payload: Record<string, unknown> = {
        name: values.name,
        url: values.url,
        transport: 'streamable-http',
        enabled: true,
        visibility: values.visibility,
      };
      if (values.visibility === 'team') payload.team_id = values.team_id;
      await api('/gateways', { method: 'POST', body: JSON.stringify(payload) });
      await loadGateways();
      message.success('Gateway registered and discovered');
      return true;
    } catch (error) {
      message.error(error instanceof Error ? error.message : String(error));
      return false;
    }
  }, [api, loadGateways, message]);

  const mutateGateway = useCallback(async (gateway: Gateway, operation: 'refresh' | 'delete') => {
    setLoading(true);
    try {
      if (operation === 'refresh') {
        await api(`/gateways/${gateway.id}/refresh`, { method: 'POST', body: '{}' });
        message.success(`Refreshed ${gateway.name}`);
      } else {
        await api(`/gateways/${gateway.id}`, { method: 'DELETE' });
        message.success(`Deleted ${gateway.name}`);
      }
      await loadGateways();
    } catch (error) {
      message.error(error instanceof Error ? error.message : String(error));
    } finally {
      setLoading(false);
    }
  }, [api, loadGateways, message]);

  const totals = useMemo(() => gateways.reduce((acc, gateway) => ({
    tools: acc.tools + gateway.tool_count,
    prompts: acc.prompts + gateway.prompt_count,
    resources: acc.resources + gateway.resource_count,
  }), { tools: 0, prompts: 0, resources: 0 }), [gateways]);

  const columns = useMemo<ProColumns<Gateway>[]>(() => [
    {
      title: 'Gateway',
      dataIndex: 'name',
      copyable: true,
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text strong>{row.name}</Typography.Text>
          <Typography.Text type="secondary" className="endpoint">{row.url}</Typography.Text>
        </Space>
      ),
    },
    {
      title: 'Visibility',
      dataIndex: 'visibility',
      valueType: 'select',
      valueEnum: {
        public: { text: 'Public', status: 'Success' },
        private: { text: 'Private', status: 'Default' },
        team: { text: 'Team', status: 'Processing' },
      },
      width: 120,
    },
    { title: 'Transport', dataIndex: 'transport', search: false, width: 150 },
    { title: 'Tools', dataIndex: 'tool_count', search: false, width: 80 },
    { title: 'Prompts', dataIndex: 'prompt_count', search: false, width: 90 },
    { title: 'Resources', dataIndex: 'resource_count', search: false, width: 100 },
    {
      title: 'Status',
      dataIndex: 'enabled',
      search: false,
      width: 100,
      render: (_, row) => <Tag color={row.enabled ? 'success' : 'default'}>{row.enabled ? 'Enabled' : 'Disabled'}</Tag>,
    },
    {
      title: 'Actions',
      valueType: 'option',
      width: 180,
      render: (_, row) => [
        <Button key="refresh" type="link" icon={<ReloadOutlined />} onClick={() => mutateGateway(row, 'refresh')}>Discover</Button>,
        <Button key="delete" type="link" danger icon={<DeleteOutlined />} onClick={() => mutateGateway(row, 'delete')}>Delete</Button>,
      ],
    },
  ], [mutateGateway]);

  const loginPanel = !token ? (
    <div className="login-panel">
      <div>
        <Typography.Title level={4} style={{ margin: 0 }}>Authenticate to manage Clever</Typography.Title>
        <Typography.Text type="secondary">Interactive session credentials remain in page memory only.</Typography.Text>
      </div>
      <Flex gap={8} wrap align="center">
        <Input placeholder="Username / email" value={username} onChange={(event) => setUsername(event.target.value)} onPressEnter={login} />
        <Input.Password placeholder="Password" value={password} onChange={(event) => setPassword(event.target.value)} onPressEnter={login} />
        <Button type="primary" loading={loading} disabled={!username || !password} onClick={login}>Sign in</Button>
      </Flex>
      <Flex gap={8} align="center">
        <Typography.Text type="secondary">Or bearer credential</Typography.Text>
        <Input.Password className="token-input" placeholder="Session / API / bootstrap token" value={token} onChange={(event) => setToken(event.target.value)} />
      </Flex>
    </div>
  ) : null;

  const gatewayPage = (
    <PageContainer
      title="MCP Gateways"
      subTitle="Register, discover and operate upstream MCP servers"
      extra={[
        <Button key="refresh" icon={<ReloadOutlined />} disabled={!token} loading={loading} onClick={() => loadGateways().catch((error) => message.error(String(error)))}>Refresh</Button>,
        <ModalForm<GatewayForm>
          key="create"
          title="Register MCP Gateway"
          trigger={<Button type="primary" icon={<ApiOutlined />} disabled={!token}>Add Gateway</Button>}
          modalProps={{ destroyOnHidden: true }}
          initialValues={{ visibility: 'public' }}
          onFinish={createGateway}
        >
          <ProFormText name="name" label="Name" placeholder="payments-mcp" rules={[{ required: true }]} />
          <ProFormText name="url" label="MCP endpoint" placeholder="https://mcp.example.com/mcp" rules={[{ required: true, type: 'url' }]} />
          <ProFormSelect name="visibility" label="Visibility" options={[
            { label: 'Public', value: 'public' },
            { label: 'Private', value: 'private' },
            { label: 'Team', value: 'team' },
          ]} rules={[{ required: true }]} />
          <ProFormText name="team_id" label="Team ID" tooltip="Required when visibility is Team" />
        </ModalForm>,
      ]}
    >
      {loginPanel}
      <ProTable<Gateway>
        actionRef={actionRef}
        rowKey="id"
        columns={columns}
        dataSource={gateways}
        loading={loading}
        search={{ labelWidth: 'auto' }}
        pagination={{ pageSize: 10 }}
        options={{ density: true, fullScreen: true, reload: false, setting: true }}
        toolBarRender={false}
        locale={{ emptyText: token ? 'No gateways registered' : 'Authenticate to load registry' }}
      />
    </PageContainer>
  );

  const dashboardPage = (
    <PageContainer title="Overview" subTitle="Clever enterprise MCP gateway control plane">
      {loginPanel}
      <StatisticCard.Group direction="row" className="stats-grid">
        <StatisticCard statistic={{ title: 'MCP Gateways', value: gateways.length }} />
        <StatisticCard statistic={{ title: 'Tools', value: totals.tools }} />
        <StatisticCard statistic={{ title: 'Prompts', value: totals.prompts }} />
        <StatisticCard statistic={{ title: 'Resources', value: totals.resources }} />
      </StatisticCard.Group>
    </PageContainer>
  );

  const page = pathname === '/dashboard'
    ? dashboardPage
    : pathname === '/audit'
      ? <AuditPage api={api} authenticated={Boolean(token)} />
      : pathname === '/identity'
        ? <IdentityPage api={api} authenticated={Boolean(token)} />
        : gatewayPage;

  return (
    <ProLayout
      title="Clever"
      logo={<div className="brand-mark">C</div>}
      layout="mix"
      splitMenus={false}
      fixedHeader
      fixSiderbar
      route={{ path: '/', routes: menuRoutes }}
      location={{ pathname }}
      menuItemRender={(item, dom) => item.disabled ? <span className="disabled-menu">{dom}</span> : <a onClick={() => setPathname(item.path ?? '/gateways')}>{dom}</a>}
      actionsRender={() => [<Tag key="protocol" color="blue">MCP 2026-07-28</Tag>]}
      avatarProps={{ title: token ? 'Authenticated' : 'Guest' }}
      token={{
        sider: { colorMenuBackground: '#0b1220', colorTextMenu: 'rgba(255,255,255,.72)', colorTextMenuSelected: '#fff' },
      }}
    >
      {page}
    </ProLayout>
  );
}

function Root() {
  return (
    <ConfigProvider
      theme={{
        cssVar: { key: 'clever' },
        algorithm: theme.defaultAlgorithm,
        token: { borderRadius: 8, controlHeight: 36 },
      }}
    >
      <AntApp>
        <ConsoleApp />
      </AntApp>
    </ConfigProvider>
  );
}

createRoot(document.getElementById('root')!).render(<Root />);
