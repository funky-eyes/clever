import { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Card, Input, Select, Space, Table, Tag, Typography } from 'antd';
import type { TableProps } from 'antd';
import {
  AUDIT_PAGE_SIZE, auditActions, auditSearchPath, readAuditPage,
  type AuditAction, type AuditRecord,
} from '../audit-data';
import type { ConsoleLocale, MessageKey } from '../i18n';
import { AuditExport } from './AuditExport';

type Props = {
  api: (path: string, init?: RequestInit) => Promise<unknown>;
  authenticated: boolean;
  locale: ConsoleLocale;
  t: (key: MessageKey) => string;
};

const actionKeys: Record<AuditAction, MessageKey> = {
  create: 'auditAction_create',
  read: 'auditAction_read',
  update: 'auditAction_update',
  delete: 'auditAction_delete',
  execute: 'auditAction_execute',
  access: 'auditAction_access',
  export: 'auditAction_export',
  import: 'auditAction_import',
};

/**
 * AuditApi requires audit.read. No authorization is inferred from a bearer
 * token existing: each read is scoped by the actual server-side permission.
 * Unmount on credential change so in-flight old-session results cannot leak.
 */
export function AuditPage({ api, authenticated, locale, t }: Props) {
  const [items, setItems] = useState<AuditRecord[]>([]);
  const [offset, setOffset] = useState(0);
  const [action, setAction] = useState<AuditAction | undefined>();
  const [success, setSuccess] = useState<'true' | 'false' | undefined>();
  const [userId, setUserId] = useState('');
  const [revision, setRevision] = useState(0);
  const [hasNext, setHasNext] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    setItems([]);
    setHasNext(false);
    setError(null);
    if (!authenticated) {
      setLoading(false);
      return () => controller.abort();
    }
    setLoading(true);
    const path = auditSearchPath(offset, {
      action,
      success: success === undefined ? undefined : success === 'true',
      userId,
    });
    void api(path, { signal: controller.signal })
      .then(response => {
        if (controller.signal.aborted) return;
        const page = readAuditPage(response);
        setItems(page.rows);
        setHasNext(page.hasNext);
      })
      .catch(reason => {
        if (controller.signal.aborted) return;
        setError(reason instanceof Error ? reason.message : String(reason));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [api, authenticated, offset, action, success, userId, revision]);

  const columns = useMemo<TableProps<AuditRecord>['columns']>(() => [
    {
      title: t('auditTime'), key: 'timestamp', width: 190,
      render: (_value: unknown, record: AuditRecord) =>
        new Date(record.timestamp).toLocaleString(locale),
    },
    {
      title: t('auditAction'), key: 'action', width: 110,
      render: (_value: unknown, record: AuditRecord) => Object.hasOwn(actionKeys, record.action)
        ? t(actionKeys[record.action as AuditAction]) : record.action,
    },
    {
      title: t('auditResource'), key: 'resource',
      render: (_value: unknown, record: AuditRecord) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{record.resource_name || record.resource_type || '-'}</Typography.Text>
          {record.resource_id && <Typography.Text type="secondary">{record.resource_id}</Typography.Text>}
        </Space>
      ),
    },
    {
      title: t('auditUser'), key: 'user',
      render: (_value: unknown, record: AuditRecord) => (
        <Space orientation="vertical" size={0}>
          <Typography.Text>{record.user_email || record.user_id || '-'}</Typography.Text>
          {record.team_id && <Typography.Text type="secondary">{t('team')} {record.team_id}</Typography.Text>}
        </Space>
      ),
    },
    {
      title: t('auditResult'), key: 'success', width: 105,
      render: (_value: unknown, record: AuditRecord) => (
        <Tag color={record.success ? 'success' : 'error'}>
          {record.success ? t('auditSuccess') : t('auditFailure')}
        </Tag>
      ),
    },
    {
      title: t('auditRequest'), key: 'request', width: 200,
      render: (_value: unknown, record: AuditRecord) => record.request_path
        ? <Typography.Text code>{record.request_method} {record.request_path}</Typography.Text>
        : '-',
    },
    {
      title: t('auditReview'), key: 'review', width: 85,
      render: (_value: unknown, record: AuditRecord) => record.requires_review
        ? <Tag color="warning">{t('auditReview')}</Tag> : '-',
    },
  ], [locale, t]);

  return (
    <Card title={t('auditTitle')} className="console-card">
      <Typography.Paragraph type="secondary">{t('auditDescription')}</Typography.Paragraph>
      {!authenticated ? (
        <Alert type="info" showIcon message={t('authRequired')} />
      ) : (
        <>
          <div className="audit-filters">
            <Input.Search
              aria-label={t('auditUserFilter')}
              placeholder={t('auditUserFilter')}
              maxLength={128}
              allowClear
              onSearch={value => { setUserId(value.trim()); setOffset(0); setRevision(x => x + 1); }}
              disabled={loading}
            />
            <Select<AuditAction>
              aria-label={t('auditAction')}
              value={action}
              placeholder={t('auditAllActions')}
              allowClear
              options={auditActions.map(value => ({
                value, label: t(actionKeys[value]),
              }))}
              onChange={value => { setAction(value); setOffset(0); }}
              disabled={loading}
            />
            <Select<'true' | 'false'>
              aria-label={t('auditResult')}
              value={success}
              placeholder={t('auditAllResults')}
              allowClear
              options={[
                { label: t('auditSuccess'), value: 'true' },
                { label: t('auditFailure'), value: 'false' },
              ]}
              onChange={value => { setSuccess(value); setOffset(0); }}
              disabled={loading}
            />
            <Button disabled={loading} onClick={() => setRevision(x => x + 1)}>
              {t('refreshView')}
            </Button>
          </div>
          {error && <Alert type="error" showIcon message={error} className="audit-error" />}
          <Table<AuditRecord>
            rowKey="id"
            columns={columns}
            dataSource={items}
            loading={loading}
            pagination={false}
            scroll={{ x: 900 }}
            locale={{ emptyText: t('auditEmpty') }}
          />
          <div className="audit-pagination">
            <Button disabled={loading || offset === 0}
              onClick={() => setOffset(previous => Math.max(0, previous - AUDIT_PAGE_SIZE))}>
              {t('auditPrevious')}
            </Button>
            <Typography.Text type="secondary">
              {t('auditPage')} {Math.floor(offset / AUDIT_PAGE_SIZE) + 1}
            </Typography.Text>
            <Button disabled={loading || !hasNext || offset + AUDIT_PAGE_SIZE > 100_000}
              onClick={() => setOffset(previous => previous + AUDIT_PAGE_SIZE)}>
              {t('auditNext')}
            </Button>
          </div>
          <AuditExport api={api} filters={{ action, success: success === undefined ? undefined : success === 'true', userId }} t={t} />
        </>
      )}
    </Card>
  );
}
