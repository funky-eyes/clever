import { CheckCircleOutlined, CloseCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { Button, Space, Tag, Typography } from 'antd';
import { PageContainer, ProTable, type ActionType, type ProColumns } from '@ant-design/pro-components';
import { useMemo, useRef } from 'react';

export type ApiClient = (path: string, init?: RequestInit) => Promise<unknown>;

type AuditRecord = {
  id: string;
  timestamp: number;
  correlation_id?: string;
  action: string;
  resource_type?: string;
  resource_id?: string;
  resource_name?: string;
  user_id?: string;
  user_email?: string;
  team_id?: string;
  request_path?: string;
  request_method?: string;
  auth_method?: string;
  success: boolean;
  requires_review: boolean;
  error_message?: string;
};

type AuditSearchResponse = {
  items: AuditRecord[];
  count: number;
  limit: number;
  offset: number;
};

type Props = {
  api: ApiClient;
  authenticated: boolean;
};

export function AuditPage({ api, authenticated }: Props) {
  const actionRef = useRef<ActionType | undefined>(undefined);

  const columns = useMemo<ProColumns<AuditRecord>[]>(() => [
    {
      title: 'Time',
      dataIndex: 'timestamp',
      valueType: 'dateTime',
      search: false,
      width: 180,
      render: (_, row) => new Date(row.timestamp).toLocaleString(),
    },
    {
      title: 'Action',
      dataIndex: 'action',
      valueType: 'select',
      valueEnum: {
        create: { text: 'Create' },
        read: { text: 'Read' },
        update: { text: 'Update' },
        delete: { text: 'Delete' },
        execute: { text: 'Execute' },
        export: { text: 'Export' },
      },
      width: 110,
    },
    {
      title: 'Resource',
      dataIndex: 'resource_type',
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text>{row.resource_name || row.resource_type || '-'}</Typography.Text>
          {row.resource_id && <Typography.Text type="secondary" copyable>{row.resource_id}</Typography.Text>}
        </Space>
      ),
    },
    {
      title: 'User',
      dataIndex: 'user_id',
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Typography.Text>{row.user_email || row.user_id || '-'}</Typography.Text>
          {row.team_id && <Typography.Text type="secondary">Team {row.team_id}</Typography.Text>}
        </Space>
      ),
    },
    {
      title: 'Result',
      dataIndex: 'success',
      valueType: 'select',
      valueEnum: {
        true: { text: 'Success', status: 'Success' },
        false: { text: 'Failed', status: 'Error' },
      },
      width: 110,
      render: (_, row) => row.success
        ? <Tag icon={<CheckCircleOutlined />} color="success">Success</Tag>
        : <Tag icon={<CloseCircleOutlined />} color="error">Failed</Tag>,
    },
    {
      title: 'Request',
      dataIndex: 'request_path',
      search: false,
      render: (_, row) => row.request_path
        ? <Typography.Text code>{row.request_method} {row.request_path}</Typography.Text>
        : '-',
    },
    {
      title: 'Review',
      dataIndex: 'requires_review',
      search: false,
      width: 90,
      render: (_, row) => row.requires_review ? <Tag color="warning">Review</Tag> : '-',
    },
  ], []);

  return (
    <PageContainer
      title="Audit Trail"
      subTitle="Compliance and MCP data-plane activity"
      extra={[
        <Button key="reload" icon={<ReloadOutlined />} disabled={!authenticated} onClick={() => actionRef.current?.reload()}>
          Refresh
        </Button>,
      ]}
    >
      <ProTable<AuditRecord>
        actionRef={actionRef}
        rowKey="id"
        columns={columns}
        search={{ labelWidth: 'auto' }}
        pagination={{ defaultPageSize: 20, showSizeChanger: true }}
        options={{ density: true, setting: true, fullScreen: true, reload: false }}
        request={async (params) => {
          if (!authenticated) return { data: [], success: true, total: 0 };
          const pageSize = params.pageSize ?? 20;
          const current = params.current ?? 1;
          const query = new URLSearchParams({
            limit: String(pageSize),
            offset: String((current - 1) * pageSize),
          });
          if (params.user_id) query.set('user_id', String(params.user_id));
          if (params.action) query.set('action', String(params.action));
          if (params.resource_type) query.set('resource_type', String(params.resource_type));
          if (params.success !== undefined && params.success !== '') query.set('success', String(params.success));
          const body = await api(`/audit?${query.toString()}`) as AuditSearchResponse;
          return {
            data: body.items,
            success: true,
            total: body.count < pageSize ? ((current - 1) * pageSize) + body.count : current * pageSize + 1,
          };
        }}
      />
    </PageContainer>
  );
}
