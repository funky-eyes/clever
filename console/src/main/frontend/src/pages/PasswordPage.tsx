import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Typography } from 'antd';
import type { MessageKey } from '../i18n';

type Api = (path: string, init?: RequestInit) => Promise<unknown>;
type Props = { api: Api; authenticated: boolean; t: (key: MessageKey) => string; onChanged: () => void };
type Fields = { current_password: string; new_password: string; confirm_password: string };
export function PasswordPage({ api, authenticated, t, onChanged }: Props) {
  const [form] = Form.useForm<Fields>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const lifecycle = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    setBusy(false); setError(null); form.resetFields();
    return () => { controller.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, authenticated, form]);
  async function submit(fields: Fields) {
    const signal = lifecycle.current?.signal;
    if (!signal || signal.aborted || busy || !authenticated) return;
    setBusy(true); setError(null);
    try {
      await api('/users/me/change-password', { method: 'POST', body: JSON.stringify(fields), signal, cache: 'no-store' });
      if (!signal.aborted) { form.resetFields(); onChanged(); }
    } catch (cause) { if (!signal.aborted) setError(cause instanceof Error ? cause.message : String(cause)); }
    finally { if (!signal.aborted) { form.resetFields(); setBusy(false); } }
  }
  return <Card title={t('passwordTitle')} className="console-card">
    <Typography.Paragraph type="secondary">{t('passwordDescription')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}
    <Form<Fields> form={form} layout="vertical" onFinish={submit}>
      <Form.Item name="current_password" label={t('passwordCurrent')} rules={[{ required: true }]}><Input.Password autoComplete="current-password" /></Form.Item>
      <Form.Item name="new_password" label={t('passwordNew')} rules={[{ required: true }]}><Input.Password autoComplete="new-password" /></Form.Item>
      <Form.Item name="confirm_password" label={t('passwordConfirm')} dependencies={['new_password']} rules={[{ required: true }, ({ getFieldValue }) => ({ validator: (_, value) => !value || value === getFieldValue('new_password') ? Promise.resolve() : Promise.reject(new Error(t('passwordMismatch'))) })]}><Input.Password autoComplete="new-password" /></Form.Item>
      <Button htmlType="submit" type="primary" loading={busy} disabled={!authenticated}>{t('passwordChange')}</Button>
    </Form>
  </Card>;
}
