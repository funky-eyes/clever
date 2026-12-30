# Clever 网关性能报告

[English](README.md) | 简体中文 | [日本語](README.ja-JP.md) | [한국어](README.ko-KR.md)

**2026-12-30** · [MCP](#mcp-comparison) · [LLM](#llm-comparison) · [MCP CSV](results/2026-12-30/mcp.csv) · [LLM CSV](results/2026-12-30/llm.csv)

> Clever 使用 0.4.0-SNAPSHOT。MCP 竞品数据来自 11 月 29 日实测，LLM 竞品数据由 BerriAI 发布。各组环境和功能配置不同。

<a id="mcp-comparison"></a>

## MCP 吞吐与客户端延迟

HTTP/1.1 四并发。Clever 的两种方法各完成 50 万次请求，零错误。

![每秒成功请求数。Clever、AISIX、Context Forge 的 list 分别为 4,911.9、1,337.2、43.5，call 分别为 1,995.0、1,480.0、33.7。](../images/benchmarks/mcp-throughput-2026-12-30.svg)

| 网关 | 方法 | 成功 / 错误 | 成功 QPS | 客户端 P99 / P99.9（ms） | 平均核数 | 平均内存（MiB） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Clever** | `list` | 500,000 / 0 | **4,911.9** | 2.435 / 7.198 | 1.558 | 1,464.4 |
| AISIX 1.11.0 | `list` | 500,000 / 0 | 1,337.2 | 9.290 / 18.309 | 0.705 | 52.0 |
| IBM Context Forge 1.1.1 | `list` | 49,998 / 2 | 43.5 | 421.880 / 542.067 | 1.071 | 815.0 |
| **Clever** | `call` | 500,000 / 0 | **1,995.0** | 5.040 / 11.018 | 1.364 | 1,581.0 |
| AISIX 1.11.0 | `call` | 500,000 / 0 | 1,480.0 | 7.501 / 14.717 | 0.865 | 52.9 |
| IBM Context Forge 1.1.1 | `call` | 10,000 / 0 | 33.7 | 516.938 / 713.965 | 1.262 | 807.0 |

扣除上游等待后，Clever 网关自身 P99 / P99.9 分别为 **1.290 / 4.635 ms**（列表）和 **1.244 / 3.680 ms**（调用）。

<details>
<summary>MCP 测试条件与数据来源</summary>

Clever 在 k3s 上使用 2 核、4 GiB、GraalVM JDK 25、G1、H2 和 `memory` 鉴权。列表返回 4 个工具，调用使用 Spring AI 即时响应工具。压测器使用 Apache HttpClient 5.6.5，11 月使用 Reactor Netty，预热和上游网络路径也有差异。

表中延迟包含网络往返及上游等待。CPU 和内存均按容器统计，Clever 采样 cgroup v2，历史数据来自 cAdvisor。AISIX 的平均内存更低，call 每核吞吐也更高（1,711 对 1,462 QPS）。Context Forge 缩短了测试窗口，list 有 2 次传输错误。

网关自身耗时从请求头解码完成算到响应写完，逐笔扣除上游等待后取分位数。客户端计时包含完整往返。call 正式窗口内，Spring AI 记录 50 万次 HTTP 分派和 50 万次 `immediate` 执行。list 返回四个工具，未调用上游。

[Clever 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474) · [11 月同场对比](#java-comparison-500k) · [三方测试拓扑](#java-comparison-topology)

</details>

<a id="llm-comparison"></a>

## LLM 客户端增量延迟 · 100 RPS

图中只展示成功率 100% 的网关，表中列出全部结果。增量表示经网关转发相对直连增加的延迟。

![成功率 100% 的四组客户端增量 P50 与 P99。Clever 为 3.29 和 22.40 毫秒。](../images/benchmarks/llm-overhead-2026-12-30.svg)

| 网关 | 成功率 | 增量 P50（ms） | 增量 P99（ms） | 平均核数 | 峰值内存（MiB） |
| --- | ---: | ---: | ---: | ---: | ---: |
| LiteLLM Rust | 100% | 0.40 | 0.90 | 0.260 | 659 |
| Bifrost 2.3.0 | 100% | 1.20 | 4.40 | 0.840 | 5,307 |
| Portkey 1.15.2 | 100% | 1.80 | 4.70 | 0.780 | 743 |
| **Clever** | 100% | 3.29 | **22.40** | 0.640 | 2,268 |
| LiteLLM Python | 29.3% | 56,914.80 | 173,336.20 | 3.860 | 16,076 |

Clever、LiteLLM 和 Bifrost 均启用鉴权、预算和限流。Portkey 仅启用负载均衡和重试。

<a id="llm-features"></a>

<details>
<summary>LLM 功能配置、计时方法与数据来源</summary>

Chat 和 Messages 各约一半，约半数请求为流式。输入 1 万至 5 万 token，模拟上游等待 1 至 5 秒。

Clever 运行在 k3s 单副本，4 核、2,800 MiB，正式测量 90 秒。公开组每个网关为 4 核、16 GiB，测量 300 秒。LiteLLM Python 仅 29.3% 请求成功，不用它计算延迟倍数。

**客户端增量**　每笔请求先扣除模拟上游的计划时长，再分别计算经过网关和直连上游的 P99。两组各 9,000 笔，差值为 **32.16 − 9.76 = 22.40 ms**。这个口径仍会受到客户端和网络抖动的影响。

BerriAI 将 LiteLLM 和 Bifrost 的测试配置标为 `full`，将 Portkey 标为 `none`。各产品的校验范围见下表。

| 项目 | Clever | LiteLLM Rust / Python | Bifrost |
| --- | --- | --- | --- |
| 密钥与预算 | 1,000 个委托令牌。调用方、团队、团队成员预算 | 1,000 个虚拟密钥。密钥、用户、团队、成员预算 | 1,000 个虚拟密钥。密钥、团队、客户预算 |
| 速率与并发 | 调用方、团队、成员、目标的 RPM 和 TPM。每调用方并发上限 1,000 | 各预算层级及部署的 RPM 和 TPM，动态限流和单密钥并发限制 | 密钥、团队、客户、模型的 RPM 和 TPM。未启用动态限流或单密钥并发限制 |
| 路由 | 每模型轮询 3 个目标，最多切换 2 次。失败 3 次后冷却 30 秒 | 4 个部署随机分流，重试 2 次。失败 3 次后冷却 30 秒 | 4 个部署，重试 2 次，无冷却 |
| 计费与观测 | PostgreSQL 用量记录、采集 `/metrics`、向 S3 兼容服务导出用量 | PostgreSQL 支出记录、Prometheus、S3 请求日志 | 自有日志存储与预算、遥测插件、S3 日志 |
| 请求头 | 发送了相同的测试头。模拟上游四项计数为空，无法确认等效处理 | 转发、移除、提取计费元数据和注入团队信息 | 过滤和记录请求头，未注入团队信息 |

RPM 和 TPM 分别为每分钟请求数和 token 数。限额高于测试负载。Clever 配置了 100 名用户、10 个团队、20 组模型和 60 个目标，公开组使用 80 个部署。用量导出与请求日志的内容和开销不同。

[Clever d7d9d02dc](https://github.com/funky-eyes/clever/commit/d7d9d02dc38f37a7e1f0c6fb8a993c4f1418c94b) · [BerriAI sweep.csv](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/results/better-benchmarks/sweep.csv) · [BerriAI 功能清单](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/gateways/full-features/README.md#L29-L49) · [Better Benchmarks](https://docs.litellm.ai/blog/better-benchmarks#general-benchmarks)

</details>

<details>
<summary>历史压测（2026 年 11 月）</summary>

<a id="java-comparison-500k"></a>

## MCP 网关对比 · Java benchmark 50 万次复测

三款网关使用同一个 Reactor Netty 1.3.7 Java benchmark，通过 HTTP/1.1 四并发闭环。Clever 和 AISIX 的 list、call 各测 50 万次。每轮先各预热 15,000 次 list、call，等待 5 秒。三款网关均展示来自同一 Spring AI 上游的四个对应工具。

Context Forge 在本配置下吞吐过低，因此缩短了原定的 50 万次测量。list 正式测 5 万次，43.49 QPS。call 补测 1 万次，33.72 QPS。

![MCP 网关对比 · Java benchmark 50 万次复测](../images/benchmarks/mcp-java-comparison-500k.png)

2026-11-29 18:48:59 – 20:13:59 · Context Forge call 2026-11-29 20:56:07 – 21:01:04 (UTC+8)

| 产品 / 版本 | 方法 | 成功 / 错误 | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（核） | 内存均值 / 峰值 | CFS 限流 | 上游实际调用 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms | 1.513 | 1,615 / 1,653 MiB | 6.392% | 0 |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms | 1.427 | 1,711 / 1,766 MiB | 3.781% | 500,000 |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms | 0.705 | 52.0 / 52.3 MiB | 0.000% | 0 |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms | 0.865 | 52.9 / 53.3 MiB | 0.000% | 500,000 |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms | 1.071 | 815 / 964 MiB | 4.044% | 0 |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms | 1.262 | 807 / 809 MiB | 0.068% | 10,000 |

本轮 Clever 的 list 吞吐是 AISIX 的 3.83 倍，call 为 1.33 倍。AISIX 的容器内存更低，call 的 P99 和 P99.9 略低。相比上一轮 Clever HTTP/1.1 Java 测试，本轮 list QPS 高 3.3%，call QPS 低 5.9%。

原定 50 万次 list 因吞吐过低而中止。5 万次 list 复测有 49,998 次成功、2 次传输 SocketException。1 万次 call 在新的临时命名空间补测，沿用相同的 Context Forge 镜像、资源限额、节点分布、benchmark 二进制及 Spring AI 上游 JAR。

<a id="java-comparison-topology"></a>

### 网关对比拓扑与 Pod 配置

对比使用 k3s `v1.35.5+k3s1` 的三台共享 amd64 节点。Kubernetes 显示每台有 4 vCPU、约 7.5 GiB 内存。节点 A 为 Xeon E5-2630 v4（2.20 GHz），节点 B 为 Xeon E5-2630 v3（2.40 GHz），均运行 Rocky Linux 9.4。节点 C 为 Xeon Silver 4114（2.20 GHz），运行 Rocky Linux 9.6。节点规格来自测试后的节点清单，表内 requests 和 limits 来自压测配置。

节点 A 的 Java 负载器通过 HTTP/1.1 访问各产品的 ClusterIP。Clever 和 AISIX 的入口为 `/mcp`，Context Forge 为 `/servers/<id>/mcp`。三款网关在节点 B 顺序受测。正式 `tools/call` 期间，Clever 通过明文 HTTP 直连上游 Pod，AISIX 和 Context Forge 通过明文 HTTP 访问上游 ClusterIP。两条出站路径都到达节点 C 上 Spring AI 的 `:18081/mcp`。正式 `tools/list` 窗口的上游工具调用次数为 0。

| 角色 | 节点 | CPU / 内存请求量 | CPU / 内存限额 |
| --- | --- | --- | --- |
| Java 负载器 | A | 0 CPU / 256 MiB | 4 CPU / 1 GiB |
| Clever | B | 100m CPU / 384 MiB | 2 CPU / 4 GiB |
| AISIX | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Context Forge | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Spring AI 上游 | C | 100m CPU / 384 MiB | 2 CPU / 2 GiB |

负载器在 GraalVM JDK 25 上运行 Reactor Netty 1.3.7 benchmark。Clever 和上游均使用 GraalVM JDK 25、ZGC 和 `-Xms1300m -Xmx1300m`。上游为 Spring AI 2.1.0 WebMVC 压测服务，执行即时返回工具。

Clever 使用委派 Bearer Token 和内存 H2。AISIX 使用 API Key 和独立资源配置。Context Forge 使用临时管理员 JWT、联邦虚拟服务器、SQLite 和两个 Gunicorn worker。本次一次性部署单独放开了路由限流。三款产品的认证、工具目录编码及存储实现有差异。

三款产品使用同一套响应校验和延迟计算。Context Forge 的小适配器向现有 benchmark 入口传入虚拟服务器路径和较长阶段超时。传输、预热、采样、结果校验保持一致。

三款产品均取 cAdvisor 容器 cgroup 用量（含文件内存）。CPU 和 CFS 计数按 Java 正式窗口边界插值。共享节点的背景负载可能影响结果。

| 产品 / 版本 | 产物标识 |
| --- | --- |
| Clever 87adbaeb | `e2d657327c9093fd44c046a3a9f55e0594a6f38f668a698d6f9dd5d72fefcda2` |
| AISIX 1.11.0 | `ghcr.io/api7/aisix@sha256:d9afc83cfac6f743380ac0af1cc009907a6c6d234a1c9505367af1145834f449` |
| IBM Context Forge v1.1.1 | `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

Spring AI JAR SHA-256 `b16f84d080989ad4fbbaf45e7e164b7939a260867ca362bdad253b080d696e21`

<a id="clever-zgc-xms-ab"></a>

### Clever ZGC 只设置最大堆的对照复测

复测时间为 2026-11-29 21:45:57 至 2026-11-29 22:05:02（UTC+8）。每个测量窗口都在节点 B 新建一个 Clever Gateway Pod。节点 A 上的同一个 Java 负载器以 HTTP/1.1 访问 Gateway ClusterIP，call 直连节点 C 上同一个 Spring AI Pod。Clever `87adbaeb` JAR、上游 JAR、benchmark 归档、GraalVM CE 25.4.4.1.1、ZGC、Gateway 的 2 CPU / 4 GiB 限额及内存 H2 配置沿用原对比。每轮 4 并发闭环，list 和 call 各成功预热 15,000 次，等 5 秒后正式测量 50 万次。顺序为固定堆 list、省略 `-Xms` list、省略 `-Xms` call、固定堆 call。

两组均设置 `-Xmx1300m`，固定堆额外设置 `-Xms1300m`。省略 `-Xms` 时，JVM 实际初始堆为 64 MiB、最小堆为 8 MiB。ZGC 可将未用堆内存归还给系统，最低降至最小堆。JVM 实测固定堆为 `ZUncommit=false`，省略 `-Xms` 时为 `ZUncommit=true`。已提交堆表示 JVM 可使用的堆容量，容器 cgroup 用量还包括容器内其他计费内存。省略初始堆参数时，JVM 报告的 ZGC 归还延迟为 300 秒。以下数据来自压测窗口。 [Oracle JDK 25 ZGC 指南](https://docs.oracle.com/javase/jp/25/gctuning/z-garbage-collector.html)

| Gateway JVM | 方法 | 成功 / 错误 | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（核） | 容器内存均值 / 峰值 | CFS 限流 | 已提交堆均值 / 峰值 | 已用堆均值 / 峰值 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `-Xms1300m -Xmx1300m` | `tools/list` | 500,000 / 0 | 4,919.4 | 0.804 / 2.296 / 11.640 ms | 1.566 | 1,622 / 1,658 MiB | 12.403% | 1,300 / 1,300 MiB | 636 / 1,168 MiB |
| `-Xmx1300m` | `tools/list` | 500,000 / 0 | 4,674.9 | 0.845 / 3.542 / 10.739 ms | 1.449 | 1,543 / 1,585 MiB | 5.744% | 1,217 / 1,220 MiB | 557 / 1,202 MiB |
| `-Xms1300m -Xmx1300m` | `tools/call` | 500,000 / 0 | 1,722.5 | 2.314 / 13.049 / 23.058 ms | 1.336 | 1,626 / 1,679 MiB | 5.966% | 1,300 / 1,300 MiB | 533 / 1,140 MiB |
| `-Xmx1300m` | `tools/call` | 500,000 / 0 | 1,578.2 | 2.521 / 12.558 / 22.149 ms | 1.225 | 1,538 / 1,585 MiB | 4.324% | 1,216 / 1,216 MiB | 565 / 1,140 MiB |

省略 `-Xms` 后，与固定堆相比，本轮 Clever 容器平均内存下降 4.9%（list）和 5.4%（call），同轮吞吐分别下降 5.0% 和 8.4%。

容器内存沿用原对比的 cAdvisor cgroup 用量口径，堆取自 Gateway 的 Prometheus 指标。省略 `-Xms` 时，平均已提交堆仍达到上限的 93.6%（list）和 93.5%（call）。每种方法与 JVM 配置在共享节点上各测一个正式窗口。固定堆 call 的 cAdvisor 计数覆盖到该窗口结束前约 3 秒。AISIX 为原对比批次。

<a id="clever-g1-zgc-xmx"></a>

### 仅设置最大堆时的 G1 与 ZGC 对照

正式窗口为 2026-11-29 22:17:05 至 2026-11-29 22:34:10（UTC+8）。两组均使用 Clever `87adbaeb`，沿用同一批产物、节点、直连上游 Pod 的路径、HTTP/1.1 Gateway ClusterIP、GraalVM CE 25.4.4.1.1 和 2 CPU / 4 GiB Gateway 限额。每个窗口启动新的 Gateway JVM，先为两种 MCP 方法各成功预热 15,000 次，等待 5 秒，正式测量 50 万次。顺序为 G1 list、ZGC list、ZGC call、G1 call。

Gateway 分别使用 `-XX:+UseG1GC -Xmx1300m` 和 `-XX:+UseZGC -Xmx1300m`。JVM 报告的初始堆 / 最小堆分别为 G1 64/8 MiB、ZGC 64/8 MiB。G1 的暂停时间目标为 200 ms。G1 可以在 GC 时调整已提交堆容量，以下数据记录带载窗口。 [Oracle JDK 25 G1 指南](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html)

| 收集器 | 方法 | 成功 / 错误 | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（核） | 容器内存均值 / 峰值 | CFS 限流 | 已提交堆均值 / 峰值 | 已用堆均值 / 峰值 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| G1 | `tools/list` | 500,000 / 0 | 4,998.5 | 0.797 / 2.251 / 7.724 ms | 1.469 | 400 / 445 MiB | 6.682% | 108 / 112 MiB | 53 / 88 MiB |
| ZGC | `tools/list` | 500,000 / 0 | 4,469.1 | 0.879 / 4.078 / 10.781 ms | 1.354 | 1,545 / 1,579 MiB | 6.627% | 1,219 / 1,220 MiB | 649 / 1,196 MiB |
| G1 | `tools/call` | 500,000 / 0 | 2,177.9 | 1.833 / 4.744 / 22.825 ms | 1.597 | 415 / 452 MiB | 13.844% | 118 / 118 MiB | 72 / 103 MiB |
| ZGC | `tools/call` | 500,000 / 0 | 2,141.8 | 1.865 / 4.710 / 24.802 ms | 1.619 | 1,543 / 1,579 MiB | 13.532% | 1,217 / 1,218 MiB | 608 / 1,214 MiB |

以 ZGC 为基准，G1 的平均容器内存变化为 -74.1%（list）和 -73.1%（call），吞吐变化为 +11.8% 和 +1.7%。

内存沿用 cAdvisor 容器 cgroup 用量口径，堆取自 Gateway 的 Prometheus 指标。每种收集器和方法各在共享节点上测量一个窗口。上游计数确认每种收集器均正式调用 50 万次。

### Clever 上一轮 Java 结果 · 各协议各方法 50 万次

以下为 2026-11-29 合并前的三协议参考值。本次同批对比使用 HTTP/1.1，并以合并后的版本补跑 Clever。

三协议轮沿用对比轮的节点分工。节点 A 负载器请求量为 0 CPU / 256 MiB，限额 4 CPU / 1 GiB。节点 B Gateway 请求量为 100m CPU / 512 MiB，限额 2 CPU / 4 GiB。节点 C 上游请求量为 100m CPU / 512 MiB，限额 2 CPU / 2 GiB。客户端均打 ClusterIP 的 `:6011/mcp`，HTTP/1.1 与 h2c 走 TCP，HTTP/3 走 UDP 并校验证书。Gateway 直连上游 Pod 的明文 HTTP `:18081/mcp`。Clever 使用内存 H2，Gateway 和 Spring AI 上游使用 GraalVM JDK 25、ZGC 和 `-Xms1300m -Xmx1300m`。

该轮使用另一份上游 JAR，SHA-256 为 `e3bac3c59c92600d47aa432c5acdcf52a83f31d115743eac71cdf32459f7cf8b`。

| HTTP | 方法 | 成功 / 错误 | QPS | 平均 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| HTTP/1.1 | `tools/list` | 500,000 / 0 | 4,962.1 | 0.796 / 1.582 / 7.318 ms |
| HTTP/1.1 | `tools/call` | 500,000 / 0 | 2,097.6 | 1.904 / 6.373 / 16.779 ms |
| HTTP/2 h2c | `tools/list` | 500,000 / 0 | 4,757.2 | 0.838 / 1.627 / 5.286 ms |
| HTTP/2 h2c | `tools/call` | 500,000 / 0 | 2,036.4 | 1.964 / 5.588 / 13.106 ms |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,564.7 | 1.558 / 2.579 / 6.196 ms |
| HTTP/3 TLS | `tools/call` | 500,000 / 0 | 1,643.9 | 2.432 / 6.166 / 12.746 ms |

[AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP 一小时 HTTP/2 长稳压测（2026-11-29）

list 和 call 分别按 2,000 QPS 调度一小时，14,398,953 次已投递请求全部返回有效响应，负载器记录 1,047 次计划请求未发出。两副本的 1,078 次状态采样均为 Ready，零重启、零 OOM。

![HTTP/2 每分钟吞吐、客户端延迟、Gateway CPU、内存、CFS 限流和 Ready 状态曲线](../images/benchmarks/mcp-ha-soak-2026-11-29.png)

| 方法 | 有效 / 计划 | QPS | 平均 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

<a id="mcp-ha-soak-topology"></a>

### 一小时长稳拓扑与 Pod 配置

k3s 版本和 A、B、C 节点配置见[网关对比拓扑](#java-comparison-topology)。节点 C 的 Java 负载器通过 HTTP/2 h2c 访问 Gateway ClusterIP 的 `:6011/mcp`。Service 将连接分配给节点 A、B 上的 Clever 副本。两副本的注册表与认证数据共享同一个 PostgreSQL 16 Service（5432）。`tools/call` 通过明文 HTTP 访问上游 ClusterIP 的 `:18081/mcp`，由节点 A、C 的 Spring AI 副本处理。因此负载器与一个上游副本及数据库共享节点 C。

| 角色 | 节点 | CPU / 内存请求量 | CPU / 内存限额 |
| --- | --- | --- | --- |
| Java 负载器 | C | 100m CPU / 256 MiB | 4 CPU / 1,536 MiB |
| Gateway A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Gateway B | B | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI 上游 A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI 上游 B | C | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| PostgreSQL 16 | C | 0 CPU / 256 MiB | 1 CPU / 1,536 MiB |

负载器使用 GraalVM CE 25.4.4.1.1、Reactor Netty 1.3.7、`-Xms256m -Xmx768m`、4 个 Netty 事件循环线程及 32 个 h2c 连接池。每种方法按 2,000 QPS 调度，在途请求上限为 512。两个 Clever Gateway（提交 `87adbaeb`，通过 `bin/clever run` 启动）和两个 Spring AI 2.1.0 WebMVC 上游均使用 GraalVM CE 25.4.4.1.1、ZGC 和 `-Xms1300m -Xmx1300m`。负载器以约 1,000 QPS 为每种方法成功预热 15,000 次，等待 5 秒后通过一分钟预检。

首分钟因负载器调度延迟漏投 23 次。第 48 分钟触及 512 个在途请求上限，漏投 1,024 次。同期 15 秒采样中 Gateway A 的 HTTP/2 request 阶段均值为 21.75 ms，Gateway B 为 1.68 ms。该区间的 cgroup 采样没有显示持续 CPU 限流。随后两种方法恢复到各 2,000 QPS，上游确认正式调用 7,199,474 次。

| Pod | 平均 CPU（核） | 内存均值 / 峰值 | CFS 限流 |
| --- | ---: | ---: | ---: |
| gateway-a | 1.159 | 1,522 / 1,561 MiB | 0.512% |
| gateway-b | 1.126 | 1,870 / 2,048 MiB | 0.474% |
| upstream-a | 0.330 | 1,473 / 1,508 MiB | 0.000% |
| upstream-b | 0.366 | 1,479 / 1,516 MiB | 0.003% |
| postgres | 0.025 | 50 / 98 MiB | 0.000% |
| client | 0.878 | 307 / 375 MiB | 0.000% |

延迟汇总 60 个窗口的全部成功响应。内存按容器 cgroup 每 5 秒采样，包含文件内存。CFS 为触发限流的调度周期占比。Gateway B 内存峰值触到 2 GiB 限额，期间零 OOM，JVM 堆前后半小时均值分别为 588 和 587 MiB。

</details>
