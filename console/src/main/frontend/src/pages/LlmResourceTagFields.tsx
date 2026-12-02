import { Button, Form, Input, Space } from 'antd';
import type { MessageKey } from '../i18n';
import { maxResourceTags, resourceTagsFromRows } from '../llm-spend-data';

type Props = { name: string; t: (key: MessageKey) => string; readOnly?: boolean; addLabel?: MessageKey };

export function LlmResourceTagFields({ name, t, readOnly = false, addLabel = 'llmResourceTagAdd' }: Props) {
  return <Form.List name={name} rules={[{ validator: async (_, rows) => {
    try {
      resourceTagsFromRows(rows ?? []);
    } catch {
      throw new Error(t('llmResourceTagsInvalid'));
    }
  } }]}>
    {(fields, { add, remove }, { errors }) => <Space orientation="vertical" size="small" style={{ width: '100%' }}>
      {fields.map(field => <Space key={field.key} wrap align="baseline">
        <Form.Item name={[field.name, 'key']} label={t('llmResourceTagKey')}>
          <Input maxLength={63} disabled={readOnly} />
        </Form.Item>
        <Form.Item name={[field.name, 'value']} label={t('llmResourceTagValue')}>
          <Input maxLength={256} disabled={readOnly} />
        </Form.Item>
        {!readOnly && <Button onClick={() => remove(field.name)}>{t('llmDelete')}</Button>}
      </Space>)}
      <Form.ErrorList errors={errors} />
      {!readOnly && <Button disabled={fields.length >= maxResourceTags} onClick={() => add({ key: '', value: '' })}>
        {t(addLabel)}
      </Button>}
    </Space>}
  </Form.List>;
}
