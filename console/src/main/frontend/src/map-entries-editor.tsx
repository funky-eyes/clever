import { Button, Form, Input, Space } from 'antd';
import type { FormInstance } from 'antd';

export type MapEntryFormValue = { name: string; value: string; original_name?: string };

type Props = {
  form: FormInstance;
  listField: string;
  replaceField?: string;
  removeField?: string;
  namePlaceholder: string;
  valuePlaceholder: string;
  preserveValuePlaceholder?: string;
  removeLabel: string;
  addLabel: string;
  clearLabel: string;
  invalidMessage: string;
  validateName: (name: string) => boolean;
  validateValue?: (name: string, value: string) => boolean;
  valueSecret?: boolean;
  maxEntries?: number;
};

/** Edits a string map as rows while keeping server-masked values out of the browser. */
export function MapEntriesEditor({
  form, listField, replaceField, removeField, namePlaceholder, valuePlaceholder,
  preserveValuePlaceholder, removeLabel, addLabel, clearLabel, invalidMessage,
  validateName, validateValue = () => true, valueSecret = true, maxEntries = 128,
}: Props) {
  function queueRemoval(name: string) {
    if (!removeField || !name) return;
    const existing = form.getFieldValue(removeField);
    const values = Array.isArray(existing) ? existing.filter((value: unknown): value is string => typeof value === 'string') : [];
    if (!values.some(value => value.toLowerCase() === name.toLowerCase())) {
      form.setFieldValue(removeField, [...values, name]);
    }
  }

  return <Space orientation="vertical" size="small" style={{ width: '100%' }}>
    <Form.List
      name={listField}
      rules={[{
        validator: async (_, rows: MapEntryFormValue[] | undefined) => {
          const names = (rows ?? []).map(row => row.name?.trim().toLowerCase()).filter(Boolean);
          if (new Set(names).size !== names.length) throw new Error(invalidMessage);
        },
      }]}
    >
      {(fields, { add, remove }, { errors }) => (
        <Space orientation="vertical" size="small" style={{ width: '100%' }}>
          {fields.map(({ key, name, ...restField }) => {
            const row = form.getFieldValue([listField, name]) as MapEntryFormValue | undefined;
            const originalName = row?.original_name;
            return <Space.Compact block key={key}>
              <Form.Item {...restField} name={[name, 'original_name']} hidden><Input /></Form.Item>
              <Form.Item
                {...restField}
                name={[name, 'name']}
                rules={[
                  { required: true, whitespace: true, message: invalidMessage },
                  {
                    validator: async (_, value) => {
                      const entryName = typeof value === 'string' ? value.trim() : '';
                      if (entryName && !validateName(entryName)) throw new Error(invalidMessage);
                    },
                  },
                ]}
                style={{ width: '38%', marginBottom: 0 }}
              >
                <Input placeholder={namePlaceholder} />
              </Form.Item>
              <Form.Item
                {...restField}
                name={[name, 'value']}
                rules={[{
                  validator: async (_, value) => {
                    const entryName = form.getFieldValue([listField, name, 'name']);
                    const currentName = typeof entryName === 'string' ? entryName.trim() : '';
                    const original = form.getFieldValue([listField, name, 'original_name']);
                    const unchanged = typeof original === 'string' && currentName.toLowerCase() === original.toLowerCase();
                    if ((!unchanged && (typeof value !== 'string' || !value))
                      || (typeof value === 'string' && value !== '' && !validateValue(currentName, value))) {
                      throw new Error(invalidMessage);
                    }
                  },
                }]}
                style={{ flex: 1, marginBottom: 0 }}
              >
                {valueSecret
                  ? <Input.Password autoComplete="new-password" placeholder={originalName ? preserveValuePlaceholder ?? valuePlaceholder : valuePlaceholder} />
                  : <Input autoComplete="off" placeholder={originalName ? preserveValuePlaceholder ?? valuePlaceholder : valuePlaceholder} />}
              </Form.Item>
              <Button htmlType="button" danger onClick={() => {
                if (originalName) queueRemoval(originalName);
                remove(name);
              }}>{removeLabel}</Button>
            </Space.Compact>;
          })}
          <Space wrap>
            <Button htmlType="button" disabled={fields.length >= maxEntries} onClick={() => {
              if (replaceField) form.setFieldValue(replaceField, true);
              add({ name: '', value: '' });
            }}>{addLabel}</Button>
            <Button htmlType="button" danger onClick={() => {
              const rows = form.getFieldValue(listField);
              if (Array.isArray(rows)) rows.forEach((row: MapEntryFormValue) => {
                if (row && typeof row.original_name === 'string') queueRemoval(row.original_name);
              });
              if (replaceField) form.setFieldValue(replaceField, true);
              form.setFieldValue(listField, []);
            }}>{clearLabel}</Button>
          </Space>
          <Form.ErrorList errors={errors} />
        </Space>
      )}
    </Form.List>
  </Space>;
}
