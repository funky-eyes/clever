# Clever 게이트웨이 벤치마크

[English](README.md) | [简体中文](README.zh-CN.md) | [日本語](README.ja-JP.md) | 한국어

**2026-12-30** · [MCP](#mcp-comparison) · [LLM](#llm-comparison) · [MCP CSV](results/2026-12-30/mcp.csv) · [LLM CSV](results/2026-12-30/llm.csv)

> Clever 버전은 0.4.0-SNAPSHOT입니다. 다른 제품의 MCP 수치는 11월 29일 실측값이고 LLM 수치는 BerriAI 공개 자료입니다. 환경과 기능 설정이 다릅니다.

<a id="mcp-comparison"></a>

## MCP 처리량과 클라이언트 지연 시간

HTTP/1.1 동시 요청 4개로 Clever는 각 메서드에서 50만 건을 오류 없이 처리했습니다.

![목록 조회와 호출의 성공 QPS. Clever은 4,911.9와 1,995.0, AISIX는 1,337.2와 1,480.0, Context Forge는 43.5와 33.7입니다.](../images/benchmarks/mcp-throughput-2026-12-30.svg)

| 게이트웨이 | 메서드 | 성공 / 오류 | 성공 QPS | 클라이언트 P99 / P99.9 (ms) | 평균 코어 수 | 평균 메모리 (MiB) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Clever** | `list` | 500,000 / 0 | **4,911.9** | 2.435 / 7.198 | 1.558 | 1,464.4 |
| AISIX 1.11.0 | `list` | 500,000 / 0 | 1,337.2 | 9.290 / 18.309 | 0.705 | 52.0 |
| IBM Context Forge 1.1.1 | `list` | 49,998 / 2 | 43.5 | 421.880 / 542.067 | 1.071 | 815.0 |
| **Clever** | `call` | 500,000 / 0 | **1,995.0** | 5.040 / 11.018 | 1.364 | 1,581.0 |
| AISIX 1.11.0 | `call` | 500,000 / 0 | 1,480.0 | 7.501 / 14.717 | 0.865 | 52.9 |
| IBM Context Forge 1.1.1 | `call` | 10,000 / 0 | 33.7 | 516.938 / 713.965 | 1.262 | 807.0 |

업스트림 대기를 제외한 Clever 자체 P99 / P99.9는 목록 조회 **1.290 / 4.635 ms**, 호출 **1.244 / 3.680 ms**였습니다.

<details>
<summary>MCP 측정 조건 및 출처</summary>

Clever는 k3s에서 2코어, 4 GiB, GraalVM JDK 25, G1, H2, `memory` 권한 검사를 사용했습니다. 목록은 도구 4개를 반환하고 호출은 Spring AI 즉시 응답 도구를 실행했습니다. 부하 생성에는 Apache HttpClient 5.6.5를 사용했습니다. 11월에는 Reactor Netty를 사용했으며 예열과 업스트림 네트워크 경로도 달랐습니다.

지연 시간에는 네트워크 왕복과 업스트림 대기가 포함됩니다. CPU와 메모리는 컨테이너 단위로 Clever에서는 cgroup v2, 기존 자료에서는 cAdvisor로 측정했습니다. AISIX의 평균 메모리가 더 적고 호출 처리량은 코어당 1,711 QPS로 Clever의 1,462 QPS보다 높았습니다. Context Forge는 측정 구간이 짧았고 목록 조회 중 전송 오류 2건이 발생했습니다.

게이트웨이 자체 지연 시간은 요청 헤더 디코딩 완료부터 응답 쓰기 완료까지의 시간에서 각 요청의 업스트림 대기 시간을 뺀 뒤 백분위수를 계산했습니다. 클라이언트는 전체 왕복 시간을 측정했습니다. call 측정 중 Spring AI에서 HTTP 전달 50만 건과 `immediate` 실행 50만 건을 확인했습니다. list는 업스트림 호출 없이 도구 4개를 반환했습니다.

[Clever 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474) · [11월 비교](#java-comparison-500k) · [테스트 구성](#java-comparison-topology)

</details>

<a id="llm-comparison"></a>

## LLM 클라이언트 추가 지연 시간 · 100 RPS

그래프에는 성공률 100%인 제품만 표시하고 표에는 전체 결과를 담았습니다. 추가 지연은 직접 호출 대비 증가한 시간입니다.

![성공률 100%인 네 그룹의 추가 지연 시간 P50과 P99. Clever는 3.29 ms와 22.40 ms입니다.](../images/benchmarks/llm-overhead-2026-12-30.svg)

| 게이트웨이 | 성공률 | 추가 P50 (ms) | 추가 P99 (ms) | 평균 코어 수 | 최대 메모리 (MiB) |
| --- | ---: | ---: | ---: | ---: | ---: |
| LiteLLM Rust | 100% | 0.40 | 0.90 | 0.260 | 659 |
| Bifrost 2.3.0 | 100% | 1.20 | 4.40 | 0.840 | 5,307 |
| Portkey 1.15.2 | 100% | 1.80 | 4.70 | 0.780 | 743 |
| **Clever** | 100% | 3.29 | **22.40** | 0.640 | 2,268 |
| LiteLLM Python | 29.3% | 56,914.80 | 173,336.20 | 3.860 | 16,076 |

Clever, LiteLLM, Bifrost는 인증, 예산 관리, 속도 제한을 사용했습니다. Portkey는 부하 분산과 재시도만 사용했습니다.

<a id="llm-features"></a>

<details>
<summary>LLM 기능 설정, 측정 방법 및 출처</summary>

Chat과 Messages를 거의 절반씩 섞었고 전체 요청 중 약 절반이 스트리밍이었습니다. 입력은 1만–5만 토큰이며 모의 업스트림에는 1–5초 지연을 설정했습니다.

Clever는 k3s 단일 복제본에서 4코어, 2,800 MiB로 90초간 측정했습니다. 공개 결과는 각 4코어, 16 GiB로 300초간 측정했습니다. LiteLLM Python은 29.3%의 요청만 성공했으므로 지연 시간 배율 비교에서 제외합니다.

**클라이언트 추가 지연**　요청별로 모의 업스트림의 예정 시간을 뺀 뒤 게이트웨이 경유와 직접 호출 각 9,000건에서 P99를 계산합니다. 그 차이는 **32.16 − 9.76 = 22.40 ms**입니다. 클라이언트와 네트워크 변동도 이 수치에 영향을 줍니다.

BerriAI는 LiteLLM과 Bifrost의 설정을 `full`, Portkey의 설정을 `none`으로 표시합니다. 제품별 적용 범위는 아래 표와 같습니다.

| 기능 | Clever | LiteLLM Rust / Python | Bifrost |
| --- | --- | --- | --- |
| 키와 예산 | 위임 토큰 1,000개. 호출자, 팀, 멤버 예산 | 가상 키 1,000개. 키, 사용자, 팀, 멤버 예산 | 가상 키 1,000개. 키, 팀, 고객 예산 |
| 제한 | 호출자, 팀, 멤버, 대상별 RPM 및 TPM. 호출자당 동시 요청 1,000개 | 각 예산 단위와 배포별 RPM 및 TPM, 동적 제한과 키별 동시 요청 제한 | 키, 팀, 고객, 모델별 RPM 및 TPM. 동적 제한과 키별 동시 요청 제한 없음 |
| 라우팅 | 모델별 대상 3개를 순환하며 최대 2회 전환. 3회 실패 시 30초 대기 | 배포 4개에 무작위 분산, 재시도 2회. 3회 실패 시 30초 대기 | 배포 4개, 재시도 2회, 대기 시간 없음 |
| 과금과 관측 | PostgreSQL 사용량 기록, `/metrics` 수집, S3 호환 서비스로 사용량 내보내기 | PostgreSQL 지출 기록, Prometheus, S3 요청 로그 | 자체 로그 및 예산 저장소, 텔레메트리 플러그인, S3 로그 |
| 요청 헤더 | Rust 테스트 헤더를 전송했으나 모의 업스트림의 4개 카운터가 비어 있어 동등한 처리 여부 미확인 | 전달, 제거, 지출 메타데이터 추출 및 팀 정보 추가 | 헤더 필터링과 기록. 팀 정보 미추가 |

RPM과 TPM은 각각 분당 요청 수와 토큰 수입니다. 한도는 테스트 부하보다 높게 설정했습니다. Clever는 사용자 100명, 팀 10개, 모델 그룹 20개, 대상 60개를 구성했고 공개 그룹은 배포 80개를 사용했습니다. 사용량 내보내기와 요청 로그는 기록 내용이 다릅니다.

[Clever d7d9d02dc](https://github.com/funky-eyes/clever/commit/d7d9d02dc38f37a7e1f0c6fb8a993c4f1418c94b) · [BerriAI sweep.csv](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/results/better-benchmarks/sweep.csv) · [BerriAI 기능 목록](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/gateways/full-features/README.md#L29-L49) · [Better Benchmarks](https://docs.litellm.ai/blog/better-benchmarks#general-benchmarks)

</details>

<details>
<summary>이전 벤치마크(2026년 11월)</summary>

<a id="java-comparison-500k"></a>

## MCP 게이트웨이 비교 · Java 50만 요청 재측정

세 제품 모두 Reactor Netty 1.3.7 Java 벤치마크로 HTTP/1.1 폐쇄 루프 4동시에서 측정했습니다. Clever와 AISIX는 메서드별 50만 건입니다. 각 시험은 list와 call을 각각 15,000건 워밍업하고 5초 대기했습니다. 세 제품은 동일한 Spring AI 업스트림의 도구 4개를 노출했습니다.

이 구성에서 Context Forge의 처리량이 낮아 당초 50만 건 측정을 단축했습니다. list는 5만 건(43.49 QPS), call은 후속으로 1만 건(33.72 QPS)을 측정했습니다.

![MCP 게이트웨이 비교 · Java 50만 요청 재측정](../images/benchmarks/mcp-java-comparison-500k.png)

2026-11-29 18:48:59 – 20:13:59 · Context Forge call 2026-11-29 20:56:07 – 21:01:04 (UTC+8)

| 제품 / 버전 | 메서드 | 성공 / 오류 | QPS | 평균 RT / P99 / P99.9 | 평균 CPU（코어） | 메모리 평균 / 최대 | CFS 스로틀링 | 업스트림 호출 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms | 1.513 | 1,615 / 1,653 MiB | 6.392% | 0 |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms | 1.427 | 1,711 / 1,766 MiB | 3.781% | 500,000 |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms | 0.705 | 52.0 / 52.3 MiB | 0.000% | 0 |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms | 0.865 | 52.9 / 53.3 MiB | 0.000% | 500,000 |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms | 1.071 | 815 / 964 MiB | 4.044% | 0 |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms | 1.262 | 807 / 809 MiB | 0.068% | 10,000 |

이번 Clever 처리량은 AISIX 대비 list 3.83배, call 1.33배였습니다. AISIX는 컨테이너 메모리를 적게 사용했고 call P99와 P99.9도 조금 낮았습니다. 이전 Clever HTTP/1.1 Java 테스트 대비 list QPS는 3.3% 증가했고 call QPS는 5.9% 감소했습니다.

최초 list 50만 건은 낮은 처리량으로 중단했습니다. 5만 건 재측정은 49,998건 성공, 전송 SocketException 2건이었습니다. call 후속 측정은 새로운 임시 네임스페이스에서 같은 Context Forge 이미지, 리소스 한도와 노드 배치, 벤치마크 바이너리 및 Spring AI 업스트림 JAR를 사용했습니다.

<a id="java-comparison-topology"></a>

### 비교 시험 토폴로지와 Pod 구성

비교 시험은 k3s `v1.35.5+k3s1`의 공유 amd64 노드 3대에서 진행했습니다. Kubernetes가 보고한 노드별 용량은 4 vCPU와 약 7.5 GiB 메모리입니다. 노드 A는 Xeon E5-2630 v4(2.20 GHz), 노드 B는 Xeon E5-2630 v3(2.40 GHz)이며 둘 다 Rocky Linux 9.4를 사용했습니다. 노드 C는 Xeon Silver 4114(2.20 GHz)와 Rocky Linux 9.6을 사용했습니다. 노드 사양은 시험 후 인벤토리에서 확인했고, 표의 requests와 limits는 시험 설정에서 가져왔습니다.

노드 A의 Java 부하 생성기는 HTTP/1.1로 제품별 ClusterIP에 연결했습니다. Clever와 AISIX는 `/mcp`, Context Forge는 `/servers/<id>/mcp`를 사용했습니다. 각 제품은 노드 B에서 순서대로 시험했습니다. `tools/call` 본 측정에서 Clever는 평문 HTTP로 업스트림 Pod에 직접 연결했고, AISIX와 Context Forge는 평문 HTTP로 업스트림 ClusterIP를 거쳤습니다. 두 경로 모두 노드 C의 Spring AI `:18081/mcp`에 도달했습니다. `tools/list` 본 측정 중 업스트림 도구 호출은 0건이었습니다.

| 역할 | 노드 | CPU / 메모리 요청량 | CPU / 메모리 한도 |
| --- | --- | --- | --- |
| Java 부하 생성기 | A | 0 CPU / 256 MiB | 4 CPU / 1 GiB |
| Clever | B | 100m CPU / 384 MiB | 2 CPU / 4 GiB |
| AISIX | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Context Forge | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Spring AI 업스트림 | C | 100m CPU / 384 MiB | 2 CPU / 2 GiB |

부하 생성기는 GraalVM JDK 25에서 Reactor Netty 1.3.7 벤치마크를 실행했습니다. Clever와 업스트림은 GraalVM JDK 25, ZGC, `-Xms1300m -Xmx1300m`를 사용했습니다. 업스트림은 즉시 응답 도구를 제공하는 Spring AI 2.1.0 WebMVC 벤치마크 서버였습니다.

Clever는 위임 Bearer 토큰과 인메모리 H2, AISIX는 API 키와 독립 리소스 설정을 사용했습니다. Context Forge는 임시 관리자 JWT, 연합 가상 서버, SQLite, Gunicorn worker 2개를 사용했고 임시 환경에서 라우트 제한을 해제했습니다. 인증, 카탈로그 표현, 저장 경로는 제품마다 다릅니다.

세 제품에 같은 응답 검증 및 지연 계산을 적용했습니다. Context Forge 어댑터는 가상 서버 경로와 긴 타임아웃을 기존 벤치마크에 전달합니다. 전송, 워밍업, 샘플 저장, 결과 검증 방식은 동일합니다.

세 제품 모두 cAdvisor의 컨테이너 cgroup 사용량을 사용했습니다. 파일 메모리도 포함합니다. CPU와 CFS는 Java 측정 구간 경계에서 보간했습니다. 공유 노드의 백그라운드 부하는 결과에 영향을 줄 수 있습니다.

| 제품 / 버전 | 아티팩트 ID |
| --- | --- |
| Clever 87adbaeb | `e2d657327c9093fd44c046a3a9f55e0594a6f38f668a698d6f9dd5d72fefcda2` |
| AISIX 1.11.0 | `ghcr.io/api7/aisix@sha256:d9afc83cfac6f743380ac0af1cc009907a6c6d234a1c9505367af1145834f449` |
| IBM Context Forge v1.1.1 | `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

Spring AI JAR SHA-256 `b16f84d080989ad4fbbaf45e7e164b7939a260867ca362bdad253b080d696e21`

<a id="clever-zgc-xms-ab"></a>

### 최대 힙만 명시한 Clever ZGC 재측정

재측정은 2026-11-29 21:45:57부터 2026-11-29 22:05:02까지 진행했습니다(UTC+8). 측정 구간마다 노드 B에 새 Clever Gateway Pod를 만들었습니다. 노드 A의 같은 Java 부하 생성 Pod가 HTTP/1.1로 Gateway ClusterIP에 연결했고 call은 노드 C의 같은 Spring AI Pod에 직접 연결했습니다. Clever `87adbaeb` JAR, 업스트림 JAR, 벤치마크 아카이브, GraalVM CE 25.4.4.1.1, ZGC, Gateway 한도 2 CPU / 4 GiB와 인메모리 H2는 이전 비교와 같았습니다. 동시성 4의 폐루프에서 메서드마다 15,000건을 성공적으로 워밍업한 뒤 5초 기다리고 50만 건을 측정했습니다. 순서는 고정 list, 생략 list, 생략 call, 고정 call이었습니다.

두 설정 모두 `-Xmx1300m`를 사용했고 고정 힙은 `-Xms1300m`도 지정했습니다. `-Xms` 생략 시 JVM이 보고한 초기 힙은 64 MiB, 최소 힙은 8 MiB였습니다. ZGC는 사용하지 않는 힙을 최소 힙까지 운영체제에 반환할 수 있습니다. JVM에서 확인한 값은 고정 힙에서 `ZUncommit=false`, `-Xms` 생략 시 `ZUncommit=true`였습니다. 커밋된 힙은 JVM에서 사용할 수 있는 힙 용량이며 컨테이너 cgroup 사용량에는 다른 메모리도 포함됩니다. 초기 힙 옵션을 생략했을 때 ZGC 반환 지연은 300초였습니다. 아래 값은 부하 측정 구간의 결과입니다. [Oracle JDK 25 ZGC 가이드](https://docs.oracle.com/javase/jp/25/gctuning/z-garbage-collector.html)

| Gateway JVM | 메서드 | 성공 / 오류 | QPS | 평균 RT / P99 / P99.9 | 평균 CPU(코어) | 컨테이너 평균 / 최대 | CFS 스로틀링 | 커밋된 힙 평균 / 최대 | 사용 힙 평균 / 최대 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `-Xms1300m -Xmx1300m` | `tools/list` | 500,000 / 0 | 4,919.4 | 0.804 / 2.296 / 11.640 ms | 1.566 | 1,622 / 1,658 MiB | 12.403% | 1,300 / 1,300 MiB | 636 / 1,168 MiB |
| `-Xmx1300m` | `tools/list` | 500,000 / 0 | 4,674.9 | 0.845 / 3.542 / 10.739 ms | 1.449 | 1,543 / 1,585 MiB | 5.744% | 1,217 / 1,220 MiB | 557 / 1,202 MiB |
| `-Xms1300m -Xmx1300m` | `tools/call` | 500,000 / 0 | 1,722.5 | 2.314 / 13.049 / 23.058 ms | 1.336 | 1,626 / 1,679 MiB | 5.966% | 1,300 / 1,300 MiB | 533 / 1,140 MiB |
| `-Xmx1300m` | `tools/call` | 500,000 / 0 | 1,578.2 | 2.521 / 12.558 / 22.149 ms | 1.225 | 1,538 / 1,585 MiB | 4.324% | 1,216 / 1,216 MiB | 565 / 1,140 MiB |

`-Xms`를 생략했을 때 Clever 평균 컨테이너 메모리는 고정 힙 대비 list에서 4.9%, call에서 5.4% 감소했습니다. 같은 재측정에서 처리량은 각각 5.0%와 8.4% 낮아졌습니다.

컨테이너 메모리는 이전 비교와 동일한 cAdvisor의 cgroup 사용량이며 힙은 Gateway Prometheus 지표입니다. `-Xms`를 생략해도 평균 커밋 힙은 최댓값의 93.6%(list), 93.5%(call)에 이르렀습니다. 공유 노드에서 메서드와 설정별로 본 측정을 한 구간씩 진행했습니다. 고정 힙 call의 cAdvisor 카운터는 측정 종료 약 3초 전까지 집계됐습니다. AISIX는 이전 비교 배치의 값입니다.

<a id="clever-g1-zgc-xmx"></a>

### 최대 힙만 지정한 G1과 ZGC 비교

본 측정은 2026-11-29 22:17:05부터 2026-11-29 22:34:10까지 진행했습니다(UTC+8). Clever `87adbaeb`, 같은 아티팩트, 노드, 업스트림 Pod 직접 연결, HTTP/1.1 Gateway ClusterIP, GraalVM CE 25.4.4.1.1 및 Gateway 한도 2 CPU / 4 GiB를 사용했습니다. 구간마다 새 Gateway JVM을 시작하고 두 메서드를 각각 15,000건 성공적으로 워밍업한 뒤 5초 기다려 50만 건을 측정했습니다. 순서는 G1 list, ZGC list, ZGC call, G1 call입니다.

Gateway는 `-XX:+UseG1GC -Xmx1300m` 또는 `-XX:+UseZGC -Xmx1300m`를 사용했습니다. JVM에 표시된 초기 힙 / 최소 힙은 G1이 64/8 MiB, ZGC가 64/8 MiB였습니다. G1의 일시 중지 시간 목표는 200 ms였습니다. G1은 GC 중 커밋된 힙 크기를 조정할 수 있으며 아래 값은 부하 측정 구간의 결과입니다. [Oracle JDK 25 G1 가이드](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html)

| 수집기 | 메서드 | 성공 / 오류 | QPS | 평균 RT / P99 / P99.9 | 평균 CPU(코어) | 컨테이너 평균 / 최대 | CFS 스로틀링 | 커밋된 힙 평균 / 최대 | 사용 힙 평균 / 최대 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| G1 | `tools/list` | 500,000 / 0 | 4,998.5 | 0.797 / 2.251 / 7.724 ms | 1.469 | 400 / 445 MiB | 6.682% | 108 / 112 MiB | 53 / 88 MiB |
| ZGC | `tools/list` | 500,000 / 0 | 4,469.1 | 0.879 / 4.078 / 10.781 ms | 1.354 | 1,545 / 1,579 MiB | 6.627% | 1,219 / 1,220 MiB | 649 / 1,196 MiB |
| G1 | `tools/call` | 500,000 / 0 | 2,177.9 | 1.833 / 4.744 / 22.825 ms | 1.597 | 415 / 452 MiB | 13.844% | 118 / 118 MiB | 72 / 103 MiB |
| ZGC | `tools/call` | 500,000 / 0 | 2,141.8 | 1.865 / 4.710 / 24.802 ms | 1.619 | 1,543 / 1,579 MiB | 13.532% | 1,217 / 1,218 MiB | 608 / 1,214 MiB |

ZGC 대비 G1의 평균 컨테이너 메모리는 list -74.1%, call -73.1% 변했고 처리량은 각각 +11.8%, +1.7% 변했습니다.

메모리는 cAdvisor 컨테이너 cgroup 사용량이며 힙은 Gateway Prometheus 지표입니다. 공유 노드에서 수집기와 메서드별로 한 구간씩 측정했습니다. 업스트림 카운터에서 수집기별 본 측정 call 50만 건을 확인했습니다.

### 이전 Clever Java 결과 · 프로토콜과 메서드별 50만 건

아래는 2026-11-29 병합 이전의 세 프로토콜 참고 결과입니다. 동일 배치 비교에는 HTTP/1.1을 썼고 병합된 Clever를 다시 측정했습니다.

노드별 역할은 비교 시험과 같았습니다. 노드 A의 부하 생성기는 요청량 0 CPU / 256 MiB와 한도 4 CPU / 1 GiB, 노드 B의 Gateway는 요청량 100m CPU / 512 MiB와 한도 2 CPU / 4 GiB, 노드 C의 업스트림은 요청량 100m CPU / 512 MiB와 한도 2 CPU / 2 GiB를 적용했습니다. 클라이언트는 ClusterIP의 `:6011/mcp`에 연결했습니다. HTTP/1.1과 h2c는 TCP, HTTP/3는 인증서를 검증하고 UDP를 사용했습니다. Gateway는 업스트림 Pod의 `:18081/mcp`에 평문 HTTP로 직접 연결했습니다. Clever는 인메모리 H2를 사용했고, Gateway와 Spring AI 업스트림은 GraalVM JDK 25, ZGC, `-Xms1300m -Xmx1300m`를 적용했습니다.

이 시험에서 사용한 별도 업스트림 JAR의 SHA-256은 `e3bac3c59c92600d47aa432c5acdcf52a83f31d115743eac71cdf32459f7cf8b`입니다.

| HTTP | 메서드 | 성공 / 오류 | QPS | 평균 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| HTTP/1.1 | `tools/list` | 500,000 / 0 | 4,962.1 | 0.796 / 1.582 / 7.318 ms |
| HTTP/1.1 | `tools/call` | 500,000 / 0 | 2,097.6 | 1.904 / 6.373 / 16.779 ms |
| HTTP/2 h2c | `tools/list` | 500,000 / 0 | 4,757.2 | 0.838 / 1.627 / 5.286 ms |
| HTTP/2 h2c | `tools/call` | 500,000 / 0 | 2,036.4 | 1.964 / 5.588 / 13.106 ms |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,564.7 | 1.558 / 2.579 / 6.196 ms |
| HTTP/3 TLS | `tools/call` | 500,000 / 0 | 1,643.9 | 2.432 / 6.166 / 12.746 ms |

[AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP HTTP/2 1시간 지속 부하 테스트（2026-11-29）

메서드별 목표는 2,000 QPS였습니다. 전송한 14,398,953건은 모두 유효한 응답을 받았으며 1,047건은 전송되지 않았습니다. 1,078번의 상태 샘플에서 두 Gateway 모두 Ready였고 재시작과 OOM kill은 없었습니다.

![HTTP/2 분당 처리량과 지연, Gateway CPU·메모리, CFS 스로틀링 및 Ready 상태 추이](../images/benchmarks/mcp-ha-soak-2026-11-29.png)

| 메서드 | 유효 / 예정 | QPS | 평균 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

<a id="mcp-ha-soak-topology"></a>

### 지속 부하 시험 토폴로지와 Pod 구성

k3s 버전과 노드 A/B/C의 사양은 [비교 시험 토폴로지](#java-comparison-topology)에 있습니다. 노드 C의 Java 부하 생성기는 HTTP/2 h2c로 Gateway ClusterIP의 `:6011/mcp`에 연결했고, Service는 연결을 노드 A와 B의 Clever 복제본에 분배했습니다. 두 Gateway는 레지스트리와 인증 데이터에 PostgreSQL 16 Service(5432) 하나를 공유했습니다. `tools/call`은 평문 HTTP로 업스트림 ClusterIP의 `:18081/mcp`를 거쳐 노드 A와 C의 Spring AI 복제본에서 처리됐습니다. 부하 생성기는 업스트림 복제본 하나 및 데이터베이스와 노드 C를 공유했습니다.

| 역할 | 노드 | CPU / 메모리 요청량 | CPU / 메모리 한도 |
| --- | --- | --- | --- |
| Java 부하 생성기 | C | 100m CPU / 256 MiB | 4 CPU / 1,536 MiB |
| Gateway A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Gateway B | B | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI 업스트림 A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI 업스트림 B | C | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| PostgreSQL 16 | C | 0 CPU / 256 MiB | 1 CPU / 1,536 MiB |

부하 생성기는 GraalVM CE 25.4.4.1.1, Reactor Netty 1.3.7, `-Xms256m -Xmx768m`, Netty 이벤트 루프 스레드 4개와 h2c 연결 풀 32개를 사용했습니다. 메서드별 초당 2,000건을 스케줄링했고 진행 중 요청의 상한은 512건이었습니다. Clever Gateway 두 개(커밋 `87adbaeb`, `bin/clever run`으로 시작)와 Spring AI 2.1.0 WebMVC 업스트림 두 개는 GraalVM CE 25.4.4.1.1, ZGC, `-Xms1300m -Xmx1300m`를 사용했습니다. 메서드별 약 1,000 QPS로 15,000건을 성공적으로 워밍업한 뒤 5초 기다려 1분 사전 시험을 통과했습니다.

첫 1분에는 스케줄링 지연으로 23건이 미전송되었습니다. 48분에는 진행 중 요청이 512건 한도에 도달해 1,024건이 미전송되었습니다. 같은 15초의 HTTP/2 request 단계 평균은 Gateway A 21.75 ms, Gateway B 1.68 ms였습니다. cgroup 샘플에서 지속적인 CPU 스로틀링은 관측되지 않았고 다음 분에 각 메서드가 2,000 QPS로 회복했습니다. 업스트림은 본 측정의 call 7,199,474건을 기록했습니다.

| Pod | 평균 CPU（코어） | 메모리 평균 / 최대 | CFS 스로틀링 |
| --- | ---: | ---: | ---: |
| gateway-a | 1.159 | 1,522 / 1,561 MiB | 0.512% |
| gateway-b | 1.126 | 1,870 / 2,048 MiB | 0.474% |
| upstream-a | 0.330 | 1,473 / 1,508 MiB | 0.000% |
| upstream-b | 0.366 | 1,479 / 1,516 MiB | 0.003% |
| postgres | 0.025 | 50 / 98 MiB | 0.000% |
| client | 0.878 | 307 / 375 MiB | 0.000% |

지연은 60개 구간의 성공 응답을 합산했습니다. 메모리는 파일 메모리를 포함한 컨테이너 cgroup을 5초마다 샘플링했습니다. CFS는 스로틀링이 발생한 주기의 비율입니다. Gateway B는 2 GiB 한도에 도달했으며 OOM kill이 없었습니다. 평균 JVM 힙은 전반 588 MiB, 후반 587 MiB였습니다.

</details>
