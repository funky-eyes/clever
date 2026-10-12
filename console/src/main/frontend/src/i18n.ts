/** Strongly typed interface strings. Do not put authentication tokens in locale storage. */
export const translations = {
  'en-US': {
    language: "Language",
    subtitle: "Stateless data plane",
    pageTitle: "Gateway control plane",
    pageDescription: "Netty 4.2 · io_uring/epoll/NIO · HTTP/1.1/2/3 · virtual-thread execution",
    loginTitle: "Interactive management session",
    username: "Username / email",
    usernameRequired: "Enter your username.",
    password: "Password",
    passwordRequired: "Enter your password.",
    signIn: "Sign in",
    credentialsHint: "Or use an existing session, API or bootstrap bearer credential.",
    tokenAria: "Session / API / bootstrap bearer",
    tokenPlaceholder: "Bearer token value",
    loadRegistry: "Load registry",
    clearCredentials: "Clear credentials",
    registryTitle: "Registered MCP gateways",
    refreshView: "Refresh view",
    emptyRegistry: "No registry data loaded.",
    addBackend: "Add MCP backend",
    name: "Name",
    nameRequired: "Enter a gateway name.",
    endpoint: "MCP endpoint",
    endpointRequired: "Enter an MCP endpoint.",
    endpointInvalid: "Enter a valid URL.",
    visibility: "Visibility",
    public: "Public",
    private: "Private",
    team: "Team",
    teamId: "Team ID",
    teamIdRequired: "Team ID is required.",
    teamIdentifier: "Team identifier",
    registerDiscover: "Register + discover",
    gateway: "Gateway",
    tools: "Tools",
    prompts: "Prompts",
    resources: "Resources",
    actions: "Actions",
    discover: "Discover",
    delete: "Delete",
    deleteGateway: "Delete gateway?",
    deleteGatewayDescription: "Remove this registered MCP gateway?",
    cancel: "Cancel",
    authRequired: "Authenticate or enter a bearer credential first.",
    authIntro: "Authenticate to manage MCP gateways. Credentials remain in page memory only.",
    registryRefreshed: "Registry refreshed from Clever.",
    loginFailed: "Login failed",
    sessionEstablished: "Interactive session established. Authorization is re-resolved from JDBC per request.",
    gatewayRegistered: "Gateway registered and its MCP snapshot discovered.",
    operationCompleted: "Operation completed.",
    credentialsCleared: "Credentials cleared from this page.",
    footer: "Clever · MCP control plane",
  },
  'zh-CN': {
    language: "语言",
    subtitle: "无状态数据平面",
    pageTitle: "网关控制平面",
    pageDescription: "Netty 4.2 · io_uring/epoll/NIO · HTTP/1.1/2/3 · 虚拟线程执行",
    loginTitle: "交互式管理会话",
    username: "用户名 / 邮箱",
    usernameRequired: "请输入用户名。",
    password: "密码",
    passwordRequired: "请输入密码。",
    signIn: "登录",
    credentialsHint: "也可以使用已有会话、API 或初始化 Bearer 凭证。",
    tokenAria: "会话 / API / 初始化 Bearer 凭证",
    tokenPlaceholder: "Bearer Token",
    loadRegistry: "加载注册列表",
    clearCredentials: "清除凭证",
    registryTitle: "已注册的 MCP 网关",
    refreshView: "刷新视图",
    emptyRegistry: "尚未加载注册数据。",
    addBackend: "添加 MCP 后端",
    name: "名称",
    nameRequired: "请输入网关名称。",
    endpoint: "MCP 端点",
    endpointRequired: "请输入 MCP 端点地址。",
    endpointInvalid: "请输入有效的 URL。",
    visibility: "可见范围",
    public: "公开",
    private: "私有",
    team: "团队",
    teamId: "团队 ID",
    teamIdRequired: "请输入团队 ID。",
    teamIdentifier: "团队标识",
    registerDiscover: "注册并发现",
    gateway: "网关",
    tools: "工具",
    prompts: "提示词",
    resources: "资源",
    actions: "操作",
    discover: "发现",
    delete: "删除",
    deleteGateway: "删除网关？",
    deleteGatewayDescription: "确定移除此 MCP 网关注册信息吗？",
    cancel: "取消",
    authRequired: "请先登录或输入 Bearer 凭证。",
    authIntro: "请先完成身份验证以管理 MCP 网关。凭证仅保留在当前页面内存中。",
    registryRefreshed: "已从 Clever 刷新网关注册列表。",
    loginFailed: "登录失败",
    sessionEstablished: "交互式会话已建立。每次请求都会从 JDBC 重新解析授权。",
    gatewayRegistered: "网关已注册并完成 MCP 快照发现。",
    operationCompleted: "操作已完成。",
    credentialsCleared: "已从当前页面清除凭证。",
    footer: "Clever · MCP 控制平面",
  }
} as const;

export type ConsoleLocale = keyof typeof translations;
export type MessageKey = keyof typeof translations['en-US'];

/** Compile-time proof that both locales cover every interface message. */
const _complete: Record<ConsoleLocale, Record<MessageKey, string>> = translations;

export function translate(locale: ConsoleLocale, key: MessageKey): string {
  return _complete[locale][key];
}

/** Respect explicit preference, then the browser's first supported language. */
export function resolveLocale(stored: string | null, browserLanguages: readonly string[]): ConsoleLocale {
  if (stored === 'en-US' || stored === 'zh-CN') return stored;
  for (const language of browserLanguages) {
    if (/^zh(?:-|$)/i.test(language)) return 'zh-CN';
    if (/^en(?:-|$)/i.test(language)) return 'en-US';
  }
  return 'en-US';
}
