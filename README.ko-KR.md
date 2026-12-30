<div align="center">

# Clever

### LLM, MCP 및 Agent를 위한 통합 AI 게이트웨이

AI 인프라의 라우팅, 보안과 관측을 한곳에서.

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[빠른 시작](#quick-start)** &nbsp; · &nbsp; **[문서](docs/guide/ko-KR/README.md)** &nbsp; · &nbsp; **[벤치마크](docs/benchmarks/README.ko-KR.md)** &nbsp; · &nbsp; **[기여하기](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

<img src="docs/images/clever-console-preview.png" alt="Clever console preview" width="920">

<sub>콘솔 미리보기 · 가상 데이터이며 백엔드 검증을 의미하지 않습니다</sub>

</div>

**정식 릴리스:** [0.3.42 JVM](https://github.com/funky-eyes/clever/releases/tag/0.3.42) · Java 25 · Native Image는 포함되지 않습니다. `main`은 0.4.0-SNAPSHOT이며 문서에 더 최신 기능이 포함될 수 있습니다. [릴리스 노트](https://github.com/funky-eyes/clever/blob/0.3.42/docs/releases/0.3.42.md).

## Clever로 할 수 있는 일

| 🔌 여러 MCP 서버를 하나의 입구로 | 🤖 모델 프로바이더를 하나의 API로 | 🛠️ REST API를 Agent 도구로 |
| --- | --- | --- |
| 여러 MCP 엔드포인트의 도구 검색과 접근 관리를 하나의 게이트웨이에서 제공합니다. | OpenAI 호환 API 요청을 라우팅하고 장애 조치와 할당량을 설정합니다. | OpenAPI 작업을 가져와 지원되는 엔드포인트를 MCP 도구로 호출합니다. |
| [예제 실행 →](examples/mcp-first-request/README.md) | [예제 실행 →](examples/llm-routing/README.md) | [예제 실행 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>주요 기능</summary>

<a id="capabilities"></a>

## 주요 기능

아래는 개발 브랜치의 기능이며 모든 기능이 0.3.42에 포함되는 것은 아닙니다.

| 분야 | 지원 기능 |
| --- | --- |
| MCP | MCP `2026-07-28`의 도구, 리소스, 프롬프트를 카탈로그에 모으고 가상 서버별로 공개 범위를 지정할 수 있습니다. Tasks와 구독도 지원합니다. [아키텍처](docs/ARCHITECTURE.md) |
| 에이전트와 API | A2A 에이전트를 호출하고 HTTP/OpenAPI에서 로컬 도구를 만들 수 있습니다. 지원 대상인 A2A 에이전트와 gRPC 단항 메서드는 MCP 도구로 공개할 수 있습니다. [운영 가이드](docs/guide/ko-KR/README.md) |
| LLM API | OpenAI 호환 모델 목록, Chat Completions, Embeddings, 상태 비저장 Responses API를 지원합니다. Chat에서는 JSON/SSE, 함수 도구, 이미지 입력을 사용할 수 있습니다. Anthropic Messages는 Chat의 업스트림으로 설정할 수 있습니다. [LLM API](docs/llm-registry.md#use-an-openai-client) |
| LLM 관리 | 팀별로 프로바이더 자격 증명, 모델 별칭, 호출자 권한을 관리합니다. 사용량 기록과 호출자·모델·프로바이더별 할당량, 우선순위에 따른 장애 조치를 지원합니다. [LLM 레지스트리](docs/llm-registry.md) |
| 관리와 보안 | React 관리 콘솔에서 사용자, 팀, API 토큰, LLM 프로바이더, 모델 별칭을 관리할 수 있습니다. 로컬 인증, JWT, OIDC, 역할 기반 접근 제어를 지원합니다. [설정](docs/CONFIGURATION.md) |
| 통신과 관측성 | 인바운드 HTTP/1.1, HTTP/2, QUIC 기반 HTTP/3에 공통 라우팅 및 인가 정책을 적용합니다. 아웃바운드 HTTP는 Apache HttpClient Async를 사용합니다. Prometheus 메트릭, JDBC 감사 로그, 선택형 OTLP/HTTP 추적을 지원합니다. [운영](docs/OPERATIONS.md) |

</details>

<a id="quick-start"></a>

## 빠른 시작

> **에이전트에 재고 조회만 허용하기** · [Docker 데모 실행](examples/docker-quickstart/README.ko-KR.md)
>
> JVM 정식 버전으로 OpenAPI 예제를 가져와 읽기 전용 접근을 확인합니다. 처음 실행할 때 로컬에서 이미지를 빌드합니다.

호환되는 POSIX 호스트 및 Java 25 런타임이 필요합니다. 0.3.42 JVM 정식 릴리스는 GraalVM JDK 25.4 계열에서 빌드하고 검증했습니다. 아래 로컬 예제에서는 OpenSSL로 초기 로그인 자격 증명을 생성합니다.

### 1. JVM 설치 패키지 다운로드, 검증 및 압축 해제

[0.3.42 Release](https://github.com/funky-eyes/clever/releases/tag/0.3.42)에서 `clever-0.3.42-jvm.tar.gz`, `jvm-checksums.sha256`, `jvm-build-provenance.json`을 같은 디렉터리에 다운로드합니다. 패키지에 `lib/clever-core.jar`가 들어 있습니다. 소스 빌드는 [배포 가이드](distribution/README.md)를 참고하세요.

```bash
sha256sum -c jvm-checksums.sha256
```

macOS에서는 `shasum -a 256 -c jvm-checksums.sha256`을 사용합니다. 두 파일 모두 확인되면 압축을 풉니다.

```sh
tar -xzf clever-0.3.42-jvm.tar.gz
cd clever-0.3.42-jvm
```

<a id="2-로컬-인스턴스-실행"></a>

### 2. 로컬 설정 파일 만들기

새 설치에 사용할 비공개 `conf/clever.properties`를 만듭니다. 이 예제는 루프백 주소에서 수신하고 `data/`의 H2 파일을 사용하며 OpenSSL로 자격 증명을 생성합니다.

```sh
(
  set -euC
  umask 077
  jwt_secret=$(openssl rand -hex 32)
  encryption_key=$(openssl rand -base64 32)
  admin_password=$(openssl rand -hex 16)
  cat > conf/clever.properties <<EOF
clever.auth.required=true
clever.jwt.secret=$jwt_secret
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=$admin_password
clever.encryption.key=$encryption_key
clever.host=127.0.0.1
clever.port=6011
clever.tcp.tls.enabled=false
clever.http3.enabled=false
clever.db.dialect=h2
clever.db.url=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
clever.db.user=sa
clever.db.password=
EOF
)
```

### 3. Clever 시작 및 상태 확인

`conf/clever.properties`를 저장한 후 압축을 푼 설치 디렉터리(`clever-0.3.42-jvm/`)에서 다음 명령을 실행합니다.

```sh
./bin/clever run
```

Clever는 포그라운드에서 실행됩니다. 현재 터미널을 열어 둔 상태로 다른 터미널에서 서비스 상태를 확인합니다.

```sh
curl -fsS http://127.0.0.1:6011/health
```

[관리 콘솔](http://127.0.0.1:6011/console/)을 열고 `admin`과 `conf/clever.properties`의 `clever.bootstrap.admin.password`로 로그인합니다.

로컬에서 더 작은 힙을 사용하려면 Clever를 시작하기 전에 환경 변수 `CLEVER_JVM_XMS=256m`과 `CLEVER_JVM_XMX=768m`을 내보냅니다.

설치 패키지의 기본 데이터베이스는 PostgreSQL입니다. 배포하려면 `conf/clever.properties.example`을 비공개 `conf/clever.properties`로 복사하고 데이터베이스, 지속해서 사용할 서명·암호화 키, 초기 관리자 자격 증명 및 TLS를 설정합니다. [배포 설정](docs/CONFIGURATION.md)

[첫 MCP 요청 예제](examples/mcp-first-request/README.md)에서 로컬 업스트림을 등록하고 도구를 검색하여 Clever를 통해 호출하세요. 추가 로컬 설정이 필요하며 이미 실행 중이라면 설정 후 재시작해야 합니다.

## IDE에서 실행

저장소 루트에서 로컬 IDE 설정 파일이 아직 없으면 생성합니다.

```sh
(
  set -eu
  umask 077
  ide_config=core/src/main/resources/clever.properties
  if [ ! -e "$ide_config" ] && [ ! -L "$ide_config" ]; then
    cp core/src/main/resources/clever-defaults.properties "$ide_config"
    chmod 600 "$ide_config"
  fi
)
```

위의 예처럼 인증, 서명 키, 초기 관리자를 설정합니다. Git은 이 파일을 무시하고 Maven은 JAR에서 제외합니다. IntelliJ IDEA 또는 VS Code에서 루트 Maven 프로젝트를 열고 GraalVM JDK 25로 `mvn install`을 실행합니다. 작업 디렉터리를 저장소 루트로 지정하고 `core` 모듈의 `icu.funkye.clever.CleverApplication`을 시작합니다. [IDE 설정 검색 순서](docs/CONFIGURATION.md#ide-run-with-local-properties)

<a id="runtime-settings"></a>

## 런타임 설정

이 소스에서 빌드한 배포 패키지의 JVM 런처는 `run`, `start`, `restart`에 다음 설정을 적용합니다. 힙 비율은 JVM이 감지한 컨테이너 메모리 한도를 반영합니다.

| 환경 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `CLEVER_JVM_XMS` | JVM이 사용할 수 있는 메모리의 70% | 초기 힙 크기(`-Xms`) |
| `CLEVER_JVM_XMX` | JVM이 사용할 수 있는 메모리의 70% | 최대 힙 크기(`-Xmx`) |
| `CLEVER_JVM_XSS` | `512k` | 스레드 스택 크기(`-Xss`) |
| `CLEVER_JVM_GC` | `G1` | GC 선택. `G1`, `Parallel`, `Serial`, `ZGC` 지원 |

설정을 유지하려면 다음 예처럼 권한이 `600`인 `conf/clever.env` 또는 서비스 환경 변수에 값을 지정하세요. 파일에서 대입한 값은 상속된 환경 변수보다 우선합니다. 애플리케이션 설정에서는 환경 변수가 `conf/clever.properties`보다 우선합니다. 크기나 GC 값이 비어 있거나 설정되지 않으면 기본값을 사용합니다.

```bash
CLEVER_JVM_XMS=512m
CLEVER_JVM_XMX=1536m
CLEVER_JVM_GC=ZGC
```

| 자주 쓰는 환경 변수 | 기본값 또는 설정 방법 |
| --- | --- |
| `CLEVER_HOST`, `CLEVER_PORT` | `127.0.0.1`, `6011` |
| `CLEVER_AUTH_REQUIRED` | `true`. 보호된 경로에 인증 요구 |
| `CLEVER_DB_DIALECT`, `CLEVER_DB_URL`, `CLEVER_DB_USER` | `postgresql`, `jdbc:postgresql://127.0.0.1:5432/clever`, `clever`. 비밀번호는 `CLEVER_DB_PASSWORD`로 설정 |
| `CLEVER_JWT_SECRET`, `CLEVER_ENCRYPTION_KEY` | 서명용 비밀 값과 저장 데이터 암호화 키 설정 |
| `CLEVER_BOOTSTRAP_ADMIN_USERNAME`, `CLEVER_BOOTSTRAP_ADMIN_PASSWORD` | 최초 시작 시 생성되는 관리자 자격 증명 설정 |
| `CLEVER_LOG_HOME` | `$HOME/logs/clever` |
| `CLEVER_JAVA` | Java 실행 파일 경로. 생략하면 `JAVA_HOME/bin/java`, 그다음 `PATH`의 `java` 사용 |

[배포 가이드](distribution/README.md) · [설정 레퍼런스](docs/CONFIGURATION.md)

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

## 벤치마크

- [MCP B1 측정](docs/benchmarks/README.ko-KR.md#mcp-comparison)에서 Clever는 `tools/list` 4,911.9 QPS, `tools/call` 1,995.0 QPS를 기록했습니다. AISIX와 IBM Context Forge의 수치는 11월 측정값입니다.
- [LLM 테스트(100 RPS)](docs/benchmarks/README.ko-KR.md#llm-comparison)에서 Clever를 경유한 클라이언트 P99 지연 시간은 직접 호출보다 22.40 ms 길었습니다. 공개된 증가폭은 LiteLLM Rust가 0.90 ms, Bifrost가 4.40 ms입니다. 측정 환경과 활성화한 기능이 달라 순위를 매기지 않았습니다.

<details>
<summary>벤치마크 근거 및 측정 조건</summary>

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 재측정 · B1 (2026-12-30)

B1은 최적화 후 첫 번째 측정입니다. 각 메서드에서 50만 건이 모두 성공했습니다. 최적화 후 두 회차를 합산하면 list는 4,849.8 QPS, call은 1,997.8 QPS입니다.

| B1 메서드 | QPS | 클라이언트 평균 / P99 / P99.9 (ms) | 게이트웨이 자체 평균 / P99 / P99.9 (ms) |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 |

[B1 단일 결과, 두 회차 합산 결과 및 측정 조건](docs/benchmarks/README.ko-KR.md#mcp-http1-b1-2026-12-30)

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

</details>

## 배포 패키지와 라이선스

[배포 패키지 가이드](distribution/README.md)에 JVM 및 Native Image 아카이브 구조와 정확한 릴리스 후보의 검증 방법이 설명되어 있습니다. [한국어 운영 가이드](docs/guide/ko-KR/README.md)를 이용할 수 있으며, 운영 가이드는 영어, 중국어 간체/번체, 일본어로도 제공됩니다. 관리 콘솔 UI는 중국어 간체와 영어만 지원합니다.

Clever 자체 저작물에는 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt)이 **동시에 적용**됩니다. 둘 중 하나를 선택하는 OR 방식이 아닙니다. [LICENSE](LICENSE), [NOTICE](NOTICE), [라이선스 정책](docs/LICENSE_POLICY.md) 및 [서드파티 배포 무결성](docs/GA_RELEASE_LEGAL_GATE.md)을 참고하세요. 외부 의존성에는 각각의 라이선스가 유지됩니다.
