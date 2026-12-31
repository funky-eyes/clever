// Documentation-only API fixtures. These never run in the shipped console.
const time = Date.parse('2026-12-01T06:00:00Z') / 1000;
export const requestId = 'f2327180-bc48-4ec8-a8b4-81fb596e4a04';
const totals = { currency: 'USD', estimated: '31.20', held: '0.80', uncertain: '0.00' };
const period = {
  period: 'day', timezone: 'UTC', daily_limit: '100.00', limit: '100.00',
  period_start_ms: Date.parse('2026-12-01T00:00:00Z'), resets_at_ms: Date.parse('2026-12-02T00:00:00Z'),
};
const providers = [
  { id: 'provider-primary', name: 'Primary AI Provider', adapter: 'openai', base_url: 'https://primary.example.com/v1' },
  { id: 'provider-backup', name: 'Backup AI Provider', adapter: 'openai', base_url: 'https://backup.example.com/v1' },
  { id: 'provider-labs', name: 'Research Lab', adapter: 'anthropic', base_url: 'https://lab.example.com' },
].map(row => ({ ...row, team_id: null, enabled: true, has_secret: true, version: 1 }));
const models = [
  { id: 'model-chat', name: 'support-chat', provider_id: 'provider-primary', provider_model: 'atlas-chat', capability: 'chat' },
  { id: 'model-code', name: 'code-review', provider_id: 'provider-primary', provider_model: 'atlas-code', capability: 'responses' },
  { id: 'model-help', name: 'research-assistant', provider_id: 'provider-labs', provider_model: 'example-research', capability: 'chat' },
].map(row => ({ ...row, team_id: null, enabled: true, version: 1 }));
const routing = {
  version: 1, strategy: 'failover', targets: [{ provider_id: 'provider-backup', provider_model: 'atlas-chat-dr' }],
  retry_policy: { max_fallbacks: 1, same_target_retries: 0, delay_ms: 0, max_retry_after_ms: 0, retryable_statuses: [429, 503] },
};
const explanation = {
  request_id: requestId, explanation: {
    alias: 'support-chat', reason: 'completed', status: 200, strategy: 'failover', selected_provider_id: 'provider-backup',
    attempts: [
      { attempt: 1, provider_id: 'provider-primary', provider_model: 'atlas-chat', reason: 'upstream_rate_limited',
        started_ms: time * 1000, duration_ns: 42000000 },
      { attempt: 2, provider_id: 'provider-backup', provider_model: 'atlas-chat-dr', reason: 'completed',
        started_ms: time * 1000 + 43, duration_ns: 365000000 },
    ],
  },
};
const teamPath = '/teams/team-platform/llm/';
const teamPage = rows => ({ items: rows.map(row => ({ ...row, team_id: 'team-platform' })), can_manage: true });

const gateway = (id, name, host) => ({id, name, url:`https://${host}.example.com/mcp`, transport:'STREAMABLEHTTP', auth_type:'open', enabled:true, gateway_mode:'catalog', oauth_configured:false, visibility:'public', team_id:null, add_headers:{}, remove_headers:[], version:1, tool_count:3, resource_count:1, prompt_count:1});
const entry = (id, name, extra={}) => ({id,name,gateway_id:'gw-weather',enabled:true,visibility:'public',version:1,...extra});
const teams = [{id:'team-platform',name:'Platform Engineering',description:'Shared MCP and AI infrastructure',member_count:4,created_at:time*1000,can_manage_members:true},{id:'team-data',name:'Data Science',description:'Analytics and reporting',member_count:3,created_at:time*1000,can_manage_members:true}];
const sessions = [{session_id:'demo-session-1234567890',issued_at:time,expires_at:time+86400,current:true}];
export function createFixtures() {
  return {
    '/gateways':[gateway('gw-weather','Weather MCP','weather'),gateway('gw-search','Knowledge Search','search'),gateway('gw-crm','Customer CRM','crm')],
    '/servers':[{id:'server-support',name:'Customer Support',description:'Curated tools for support assistants',icon:null,tags:['support','production'],enabled:true,visibility:'public',team_id:null,version:1,incarnation:'11111111-1111-4111-8111-111111111111',associated_tools:['tool-weather','tool-search'],associated_resources:['resource-guide'],associated_prompts:['prompt-summary'],associated_a2a_agents:['agent-research'],associated_grpc_services:['grpc-inventory']},{id:'server-analytics',name:'Analytics Workspace',description:'Data analysis and reports',icon:null,tags:['analytics'],enabled:true,visibility:'private',team_id:null,version:1,incarnation:'22222222-2222-4222-8222-222222222222',associated_tools:['tool-search'],associated_resources:[],associated_prompts:[],associated_a2a_agents:[],associated_grpc_services:[]}],
    '/tools':[entry('tool-weather','get_forecast',{description:'Get a weather forecast',inputSchema:{type:'object',properties:{city:{type:'string'}}}}),entry('tool-search','search_knowledge',{gateway_id:'gw-search',description:'Search the knowledge base',inputSchema:{type:'object',properties:{query:{type:'string'}}}}),entry('tool-orders','lookup_order',{gateway_id:'gw-crm',description:'Look up a customer order',inputSchema:{type:'object',properties:{order_id:{type:'string'}}}})],
    '/resources':[entry('resource-guide','Support Handbook',{uri:'https://docs.example.com/support',description:'Customer support reference'})],
    '/prompts':[entry('prompt-summary','summarize_ticket',{description:'Summarize a support ticket'})],
    '/a2a':[{id:'agent-research',name:'Research Assistant',endpoint_url:'https://research.example.com/a2a',agent_type:'jsonrpc',protocol_version:'0.3.0',description:'Research and summarize sources',passthrough_headers:['X-Request-ID'],auth_type:'none',auth_configured:false,tags:['research'],timeout_ms:30000,enabled:true,visibility:'public',team_id:null,version:1}],
    '/grpc':[{id:'grpc-inventory',name:'Inventory Service',target:'inventory.example.com:443',description:'Product availability',reflection_enabled:true,tls_enabled:true,tls_cert_path:null,tls_key_path:null,grpc_metadata_configured:false,grpc_metadata_names:[],tags:['inventory'],timeout_ms:30000,max_message_bytes:4194304,enabled:true,visibility:'public',team_id:null,reachable:true,service_count:2,method_count:5,version:1}],
    '/tokens':{tokens:[{id:'token-demo',name:'support-client',subject:'demo-admin',permissions:['servers.use','tools.read','tools.execute'],teams:['team-platform'],expires_at:time+31536000,is_active:true,is_revoked:false},
      { id: 'token-llm', name: 'support-bot', subject: 'demo-admin', permissions: ['llm.invoke'],
        teams: ['team-platform'], expires_at: time + 86400 * 30, is_active: true, is_revoked: false }]},
    '/workloads':[{id:'workload-support',name:'Support Assistant',kind:'agent',permissions:['servers.use','tools.read','tools.execute'],all_teams:false,teams:['team-platform'],all_servers:false,servers:['server-support'],enabled:true,version:1}],
    '/roots':[{uri:'file:///workspace/knowledge',name:'Knowledge base'},{uri:'file:///workspace/reports',name:'Reports'}],
    '/audit':{items:[{id:'audit-1',timestamp:time*1000,action:'create',resource_type:'gateway',resource_id:'gw-weather',resource_name:'Weather MCP',user_id:'user-admin',user_email:'admin@example.com',team_id:'team-platform',request_path:'/gateways',request_method:'POST',success:true,requires_review:false},{id:'audit-2',timestamp:(time-400)*1000,action:'execute',resource_type:'tool',resource_id:'tool-search',resource_name:'search_knowledge',user_id:'user-admin',success:true,requires_review:false}]},
    '/users':{users:[{id:'user-admin',username:'demo-admin',email:'admin@example.com',display_name:'Demo Administrator',enabled:true,is_admin:true,created_at:time*1000},{id:'user-lee',username:'lee',email:'lee@example.com',display_name:'Lee Chen',enabled:true,is_admin:false,created_at:time*1000}],total:2},
    '/teams':{teams,total:teams.length},'/auth/sessions':{sessions,count:sessions.length},
    '/health':{status:'healthy',name:'Clever',protocol:'MCP'},
    '/metrics':'jvm_memory_used_bytes{area="heap"} 734003200\nhikaricp_connections_active 3\nhikaricp_connections_pending 0\nclever_mcp_requests_total 14280\n',
    '/v1/plugins':{plugins_globally_enabled:true,plugins:[{name:'tool-rate-limit',mode:'enforce',status:'enabled',hooks:['TOOL_PRE_INVOKE'],description:'Limit requests to selected tools'},{name:'audit-logger',mode:'permissive',status:'enabled',hooks:['TOOL_POST_INVOKE'],description:'Record tool activity'}]},
    '/v1/catalog':{servers:[{id:'catalog-weather',name:'Weather MCP',url:'https://weather.example.com/mcp',tags:['weather'],description:'Forecasts and current conditions',category:'Data',provider:'Example',auth_type:'open',transport:'STREAMABLEHTTP',is_registered:true,requires_oauth_config:false,is_available:true},{id:'catalog-search',name:'Knowledge Search',url:'https://search.example.com/mcp',tags:['search'],description:'Search your knowledge base',category:'Productivity',provider:'Example',auth_type:'open',transport:'STREAMABLEHTTP',is_registered:false,requires_oauth_config:false,is_available:true}],total:2,categories:['Data','Productivity'],auth_types:['open'],providers:['Example'],all_tags:['weather','search']},
    '/llm/providers': { items: providers, can_manage: true },
    '/llm/models': { items: models, can_manage: true },
    '/llm/models/model-chat/fallbacks': routing,
    [teamPath + 'providers']: teamPage(providers),
    [teamPath + 'models']: teamPage(models),
    [teamPath + 'models/model-chat/fallbacks']: routing,
    [teamPath + 'usage/explain']: explanation,
    [teamPath + 'usage']: {
      requests: 12480, attempts: 12512, first_content_events: 12398, audio_duration_ms: 0,
      usage_states: { pending: 0, provider_reported: 12470, estimated: 8, incomplete: 2, unavailable: 32 },
      outcomes: { success: 12478, client_closed: 0, timeout: 2, upstream_error: 32, shutdown: 0 },
      tokens: { input: 2600000, output: 520000, total: 3120000, cached: 840000, cache_creation: 0 },
      estimated_tokens: { attempts: 8, input: 1400, output: 640, total: 2040 },
    },
    [teamPath + 'spend']: { estimated_spend: [totals] },
    [teamPath + 'budget']: { ...totals, ...period, version: 1, remaining: '68.00', overrun: '0.00' },
    [teamPath + 'budget-alerts']: { items: [
      { ...period, id: 'alert-1', scope: 'provider', subject_id: 'provider-primary', threshold_pct: 25,
        currency: 'USD', charged: '25.40', created_at_ms: time * 1000, status: 'delivered', attempts: 1, next_attempt_at_ms: 0 },
    ] },
    [teamPath + 'conditional-budgets']: { items: [
      { ...period, ...totals, id: '44fba62a-5f4c-4122-938a-104daada72f8', version: 1, match: { model_id: 'model-chat' },
        limit: '50.00', estimated: '18.50', held: '0.50', remaining: '31.00', overrun: '0.00' },
    ] },
    [teamPath + 'quota-policies']: { items: [
      { id: 'policy-support', name: 'Support traffic', enabled: true, version: 1, match: { model_id: 'model-chat' },
        group_by: 'caller', window: 'minute', max_requests: 60, schedules: [] },
    ] },
    [teamPath + 'quotas/models/model-chat']: { version: 1, rpm: 120, concurrency: 8, tpm: 60000, daily_tokens: 5000000 },
  };
}
