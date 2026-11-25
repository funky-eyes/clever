import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Popconfirm, Space, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import { readActiveSessions, shortSessionId, type ActiveSession } from '../session-data';
import type { ConsoleLocale, MessageKey } from '../i18n';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = {
  api: Api;
  authenticated: boolean;
  locale: ConsoleLocale;
  t: (key: MessageKey) => string;
  onCurrentRevoked: (allSessions?: boolean) => void;
};

/** Self-service only. AuthApi accepts session JWTs, never API/bootstrap tokens, for these routes. */
export function SessionsPage({ api, authenticated, locale, t, onCurrentRevoked }: Props) {
  const [sessions, setSessions] = useState<ActiveSession[]>([]);
  const [loading, setLoading] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<MessageKey | null>(null);
  const [revision, setRevision] = useState(0);
  const lifecycle = useRef<AbortController | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    lifecycle.current = controller;
    setSessions([]);
    setLoaded(false);
    setError(null);
    if (!authenticated) return () => controller.abort();
    setLoading(true);
    void api('/auth/sessions', { signal: controller.signal, cache: 'no-store' })
      .then(body => {
        if (controller.signal.aborted) return;
        setSessions(readActiveSessions(body));
        setLoaded(true);
      })
      .catch(cause => {
        if (!controller.signal.aborted) {
          setError(cause instanceof Error ? cause.message : String(cause));
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => {
      controller.abort();
      if (lifecycle.current === controller) lifecycle.current = null;
    };
  }, [api, authenticated, revision]);

  async function revoke(session: ActiveSession) {
    const signal = lifecycle.current?.signal;
    if (!loaded || busy || !signal || signal.aborted || !sessions.some(s => s.session_id === session.session_id)) return;
    setBusy(true);
    setError(null);
    try {
      await api('/auth/sessions/' + encodeURIComponent(session.session_id), { method: 'DELETE', signal });
      if (signal.aborted) return;
      if (session.current) {
        onCurrentRevoked();
      } else {
        setNotice('sessionsRevoked');
        setRevision(value => value + 1);
      }
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  async function revokeAll() {
    const signal = lifecycle.current?.signal;
    if (!loaded || busy || !signal || signal.aborted) return;
    setBusy(true);
    setError(null);
    try {
      await api('/auth/logout-all', { method: 'POST', signal });
      if (!signal.aborted) onCurrentRevoked(true);
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  const columns: TableProps<ActiveSession>['columns'] = [
    { title: t('sessionsIdentifier'), key: 'id',
      render: (_value: unknown, session: ActiveSession) => (
        <Space>
          <Typography.Text code>{shortSessionId(session.session_id)}</Typography.Text>
          {session.current && <Tag color="green">{t('sessionsCurrent')}</Tag>}
        </Space>
      ),
    },
    { title: t('sessionsIssuedAt'), key: 'issued_at',
      render: (_value: unknown, session: ActiveSession) =>
        new Date(session.issued_at * 1000).toLocaleString(locale) },
    { title: t('sessionsExpiresAt'), key: 'expires_at',
      render: (_value: unknown, session: ActiveSession) =>
        new Date(session.expires_at * 1000).toLocaleString(locale) },
    { title: t('actions'), key: 'actions',
      render: (_value: unknown, session: ActiveSession) => (
        <Popconfirm title={t(session.current ? 'sessionsRevokeCurrentConfirm' : 'sessionsRevokeConfirm')}
          okText={t('sessionsRevoke')} cancelText={t('cancel')}
          okButtonProps={{ danger: true }}
          onConfirm={() => revoke(session)}>
          <Button danger size="small" disabled={busy || !loaded}>{t('sessionsRevoke')}</Button>
        </Popconfirm>
      ),
    },
  ];
  return (
    <Card title={t('sessionsTitle')} className="console-card">
      <Typography.Paragraph type="secondary">{t('sessionsDescription')}</Typography.Paragraph>
      {error && <Alert type="error" showIcon message={error} className="identity-error" />}
      {notice && <Alert type="success" showIcon message={t(notice)} className="identity-error" />}
      <Space className="identity-toolbar" wrap>
        <Button disabled={!authenticated || loading || busy}
          onClick={() => setRevision(value => value + 1)}>{t('refreshView')}</Button>
        <Popconfirm title={t('sessionsRevokeAllConfirm')} okText={t('sessionsRevokeAll')}
          cancelText={t('cancel')} okButtonProps={{ danger: true }}
          onConfirm={revokeAll}>
          <Button danger disabled={!loaded || busy || loading}>{t('sessionsRevokeAll')}</Button>
        </Popconfirm>
      </Space>
      <Table<ActiveSession> rowKey="session_id" dataSource={sessions} columns={columns}
        loading={loading} scroll={{ x: 680 }}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        locale={{ emptyText: t('sessionsEmpty') }} />
      <Typography.Paragraph type="secondary">{t('sessionsSessionOnly')}</Typography.Paragraph>
    </Card>
  );
}
