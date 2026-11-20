import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Popconfirm, Space, Table, Typography } from 'antd';
import type { TableProps } from 'antd';
import { ApiHttpError } from '../api-error';
import type { MessageKey } from '../i18n';
import { readRoots, rootPath, type RootRecord } from '../roots-data';

type Props = { api: (path: string, init?: RequestInit) => Promise<unknown>; authenticated: boolean; t: (key: MessageKey) => string };
type Fields = { uri: string; name?: string };

/** The backend authorizes each request; roots are local to the serving process. */
export function RootsPage({ api, authenticated, t }: Props) {
  const [form] = Form.useForm<Fields>();
  const [roots, setRoots] = useState<RootRecord[]>([]);
  const [editor, setEditor] = useState<RootRecord | 'new' | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [revision, setRevision] = useState(0);
  const generation = useRef(0);
  const pending = useRef(new Set<AbortController>());
  const request = useCallback(async (path: string, init: RequestInit = {}) => {
    const controller = new AbortController();
    pending.current.add(controller);
    try { return await api(path, { ...init, signal: controller.signal }); }
    finally { pending.current.delete(controller); }
  }, [api]);
  // A credential change is a separate lifecycle from an ordinary list refresh.
  useLayoutEffect(() => {
    setEditor(null); form.resetFields(); setRoots([]); setError(null); setBusy(false);
    return () => {
      generation.current++;
      for (const item of pending.current) item.abort();
      pending.current.clear();
    };
  }, [api, authenticated, form]);
  useEffect(() => {
    const controller = new AbortController();
    const current = generation.current;
    setRoots([]);
    if (authenticated) {
      setBusy(true);
      void api('/roots', { signal: controller.signal })
        .then(result => { if (!controller.signal.aborted && current === generation.current) setRoots(readRoots(result)); })
        .catch(reason => { if (!controller.signal.aborted && current === generation.current) setError(reason instanceof Error ? reason.message : String(reason)); })
        .finally(() => { if (!controller.signal.aborted && current === generation.current) setBusy(false); });
    }
    return () => { generation.current++; controller.abort(); for (const item of pending.current) item.abort(); pending.current.clear(); };
  }, [api, authenticated, revision]);

  function open(value: RootRecord | 'new') {
    setEditor(value);
    setError(null);
    form.resetFields();
    if (value !== 'new') form.setFieldsValue({ uri: value.uri, name: value.name ?? '' });
  }
  async function mutate(path: string, init: RequestInit) {
    const current = generation.current;
    setBusy(true);
    setError(null);
    try {
      await request(path, init);
      if (current !== generation.current) return;
      setEditor(null);
      form.resetFields();
      setRevision(x => x + 1);
    } catch (reason) {
      if (current !== generation.current || (reason instanceof DOMException && reason.name === 'AbortError')) return;
      if (reason instanceof ApiHttpError && (reason.status === 404 || reason.status === 409)) {
        setEditor(null);
        setRevision(x => x + 1);
        setError(t('rootsConflict'));
      } else setError(reason instanceof Error ? reason.message : String(reason));
    } finally { if (current === generation.current) setBusy(false); }
  }
  function save(values: Fields) {
    if (!editor) return;
    if (editor === 'new') void mutate('/roots', { method: 'POST', body: JSON.stringify({ uri: values.uri, name: values.name || null }) });
    else void mutate(rootPath(editor.uri), { method: 'PUT', body: JSON.stringify({ name: values.name ?? '' }) });
  }
  const columns: TableProps<RootRecord>['columns'] = [
    { title: t('rootsUri'), dataIndex: 'uri', render: (uri: string) => <Typography.Text code copyable>{uri}</Typography.Text> },
    { title: t('rootsName'), dataIndex: 'name', render: (name: string | null) => name ?? '—' },
    { title: t('actions'), key: 'actions', render: (_: unknown, root: RootRecord) => <Space>
      <Button disabled={busy} onClick={() => open(root)}>{t('rootsEdit')}</Button>
      <Popconfirm title={t('rootsDeleteConfirm')} okText={t('delete')} cancelText={t('cancel')} onConfirm={() => mutate(rootPath(root.uri), { method: 'DELETE' })}>
        <Button disabled={busy} danger>{t('delete')}</Button>
      </Popconfirm>
    </Space> },
  ];
  return <Card title={t('rootsTitle')} extra={<Space><Button disabled={busy || !authenticated} onClick={() => setRevision(x => x + 1)}>{t('refreshView')}</Button><Button type="primary" disabled={busy || !authenticated} onClick={() => open('new')}>{t('rootsCreate')}</Button></Space>}>
    <Typography.Paragraph type="secondary">{t('rootsDescription')}</Typography.Paragraph>
    <Alert type="warning" showIcon message={t('rootsProcessLocal')} description={t('rootsNoVersion')} />
    {error && <Alert type="error" showIcon message={error} closable onClose={() => setError(null)} />}
    <Table<RootRecord> rowKey="uri" columns={columns} dataSource={roots} loading={busy} scroll={{ x: 600 }} />
    <Modal title={t(editor === 'new' ? 'rootsCreate' : 'rootsEdit')} open={editor !== null} onCancel={() => { setEditor(null); form.resetFields(); }} onOk={() => form.submit()} okText={t('rootsSave')} cancelText={t('cancel')} confirmLoading={busy} destroyOnHidden>
      {error && <Alert type="error" showIcon message={error} />}
      <Form<Fields> form={form} layout="vertical" onFinish={save}>
        <Form.Item name="uri" label={t('rootsUri')} rules={[{ required: true, whitespace: true, message: t('rootsUriRequired') }]}><Input disabled={editor !== 'new'} maxLength={2048} /></Form.Item>
        <Form.Item name="name" label={t('rootsName')} extra={t('rootsNameHint')}><Input maxLength={255} /></Form.Item>
      </Form>
    </Modal>
  </Card>;
}
