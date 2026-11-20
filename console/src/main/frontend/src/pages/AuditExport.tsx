import { useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Space, Typography } from 'antd';
import { auditExportPath, readRawAuditExport, type AuditExportCursor, type AuditExportPage } from '../audit-export-data';
import type { AuditFilters } from '../audit-data';
import type { MessageKey } from '../i18n';
import { ApiHttpError } from '../api-error';
import { createRequestScope, type RequestScope } from '../request-scope';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; filters: AuditFilters; t: (key: MessageKey) => string };

type SavedPage = { page: AuditExportPage; raw: string; number: number };
function download(saved: SavedPage) {
  const url = URL.createObjectURL(new Blob([saved.raw], { type: 'application/json' }));
  try {
    const link = document.createElement('a');
    link.href = url; link.download = `clever-audit-${saved.page.snapshot_to}-${saved.number}.json`; link.click();
  } finally { setTimeout(() => URL.revokeObjectURL(url), 0); }
}

export function AuditExport({ api, filters, t }: Props) {
  const [saved, setSaved] = useState<SavedPage | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const scopeRef = useRef<RequestScope | null>(null);
  const filterKey = JSON.stringify(filters);
  useLayoutEffect(() => {
    const scope = createRequestScope(api); scopeRef.current = scope;
    setSaved(null); setError(null); setBusy(false); inFlight.current = false;
    return () => { scope.dispose(); if (scopeRef.current === scope) scopeRef.current = null; };
  }, [api, filterKey]);

  async function next(cursor?: AuditExportCursor) {
    const scope = scopeRef.current;
    if (!scope || !scope.isActive() || inFlight.current) return;
    inFlight.current = true; setBusy(true); setError(null);
    try {
      const { raw, page } = readRawAuditExport(await scope.request(auditExportPath(filters, cursor)), cursor);
      scope.ensureActive();
      const result = { page, raw, number: cursor ? (saved?.number ?? 0) + 1 : 1 };
      download(result);
      setSaved(result);
    } catch (reason) {
      if (scope.isActive()) {
        if (reason instanceof ApiHttpError && (reason.status === 401 || reason.status === 403)) setSaved(null);
        setError(reason instanceof ApiHttpError ? reason.message : t('auditExportInvalid'));
      }
    } finally { if (scope.isActive()) { inFlight.current = false; setBusy(false); } }
  }
  return <Space orientation="vertical" style={{ marginTop: 16 }}>
    <Typography.Text type="secondary">{t('auditExportDescription')}</Typography.Text>
    {error && <Alert type="error" showIcon message={error} />}
    <Space wrap>
      <Button disabled={busy} onClick={() => void next()}>{t('auditExportStart')}</Button>
      {saved && <Button disabled={busy} onClick={() => { try { download(saved); } catch { setError(t('auditExportInvalid')); } }}>{t('auditExportRetry')}</Button>}
      {saved?.page.next_cursor && <Button type="primary" disabled={busy} onClick={() => void next(saved.page.next_cursor ?? undefined)}>{t('auditExportNext')}</Button>}
      {saved && <Typography.Text>{t('auditExportPage')} {saved.number} · {t(saved.page.has_more ? 'auditExportMore' : 'auditExportDone')}</Typography.Text>}
    </Space>
  </Space>;
}
