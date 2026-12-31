# Clever console walkthrough

Open `/console/` and sign in. **Get started** shows the destinations your credential can read. After you leave it, the browser opens MCP Services on subsequent visits. Return from the sidebar at any time.

The English and Simplified Chinese interfaces below use fictional browser fixtures. Replace all example addresses. Your server checks access again on each operation. [Deployment guide](README.md)

![Get started](../images/start-en.png)

<a id="models"></a>

## Route a model request

1. Open **LLM gateway**. A platform administrator can add a provider in **Platform catalog → Providers**. Choose the adapter, enter its base URL and store the provider key. For a team, switch to **Team access** and choose the team first. Use a model granted by the administrator if the team has no local providers.

![Platform providers](../images/llm-en.png)

2. Under **Model aliases**, map `support-chat` to `atlas-chat` on Primary AI Provider. Clients use the alias. Keep the upstream model ID in the gateway.

![Team model aliases](../images/llm-models-en.png)

3. Open **Routing policy** for `support-chat`. Choose **Ordered failover**, add Backup AI Provider with `atlas-chat-dr`, allow one fallback and include HTTP 429. A rate-limited request eligible for retry can now use the backup. Platform-managed aliases must be edited in the platform catalog.

![Ordered fallback and retry conditions](../images/llm-routing-en.png)

4. For an enabled team Responses alias such as `code-review`, **Client setup** prepares a Codex command. For a Chat alias on an Anthropic adapter it prepares Claude Code. Check the origin before running any command. In **Caller tokens**, select the intended alias and securely save the one-time token. Supply that token to the client when prompted.

![Codex configuration](../images/llm-client-en.png)

![Scoped caller tokens](../images/llm-callers-en.png)

<a id="budget"></a>

## Check quotas, budget and usage

Choose `support-chat` in **Quotas**. This example allows 120 requests and 60,000 tokens per minute. Under **Spend & budgets**, check the team, currency, period, timezone and model prices. A daily USD 100 budget with USD 31.20 estimated and USD 0.80 held leaves USD 68.00.

![Model limits](../images/llm-quotas-en.png)

![Team spend and budget](../images/llm-budget-en.png)

Run the [Python example](README.md#llm-start) with the token authorized for `support-chat`. Compare requests and attempts under **Usage**. Paste the `x-clever-request-id` printed for the first request into **Explain routing**. Here the first attempt was rate-limited and the second succeeded through `provider-backup`. One client request produced two upstream attempts.

![Requests, attempts and tokens](../images/llm-usage-en.png)

![Trace the selected provider](../images/llm-explain-en.png)

<a id="mcp"></a>

## Register an upstream MCP service

1. Open **MCP Services**, select **Register MCP service**, and enter a name and the actual upstream MCP endpoint.
2. Select Streamable HTTP, the mode and visibility. Catalog mode discovers and stores upstream tools, resources and prompts. Direct Proxy forwards upstream capabilities. The mode cannot be changed after creation. For team visibility, supply the actual team ID.
3. Configure authentication and headers as required by the upstream. Never put real credentials in screenshots or documentation. Save, then use **Discover** for a Catalog service and inspect the discovered capabilities under **Tools, Resources & Prompts**.

![Registered endpoints](../images/gateways-en.png)

![Register Example Weather](../images/gateway-register-en.png)

Select **Discover** on `Example Weather`. Open the tools list and look for `city_forecast`. If it is missing, check the endpoint, upstream authorization and visibility before continuing.

![Discovered city_forecast tool](../images/discovery-en.png)

## Create an MCP virtual service

1. Register and discover an upstream service, or create a local tool. Open **MCP Virtual Services** and select **Create MCP virtual service**.
2. Enter the name, description, tags and visibility, supplying a team ID when required. Enable the service.
3. Select an MCP service or local source, then select the tools, resources and prompts to expose. Authorized A2A agents and gRPC services can also be selected. The example selects `Example Weather` and `city_forecast`.
4. Save and check that the service is enabled. Manage associations individually afterwards. The list only shows associations visible to the current user. Connect a client to `/servers/{id}/mcp` using a credential with the required permissions and scope. The caller's permissions still govern which capabilities it can use.

![Virtual services](../images/servers-en.png)

![Select the city forecast tool](../images/server-create-en.png)

Use a credential scoped to **Support Demo** with `servers.use`, `tools.read` and `tools.execute`. Send `tools/list` to its MCP endpoint and confirm only `city_forecast` appears. Call that tool with `tools/call` and check the upstream result. Use a new credential if the caller has broader grants.

<a id="openapi"></a>

## Turn one REST operation into a tool

In **Tools, Resources & Prompts → Tools**, choose **Import OpenAPI**. Paste JSON, set the base URL and select **Preview**. In this example, `GET /stock` would create `lookupStock`. Check the operation list and warnings before importing. Preview saves nothing. After import, associate only the read operation with the virtual service and verify its response.

![Dry run for lookupStock](../images/openapi-preview-en.png)

## Explore the other menus

### Overview

Check the instance health response and Prometheus metrics. Check database readiness separately.

![Overview](../images/overview-en.png)

### A2A agents

Review the endpoint, protocol version and authentication before invoking an agent.

![A2A agents](../images/a2a-en.png)

### gRPC services

Set the target and TLS options, then discover eligible unary methods.

![gRPC services](../images/grpc-en.png)

### Tools

Inspect the tool schema and source. Local entries can be edited here. Update discovered entries upstream.

![Tools](../images/catalog-en.png)

### Resources

Verify the URI of Support Handbook before sharing it.

![Resources](../images/catalog-resources-en.png)

### Prompts

Check the arguments of `summarize_ticket` before use.

![Prompts](../images/catalog-prompts-en.png)

### MCP catalog

Filter by category or provider and check whether the service is already registered.

![MCP catalog](../images/registry-en.png)

### API tokens

Use an interactive session to issue a scoped token. Save its value when shown and revoke unused tokens.

![API tokens](../images/tokens-en.png)

### Workload identities

Restrict the workload to its teams and virtual services before issuing a credential.

![Workload identities](../images/workloads-en.png)

### Roots

Roots are local to this process and disappear on restart.

![Roots](../images/roots-en.png)

### Plugins

Check global enablement, hook and enforcement mode before changing team bindings.

![Plugins](../images/plugins-en.png)

### Import and export

Protect exported files. Preview the conflict policy before applying an import, which may partially succeed.

![Import and export](../images/import-export-en.png)

### Change password

Changing a local password revokes existing sessions. Sign in again afterwards.

![Change password](../images/password-en.png)

### Audit trail

Filter by action and outcome, then verify the user, resource and time.

![Audit trail](../images/audit-en.png)

### Teams

Open the intended team and check its membership before assigning roles.

![Teams](../images/identity-en.png)

### Users

The platform administrator can review account status here. Team access alone does not provide this list.

![Users](../images/identity-users-en.png)

### My sessions

Review your masked session IDs. Revoking the current session signs you out.

![My sessions](../images/sessions-en.png)
