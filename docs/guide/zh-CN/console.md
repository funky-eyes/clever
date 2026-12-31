# Clever 控制台图解

登录 `/console/` 后，「快速入门」会根据当前凭据能读取的页面显示入口。离开后，这个浏览器下次默认进入「MCP 服务」。随时可从侧栏重新打开引导。

截图使用真实控制台和虚构的浏览器演示数据。请换成自己的地址，写入权限由服务端逐次校验。界面支持简体中文和英文。[部署指南](README.md)

![快速入门](../images/start.png)

<a id="models"></a>

## 让模型请求在供应商之间切换

1. 打开「LLM 网关」。平台管理员在「平台目录 → 供应商」选择适配器，填写基础地址和上游密钥。配置团队时，切到「团队访问」并先选团队。没有自建供应商时，可使用平台已授权的模型。

![平台供应商](../images/llm.png)

2. 在「模型别名」中把 `support-chat` 映射到主供应商的 `atlas-chat`。客户端只传别名，上游模型 ID 保留在网关配置里。

![团队模型别名](../images/llm-models.png)

3. 打开 `support-chat` 的「路由策略」，选择「顺序故障切换」，增加备用供应商和模型 `atlas-chat-dr`，最多切换一次，将 429 加入可重试状态。主供应商限流且请求满足重试条件时，网关可以切换。平台托管的别名在平台目录中修改。

![顺序切换与重试条件](../images/llm-routing.png)

4. 示例中的 `code-review` 是已启用的团队 Responses 别名，点击「客户端接入」可生成 Codex 命令。Anthropic 适配器的 Chat 别名可生成 Claude Code 命令。先确认命令中的网关地址，再到「调用方令牌」授权所需别名并安全保存仅显示一次的令牌。执行命令后按提示输入该令牌。

![Codex 客户端接入](../images/llm-client.png)

![限定模型的调用方令牌](../images/llm-callers.png)

<a id="budget"></a>

## 核对配额、预算与用量

在「配额」选 `support-chat`，示例每分钟限 120 个请求和 60,000 个 Token。在「费用与预算」核对团队、币种、周期、时区和模型单价。示例每日预算 100 美元，预计已花 31.20 美元，进行中请求预留 0.80 美元，剩余 68.00 美元。

![模型限额](../images/llm-quotas.png)

![团队费用与预算](../images/llm-budget.png)

用已获 `support-chat` 授权的令牌运行 [Python 示例](README.md#llm-start)。在「用量」对比请求数与上游尝试数。将脚本打印的第一次请求的 `x-clever-request-id` 粘贴到「路由解释」中查询。图中第一次尝试被限流，第二次由 `provider-backup` 成功处理。一次客户端请求产生了两次上游尝试。

![请求、尝试和 Token 统计](../images/llm-usage.png)

![按请求查询选路过程](../images/llm-explain.png)

<a id="mcp"></a>

## 注册上游 MCP 服务

1. 在「MCP 服务」选择「注册 MCP 服务」，输入名称及上游的 MCP 端点，例如图中的 `https://weather.example.com/mcp`。该地址仅用于演示，请替换为实际服务地址。
2. 选择 Streamable HTTP、运行模式和可见范围。Catalog 模式可发现并保存上游工具、资源与提示词。Direct Proxy 直接代理上游能力，创建后不能切换模式。选择团队范围时填写实际团队 ID。
3. 按上游要求选择认证方式并填写凭据或请求头。不要把真实密钥写入截图或文档。保存后回到列表。Catalog 服务可点击「发现」刷新能力，随后到「工具、资源与提示词」确认发现结果。

![已注册的服务](../images/gateways.png)

![注册 Example Weather](../images/gateway-register.png)

在 `Example Weather` 行点击「发现」，进入「工具、资源与提示词」，找到 `city_forecast`。如果没有看到它，先检查上游地址、认证与可见范围。

![发现 city_forecast 工具](../images/discovery.png)

## 创建 MCP 虚拟服务

1. 先注册并发现上游 MCP 服务，或者创建本地工具。进入「MCP 虚拟服务」，选择「创建 MCP 虚拟服务」。
2. 输入名称、描述、标签和可见范围。如果选择团队范围，填写团队 ID。启用服务。
3. 在「选择 MCP 服务或本地条目」选来源，再分别选择需要暴露的工具、资源和提示词。也可选择有权限使用的 A2A 智能体和 gRPC 服务。示例中选择 `Example Weather` 和 `city_forecast`。
4. 保存后在列表确认服务已启用。后续使用关联管理逐项添加或移除能力。列表只展示当前用户有权查看的关联。客户端连接该服务对应的 `/servers/{id}/mcp` 端点，并使用具备相应权限和范围的凭据。可用工具还受当前用户、团队及服务权限限制。

![虚拟服务列表](../images/servers.png)

![只选择城市天气工具](../images/server-create.png)

为 **Support Demo** 准备只允许访问该服务的凭据，授予 `servers.use`、`tools.read` 和 `tools.execute`。向虚拟服务端点发送 `tools/list`，确认只返回 `city_forecast`，再使用 `tools/call` 核对返回结果。避免用管理员凭据验证限权效果。

<a id="openapi"></a>

## 把一个 REST 操作转成工具

在「工具、资源与提示词 → 工具」选择「导入 OpenAPI」。粘贴 JSON，填写基础地址，点击「预览」。图中 `GET /stock` 会创建 `lookupStock`。预览不会保存，核对操作和警告后再导入。只把查询操作关联到虚拟服务，随后验证返回结果。

![预览库存工具](../images/openapi-preview.png)

## 其他菜单操作

### 概览

查看实例健康响应与 Prometheus 指标，另行确认数据库就绪状态。

![概览](../images/overview.png)

### A2A 智能体

调用前检查端点、协议版本和认证方式。

![A2A 智能体](../images/a2a.png)

### gRPC 服务

配置目标和 TLS，再发现可用的一元方法。

![gRPC 服务](../images/grpc.png)

### 工具

检查工具的输入结构和来源。在这里编辑本地条目，上游条目需在源服务修改。

![工具](../images/catalog.png)

### 资源

共享前确认 Support Handbook 的 URI。

![资源](../images/catalog-resources.png)

### 提示词

使用前检查 `summarize_ticket` 的参数。

![提示词](../images/catalog-prompts.png)

### MCP 目录

按分类或提供方筛选，确认服务是否已注册。

![MCP 目录](../images/registry.png)

### API 令牌

通过交互式会话签发限定权限的令牌，安全保存只显示一次的值，撤销闲置令牌。

![API 令牌](../images/tokens.png)

### 工作负载身份

先限制团队和虚拟服务范围，再签发工作负载凭据。

![工作负载身份](../images/workloads.png)

### 根目录

根目录仅保存在当前进程，重启后清除。

![根目录](../images/roots.png)

### 插件治理

调整团队绑定前确认全局开关、钩子和执行模式。

![插件治理](../images/plugins.png)

### 导入与导出

保护导出文件，先预览冲突策略再导入。导入可能部分成功。

![导入与导出](../images/import-export.png)

### 修改密码

修改本地密码会撤销现有会话，请重新登录。

![修改密码](../images/password.png)

### 审计日志

按操作与结果筛选，核对用户、资源与时间。

![审计日志](../images/audit.png)

### 团队

分配角色前先打开目标团队，确认成员关系。

![团队](../images/identity.png)

### 用户

平台管理员可在此检查账号状态。仅有团队权限无法读取用户列表。

![用户](../images/identity-users.png)

### 我的会话

根据脱敏 ID 核对自己的会话，撤销当前会话会退出登录。

![我的会话](../images/sessions.png)
