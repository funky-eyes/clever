import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Form, Input, Popconfirm, Select, Space, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import {
  pendingExternalPayload, readPendingExternalMembers,
  type PendingExternalForm, type PendingExternalMemberRecord,
} from '../identity-data';
import type { ConsoleLocale, MessageKey } from '../i18n';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = {
  api: Api;
  teamId: string;
  locale: ConsoleLocale;
  canManage: boolean;
  t: (key: MessageKey) => string;
};

/** An OIDC invitation binds issuer + verified subject/email, never a local username. */
export function PendingExternalMembersPanel({ api, teamId, locale, canManage, t }: Props) {
  const [form] = Form.useForm<PendingExternalForm>();
  const matchType = Form.useWatch('match_type', form) ?? 'subject';
  const [records, setRecords] = useState<PendingExternalMemberRecord[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [revision, setRevision] = useState(0);
  const lifecycle = useRef<AbortController | null>(null);
  const endpoint = '/teams/' + encodeURIComponent(teamId) + '/external-members';
  const mayMutate = canManage && loaded;

  useEffect(() => {
    const controller = new AbortController();
    lifecycle.current = controller;
    setRecords([]);
    setLoaded(false);
    setLoading(true);
    setError(null);
    void api(endpoint, { signal: controller.signal, cache: 'no-store' })
      .then(body => {
        if (controller.signal.aborted) return;
        setRecords(readPendingExternalMembers(body, teamId));
        setLoaded(true);
      })
      .catch(cause => {
        if (!controller.signal.aborted) setError(cause instanceof Error ? cause.message : String(cause));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => {
      controller.abort();
      if (lifecycle.current === controller) lifecycle.current = null;
    };
  }, [api, endpoint, teamId, revision]);

  async function create(values: PendingExternalForm) {
    const signal = lifecycle.current?.signal;
    if (!mayMutate || busy || !signal || signal.aborted) return;
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      await api(endpoint, { method: 'POST', signal, body: JSON.stringify(pendingExternalPayload(values)) });
      if (signal.aborted) return;
      form.setFieldValue('identifier', undefined);
      setNotice('identityExternalAdded');
      setRevision(value => value + 1);
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function remove(record: PendingExternalMemberRecord) {
    const signal = lifecycle.current?.signal;
    // Revoking a legacy privileged pending rule is safe; only CREATION of new privileged rules is banned.
    if (!mayMutate || busy || !signal || signal.aborted) return;
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      await api(endpoint + '/' + encodeURIComponent(record.id), { method: 'DELETE', signal });
      if (signal.aborted) return;
      setNotice('identityExternalRemoved');
      setRevision(value => value + 1);
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  const columns: TableProps<PendingExternalMemberRecord>['columns'] = [
    { title: t('identityExternalIssuer'), dataIndex: 'issuer', key: 'issuer',
      render: (issuer: string) => <Typography.Text copyable={false}>{issuer}</Typography.Text> },
    { title: t('identityExternalMatch'), key: 'match',
      render: (_value: unknown, member: PendingExternalMemberRecord) => (
        <Space orientation="vertical" size={0}>
          <Tag>{t(member.match_type === 'subject' ? 'identityExternalSubject' : 'identityExternalVerifiedEmail')}</Tag>
          <Typography.Text>{member.match_type === 'subject' ? member.subject : member.verified_email}</Typography.Text>
        </Space>
      ) },
    { title: t('identityMemberRole'), dataIndex: 'role', key: 'role',
      render: (role: string) => <Tag>{role}</Tag> },
    { title: t('identityCreatedAt'), key: 'created_at',
      render: (_value: unknown, member: PendingExternalMemberRecord) =>
        new Date(member.created_at).toLocaleString(locale) },
  ];
  if (mayMutate) columns.push({
    title: t('actions'), key: 'actions',
    render: (_value: unknown, member: PendingExternalMemberRecord) => (
      <Popconfirm
        title={t(member.role === 'team_admin'
          ? 'identityExternalLegacyAdminRemoveConfirm' : 'identityExternalRemoveConfirm')}
        okButtonProps={{ danger: true }}
        okText={t('delete')} cancelText={t('cancel')} onConfirm={() => remove(member)}>
        <Button danger size="small" disabled={busy}>{t('identityRemoveMember')}</Button>
      </Popconfirm>
    ),
  });

  return (
    <section>
      <Typography.Title level={5}>{t('identityExternalTitle')}</Typography.Title>
      <Typography.Paragraph type="secondary">{t('identityExternalHint')}</Typography.Paragraph>
      {error && <Alert type="error" showIcon message={error} className="identity-error" />}
      {notice && <Alert type="success" showIcon message={t(notice)} className="identity-error" />}
      <Space className="identity-toolbar">
        <Button disabled={loading || busy} onClick={() => setRevision(value => value + 1)}>
          {t('refreshView')}
        </Button>
      </Space>
      <Table<PendingExternalMemberRecord> rowKey="id" dataSource={records} columns={columns}
        loading={loading} scroll={{ x: 740 }}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        locale={{ emptyText: t('identityExternalEmpty') }} />
      {mayMutate ? (
        <Form<PendingExternalForm> form={form} layout="vertical" autoComplete="off"
          initialValues={{ match_type: 'subject', role: 'viewer' }} onFinish={create}>
          <Form.Item name="issuer" label={t('identityExternalIssuer')}
            rules={[{ required: true, message: t('identityExternalIssuerRequired') }]}>
            <Input maxLength={1024} autoComplete="off" placeholder="https://idp.example.com/realms/example" />
          </Form.Item>
          <Space align="end" wrap>
            <Form.Item name="match_type" label={t('identityExternalMatch')} rules={[{ required: true }]}>
              <Select<PendingExternalForm['match_type']> style={{ minWidth: 175 }}
                onChange={() => form.setFieldValue('identifier', undefined)}
                options={[
                  { value: 'subject', label: t('identityExternalSubject') },
                  { value: 'verified_email', label: t('identityExternalVerifiedEmail') },
                ]} />
            </Form.Item>
            <Form.Item name="identifier"
              label={t(matchType === 'subject' ? 'identityExternalSubject' : 'identityExternalVerifiedEmail')}
              rules={[{ required: true, whitespace: true, message: t('identityExternalIdentifierRequired') }]}>
              <Input maxLength={matchType === 'subject' ? 1024 : 512} autoComplete="off" />
            </Form.Item>
            <Form.Item name="role" label={t('identityMemberRole')} rules={[{ required: true }]}>
              <Select style={{ minWidth: 135 }} options={[
                { value: 'viewer', label: t('identityRoleViewer') },
                { value: 'developer', label: t('identityRoleDeveloper') },
              ]} />
            </Form.Item>
            <Form.Item>
              <Button type="primary" htmlType="submit" loading={busy}>{t('identityExternalAdd')}</Button>
            </Form.Item>
          </Space>
        </Form>
      ) : (
        <Typography.Text type="secondary">{t('identityMembersReadOnly')}</Typography.Text>
      )}
    </section>
  );
}
