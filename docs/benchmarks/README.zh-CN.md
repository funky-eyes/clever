# Clever MCP 压测汇总报告

[English](README.md) | 简体中文 | [日本語](README.ja-JP.md) | [한국어](README.ko-KR.md)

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
