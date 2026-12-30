# Clever MCP 부하 테스트 종합 보고서

[English](README.md) | [简体中文](README.zh-CN.md) | [日本語](README.ja-JP.md) | 한국어

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 재측정 · B1 (2026-12-30)

B1은 최적화 후 첫 번째 측정입니다. 각 메서드에서 50만 건이 모두 성공했습니다. 최적화 후 두 회차를 합산하면 list는 4,849.8 QPS, call은 1,997.8 QPS입니다.

| B1 메서드 | QPS | 클라이언트 평균 / P99 / P99.9 (ms) | 게이트웨이 자체 평균 / P99 / P99.9 (ms) | 업스트림 평균 왕복 (ms) | 업스트림 실행 횟수 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 | 0.000 | 0 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 | 0.966 | 500,000 |

게이트웨이 자체 지연 시간은 요청 헤더 디코딩 완료부터 응답 쓰기 완료까지의 시간에서 각 요청의 업스트림 대기 시간을 뺀 뒤 백분위수를 계산했습니다. 클라이언트는 전체 왕복 시간을 측정했습니다. call 측정 중 Spring AI에서 HTTP 전달 50만 건과 `immediate` 실행 50만 건을 확인했습니다. list는 업스트림 호출 없이 도구 4개를 반환했습니다.

| B1 메서드 | JVM 평균 코어 수 | 평균 / 최대 RSS (MiB) | G1 중단 횟수 | 누적 / 최대 중단 (ms) | CFS 제한 주기 비율 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 1.539 | 321.8 / 338.1 | 441 | 711.53 / 21.08 | 0.098% |
| `tools/call` | 1.345 | 320.1 / 344.7 | 1,105 | 2,009.53 / 29.48 | 0.000% |

### ABBA 교차 측정 · 버전별 집계

A는 최적화 전 버전이고 B는 요청 경로를 최적화한 버전입니다.

| 집계 대상 | QPS | JVM 평균 코어 수 | 평균 RSS (MiB) | G1 누적 중단 (ms) | 게이트웨이 자체 P99 / P99.9 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| A · `tools/list` | 4,465.1 | 1.621 | 347.1 | 1,881.2 | 1.445 / 5.526 |
| B · `tools/list` | 4,849.8 | 1.555 | 320.9 | 1,440.3 | 1.383 / 4.668 |
| A · `tools/call` | 1,886.6 | 1.375 | 350.7 | 3,555.4 | 1.386 / 3.683 |
| B · `tools/call` | 1,997.8 | 1.339 | 326.6 | 3,696.5 | 1.215 / 3.513 |

A1 → B1 → B2 → A2 순서로 매회 게이트웨이와 부하 생성기를 다시 시작했습니다. 각 버전의 메서드별 100만 건이 모두 성공했습니다. QPS는 전체 성공 건수를 총 측정 시간으로 나누고 백분위수는 두 회차의 원본 표본을 합쳐 계산했습니다. list와 call 처리량은 각각 8.62%, 5.89% 증가했습니다. call의 누적 중단 시간은 3.97% 늘었고 B1에서 G1 Remark로 29.48 ms 동안 중단됐습니다.

<details>
<summary>측정 조건 및 해시</summary>

k3s 노드 3대 모두 GraalVM JDK 25를 사용했습니다. 게이트웨이는 CPU 0–1에 고정했고 한도는 2 CPU / 4 GiB입니다. G1, `-Xmx1300m`, H2, `memory` 권한 검사와 위임 API 토큰을 사용하고 `-Xms`는 생략했습니다. 부하 생성기는 CPU 1–3(한도 4 CPU / 1 GiB), Spring AI는 CPU 2–3(한도 2 CPU / 2 GiB)에 고정했습니다. CPU와 RSS는 게이트웨이 JVM 프로세스를 기준으로 측정했습니다.

Apache HttpClient 5.6.5로 동시성 4의 폐쇄 루프 부하를 생성했습니다. list와 call을 각각 15,000건 예열한 후 인증된 `/metrics` 요청을 8회 보내고 5초 기다렸습니다. 각 본 측정 직전에 list 12만 건과 call 7만 5천 건을 추가로 예열했습니다. B1 측정 시간은 07:06–07:13 UTC입니다.

두 테스트 JAR에 동일한 시간 측정 코드를 추가하고 별도의 부하 생성기로 측정 구간을 제어했습니다. 아래 커밋은 프로덕션 코드에 해당하며 측정 후 테스트만 추가했습니다. [11월 비교](#java-comparison-500k)와는 부하 생성 클라이언트 및 예열 조건이 다릅니다. AISIX와 Context Forge는 이번에 다시 측정하지 않았습니다. 이 결과는 측정한 부하에만 적용됩니다.

[A · c76a64844](https://github.com/funky-eyes/clever/commit/c76a64844d1270a5cd43883f0459b83d0b94f1db) → [B · 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474)

| 산출물 | SHA-256 |
| --- | ---: |
| A · Gateway JAR | `2a55f730c56a99f287a0c41da021b84890cb6324c36cff5127a47047a94e4041` |
| B · Gateway JAR | `1733227ce39f87a045ebbc5ddfe0e5092ddd87290c99101af59fbbee743efb34` |
| clever-benchmark.jar | `41360d3b6a904ff350f81cd17933b7c5696feb9c2f943c3ec55ced5a4f2e97c4` |
| BenchmarkMain.class | `1030deb1a72feabd86e64c0c605b04e11788dbc2eae8b32a1741ddbd79ff486f` |
| Spring AI JAR | `662d14fad7bcd9f5fc63047b5241dee937f8c7564d46d9df458a127d50de9b07` |

</details>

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
