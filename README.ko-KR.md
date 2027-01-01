<div align="center">

# Clever

### LLM, MCP 및 Agent를 위한 통합 AI 게이트웨이

AI 인프라의 라우팅, 보안과 관측을 한곳에서.

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[빠른 시작](#quick-start)** &nbsp; · &nbsp; **[문서](docs/guide/ko-KR/README.md)** &nbsp; · &nbsp; **[벤치마크](docs/benchmarks/README.ko-KR.md)** &nbsp; · &nbsp; **[기여하기](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

**[모델 라우팅](docs/guide/ko-KR/console.md#models)** · **[MCP 및 에이전트](docs/guide/ko-KR/console.md#mcp)** · **[모델 키 없이 Docker로 체험하기](examples/docker-quickstart/README.ko-KR.md)**

<a href="docs/guide/ko-KR/console.md"><img src="docs/guide/images/start-en.png" alt="모델, MCP 서비스 또는 REST API로 시작하기" width="920"></a>

<sub>콘솔 미리보기 · 가상 데이터이며 백엔드 검증을 의미하지 않습니다</sub>

</div>

[화면으로 보는 콘솔 가이드](docs/guide/ko-KR/console.md) · [0.4.0으로 업그레이드](docs/releases/0.4.0.md)

<details>
<summary>MCP 서비스, 모델 장애 조치와 팀 예산</summary>

**등록한 MCP 서비스에서 도구 검색**

[![등록한 MCP 서비스에서 도구 검색](docs/guide/images/gateways-en.png)](docs/guide/ko-KR/console.md#mcp)

**요청 제한 후 예비 공급자로 전환한 요청**

[![요청 제한 후 예비 공급자로 전환한 요청](docs/guide/images/llm-explain-en.png)](docs/guide/ko-KR/console.md#models)

**팀의 예상 비용과 보류 금액 및 잔액**

[![팀의 예상 비용과 보류 금액 및 잔액](docs/guide/images/llm-budget-en.png)](docs/guide/ko-KR/console.md#budget)

</details>

**Clever 0.4.0 JVM · 출시 미리 보기** · Linux / macOS / Windows · GraalVM JDK 25 · [릴리스 노트](docs/releases/0.4.0.md)

[LLM 사용량 관리](docs/llm-replica-contract.md#choose-a-billing-topology)의 기본 모드는 `memory`입니다. 이 모드에서는 게이트웨이 한 대만 추론 요청을 받아야 합니다. 여러 대가 동시에 요청을 받으려면 모든 인스턴스에 `CLEVER_LLM_ACCOUNTING_MODE=database`를 설정하고 쓰기 가능한 동일한 주 데이터베이스에 연결하세요. 분당 토큰 한도(TPM), 일일 토큰 한도와 예산 예약액을 공유할 수 있습니다. 분당 요청 수(RPM), 조건부 속도 제한과 동시 실행 한도는 인스턴스별로 적용됩니다.

## Clever로 할 수 있는 일

| 🔌 여러 MCP 서버를 하나의 입구로 | 🤖 모델 프로바이더를 하나의 API로 | 🛠️ REST API를 Agent 도구로 |
| --- | --- | --- |
| 여러 MCP 엔드포인트의 도구 검색과 접근 관리를 하나의 게이트웨이에서 제공합니다. | OpenAI 호환 API 요청을 라우팅하고 장애 조치와 할당량을 설정합니다. | OpenAPI 작업을 가져와 지원되는 엔드포인트를 MCP 도구로 호출합니다. |
| [예제 실행 →](examples/mcp-first-request/README.md) | [예제 실행 →](examples/llm-routing/README.md) | [예제 실행 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>주요 기능</summary>

<a id="capabilities"></a>

## 주요 기능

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
> OpenAPI 예제를 가져와 읽기 전용 접근을 확인합니다. 기본적으로 스크립트에 지정된 공개 JVM 배포본으로 로컬에서 Docker 이미지를 빌드합니다. 0.4.0을 미리 사용하려면 `--candidate`에 로컬 출시 후보 압축 파일과 검증된 SHA-256 값을 지정하세요.

GraalVM JDK 25를 준비하세요. 아래 명령은 Linux와 macOS용이며 OpenSSL로 초기 로그인 정보를 생성합니다.

RC1 다음 후보 버전부터 Linux, macOS, Windows에서 같은 JVM 패키지를 사용합니다. macOS에서는 `shasum -a 256 -c jvm-checksums.sha256`으로 검증하세요. Windows에서는 [PowerShell 설치 절차](distribution/README.md#windows)에 따라 `.\bin\clever.cmd run`으로 시작하세요. 두 실행기 모두 `start`, `status`, `restart`, `stop`을 지원합니다.

### 1. JVM 설치 패키지 다운로드, 검증 및 압축 해제

0.4.0이 출시되면 [GitHub Releases](https://github.com/funky-eyes/clever/releases)의 0.4.0 항목에서 아래 파일 네 개를 같은 디렉터리에 다운로드합니다. 출시 전에는 검증된 동일한 0.4.0 후보 빌드의 파일을 사용합니다.

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

[소스에서 개발용 설치 파일 빌드](distribution/README.md#build-an-installation-archive-with-maven)

```bash
sha256sum -c jvm-checksums.sha256
```

세 체크섬이 모두 일치하고 `jvm-candidate.txt`의 버전, 커밋, 소스 트리가 올바른지 확인한 후 압축을 풉니다.

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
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

`conf/clever.properties`를 저장한 후 압축을 푼 설치 디렉터리(`clever-0.4.0-jvm/`)에서 다음 명령을 실행합니다.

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

- [아키텍처 및 프로토콜 계약](docs/ARCHITECTURE.md)
- [런타임 설정](docs/CONFIGURATION.md), [OAuth/보안](docs/OAUTH_SECURITY.md) & [스토리지](docs/STORAGE.md)
- [운영 및 관측성](docs/OPERATIONS.md), [Workload ID 전파](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [알림 outbox 성능 근거](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image 엔지니어링](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge 호환 범위](docs/COMPATIBILITY.md)

기여자 및 에이전트 규칙은 [AGENTS.md](AGENTS.md)를 참고하세요. 릴리스 후보는 **정확한 커밋 및 실제 패키징된 바이너리**를 기준으로 검증되어야 하며, 단위 테스트 통과만으로 GA를 선언할 수 없습니다.

## 벤치마크

- [MCP 벤치마크](docs/benchmarks/README.ko-KR.md#mcp-comparison)　HTTP/1.1 동시 요청 4개로 Clever는 `tools/list` **4,911.9 QPS**, `tools/call` **1,995.0 QPS**를 기록했습니다.
- [LLM 벤치마크](docs/benchmarks/README.ko-KR.md#llm-comparison)　100 RPS에서 Clever의 직접 호출 대비 클라이언트 추가 지연 시간은 **P50 3.29 ms, P99 22.40 ms**였습니다.

## 배포 패키지와 라이선스

[배포 패키지 가이드](distribution/README.md)에 JVM 및 Native Image 아카이브 구조와 정확한 릴리스 후보의 검증 방법이 설명되어 있습니다. [한국어 운영 가이드](docs/guide/ko-KR/README.md)를 이용할 수 있으며, 운영 가이드는 영어, 중국어 간체/번체, 일본어로도 제공됩니다. 관리 콘솔 UI는 중국어 간체와 영어만 지원합니다.

Clever 자체 저작물에는 [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0 (Draft)](LICENSES/Anti-996-1.0.txt)이 **동시에 적용**됩니다. 둘 중 하나를 선택하는 OR 방식이 아닙니다. [LICENSE](LICENSE), [NOTICE](NOTICE), [라이선스 정책](docs/LICENSE_POLICY.md) 및 [서드파티 배포 무결성](docs/GA_RELEASE_LEGAL_GATE.md)을 참고하세요. 외부 의존성에는 각각의 라이선스가 유지됩니다.
