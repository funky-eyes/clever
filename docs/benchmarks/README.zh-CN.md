# Clever 网关性能报告

[English](README.md) | 简体中文 | [日本語](README.ja-JP.md) | [한국어](README.ko-KR.md)

**2026-12-30**　·　[MCP](#mcp-comparison)　·　[LLM](#llm-comparison)　·　[功能配置](#llm-features)　·　[Clever B1 与交叉压测](#mcp-http1-b1-2026-12-30)　·　[11 月同场对比](#java-comparison-500k)

**MCP**　四并发下，Clever B1 的工具列表达到 **4,911.9 QPS**，工具调用达到 **1,995.0 QPS**，两项吞吐均高于 AISIX 和 Context Forge 的历史记录。

**LLM**　100 RPS 下，经 Clever 转发的客户端 P99 比直连高 **22.40 ms**。BerriAI 公布的 LiteLLM Rust 和 Bifrost 增量分别为 0.90 和 4.40 ms。

> 本次只复测 Clever MCP。MCP 竞品沿用 11 月实测，LLM 使用 12 月 30 日的 Clever 实测和 BerriAI 公开数据。环境、功能开关和测量时长有差异，数值仅适用于表中场景。

<a id="mcp-comparison"></a>

## MCP 吞吐与客户端延迟

三组均用 HTTP/1.1 四并发闭环。`tools/list` 返回四个工具，`tools/call` 调用 Spring AI 的即时响应工具。Clever B1 是 12 月 30 日优化后的首轮，使用 Apache HttpClient。11 月 29 日的两组参照使用 Reactor Netty，预热方式和上游网络路径也有差异。

![每秒成功请求数。Clever B1、AISIX、Context Forge 的 list 分别为 4,911.9、1,337.2、43.5，call 分别为 1,995.0、1,480.0、33.7。](../images/benchmarks/mcp-throughput-2026-12-30.svg)

| 网关 | 方法 | 成功 / 错误 | 成功 QPS | 客户端 P99 / P99.9（ms） | 平均核数 | 平均内存（MiB） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Clever B1** | `list` | 500,000 / 0 | **4,911.9** | 2.435 / 7.198 | 1.558 | 1,464.4 |
| AISIX 1.11.0 | `list` | 500,000 / 0 | 1,337.2 | 9.290 / 18.309 | 0.705 | 52.0 |
| IBM Context Forge 1.1.1 | `list` | 49,998 / 2 | 43.5 | 421.880 / 542.067 | 1.071 | 815.0 |
| **Clever B1** | `call` | 500,000 / 0 | **1,995.0** | 5.040 / 11.018 | 1.364 | 1,581.0 |
| AISIX 1.11.0 | `call` | 500,000 / 0 | 1,480.0 | 7.501 / 14.717 | 0.865 | 52.9 |
| IBM Context Forge 1.1.1 | `call` | 10,000 / 0 | 33.7 | 516.938 / 713.965 | 1.262 | 807.0 |

表中延迟包含网络往返及上游等待。CPU 和内存均按容器统计，B1 采样 cgroup v2，历史数据来自 cAdvisor。AISIX 的平均内存更低，call 每核吞吐也更高（1,711 对 1,462 QPS）。Context Forge 缩短了测试窗口，list 有 2 次传输错误。

[MCP CSV](results/2026-12-30/mcp.csv) · [Clever B1 与交叉压测](#mcp-http1-b1-2026-12-30) · [11 月同场对比](#java-comparison-500k) · [三方测试拓扑](#java-comparison-topology)

<a id="llm-comparison"></a>

## LLM 客户端增量延迟 · 100 RPS

Chat 和 Messages 各约一半，约半数请求为流式。输入 1 万至 5 万 token，模拟上游等待 1 至 5 秒。图中仅列成功率 100% 的组别，表中保留所有 100 RPS 记录。

![成功率 100% 的四组客户端增量 P50 与 P99。Clever 为 3.29 和 22.40 毫秒。](../images/benchmarks/llm-overhead-2026-12-30.svg)

| 网关 | 测试配置 | 成功率 | 增量 P50（ms） | 增量 P99（ms） | 平均核数 | 峰值内存（MiB） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| LiteLLM Rust | BerriAI `full` | 100% | 0.40 | 0.90 | 0.260 | 659 |
| Bifrost 2.3.0 | BerriAI `full` | 100% | 1.20 | 4.40 | 0.840 | 5,307 |
| Portkey 1.15.2 | 仅路由 `none` | 100% | 1.80 | 4.70 | 0.780 | 743 |
| **Clever** | `memory` 异步计费 | 100% | 3.29 | **22.40** | 0.640 | 2,268 |
| LiteLLM Python | BerriAI `full` | 29.3% | 56,914.80 | 173,336.20 | 3.860 | 16,076 |

Clever 运行在 k3s 单副本，4 核、2,800 MiB，正式测量 90 秒。公开组每个网关为 4 核、16 GiB，测量 300 秒。LiteLLM Python 仅 29.3% 请求成功，不用它计算延迟倍数。

### 为什么 Clever 有两个 P99

**客户端增量**　每笔请求先扣除模拟上游的计划时长，再分别计算经过网关和直连上游的 P99。两组各 9,000 笔，差值为 **32.16 − 9.76 = 22.40 ms**。这个口径仍会受到客户端和网络抖动的影响。

**网关自身**　从请求头解码完成计到响应写完，逐笔扣除与上游交换重叠的时间，再取分位数。P99 为 **8.829 ms**，P99.9 为 **32.168 ms**。该口径仅用于 Clever 内部分析。含预热共 24,000 笔均已逐笔对账，停压后 1.81 秒内观察到队列持续为零。

<a id="llm-features"></a>

### 每组实际启用了哪些功能

`full` 是 BerriAI 为这组压测定义的功能组合，各产品实现有差异。Portkey 的 `none` 组只做四目标负载均衡和重试，未启用表中的鉴权、限流或日志。Clever 采用自己的 `memory` 模式，前台从快照校验权限并在进程内预留额度，后台批量结算。

| 项目 | Clever | LiteLLM Rust / Python | Bifrost |
| --- | --- | --- | --- |
| 密钥与预算 | 1,000 个委托令牌。调用方、团队、团队成员预算 | 1,000 个虚拟密钥。密钥、用户、团队、成员预算 | 1,000 个虚拟密钥。密钥、团队、客户预算 |
| 速率与并发 | 调用方、团队、成员、目标的 RPM 和 TPM。每调用方并发上限 1,000 | 各预算层级及部署的 RPM 和 TPM，动态限流和单密钥并发限制 | 密钥、团队、客户、模型的 RPM 和 TPM。未启用动态限流或单密钥并发限制 |
| 路由 | 每模型轮询 3 个目标，最多切换 2 次。失败 3 次后冷却 30 秒 | 4 个部署随机分流，重试 2 次。失败 3 次后冷却 30 秒 | 4 个部署，重试 2 次，无冷却 |
| 计费与观测 | 异步写 PostgreSQL、采集 `/metrics`、向 S3 兼容服务导出用量 | PostgreSQL 支出记录、Prometheus、S3 请求日志 | 自有日志存储与预算、遥测插件、S3 日志 |
| 请求头 | 发送了相同的测试头。模拟上游四项计数为空，无法确认等效处理 | 转发、移除、提取计费元数据和注入团队信息 | 过滤和记录请求头，未注入团队信息 |

RPM 和 TPM 分别为每分钟请求数和 token 数。限额高于测试负载。Clever 配置了 100 名用户、10 个团队、20 组模型和 60 个目标，公开组使用 80 个部署。用量导出与请求日志的内容和开销不同。

[LLM CSV](results/2026-12-30/llm.csv) · [Clever d7d9d02dc](https://github.com/funky-eyes/clever/commit/d7d9d02dc38f37a7e1f0c6fb8a993c4f1418c94b) · [BerriAI sweep.csv](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/results/better-benchmarks/sweep.csv) · [BerriAI 功能清单](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/gateways/full-features/README.md#L29-L49) · [Better Benchmarks](https://docs.litellm.ai/blog/better-benchmarks#general-benchmarks)

---

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 复测 · B1（2026-12-30）

B1 为优化后首轮，两个方法各完成 50 万笔，零错误。合并优化后的两轮，list 为 4,849.8 QPS，call 为 1,997.8 QPS。

| B1 方法 | QPS | 客户端均值 / P99 / P99.9（ms） | 网关自身均值 / P99 / P99.9（ms） | 上游往返均值（ms） | 上游执行次数 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 | 0.000 | 0 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 | 0.966 | 500,000 |

网关自身耗时从请求头解码完成算到响应写完，逐笔扣除上游等待后取分位数。客户端计时包含完整往返。call 正式窗口内，Spring AI 记录 50 万次 HTTP 分派和 50 万次 `immediate` 执行。list 返回四个工具，未调用上游。

| B1 方法 | JVM 平均占核 | 平均 / 峰值 RSS（MiB） | G1 暂停次数 | 累计 / 最长暂停（ms） | CFS 限流周期占比 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 1.539 | 321.8 / 338.1 | 441 | 711.53 / 21.08 | 0.098% |
| `tools/call` | 1.345 | 320.1 / 344.7 | 1,105 | 2,009.53 / 29.48 | 0.000% |

### ABBA 交叉压测 · 按版本合并

A 为优化前基线，B 为本次请求路径优化版。

| 合并轮次 | QPS | JVM 平均占核 | 平均 RSS（MiB） | G1 暂停合计（ms） | 网关自身 P99 / P99.9（ms） |
| --- | ---: | ---: | ---: | ---: | ---: |
| A · `tools/list` | 4,465.1 | 1.621 | 347.1 | 1,881.2 | 1.445 / 5.526 |
| B · `tools/list` | 4,849.8 | 1.555 | 320.9 | 1,440.3 | 1.383 / 4.668 |
| A · `tools/call` | 1,886.6 | 1.375 | 350.7 | 3,555.4 | 1.386 / 3.683 |
| B · `tools/call` | 1,997.8 | 1.339 | 326.6 | 3,696.5 | 1.215 / 3.513 |

按 A1 → B1 → B2 → A2 顺序测试，每轮重启网关和压测器。每个版本各方法合计 100 万笔，零错误。QPS 为成功总数除以正式总秒数，分位数从合并后的逐笔样本计算。list 和 call 吞吐分别提高 8.62% 和 5.89%。call 累计暂停增加 3.97%，其中 B1 出现一次 29.48 ms 的 G1 Remark 暂停。

<details>
<summary>测试条件与产物摘要</summary>

k3s 三台节点均运行 GraalVM JDK 25。网关绑定 CPU 0–1，限额 2 核 / 4 GiB，使用 G1、`-Xmx1300m`，省略 `-Xms`，开启 H2、`memory` 授权和委派 API 令牌。压测器绑定 CPU 1–3（限额 4 核 / 1 GiB），Spring AI 绑定 CPU 2–3（限额 2 核 / 2 GiB）。CPU 与 RSS 均取自网关 JVM 进程。

Apache HttpClient 5.6.5 压测器采用四并发闭环。先分别预热 list 和 call 各 15,000 笔，带认证访问 `/metrics` 8 次，等待 5 秒。再分别在各自正式窗口前额外预热 list 12 万笔、call 7.5 万笔。B1 正式测量时间为北京时间 15:06–15:13。

两个测试包使用相同的计时改动，由单独的压测器控制测量窗口。下方链接指向两版生产源码。压测后仅补充了测试。[11 月三方对比](#java-comparison-500k) 的压测客户端和预热方式与本轮不同。AISIX 和 Context Forge 沿用历史记录，未参与本轮复测。结果仅代表所测负载。

[A · c76a64844](https://github.com/funky-eyes/clever/commit/c76a64844d1270a5cd43883f0459b83d0b94f1db) → [B · 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474)

| 产物 | SHA-256 |
| --- | ---: |
| A · Gateway JAR | `2a55f730c56a99f287a0c41da021b84890cb6324c36cff5127a47047a94e4041` |
| B · Gateway JAR | `1733227ce39f87a045ebbc5ddfe0e5092ddd87290c99101af59fbbee743efb34` |
| clever-benchmark.jar | `41360d3b6a904ff350f81cd17933b7c5696feb9c2f943c3ec55ced5a4f2e97c4` |
| BenchmarkMain.class | `1030deb1a72feabd86e64c0c605b04e11788dbc2eae8b32a1741ddbd79ff486f` |
| Spring AI JAR | `662d14fad7bcd9f5fc63047b5241dee937f8c7564d46d9df458a127d50de9b07` |

</details>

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

[11 月 25 日历史对比](#earlier-comparison) · [AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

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

相比 11 月 26 日的 Go 负载器长稳，list 平均 RT 从 1.699 ms 降至 1.428 ms，call 从 2.881 ms 降至 2.865 ms。call 的每分钟 P99.9 中位数从 28.659 ms 升至 44.201 ms。旧轮次记录了 6 次无效 MCP 响应。两轮都使用共享节点，负载器实现有差异。

## 测试环境与口径

- k3s 共享集群：一个网关、一个 Spring AI MCP 上游和一个负载生成器分别位于三个节点。
- 网关及上游运行 GraalVM CE 25.4.4.1.1；网关 JAR SHA-256：`0cf8dfd1d57ede346556674ca23cac9f4ed7a4506f5443309f1d8e134980e40e`，上游 JAR SHA-256：`1ec0b5e946462fdd46120f7313fdf9217c19e9bb16050e667b46d703c93f3122`。未独立证明这些现成二进制与源码树的对应关系。
- 两个服务的限制均为 2 CPU / 2 GiB；网关请求 20m CPU / 512 MiB，上游请求 100m CPU / 512 MiB，QoS 为 Burstable。结果属于诊断数据，不满足请求值和限制值均为 2 CPU / 2 GiB 的隔离条件。
- 网关使用内存 H2 和人类委派 API Token。该结果未证明符合每请求 JDBC 重新验证账号、团队和角色的要求。
- `tools/list` 测量内存目录；`immediate` 立即响应，不模拟等待，也不分配指定大小的内存。`sleep_1ms`、`sleep_5ms` 和 `sleep_10ms` 在虚拟线程上模拟等待，sleep 时长是下限。
- 四个进程、总并发 4，闭环负载。每个测量项先分别预热 `tools/list` 和 `tools/call` 各 15,000 次，等待 5 秒，再测量 500,000 次。sleep 项的 call 预热调用对应 Tool；list 项使用 `immediate`。延迟分位数仅包含成功请求。
- HTTP/1.1、HTTP/2 为明文，HTTP/3 使用证书校验的 TLS；各协议条件并非完全相同。内存采样为 cgroup `memory.current`，包含文件缓存；`memory.peak` 是容器生命周期峰值，不能当作某轮峰值。

正式门槛还要求所有立即响应协议运行零错误、客户端容量充足、服务无 CPU 限流，并补齐 `request_local` 未覆盖的网关工作。本次未达到这些证明条件。sleep 场景按用户要求执行。

## 双预热后的测量结果

每项 500,000 次成功、零客户端错误；每次 call 的对应上游计数均恰好增加 500,000。预热与测量分别运行，测量时重新建立连接。

| 协议 | 场景 | 成功 / 错误 | 吞吐量 | 客户端均值 / P95 / P99 / P99.9 |
| --- | --- | ---: | ---: | --- |
| HTTP/1.1 明文 | `tools/list` | 500,000 / 0 | 1,803.821 次/秒 | 2.206 / 2.972 / 5.416 / 11.612 ms |
| HTTP/1.1 明文 | `tools/call immediate` | 500,000 / 0 | 1,204.651 次/秒 | 3.307 / 4.555 / 7.467 / 13.307 ms |
| HTTP/1.1 明文 | `tools/call sleep_1ms` | 500,000 / 0 | 898.161 次/秒 | 4.442 / 5.383 / 7.771 / 12.616 ms |
| HTTP/1.1 明文 | `tools/call sleep_5ms` | 500,000 / 0 | 459.095 次/秒 | 8.704 / 9.778 / 12.762 / 17.915 ms |
| HTTP/1.1 明文 | `tools/call sleep_10ms` | 500,000 / 0 | 288.748 次/秒 | 13.844 / 14.967 / 18.130 / 23.394 ms |
| HTTP/2 明文 | `tools/list` | 500,000 / 0 | 2,542.763 次/秒 | 1.549 / 2.050 / 4.412 / 10.308 ms |
| HTTP/2 明文 | `tools/call immediate` | 500,000 / 0 | 1,456.937 次/秒 | 2.734 / 3.695 / 6.424 / 12.260 ms |
| HTTP/2 明文 | `tools/call sleep_1ms` | 500,000 / 0 | 993.184 次/秒 | 4.017 / 5.002 / 8.329 / 14.707 ms |
| HTTP/2 明文 | `tools/call sleep_5ms` | 500,000 / 0 | 487.810 次/秒 | 8.192 / 9.151 / 12.354 / 18.022 ms |
| HTTP/2 明文 | `tools/call sleep_10ms` | 500,000 / 0 | 300.003 次/秒 | 13.325 / 14.308 / 17.338 / 22.362 ms |

| 协议 | 场景 | 成功 / 错误 | 吞吐量 | 客户端均值 / P95 / P99 / P99.9 |
| --- | --- | ---: | ---: | --- |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,198.313 次/秒 | 1.812 / 2.582 / 4.443 / 10.309 ms |
| HTTP/3 TLS | `tools/call immediate` | 500,000 / 0 | 1,437.306 次/秒 | 2.773 / 4.197 / 7.645 / 13.626 ms |
| HTTP/3 TLS | `tools/call sleep_1ms` | 500,000 / 0 | 1,029.352 次/秒 | 3.875 / 4.849 / 7.150 / 12.692 ms |
| HTTP/3 TLS | `tools/call sleep_5ms` | 500,000 / 0 | 484.873 次/秒 | 8.243 / 9.356 / 12.225 / 17.717 ms |
| HTTP/3 TLS | `tools/call sleep_10ms` | 500,000 / 0 | 298.103 次/秒 | 13.409 / 14.595 / 17.708 / 23.607 ms |

### 网关与上游耗时

`request_local` 从请求头解码后开始，排除该请求的上游等待，并非 CPU 时间或完整网关耗时。HTTP/1.1 每项均包含一次额外指标抓取事件；Tool 内耗时不包含上游协议处理和网络。

| 协议 | 场景 | 网关 `request_local` 均值 | 上游 Tool 内均值 |
| --- | --- | ---: | ---: |
| HTTP/1.1 | list / immediate | 0.525 / 0.718 ms | — / 0.000149 ms |
| HTTP/1.1 | sleep 1 / 5 / 10 ms | 0.719 / 0.767 / 0.803 ms | 1.154 / 5.178 / 10.188 ms |
| HTTP/2 | list / immediate | 0.362 / 0.570 ms | — / 0.000162 ms |
| HTTP/2 | sleep 1 / 5 / 10 ms | 0.596 / 0.638 / 0.683 ms | 1.157 / 5.181 / 10.194 ms |

HTTP/3 的 list、immediate、sleep 1 / 5 / 10 ms `request_local` 均值依次为 0.391、0.625、0.622、0.719 和 0.767 ms；immediate 与三个 sleep 的上游 Tool 内均值为 0.000165、1.140、5.170 和 10.179 ms。HTTP/2 使用 h2c prior knowledge，每个 worker 一条连接，不是多路复用压测。

较宽采集窗口内：HTTP/1.1 immediate 网关出现 1 个限流周期；HTTP/2 list、immediate 网关分别为 41、9 个周期，sleep 10 ms 客户端为 1 个周期；HTTP/3 list 为网关 5 个、客户端 1 个，immediate 网关 43 个，sleep 5 ms 客户端 1 个。其余测量项的三端未增加限流周期。

## HTTP/3 首次预热异常

2026-11-26 为开启 UDP 6011 和 TLS 重启网关 JVM，重新创建 H2 数据库及测试凭据，使用同一 JAR 和 GraalVM 镜像，20 次 HTTP/3 连通检查成功。首次 list 预热 15,000 次全部成功，但 immediate call 预热有 1 次 10 秒超时（14,999 成功、1 错误），随后停止。原因未确定；独立重试的双预热和正式测量成功，并不能解释首次超时。HTTP/3 的 JVM 重启、认证状态和 TLS 与前两协议不同，限制直接比较。

## 资源

CPU 为 cgroup `usage_usec` 差值除以两次资源快照间隔，采集窗口略大于客户端测量窗口。内存为测量窗口内约每 10 秒的 `memory.current` 样本的算术平均和采样最大值，包含文件缓存，并非进程 RSS 或精确峰值；客户端 CPU 包含负载 Pod 内全部活动。单次 4 并发闭环运行不能证明容量或固定到达率下的表现。

| 协议 | 场景 | 网关 / 上游 / 客户端 CPU 核数 | 三端内存均值 MiB | 三端采样峰值 MiB | 样本数 |
| --- | --- | --- | --- | --- | ---: |
| h1 | list | 0.598 / 0.003 / 2.807 | 790.0 / 774.6 / 201.3 | 830.0 / 774.8 / 201.7 | 26 |
| h1 | immediate | 0.879 / 0.379 / 1.899 | 891.3 / 779.6 / 202.1 | 951.6 / 804.3 / 202.6 | 39 |
| h1 | sleep_1ms | 0.648 / 0.292 / 1.448 | 990.2 / 786.2 / 204.7 | 1033.8 / 794.4 / 205.3 | 52 |
| h1 | sleep_5ms | 0.360 / 0.158 / 0.755 | 1084.5 / 787.1 / 208.1 | 1139.4 / 787.8 / 208.5 | 102 |
| h1 | sleep_10ms | 0.242 / 0.103 / 0.478 | 1177.2 / 788.3 / 210.6 | 1220.5 / 825.1 / 211.2 | 163 |
| h2 | list | 0.912 / 0.003 / 2.027 | 1304.7 / 788.1 / 236.9 | 1343.2 / 788.5 / 257.3 | 18 |
| h2 | immediate | 1.059 / 0.349 / 1.166 | 1396.7 / 788.4 / 238.0 | 1437.5 / 788.7 / 259.9 | 32 |
| h2 | sleep_1ms | 0.732 / 0.300 / 0.793 | 1488.2 / 788.8 / 241.6 | 1531.2 / 794.3 / 262.8 | 47 |
| h2 | sleep_5ms | 0.390 / 0.157 / 0.396 | 1581.1 / 788.8 / 244.3 | 1623.9 / 789.4 / 265.7 | 96 |
| h2 | sleep_10ms | 0.256 / 0.100 / 0.247 | 1674.2 / 789.2 / 247.5 | 1718.2 / 814.6 / 268.7 | 157 |
| h3 | list | 0.926 / 0.002 / 2.604 | 1721.5 / 789.6 / 321.7 | 1757.3 / 790.0 / 405.0 | 22 |
| h3 | immediate | 1.197 / 0.346 / 1.567 | 1798.4 / 790.0 / 310.7 | 1857.6 / 792.6 / 379.3 | 33 |
| h3 | sleep_1ms | 0.862 / 0.317 / 1.172 | 1854.9 / 790.2 / 312.4 | 1884.6 / 790.8 / 382.1 | 46 |
| h3 | sleep_5ms | 0.447 / 0.162 / 0.583 | 1876.7 / 790.3 / 316.2 | 1915.2 / 791.0 / 385.0 | 97 |
| h3 | sleep_10ms | 0.289 / 0.102 / 0.370 | 1944.0 / 790.4 / 319.8 | 1971.8 / 794.9 / 389.2 | 158 |

网关 `memory.current` 随整个长时间测试逐步上升，不能把表格视作各场景独立稳态内存。最终 `memory.stat` 约为 272 MiB 匿名内存和 1,690 MiB 文件缓存；`memory.events` 无 `max`、OOM 或 OOM kill，测试 Pod 无重启。HTTP/3 重启 JVM 后仍使用同一 Pod，cgroup 内存历史跨越之前轮次。

测量当时核对了所有 15 项各 500,000 个正延迟样本和两项预热成功数；原始样本现已从工作区移除，无法仅凭报告重新计算。立即响应 Tool 不是指定 CPU 饱和计算或大块内存分配压测；这些结果不能证明生产容量、发布验收或人类委派 Token 每请求 JDBC 验证。

## 早期诊断：预热 2,000 次

该 HTTP/1.1 list 轮次只预热 2,000 次，不符合后续 15,000 次口径，因此另行记录：500,000 次成功、零错误，1,799.729 次/秒，客户端均值 / P95 / P99 / P99.9 为 2.207 / 2.921 / 5.248 / 11.278 ms。测量 277.820 秒，四个客户端进程平均 2.830 核；网关有 3 个限流周期、9,710 µs 限流。`request_local` 差值为 266.598407445 秒 / 500,005 个事件，约 0.533 ms；多出的事件含指标抓取，不是精确的 500,000 次匹配结果。

<a id="earlier-comparison"></a>
## 早期产品对比：2 CPU / 4 GiB

2026-11-25 的诊断对比使用单个网关 Pod、4 并发 HTTP/1.1 客户端和不同节点上的 Spring AI 上游。Clever、AISIX 分别完成 500,000 次 list 和 call 且零错误。Context Forge call 因性能低而提前停止；独立 list 轮次完成 10,000 次。Clever 和 Context Forge 各暴露 4 个 Tool，AISIX 暴露 1 个；认证路径和内存计量方式也不同，不构成严格等价的容量排名。

| 产品 / 版本 | 方法 | 测量请求 | QPS | 客户端均值 / P99 | 平均 CPU | 平均内存 | CFS 限流 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever `0.3.42` | `tools/call` | 500,000 / 0 错误 | 2,022.7 | 1.977 / 5.776 ms | 1.572 核 (78.6%) | 604 MiB | 432 / 2,742 周期 (15.75%); 19.59 s |
| Clever `0.3.42` | `tools/list` | 500,000 / 0 错误 | 4,451.5 | 0.898 / 2.595 ms | 1.342 核 (67.1%) | 698 MiB | 2 / 1,382 周期 (0.14%); 0.004 s |
| AISIX `1.11.0` | `tools/call` | 500,000 / 0 错误 | 1,795.7 | 2.227 / 4.595 ms | 1.034 核 (51.7%) | 17.32 MiB | 0 / 2,721 周期 |
| AISIX `1.11.0` | `tools/list` | 500,000 / 0 错误 | 1,724.1 | 2.320 / 5.386 ms | 1.031 核 (51.6%) | 17.09 MiB | 0 / 2,892 周期 |
| IBM Context Forge `v1.1.1` | `tools/call` (部分) | ~39,541 上游成功 / 500,000 目标；错误总数不可得 | ~48.8 | 不可得 | 1.820 核 (91.0%) | 817.7 MiB | 69 / 7,959 周期 (0.87%); 1.842 s |
| IBM Context Forge `v1.1.1` | `tools/list` | 10,000 / 0 错误 | 78.878 | 50.699 / 98.203 ms | 2.024 核 (101.2%*) | 781.5 MiB | 367 / 1,342 周期 (27.35%); 0.240 s |

Context Forge 的约 39,541 次 call 来自上游计数增量 54,541 减去 15,000 次预热，是估算值；部分窗口约 810 秒，客户端没有最终延迟或错误汇总。其独立 list 轮次预热 15,000 次、等待 5 秒后测量 10,000 次，P50 / P95 / P99 为 34.182 / 81.289 / 98.203 ms；97 个 cAdvisor 样本工作集均值 / 峰值为 781.5 / 781.9 MiB。插值 CPU 为 2.024 核，应理解为接近 2 核配额饱和；367 / 1,342 个 CFS 周期限流，累计 0.240 秒。10,000 次结果不能替代 500,000 次。

Clever `0.3.42` 源码 SHA 为 `f2756fafa64bee1df368b4910bca6513b6b3756b`，JAR SHA-256 为 `a3eee4b019a15b4686fbfc8030dcefcd637643d1376afe1cccc12d9c41d843cc`；AISIX `1.11.0` amd64 OCI manifest 为 `sha256:3ac44d5e0f19ec5471fe64a0b037dc322b8cf9accc55bd4897fad176878e434d`；Context Forge `v1.1.1` 为 `sha256:88479e8dc90867656ee89c9b79b7cff53464f4ec33f56b71e4ead4e43519ba40`。Context Forge 使用 2 个 Gunicorn worker、临时 SQLite、`TOOL_RATE_LIMIT=1000000`、`TOOL_CONCURRENT_LIMIT=10`，基准环境临时关闭路由限流；Bearer 认证和 SSRF 防护保持开启。其官方[配置](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/docs/docs/manage/configuration.md)、[限流说明](https://github.com/IBM/mcp-context-forge/discussions/6449)和 [Helm values](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/charts/mcp-stack/values.yaml)记录相关设置。

Clever 使用 human API Token 快照路径，AISIX 使用 API key，Context Forge 使用 JWT；它们并不等价。Clever 内存为 `memory.current`，其他两个产品为 cAdvisor working set，不能据此排序。CFS 限流周期比例不是损失的 CPU 时间比例。Clever 的 `request_local` call / list 均值为 0.492 / 0.326 ms。Context Forge 的部分 call 和短 list 显示该配置性能较低，但不能证明等条件容量排名或发布验收。原始明细不包含在仓库中。

<a id="historical-diagnostics"></a>
## 早期 HTTP/1.1 与剖析：2026-11-24

诊断使用 H2 快照、人类委派 Token、GraalVM CE 25.0.4.1.1 和立即响应上游。候选 JAR SHA-256 为 `e2350dc53a11415468a08327c25e8d3dcf7ebf61d9003dabee1bbed949e272a5`，来自基于 `51bee3a991275aef6b9238d5ea3e14e59ff09f23` 的未提交工作树。网关与上游均为 2 CPU / 2 GiB，客户端 4 CPU，分布在三个共享节点；预热 2,000 次、16 并发，每项测量 500,000 次，全部成功。

| 方法 | QPS | 客户端均值 / P95 / P99 / P99.9 | 网关本地均值 | 网关 CPU | 限流周期 |
| --- | ---: | --- | ---: | ---: | ---: |
| `tools/list` | 2,045.749 | 7.755 / 11.469 / 20.206 / 46.402 ms | 1.415 ms | 0.927 核 | 208 / 2,356 |
| `tools/call` | 1,894.210 | 8.358 / 14.053 / 32.632 / 51.041 ms | 1.621 ms | 1.561 核 | 422 / 2,609 |

call 的网关观测上游往返均值为 1.756 ms；Tool 内均值约 0.000204 ms，不含 HTTP 和网络。客户端节点 CPU 约达 97%，网关发生限流，因此不能证明正式门槛；进程级 JDBC 计数含后台活动，不能证明所有请求路径均无 JDBC。

单独的两轮、每项 20,000 次并发扫描中，并发 2 / 4 / 8 / 16 的 QPS 分别为 578–604 / 1,010–1,089 / 1,661–1,735 / 1,928–1,974；共享节点和短测限制结论。Python 与 JDK 客户端非配对运行的速率不同，只支持进一步调查客户端调度与 CPU。

100,000 次 call 的 JFR 记录了 6,530 个 Java 执行样本，Netty、Clever、Jackson、Reactor 独占叶节点占比为 17.76%、15.27%、11.00%、8.64%，不能直接解释为延迟占比。低速 30,000 次 G1 / ZGC 比较的本地均值为 0.636 / 0.673 ms，最大记录暂停为 40.194 / 0.069 ms，末次 `memory.current` 为 312 / 1,553 MiB；内存含缓存且不是峰值或存活堆，不足以改变默认 GC。async-profiler 控制轮与额外预热轮的 JVMCI 样本占比为 30.26% / 3.74%，本地均值为 0.768 / 0.505 ms，QPS 为 1,426.9 / 1,955.2；顺序单次运行不能证明因果，但表明每方法预热 15,000 次不保证编译已稳定。

三组顺序单次 A/B 分别考察 Tool 访问投影、预派发拷贝和参数拷贝，均为每方法 500,000 次、4 并发。call 基线 / 优化 QPS 分别为 2,074.8 / 2,095.2、2,069.9 / 2,059.9、2,107.3 / 2,079.9；网关本地均值分别为 0.481 / 0.479、0.492 / 0.479、0.466 / 0.472 ms。共享节点、波动和限流使其无法证明统计意义上的吞吐提升；采样分配量也不能代表每请求精确节省。必须保留可变 schema 隔离、授权、新鲜度和派发前检查。

更早的直接上游对照没有经过 Clever、认证、TLS 和 MCP，且同时改变连接复用与 TCP_NODELAY，不能把其分位数从 MCP 延迟中相减。仓库不包含原始细粒度采样文件。
