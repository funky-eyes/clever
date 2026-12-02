import { useEffect, useState } from 'react';
import { Alert, Button, Modal, Skeleton, Space, Typography } from 'antd';
import type { MessageKey } from '../i18n';
import { clientForAlias, clientSetupCommand } from '../llm-client-setup';
import { registryPage, type LlmApi, type Model, type Provider } from '../llm-data';

type Props = {
  model: Model;
  provider?: Provider;
  api: LlmApi;
  root: string;
  t: (key: MessageKey) => string;
  close: () => void;
  openCallers: () => void;
};

export function LlmClientSetup({ model, provider, api, root, t, close, openCallers }: Props) {
  const [lookup, setLookup] = useState<Provider | null>();
  const loadPrimary = model.capability === 'chat' && !provider;
  const { provider_id: providerId, team_id: teamId } = model;
  useEffect(() => {
    if (!loadPrimary) return;
    const controller = new AbortController();
    void api(root + 'providers/' + encodeURIComponent(providerId), { cache: 'no-store', signal: controller.signal })
      .then((body) => {
        const [row] = registryPage('providers', teamId, { items: [body] }).rows;
        if (!controller.signal.aborted) setLookup('adapter' in row && row.id === providerId ? row : null);
      })
      .catch(() => { if (!controller.signal.aborted) setLookup(null); });
    return () => controller.abort();
  }, [api, loadPrimary, providerId, root, teamId]);

  const client = clientForAlias(model, provider ?? lookup ?? undefined);
  const loading = loadPrimary && lookup === undefined;
  const tool = t(client === 'claude-code' ? 'llmClientClaudeCode' : client === 'codex' ? 'llmClientCodex' : 'llmClientSetup');
  const command = client && clientSetupCommand(client, window.location.origin, model.name, t('llmClientTokenPrompt'));
  return (
    <Modal open title={tool + ' · ' + model.name} width={720} onCancel={close}
      footer={command ? <Button onClick={openCallers}>{t('llmClientOpenCallers')}</Button> : null}>
      {loading && <Skeleton active title={false} paragraph={{ rows: 2 }} />}
      {!loading && !command && <Alert showIcon type="info" title={t('llmClientUnavailable')} />}
      {command && <Space orientation="vertical" size="small" style={{ width: '100%' }}>
        <Typography.Paragraph>{t('llmClientTokenHelp')}</Typography.Paragraph>
        <Typography.Paragraph>{t('llmClientTerminalHelp')}</Typography.Paragraph>
        <Typography.Paragraph code copyable={{ text: command }}
          style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', marginBottom: 0 }}>
          {command}
        </Typography.Paragraph>
      </Space>}
    </Modal>
  );
}
