import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Popconfirm, Space } from 'antd';
import { grantPlatformViewer } from '../user-role-data';
import { readActiveSessions } from '../session-data';
import { isApiHttpErrorStatus } from '../api-error';
import type { MessageKey } from '../i18n';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; user: { id: string; username: string }; sessionValid: boolean; t: (key: MessageKey) => string; onChanged?: () => void };
/** Adds a non-administrator global role after an active local session check. */
export function UserRoleGrant({ api, user, sessionValid, t, onChanged }: Props) {
  const lifecycle = useRef<AbortController | null>(null);
  const [busy, setBusy] = useState(false);
  const [denied, setDenied] = useState(false);
  const [notice, setNotice] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    setBusy(false); setNotice(false); setError(null); setDenied(false);
    return () => { controller.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, user.id]);
  async function grant() {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !sessionValid || denied) return;
    setBusy(true); setError(null); setNotice(false);
    try {
      await grantPlatformViewer(api, user.id, signal, readActiveSessions);
      if (!signal.aborted) { setNotice(true); onChanged?.(); }
    } catch (cause) {
      if (!signal.aborted) {
        if (isApiHttpErrorStatus(cause, 401) || isApiHttpErrorStatus(cause, 403)) setDenied(true);
        setError(cause instanceof Error ? cause.message : String(cause));
      }
    }
    finally { if (!signal.aborted) setBusy(false); }
  }
  return <Space orientation="vertical">
    {error && <Alert type="error" showIcon message={error} />}
    {notice && <Alert type="success" showIcon message={t('userGrantDone')} />}
    <Popconfirm title={t('userGrantConfirm')} description={t('userGrantCaveat')} okText={t('userGrantAction')} cancelText={t('cancel')} onConfirm={() => grant()}>
      <Button disabled={busy || !sessionValid || denied} loading={busy}>{t('userGrantAction')}</Button>
    </Popconfirm>
  </Space>;
}
