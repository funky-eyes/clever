import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Collapse, Form, Input, Modal, Popconfirm, Select, Space, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import {
  addTeamMemberPayload, readTeamMembers, replaceTeamMemberRolePayload, transferTeamAdminPayload,
  type AssignableTeamRole, type TeamMemberRecord, type TeamRecord,
} from '../identity-data';
import type { ConsoleLocale, MessageKey } from '../i18n';
import { isApiHttpErrorStatus } from '../api-error';
import { PendingExternalMembersPanel } from './PendingExternalMembersPanel';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type AddFields = { identifier: string; role: AssignableTeamRole };
type Props = {
  api: Api;
  team: TeamRecord;
  locale: ConsoleLocale;
  t: (key: MessageKey) => string;
  onClose: () => void;
  onChanged: () => void;
};

/**
 * Scope every response to the selected team and discard stale requests.
 * The server capability controls presentation only: IdentityAdminApi still
 * independently checks RBAC, live membership and the requested team scope.
 */
export function TeamMembersModal({ api, team, locale, t, onClose, onChanged }: Props) {
  const [form] = Form.useForm<AddFields>();
  const [members, setMembers] = useState<TeamMemberRecord[]>([]);
  const [roleTarget, setRoleTarget] = useState<TeamMemberRecord | null>(null);
  const [requestedRole, setRequestedRole] = useState<AssignableTeamRole>('viewer');
  const [transferSource, setTransferSource] = useState<TeamMemberRecord | null>(null);
  const [transferTargetId, setTransferTargetId] = useState<string | undefined>();
  const [permissionInvalidated, setPermissionInvalidated] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [revision, setRevision] = useState(0);
  const lifecycle = useRef<AbortController | null>(null);
  const memberPath = '/teams/' + encodeURIComponent(team.id) + '/members';
  const canManage = team.can_manage_members === true && loaded && !permissionInvalidated;

  useEffect(() => {
    if (team.can_manage_members !== true) {
      setRoleTarget(null);
      setTransferSource(null);
    }
  }, [team.can_manage_members]);

  useEffect(() => {
    const controller = new AbortController();
    lifecycle.current = controller;
    setMembers([]);
    setLoaded(false);
    setTransferSource(null);
    setBusy(false);
    setError(null);
    setLoading(true);
    void api(memberPath, { signal: controller.signal, cache: 'no-store' })
      .then(body => {
        if (controller.signal.aborted) return;
        setMembers(readTeamMembers(body, team.id));
        setLoaded(true);
      })
      .catch(reason => {
        if (!controller.signal.aborted) {
          setError(reason instanceof Error ? reason.message : String(reason));
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => {
      controller.abort();
      if (lifecycle.current === controller) lifecycle.current = null;
    };
  }, [api, memberPath, revision, team.id]);

  async function addMember(fields: AddFields) {
    const signal = lifecycle.current?.signal;
    if (!canManage || busy || !signal || signal.aborted) return;
    setBusy(true);
    setError(null);
    try {
      await api(memberPath, {
        method: 'POST', signal,
        body: JSON.stringify(addTeamMemberPayload(fields)),
      });
      if (signal.aborted) return;
      form.resetFields();
      setNotice('identityMemberAdded');
      setRevision(value => value + 1);
      onChanged();
    } catch (reason) {
      if (!signal.aborted) setError(reason instanceof Error ? reason.message : String(reason));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function removeMember(userId: string) {
    const signal = lifecycle.current?.signal;
    const selected = members.find(member => member.user_id === userId);
    if (!canManage || busy || !signal || signal.aborted || !selected
        || selected.role === 'team_admin') return;
    setBusy(true);
    setError(null);
    try {
      await api(memberPath + '/' + encodeURIComponent(userId), {
        method: 'DELETE', signal,
      });
      if (signal.aborted) return;
      setNotice('identityMemberRemoved');
      setRevision(value => value + 1);
      onChanged();
    } catch (reason) {
      if (!signal.aborted) setError(reason instanceof Error ? reason.message : String(reason));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function replaceRole() {
    const signal = lifecycle.current?.signal;
    if (!canManage || busy || !roleTarget || !signal || signal.aborted
        || requestedRole === roleTarget.role
        || !members.some(member => member.user_id === roleTarget.user_id
          && member.role === roleTarget.role)) return;
    setBusy(true);
    setError(null);
    try {
      await api(memberPath + '/' + encodeURIComponent(roleTarget.user_id) + '/role', {
        method: 'PUT', signal,
        body: JSON.stringify(replaceTeamMemberRolePayload({
          expected_role: roleTarget.role as AssignableTeamRole,
          role: requestedRole,
        })),
      });
      if (signal.aborted) return;
      setRoleTarget(null);
      setNotice('identityRoleUpdated');
      setRevision(value => value + 1);
      onChanged();
    } catch (reason) {
      if (signal.aborted) return;
      if (isApiHttpErrorStatus(reason, 409)) {
        // Fail closed on optimistic concurrency conflicts; re-read the exact team before retry.
        setRoleTarget(null);
        setNotice('identityRoleConflict');
        setRevision(value => value + 1);
        onChanged();
      } else if (isApiHttpErrorStatus(reason, 403)) {
        // A stale server capability must not keep showing mutation controls after revocation.
        setRoleTarget(null);
        setPermissionInvalidated(true);
        setNotice('identityRoleAccessChanged');
        setRevision(value => value + 1);
        onChanged();
      } else {
        setError(reason instanceof Error ? reason.message : String(reason));
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function transferAdmin() {
    const signal = lifecycle.current?.signal;
    if (!canManage || busy || !transferSource || !transferTargetId || !signal || signal.aborted
        || transferSource.can_transfer_admin !== true
        || !members.some(member => member.user_id === transferSource.user_id
          && member.role === 'team_admin' && member.can_transfer_admin === true)
        || !members.some(member => member.user_id === transferTargetId
          && (member.role === 'viewer' || member.role === 'developer'))) return;
    setBusy(true);
    setError(null);
    try {
      await api('/teams/' + encodeURIComponent(team.id) + '/admin-transfer', {
        method: 'POST', signal,
        body: JSON.stringify(transferTeamAdminPayload({
          from_user_id: transferSource.user_id, to_user_id: transferTargetId,
        })),
      });
      if (signal.aborted) return;
      setTransferSource(null);
      setTransferTargetId(undefined);
      setNotice('identityAdminTransferred');
      setRevision(value => value + 1);
      onChanged();
    } catch (reason) {
      if (signal.aborted) return;
      if (isApiHttpErrorStatus(reason, 409)) {
        setTransferSource(null);
        setNotice('identityRoleConflict');
        setRevision(value => value + 1);
        onChanged();
      } else if (isApiHttpErrorStatus(reason, 403)) {
        setTransferSource(null);
        setPermissionInvalidated(true);
        setNotice('identityRoleAccessChanged');
        setRevision(value => value + 1);
        onChanged();
      } else {
        setError(reason instanceof Error ? reason.message : String(reason));
      }
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  const columns: TableProps<TeamMemberRecord>['columns'] = [
    {
      title: t('identityUsername'), key: 'username',
      render: (_value: unknown, member: TeamMemberRecord) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text strong>{member.username}</Typography.Text>
          {member.email && <Typography.Text type="secondary">{member.email}</Typography.Text>}
        </Space>
      ),
    },
    {
      title: t('identityMemberRole'), dataIndex: 'role', key: 'role',
      render: (role: string) => <Tag>{role}</Tag>,
    },
    {
      title: t('identityJoinedAt'), key: 'joined_at',
      render: (_value: unknown, member: TeamMemberRecord) =>
        new Date(member.joined_at).toLocaleString(locale),
    },
  ];

  if (canManage) columns.push({
    title: t('actions'), key: 'actions',
    render: (_value: unknown, member: TeamMemberRecord) =>
      (member.role === 'viewer' || member.role === 'developer') ? (
        <Space size="small">
          <Button size="small" disabled={busy}
            onClick={() => {
              setRoleTarget(member);
              setNotice(null);
              setRequestedRole(member.role as AssignableTeamRole);
            }}>{t('identityChangeRole')}</Button>
          <Popconfirm title={t('identityRemoveMemberConfirm')}
            okText={t('delete')} cancelText={t('cancel')}
            okButtonProps={{ danger: true }}
            onConfirm={() => removeMember(member.user_id)}>
            <Button size="small" danger disabled={busy}>{t('identityRemoveMember')}</Button>
          </Popconfirm>
        </Space>
      ) : member.role === 'team_admin' && member.can_transfer_admin === true ? (
        <Button size="small" disabled={busy} onClick={() => {
          setTransferSource(member);
          setTransferTargetId(undefined);
          setNotice(null);
          setError(null);
        }}>{t('identityTransferAdmin')}</Button>
      ) : null,
  });

  const successorOptions = members
    .filter(member => member.user_id !== transferSource?.user_id
      && (member.role === 'viewer' || member.role === 'developer'))
    .map(member => ({ label: member.username, value: member.user_id }));

  return (
    <Modal title={t('identityMemberList') + ' · ' + team.name}
      open footer={null} onCancel={onClose} destroyOnHidden width={880}>
      {error && <Alert type="error" showIcon message={error} className="identity-error" />}
      {notice && <Alert type="success" showIcon message={t(notice)} className="identity-error" />}
      <Space className="identity-toolbar">
        <Button disabled={loading || busy} onClick={() => setRevision(value => value + 1)}>
          {t('refreshView')}
        </Button>
      </Space>
      <Table<TeamMemberRecord> rowKey="user_id" columns={columns} dataSource={members}
        loading={loading} scroll={{ x: 650 }}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        locale={{ emptyText: t('identityNoMembers') }} />
      {canManage ? (
        <Form<AddFields> form={form} layout="vertical" autoComplete="off"
          initialValues={{ role: 'viewer' }} onFinish={addMember}>
          <Space wrap align="end">
            <Form.Item name="identifier" label={t('identityMemberIdentifier')}
              rules={[{ required: true, whitespace: true, message: t('identityMemberIdentifierRequired') }]}>
              <Input maxLength={254} autoComplete="off" />
            </Form.Item>
            <Form.Item name="role" label={t('identityMemberRole')} rules={[{ required: true }]}>
              <Select<AssignableTeamRole> style={{ minWidth: 140 }} options={[
                { label: t('identityRoleViewer'), value: 'viewer' },
                { label: t('identityRoleDeveloper'), value: 'developer' },
              ]} />
            </Form.Item>
            <Form.Item>
              <Button type="primary" htmlType="submit" loading={busy}>{t('identityAddMember')}</Button>
            </Form.Item>
          </Space>
          <Typography.Paragraph type="secondary">{t('identityMemberRoleNote')}</Typography.Paragraph>
        </Form>
      ) : (
        <Typography.Paragraph type="secondary">{t('identityMembersReadOnly')}</Typography.Paragraph>
      )}
      <Collapse items={[{
        key: 'external',
        label: t('identityExternalTitle'),
        children: <PendingExternalMembersPanel api={api} teamId={team.id}
          locale={locale} canManage={canManage} t={t} />,
      }]} />
      <Modal open={roleTarget !== null} title={t('identityChangeRole')}
        onCancel={() => { if (!busy) setRoleTarget(null); }}
        onOk={() => { void replaceRole(); }}
        okText={t('identitySaveRole')} confirmLoading={busy}
        okButtonProps={{ disabled: !canManage || !roleTarget || requestedRole === roleTarget.role }}
        destroyOnHidden>
        {error && <Alert type="error" showIcon message={error} className="identity-error" />}
        <Typography.Paragraph>{t('identityRoleReplaceWarning')}</Typography.Paragraph>
        <Select<AssignableTeamRole> value={requestedRole}
          onChange={setRequestedRole} style={{ width: '100%' }}
          options={[
            { value: 'viewer', label: t('identityRoleViewer') },
            { value: 'developer', label: t('identityRoleDeveloper') },
          ]} />
      </Modal>
      <Modal title={t('identityTransferAdmin')} open={transferSource !== null}
        destroyOnHidden confirmLoading={busy}
        okText={t('identityTransferAdmin')}
        okButtonProps={{ danger: true, disabled: !canManage || !transferTargetId || successorOptions.length === 0 }}
        onOk={() => { void transferAdmin(); }}
        onCancel={() => { if (!busy) setTransferSource(null); }}>
        {error && <Alert type="error" showIcon message={error} className="identity-error" />}
        <Typography.Paragraph>{t('identityTransferAdminWarning')}</Typography.Paragraph>
        {successorOptions.length === 0 && <Alert type="info" showIcon
          message={t('identityNoSuccessor')} className="identity-error" />}
        <Select<string> value={transferTargetId} style={{ width: '100%' }}
          placeholder={t('identityTransferTarget')}
          onChange={setTransferTargetId}
          options={successorOptions} />
      </Modal>
    </Modal>
  );
}
