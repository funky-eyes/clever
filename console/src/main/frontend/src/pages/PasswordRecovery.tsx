import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Space, Typography } from 'antd';
import type { MessageKey } from '../i18n';

type Props = { token?: string | null; t: (key: MessageKey) => string; onBack: () => void };
type ResetFields = { new_password: string; confirm_password: string };
async function publicRequest(path: string, init: RequestInit): Promise<unknown> {
  const response = await fetch(path, { ...init, credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer', headers: { 'content-type': 'application/json' } });
  const body = await response.json().catch(() => null) as { detail?: string } | null;
  if (!response.ok) throw new Error(body?.detail ?? `${response.status} ${response.statusText}`);
  return body;
}
export function PasswordRecovery({ token, t, onBack }: Props) {
  const [form] = Form.useForm<ResetFields & { email: string }>();
  const [busy, setBusy] = useState(false);
  const [valid, setValid] = useState(!token);
  const [done, setDone] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const lifecycle = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    setError(null); setDone(false); setBusy(!!token); setValid(!token); form.resetFields();
    if (token) void publicRequest('/auth/email/reset-password/' + encodeURIComponent(token), { signal: controller.signal })
      .then(result => { if (!controller.signal.aborted) setValid(!!result && typeof result === 'object' && 'valid' in result && result.valid === true); })
      .catch(cause => { if (!controller.signal.aborted) setError(cause instanceof Error ? cause.message : String(cause)); })
      .finally(() => { if (!controller.signal.aborted) setBusy(false); });
    return () => { controller.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [token, form]);
  async function submit(fields: ResetFields & { email: string }) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !valid) return;
    setBusy(true); setError(null);
    try {
      await publicRequest(token ? '/auth/email/reset-password/' + encodeURIComponent(token) : '/auth/email/forgot-password', {
        method: 'POST', signal, body: JSON.stringify(token ? { new_password: fields.new_password, confirm_password: fields.confirm_password } : { email: fields.email }),
      });
      if (!signal.aborted) { setDone(true); form.resetFields(); }
    } catch (cause) { if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause)); }
    finally { if (!signal.aborted) { form.resetFields(); setBusy(false); } }
  }
  return <Card title={t(token ? 'passwordResetTitle' : 'passwordForgot')} className="login-card">
    <Typography.Paragraph type="secondary">{t(token ? 'passwordResetDescription' : 'passwordForgotDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}
    {done ? <Alert type="success" showIcon message={t(token ? 'passwordResetDone' : 'passwordResetRequested')} /> : <>
      {busy && token && !valid && <Typography.Paragraph>{t('passwordResetChecking')}</Typography.Paragraph>}
      {!busy && token && !valid && !error && <Alert type="error" showIcon message={t('passwordResetInvalid')} />}
      {valid && <Form<ResetFields & { email: string }> form={form} layout="vertical" onFinish={submit}>
        {!token ? <Form.Item name="email" label={t('passwordEmail')} rules={[{ required: true }, { type: 'email' }]}><Input autoComplete="email" /></Form.Item> : <>
          <Form.Item name="new_password" label={t('passwordNew')} rules={[{ required: true }]}><Input.Password autoComplete="new-password" /></Form.Item>
          <Form.Item name="confirm_password" label={t('passwordConfirm')} dependencies={['new_password']} rules={[{ required: true }, ({ getFieldValue }) => ({ validator: (_, value) => !value || value === getFieldValue('new_password') ? Promise.resolve() : Promise.reject(new Error(t('passwordMismatch'))) })]}><Input.Password autoComplete="new-password" /></Form.Item>
        </>}
        <Button htmlType="submit" type="primary" loading={busy}>{t(token ? 'passwordResetSubmit' : 'passwordSendReset')}</Button>
      </Form>}
    </>}
    <Space className="identity-toolbar"><Button onClick={() => { form.resetFields(); onBack(); }}>{t('passwordBackToSignIn')}</Button></Space>
  </Card>;
}
