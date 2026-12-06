# Illustrated console guide

These screenshots use fictional data in a local browser test. Replace example endpoints with your own; visible controls and records depend on server authorization. The images show the Simplified Chinese locale; the console also supports English. See the [complete menu gallery](../zh-CN/console.md#菜单速览).

## Register an upstream MCP service

![MCP service list](../images/gateways.png)

1. Open **MCP Services**, select **Register MCP service**, and enter a name and the actual upstream MCP endpoint.
2. Select Streamable HTTP, the mode and visibility. Catalog mode discovers and stores upstream tools, resources and prompts; Direct Proxy forwards upstream capabilities. The mode cannot be changed after creation. For team visibility, supply the actual team ID.
3. Configure authentication and headers as required by the upstream; never put real credentials in screenshots or documentation. Save, then use **Discover** for a Catalog service and inspect the discovered capabilities under **Tools, Resources & Prompts**.

![Register an MCP service](../images/gateway-register.png)

## Create an MCP virtual service

![Virtual services](../images/servers.png)

1. Register and discover an upstream service, or create a local tool. Open **MCP Virtual Services** and select **Create MCP virtual service**.
2. Enter the name, description, tags and visibility, supplying a team ID when required. Enable the service.
3. Select an MCP service or local source, then select the tools, resources and prompts to expose. Authorized A2A agents and gRPC services can also be selected. The example selects `Weather MCP` and `get_forecast`.
4. Save and check that the service is enabled. Manage associations individually afterwards; the list only shows associations visible to the current user. Connect a client to `/servers/{id}/mcp` using a credential with the required permissions and scope. The caller's permissions still govern which capabilities it can use.

![Create a virtual service](../images/server-create.png)
