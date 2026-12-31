# 在本机通过 Docker 体验 Clever

> **Clever 0.4.0 JVM** · 正式包上线并核对校验值后，启动脚本会切换到 0.4.0。切换前，默认演示使用脚本锁定的已发布构建。

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

运行 Clever **JVM** 包，使用临时内存数据库、自动生成的管理员密码和本地 MCP 测试服务。这是一次性演示：宿主机不需要安装 Java，也不需要外部数据库或模型服务商账号。

## 前提条件

- 本机通过 Unix 套接字连接的 Docker 上下文，Docker Engine **28 或更新版本**。准备 POSIX shell 和 `sha256sum` 或 `shasum`。
- 已检出本仓库，有网络连接，宿主机 TCP 端口 6011 未被占用。两种启动方式都在本机构建镜像。
- `--candidate` 使用支持 gzip 的 `tar` 和 `awk` 读取本地候选包内的清单。默认启动方式使用 `curl` 下载已锁定的公开发行包。下方的端口检查也会用到 `curl`。
- 可选：宿主机安装 Python 3，用于下方的自动检查。脚本只使用标准库。

Docker 28 以前的版本可能让同一网络段上的其他主机访问发布到本机回环地址的端口。启动脚本拒绝旧版本和远程 Docker 上下文。参见 [Docker 端口发布说明](https://docs.docker.com/engine/network/port-publishing/)。

## 启动

在 Linux x86-64 上试用已复核的 **0.4.0 JVM 候选包** 时，从可信的候选审查记录取得压缩包的 SHA-256，赋给 `REVIEWED_SHA256`。在仓库根目录运行下方命令。脚本先校验本地文件和包内清单，再构建 `clever-local-demo:0.4.0`。两种启动方式选其一。

```sh
./examples/docker-quickstart/run.sh --candidate ./clever-0.4.0-jvm-linux-amd64.tar.gz "$REVIEWED_SHA256"
```

如需运行脚本锁定的公开构建，使用下方命令。

```sh
./examples/docker-quickstart/run.sh
```

默认启动时，脚本校验下载包的 SHA-256，构建本地镜像 `clever-local-demo:published`，然后在前台启动。首次构建可能需要一些时间；看到 `Clever local demo ready` 后再继续。命令**仅在 Docker 宿主机发布 `127.0.0.1:6011`**。Clever 在容器接口上监听，以便 Docker 转发端口。能访问 Docker 守护进程或容器网络的其他进程仍能访问容器。仅在可信的本机使用，不要在共享主机或生产环境运行。

## 用 Agent 身份查询库存

看到就绪提示后，在第二个终端执行下面的命令。演示会导入两个 REST 操作，为 Agent 签发一小时有效的工作负载凭据。凭据仅能访问一个虚拟 MCP 服务，该服务只发布查询工具。

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

```text
Reader tools/list: check_inventory
check_inventory: {"item": "notebook", "available": 12, "writes": 0}
reserve_item: excluded (-32602) | root /mcp: HTTP 403 | inventory writes: 0
```

脚本在两次拒绝请求前后分别查询库存，本地服务记录实际写入次数。限制仅针对这个工作负载，管理员仍可通过根入口预订。重启演示可更新凭据。[用 MCP Inspector 复现](INVENTORY.zh-CN.md)。

## 检查发布端口并登录

在第二个终端运行：

```sh
curl -fsS http://127.0.0.1:6011/health
docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password
```

打开[本机控制台](http://127.0.0.1:6011/console/)，用 `admin` 和命令显示的密码登录。每次启动容器都会生成密码，仅保存于容器内权限为 0600 的文件中，**不会写入容器日志**。Docker 管理员可以读取它；不要共享或在其他地方使用。

## 从宿主机发起一次 MCP 调用

保持演示运行，在第二个终端中，从 **Docker 宿主机**的仓库根目录运行以下命令，Docker 上下文须与启动演示时相同：

```sh
python3 examples/docker-quickstart/smoke.py
```

脚本通过 `docker exec` 读取临时密码，但不会输出密码。登录和 MCP 工具调用均由宿主机通过 `127.0.0.1:6011` 发出 HTTP 请求，而不是在容器内发出。工具结果应包含 `Hello from Clever!`。

如果宿主机没有 Python 3，或需要区分端口转发问题和网关问题，可以在**容器内**检查：

```sh
docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call
```

这个备用检查只验证容器内的网关和测试服务，不能证明宿主机 MCP 客户端能通过发布端口使用网关。

容器健康检查会等待 Clever 启动、测试上游注册，并成功完成首次带认证的 `tools/call`。该测试服务为模拟服务，不能证明与外部 MCP 服务端兼容。两个上游的示例见 [MCP 首次请求](../mcp-first-request/README.md)。

## 停止与生产部署

在第一个终端按 Ctrl-C，或运行 `docker stop clever-local-demo`。容器会因 `--rm` 自动删除，内存数据库、临时密码和凭据都会丢失。Docker 日志驱动可能保留转发的日志。本地构建的镜像仍会缓存。如需清理，候选版运行 `docker image rm clever-local-demo:0.4.0`，默认版运行 `docker image rm clever-local-demo:published`。

演示使用明文 HTTP、临时 H2 数据库、回环上游允许列表和非默认的预热设置。它忽略继承的 `CLEVER_*` 设置，避免意外使用生产配置。这不是生产镜像或部署指南。需要持久化存储、TLS 或运维配置时，请参阅[部署配置](../../docs/CONFIGURATION.md)和[发行包指南](../../distribution/README.md)。
