import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Collapse, Input, Modal, Space, Typography } from 'antd';
import { executeTool, toolRequest } from '../tool-invoke-data';
import { toolInvokeGuard } from '../tool-invoke-guard';
import type { MessageKey } from '../i18n';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; t: (key: MessageKey) => string;
  tool: { name: string; inputSchema?: unknown } | null; onClose: () => void };
let nextRequestId = 0;
/** Executes an MCP Tool by name, not by management-record ID; the server authorizes and resolves the target. */
export function ToolInvoke({ api, t, tool, onClose }: Props) {
  const [argumentsJson, setArgumentsJson] = useState('{}');
  const [busy, setBusy] = useState(false);
  const [outcomeUnknown, setOutcomeUnknown] = useState(() => toolInvokeGuard.needsReview());
  const [storageUnavailable, setStorageUnavailable] = useState(() => !toolInvokeGuard.storageAvailable());
  const [reviewed, setReviewed] = useState(false);
  const pending = useRef<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<string | null>(null);
  const [resultStatus, setResultStatus] = useState<'success' | 'error' | 'incomplete'>('success');
  const lifecycle = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController(); lifecycle.current = controller;
    setArgumentsJson('{}'); setBusy(false); setOutcomeUnknown(toolInvokeGuard.needsReview()); setStorageUnavailable(!toolInvokeGuard.storageAvailable()); setReviewed(false); setError(null); setResult(null); setResultStatus('success');
    return () => { if (pending.current !== null) { toolInvokeGuard.unknown(pending.current); pending.current = null; } controller.abort(); if (lifecycle.current === controller) lifecycle.current = null; };
  }, [api, tool]);
  async function invoke() {
    const signal = lifecycle.current?.signal;
    if (!tool || !signal || signal.aborted || busy || toolInvokeGuard.blocked()) return;
    const id = `console-tool-${++nextRequestId}`;
    try { toolRequest(tool.name, tool.inputSchema, argumentsJson, id); }
    catch (cause) {
      const message = cause instanceof Error ? cause.message : String(cause);
      setError(message === 'invalid_schema' || message === 'invalid_header' ? t('toolInvokeInvalidSchema') : message === 'invalid_arguments' ? t('toolInvokeInvalidArguments') : message);
      return;
    }
    const ticket = toolInvokeGuard.begin();
    if (ticket === null) { setOutcomeUnknown(toolInvokeGuard.needsReview()); setStorageUnavailable(!toolInvokeGuard.storageAvailable()); return; }
    pending.current = ticket;
    setBusy(true); setError(null); setResult(null);
    try {
      const parsed = await executeTool(api, tool.name, tool.inputSchema, argumentsJson, id, signal);
      if (signal.aborted) return;
      setResult(JSON.stringify(parsed.error ?? parsed.result, null, 2)); setResultStatus(parsed.status);
      if (parsed.status === 'success') toolInvokeGuard.succeeded(ticket);
      else toolInvokeGuard.unknown(ticket);
      pending.current = null;
      setOutcomeUnknown(toolInvokeGuard.needsReview()); setStorageUnavailable(!toolInvokeGuard.storageAvailable()); setReviewed(false);
    } catch {
      toolInvokeGuard.unknown(ticket);
      if (pending.current === ticket) pending.current = null;
      if (!signal.aborted) { setOutcomeUnknown(true); setReviewed(false); }
    } finally { if (!signal.aborted) setBusy(false); }
  }

  return <Modal open={tool !== null} title={t('toolInvokeTitle')} onCancel={() => { if (!busy) { lifecycle.current?.abort(); onClose(); } }}
    closable={!busy} maskClosable={!busy} keyboard={!busy} footer={null} destroyOnHidden>
    <Alert type="warning" showIcon message={t('toolInvokeWarning')} />
    <Alert type="warning" showIcon message={t('toolInvokeInterruptWarning')} />
    <Typography.Paragraph><Typography.Text strong>{tool?.name}</Typography.Text></Typography.Paragraph>
    {error && <Alert type="error" showIcon message={error} />}
    {storageUnavailable && <Alert type="error" showIcon message={t('toolInvokeStorageUnavailable')} />}
    {outcomeUnknown && <Alert type="warning" showIcon message={t('toolInvokeOutcomeUnknown')} description={<Space direction="vertical"><Checkbox checked={reviewed} onChange={e => setReviewed(e.target.checked)}>{t('toolInvokeReviewed')}</Checkbox><Button disabled={!reviewed || busy || storageUnavailable} onClick={() => { if (toolInvokeGuard.acknowledge()) { setOutcomeUnknown(false); setReviewed(false); } else setStorageUnavailable(!toolInvokeGuard.storageAvailable()); }}>{t('toolInvokeAcknowledge')}</Button></Space>} />}
    {tool?.inputSchema !== undefined && tool.inputSchema !== null && typeof tool.inputSchema === 'object' && !Array.isArray(tool.inputSchema)
      && <Collapse size="small" items={[{ key: 'schema', label: t('toolInvokeSchema'), children: <pre style={{ overflow: 'auto', whiteSpace: 'pre-wrap', fontFamily: 'monospace' }}>{JSON.stringify(tool.inputSchema, null, 2)}</pre> }]} />}
    <Typography.Paragraph>{t('toolInvokeArguments')}</Typography.Paragraph>
    <Typography.Paragraph type="secondary">{t('toolInvokeArgumentsHint')}</Typography.Paragraph>
    <Input.TextArea value={argumentsJson} onChange={event => setArgumentsJson(event.target.value)} rows={6} style={{ fontFamily: 'monospace' }} />
    <Button type="primary" loading={busy} disabled={outcomeUnknown || storageUnavailable} onClick={() => void invoke()}>{t('toolInvokeExecute')}</Button>
    {result !== null && <><Typography.Paragraph>{t(resultStatus === 'error' ? 'toolInvokeFailed' : resultStatus === 'incomplete' ? 'toolInvokeIncomplete' : 'toolInvokeResult')}</Typography.Paragraph><pre style={{ overflow:'auto', whiteSpace:'pre-wrap' }}>{result}</pre></>}
  </Modal>;
}
