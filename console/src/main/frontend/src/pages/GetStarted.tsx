import { useEffect, useState } from 'react';
import { Alert, Button, Card, Empty, Skeleton, Typography } from 'antd';
import { loadStartOptions } from '../get-started';
import type { MessageKey } from '../i18n';
import type { LlmApi } from '../llm-data';

type Props = {
  api: LlmApi;
  t: (key: MessageKey) => string;
  open: (section: 'llm' | 'gateways' | 'catalog') => void;
};

export function GetStarted({ api, t, open }: Props) {
  const [options, setOptions] = useState<Awaited<ReturnType<typeof loadStartOptions>>>();
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    void loadStartOptions(api, controller.signal).then(result => {
      if (!controller.signal.aborted) setOptions(result);
    });
    return () => controller.abort();
  }, [api, revision]);

  if (!options) return <Skeleton active />;
  const paths = [
    { visible: options.model, section: 'llm', title: 'startModel', label: 'navLlm',
      steps: [options.model === 'teams' ? 'startTeam' : 'startProvider', 'startAlias', 'startRequest'] },
    { visible: options.mcp, section: 'gateways', title: 'startMcp', label: 'navGateways',
      steps: ['startRegister', 'startDiscover', 'startScope'] },
    { visible: options.rest, section: 'catalog', title: 'startRest', label: 'navCatalog',
      steps: ['startImport', 'startPreview', 'startInvoke'] },
  ] as const;
  const visible = paths.filter(path => path.visible);
  return <>
    {options.failed && <Alert showIcon type="warning" className="start-error" title={t('startUnavailable')}
      action={<Button onClick={() => { setOptions(undefined); setRevision(n => n + 1); }}>{t('refreshView')}</Button>} />}
    {visible.length > 0 ? <>
      <Typography.Paragraph type="secondary">{t('startIntro')}</Typography.Paragraph>
      <div className="start-grid">
        {visible.map(path => <Card key={path.section} className={'start-card start-' + path.section}>
          <Typography.Title level={3}>{t(path.title)}</Typography.Title>
          <ol>{path.steps.map(step => <li key={step}>{t(step)}</li>)}</ol>
          <Button type="primary" onClick={() => open(path.section)}>{t(path.label)} <span aria-hidden>→</span></Button>
        </Card>)}
      </div>
    </> : !options.failed && <Empty description={t('startNoAccess')} />}
  </>;
}
