import { useCallback, useState } from 'react';
import { createRoot } from 'react-dom/client';
import {
  Alert, App as AntApp, Button, Card, ConfigProvider, Form, Input,
  Layout, Popconfirm, Select, Space, Table, Tag, Typography, theme
} from 'antd';
import type { TableProps } from 'antd';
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
type Status = { type: 'info' | 'success' | 'error'; text: string };
const visibilityColors: Record<Visibility, string> = {
  public: 'green', private: 'gold', team: 'blue'
};

function Console() {
  const [loginForm] = Form.useForm<LoginFields>();
  const [createForm] = Form.useForm<CreateFields>();
  const visibility = Form.useWatch('visibility', createForm);
  const [token, setToken] = useState('');
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Status>({
    type: 'info',
    text: 'Authenticate to manage MCP gateways. Credentials remain in page memory only.'
  });

  const api = useCallback(async (path: string, init: RequestInit = {}) => {
    if (!token) throw new Error('Authenticate or enter a bearer credential first.');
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
      throw new Error(detail);
    }
    return body;
  }, [token]);

  const refresh = useCallback(async () => {
    setBusy(true);
    try {
      setGateways(await api('/gateways') as Gateway[]);
      setStatus({ type: 'success', text: 'Registry refreshed from Clever.' });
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
        throw new Error('detail' in body ? body.detail ?? 'Login failed' : 'Login failed');
      }
      setToken(body.access_token);
      setGateways([]);
      loginForm.setFieldValue('password', '');
      setStatus({
        type: 'success',
        text: 'Interactive session established. Authorization is re-resolved from JDBC per request.'
      });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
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
      setStatus({ type: 'success', text: 'Gateway registered and its MCP snapshot discovered.' });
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
      setStatus({ type: 'success', text: 'Operation completed.' });
    } catch (error) {
      setStatus({ type: 'error', text: error instanceof Error ? error.message : String(error) });
    } finally {
      setBusy(false);
    }
  }

  const columns: TableProps<Gateway>['columns'] = [
    {
      title: 'Gateway', key: 'name',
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
      title: 'Visibility', dataIndex: 'visibility', key: 'visibility',
      render: (value: Visibility) => <Tag color={visibilityColors[value]}>{value}</Tag>
    },
    { title: 'Tools', dataIndex: 'tool_count', key: 'tools' },
    { title: 'Prompts', dataIndex: 'prompt_count', key: 'prompts' },
    { title: 'Resources', dataIndex: 'resource_count', key: 'resources' },
    {
      title: 'Actions', key: 'actions',
      render: (_value: unknown, gateway: Gateway) => (
        <Space size="small">
          <Button disabled={busy || !token}
            onClick={() => { void mutate('/gateways/' + gateway.id + '/refresh', 'POST'); }}>
            Discover
          </Button>
          <Popconfirm title="Delete gateway?" description="Remove this registered MCP gateway?"
            okText="Delete" cancelText="Cancel" okButtonProps={{ danger: true, loading: busy }}
            onConfirm={() => mutate('/gateways/' + gateway.id, 'DELETE')}>
            <Button danger disabled={busy || !token}>Delete</Button>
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
        <Typography.Text type="secondary">Stateless data plane</Typography.Text>
      </Layout.Header>
      <Layout.Content className="console-content">
        <div className="page-heading">
          <Typography.Title level={1}>Gateway control plane</Typography.Title>
          <Typography.Paragraph type="secondary">
            Netty 4.2 · io_uring/epoll/NIO · HTTP/1.1/2/3 · virtual-thread execution
          </Typography.Paragraph>
        </div>
        <Card title="Interactive management session" className="console-card">
          <Form<LoginFields> form={loginForm} layout="vertical" onFinish={login}>
            <div className="login-grid">
              <Form.Item name="username" label="Username / email"
                rules={[{ required: true, message: 'Enter your username.' }]}>
                <Input autoComplete="username" />
              </Form.Item>
              <Form.Item name="password" label="Password"
                rules={[{ required: true, message: 'Enter your password.' }]}>
                <Input.Password autoComplete="current-password" />
              </Form.Item>
              <Form.Item className="form-action">
                <Button htmlType="submit" type="primary" loading={busy}>Sign in</Button>
              </Form.Item>
            </div>
          </Form>
          <Typography.Text type="secondary" className="credential-caption">
            Or use an existing session, API or bootstrap bearer credential.
          </Typography.Text>
          <div className="token-grid">
            <Input.Password aria-label="Session / API / bootstrap bearer" value={token}
              autoComplete="off" onChange={event => {
                setToken(event.target.value);
                setGateways([]);
              }}
              placeholder="Bearer token value" />
            <Button onClick={() => { void refresh(); }} disabled={busy || !token}>Load registry</Button>
            <Button disabled={busy || !token} onClick={() => {
              setToken('');
              setGateways([]);
              setStatus({ type: 'info', text: 'Credentials cleared from this page.' });
            }}>Clear credentials</Button>
          </div>
        </Card>
        <Card title="Registered MCP gateways" className="console-card"
          extra={<Button onClick={() => { void refresh(); }} disabled={busy || !token}>Refresh view</Button>}>
          <Table<Gateway> rowKey="id" columns={columns} dataSource={gateways} loading={busy}
            pagination={{ pageSize: 10, hideOnSinglePage: true }} scroll={{ x: 780 }}
            locale={{ emptyText: 'No registry data loaded.' }} />
        </Card>
        <Card title="Add MCP backend" className="console-card">
          <Form<CreateFields> form={createForm} layout="vertical"
            initialValues={{ visibility: 'public' }} onFinish={create}>
            <div className="create-grid">
              <Form.Item name="name" label="Name"
                rules={[{ required: true, message: 'Enter a gateway name.' }]}>
                <Input placeholder="payments-mcp" />
              </Form.Item>
              <Form.Item name="url" label="MCP endpoint" rules={[
                { required: true, message: 'Enter an MCP endpoint.' },
                { type: 'url', message: 'Enter a valid URL.' }
              ]}>
                <Input placeholder="https://mcp.example.com/mcp" />
              </Form.Item>
              <Form.Item name="visibility" label="Visibility" rules={[{ required: true }]}>
                <Select options={[
                  { label: 'Public', value: 'public' },
                  { label: 'Private', value: 'private' },
                  { label: 'Team', value: 'team' }
                ]} />
              </Form.Item>
              {visibility === 'team' && (
                <Form.Item name="team_id" label="Team ID"
                  rules={[{ required: true, message: 'Team ID is required.' }]}>
                  <Input placeholder="Team identifier" />
                </Form.Item>
              )}
            </div>
            <Button htmlType="submit" type="primary" loading={busy} disabled={!token}>
              Register + discover
            </Button>
          </Form>
        </Card>
        <Alert showIcon type={status.type} message={status.text} />
      </Layout.Content>
      <Layout.Footer className="console-footer">
        <Typography.Text type="secondary">Clever · MCP control plane</Typography.Text>
      </Layout.Footer>
    </Layout>
  );
}

createRoot(document.getElementById('root')!).render(
  <ConfigProvider theme={{
    algorithm: theme.darkAlgorithm,
    token: {
      colorPrimary: '#59d5b2', colorBgBase: '#090d14',
      colorTextBase: '#e8edf7', borderRadius: 10
    }
  }}>
    <AntApp><Console /></AntApp>
  </ConfigProvider>
);
