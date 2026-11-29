# Clever

**언어:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever는 Java 25 / Netty 기반 AI 및 MCP 게이트웨이입니다. JDBC 기반 제어 플레인과 MCP `2026-07-28` 데이터 플레인을 사용하며, 런타임에 Redis를 요구하지 않는 ContextForge 유형의 게이트웨이 사용 사례를 위해 설계되었습니다.

**릴리스 상태:** 개발 버전은 `0.3.42-SNAPSHOT`이며 이 소스 트리는 **GA 릴리스로 선언되지 않았습니다.** 릴리스 후보는 `-SNAPSHOT`이 없는 버전으로 고정하고 정확한 JVM 및 Native Image 산출물 검증을 각각 통과해야 합니다. [현재 상태](docs/CURRENT_STATE.md) 및 [릴리스와 검증](docs/README.ko-KR.md#릴리스-및-검증)을 참고하세요.

## 빠른 시작

**GraalVM JDK 25**(CI에서는 GraalVM 25.4 계열 사용)와 Maven을 사용하세요. Maven 멀티 모듈 빌드는 `--release 25`로 컴파일합니다.

매번 환경 변수를 내보내지 않고 로그인하려면 `distribution/conf/clever.properties.example`을 작업 디렉터리의 `clever.properties`로 복사하고 `clever.jwt.secret`, `clever.bootstrap.admin.username`, `clever.bootstrap.admin.password`를 설정하세요. 환경 변수가 파일 설정보다 우선합니다.

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42-SNAPSHOT.jar
```

IDE에서 백엔드를 실행하려면 저장소 루트를 작업 디렉터리로 지정하고 `icu.funkye.clever.CleverApplication`을 실행하세요. 프런트엔드 빌드 결과물이 없어도 백엔드는 시작되며 `/console/`은 HTTP 404를 반환합니다. `mvn package`는 npm 빌드를 자동으로 실행하고 콘솔을 JAR에 포함합니다.

설정 없이 사용할 수 있는 H2 데이터베이스는 **개발 전용**입니다. 실제 배포에서는 데이터베이스, 암호화 키, 인증 자격 증명 및 TLS를 명시적으로 구성하세요. [설정](docs/CONFIGURATION.md)과 [스토리지](docs/STORAGE.md)를 먼저 읽고, 개발 인스턴스를 운영 서비스로 외부에 노출하지 마세요.

## 저장소 구성

| Module | 역할 |
| --- | --- |
| `dependencies/` | Maven 의존성 버전 고정 및 관리 |
| `core/` | Netty HTTP/1.1, HTTP/2, HTTP/3; MCP/REST/A2A/gRPC 어댑터; 인증, JDBC 영속성, 플러그인 및 관측성 |
| `console/` | Maven으로 패키징하는 React/TypeScript/Vite 관리 콘솔 |

핵심 설계: Netty I/O가 크기가 제한된 불변 요청을 Java 가상 스레드의 비즈니스 처리로 전달합니다. HTTP/3은 HTTP/1.1, HTTP/2와 라우팅 및 정책을 공유합니다. 데이터 플레인에는 상태 비저장 MCP 요청, JDBC 기반 Tasks와 구독, Virtual Servers 및 정책으로 관리되는 업스트림 접근이 포함됩니다. 현재 gRPC-to-MCP Tool 투영은 **unary 호출만 지원**합니다.

## 문서

프로젝트 문서 목록과 유지보수 규칙은 **[docs/README.ko-KR.md](docs/README.ko-KR.md)**에서 확인하세요. 상세 기술 명세는 링크된 영어 원문을 기준으로 합니다.

- [현재 구현 상태와 남은 GA 검증 항목](docs/CURRENT_STATE.md)
- [아키텍처 및 프로토콜 계약](docs/ARCHITECTURE.md)
- [런타임 설정](docs/CONFIGURATION.md), [OAuth/보안](docs/OAUTH_SECURITY.md) & [스토리지](docs/STORAGE.md)
- [운영 및 관측성](docs/OPERATIONS.md), [Workload ID 전파](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [알림 outbox 성능 근거](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image 엔지니어링](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge 호환 범위](docs/COMPATIBILITY.md) & [과거 개발 기록](docs/archive/development-history.md)

기여자 및 에이전트 규칙은 [AGENTS.md](AGENTS.md)를 참고하세요. 릴리스 후보는 **정확한 커밋 및 실제 패키징된 바이너리**를 기준으로 검증되어야 하며, 단위 테스트 통과만으로 GA를 선언할 수 없습니다.

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP HTTP/2 1시간 지속 부하 테스트（2026-11-29）

메서드별 목표는 2,000 QPS였습니다. 전송한 14,398,953건은 모두 유효한 응답을 받았으며 1,047건은 전송되지 않았습니다. 1,078번의 상태 샘플에서 두 Gateway 모두 Ready였고 재시작과 OOM kill은 없었습니다.

**부하 시험 경로.** Java 부하 생성기 → HTTP/2 h2c → Gateway ClusterIP(6011) → 서로 다른 노드의 Clever 복제본 2개. `tools/call`은 업스트림 ClusterIP(18081)를 통해 Spring AI 복제본 2개로 전달됐습니다. 두 Gateway는 PostgreSQL 16을 공유했습니다.

**시험 노드와 한도.** 공유 k3s 노드 3대는 각각 4 vCPU, 약 7.5 GiB 메모리였습니다. 부하 생성 Pod는 Xeon Silver 4114 노드에서 한도 4 CPU / 1,536 MiB를 적용했고, 업스트림 복제본 하나 및 PostgreSQL과 노드를 공유했습니다. Gateway와 업스트림은 Pod당 2 CPU / 2 GiB, GraalVM JDK 25, ZGC, 1,300 MiB 힙을 사용했습니다.

![HTTP/2 분당 처리량과 지연, Gateway CPU·메모리, CFS 스로틀링 및 Ready 상태 추이](docs/images/benchmarks/mcp-ha-soak-2026-11-29.png)

| 메서드 | 유효 / 예정 | QPS | 평균 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

[전체 지속 부하 결과와 측정 기준](docs/benchmarks/README.ko-KR.md#mcp-ha-soak-2026-11-29) · [지속 부하 시험 토폴로지와 리소스 설정](docs/benchmarks/README.ko-KR.md#mcp-ha-soak-topology)

<a id="java-comparison-500k"></a>

## MCP 게이트웨이 비교 · Java 50만 요청 재측정

세 제품 모두 Reactor Netty 1.3.7 Java 벤치마크로 HTTP/1.1 폐쇄 루프 4동시에서 측정했습니다. Clever와 AISIX는 메서드별 50만 건입니다. 각 시험은 list와 call을 각각 15,000건 워밍업하고 5초 대기했습니다. 세 제품은 동일한 Spring AI 업스트림의 도구 4개를 노출했습니다.

이 구성에서 Context Forge의 처리량이 낮아 당초 50만 건 측정을 단축했습니다. list는 5만 건(43.49 QPS), call은 후속으로 1만 건(33.72 QPS)을 측정했습니다.

**부하 시험 경로.** Java 부하 생성기, 시험 대상 Gateway, Spring AI 업스트림을 서로 다른 노드에 배치했습니다. 클라이언트는 HTTP/1.1로 제품별 ClusterIP에 연결했습니다. `tools/call`에서 Clever는 업스트림 Pod에 직접 연결했고, AISIX와 Context Forge는 업스트림 ClusterIP를 거쳤습니다.

**Pod 한도.** 부하 생성기는 Xeon E5-2630 v4 노드에서 한도 4 CPU / 1 GiB, 제품별 Gateway는 단일 Pod에 2 CPU / 4 GiB, 업스트림은 2 CPU / 2 GiB였습니다.

![MCP 게이트웨이 비교 · Java 50만 요청 재측정](docs/images/benchmarks/mcp-java-comparison-500k.png)

| 제품 / 버전 | 메서드 | 성공 / 오류 | QPS | 평균 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms |

이번 Clever 처리량은 AISIX 대비 list 3.83배, call 1.33배였습니다. AISIX는 컨테이너 메모리를 적게 사용했고 call P99와 P99.9도 조금 낮았습니다. 이전 Clever HTTP/1.1 Java 테스트 대비 list QPS는 3.3% 증가했고 call QPS는 5.9% 감소했습니다.

[전체 비교, 이전 Java 결과 및 측정 기준](docs/benchmarks/README.ko-KR.md#java-comparison-500k) · [비교 시험 토폴로지와 리소스 설정](docs/benchmarks/README.ko-KR.md#java-comparison-topology) · [11월 25일 비교](docs/benchmarks/README.ko-KR.md#earlier-comparison)

### 최대 힙만 명시한 Clever ZGC 재측정

HTTP/1.1 재측정에서 Gateway의 `-Xms` 설정만 변경했습니다. 각 설정으로 메서드별 50만 건을 동시성 4에서 측정했습니다. 표의 값은 QPS / 평균 컨테이너 메모리(MiB)이며, AISIX는 이전 비교 결과입니다.

| 메서드 | Clever · 고정 힙 | Clever · `-Xms` 생략 | AISIX 1.11.0 · 이전 비교 |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,919.4 / 1,622 | 4,674.9 / 1,543 | 1,337.2 / 52 |
| `tools/call` | 1,722.5 / 1,626 | 1,578.2 / 1,538 | 1,480.0 / 53 |

`-Xms`를 생략했을 때 Clever 평균 컨테이너 메모리는 고정 힙 대비 list에서 4.9%, call에서 5.4% 감소했습니다. 같은 재측정에서 처리량은 각각 5.0%와 8.4% 낮아졌습니다. [지연, CPU 및 힙 샘플을 포함한 ZGC 재측정 상세](docs/benchmarks/README.ko-KR.md#clever-zgc-xms-ab)

### 최대 힙만 지정한 G1과 ZGC 비교

두 설정 모두 `-Xmx1300m`만 지정하고 `-Xms`는 생략했습니다. 같은 배치의 HTTP/1.1 재측정에서 메서드별로 동시성 4로 50만 건을 오류 없이 완료했습니다. 표는 QPS / 평균 컨테이너 메모리(MiB) / P99.9(ms)입니다.

| 메서드 | G1 | ZGC |
| --- | ---: | ---: |
| `tools/list` | 4,998.5 / 400 / 7.724 | 4,469.1 / 1,545 / 10.781 |
| `tools/call` | 2,177.9 / 415 / 22.825 | 2,141.8 / 1,543 / 24.802 |

ZGC 대비 G1의 평균 컨테이너 메모리는 list -74.1%, call -73.1% 변했고 처리량은 각각 +11.8%, +1.7% 변했습니다. [G1과 ZGC 재측정 상세](docs/benchmarks/README.ko-KR.md#clever-g1-zgc-xmx)

## 배포 패키지와 라이선스

[배포 패키지 가이드](distribution/README.md)에 JVM 및 Native Image 아카이브 구조와 정확한 릴리스 후보의 검증 방법이 설명되어 있습니다. [한국어 운영 가이드](docs/guide/ko-KR/README.md)를 이용할 수 있으며, 운영 가이드는 영어, 중국어 간체/번체, 일본어로도 제공됩니다. 관리 콘솔 UI는 중국어 간체와 영어만 지원합니다.

Clever 자체 저작물에는 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt)이 **동시에 적용**됩니다. 둘 중 하나를 선택하는 OR 방식이 아닙니다. [LICENSE](LICENSE), [NOTICE](NOTICE), [라이선스 정책](docs/LICENSE_POLICY.md) 및 [서드파티 배포 무결성](docs/GA_RELEASE_LEGAL_GATE.md)을 참고하세요. 외부 의존성에는 각각의 라이선스가 유지됩니다.
