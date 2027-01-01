# Clever 部署与使用指南

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever 是可自托管的 AI 网关，统一接入模型、MCP 服务与智能体。0.4.0 面向 Java 25 JVM，Native Image 单独发布。

## 完成第一次调用

1. [接入模型，查明这次请求最终由哪个供应商处理](console.md#models)
2. [注册 MCP 服务，确认客户端只能看到所选工具](console.md#mcp)
3. [预览 OpenAPI 操作，调用只读工具](console.md#openapi)

[控制台图解](console.md) · [升级到 0.4.0](../../releases/0.4.0.md)

> **0.4.0 默认使用 `memory` 记账，只能有一个网关接收 LLM 流量。多活共享预算时，请在每个实例设置 `CLEVER_LLM_ACCOUNTING_MODE=database`。启动前移除旧的 `local` 配置。**

## 配置文件

将 `conf/clever.properties.example` 复制为 `conf/clever.properties`，配置 `clever.jwt.secret`、`clever.bootstrap.admin.username` 和 `clever.bootstrap.admin.password` 等值。直接运行 JAR 时可在工作目录使用 `clever.properties`；`CLEVER_CONFIG_FILE` 可指定其他文件。`CLEVER_JWT_SECRET` 等环境变量优先于对应文件配置，其次使用内置默认值。包含密钥的文件应设置适当权限。原有 `conf/clever.env` 仍受支持。

初始化管理员密码仅在账号首次创建时使用；修改配置不会重置数据库中已有账号的密码。持有有效交互式会话时，可通过 `POST /users/me/change-password` 修改密码，现有会话会被撤销。修改启动配置后需要重启。

## 选择发行包

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.4.0-jvm.tar.gz` | 需要兼容的 Java 25 运行时（构建验证采用 GraalVM JDK 25）；安装包不捆绑 JDK。 |
| AOT | `clever-<version>-aot-linux-amd64.tar.gz` | 以 Linux amd64 原生可执行文件运行，无需 Java，但仍要求兼容的系统库并完成独立 Native Image 发行验收。 |

从 `main` 源码构建的 JVM 安装包名为 `clever-<version>-jvm-worktree.tar.gz`。使用 `main` 的打包工具构建已冻结的 JVM 候选时，包名为 `clever-<version>-jvm.tar.gz`。[源码打包](../../../distribution/README.md#build-an-installation-archive-with-maven)

从 RC1 的下一版候选开始，Linux、macOS 和 Windows 共用一个 JVM 包。macOS 用 `shasum -a 256 -c jvm-checksums.sha256` 校验。Windows 请按 [PowerShell 安装步骤](../../../distribution/README.md#windows) 操作，用 `.\bin\clever.cmd run` 启动。两个入口都支持 `start`、`status`、`restart` 和 `stop`。

JVM 包内置 PostgreSQL 和供开发使用的 H2；使用 MySQL 时，需自行取得 Connector/J 并放入 `libs/`。Native 仅支持 PostgreSQL：未将 Connector/J 随原生程序分发，是因为其独立的再分发授权尚未确认；H2 则不在此 PostgreSQL-only 发行范围内。这是发行选择，并非 GraalVM 不支持。两种安装包的 PostgreSQL、安全默认值以及配置文件和环境变量优先级一致；直接运行 Native 可执行文件时需显式配置 PostgreSQL。

> 0.4.0 JVM 安装包包含 `lib/clever-core.jar`、`LICENSE` 和 `NOTICE`。Native Image 单独发布。

<a id="解压与启动"></a>

## 下载与解压

0.4.0 正式发布后，从 [GitHub Releases](https://github.com/funky-eyes/clever/releases) 的 0.4.0 条目下载以下四个文件，放入同一目录。发布前体验请使用同一次已验证的 0.4.0 候选构建产物。

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

```bash
sha256sum -c jvm-checksums.sha256
```

三项校验全部通过后，核对 `jvm-candidate.txt` 中的版本、提交和源码树，再解压安装包。

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
```

## 安全配置

全新安装时复制 properties 模板，限制新文件的权限。

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

在 `conf/clever.properties` 中设置以下键，并分别生成密钥和密码替换占位符。例如使用 `openssl rand -hex 32` 生成签名密钥，使用 `openssl rand -hex 16` 生成初始密码。

```properties
clever.auth.required=true
clever.jwt.secret=<generated-signing-secret>
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=<generated-admin-password>
```

安装包默认使用 PostgreSQL。正式部署时配置 `clever.db.url`、`clever.db.user`、`clever.db.password`、稳定的 `clever.encryption.key` 和 TLS。`CLEVER_DB_URL`、`CLEVER_AUTH_REQUIRED` 等环境变量优先于对应的文件设置。[可运行的本机 H2 示例](https://github.com/funky-eyes/clever/blob/cc23457c16d9882e23509302e129443018292ca7/README.zh-CN.md#配置并在本机运行)

## 启动并检查就绪状态

保存 `conf/clever.properties` 后，在 Linux 或 macOS 的解压目录执行以下命令，前台启动 Clever。

```sh
./bin/clever run
```

使用本机回环地址且未开启 TLS 时，在另一个终端检查服务是否已就绪。

```sh
curl -fsS http://127.0.0.1:6011/health
```

打开[管理控制台](http://127.0.0.1:6011/console/)，使用配置的管理员账号登录。若已开启 TLS，请使用配置的 HTTPS 主机和端口访问 `/health` 与 `/console/`。使用私有 CA 时，通过 curl 的 `--cacert` 参数指定其证书。

## 其他配置

### JVM / AOT 内存设置

可在服务环境或私有 `conf/clever.env` 中调整启动器参数。JVM 包默认使用 G1，线程栈为 512k，初始堆和最大堆均按 JVM 可用内存的 70% 设置，并考虑 JVM 识别到的容器内存上限。通过 `CLEVER_JVM_GC` 可选择 `G1`、`Parallel`、`Serial` 或 `ZGC`；`CLEVER_JVM_XMS`、`CLEVER_JVM_XMX` 和 `CLEVER_JVM_XSS` 分别设置 heap 初始值、上限和线程栈。AOT 包默认使用 Native Image Serial GC，最大堆比例为 75%，线程栈为 512k；可用 `CLEVER_AOT_MAX_HEAP_PERCENT=60` 调整比例，或用 `CLEVER_AOT_XMX=2g` 固定最大堆（固定值优先）。`CLEVER_AOT_XMS` 可选设置初始堆，`CLEVER_AOT_STACK_SIZE` 设置线程栈。前台 `run` 和后台 `start` / `restart` 使用相同设置。

### 上游 OAuth 凭据缓存

用户 OAuth access token 与动态注册客户端分别使用进程内缓存，重新读取存储的间隔默认均为 300 秒，可通过 `CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS` 和 `CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS` 调整；各自保留的条目默认上限为 10,000，可通过 `CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES` 和 `CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES` 调整。这是缓存容量，不是请求并发限制；活跃请求持有的条目可能暂时超过保留目标，请求结束后会后台回收。在已验证快照路由中，用户 token 冷缓存未命中会启动后台读取并返回 JSON-RPC 错误 `-32001`（HTTP 200），调用方须重试，且不会发送上游请求。确认发生可恢复的数据库连接故障时，可继续使用之前加载且实际尚未过期的 access token；解析、解密和认证失败会拒绝请求。管理操作和 legacy 路由中的动态客户端注册（DCR）、令牌刷新、刷新租约及交互式授权仍可能等待持久化存储。与 [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/user_oauth/mod.rs) 一致，存储故障时可能继续使用本地 access token；因此故障期间其他副本的撤销可能超过缓存间隔才生效，未知 token 过期时间时无法给出撤销上限。后台会清理明确已过期且空闲的访问令牌快照，进行中的请求可能暂时持有快照至结束。存储恢复后会再次检查，用户 OAuth 的 MCP 请求收到 HTTP 401 后，仅在符合条件时才会刷新凭据并最多重发一次；若自定义存储未提供可信的凭据 revision，则直接拒绝且不重放；不可重放的交互式续接仍只发送一次。已发送的请求无法撤回。应分别验证实际副本和数据库代理拓扑的时效。

在已验证的 MCP 快照路由上，用户 OAuth 凭据在发送前必须带有存储 revision。上游返回 401 后，本地封禁被拒绝的 revision，并在有界后台工作中刷新或条件删除。当前 Tool 调用仅在已经观察到通过当前配置和授权检查的后继凭据时最多重试一次；否则不等待存储，返回现有不可重试的 MCP 错误，后续请求可使用恢复后的凭据。如果存储持续不可用且大量不同 revision 被拒绝，拒绝元数据可能在内存中增长；存储恢复并确认凭据被替换或删除后会回收。Legacy 路径保留原有同步行为。

已验证快照路由遇到 OAuth 签发方不匹配时，立即返回需要授权（`-32004`），不会派发上游，并安排有界后台重读。失配的持久凭据会保留，避免误删使用相同 access token 的并发新授权；后续有效授权会覆盖它。其他副本通过各自的缓存刷新观察变化。

已验证快照路由中，包括通过发现获取客户端配置时，用户令牌进入刷新窗口后仍可用到实际到期，刷新在有界后台执行。令牌已过期时返回 `-32001` 且不派发上游，直到刷新完成。该副本一旦观察到 `invalid_grant`，即使数据库删除失败也会拒绝旧凭据，并在持久新授权出现后重新加载。观察到该错误之前，未过期令牌仍可能被派发；其他副本依各自观察执行。管理操作以及旧路由的 DCR、发现、401 处理和刷新仍可能等待存储。后台巡检会重试失败的条件删除并限制刷新频率；没有 refresh token 的凭据在到期前不会反复刷新。拒绝状态和待重试删除保存在内存中；删除成功前进程停止或重启可能丢失它们。 关闭时停止新的刷新和拒绝状态巡检任务，并最多等待这些工作线程 2 秒。凭据缓存读取使用独立线程；忽略中断的 JDBC 可能继续执行，迟到的刷新租约可能保留到 60 秒有效期结束。

`client_credentials` 使用每个副本独立的内存缓存，提前 60 秒停止使用令牌；未返回 `expires_in` 时默认一小时，返回的有效期最长按 30 天处理，60 秒以内的令牌不缓存。缓存不限制配置项数量；过期后立即停止复用，后台每 60 秒清理过期项。上游返回 401 时，该令牌失效供后续请求重新获取，当前 MCP 调用不自动重发；用户授权码流程的重发规则见上文；token-exchange 流程也可能在 401 后重新换取令牌并重发一次。token-exchange 令牌按副本缓存，提前 60 秒停止复用；有效期未指定时默认一小时，最长按 30 天处理。不再通过数据库租约在副本间共享；某副本的 401 不会使其他副本的缓存立即失效。后台每 60 秒清理过期的交换令牌。若使用用户 OAuth token 作为交换输入，该用户 token 的读取仍可能依赖持久化存储。

用户授权令牌绑定 Gateway 的上游地址和配置的 `oauth_config.token_url`。旧版未绑定的令牌以及地址变更后的不匹配令牌需要重新授权；存储中不保存这些地址的明文副本。未显式配置 token URL 时，此绑定无法单独发现同一 issuer 的动态发现结果变化。

OIDC 待处理邀请和首次建号仍走现有数据库路径。快照切换期间可能短暂返回 HTTP 503；若 Tool 处理已开始且结果无法确认，返回带 `retryable: false` 的 MCP 错误，客户端不要自动重发。

OIDC 签名密钥及发现地址默认缓存 600 秒，可用 `CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS` 调整。与 [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-proxy/src/jwt.rs) 一致，身份提供方不可用时会继续使用之前成功获取的密钥；因此故障期间已撤销的签名密钥可能仍被接受，直到成功刷新。没有已缓存密钥时认证失败；签名、issuer、audience 和 token 有效期仍会校验。

满足 MCP 快照条件时，已映射、已启用且没有匹配待处理邀请的 OIDC 用户可通过根路径或虚拟服务器使用 Tool 快照；身份和权限由同一份快照提供。首次创建用户、兑现邀请以及不支持的请求仍走数据库路径。快照时效依赖权威数据库读取，已发送的请求无法撤回；签名密钥过期或缺失时仍可能访问 IdP。

### 可选的 Direct Proxy 多轮交互

Direct Proxy 的 `tools/call` 应用 Tool 前置插件，并在转发前校验插件处理后的参数；完成结果和 Task 结果应用 Tool 后置插件。多轮交互令牌仍绑定客户端原始参数。

在满足快照条件时，根路径 Direct Proxy 的开放上游 `tools/list` 和 `tools/call` 使用内存快照；关闭按用户凭据覆盖时，静态 Bearer 和 API Key 上游也可使用快照。撤权和配置变更适用上述生产快照的正常有效期和故障续用规则。超过适用期限后拒绝请求。已发送的请求无法撤回。启用 Tasks 或 MRTR 后，符合条件的 `tools/list` 仍可使用快照；`tools/call`、任务和交互续传仍使用原有路径。OAuth `client_credentials`、`authorization_code` 以及使用 `inbound_user_jwt` 或 `user_oauth_token` 为主体的 `token-exchange` 上游符合条件。用户令牌适用上文独立的缓存及故障、撤销边界，用户令牌的缓存和故障规则独立于生产快照故障期限；Vault 凭据查询仍可能产生网络请求。 根路径符合条件的 `tools/list` 和 `tools/call` 使用同一 HTTP 插件策略快照，已验证且已映射的 OIDC 用户也适用。Tool 处理开始后若快照变化，返回关联请求 ID 且包含 `outcome: unknown`、`retryable: false` 的 MCP 错误，客户端不要自动重发。其他 Direct Proxy HTTP 路径仍可能同步读取数据库。符合条件的用户委托 API Token 遵循 MCP 授权配置。OIDC 首次建号和邀请兑现仍走既有数据库路径。

根路径 `/mcp` 的 Direct Proxy `input_required` **默认关闭**。仅在使用持久化 JDBC、已配置 `CLEVER_ENCRYPTION_KEY`，并显式设置 `CLEVER_DIRECT_PROXY_ENABLED=true` 与 `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true` 时启用。异步 Tasks 使用独立开关。上游续传状态在数据库中加密保存，客户端只能拿到有效期两分钟的一次性本地不透明令牌；每轮交互生成新令牌，并绑定原始 Tool 参数、身份、Gateway 版本及请求方法。令牌领取后如遇上游失败或 OAuth 401，**不会自动重试**，应重新发起 Tool 交互。上游未同时返回非空的 `requestState` 与 `inputRequests` 时拒绝续传。此功能不开放给 Virtual Server 或 AppBridge 路由。

## 管理控制台与登录

访问服务 HTTP(S) 地址下的 `/console/`。前端支持**简体中文和英文**切换。浏览器 `localStorage` 可用时会保存交互式登录的 Session JWT，以便刷新后保持登录；手动输入的 API 和 Workload 凭证仅保存在页面内存中。使用有效账户登录，或输入有权限范围的 Bearer Token。团队可见性和授权由服务端强制执行。

```text
https://your-clever-host.example/console/
```

<a id="llm-start"></a>

## LLM 网关快速上手

从 AISIX OSS 迁移前，请按供应商核对 [LLM 行为对照表](../../llm-aisix-matrix/README.md)与[后续变更](../../llm-aisix-matrix/evidence.md)。各网关副本独立限制每分钟请求数和并发数。数据库计量模式可共享每分钟和每日的令牌预留。

1. 本例启动一个网关。平台管理员登录 `/console/`，打开 **LLM 网关 → 平台目录**。
2. 在 **供应商** 中配置上游地址和密钥。在 **模型别名** 中创建 `support-chat`，选择供应商并填写上游模型 ID。如需团队隔离，可在 **管理团队授权** 中将模型授权给团队。修改已有密钥的上游地址时，需同时替换或清除密钥。
3. 在 **平台目录 → 调用方令牌** 中创建令牌，选择已授权的 `support-chat`，并把仅显示一次的令牌保存到密钥管理工具。模型列表为空时无法调用任何模型。轮换时先签发新令牌并切换客户端，再撤销旧令牌。 在 **已授权模型** 中可修改允许的模型、暂停或恢复同一个令牌。原令牌值仍可用于恢复后的调用，用量和配额继续按原调用方 ID 归集。
4. 在 **配额** 选择模型或输入调用方令牌 ID，填写正整数 RPM、并发、TPM 或 UTC 日 token 上限；留空会清除该项。通过 **用量** 按模型和调用方筛选。平台目录需要全局 `llm.manage`；团队读取需要该团队的 `llm.read`，修改需要 `llm.manage`。令牌管理要求有权限的管理会话。

安装 OpenAI Python SDK，将网关根地址写入 `CLEVER_BASE_URL`，调用方令牌写入 `CLEVER_CALLER_TOKEN`。

示例向 `support-chat` 发送两次 Chat 请求。脚本先打印第一次请求的 `x-clever-request-id`，再单独发起一次流式请求。

```python
import os
from openai import OpenAI

with OpenAI(base_url=os.environ["CLEVER_BASE_URL"].rstrip("/") + "/v1",
            api_key=os.environ["CLEVER_CALLER_TOKEN"], max_retries=0) as client:
    print([m.id for m in client.models.list().data])
    chat = {"model": "support-chat", "messages": [{"role": "user", "content": "Hello"}]}
    response = client.chat.completions.with_raw_response.create(**chat)
    print("x-clever-request-id", response.headers["x-clever-request-id"])
    print(response.parse().choices[0].message.content)
    with client.chat.completions.create(**chat, stream=True,
            stream_options={"include_usage": True}) as stream:
        for chunk in stream:
            if chunk.choices:
                print(chunk.choices[0].delta.content or "", end="")
            elif chunk.usage:
                print(chunk.usage.total_tokens)
```

## 注册 MCP 后端

完成身份验证后，可在控制台注册可访问的 MCP 后端，也可调用管理 API。后端可能还需要单独完成 OAuth 授权；发现和访问受到 RBAC、可见性、OAuth 以及出站网络策略的限制。

```bash
# Read a scoped token interactively to avoid shell command history exposure.
read -rs CLEVER_TOKEN
echo
curl --fail-with-body -H "Authorization: Bearer $CLEVER_TOKEN" \
  https://your-clever-host.example/gateways
curl --fail-with-body -X POST \
  -H "Authorization: Bearer $CLEVER_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"my-mcp","url":"https://mcp.example.com/mcp","transport":"streamable-http","enabled":true,"visibility":"private"}' \
  https://your-clever-host.example/gateways
unset CLEVER_TOKEN
```

## 智能体、虚拟服务器与 API 令牌

控制台可注册、配置认证并调用 A2A 智能体。创建 MCP 虚拟服务时可选择 MCP 服务及其 Tool、Resource、Prompt，也可选择本地条目、A2A 和 gRPC 关联。现有服务器仅展示调用者可见的关联。Tool/Resource/Prompt、A2A 和 gRPC 关联支持单项增删，需要 `is_admin=true` 的本地未缩减会话和共享标准 JDBC 存储工厂事务域的身份、会话、服务器及目标存储，并启用事务发件箱。停用或已不存在的目标不能在此操作；服务器包含不可见关联时，后端可能拒绝基本信息更新。这些操作仍受服务端权限和部署时启用的存储组件约束。

本地目录与上游目录使用各自的唯一索引，不能阻止两张表并发写入相同 ID；行锁仅覆盖已存在的目标记录。不要依赖这一机制保证跨目录 ID 唯一。

本地交互式会话可使用**修改密码**；成功后所有会话都会失效。部署启用邮件找回后，可从登录页申请重置。重置地址基址应配置为 `CLEVER_PASSWORD_RESET_URL_BASE=https://<主机>/console`；发送邮件需要配置 SMTP，接口响应不会暴露账号是否存在。

控制台还支持 gRPC 注册和反射（仅一元方法投影为 MCP Tool）、本地 Tools/Resources/Prompts、插件模式与团队绑定，以及启用时的本地 YAML MCP 目录。导入支持预览和冲突策略；预览不锁定状态，执行可能部分成功，导出文件可能包含敏感配置和加密秘密。

A2A 调用、Tool 执行或 OpenAPI 实际导入的响应丢失、中断或无法确认时，操作可能已经执行，也可能稍后完成；重试前应核对目标系统或导入结果，并按界面提示确认。OpenAPI 导入还要求成功刷新 Tool 列表后才能确认复核；预览不会写入。控制台仅在当前标签页的 `sessionStorage` 中保存布尔标记，不保存请求内容或凭证；存储不可用时，相应调用、执行或实际导入会被阻止。这不能保证跨标签页协调，也不提供后端幂等保证。

控制台删除 Gateway、A2A Agent 或虚拟服务器时会提交页面所见版本；版本过期时返回 HTTP 409，应刷新后重新确认。此版本保护仅在标准 JDBC 工厂事务域可用；自定义存储不提供此保护时会返回 HTTP 503，控制台不能执行该删除。旧 API 调用不传版本时仍保持兼容。A2A 直接调用由服务端生成 JSON-RPC 请求 ID，控制台无法核对响应 ID 是否匹配，显示响应不代表已验证其关联性。

A2A 请求中的数值按数值保留精度，不保证指数表示或尾随零的原始写法。控制台显示上游响应原文，不重新序列化。

旧的仅版本前置条件无法区分已删除记录与使用相同 ID、相同版本重建的记录，该情况已通过虚拟服务器管理路由复现。控制台现在使用虚拟服务器专用安全删除路由，同时提交记录的 incarnation 和版本。标记缺失、存储无法保障或副本不支持该路由时，安全删除不可用，控制台不会回退到旧路由。旧客户端和旧副本仍保留原行为，不能据此宣称混版写入安全。源码显示 Gateway 和 A2A 导入也可能出现同类情况，但这两项尚未运行验证。

配置导入的预览与执行使用不同 ID，不能用预览 ID 查询响应丢失的执行。若执行返回 `running`，请复制执行 ID 并查询状态；只有相同 ID、`dry_run=false` 且经验证的终态才能解除阻止。刷新后执行 ID 不保留，仅在当前标签页的会话存储中保留布尔警告；标记无法安全保存时禁止执行。中断或结果未知时，应独立核对实际配置，确认了解原请求仍可能完成，再重新预览和重试。存储可用时警告在同标签页刷新后保留，但不覆盖其他标签页或已关闭的会话，也不保证导入幂等。

控制台可管理工作负载身份及其范围受限的凭据。已有凭据使用工作负载当前的权限和范围，后续扩大范围也会扩大已有凭据的权限。新凭据只显示一次；若签发结果未知，请先检查凭据列表再决定是否重试。带版本检查的签发要求管理路由与凭据服务使用同一工作负载存储，并共享由标准 JDBC 存储工厂创建的权威事务域；存储不支持或不匹配时返回 HTTP 503。旧签发接口不携带预期版本时行为不变。概览分别采集健康接口和有权访问的指标，不提供系统日志或依赖就绪保证。

gRPC 管理中的 `timeout_ms` 和 `max_message_bytes` 必须是受支持范围内的整数，小数会被拒绝。创建时省略或传 null 使用默认值；更新时省略保留原值，显式 null 会被拒绝。 gRPC 更新中，若提供 `version`，它必须是可表示为 64 位有符号整数的非负 JSON 整数；省略时沿用现有行为。

**Roots** 保存在进程内存中，重启后清除且不在副本间共享。Roots 接口没有版本前置条件，修改或删除前请核对当前值。

**API 令牌**需要交互式管理会话。填写明确的权限和可选团队 ID；团队列表留空表示公开范围。新令牌只显示一次，仅保留在页面内存中，请关闭提示前复制。可在列表中撤销泄露或不再需要的令牌。

权限旁的问号说明权限名称并提供示例；授予的权限不能超过当前账号在所选范围内的权限。有效期输入正整数并选择分钟、小时、天或年（一年按 365 天计算），不设固定天数上限；过大而无法精确表示或超出服务端时间范围的值会被拒绝。

## 用户与团队管理

在 `/console/` 的**用户与团队**页面中，**用户**标签通过 `GET /users` 读取列表，只有平台管理员可以访问；创建用户使用 `POST /users` 并遵守服务端密码策略。前端创建的新用户**默认不授予平台管理员权限**。密码不写入浏览器存储，无论提交成功还是失败都会清除表单中的密码。

**团队**标签通过 `GET /teams` 展示服务端判定当前账号可见的团队。创建团队调用 `POST /teams`，需要服务端授予 `teams.create` 权限；没有权限时返回 403，前端不会绕过。点击**查看成员**可通过 `GET /teams/{id}/members` 查询可见团队的成员。仅当服务端返回 `can_manage_members=true` 时，页面才显示添加和移除入口；`POST /teams/{id}/members` 和 `DELETE /teams/{id}/members/{user}` 仍会对该团队执行 `teams.manage_members` 权限校验。页面仅允许分配 `viewer` 和 `developer`，不能在此授予管理员角色，敏感响应不写入浏览器存储。

团队成员新增接口仅返回本次请求涉及的用户记录。新增或移除成员时，若用户 ID 与他人的用户名或邮箱发生冲突，优先按照精确用户 ID 解析，以免误操作其他账号。团队列表、详情、成员以及待加入的外部成员查询都必须具有**目标团队本身**的 `teams.read` 权限；仅为团队成员或在另一团队拥有读取权限均不足以访问。

**OIDC 外部待加入成员：**在团队成员视图展开“待加入的 OIDC 外部成员”，调用 `GET /teams/{id}/external-members` 查看规则；具备服务端 `teams.manage_members` 权限后，可通过 `POST /teams/{id}/external-members` 添加、`DELETE /teams/{id}/external-members/{pending}` 移除。每条规则绑定可信的 HTTPS `issuer`，且必须二选一：精确区分大小写的 `sub` 或由 IdP 声明 `email_verified=true` 的邮箱。规则不会按邮箱自动关联已有本地用户。界面仅允许 `viewer`、`developer`。

**原子化团队角色变更：**在成员列表中可为普通 `viewer`、`developer` 成员点击“修改角色”。页面使用 `PUT /teams/{id}/members/{user}/role`，请求体必须同时包含 `expected_role` 和 `role`。与仅追加授权的旧版 `POST /teams/{id}/members` 不同，新接口在一个数据库事务内锁定成员、校验原角色、移除当前团队旧普通角色，并仅赋予一个目标角色。并发导致预期角色过期返回 HTTP 409；提升或修改 `team_admin` 必须走单独审查的流程。其他团队及全局角色保持不变。撤销权限会在后续 Session/API Token 请求中生效；受影响的委托型 API Token 可能需要重新签发。

**过期角色与权限撤销：**角色修改返回 HTTP 409 时，控制台关闭过期编辑窗口，重新读取团队成员和权限，要求管理员确认后再操作。返回 HTTP 403 时，当前团队弹窗的成员修改入口立即禁用；必须重新获取服务端权限后才能恢复。若团队已经不可见，会直接关闭对应弹窗。**管理员移交与兼容性：**`DELETE /teams/{id}/members/{user}` 在移除最后一名 `team_admin` 或最后一名启用的 `team_admin` 时返回 **HTTP 409**；已禁用的备用管理员不能保证团队仍有可用管理员。这是公开 HTTP API 的有意安全收紧；此前依赖移除唯一管理员的调用方需先完成移交。`POST /teams/{id}/admin-transfer` 的请求体必须包含 `from_user_id`、`to_user_id`，接任人必须是已有团队成员。仅允许离任管理员通过交互式 Session 自行移交，或者由交互式平台管理员代为移交；API Token 无权执行。事务会锁定团队和两名成员，先授予接任人 `team_admin`，再撤销离任者的管理员角色，保留离任者其他普通角色；如没有其他普通角色，则授予 `viewer`。并发过期、接任人被禁用或已经是管理员均返回 409，不产生部分更新。底层 Java `IdentityStore.removeTeamMember()` 为内部兼容仍保留原有语义，因此该保护适用于 HTTP 安全删除路径，而非直接数据库操作。

**GA 安全变更——管理员权限授予：**常规团队成员添加（`POST /teams/{id}/members`）、创建团队时的 `members` 列表，以及外部 OIDC 待加入成员登记（`POST /teams/{id}/external-members`）现在只接受 `viewer`、`developer`。显式传入 `team_admin` 或旧别名 `owner` 一律返回 **HTTP 403**，即使调用方是管理员 Session 或高权限 API Token；批量添加在写入前整体拒绝。创建新团队时，创建者仍按 `teams.create` 原有契约成为该新团队的初始管理员。为已有本地用户授予管理员角色，须由**交互式平台管理员**通过独立审计的 `POST /users/{id}/roles` 完成；API Token 不得授予 `platform_admin` 或 `team_admin`，也不能通过 `is_admin=true` 或特权 `role_assignments` 创建管理员。普通用户与普通团队角色的自动化操作保持可用。`admin-transfer` 仍要求离任管理员交互式自助移交或交互式平台管理员代办。**迁移说明：**历史数据中的 OIDC 待加入 `team_admin` 记录，在登录兑现和本地用户创建/成员写入前直接拒绝，包括已映射的 OIDC 用户。具备 `teams.manage_members` 权限的管理员应先删除历史待加入记录，改用 `viewer`/`developer` 完成身份登记，再由交互式平台管理员审核提权；系统不会静默降权或自动兑现管理员权限。Java 存储层的可信内部种子接口为兼容保留，不视为公开授权接口。

**禁用管理员恢复：**团队仍有启用的管理员时，可以清理已禁用的备用管理员。若只剩下已禁用管理员，交互式平台管理员可将角色移交给现有且启用的团队成员。上述 HTTP 保护不约束直接 SQL 状态修改或旧版 Java 内部移除接口。

### 身份与 API Token 安全

身份和 API Token 管理接口（含认证失败响应）会返回 `Cache-Control: no-store`、`Pragma: no-cache`，避免浏览器或代理缓存敏感信息。在这些管理接口上，用户委托签发的 API Token **每次鉴权** 都会通过 JDBC 重新校验账号是否启用、团队成员关系和角色权限。移除成员、撤销权限或禁用账号后，受影响的旧 Token 不会一直有效到 JWT 过期；运维时仍建议显式撤销并重新签发。历史 bootstrap 身份签发的 Token 仅在初始化管理凭证仍有配置时有效。Token 列表的 `is_active` 仅表示目录中的过期/撤销状态，不保证当前用户授权仍有效。

### 交互式会话管理

控制台“我的会话”通过 `GET /auth/sessions` 查询当前账号活跃会话。接口**仅接受交互式 Session JWT**，不接受 API Token 或初始化管理凭证。最多返回 100 条会话，时间字段为 Unix **秒**；`count` 是本次返回条数，不代表账号所有会话总数。使用 `DELETE /auth/sessions/{sessionId}` 撤销本账号单个会话，或使用 `POST /auth/logout-all` 退出该账号所有会话。撤销当前会话或退出所有设备后，控制台立即清除内存凭证和相应的已保存 Session JWT；会话 ID 以掩码显示，页面不展示原始 JWT 或完整 JTI。

**搜索团队：**`GET /teams?search_query=engineering` 仅在调用者已有权限查看的团队中搜索，按名称或描述进行不区分大小写的子串匹配，搜索词最多 500 字符。未提供或传入空白搜索词时返回原有列表；重复参数、控制字符及过长搜索词返回 HTTP 400。搜索不会泄露无权访问的团队。当前尚未支持上游团队 `slug`、游标和 `skip`/`limit` 分页契约，因此只是 ContextForge 团队搜索的**部分对齐**。

用户列表可由本地交互式会话追加普通全局 `platform_viewer` 角色。这是追加授权，不会替换已有角色；当前接口无法查看或撤销全局角色。最终授权由服务端执行。

## 审计日志

登录 `/console/` 后，打开**审计日志**页。该页面为只读操作，服务端必须授予 `audit.read` 权限；仅登录但缺少权限的用户会收到 HTTP 403。支持按用户 ID、操作类型与成功/失败状态筛选。每页展示 20 条记录时使用 `/audit?limit=21&offset=0`：接口的 `count` 是**本次返回数量**，不能当作全量总数。切换或清除凭证时，页面会卸载审计列表并取消未完成请求。页面可按当前筛选条件导出审计记录，服务端另行校验 `audit.export` 权限。导出每页最多 250 条并下载为独立 JSON 文件；有后续页时依次下载并保存每一页，必要时可重新下载当前页。切换筛选条件或身份会清除续页状态。文件保留服务端返回的记录指纹，可能包含敏感信息；下载不等于归档确认。导出时间上限不是数据库事务快照，并发写入或保留策略清理可能影响记录完整性。

**JVM RC 异常退出恢复验收：**GA 候选使用已填充的 MySQL 数据库启动同一 JVM 发行包，验证 Gateway、Tool 持久化数据及匿名管理请求 HTTP 401，再向已验证进程发送 `SIGKILL`，使用同一发行包重启并重新校验。该检查仅在 JVM RC 与双包 RC 的 Native 编译前执行，日常 CI 不执行；它不能替代跨版本 Schema 降级或回滚验证。参见 [JVM GA](../../jvm-ga.md) 与 [双包 RC](../../release-candidate.md)。

**旧版核心迁移历史兼容验收：**真实 PostgreSQL/MySQL 与 H2 测试会验证：只有旧式 `clever_schema_version`（版本 1–8）时，当前迁移器能补齐分模块历史记录，且不会丢失 Gateway、Resource 数据。这些测试使用的是当前物理 Schema，**不是**从历史 Clever 二进制及真实旧版数据库升级的证据；完整跨版本升级仍需固定的历史发行包和原版本数据库备份。

**数据库降级保护：**启动时将先检查当前 Clever 已加载迁移模块和旧版核心模块的迁移历史。若数据库存在该二进制不认识的版本，将在执行后续 DDL 前拒绝启动，避免旧版程序静默写入新版本 Schema。若数据库仍有某个迁移模块的历史记录，但当前发行包**没有加载该模块**，也会拒绝启动，即使所有已加载模块的版本都能识别。必须恢复对应模块，或执行经过验证的数据与 Schema 退役迁移，不能通过直接删除迁移历史绕过检查。这**不代表**已支持自动回滚或备份恢复；实际回滚仍须按兼容方案恢复经过验证的数据库备份。

**RC 阶段的 MySQL 逻辑备份恢复验收：**完成 JVM 崩溃恢复后，候选发布流程会对已填充的测试 MySQL 数据库生成逻辑备份，并恢复到**独立的临时数据库**。随后使用完全相同的 JVM 候选启动一次，再次核验 Gateway/Tool 持久化数据及匿名管理请求 HTTP 401。包含敏感数据的 SQL 备份仅存放于 CI Runner 临时目录，不作为发行资产上传。该验收只证明**同版本 MySQL 逻辑备份恢复**，不等于跨版本升级、数据库回滚或 PostgreSQL 备份恢复已通过。

**首次 GA 的升级范围：** 前序预发行版用于查阅变更历史。支持跨版本升级需要使用已发布的基线版本及具代表性的源数据库 Schema 进行验证。

## 运维命令

systemd/Docker 建议使用前台 `run`；需要后台管理时可使用 `start`、`status`、`stop`、`restart`。服务未运行时 `status` 可返回退出码 3；启动失败查看 `logs/clever.log`。脚本检查 PID 身份，避免误杀无关进程。

```bash
./bin/clever run
./bin/clever start
./bin/clever status
./bin/clever stop
./bin/clever restart
```

## MCP 协议

下游数据面**仅支持 MCP `2026-07-28`**；不支持旧版初始化握手或旧式会话 ID。客户端需使用对应协议版本；不提供旧协议兼容不等于其他网关功能已完全对齐。

## 安全与生产检查

- 生产环境启用 TLS 与身份验证，禁止将 Token 提交进代码仓库。
- TCP 默认端口为 6011，HTTP/3 的 UDP 端口默认跟随 TCP 端口。配置证书和密钥后，TCP 默认启用 TLS；隔离测试需要明文 h1/h2c 与 TLS HTTP/3 共用端口时，可设置 `CLEVER_TCP_TLS_ENABLED=false` 并启用 h2c 和 HTTP/3。
- Linux 上 Clever 默认以单次 `POLLIN` 启动 io_uring。通过 JVM 选项 `-Dio.netty.iouring.pollAddMultishotEnabled=true` 可以启用多次轮询。
- 保护数据库密码、JWT 签名密钥与加密密钥；只有无法通过外部环境安全注入时才使用管理员维护的私有 `conf/clever.env`。
- 仅在确有必要时允许内网后端主机，避免降低 SSRF 防护能力。
- JVM 与 Native 发行分别验收，上线前核对精确 SHA、压缩包摘要及真实运行证据。
- 公开发布 GA 二进制之前确认 LICENSE、NOTICE 与第三方依赖声明合规。

## 故障排查

- 提示缺少 `java`：JVM 包需安装 Java 25，并设置 `JAVA_HOME` 或 `CLEVER_JAVA`。
- 返回 401/403：检查会话/API Token、RBAC 权限及团队范围，不能通过关闭鉴权绕过。
- 内网后端不可访问：检查后端主机白名单、网络及 TLS 配置。
- HTTP/3 失败：检查证书、主机名信任和 UDP 监听端口。
- `start` 报锁冲突或运行目录为符号链接：先调查运行状态并使用真实目录，切勿盲目删除活动锁。

## 进阶配置：快照、插件和限流

已注册的 LLM HTTP 路由以及 Realtime/FunASR WebSocket 建连，在使用已验证的 JDBC 运行时策略时，从与调用方授权和路由相同的后台事务快照读取插件状态：启用的 HTTP 钩子正常执行，关闭的钩子跳过。代次变化或快照不可用时请求被拒绝，不会重放钩子或上游调用。自定义运行时存储保留原有行为；开启的 LLM 缓存仍可能在请求时访问数据库。挂载透传候选路径也使用该策略，因此快照不可用时未知路径可能返回 503。 如果 LLM HTTP handler 开始处理后策略发生变化，网关返回结果未知的 HTTP 409，包含 `retryable:false` 和 `x-should-retry:false`，不会重放请求；尚未发送的流式响应会中止。客户端应将结果视为不确定，不能自动重试。FunASR 握手尚未升级时若策略代次发生变化，返回 HTTP 503。

实验性的 Gateway/Tool 快照影子模式默认关闭，仅用于后台读取，**不会减少 MCP 请求的数据库查询**。配置方法及限制见 [快照影子模式](../../snapshot-shadow.md)。

生产 MCP 快照与影子模式独立。插件全局关闭后重新启用时，使用快照的请求可能在刷新或快照到期前仍看到关闭状态；正常最大有效期为 5 秒，可通过 `CLEVER_SNAPSHOT_MAX_STALENESS_MS` 调整。数据库无法提供新鲜快照时，生产 MCP 可继续使用上一次成功的快照，默认最多一小时，可通过 `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS` 调整。窗口内可能尚未看到撤权。数据库代理或复制延迟需要单独验证。

MCP、LLM、文件、任务、视频、治理和影子快照的默认刷新周期均为 5 秒，可通过 `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS` 调整。调度器会在当前快照到期前为下一代快照预留加载时间。

本地 `prompts/get` 和 `resources/read` 在本地哈希规范且唯一、认证及策略受支持时可使用快照。存在联邦记录时，还要求所有联邦哈希规范；对资源读取，还要求已安装插件全局关闭，且完整校验后的目标哈希与联邦记录不冲突；存在歧义或不支持的请求仍走现有数据库路径。

对于符合条件的本地请求，已映射且启用、没有匹配待处理邀请的 OIDC 用户可使用同一快照进行认证、授权、资源读取和插件策略处理。首次开通及邀请兑换仍走数据库路径。OIDC 签名密钥发现或刷新仍可能访问身份提供方。

完整校验通过、没有 `Mcp-Method` 请求头或使用扩展请求头的扩展通知，在插件未安装或全局关闭、认证和策略受支持且未选择 Direct Proxy 时可使用认证快照。其他通知保持现有路径；`notifications/initialized` 仍不受支持。 未安装 HTTP 前置或后置钩子时，受支持的通知也可以在全局 MCP 插件启用时使用已验证的生产快照，并按所选代次执行 MCP 前置钩子。在整个插件链执行前后检查代次和调用方，不在各个钩子之间检查；观察到代次变化或撤权时拒绝请求，不会重放钩子。

用户委托的 API Token 让程序在用户授予的范围内调用模型。例如，团队脚本可以使用成员创建的令牌，无需该成员保持登录。如果这名成员失去调用权限，网关在观察到变更后会拒绝该令牌。

启用快照时，符合条件的 MCP 请求默认使用 `CLEVER_MCP_AUTHORIZATION_MODE=memory`。每个实例用自己的已验证快照校验用户委托的 API Token、账号、团队成员关系和角色。各实例成功刷新到包含变更的快照后撤权生效，数据库故障期间可能延迟。需要沿用实时校验时，设置 `CLEVER_MCP_AUTHORIZATION_MODE=database`。显式选择 `memory` 时，启动必须能启用受支持的快照。

LLM 数据面默认使用[快照鉴权](../../llm-replica-contract.md#snapshot-authorization-in-memory-mode)，适用于用户委托的 API Token 和映射到此类令牌的 OIDC 调用方。对于管理接口、直接 A2A 调用、传统 MCP 路径和使用 `database` 模式的数据面，网关每次都会实时校验数据库中的令牌、账号状态、团队成员关系和角色授权。需要实时校验时，若授权存储不可用，网关会在派发前返回 HTTP 503。已发送的请求无法撤回。Bootstrap 身份的 API Token 仍须配置有效的 bootstrap 信任锚。

符合条件的本地 Prompt/Resource 读取在插件启用时也使用同一快照执行 HTTP、MCP 和资源或 Prompt 钩子。钩子执行期间观察到快照代次变化会拒绝请求，不重放钩子；插件自身的外部访问不受此保证。已校验扩展通知仍有单独的快照条件，其他路径仍可能同步访问数据库。

符合条件的根路径和虚拟服务器目录 Tool `tools/list`、`tools/call` 使用同一代调用者和 HTTP 插件策略，包括已验证且已映射的 OIDC 用户。Tool 处理开始后若代际变化，关联请求 ID 的 MCP 错误包含 `outcome: unknown` 和 `retryable: false`，客户端不要自动重发。不支持的策略固定走完整数据库路径。OIDC 首次建号、邀请兑现和 Task 持久化保留既有数据库路径。

走生产 MCP 快照的 gRPC Tool 列表和调用从内存读取服务注册与 Reflection 结果。gRPC 管理接口、工具预览和旧版 MCP 的 gRPC 路径仍在请求时查库。满足条件的直连 A2A 在已运行实例上享有同样的断库续用时限，派发前会对照当前快照重新检查调用者和 Agent。快照缺失或过期时返回 HTTP 503。旧版 A2A 路径和进程启动仍需要数据库连接。[各路径的断库行为](../../CONFIGURATION.md#database-outage-behavior-by-route)

存在 Tool 或 A2A 插件绑定时，受支持的 MCP 列表、服务发现和取消通知仍可使用快照并执行全局 MCP 钩子；`tools/call` 仍可能回退到数据库路径。

目录 Tool 的团队绑定在后台一致性事务中按数据库规则预解析；最多预计算 256 个团队与 Tool 组合和 20,000 条匹配绑定，且没有不受支持的 Agent 绑定时，调用可使用快照。有 Tool 绑定的 Direct Proxy 动态调用、超限及其他不支持的情形仍使用数据库路径；快照未涵盖的目标会被拒绝。

Agent 插件的 `on_error: fail` 和 `ignore` 绑定也可在同一事务中预解析，分别最多覆盖 256 个团队与 Agent 组合及 20,000 条匹配绑定。`on_error: disable` 要求失败后持久禁用，仍使用数据库路径。

Gateway 熔断策略持久化并由后台刷新；熔断状态和半开探测由各副本独立维护，状态查询和重置只作用于处理该管理请求的副本。未配置熔断策略时不限制请求。策略变更在快照刷新后生效；策略快照不可用或过期时拒绝请求。

可选的 Tool 熔断插件也由各副本分别维护滚动窗口和半开探测；副本重启后本地状态重置。

MCP 和 Tool 限流默认关闭，只有配置后才生效。每个副本使用 Bucket4j 令牌桶独立计数，重启后重置；副本增多时总放行量可能随之增加。Tool 绑定只支持 `backend: memory` 和 `algorithm: token_bucket`；原 `fixed_window`、`sliding_window` 配置必须改为令牌桶配置，不会自动转换。

MCP 的 `requests` 指每个 `window` 补充的令牌数，桶容量也是 `requests`；空闲后可一次放行至多该数量。它不是精确滑动窗口，也不是副本间共享的配额。

可选的 MCP 数据面审计使用有界内存队列后台写入；直接 A2A 审计独立启用。队列默认 10,000 条（`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`），满时丢弃新记录。写入失败后默认额外重试最多 3 次（`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`），每次间隔 1 秒（`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`，单位毫秒），耗尽后丢弃；重试使用同一记录 ID。关闭时在有限时间内尽力排空，崩溃或强制终止可能丢失记录。请监控 `clever_audit_data_plane_dropped_total` 和 `clever_audit_writes_failed_total`；此机制不保证零丢失。

直接 A2A 调用审计不受 MCP 审计开关影响，始终使用同一队列异步写入。

## LLM 端点与策略

| 端点或字段 | 支持范围 |
| --- | --- |
| `GET /v1/models` | 已授权、已启用且可路由的别名 |
| `POST /v1/chat/completions` | 使用公开别名，返回一条 JSON 或 SSE 文本补全 |
| `POST /v1/embeddings` | 使用支持向量嵌入的别名，返回单条或批量向量 |
| `POST /v1/rerank` | 使用重排序别名给文本列表排序 |
| `POST /v1/audio/speech` | 通过文本转语音别名生成音频 |
| `POST /v1/images/generations` | 通过图像生成别名生成栅格图像 |
| `POST /v1/responses` | 使用支持 Responses 的别名调用无状态文本或函数工具，支持 JSON 和 SSE |
| `messages` | 非空数组；角色为 developer、system、user 或 assistant，内容为字符串 |
| `temperature`、`top_p`、`presence_penalty`、`frequency_penalty` | 依次为 0–2、0–1、−2–2、−2–2 |
| `max_tokens` 或 `max_completion_tokens`、`n`、`stop` | 一个正 32 位上限、一个候选、一个字符串或 1–4 个字符串 |
| `stream`、`stream_options.include_usage` | 布尔值。最终用量取决于供应商报告 |

将 `vendor/*` 注册为直连别名，上游模型填 `*`，即可接入同一供应商的一组模型。将通配别名授权给调用方。精确别名优先，同一通配别名匹配的模型共享配额。[通配模型别名](../../llm-registry.md#wildcard-model-aliases)

在路由策略中，可为每个 Chat 目标设置 Messages 或 Responses 转换后的会话中途指令：**保持旧行为**不改变现有配置，**保留指令角色**保留 system/developer，**用户提醒**发送带标记但优先级较低的消息。切换备用目标时使用该目标自己的设置。[详情](../../llm-registry.md#mid-conversation-instructions-on-translated-chat-targets)

给调用方授权 `decisions` 别名后，即可对文本分类或按等级评分。可选择 `openai`、`typesafe`、`openrouter`，接入 Microsoft Foundry 时使用 `azure-openai`。向 `POST /v1/decisions` 提交问题数组，或向 `POST /v1/systemone` 提交按名称组织的问题。[决策模型](../../llm-registry.md#decision-models)

Foundry Cohere 的 `azure-cohere` 适配器每次最多接收 96 条文本，用 `encoding_format` 指定上游返回 `float` 或 `base64`。可选的 `embedding_types` 数组只能有一项，且必须与前者一致。Vertex SDK 可使用 Clever 令牌和 `gemini_generate` 别名访问 `v1beta1` 的 Google 发布商路径，项目和位置必须与已登记的 Vertex Gemini 提供方一致。

为 OpenAI 兼容提供方创建“文件”别名并授权给调用方。上传时用 `X-Clever-Model` 指定别名，再用返回的文件 ID 查询元数据、下载或删除文件。[文件 API](../../llm-registry.md#files)

在同一提供方上为调用方授予批处理或微调别名，以及文件别名。上传数据集后，用公开文件 ID 创建任务，按任务 ID 查询最新状态。[批处理和微调](../../llm-registry.md#batch-and-fine-tuning-jobs)启用生产快照时，文件绑定和删除会异步写入。上传后的文件须等数据库确认绑定后才能读取或用作任务输入；其他节点需等待快照刷新。写队列满时会在调用上游前拒绝变更，进程异常终止可能丢失待写入的绑定。 批处理和微调任务绑定、状态及事件游标也会异步写入。新任务须等数据库确认绑定后才能查询；待写入状态可能与其他节点暂时不同，最终以数据库中的首个终态为准。任务输出文件需等待写入及快照刷新后才能读取，重复的供应商任务 ID 会使待确认句柄失效。 如果关联的团队或资源已删除，数据库拒绝的绑定会失效，不会阻塞后续写入。

用已授权的智谱视频生成别名提交文本提示词、查询任务并下载 MP4。Gemini GenerateContent 别名支持 Gemini SDK 的文本生成和受支持的函数调用。[视频任务](../../llm-registry.md#asynchronous-video-generation) · [Gemini API](../../llm-registry.md#gemini-generatecontent)启用生产快照时，视频任务绑定与状态异步写入数据库。提交节点可立即读取待写入的状态；其他节点需等待写入和快照刷新。写队列满时会在调用上游前拒绝新变更；进程异常终止可能丢失尚未落库的绑定。无法验证请求标识的供应商，其视频任务须等数据库确认绑定后才能查询或下载。若后台写入发现供应商任务 ID 已被绑定，待写入的任务句柄会失效。

智谱的 `PROCESSING` 从提交起即显示为 `in_progress`。默认由网关代理 MP4，签名网址不会返回给客户端。仅在客户端获准查看签名网址时，才将受信任的 HTTPS 来源加入 `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS`。跟随 302 跳转前应移除网关凭证，并由客户端限制下载大小。[下载策略](../../CONFIGURATION.md#video-asset-delivery)

如需审查视频提示词，请在 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` 中将本地输入规则绑定到 `"surface":"video"`。强制模式命中拦截或脱敏规则时会在提交和占用配额前返回 422。监测模式保留原文。轮询、下载和生成的媒体均不在检查范围内。[视频提示词规则](../../llm-registry.md#video-prompt-rules)

使用已授权的 Realtime 别名建立文本和音频 WebSocket 会话。受控透传可将供应商的固定 HTTP 方法和路径授权给调用方。[Realtime WebSocket](../../llm-registry.md#realtime-websocket) · [受控透传](../../llm-registry.md#governed-passthrough)

Realtime 默认拒绝二进制消息。仅在无需内容检查时，才为受信任的模型和供应商版本[开启双向二进制透传](../../llm-realtime-traffic.md#realtime-binary-messages)。

在 `passthrough_match` 中设置路径前缀、入站 Host 或两者，即可用自定义路径调用已授权的透传操作。[挂载供应商操作](../../llm-registry.md#mount-a-provider-operation)

如需沿用客户端原路径，在所有副本设置 `CLEVER_LLM_URL_REWRITES` 并重启。首条同时匹配入站 Host 和路径的规则会将请求交给已有的推理入口或已授权挂载。默认关闭。[LLM 路径改写](../../llm-registry.md#llm-url-rewrites)

配置向量模型别名时，将**模型能力**设为**向量嵌入**，并向调用令牌授权该别名。SDK 可调用 `client.embeddings.create(model="search-embedding", input=["第一篇", "第二篇"])`。用量按令牌、别名和实际供应商归集。 [Embeddings API](../../llm-registry.md#embeddings)

将模型能力设为**重排序**，选择提供兼容 `/rerank` 端点的供应商，并向调用令牌授权该别名。请求包含查询、文本文档列表和可选的 `top_n`。结果通过原始下标标识排序后的文档。 [Rerank API](../../llm-registry.md#rerank)

为提供 Speech 端点的 OpenAI 兼容供应商选择**文本转语音**能力，并向调用令牌授权该别名。调用 `client.audio.speech.create(model="speaker", voice="alloy", input="你好")` 生成二进制音频。SDK 也支持流式下载。 [Speech API](../../llm-registry.md#speech)

为 OpenAI 兼容供应商的模型别名选择**图像生成**能力，并向调用令牌授权。调用 `client.images.generate(model="illustrator", prompt="一辆蓝色自行车")`，解码 `data[0].b64_json` 即可得到图像。每次调用缓冲返回一张 PNG、JPEG 或 WebP 图像。 [Image Generation API](../../llm-registry.md#image-generation)

处理上传文件时，为兼容别名选择**图像编辑**、**音频转写**或**音频翻译**能力，并向调用令牌授权。OpenAI SDK 可通过 `client.images.edit`、`client.audio.transcriptions.create` 和 `client.audio.translations.create` 提交 multipart 文件。在**配额 → 条件配额策略**中，可以为匹配的调用方、团队成员、模型或供应商配置请求上限和暂停时段。 [Image Editing API](../../llm-image-editing.md) · [Audio Upload API](../../llm-audio-upload.md) · [Conditional Quotas](../../llm-registry.md#conditional-request-quotas)

[流式转录](../../llm-audio-upload.md)使用 `stream=true` 和 `json` 或 `diarized_json`，读取 SSE 事件直至 `transcript.text.done`。翻译仍一次返回完整结果。

仅限制某位团队成员时，在**团队成员 ID**（`match.member_id`）中填写其用户 ID。只有经验证属于该成员的本地 API 令牌请求才会匹配。留空则不按成员筛选。

在[条件配额](../../llm-registry.md#conditional-request-quotas)里最多组合 8 个维度。例如选择 `member`、`model` 和 `tag:region`，各网关按成员、模型和区域的组合分别计数。缺少任一维度时跳过该策略，需要覆盖所有请求时请另设团队规则。

按已核验的调用方标签分组时，填写 `caller_tag:region`。原有的 `tag:region` 仍优先使用账号标签，缺失时使用供应商标签。在**附加条件**中，可用全部满足、任一满足和取反组合最多 3 层、16 个条件。缺少维度时，单个条件取反也不匹配。分钟、小时和天可选择**滑动**窗口，跨整点连续计数。每个网关独立在内存中计数，重启后滑动计数归零。默认仍为固定窗口。

打开**组合多项限制**，可同时限制请求次数、令牌用量和并发数。未使用的项留空，填 0 时拒绝适用的请求。例如，将每分钟请求数设为 20、并发数设为 3，表示一分钟内最多准入 20 次，同时最多执行 3 次。所有计费模式下，每个网关都在内存中独立计数，重启后归零。

设置每分钟或每天的 Token 限额后，**Token 计入时间**默认为**准入时**。网关先预留 1 个 Token，收到用量后再调整开始窗口的计数。选择**完成时**后，网关把上游报告或估算的用量计入完成窗口，缺少用量时计为零。并发请求可能超限。这个选项不影响直接配额和实际费用。

在组合请求限额中，**请求计数方式**默认为**每次准入分别计数**。只有与目标无关的策略可选择**重试和切换只计一次**。同一调用的首次准入计一次，之后的重试和切换可共用该次数。直接限额、目标相关规则、并发、令牌和费用仍逐次计算。评审成员、裁判和检索续接分别计数。请先升级所有副本再启用。

选择**每次 Headroom 检索计一次**（`ccr_turn`）后，首次准入和在相同目标、相同账号下的检索续接共用一次请求额度。重试和切换分别计数。可按模型标签匹配，供应商和账号规则须另设策略。每轮仍检查权限、直接限额、令牌、并发和费用。

将别名的**模型能力**设为 **Responses API** 并授权给调用令牌。可调用 `client.responses.create(model="respond", input="你好")`。继续对话时，在下一次请求中传入历史消息和工具结果。 如果上游提供 Chat Completions 或 Anthropic Messages，请选择 **Responses API（通过对话适配器）**。调用方仍使用 `/v1/responses`。 如果原生上游支持保存 Responses，请选择 **有状态 Responses API**，并在同一别名的下一次请求中将返回的 ID 作为 `previous_response_id`。 [Responses API](../../llm-registry.md#responses-api)

无状态 Responses 别名经 Chat 桥接时，若同一输入中已有配对调用，`function_call_output` 可携带 JSON 对象。用 `tool_choice.type=allowed_tools` 和 `mode=auto` 或 `required`，只向上游提供清单中当前可用的函数或自定义工具。类型、名称和命名空间须完全匹配。原生调用和存储续接沿用原有格式。

Responses 可通过兼容的 Chat 目标接收内联 WAV 或 MP3 音频，并通过兼容的 OpenAI 目标接收内联 PDF。[内联音频与 PDF](../../llm-registry.md#inline-audio-and-pdfs)

为支持旧版补全的 OpenAI 兼容供应商配置别名，将**模型能力**设为**文本补全**，并授权给调用令牌。使用 `client.completions.create(model="text", prompt="写一句话。")` 获取 JSON，或添加 `stream=True` 使用 SSE。[旧版文本补全](../../llm-registry.md#legacy-text-completions)

将**供应商协议**选为 **Anthropic Messages**，填写 Anthropic API 前缀和密钥。为 Claude 配置 Chat 别名后，可用 `client.chat.completions` 调用。网关转换 JSON、SSE、函数工具和用量。 [Anthropic Messages](../../llm-registry.md#anthropic-messages-provider)

原生 Claude 别名可在**模型别名**中启用 **Anthropic 提示词缓存**，选择 5 分钟或 1 小时的有效期，以及 1 或 2 个自动断点。用量报告分别显示缓存读取和写入。 [Anthropic 提示词缓存](../../llm-registry.md#anthropic-prompt-caching)

接入 Azure OpenAI 时，将**供应商协议**选为 **Azure OpenAI**，填写资源地址，并将上游模型 ID 设为 Azure 部署名。可使用 API Key 或 Entra 服务主体凭证。[Azure 配置与 API 版本](../../llm-registry.md#azure-openai-provider)

Azure 原生无状态 Responses 固定使用 `/openai/v1/responses`，`model` 填部署名，即使 Chat 使用日期版本也一样。请选择 `responses`，或在 `responses_auto` 中将对应 Azure 目标设为 `native`。Azure 自动模式默认走 Chat 桥接。原生 Azure 目标不支持基于已存储响应续接会话。

接入 **AWS Bedrock** 时填写区域 Runtime 地址和 SigV4 凭证 JSON。接入 **Google Vertex AI** 时填写含项目和位置的地址及服务账号密钥。两种协议均支持 Chat 和指定文本嵌入模型。 [Bedrock 配置](../../llm-registry.md#aws-bedrock-provider) · [Vertex AI 配置](../../llm-registry.md#google-vertex-ai-provider)

Anthropic SDK 可将 Clever 调用令牌用作 API Key，使用已授权的 Chat 别名调用 `/v1/messages`。上游可为 Anthropic 或支持所用字段的 OpenAI 兼容 Chat 服务，SSE 以 `message_stop` 结束。`/v1/messages/count_tokens` 支持原生 Anthropic 或具备计数能力的 Vertex AI 或 Bedrock Runtime Claude 目标。计数请求受频率和并发限制，估算值不计入推理用量。 [Anthropic 客户端用法](../../llm-registry.md#anthropic-messages-clients)

调用方、模型和供应商三层配额都须通过。RPM/TPM 按 UTC 自然分钟计算，日额度在 UTC 零点重置。按令牌计量的请求每次放行预扣一个令牌，结束时按原窗口结算一次，已放行请求可能超额。供应商未报告用量时，符合条件的 Chat 文本或工具调用默认使用估算值结算。用量页单独显示估算值。缓存输入包含在输入总数中，未知值与零分别显示。请求完成、客户端断开或超时时释放并发名额。副本崩溃时，租约在上游请求超时加一秒后到期。

所有记账模式默认都将估算值计入令牌配额。设置 `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=true` 后，估算用量会释放每分钟和每日预扣的令牌。只要输入或输出有一项采用估算，该次调用的全部令牌都可豁免。同一请求中的其他调用单独结算。仅在所有调用方都可信时启用。客户端在供应商返回用量前断流，已收到内容的估算用量也会获豁免。条件令牌限额同样遵循此开关。启用后，按准入计数会退回估算调用的预留值，按完成计数则不增加用量。完全没有用量时，前者和直接限额仍保留一个令牌，后者计零。请求次数、并发限制、完整实报用量、预算预留和估算用量记录均保持原有语义。启用前请[升级所有日志读取端](../../llm-replica-contract.md#estimated-token-quota-policy)，重放时沿用每条记录写入时的决策。

在**模型别名 → 路由策略**中，最多添加两个同团队的其他供应商，填写各自的上游模型 ID，按优先级保存。网关先尝试较高优先级的目标，再按所选策略在同一级内选择。优先级相同时，顺序故障切换先尝试主供应商。在**配额**中可设置供应商共享限额，在**用量**中按供应商查看实际尝试次数。流式输出开始后若中断，本次请求即结束。可选顺序故障切换、加权轮询或会话粘性。权重范围为 1–100，默认按 `X-Clever-Session-ID` 保持会话粘性。 在同一面板可设置最多切换目标数、单目标重试次数、重试间隔、可重试上游状态码和 Retry-After 上限。 在同一面板启用目标健康检查后，可设置连续失败阈值和冷却时间并查看各目标状态。冷却后由正常推理请求验证恢复。 路由策略还支持最低成本、最低延迟和最低负载。最低成本使用同币种的当前价格，启用生产 LLM 快照时，最低延迟、最低负载和健康冷却使用当前网关进程的本地状态，重启后重置；不同副本不共享恢复租约。未启用快照时继续使用数据库共享信号与冷却状态。

选择加权轮询时，**回退顺序**默认为注册顺序。选择**循环**后，网关从首选目标的下一项继续，在同一优先级内循环。团队的 OpenAI Chat 主目标使用具体模型时，可以启用后台探测。探测可能产生额外的供应商费用。在执行探测的网关设置 `CLEVER_LLM_BACKGROUND_HEALTH_ENABLED=true`，再选择公开提示模板，设置输出上限、间隔、超时、忽略的 HTTP 状态码与可选的过期时间。过期时间留空表示三个探测间隔。探测超时按 408 处理，默认忽略 408 和 429，清空列表则不忽略任何状态码。选路请求头和 Cookie 中不要放入凭证。

未使用语义选路时，若首次推理前所有可选目标均因健康状态被跳过，网关返回 HTTP 503 和 `upstream_unavailable`，并在可计算时附带 `Retry-After`。该值以秒为单位，仅供安排重试。探测或恢复尝试仍可能失败。无法确定等待时间时会省略此字段。

全部副本升级后，可在**同一目标重试等待**中选择**指数退避并加入随机延迟**。推理重试从 250 毫秒开始逐次加倍，至多 2 秒。已接受的供应商 `Retry-After` 可替代该基准。配置的重试间隔作为下限，另加 0–250 毫秒随机延迟，合计不超过 5 秒。切换目标或账户时仅使用配置的间隔。请求总时限和重试次数上限不变。选择**固定间隔**恢复默认值。

全部副本升级后，在模型别名的路由策略里开启[目标健康检查](../../llm-registry.md#target-health-and-cooldown)。默认统计 HTTP 408、429 和全部 5xx。开启自定义列表后最多选择 16 个状态码，留空则不按状态码冷却。超时和传输故障可分别关闭。冷却的 `Retry-After` 上限为 0 时沿用固定时长，设为 250–600,000 毫秒可采用供应商正数提示并截至上限。冷却规则不增加重试次数。

在**路由策略**里按优先级添加请求头、Cookie、调用方密钥 ID 和客户端 IP。网关使用首个非空值，自定义来源会跳过响应缓存。主备目标的重试次数留空时继承模型默认值，可独立填 0–5 次，0 表示不重试该目标。首次调用、重试、切换账号和故障切换合计最多 9 次。语义查找和 Headroom CCR 续调用另计。

在 Responses 模型别名的 **Headroom 策略**中选择可信的压缩服务。有状态别名只发送本次请求中符合条件的历史，始终关闭 CCR。支持检索的无状态路由可开启 CCR，并单独允许经 OpenAI Chat 或 Anthropic Messages 桥接的请求。供应商的每次调用都单独计量。汇总用量时默认要求各轮均上报用量。启用 `X-Clever-Headroom-Affinity` 后，请配置负载均衡器，将同一路由键的请求发往同一 Headroom 实例。

升级所有副本后，可启用 `turn_id_utf8`，将 Headroom 轮次 ID 限制在 128 个 UTF-8 字节以内。启用 CCR 和用量汇总后，才可开启 `estimate_missing_usage`。符合条件的非流式响应含估算值时会带上 `X-Clever-Usage-Estimated: true`。估算值默认计入令牌配额，预留费用仍记为不确定支出。两项默认关闭，回退前请关闭。

如需在同一调用者重复发送相同 Chat 请求时复用已完成的 CCR 回复，请启用 `cache_retrieval`、检索及用量汇总，并设置正数缓存期限。仅支持调用者级精确缓存和直接路由。命中时重新核验授权和审查规则，返回首次汇总值，不再压缩、生成或重复记账。估算用量、未发生续接及含应用工具的请求不写入此缓存。

[用量导出](../../llm-registry.md#object-storage-usage-export)可独立配置 S3 兼容 HTTPS 端点、Google Cloud Storage 和 Azure Blob。请使用专用凭据。异步投递可能丢失事件。如需替换 Azure Blob 默认地址，请将 `CLEVER_LLM_AZURE_BLOB_ENDPOINT` 设为可信的 HTTPS 源地址。如需自定义 GCS XML API 地址，请仅将 `CLEVER_LLM_GCS_ENDPOINT` 设为可信的 HTTPS 源地址。该地址会收到存储访问令牌，令牌仍由 Google 签发。

仅原生 Amazon S3 和 GCS 支持[工作负载身份](../../llm-registry.md#cloud-identity-for-usage-export)。将 `CLEVER_LLM_S3_AUTH_MODE` 或 `CLEVER_LLM_GCS_AUTH_MODE` 设为 `cloud_identity`，移除相应目标的显式导出凭据和自定义端点。请验证工作负载在目标存储桶中创建对象的权限。

可为每个对象存储目标单独设置[路径前缀和压缩方式](../../llm-registry.md#object-prefixes-and-compression)。若要将未压缩的 NDJSON 写入 Amazon S3，请设置 `CLEVER_LLM_S3_COMPRESSION=none`。

[对象上传重试](../../llm-registry.md#object-upload-retries)默认关闭。设置 `CLEVER_LLM_S3_MAX_RETRIES=1` 后，收到指定的临时 HTTP 错误时可再试一次。各次上传共用两秒时限和同一个仅可创建的对象键。写入结果不明时仍可能报告失败。

[缓存命中记录](../../llm-registry.md#cache-hit-objects)默认关闭。设置 `CLEVER_LLM_S3_CACHE_EVENTS=true` 后，通过复核的 Chat 精确和语义缓存命中会单独写入 `cache_hit/`。可选的令牌数来自缓存中的原回复，请与计费分开统计。向量查询仍可能产生费用。

设置 `CLEVER_LLM_S3_JOB_EVENTS=true` 可将[任务终态摘要](../../llm-registry.md#terminal-job-objects)写入 `job_terminal/`。默认关闭。批处理或微调任务首次提交终态后才会产生摘要。轮询不会增加推理费用，缺失的令牌数字段保持省略。

在**费用与预算**中设置上游模型单价、每次尝试的预留金额和团队日、周、月或季度限额，按币种查看估算费用、进行中的预留和未确认的预留。JDBC 后端始终使用 LLM 快照，即使关闭 MCP 生产快照也一样。若无法验证存储的事务一致性范围，启动会失败。在 `memory` 模式下，各网关根据最近加载的策略在本地预留金额。其他副本下次成功刷新快照时才能看到已提交的费用。

在 `clever.properties` 中设置 `clever.llm.accounting.mode=memory`，省略时也默认使用 `memory`。旧值 `local` 会导致启动失败。升级前，如需异步记账，请改为 `memory`。如需实时复核用户委托或跨实例共享预留，请改为 `database`。环境变量 `CLEVER_LLM_ACCOUNTING_MODE=database` 优先，多活网关会在同一主库中预留 TPM、每日 Token 额度和预算。用尽额度返回 429，主库无法确认放行时返回 503。实际用量可能超过预留。所有模式的 RPM、条件限流和并发数均按进程计算。切换前排空流量、重放本地日志并对账。所有副本使用同一模式，启用 `database` 前移除本地日志配置。下文的异步投递和日志说明适用于 `memory` 模式。参见[计费模式与恢复](../../llm-replica-contract.md#choose-a-billing-topology)。

**LLM 快照鉴权。** 设置 `CLEVER_LLM_ACCOUNTING_MODE=memory` 或省略计费模式时，撤权在快照刷新后生效。请通过外部流量控制，确保只有一个网关实例接收推理请求。模型发现和推理使用当前有效的 LLM 复合快照，校验本地 API Token（JWT）及映射到这些令牌的 OIDC 调用方的委托权限，派发前再次核验。管理接口、MCP 和 A2A 的鉴权不变。`database` 模式还会通过 JDBC 实时复核用户委托。

快照刷新或过期前，已撤销的权限可能仍可使用。正常情况下快照最长有效期默认为 5 秒，数据库故障触发延长时默认为 1 小时，从上次成功加载开始时算起。设置 `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0` 可在故障期间保留正常上限。快照缺失或过期时停止派发。启动、快照刷新和账单投递仍依赖 JDBC。可选的本地日志同步落盘、共享缓存、JWKS 刷新、外部集成和上游请求仍可能产生 I/O。

**本地模式部署。** 单机能承受峰值流量时可用单机。采用热备时，两台网关连接同一主库，保持策略、签名密钥和凭据加密密钥一致。由外部负载均衡器只向一台网关放行公网流量，Clever 不自动选主。切换前封锁原主机所有推理入口，排空请求和流式连接，核对账单提交和重放结果，确认备机已刷新预算。回切时交换主备角色并重复检查。多活可能短时超支。RPM 和 TPM 仍按进程计数。参见[主备切换与磁盘丢失处理](../../llm-replica-contract.md#active-and-standby-handover)。

**默认内存投递。** 多个消费者并行处理写入，共享队列默认容量在 `memory` 模式下为 131,072 条，在 `database` 模式下为 10,000 条。排队、等待重试和执行中的写入都占用容量。一次请求可能同时产生用量记录和路由说明。加大队列可缓冲突发流量，但积压时会占用更多堆内存，排空时间也会延长，数据库的持续写入能力不会因此提高。可通过 `CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY` 设置正整数调整容量。进行中请求的记账跟踪另有 8,192 条固定上限；达到上限后，即使队列未满，新增请求的记账也可能丢失。同一请求的事件按提交顺序处理，失败分组退避时其他请求仍可处理。数据库写入发生可重试的 SQL 错误后，在首次尝试之外最多重试 3 次，固定间隔 1 秒。可通过 `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES` 配置重试次数（非负整数，0 表示不重试），通过 `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS` 配置间隔（正整数，单位毫秒）。重试耗尽后丢弃该写入；队列满时立即丢弃新写入。已确认的数据或约束错误及无关运行时错误也会立即丢弃。每次丢弃都会增加 `clever_llm_usage_write_failures_total`；累计丢弃数达到 2 的幂时记录日志。正常关闭最多等待所有消费者 10 秒，剩余写入可能丢失；类型化事件接口不提供持久化或消息中间件投递。 账号冷却写入沿用原有行为：数据库提交成功但确认丢失时，重试可能再次累加限流次数并延长冷却；这与用量费用结算无关。

**批量入账。** `memory` 模式的进程内队列按请求保序，由一个收集器统一攒批，多个写入线程并行提交。每批最多包含 128 个不同的请求。同一请求的计费明细和路由说明相邻且均已入队时，可在同一事务内提交，仍各占一个队列名额。默认从批内最早的事件入队起等 1 秒。可通过 `CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS` 设置毫秒数，设为 0 则不等待。满批或关停时提前写出。队列排队、重试和数据库执行可能使实际入账时间超过该窗口。PostgreSQL 可在同一事务中批量写入路由说明和符合条件的用量、费用明细。已启用团队预算且由供应商报告 Token 数的成功请求，可一并结算调用方、成员和提供方预算，汇总调用方、模型、目标配额及持久化的固定窗口请求计数。涉及条件预算、分层预算告警阈值或资源及预算标签时仍逐笔结算。其他结算仍逐笔处理。通过 `clever_llm_usage_write_pending` 观察排队、等待重试和执行中的事件总数。停流后确认归零，并核对失败计数和账单，再关闭网关。

**账单投递失败。** `CLEVER_LLM_BUDGET_FAIL_MODE` 默认为 `sticky`，继续使用本地预算视图。若账单异步投递持续失败，`closed` 模式在 `CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS` 指定的宽限期后（默认 600 秒，范围 1–86,400 秒），仅对适用阻断型预算的新尝试返回 HTTP 503 `budget_unverified`。数据库恢复后要确认该网关已成功投递账单。未启用日志时，可能需要用不设预算的测试团队发起一次受控的计费请求。

**可选本地日志。** 为每个进程单独设置 `CLEVER_LLM_USAGE_JOURNAL_DIR`，使用独占的持久化 POSIX 绝对目录（`0700`）。`CLEVER_LLM_USAGE_JOURNAL_KEY` 使用标准 Base64 编码的独立 32 字节密钥。`CLEVER_LLM_USAGE_JOURNAL_CAPACITY` 默认 10,000 条（范围 1–100,000 条，每条加密后最多 256 KiB）。尝试结束时记账需等待本地落盘，JDBC 仍异步写入。日志已满或无法写入时可能立即拒绝新尝试。[重放](../../llm-registry.md#billing-delivery-and-local-replay)需保留原卷、密钥、路径、JDBC URL 和数据库方言。磁盘丢失或落盘前进程崩溃仍可能导致漏记。

如需按用户、OIDC 签发方或映射规则统计 Token 用量，请在各副本配置相同的 `CLEVER_LLM_USAGE_ATTRIBUTION_KEY`。默认关闭采集。同时拥有该团队 `llm.read` 和 `llm.manage` 权限的操作员可以[查询并导出使用化名标识的用量](../../llm-attribution-export.md)。报告分列提供方上报值和估算值，原有调用方配额保持不变。中断前收到的真实用量也计入上报值。若提供方上报的总量确认推理 Token 单独列出，则按输出单价计费一次。

为 DashScope Fun-ASR 模型设置每秒音频单价。Clever 按供应商报告的时长结算每个 WebSocket 任务，包括断开前已报告的部分用量。[模型计价](../../llm-registry.md#spend-estimates-and-team-budgets)

对上传音频的转录和翻译请求，系统默认维持原预占金额。仅当所有副本已升级、供应商可信且已配置每秒单价时，才设置 `CLEVER_LLM_AUDIO_REPORTED_DURATION=true`。成功且有明确时长的请求按秒结算。上传文件头中的时长不参与计费。[上传计费规则](../../llm-audio-upload.md#charging-for-uploaded-audio)

在 `/v1/chat/completions` 中通过 `tools` 声明函数，从返回的 `tool_calls` 读取调用。应用校验参数后自行执行，并用携带 `tool_call_id` 的 `tool` 消息提交结果。[函数调用格式](../../llm-registry.md#function-tools) 顶层 `functions: null`、`function_call: null` 和 assistant 历史中的 `function_call: null` 会按未提供处理。只有 OpenAI 兼容目标、专用 Anthropic 适配器、Vertex Claude、具备现代函数调用能力的 Vertex AI Gemini 2.0 和 2.5 模型，以及 Bedrock Converse Chat 支持部分旧版 `functions` 和 `function_call` 格式。专用 Anthropic 适配器、Vertex Gemini 路径和 Bedrock Converse Chat 仅支持单个 choice。Bedrock Converse Chat 每次响应只接受一次函数调用，拒绝 `strict: true`，旧版字段与现代函数调用字段不可混用，缓冲响应和二进制流都会映射为旧版 Chat 结果和 SSE。Vertex Claude 要求显式声明 `functions`，只支持单个 choice，每次响应最多返回一次函数调用。它拒绝远程图片和 `strict: true`。普通 Claude 对话和现代工具调用请使用 Messages 接口。Vertex Gemini 3.x 等其他转换适配器不支持旧版格式。

如果 OpenAI 兼容的 Chat 上游在流里返回完整工具调用但省略 `index`，可在每个副本启动时设置 `CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS=true`。此选项默认关闭。每个调用必须有独立 ID，参数须为完整的 JSON 对象，同一候选中不能混用带序号和不带序号的调用。[流式工具调用规则](../../llm-registry.md#function-tools)

如 OpenAI 兼容服务支持过程用量，可在所有副本设置 `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS=true` 并重启。默认关闭。启用后，单选项 Chat 流可转发布尔参数 `stream_options.continuous_usage_stats`。调用方设置 `include_usage=true` 后只收到一次最终用量汇总。[限制与计费](../../llm-stream-usage.md#optional-upstream-progress-counts)

需要 JSON 输出时，在 `/v1/chat/completions` 中选择支持 `response_format` 的 OpenAI 兼容模型，使用 `json_object` 启用 JSON 模式，或用 `json_schema` 指定输出结构。SSE 使用相同参数。[结构化输出](../../llm-registry.md#structured-output) Vertex Gemini 也支持这两种格式，部分 Bedrock Converse 模型支持 `json_schema`。请先确认目标模型，并在应用中校验完整的 JSON 输出。

[Bedrock Titan](../../llm-registry.md#aws-bedrock-provider) 每次向量请求可提交 1–9 条文本，逐条检查配额和费用。首条成功后若后续调用失败，网关将停止处理且不返回任何向量。已完成的调用仍会计费。

在 `/v1/chat/completions` 中调用推理模型时，选择 OpenAI 兼容目标，并按模型支持范围设置 `reasoning_effort`。单独读取 `reasoning_content`。供应商要求在工具调用后重传推理内容时，将它保留在助手历史中。[推理模型](../../llm-registry.md#reasoning-models)

调用支持视觉的模型时，可在用户消息中混用 `text` 和 `image_url` 内容片段。HTTPS 图片由供应商读取，内联 Base64 图片计入请求体大小上限。[图片输入格式](../../llm-registry.md#typed-content-and-image-input)

使用 Chat 音频输入时，将别名设为**对话补全（音频输入）**，并选择支持音频的 OpenAI 兼容或 Azure OpenAI 目标。在用户消息的 `input_audio` 片段中传入 Base64 编码的 WAV 或 MP3。JSON 和 SSE 均返回原有的文本或工具调用结果。[音频输入格式](../../llm-registry.md#chat-audio-input)

使用 Chat 音频输出时，将别名设为**对话补全（音频输出）**，并请求 `modalities=["text","audio"]`。完整响应从 `message.audio` 读取，PCM16 流式片段从 `delta.audio` 读取。 [音频输出协议](../../llm-registry.md#chat-audio-output)

在**支出与预算**中为团队、调用方或供应商选择 UTC 日预算，或按 IANA 时区计算的自然周、自然月或自然季度预算。调用方和供应商预算支持告警或拦截，阈值告警可在控制台查看，也可发送到运维配置的 webhook。 [按范围配置支出预算](../../llm-registry.md#caller-and-provider-spend-budgets)

选择**每位团队成员**，同一成员的令牌共享其个人限额。支出显示全体成员的合计。通过[预算标签 API](../../llm-registry.md#budget-tag-assignments) 设置调用方和模型标签，再在控制台添加匹配条件。 如果 Chat 别名的每个目标都在任何上游尝试之前被各自的目标预算拒绝，响应会报告配置顺序中第一个目标的规则。

如需让推理服务的 OIDC 签发方提供[已验证的费用标签](../../llm-registry.md#apply-verified-cost-tags)，请在所有副本的 `CLEVER_LLM_OIDC_ISSUERS` 中为该签发方配置 `tag_claims` 并重启。有效声明仅在当前请求中覆盖同名的调用方或团队标签。声明缺失或无效时保留原值。计费用量会明文记录生效值，请只映射由签发方管理的非敏感标签。

对于 Chat 别名，若供应商或指定凭据的预算耗尽，网关会跳过该目标，不占用回退次数。团队或调用方预算耗尽会阻止整个请求。所有目标都超出预算时，Clever 返回 HTTP 429 `budget_exceeded`。

在**模型别名 → 聊天策略**中配置本地 Chat 护栏，也可以为符合条件的文本请求启用精确响应缓存。缓存 TTL 可设置为 1–604,800 秒；设置超过 3,600 秒前须升级全部副本。回退旧版本前，须将相关 TTL 降至 3,600 秒或以下，并确认所有副本已观察到更新。 [聊天策略](../../llm-registry.md#chat-guardrails-and-exact-response-caching)

Chat 缓存默认仅作用于调用方。只有经过授权、可在同一团队使用该别名的可信调用方，才应通过管理 API 将 `cache_scope` 设为 `team`，因为语义复用可能在不同提示下也暴露队友的响应。PUT 时省略该字段会保留现有作用域，设为 `caller` 即可恢复。

如需向调用方展示 Chat 缓存诊断信息，在各副本启动时设置 `CLEVER_LLM_CACHE_DEBUG_HEADERS=true`，默认关闭。命中时返回 `x-clever-cache-layer`，仅语义命中返回 `x-clever-cache-similarity`。即使未写入缓存，新生成的响应也可能带有 `x-clever-cache: miss`。如需将符合条件的有序纯文本内容块数组纳入 TTL 为正值的 Chat 别名的精确缓存，请在每个副本启动时设置 `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true`，默认关闭。该选项不要求语义缓存，不会启用嵌入调用，也不会改变现有的 include_history 行为。如需将纯字符串提示且 `response_format.type=json_object` 的请求纳入 TTL 为正值的 Chat 别名的精确缓存，请在每个副本启动时设置 `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true`（对应 `clever.llm.cache.exact.json.object=true`），默认关闭。该选项只做精确匹配，使用内存或 JDBC 缓存，不会启用嵌入或语义匹配，不支持工具、媒体、流式或 `json_schema`。只有当助手内容恰好是一个有效的 JSON 对象时才会写入缓存，重放时会再次校验，且不改变任何 schema。JSON 模式下，纯文本块数组需要同时开启上述两个选项，文本长度限制不变。语义缓存的 `include_history` 不能替代文本块开关。

若要复用空回答、正文为 null 的明确拒答，以及因 `length` 截断的非空白文本，可在各副本启动时设置 `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true`。此项默认关闭，要求有效期为正且范围为调用方。仅相同调用方的精确文本请求可复用这些回答，到期前可能再次收到同一拒答或不完整答案。JSON 对象和团队范围的规则保持不变。

Chat 输出护栏会分别检查每个返回工具调用的参数，包括跨流式片段的参数。执行模式下，结构化参数命中脱敏规则时会阻止响应，而不是修改参数。输入护栏也会检查所选历史中的函数名和参数，不检查工具调用 ID。结构化字段命中执行模式的脱敏规则时会阻止请求。外部或语义输入检查可能把这些值发送到配置的服务。工具调用的参数是一段以字符串承载的 JSON 文档，因此还会在解析 JSON 字符串转义后再检查一次，以 Unicode 转义隐藏在参数中的词同样会被发现。只有参数会这样检查；函数名、消息内容和其他字段都按原文检查。解析后的文本只用于匹配：命中的参数会被拒绝，不会被改写。配置外部或语义检查时，每个字段仍作为一条文本发送；含有转义的参数以解析后的文本代替原文发送，因此发送的文本数量和总长度不会增加。监控模式下，流式响应逐帧检查并原样交付：关键词规则既匹配原文，也匹配解析后的文本，且结果与提供方如何分帧无关；正则规则对完整的参数同时匹配原文和解析后的文本。 配置外部或语义输出检查时，工具参数可能发送到选定的检查或向量服务。

运维人员可以为 MCP 网关、虚拟服务器、透传路由和其他受支持的推理协议绑定护栏。 [协议和路由绑定](../../llm-registry.md#protocol-and-route-guardrail-bindings)

如需检查 WebSocket 文本，请在 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` 中分别绑定 `realtime` 和 `fun_asr`。仅配置 Chat 不会检查这两条路由。[WebSocket 文本规则](../../llm-realtime-traffic.md#what-the-websocket-guardrails-inspect)逐条检查重组后的完整消息，不检查音频。

对 `speech`、`image_generation`、`image_editing`、`embeddings`、`batches` 和 `fine_tuning`，可绑定本地输入规则，在转发前检查文本或任务创建参数。`audio_transcription` 和 `audio_translation` 支持检查可选提示词及返回的转写或翻译文本。启用强制输出审查时，网关会等转写流结束并通过检查后再发送。检查范围不含上传的二进制文件和生成的媒体。

本地输入规则可检查全部消息（默认）或仅检查最新一轮。每条规则可继承规则集的设置或单独覆盖。Presidio 可通过 `external_guardrails.input_messages` 单独设置输入范围，默认也是 `all`。选择 `latest_turn` 后，对应的检查会跳过已回答的历史消息和 system/developer 指令。Presidio 只接收所选范围内的输入文本。输出检查仍覆盖完整回答。启用逐规则覆盖或更改 Presidio 输入范围前，请先升级所有服务副本。

规则支持忽略大小写的关键词和有界正则。运维可在部署、模型、团队及调用方范围复用策略，并为 Chat Completions 配置基于语义示例的允许和拒绝检查。 [Chat guardrail bindings](../../llm-registry.md#reusable-chat-guardrail-bindings)

升级所有服务副本后，在**聊天策略**中选择[本地敏感信息规则](../../llm-registry.md#local-sensitive-data-rules)。每条规则只能选一种匹配方式。可用 `pii` 选择九种内置检测器之一，也可为自定义正则表达式设置 `capture_group: 1`，只遮盖第一个捕获组。先用模拟样本在 `monitor` 模式下检查误报和漏报，确认后再启用 `enforce`。回退版本前请移除这些规则。

同一编辑器也可以连接 Presidio Analyzer，并通过获授权的向量嵌入别名启用语义缓存。包含对话历史默认关闭；开启后，符合条件的历史文本（包括 system 和 developer 指令）会发送给向量供应商。开启前须升级所有副本，回退旧版本前须关闭该选项。 [外部检查](../../llm-registry.md#external-content-safety-with-presidio) · [语义缓存](../../llm-registry.md#semantic-chat-response-caching)

需要独立脱敏服务时，选择 **Presidio 分析与脱敏服务**，填写两个 HTTPS 基础地址。仅同源地址可共用凭证。选择**遮盖**后可以按实体设置操作，执行模式下选择**阻止**会拦截所有命中。实体列表留空时使用全部识别器。命中文本可能发送至两个服务，启用前请确认两处地址均可信。[双服务配置](../../llm-registry.md#presidio-pipeline)

在**聊天策略**中开启**为单条用户消息添加角色标记**，可在向量化时为单条提示词加上用户角色和末尾换行。该选项（`semantic_cache.include_user_role`）默认关闭，对话历史仍由独立开关控制。开启前须升级全部副本，开启后请重新校准相似度阈值，回退旧版本前须关闭该选项。

升级所有服务副本后，启用**外部护栏**并选择 **OpenAI Moderation**。输入独立的 OpenAI 密钥，将超时设为 50–2,000 毫秒。切换检查服务不会沿用密钥。保存前请核对 `external_guardrails.input_messages`。该选项会将所选范围内的输入文本发送到 `https://api.openai.com/v1/moderations`，使用 `omni-moderation-latest` 审核，监测模式也会发送。默认检查全部消息（`all`），选择 `latest_turn` 可跳过已回答的历史消息和 system/developer 指令。

**监测**模式记录命中后放行。**执行**模式在推理前拦截命中的输入（HTTP 422）。远程审核失败时，执行模式默认返回 HTTP 503。仅在允许此类故障期间继续请求时开启 `fail_open`。[OpenAI Moderation 设置](../../llm-registry.md#openai-moderation-for-input-text)

需要审查输出时，启用**配置 Moderation 服务和输出审查**，核对 HTTPS 基址、模型和字段。切换模式或修改地址后须重新输入密钥。所选文本用换行符拼接发送。即使仅监测，输出也可能包含缓存回复和工具参数。`category_thresholds` 非空时，只按列出的类别判断，分数达到或超过阈值即命中。`output_fail_open` 单独控制输出审查失败时是否放行，默认关闭。

升级所有副本后，选择 **Lakera Guard** 并输入独立的 API 密钥。可检查输入、输出或两者。Clever 会按所选方向把输入以 `user` 角色、输出（含缓存回复和工具参数）以 `assistant` 角色发送至 配置的服务（默认 `api.lakera.ai`），监测模式也会发送。要拦截内容，请在 Lakera 为对应角色开启拦截，并在 Clever 选择**执行**。执行模式会暂存流式输出直至审核完成，监测模式会立即转发。输入、输出各有独立的故障放行开关，默认均关闭。 可填写 `project_id` 为输入和输出指定同一项目，留空使用默认策略。切换项目或恢复默认策略时需重新输入 API 密钥。 [限制和故障处理](../../llm-registry.md#lakera-guard-for-input-text) 仅为可信的 HTTPS 服务填写 `lakera_base_url`。Clever 会追加 `/v2/guard`，并发送密钥与所选文本。切换或清空自定义地址时需重新输入密钥。

在**聊天策略**中选择 Bedrock 护栏、Azure 提示防护或文本审核、两种阿里云服务之一，或可信的自定义 HTTPS 服务。配置独立凭据，再选择检查输入、输出或两者。监测模式也会把文本发往该服务。执行模式会暂存流式输出并复查缓存回复。Lakera 可选择遮盖位置明确的个人信息。请先升级所有副本，再启用这些设置。[凭据、上限与故障处理](../../llm-registry.md#external-chat-screening-services)

仅在自定义服务需要按模型选择规则时启用 `include_model`。输入、输出和缓存审查会在 `model` 字段中发送公开别名。网关不会附带供应商部署名或调用者凭据。

Messages、Responses、Gemini、文本补全和重排可在[协议绑定](../../llm-registry.md#external-review-for-text-protocols)中选用 `external` 定义。设置 `action=block`，检查所有输入消息。监控模式也会向所选服务发送文本。部署时注入密钥，变更后重启每个副本。强制模式需等整段输出审查完成后才发送流内容。

在聊天策略中配置语义选模，或让有限数量的模型共同回答并由评审模型生成最终回复。 [语义路由](../../llm-registry.md#semantic-model-routing) · [多模型评审](../../llm-registry.md#multi-model-ensemble-and-judge)

在**聊天策略 → 语义路由**中打开**会话内沿用已选供应商**，同一调用方就能复用成功匹配的结果。每次 Chat 请求只发一个 `X-Clever-Session-ID` 或 `X-Aisix-Session-ID`。默认空闲 3,600 秒后失效，各网关实例独立维护，重启后清空。命中时跳过向量或分类调用，仍需通过授权并按实际 Chat 调用计费。

要为某条示例单独设置最低得分，请填写 0 到 1 之间的**示例相似度阈值**。留空时沿用策略阈值。在符合条件的示例中，得分最高的示例决定路由。

在**聊天策略 → 多模型集成**中开启**允许裁判流式回复**后，单条纯文本用户消息可以使用 `stream: true`。评审组的回答仅在内部传递。设置 `stream_options.include_usage` 后，成功回答均有用量报告时，网关在 `[DONE]` 前只返回一次总用量。核对账单时请逐次查看调用记录。

评审默认只在非流式回复中展示裁判用量。启用**在非流式回复中显示合计用量**后，网关会加上成功的评审组回复用量。无法核实总数时，回复省略 `usage`。流式回复与各次调用的计费方式不变。

在平台目录的 OpenAI 兼容或 Anthropic 提供方上打开 **API Key 账号**，可以配置备用密钥、查看冷却和供应商上报用量。[供应商账号](../../llm-registry.md#manage-a-secondary-provider-api-key)

在团队的**模型别名**页打开**客户端配置**，复制 Claude Code 或 Codex 命令，并使用已获该别名授权的 Clever 调用令牌。[客户端接入](../../llm-registry.md#connect-claude-code-or-codex)

如果 Codex 发送带命名空间的工具，请选择通过 Chat 转换的 Responses 别名（`responses_bridge`）。第三方原生 Responses 别名会拒绝这类声明。

在 24 小时内将 SDK 响应里的 `x-clever-request-id` 粘贴到**路由解释**。调用者可查看自己的摘要，具备相应范围 `llm.manage` 权限的运维可查看选中目标及尝试时间线。[请求和尝试诊断](../../llm-registry.md#request-and-attempt-diagnostics) 调用方解释使用每节点最近 8,192 条的有界内存视图；跨节点或较早请求首次查询可能返回空解释，后台读取完成后可重试。数据库中断时仅能读取本节点已有的解释。

**401** 检查令牌过期或撤销；**403** 检查团队、会话权限、模型授权和启用状态；**409** 刷新版本；**429** 查看错误码并遵循返回的 `Retry-After`；**502/504** 检查供应商配置及超时；**503** 检查依赖服务或数据库。SSE 开始后如收到错误或未见 `[DONE]` 即结束，此次响应不完整。[API 与租约规则](../../llm-registry.md)

## 相关技术资料

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge 兼容范围](../../COMPATIBILITY.md)
