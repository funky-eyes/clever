export type BindingKind = 'tool' | 'agent';
export type BindingForm = { target: string; plugin_id: string; mode: string; priority: number; config: string; on_error?: string };
export function bindingRequest(kind: BindingKind, teamId: string, fields: BindingForm) {
  const team = teamId.trim();
  const target = fields.target.trim();
  if (!team || !target || !fields.plugin_id.trim()) throw new TypeError('Team, target and plugin are required');
  if (!Number.isInteger(fields.priority) || fields.priority < 1 || fields.priority > 1000) throw new TypeError('Invalid priority');
  if (!['enforce', 'permissive', 'disabled'].includes(fields.mode)) throw new TypeError('Invalid binding mode');
  const config: unknown = JSON.parse(fields.config);
  if (!config || typeof config !== 'object' || Array.isArray(config)) throw new TypeError('Config must be a JSON object');
  const policy = { plugin_id: fields.plugin_id, mode: fields.mode, priority: fields.priority, config };
  if (kind === 'tool') return {
    path: '/v1/tools/plugin_bindings',
    body: { teams: { [team]: { policies: [{ ...policy, tool_names: [target] }] } } },
  };
  return { path: '/v1/a2a-agents/plugin-bindings?team_id=' + encodeURIComponent(team),
    body: { ...policy, agent_name: target, on_error: fields.on_error || 'fail' } };
}
