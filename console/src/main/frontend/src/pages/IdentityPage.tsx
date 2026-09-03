import { PlusOutlined, ReloadOutlined, TeamOutlined, UserOutlined } from '@ant-design/icons';
import { Button, Space, Tabs, Tag, Typography, message } from 'antd';
import {
  ModalForm,
  PageContainer,
  ProFormCheckbox,
  ProFormText,
  ProTable,
  type ActionType,
  type ProColumns,
} from '@ant-design/pro-components';
import { useMemo, useRef } from 'react';
import type { ApiClient } from './AuditPage';

type UserRecord = {
  id: string;
  username: string;
  email?: string | null;
  display_name?: string;
  enabled: boolean;
  is_admin: boolean;
  created_at: number;
  updated_at: number;
  version: number;
};

type TeamRecord = {
  id: string;
  name: string;
  description?: string | null;
  member_count: number;
  created_at: number;
  updated_at: number;
  version: number;
};

type UsersResponse = { users: UserRecord[]; total: number };
type TeamsResponse = { teams: TeamRecord[]; total: number };

type UserForm = {
  username: string;
  email?: string;
  display_name?: string;
  password: string;
  is_admin?: boolean;
};

type TeamForm = {
  name: string;
  description?: string;
};

type Props = {
  api: ApiClient;
  authenticated: boolean;
};

export function IdentityPage({ api, authenticated }: Props) {
  const usersRef = useRef<ActionType | undefined>(undefined);
  const teamsRef = useRef<ActionType | undefined>(undefined);

  const userColumns = useMemo<ProColumns<UserRecord>[]>(() => [
    {
      title: 'User',
      dataIndex: 'username',
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text strong>{row.display_name || row.username}</Typography.Text>
          <Typography.Text type="secondary">{row.email || row.username}</Typography.Text>
        </Space>
      ),
    },
    {
      title: 'Role',
      dataIndex: 'is_admin',
      search: false,
      width: 120,
      render: (_, row) => row.is_admin ? <Tag color="gold">Platform Admin</Tag> : <Tag>Standard</Tag>,
    },
    {
      title: 'Status',
      dataIndex: 'enabled',
      search: false,
      width: 100,
      render: (_, row) => <Tag color={row.enabled ? 'success' : 'default'}>{row.enabled ? 'Enabled' : 'Disabled'}</Tag>,
    },
    {
      title: 'Created',
      dataIndex: 'created_at',
      search: false,
      width: 180,
      render: (_, row) => new Date(row.created_at).toLocaleString(),
    },
  ], []);

  const teamColumns = useMemo<ProColumns<TeamRecord>[]>(() => [
    {
      title: 'Team',
      dataIndex: 'name',
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text strong>{row.name}</Typography.Text>
          <Typography.Text type="secondary">{row.description || row.id}</Typography.Text>
        </Space>
      ),
    },
    { title: 'Members', dataIndex: 'member_count', search: false, width: 110 },
    {
      title: 'Created',
      dataIndex: 'created_at',
      search: false,
      width: 180,
      render: (_, row) => new Date(row.created_at).toLocaleString(),
    },
  ], []);

  const createUser = async (values: UserForm) => {
    try {
      await api('/users', { method: 'POST', body: JSON.stringify(values) });
      message.success(`Created user ${values.username}`);
      usersRef.current?.reload();
      return true;
    } catch (error) {
      message.error(error instanceof Error ? error.message : String(error));
      return false;
    }
  };

  const createTeam = async (values: TeamForm) => {
    try {
      await api('/teams', { method: 'POST', body: JSON.stringify(values) });
      message.success(`Created team ${values.name}`);
      teamsRef.current?.reload();
      return true;
    } catch (error) {
      message.error(error instanceof Error ? error.message : String(error));
      return false;
    }
  };

  const users = (
    <ProTable<UserRecord>
      actionRef={usersRef}
      rowKey="id"
      columns={userColumns}
      search={false}
      pagination={{ pageSize: 20 }}
      options={{ density: true, fullScreen: true, setting: true, reload: false }}
      request={async () => {
        if (!authenticated) return { data: [], success: true, total: 0 };
        const body = await api('/users') as UsersResponse;
        return { data: body.users, success: true, total: body.total };
      }}
      toolBarRender={() => [
        <Button key="reload" icon={<ReloadOutlined />} disabled={!authenticated} onClick={() => usersRef.current?.reload()}>Refresh</Button>,
        <ModalForm<UserForm>
          key="create"
          title="Create User"
          trigger={<Button type="primary" icon={<PlusOutlined />} disabled={!authenticated}>Create User</Button>}
          modalProps={{ destroyOnHidden: true }}
          onFinish={createUser}
        >
          <ProFormText name="username" label="Username" rules={[{ required: true }]} />
          <ProFormText name="email" label="Email" rules={[{ type: 'email' }]} />
          <ProFormText name="display_name" label="Display name" />
          <ProFormText.Password name="password" label="Initial password" rules={[{ required: true }]} />
          <ProFormCheckbox name="is_admin">Platform administrator</ProFormCheckbox>
        </ModalForm>,
      ]}
    />
  );

  const teams = (
    <ProTable<TeamRecord>
      actionRef={teamsRef}
      rowKey="id"
      columns={teamColumns}
      search={false}
      pagination={{ pageSize: 20 }}
      options={{ density: true, fullScreen: true, setting: true, reload: false }}
      request={async () => {
        if (!authenticated) return { data: [], success: true, total: 0 };
        const body = await api('/teams') as TeamsResponse;
        return { data: body.teams, success: true, total: body.total };
      }}
      toolBarRender={() => [
        <Button key="reload" icon={<ReloadOutlined />} disabled={!authenticated} onClick={() => teamsRef.current?.reload()}>Refresh</Button>,
        <ModalForm<TeamForm>
          key="create"
          title="Create Team"
          trigger={<Button type="primary" icon={<PlusOutlined />} disabled={!authenticated}>Create Team</Button>}
          modalProps={{ destroyOnHidden: true }}
          onFinish={createTeam}
        >
          <ProFormText name="name" label="Name" rules={[{ required: true }]} />
          <ProFormText name="description" label="Description" />
        </ModalForm>,
      ]}
    />
  );

  return (
    <PageContainer title="Identity & Access" subTitle="Users, teams and RBAC administration">
      <Tabs
        defaultActiveKey="users"
        items={[
          { key: 'users', label: <span><UserOutlined /> Users</span>, children: users },
          { key: 'teams', label: <span><TeamOutlined /> Teams</span>, children: teams },
        ]}
      />
    </PageContainer>
  );
}
