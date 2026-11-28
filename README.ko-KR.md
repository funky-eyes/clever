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

## MCP 게이트웨이 벤치마크: 2 CPU / 4 GiB (2026-11-25)

같은 Spring AI demo 업스트림과 HTTP/1.1 클라이언트 4개를 사용해 Clever, AISIX, IBM Context Forge를 비교했습니다. Clever와 AISIX는 각각 `call`과 `list`를 50만 회 완료했습니다. Context Forge는 성능이 지나치게 낮아 `tools/call`을 업스트림 성공 약 39,500회 후 조기 중단했습니다. 별도로 `tools/list`는 15,000회 워밍업 후 5초 대기하고 10,000회를 측정했습니다. 중단된 `call`은 클라이언트의 지연 및 오류 최종 요약이 없습니다.

| 제품 / 버전 | 메서드 | 요청 수 | QPS | 클라이언트 평균 RT / P99 | 평균 CPU | 평균 메모리 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Clever `0.3.42` (`f2756fa`) | `tools/call` | 500,000 / 오류 0건 | 2,022.7 | 1.977 / 5.776 ms | 1.572코어 (78.6%) | 604 MiB |
| Clever `0.3.42` (`f2756fa`) | `tools/list` | 500,000 / 오류 0건 | 4,451.5 | 0.898 / 2.595 ms | 1.342코어 (67.1%) | 698 MiB |
| AISIX `1.11.0` | `tools/call` | 500,000 / 오류 0건 | 1,795.7 | 2.227 / 4.595 ms | 1.034코어 (51.7%) | 17.32 MiB |
| AISIX `1.11.0` | `tools/list` | 500,000 / 오류 0건 | 1,724.1 | 2.320 / 5.386 ms | 1.031코어 (51.6%) | 17.09 MiB |
| IBM Context Forge `v1.1.1` | `tools/call` (부분 측정) | 업스트림 성공 약 39,541회 / 목표 500,000회; 오류 수 확인 불가 | 약 48.8 | 확인 불가 | 1.820코어 (91.0%) | 817.7 MiB |
| IBM Context Forge `v1.1.1` | `tools/list` | 10,000 / 오류 0건 | 78.878 | 50.699 / 98.203 ms | 2.024코어 (101.2%*) | 781.5 MiB |

이 결과는 진단용이며 조건을 완전히 맞춘 용량 비교는 아닙니다. 노출된 Tool 수와 인증 방식이 다릅니다. Context Forge는 Gunicorn worker 2개와 SQLite를 사용했으며, 이번 부하 테스트 설정에서는 라우트 수준 속도 제한을 해제했습니다. 메모리는 Clever의 `memory.current`와 AISIX/Context Forge의 cAdvisor working set으로 측정해 직접 비교할 수 없습니다. *CPU 카운터 보간값은 2.024코어로, 설정된 2코어 한도에 거의 도달한 값입니다. 측정 방식은 [상세 보고서](docs/benchmarks/README.ko-KR.md#earlier-comparison)를 참고하세요. 버전 식별자와 CFS 스로틀링 세부 내용도 보고서에 있습니다.

## 배포 패키지와 라이선스

[배포 패키지 가이드](distribution/README.md)에 JVM 및 Native Image 아카이브 구조와 정확한 릴리스 후보의 검증 방법이 설명되어 있습니다. [한국어 운영 가이드](docs/guide/ko-KR/README.md)를 이용할 수 있으며, 운영 가이드는 영어, 중국어 간체/번체, 일본어로도 제공됩니다. 관리 콘솔 UI는 중국어 간체와 영어만 지원합니다.

Clever 자체 저작물에는 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt)이 **동시에 적용**됩니다. 둘 중 하나를 선택하는 OR 방식이 아닙니다. [LICENSE](LICENSE), [NOTICE](NOTICE), [라이선스 정책](docs/LICENSE_POLICY.md) 및 [서드파티 배포 무결성](docs/GA_RELEASE_LEGAL_GATE.md)을 참고하세요. 외부 의존성에는 각각의 라이선스가 유지됩니다.
