import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Space, Table, Tabs, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { newUserPayload, readTeams, readUsers, reconcileSelectedTeam,
  type TeamRecord, type UserRecord } from '../identity-data';
import type { ConsoleLocale, MessageKey } from '../i18n';
import { TeamMembersModal } from './TeamMembersModal';
import { UserRoleGrant } from './UserRoleGrant';
import { readActiveSessions } from '../session-data';
import { isApiHttpErrorStatus } from '../api-error';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = {
  api: Api;
  authenticated: boolean;
  locale: ConsoleLocale;
  t: (key: MessageKey) => string;
};
type CreateUser = { username: string; email?: string; display_name?: string; password: string };
type CreateTeam = { name: string; description?: string };

/**
 * IdentityAdminApi is authoritative:
 *   GET /users is *platform-admin only*; GET /teams is team-scoped;
 *   POST /users and POST /teams apply their own server-side RBAC gates.
 * We deliberately do not infer management rights from the presence of a token.
 */
export function IdentityPage({ api, authenticated, locale, t }: Props) {
  const [userForm] = Form.useForm<CreateUser>();
  const [teamForm] = Form.useForm<CreateTeam>();
  const [users, setUsers] = useState<UserRecord[]>([]);
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [userReadable, setUserReadable] = useState(false);
  const [roleSessionValid, setRoleSessionValid] = useState(false);
  const [roleSessionError, setRoleSessionError] = useState<string | null>(null);
  const [teamReadable, setTeamReadable] = useState(false);
  const [userError, setUserError] = useState<string | null>(null);
  const [teamError, setTeamError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [usersBusy, setUsersBusy] = useState(false);
  const [teamsBusy, setTeamsBusy] = useState(false);
  const [userOpen, setUserOpen] = useState(false);
  const [teamOpen, setTeamOpen] = useState(false);
  const [selectedTeam, setSelectedTeam] = useState<TeamRecord | null>(null);
  const [savingUser, setSavingUser] = useState(false);
  const [savingTeam, setSavingTeam] = useState(false);
  const [revision, setRevision] = useState(0);
  const lifecycle = useRef<AbortController | null>(null);
  const activeApi = useRef(api);

  useEffect(() => {
    // A changed API closure can represent a new bearer credential. Never retain another identity's team.
    if (activeApi.current !== api) {
      activeApi.current = api;
      setSelectedTeam(null);
    }
    const controller = new AbortController();
    lifecycle.current = controller;
    setUsers([]);
    setTeams([]);
    setUserReadable(false);
    setRoleSessionValid(false);
    setRoleSessionError(null);
    setTeamReadable(false);
    setUserError(null);
    setTeamError(null);
    if (!authenticated) {
      setSelectedTeam(null);
      return () => controller.abort();
    }

    setUsersBusy(true);
    setTeamsBusy(true);
    void api('/auth/sessions', { signal: controller.signal, cache: 'no-store' }).then(body => {
      if (!controller.signal.aborted) { readActiveSessions(body); setRoleSessionValid(true); }
    }).catch(cause => {
      if (!controller.signal.aborted) {
        setRoleSessionValid(false);
        if (!isApiHttpErrorStatus(cause, 401) && !isApiHttpErrorStatus(cause, 403)) {
          setRoleSessionError(cause instanceof Error ? cause.message : String(cause));
        }
      }
    });
    void api('/users', { signal: controller.signal })
      .then(body => {
        if (controller.signal.aborted) return;
        setUsers(readUsers(body));
        setUserReadable(true);
      })
      .catch(error => {
        if (!controller.signal.aborted)
          setUserError(error instanceof Error ? error.message : String(error));
      })
      .finally(() => {
        if (!controller.signal.aborted) setUsersBusy(false);
      });
    void api('/teams', { signal: controller.signal })
      .then(body => {
        if (controller.signal.aborted) return;
        const visibleTeams = readTeams(body);
        setTeams(visibleTeams);
        setSelectedTeam(current => reconcileSelectedTeam(current, visibleTeams));
        setTeamReadable(true);
      })
      .catch(error => {
        if (!controller.signal.aborted) {
          setSelectedTeam(null);
          setTeamError(error instanceof Error ? error.message : String(error));
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setTeamsBusy(false);
      });
    return () => {
      controller.abort();
      if (lifecycle.current === controller) lifecycle.current = null;
    };
  }, [api, authenticated, revision]);

  async function createUser(fields: CreateUser) {
    const signal = lifecycle.current?.signal;
    if (!authenticated || !signal || signal.aborted || savingUser) return;
    setSavingUser(true);
    setUserError(null);
    try {
      await api('/users', {
        method: 'POST', signal,
        body: JSON.stringify(newUserPayload(fields)),
      });
      if (signal.aborted) return;
      userForm.resetFields();
      setUserOpen(false);
      setNotice('identityUserCreated');
      setRevision(value => value + 1);
    } catch (error) {
      if (!signal.aborted) setUserError(error instanceof Error ? error.message : String(error));
    } finally {
      // A password is never retained in form state across success or failure.
      userForm.setFieldValue('password', undefined);
      setSavingUser(false);
    }
  }

  async function createTeam(fields: CreateTeam) {
    const signal = lifecycle.current?.signal;
    if (!authenticated || !signal || signal.aborted || savingTeam) return;
    setSavingTeam(true);
    setTeamError(null);
    try {
      await api('/teams', {
        method: 'POST', signal,
        body: JSON.stringify({
          name: fields.name.trim(),
          ...(fields.description?.trim() ? { description: fields.description.trim() } : {}),
        }),
      });
      if (signal.aborted) return;
      teamForm.resetFields();
      setTeamOpen(false);
      setNotice('identityTeamCreated');
      setRevision(value => value + 1);
    } catch (error) {
      if (!signal.aborted) setTeamError(error instanceof Error ? error.message : String(error));
    } finally {
      setSavingTeam(false);
    }
  }

  const userColumns = useMemo<TableProps<UserRecord>['columns']>(() => [
    {
      title: t('identityUsername'), key: 'username',
      render: (_value: unknown, record: UserRecord) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text strong>{record.display_name || record.username}</Typography.Text>
          <Typography.Text type="secondary">{record.email || record.username}</Typography.Text>
        </Space>
      ),
    },
    {
      title: t('identityRole'), key: 'role',
      render: (_value: unknown, record: UserRecord) => (
        <Tag color={record.is_admin ? 'gold' : 'default'}>
          {t(record.is_admin ? 'identityAdmin' : 'identityStandard')}
        </Tag>
      ),
    },
    {
      title: t('identityStatus'), key: 'enabled',
      render: (_value: unknown, record: UserRecord) => (
        <Tag color={record.enabled ? 'success' : 'default'}>
          {t(record.enabled ? 'identityEnabled' : 'identityDisabled')}
        </Tag>
      ),
    },
    {
      title: t('identityCreatedAt'), key: 'created_at',
      render: (_value: unknown, record: UserRecord) => new Date(record.created_at).toLocaleString(locale),
    },
    {
      title: t('actions'), key: 'roles',
      render: (_value: unknown, record: UserRecord) => <UserRoleGrant api={api} user={record} sessionValid={roleSessionValid} t={t}
        onChanged={() => setRevision(value => value + 1)} />,
    },
  ], [api, t, locale, roleSessionValid]);

  const teamColumns = useMemo<TableProps<TeamRecord>['columns']>(() => [
    {
      title: t('identityTeam'), key: 'name',
      render: (_value: unknown, record: TeamRecord) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text strong>{record.name}</Typography.Text>
          <Typography.Text type="secondary">{record.description || record.id}</Typography.Text>
        </Space>
      ),
    },
    { title: t('identityMembers'), dataIndex: 'member_count', key: 'member_count' },
    {
      title: t('identityCreatedAt'), key: 'created_at',
      render: (_value: unknown, record: TeamRecord) => new Date(record.created_at).toLocaleString(locale),
    },
    {
      title: t('actions'), key: 'members',
      render: (_value: unknown, record: TeamRecord) => (
        <Button onClick={() => setSelectedTeam(record)}>{t('identityViewMembers')}</Button>
      ),
    },
  ], [t, locale]);

  const userTab = (
    <>
      <Space className="identity-toolbar">
        <Button disabled={usersBusy} onClick={() => setRevision(value => value + 1)}>
          {t('refreshView')}
        </Button>
        <Button type="primary" disabled={!userReadable || usersBusy}
          onClick={() => { setUserError(null); setUserOpen(true); }}>
          {t('identityCreateUser')}
        </Button>
      </Space>
      {userError && <Alert showIcon type="error" className="identity-error" message={userError} />}
      {userReadable && !roleSessionValid && <Alert showIcon type={roleSessionError ? 'error' : 'info'} className="identity-error" message={roleSessionError ?? t('userGrantSessionRequired')} />}
      {!userReadable && !usersBusy && !userError
        && <Alert type="info" showIcon message={t('identityUsersRestricted')} />}
      <Table<UserRecord>
        rowKey="id" columns={userColumns} dataSource={users}
        loading={usersBusy} scroll={{ x: 720 }}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        locale={{ emptyText: t('identityNoUsers') }} />
    </>
  );
  const teamTab = (
    <>
      <Space className="identity-toolbar">
        <Button disabled={teamsBusy} onClick={() => setRevision(value => value + 1)}>
          {t('refreshView')}
        </Button>
        <Button type="primary" disabled={!teamReadable || teamsBusy}
          onClick={() => { setTeamError(null); setTeamOpen(true); }}>
          {t('identityCreateTeam')}
        </Button>
      </Space>
      {teamError && <Alert showIcon type="error" className="identity-error" message={teamError} />}
      <Table<TeamRecord>
        rowKey="id" columns={teamColumns} dataSource={teams}
        loading={teamsBusy} scroll={{ x: 620 }}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        locale={{ emptyText: t('identityNoTeams') }} />
    </>
  );

  return (
    <Card title={t('identityTitle')} className="console-card">
      <Typography.Paragraph type="secondary">{t('identityDescription')}</Typography.Paragraph>
      {notice && <Alert className="identity-error" showIcon type="success" message={t(notice)} />}
      {!authenticated ? <Alert type="info" showIcon message={t('authRequired')} /> : (
        <>
          <Tabs defaultActiveKey="teams" items={[
            { key: 'teams', label: t('identityTeams'), children: teamTab },
            { key: 'users', label: t('identityUsers'), children: userTab },
          ]} />
          {selectedTeam && (
            <TeamMembersModal key={selectedTeam.id} api={api} team={selectedTeam}
              locale={locale} t={t} onClose={() => setSelectedTeam(null)}
              onChanged={() => setRevision(value => value + 1)} />
          )}
          <Modal
            title={t('identityCreateUser')} open={userOpen}
            okText={t('identityCreateUser')} cancelText={t('cancel')}
            okButtonProps={{ loading: savingUser }}
            onOk={() => userForm.submit()}
            onCancel={() => {
              if (!savingUser) {
                userForm.resetFields();
                setUserOpen(false);
              }
            }}
            destroyOnHidden
          >
            <Form<CreateUser> form={userForm} layout="vertical" onFinish={createUser}
              preserve={false} autoComplete="off">
              <Form.Item name="username" label={t('identityUsername')}
                rules={[{ required: true, message: t('usernameRequired') }]}>
                <Input maxLength={128} autoComplete="off" />
              </Form.Item>
              <Form.Item name="email" label={t('identityEmail')}
                rules={[{ type: 'email', message: t('identityEmailInvalid') }]}>
                <Input maxLength={254} autoComplete="off" />
              </Form.Item>
              <Form.Item name="display_name" label={t('identityDisplayName')}>
                <Input maxLength={128} autoComplete="off" />
              </Form.Item>
              <Form.Item name="password" label={t('identityInitialPassword')}
                rules={[{ required: true, message: t('passwordRequired') }]}>
                <Input.Password autoComplete="new-password" maxLength={256} />
              </Form.Item>
              <Typography.Text type="secondary">{t('identityNoAdminGrant')}</Typography.Text>
            </Form>
          </Modal>
          <Modal
            title={t('identityCreateTeam')} open={teamOpen}
            okText={t('identityCreateTeam')} cancelText={t('cancel')}
            okButtonProps={{ loading: savingTeam }}
            onOk={() => teamForm.submit()}
            onCancel={() => {
              if (!savingTeam) {
                teamForm.resetFields();
                setTeamOpen(false);
              }
            }}
            destroyOnHidden
          >
            <Form<CreateTeam> form={teamForm} layout="vertical" onFinish={createTeam}
              preserve={false}>
              <Form.Item name="name" label={t('name')}
                rules={[{ required: true, message: t('nameRequired') }]}>
                <Input maxLength={128} />
              </Form.Item>
              <Form.Item name="description" label={t('identityDescriptionField')}>
                <Input.TextArea maxLength={1024} autoSize={{ minRows: 2, maxRows: 4 }} />
              </Form.Item>
            </Form>
          </Modal>
        </>
      )}
    </Card>
  );
}
