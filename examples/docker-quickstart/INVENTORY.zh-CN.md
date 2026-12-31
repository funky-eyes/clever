# 让 Agent 查库存，怎么验证它改不了库存？

[English](INVENTORY.md) · 简体中文

客服问“还剩多少本笔记本？”库存系统有两个接口，一个查数量，一个预订。即使工具列表里只有查询，Agent 如果知道预订工具的名字，还能直接调用吗？

## 用同一份凭据试两条路径

先按 [Docker 演示说明](README.zh-CN.md#启动) 启动 Clever。脚本默认下载已锁定的公开 JVM 发行包。预览 0.4.0 时，请使用 `--candidate` 并提供本地候选包及已核验的 SHA-256 校验值。

两种启动方式都使用本地模拟库存服务和临时工作负载凭据，无需模型账号。启动后一小时内，可以在另一个终端重复执行检查。

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

| 读者身份发出的请求 | 预期结果 |
| --- | --- |
| 在指定的虚拟服务上列出工具 | 仅有 `check_inventory` |
| 调用查询工具 | 库存 12，写入次数 0 |
| 在同一服务上直接按名称调用 `reserve_item` | JSON-RPC 返回 `-32602`，找不到该工具 |
| 换到根入口 `/mcp` 再尝试预订 | HTTP 403 |
| 再查一次库存 | 库存仍为 12，写入次数仍为 0 |

这两次拒绝各有作用。虚拟服务只发布查询工具，工作负载的服务范围又限制它直接调用根入口。最后还要看库存服务自己记录的写入次数，确认预订请求有没有到达业务端。

## 如何从已有 REST 接口得到这两个工具

[示例代码](inventory.py) 在 OpenAPI 中声明了 `GET /inventory` 和 `POST /inventory`。前者查询库存，后者累计写入次数并减少库存。两个操作都作为已启用的公开工具导入临时网关。有足够权限的管理员仍然可以预订。

创建虚拟服务 `inventory-reader` 时，只关联导入结果中 **GET 工具的 ID**。再为工作负载配置 `servers.use`、`tools.read`、`tools.execute` 和该虚拟服务的 ID，签发有效期一小时的凭据。管理员会话只用于初始化，读写验证使用同一个受限身份。

## 从宿主机使用 MCP Inspector

沿用[快速体验](README.zh-CN.md)中可信的本机 Docker 上下文，准备 [Inspector 2.19.0](https://github.com/modelcontextprotocol/inspector/releases/tag/2.19.0) 支持的 Node.js。下方命令在子 Shell 中把含有临时令牌的配置复制到私有文件，退出时删除。请勿打印、分享或提交这个文件。演示使用 MCP `2026-07-28`，请选择 `modern`。

```sh
(
  set -eu
  umask 077
  cfg=$(mktemp)
  trap 'rm -f "$cfg"' EXIT
  docker exec clever-local-demo cat /tmp/clever-local-demo/inventory.json > "$cfg"
  export MCP_INSPECTOR_SECRET_STORE=memory
  inspect_inventory() {
    npx --yes @modelcontextprotocol/inspector@2.19.0 --cli \
      --config "$cfg" --server inventory --protocol-era modern "$@"
  }
  inspect_inventory --method tools/list
  inspect_inventory --method tools/call --tool-name check_inventory
)
```

在 `structuredContent` 中应看到 `{"item":"notebook","available":12,"writes":0}`。Inspector 可能在客户端就拦下未列出的工具。因此，前面的 Python 脚本还会直接发送 JSON-RPC 请求，以确认网关自身的响应。

真实部署时，要分别检查工具可见性、凭据范围、虚拟服务关联和业务接口自身的授权。只读虚拟服务不会改变原 REST API 的权限。运行 `docker stop clever-local-demo` 结束体验，重新启动即可生成新凭据。
