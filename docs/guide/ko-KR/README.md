# Clever 배포 및 사용 가이드

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever는 모델과 MCP 서비스, 에이전트를 연결하는 자체 호스팅 AI 게이트웨이입니다. 0.4.0은 Java 25 JVM을 대상으로 하며 Native Image는 별도로 출시합니다.

## 첫 요청 보내기

1. [모델을 연결하고 요청에 응답한 공급자 확인하기](console.md#models)
2. [MCP 서비스를 등록하고 클라이언트에 표시되는 도구 확인하기](console.md#mcp)
3. [OpenAPI 작업을 미리 보고 읽기 전용 도구 호출하기](console.md#openapi)

[화면으로 보는 콘솔 가이드](console.md) · [0.4.0으로 업그레이드](../../releases/0.4.0.md)

> **0.4.0의 기본 과금 모드인 `memory`에서는 하나의 게이트웨이만 LLM 요청을 받아야 합니다. 여러 게이트웨이가 동시에 요청을 처리하고 예산을 공유하려면 모두 `CLEVER_LLM_ACCOUNTING_MODE=database`로 설정하세요. 시작하기 전에 기존 `local` 값을 제거하세요.**

## 설정 파일

`conf/clever.properties.example`을 `conf/clever.properties`로 복사하고 `clever.jwt.secret`, `clever.bootstrap.admin.username`, `clever.bootstrap.admin.password` 등을 설정합니다. JAR를 직접 실행할 때는 작업 디렉터리의 `clever.properties`를 사용할 수 있습니다. `CLEVER_CONFIG_FILE`로 다른 파일을 지정할 수 있습니다. `CLEVER_JWT_SECRET` 등의 환경 변수가 파일 설정보다 우선하며, 마지막으로 기본값이 적용됩니다. 비밀 정보가 포함된 파일의 권한을 보호하세요. 기존 `conf/clever.env`도 지원합니다.

초기 관리자 비밀번호는 계정을 처음 만들 때만 사용되며, 설정을 변경해도 기존 계정의 비밀번호는 재설정되지 않습니다. 유효한 대화형 세션에서 `POST /users/me/change-password`로 변경하면 기존 세션이 취소됩니다. 시작 설정을 변경한 후 재시작하세요.

## 배포 패키지 선택

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.4.0-jvm.tar.gz` | 호환되는 Java 25 런타임이 필요합니다(빌드 검증에는 GraalVM JDK 25 사용). JDK는 패키지에 포함되지 않습니다. |
| AOT | `clever-<version>-aot-linux-amd64.tar.gz` | Java 없이 실행되는 Linux amd64 네이티브 바이너리입니다. 호환되는 시스템 라이브러리와 별도의 Native Image 릴리스 검증이 필요합니다. |

`main` 소스에서 빌드한 JVM 설치 패키지의 파일명은 `clever-<version>-jvm-worktree.tar.gz`입니다. `main` 패키징 도구로 고정 버전의 JVM 후보를 만들면 파일명은 `clever-<version>-jvm.tar.gz`입니다. [소스 패키징](../../../distribution/README.md#build-an-installation-archive-with-maven)

RC1 다음 후보 버전부터 Linux, macOS, Windows에서 같은 JVM 패키지를 사용합니다. macOS에서는 `shasum -a 256 -c jvm-checksums.sha256`으로 검증하세요. Windows에서는 [PowerShell 설치 절차](../../../distribution/README.md#windows)에 따라 `.\bin\clever.cmd run`으로 시작하세요. 두 실행기 모두 `start`, `status`, `restart`, `stop`을 지원합니다.

JVM 패키지에는 PostgreSQL과 개발용 H2가 포함되며, MySQL을 사용하려면 별도로 구한 Connector/J를 `libs/`에 넣어야 합니다. Native는 PostgreSQL만 지원합니다. Connector/J를 네이티브 실행 파일에 재배포할 권한이 확인되지 않았고 H2도 PostgreSQL 전용 배포 범위에 포함되지 않기 때문입니다. 이는 배포 범위의 선택이며 GraalVM의 제약이 아닙니다. 두 설치 패키지는 PostgreSQL 및 보안 기본값과 설정 파일·환경 변수 우선순위가 같으며, Native 실행 파일을 직접 실행할 때는 PostgreSQL을 명시적으로 설정해야 합니다.

> 0.4.0 JVM 설치 파일에는 `lib/clever-core.jar`, `LICENSE`, `NOTICE`가 포함됩니다. Native Image는 별도로 출시됩니다.

<a id="압축-해제-및-실행"></a>

## 다운로드 및 압축 해제

0.4.0이 출시되면 [GitHub Releases](https://github.com/funky-eyes/clever/releases)의 0.4.0 항목에서 아래 파일 네 개를 같은 디렉터리에 다운로드합니다. 출시 전에는 검증된 동일한 0.4.0 후보 빌드의 파일을 사용합니다.

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

```bash
sha256sum -c jvm-checksums.sha256
```

세 체크섬이 모두 일치하고 `jvm-candidate.txt`의 버전, 커밋, 소스 트리가 올바른지 확인한 후 압축을 풉니다.

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
```

## 안전한 설정

새로 설치할 때 properties 템플릿을 복사하고 생성한 파일의 접근 권한을 제한합니다.

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

`conf/clever.properties`에 다음 키를 설정하고 자리 표시자는 각각 생성한 비밀값으로 바꿉니다. 예를 들어 서명 키는 `openssl rand -hex 32`, 초기 비밀번호는 `openssl rand -hex 16`으로 생성합니다.

```properties
clever.auth.required=true
clever.jwt.secret=<generated-signing-secret>
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=<generated-admin-password>
```

설치 패키지는 PostgreSQL을 기본으로 사용합니다. 배포할 때 `clever.db.url`, `clever.db.user`, `clever.db.password`, 유지할 `clever.encryption.key` 및 TLS를 설정합니다. `CLEVER_DB_URL`, `CLEVER_AUTH_REQUIRED` 등의 환경 변수는 대응하는 파일 설정보다 우선합니다. [로컬 H2 실행 예제](https://github.com/funky-eyes/clever/blob/cc23457c16d9882e23509302e129443018292ca7/README.ko-KR.md#2-로컬-인스턴스-실행)

## Clever 시작 및 준비 상태 확인

`conf/clever.properties`를 저장한 후 Linux 또는 macOS의 압축 해제 디렉터리에서 다음 명령으로 Clever를 포그라운드에서 시작합니다.

```sh
./bin/clever run
```

TLS를 끈 로컬 루프백 환경에서는 다른 터미널에서 준비 상태를 확인합니다.

```sh
curl -fsS http://127.0.0.1:6011/health
```

[관리 콘솔](http://127.0.0.1:6011/console/)을 열고 설정한 관리자 자격 증명으로 로그인합니다. TLS를 활성화했다면 설정한 HTTPS 호스트와 포트에서 `/health` 및 `/console/`에 접속합니다. 사설 CA를 사용한다면 curl의 `--cacert`로 해당 인증서를 지정합니다.

## 추가 설정

### JVM / AOT 메모리 설정

서비스 환경 또는 비공개 `conf/clever.env`에서 시작 메모리 설정을 조정할 수 있습니다. JVM 패키지는 기본적으로 G1과 512k 스레드 스택을 사용합니다. 초기 힙과 최대 힙은 모두 JVM이 사용할 수 있는 메모리의 70%로 설정되며, JVM이 감지한 컨테이너 메모리 한도를 반영합니다. `CLEVER_JVM_GC`로 `G1`, `Parallel`, `Serial`, `ZGC` 중 하나를 선택하고, `CLEVER_JVM_XMS`, `CLEVER_JVM_XMX`, `CLEVER_JVM_XSS`로 힙과 스레드 스택 크기를 설정합니다. AOT 패키지는 GraalVM Native Image Serial GC의 최대 힙 비율 75%와 스레드 스택 512k를 기본으로 사용합니다. 비율은 `CLEVER_AOT_MAX_HEAP_PERCENT=60`으로 조정하고, `CLEVER_AOT_XMX=2g`를 지정하면 고정 최대 힙이 우선됩니다. `CLEVER_AOT_XMS`는 초기 힙, `CLEVER_AOT_STACK_SIZE`는 스레드 스택을 선택적으로 설정합니다. 포그라운드 `run`과 백그라운드 `start` / `restart`는 같은 설정을 사용합니다.

### 업스트림 OAuth 자격 증명 캐시

사용자 OAuth 액세스 토큰과 동적 등록 클라이언트는 별도의 프로세스 내 캐시를 사용합니다. 저장소 재확인 간격은 각각 기본 300초이며 `CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS`와 `CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS`로 조정합니다. 보관 항목 한도는 각각 기본 10,000개이며 `CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES`와 `CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES`로 조정합니다. 이는 요청 동시성 제한이 아니며 진행 중인 요청이 보유한 항목은 완료될 때까지 보관 목표를 일시적으로 초과할 수 있습니다. 검증된 스냅샷 경로에서 사용자 토큰의 초기 캐시 미스는 백그라운드 읽기를 시작하고 JSON-RPC 오류 `-32001`(HTTP 200)을 반환합니다. 호출자가 재시도해야 하며 업스트림 요청은 전송되지 않습니다. 복구 가능한 데이터베이스 연결 장애가 확인되면 이전에 읽었고 실제로 만료되지 않은 액세스 토큰을 재사용할 수 있습니다. 파싱, 복호화 및 인증 실패는 요청을 거부합니다. 관리 작업과 기존 경로의 동적 클라이언트 등록(DCR), 토큰 갱신, 갱신 임대 및 대화형 인가는 여전히 영구 저장소를 기다릴 수 있습니다. [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/user_oauth/mod.rs)처럼 저장소 장애 중 로컬 액세스 토큰을 계속 사용할 수 있습니다. 따라서 장애 중 다른 복제본의 취소 반영은 캐시 간격보다 늦어질 수 있으며 토큰 만료 시각을 모르면 상한이 없습니다. 만료가 확인된 유휴 액세스 토큰 스냅샷은 백그라운드에서 삭제하며 진행 중인 요청은 완료될 때까지 보유할 수 있습니다. 복구 후 다시 확인하며, 사용자 OAuth MCP 요청이 HTTP 401을 받으면 조건을 충족할 때만 자격 증명을 갱신하고 최대 한 번 재전송합니다. 신뢰할 수 있는 자격 증명 revision을 제공하지 않는 사용자 정의 저장소는 요청을 거부하며 재전송하지 않습니다. 재실행할 수 없는 대화형 이어가기 요청은 한 번만 전송합니다. 이미 전송된 요청은 취소할 수 없습니다. 각 복제본과 데이터베이스 프록시 구성에서 시효를 검증하세요.

검증된 MCP 스냅샷 경로에서는 사용자 OAuth 자격 증명을 전송하기 전에 저장 revision이 필요합니다. 업스트림이 401을 반환하면 거부된 revision을 로컬에서 차단하고 제한된 백그라운드 작업으로 갱신 또는 조건부 삭제합니다. 현재 Tool 호출은 현재 설정과 권한 검사를 통과한 후속 자격 증명이 이미 관찰된 경우에만 최대 한 번 재시도합니다. 그 외에는 저장소를 기다리지 않고 기존 재시도 불가 MCP 오류를 반환하며, 이후 요청은 복구된 자격 증명을 사용할 수 있습니다. 저장소 장애가 지속되고 서로 다른 많은 revision이 거부되면 거부 메타데이터가 메모리에서 증가할 수 있으며, 저장소 복구 후 교체 또는 삭제가 확인되면 회수됩니다. Legacy 경로의 동기 동작은 유지됩니다.

검증된 스냅샷 경로에서 OAuth 발급자가 일치하지 않으면 업스트림 전송 없이 인가 필요 오류(`-32004`)를 반환하고 제한된 백그라운드 재읽기를 시작합니다. 같은 액세스 토큰을 사용하는 동시 새 인가를 잘못 삭제하지 않도록 일치하지 않는 영구 자격 증명은 보존하며, 이후 유효한 인가가 이를 대체합니다. 다른 복제본은 각자의 캐시 갱신으로 변경을 확인합니다.

검증된 스냅샷 경로에서는 클라이언트 설정을 검색으로 얻는 경우에도 갱신 구간의 사용자 토큰을 실제 만료까지 사용하고 갱신은 제한된 백그라운드에서 실행합니다. 토큰이 만료되면 업스트림 전송 없이 `-32001`을 반환하며 갱신 후 재시도할 수 있습니다. 이 복제본이 `invalid_grant`를 관찰하면 DB 삭제 실패에도 이전 자격 증명을 거부하고 영구 저장된 새 인가를 다시 읽습니다. 오류를 관찰하기 전에는 만료되지 않은 토큰이 전송될 수 있으며 다른 복제본은 각자의 관찰에 따릅니다. 관리 작업과 기존 경로의 DCR, 검색, 401 처리 및 갱신은 여전히 저장소를 기다릴 수 있습니다.백그라운드 유지 작업은 실패한 조건부 삭제를 재시도하고 갱신 빈도를 제한합니다. refresh token이 없는 자격 증명은 만료 전에 반복 갱신하지 않습니다.거부 상태와 삭제 재시도는 메모리에 있으므로 삭제 성공 전 종료 또는 재시작 시 사라질 수 있습니다. 종료 시 새로운 갱신과 거부 상태 유지 작업을 중지하고 해당 작업을 최대 2초 기다립니다. 자격 증명 캐시 읽기는 별도 스레드에서 실행되며, 중단을 무시하는 JDBC는 계속 실행되고 늦게 획득한 갱신 임대는 60초 만료까지 남을 수 있습니다.

`client_credentials` 토큰은 각 복제본의 메모리에 캐시하며 만료 60초 전부터 사용하지 않습니다. `expires_in`이 없으면 기본 한 시간이고 지정된 유효 기간은 최대 30일로 처리하며 60초 이하 토큰은 캐시하지 않습니다. 설정 항목 수에는 제한이 없습니다. 만료되면 즉시 재사용을 중단하고 백그라운드에서 60초마다 삭제합니다. 업스트림에서 401을 받으면 해당 토큰을 후속 호출용으로 무효화하지만 현재 MCP 호출은 재전송하지 않습니다. 사용자 인가 코드 재시도에는 위의 별도 규칙이 적용됩니다. token-exchange도 401 후 토큰을 다시 교환하고 한 번 재시도할 수 있습니다. 교환된 토큰은 만료 60초 전까지 각 복제본에 캐시하며 유효 기간이 없으면 한 시간, 최장 30일로 처리합니다. 데이터베이스 임대는 사용하지 않으며 한 복제본의 401은 다른 복제본을 즉시 무효화하지 않습니다. 만료된 교환 토큰은 백그라운드에서 60초마다 삭제합니다. 사용자 OAuth 토큰을 교환 입력으로 사용하면 해당 토큰 조회는 영구 저장소에 의존할 수 있습니다.

사용자 인가 토큰은 Gateway 업스트림 URL과 설정된 `oauth_config.token_url`에 연결됩니다. 이전 버전의 연결되지 않은 토큰이나 설정 변경 후 일치하지 않는 토큰은 재인가가 필요합니다. 이 연결에는 URL의 평문 사본을 저장하지 않습니다. token URL을 설정하지 않은 경우 이 연결만으로는 같은 issuer의 검색 결과 변경을 감지하지 못합니다.

OIDC 대기 초대와 최초 사용자 생성은 기존 데이터베이스 경로를 사용합니다. 스냅샷 전환 중에는 일시적으로 HTTP 503이 반환될 수 있습니다. Tool 처리 시작 후 결과를 확인할 수 없으면 MCP 오류에 `retryable: false`가 포함되며 클라이언트는 자동 재전송하면 안 됩니다.

OIDC 서명 키와 검색 주소는 기본 600초 동안 캐시하며 `CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS`로 변경합니다. [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-proxy/src/jwt.rs)처럼 IdP를 사용할 수 없는 동안 기존에 가져온 키를 사용하므로 취소된 서명 키가 갱신 성공 전까지 허용될 수 있습니다. 캐시된 키가 없으면 인증에 실패하며 서명, issuer, audience 및 토큰 만료는 계속 검증합니다.

MCP 스냅샷 조건을 충족하면 이미 연결되고 활성 상태이며 일치하는 대기 초대가 없는 OIDC 사용자는 루트와 Virtual Server의 Tool 경로에서 스냅샷을 사용할 수 있습니다. 신원과 권한은 같은 스냅샷에서 가져옵니다. 최초 프로비저닝, 초대 처리 및 지원되지 않는 요청은 기존 데이터베이스 경로를 사용합니다. 최신성은 권위 있는 데이터베이스 읽기에 달려 있고 이미 전송한 요청은 취소할 수 없습니다. 서명 키가 없거나 만료되면 IdP 요청이 필요할 수 있습니다.

### 선택적 Direct Proxy 다중 라운드 상호작용

Direct Proxy의 `tools/call`은 Tool 실행 전 플러그인을 적용하고 전달 전에 변환된 인수를 검증합니다. 완료 결과와 Task 결과에는 실행 후 플러그인을 적용합니다. 상호작용 핸들은 클라이언트의 원래 인수에 계속 연결됩니다.

스냅샷 조건을 충족하면 루트 Direct Proxy의 개방형 업스트림 `tools/list`와 `tools/call`은 메모리 스냅샷을 사용합니다. 사용자별 자격 증명 재정의가 꺼져 있으면 정적 Bearer 및 API Key 업스트림도 사용할 수 있습니다. 권한 취소와 설정 변경에는 위의 정상 상태와 장애 상태의 운영 스냅샷 규칙이 적용됩니다. 적용되는 유효 기간을 초과하면 요청을 거부합니다. 이미 전송한 요청은 취소할 수 없습니다. Tasks 또는 MRTR이 활성화되어도 조건을 충족하는 `tools/list`는 스냅샷을 사용할 수 있습니다. 어느 하나가 활성화되면 `tools/call`, Task 및 대화형 이어가기 작업은 기존 경로를 사용합니다. OAuth `client_credentials`, `authorization_code`, 그리고 `inbound_user_jwt` 또는 `user_oauth_token`을 주체로 사용하는 `token-exchange`가 적용 대상입니다. 사용자 토큰에는 위의 별도 캐시 및 장애·폐기 제한이 적용되며 토큰 캐시와 장애 시 규칙은 운영 스냅샷 장애 기간과 별개입니다. Vault 자격 증명 조회에는 네트워크 요청이 필요할 수 있습니다. 조건을 충족하는 루트 `tools/list`와 `tools/call`은 검증되고 매핑된 OIDC 사용자도 동일한 HTTP 플러그인 정책 스냅샷을 사용합니다. Tool 처리 시작 후 스냅샷이 변경되면 해당 요청 ID와 `outcome: unknown`, `retryable: false`를 포함하는 MCP 오류를 반환하므로 자동 재전송하지 마세요. 다른 Direct Proxy HTTP 경로는 여전히 데이터베이스를 동기적으로 읽을 수 있습니다. 대상 사용자 위임 API Token에는 MCP 권한 설정이 적용됩니다. OIDC 최초 계정 생성과 초대 처리는 기존 데이터베이스 경로를 사용합니다.

루트 `/mcp`의 Direct Proxy `input_required` 기능은 **기본적으로 비활성화**되어 있습니다. 영구 JDBC 스토리지와 `CLEVER_ENCRYPTION_KEY`를 설정한 후 `CLEVER_DIRECT_PROXY_ENABLED=true` 및 `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true`를 명시적으로 활성화해야 합니다. 비동기 Tasks 설정은 별개입니다. 업스트림 연속 상태는 암호화되며 클라이언트에는 만료 시간이 2분인 일회용 로컬 핸들만 전달됩니다. 핸들은 원래 Tool 인수, 인증 주체, Gateway 버전 및 요청 메서드에 연결되고 매 라운드 새로 발급됩니다. 이미 소비한 핸들이 업스트림 실패 또는 OAuth 401을 만나면 **자동 재시도하지 않습니다**. Tool 상호작용을 처음부터 다시 시작하세요. 업스트림에 비어 있지 않은 `requestState`와 `inputRequests`가 모두 없으면 거부합니다. Virtual Server 및 AppBridge 경로는 지원하지 않습니다.

## 관리 콘솔 및 로그인

서비스 HTTP(S) 주소의 `/console/`로 접속합니다. **웹 UI는 중국어 간체 및 영어만** 지원하며 한국어는 문서로 제공합니다. 브라우저 `localStorage`를 사용할 수 있으면 대화형 로그인 세션 JWT를 저장하여 새로고침 후에도 로그인을 유지합니다. 붙여 넣은 API 및 Workload 자격 증명은 페이지 메모리에만 둡니다. RBAC 및 팀 가시성은 서버가 강제 적용합니다.

```text
https://your-clever-host.example/console/
```

<a id="llm-start"></a>

## LLM 게이트웨이 설정

AISIX OSS에서 이전하기 전에 공급자별 [LLM 동작 비교표](../../llm-aisix-matrix/README.md)와 [후속 변경 사항](../../llm-aisix-matrix/evidence.md)을 확인하세요. 각 게이트웨이 복제본은 분당 요청 수와 동시 요청 수를 개별적으로 제한합니다. 데이터베이스 집계 모드에서는 분당 및 일일 토큰 예약 한도를 공유할 수 있습니다.

1. 이 예제에서는 게이트웨이 하나를 시작합니다. 플랫폼 관리자로 `/console/`에 로그인하고 **LLM gateway → Platform catalog**를 엽니다.
2. **Providers**에서 업스트림 URL과 자격 증명을 등록합니다. **Model aliases**에서 `support-chat` 별칭을 생성하고 공급자와 업스트림 모델 ID를 지정합니다. 팀별 접근이 필요하면 **Manage team access**에서 모델을 부여합니다. 저장된 키가 있는 상태에서 업스트림 URL을 바꾸려면 키를 교체하거나 지워야 합니다.
3. **Platform catalog → Caller tokens**에서 호출자 토큰을 만들고 `support-chat`을 허용합니다. 한 번만 표시되는 토큰은 비밀 관리 도구에 저장합니다. 모델 목록이 비어 있으면 호출할 수 있는 모델이 없습니다. 교체할 때는 새 토큰을 발급하고 클라이언트를 전환한 다음 기존 토큰을 취소합니다. **Granted models**에서 모델 접근 권한을 수정하거나 같은 토큰을 일시 정지하고 다시 활성화할 수 있습니다. 재활성화 후 기존 토큰 값을 사용하며, 사용량과 할당량은 같은 호출자 ID로 관리됩니다.
4. **Quotas**에서 모델을 선택하거나 호출자 토큰 ID를 입력한 후 RPM, 동시 실행 수, TPM, UTC 일일 토큰 한도를 양의 정수로 지정합니다. 빈 값은 한도를 해제합니다. **Usage**에서 모델과 호출자로 조회합니다. 플랫폼 카탈로그에는 전역 `llm.manage`가 필요합니다. 팀 읽기에는 `llm.read`, 변경에는 `llm.manage`, 토큰 관리에는 권한 있는 관리 세션이 필요합니다.

OpenAI Python SDK를 설치하고 `CLEVER_BASE_URL`에 게이트웨이 기본 주소, `CLEVER_CALLER_TOKEN`에 호출자 토큰을 설정합니다.

이 예제는 `support-chat`에 Chat 요청을 두 번 보냅니다. 첫 번째 요청의 `x-clever-request-id`를 출력한 다음 스트리밍 요청을 별도로 보냅니다.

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

## MCP 백엔드 등록

인증한 뒤 콘솔 또는 관리 API에서 연결 가능한 MCP 백엔드를 등록합니다. 백엔드에 따라 별도의 OAuth 승인이 필요합니다. 검색과 접근에는 RBAC, 가시성, OAuth 및 아웃바운드 네트워크 정책이 적용됩니다.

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

## 에이전트, 가상 서버 및 API 토큰

콘솔에서 A2A 에이전트를 등록하고 인증을 설정하여 호출할 수 있습니다. MCP 가상 서비스를 만들 때 MCP 서비스와 해당 Tool, Resource, Prompt 또는 로컬 항목, A2A 및 gRPC를 선택할 수 있습니다. 기존 연결은 호출자에게 보이는 항목만 표시됩니다. Tool/Resource/Prompt, A2A 및 gRPC 연결의 단일 추가·삭제에는 `is_admin=true`인 제한되지 않은 로컬 세션과 표준 JDBC 저장소 팩토리의 트랜잭션 도메인을 공유하는 ID·세션·서버·대상 저장소 및 트랜잭션 outbox가 필요합니다. 비활성 또는 삭제된 대상은 변경할 수 없습니다. 숨겨진 연결이 있으면 기본 정보 수정도 서버에서 거부될 수 있습니다. 작업은 서버 권한과 활성화된 저장소에 따릅니다.

로컬 및 업스트림 카탈로그는 별도의 고유 인덱스를 사용하므로 두 테이블에 같은 ID를 동시에 삽입하는 것을 막지 못합니다. 행 잠금은 기존 대상 행에만 적용됩니다.

로컬 대화형 세션에서 비밀번호를 변경하면 모든 세션이 취소됩니다. 배포에서 이메일 복구를 활성화했다면 로그인 화면에서 재설정을 요청할 수 있습니다. 재설정 URL 기준을 `CLEVER_PASSWORD_RESET_URL_BASE=https://<host>/console`로 설정하고 SMTP를 구성하세요. 응답은 계정 존재 여부를 공개하지 않습니다.

콘솔은 gRPC 등록과 리플렉션(단항 메서드만 MCP Tool로 투영), 로컬 Tools/Resources/Prompts, 플러그인 모드와 팀 바인딩, 활성화된 로컬 YAML MCP 카탈로그도 지원합니다. 가져오기 미리보기는 상태를 잠그지 않으며 적용이 일부만 성공할 수 있습니다. 내보내기에는 민감한 구성과 암호화된 비밀이 포함될 수 있습니다.

A2A 호출, Tool 실행 또는 실제 OpenAPI 가져오기가 중단되거나 응답을 확인할 수 없으면 작업이 이미 실행되었거나 나중에 완료될 수 있습니다. 다시 시도하기 전에 대상 시스템이나 가져오기 결과를 확인하고 화면의 경고에 따라 확인하세요. OpenAPI 가져오기는 확인 처리 전에 Tool 목록을 성공적으로 새로 고쳐야 하며 미리보기는 데이터를 쓰지 않습니다. 콘솔은 현재 탭의 `sessionStorage`에 불리언 표시만 저장하고 요청 내용이나 자격 증명은 저장하지 않습니다. 저장소를 사용할 수 없으면 해당 호출, 실행 또는 실제 가져오기가 차단됩니다. 탭 간 조정이나 백엔드 멱등성은 보장되지 않습니다.

콘솔에서 Gateway, A2A Agent 또는 가상 서버를 삭제할 때 화면에 표시된 버전을 전송합니다. 버전이 오래되면 HTTP 409가 반환되므로 새로 고친 후 다시 확인하세요. 이 버전 보호는 표준 JDBC 팩토리 트랜잭션 도메인에서만 사용할 수 있습니다. 지원하지 않는 사용자 정의 저장소는 HTTP 503을 반환하며 콘솔에서 해당 삭제를 수행할 수 없습니다. 버전을 전달하지 않는 기존 API 호출은 계속 호환됩니다. 직접 A2A 호출의 JSON-RPC 요청 ID는 서버가 생성하므로 콘솔은 응답 ID의 일치 여부를 검증할 수 없습니다. 응답 표시가 상관관계 검증을 뜻하지는 않습니다.

A2A 요청의 숫자는 값의 정밀도를 유지하지만 지수 표기나 끝자리 0의 원래 표기는 보장하지 않습니다. 콘솔은 업스트림 응답 텍스트를 다시 직렬화하지 않고 표시합니다.

기존 버전 전용 사전 조건은 삭제된 레코드와 같은 ID 및 버전으로 다시 생성된 레코드를 구별하지 못하며, 가상 서버 관리 라우트에서 재현되었습니다. 콘솔은 이제 전용 안전 삭제 경로에 레코드의 incarnation과 버전을 함께 전송합니다. 식별자가 없거나 저장소가 이를 보장하지 못하거나 복제본이 새 경로를 지원하지 않으면 삭제할 수 없으며 기존 경로로 대체하지 않습니다. 기존 클라이언트와 이전 복제본은 기존 동작을 유지하므로 이것만으로 혼합 버전 쓰기의 안전성을 보장하지 않습니다. Gateway 및 A2A 가져오기에서도 같은 상황이 가능하지만 실행 검증하지 않았습니다.

구성 가져오기의 미리보기와 실행은 서로 다른 ID를 사용하므로 미리보기 ID로 응답이 유실된 실행을 확인할 수 없습니다. 실행이 `running`을 반환하면 실행 ID를 복사해 상태를 조회하세요. 동일한 ID와 `dry_run=false`인 검증된 최종 상태만 차단을 해제합니다. 새로고침하면 실행 ID는 사라지고 현재 탭의 세션 저장소에 불리언 경고만 남습니다. 표시를 안전하게 저장할 수 없으면 실행이 비활성화됩니다. 중단되거나 결과를 모르면 실제 구성을 별도로 확인하고 원래 요청이 나중에 완료될 수 있음을 이해한 뒤 다시 미리보기하고 재시도하세요. 저장소가 사용 가능하면 같은 탭의 새로고침 후에도 경고가 남지만, 다른 탭이나 종료된 세션에는 적용되지 않으며 서버 측 멱등성도 보장하지 않습니다.

콘솔에서 워크로드 ID와 범위가 제한된 자격 증명을 관리할 수 있습니다. 기존 자격 증명은 워크로드의 현재 권한과 범위를 사용하므로 범위를 확대하면 기존 자격 증명의 권한도 확대됩니다. 발급된 자격 증명은 한 번만 표시됩니다. 발급 결과가 불명확하면 다시 시도하기 전에 목록을 확인하세요. 버전 확인 발급은 관리 라우트와 자격 증명 서비스가 동일한 워크로드 저장소를 사용하고 표준 JDBC 저장소 팩터리가 만든 신뢰된 트랜잭션 도메인을 공유해야 합니다. 저장소가 지원되지 않거나 일치하지 않으면 HTTP 503을 반환합니다. 예상 버전을 지정하지 않은 기존 발급 API의 동작은 변경되지 않습니다. 개요는 상태와 권한이 있는 지표를 따로 수집하며 시스템 로그나 종속성 준비 상태를 보장하지 않습니다.

gRPC 관리의 `timeout_ms`와 `max_message_bytes`는 허용 범위의 정수여야 하며 소수는 거부됩니다. 생성 시 생략 또는 null은 기본값을 사용합니다. 수정 시 생략하면 기존 값을 유지하고 명시적 null은 거부합니다. gRPC 수정 시 `version`을 제공하면 부호 있는 64비트 정수로 표현 가능한 음이 아닌 JSON 정수여야 합니다. 생략 시 기존 동작을 유지합니다.

**Roots**는 프로세스 메모리에만 있으며 재시작 시 지워지고 복제본 간 공유되지 않습니다. 버전 조건이 없으므로 변경이나 삭제 전에 현재 값을 확인하세요.

**API 토큰** 관리에는 대화형 관리 세션이 필요합니다. 권한과 선택적인 팀 ID를 입력하며 팀 목록이 비어 있으면 공개 범위입니다. 새 토큰은 한 번만 표시되고 페이지 메모리에만 보관되므로 닫기 전에 복사하세요. 필요 없는 토큰은 목록에서 취소할 수 있습니다.

권한 옆의 물음표에서 권한 이름 설명과 예제를 확인할 수 있습니다. 토큰 권한은 선택한 범위에서 본인이 가진 권한을 초과할 수 없습니다. 유효기간은 양의 정수를 입력하고 분, 시간, 일 또는 년(1년은 365일)을 선택합니다. 고정된 일수 제한은 없지만 정확히 표현할 수 없거나 서버 시간 범위를 벗어나는 값은 거부됩니다.

## 사용자 및 팀 관리

`/console/`에서 **Identity & Teams**를 선택합니다. **사용자** 탭의 `GET /users`는 플랫폼 관리자에게만 허용됩니다. 사용자 생성은 `POST /users`를 사용하며 서버의 비밀번호 정책을 따릅니다. 새 사용자에게는 **플랫폼 관리자 권한이 자동으로 부여되지 않습니다**. 비밀번호는 브라우저 저장소에 기록하지 않으며 제출 성공과 실패 시 모두 입력 양식에서 제거합니다.

**팀** 탭의 `GET /teams`는 서버가 현재 사용자에게 허용한 팀만 반환합니다. 팀을 만들려면 `POST /teams`와 `teams.create` 권한이 필요하며 권한이 없으면 HTTP 403을 반환합니다. UI는 인가를 우회하지 않습니다. **View members**에서 보이는 팀의 `GET /teams/{id}/members`를 조회합니다. 서버가 `can_manage_members=true`를 반환하는 경우에만 추가/삭제 UI가 표시되며, `POST /teams/{id}/members`와 `DELETE /teams/{id}/members/{user}` 요청에는 해당 팀의 `teams.manage_members` 인가가 다시 적용됩니다. UI에서 지정할 수 있는 역할은 `viewer`, `developer`뿐이며 관리자 권한은 부여할 수 없습니다.

팀 구성원 추가 API는 이번 요청에서 영향을 받은 사용자만 반환합니다. 추가/삭제 요청의 식별자가 다른 사용자의 이름이나 이메일과 충돌하면 불변 사용자 ID를 우선하여 잘못된 계정 변경을 방지합니다. 팀 목록/상세/구성원/외부 대기 구성원 조회는 해당 팀의 `teams.read` 권한까지 확인합니다. 단순한 팀 소속이나 다른 팀의 읽기 권한으로는 조회할 수 없습니다.

**OIDC 외부 대기 구성원:** 팀 구성원 화면에서 **Pending external OIDC members**를 펼치면 `GET /teams/{id}/external-members` 목록이 표시됩니다. `teams.manage_members` 권한이 있을 때만 `POST /teams/{id}/external-members`로 추가하거나 `DELETE /teams/{id}/external-members/{pending}`로 삭제할 수 있습니다. 각 규칙은 신뢰하는 HTTPS issuer와 정확한 대소문자를 보존하는 `sub` 또는 IdP가 `email_verified=true`로 표시한 이메일 중 하나만 연결합니다. 이메일만으로 기존 로컬 사용자를 자동 연결하지 않으며 UI 역할은 `viewer`, `developer`로 제한합니다.

**원자적 팀 역할 교체:** 구성원 목록의 **Change role**은 일반 `viewer`, `developer` 역할만 대상으로 합니다. `PUT /teams/{id}/members/{user}/role` 요청에는 `expected_role`과 `role`이 모두 필요합니다. 역할을 추가만 하는 기존 `POST /teams/{id}/members`와 달리, 동일한 트랜잭션에서 구성원을 잠그고 현재 역할을 확인한 뒤 기존 일반 팀 역할을 제거하고 하나의 새 역할만 지정합니다. 경쟁 상태에서 오래된 예상 역할은 HTTP 409로 거부됩니다. `team_admin`, 다른 팀 및 전역 역할은 변경하지 않습니다. 폐기된 권한은 이후 Session/API Token 요청에서 다시 평가하며 위임 토큰을 재발급해야 할 수 있습니다.

**오래된 역할과 권한 회수:** 역할 변경에서 HTTP 409가 발생하면 오래된 편집 창을 닫고 팀 및 구성원 목록을 다시 읽은 후 재검토하도록 안내합니다. HTTP 403이 발생하면 현재 열린 팀의 구성원 변경 기능을 즉시 비활성화합니다. 팀이 더 이상 보이지 않으면 대화 상자를 닫습니다. **관리자 이관 및 호환성:** `DELETE /teams/{id}/members/{user}`는 마지막 `team_admin` 또는 마지막으로 활성화된 `team_admin`을 제거하려 할 때 **HTTP 409**를 반환합니다. 비활성 예비 관리자는 운영 가능한 관리자 보장에 포함되지 않습니다. 공개 HTTP API의 의도적인 보안 강화이므로 마지막 관리자 제거에 의존하던 클라이언트는 먼저 역할을 이관해야 합니다. `POST /teams/{id}/admin-transfer`의 JSON 본문에는 `from_user_id`, `to_user_id`를 지정하며 후임자는 기존 팀 구성원이어야 합니다. 떠나는 관리자의 대화형 세션 또는 대화형 플랫폼 관리자만 이관할 수 있으며 API Token은 거부됩니다. 트랜잭션은 팀과 양쪽 구성원 행을 잠그고 후임자에게 `team_admin`을 부여한 후 기존 관리자의 권한을 제거합니다. 기존 일반 역할은 보존하고 일반 역할이 없으면 `viewer`를 부여합니다. 충돌, 비활성 후임자 또는 이미 관리자인 후임자는 HTTP 409를 반환합니다. 기존 Java `IdentityStore.removeTeamMember()`는 내부 호환성을 위해 변경하지 않았습니다.

**GA 보안 변경 — 관리자 역할 부여:** 일반 `POST /teams/{id}/members`, `POST /teams`의 초기 구성원 목록, `POST /teams/{id}/external-members`의 OIDC 대기 구성원은 `viewer` 또는 `developer`만 허용합니다.`team_admin` 또는 기존 별칭 `owner`는 관리자 세션이나 고권한 API Token으로 요청해도 **HTTP 403**으로 거부됩니다. 일괄 요청은 데이터 수정 전에 전체 거부됩니다. 새 팀의 생성자는 기존 `teams.create` 규약에 따라 해당 팀의 초기 `team_admin`이 됩니다. 기존 로컬 사용자를 관리자 역할로 승격하려면 **대화형 플랫폼 관리자**가 별도로 감사되는 `POST /users/{id}/roles`를 사용해야 합니다. API Token을 통한 `platform_admin`/`team_admin` 부여, `is_admin=true` 또는 관리자 `role_assignments`를 포함한 사용자 생성은 불가합니다. 일반 사용자와 일반 역할 자동화는 계속 지원됩니다. **마이그레이션:** 이전 버전에서 저장된 OIDC 대기 `team_admin` 레코드는 기존 매핑 사용자라도 로그인 과정에서 계정 생성이나 권한 적용 전에 차단됩니다.`teams.manage_members` 권한자가 기존 레코드를 삭제하고 일반 역할로 다시 등록한 뒤, 대화형 플랫폼 관리자가 승격을 승인해야 합니다. Java 저장소의 내부 시드 API는 호환성을 위해 유지됩니다.

**비활성 관리자 복구:** 활성 관리자가 남아 있으면 비활성 예비 관리자를 삭제할 수 있습니다. 비활성 관리자만 남은 팀은 대화형 플랫폼 관리자가 기존 활성 구성원에게 역할을 이관하여 복구할 수 있습니다. 위 HTTP 보호는 직접 SQL 상태 변경이나 기존 Java 내부 삭제 메서드를 제약하지 않습니다.

### ID 및 API 토큰 보안

ID/API 토큰 관리 응답에는 인증 실패를 포함하여 `Cache-Control: no-store`, `Pragma: no-cache`가 적용됩니다. 이 관리 API에서는 사용자가 위임한 API 토큰에 대해 **요청마다** JDBC의 계정 활성 상태, 팀 소속, 역할 권한을 다시 검증합니다. 팀에서 제거하거나 권한을 회수하거나 계정을 비활성화하면 과거 JWT는 만료 전이라도 해당 권한으로 사용할 수 없습니다. 운영자는 영향받은 토큰을 명시적으로 폐기하고 재발급해야 합니다. bootstrap 주체로 발급된 기존 토큰은 bootstrap 관리 자격 증명이 계속 설정된 경우에만 유효합니다. `is_active`는 토큰 카탈로그의 만료/폐기 상태일 뿐 현재 권한을 보장하지 않습니다.

### 대화형 세션 관리

콘솔의 **My Sessions**는 `GET /auth/sessions`를 통해 현재 사용자의 활성 세션만 조회합니다. API는 **대화형 세션 JWT만** 허용하며 API Token 또는 bootstrap 자격 증명은 허용하지 않습니다. 최대 100개를 반환하고 시간 필드는 Unix **초** 단위입니다. `count`는 반환된 레코드 수이며 모든 세션의 총수가 아닙니다. `DELETE /auth/sessions/{sessionId}`로 본인 세션 하나를 폐기하거나 `POST /auth/logout-all`로 본인의 모든 세션을 폐기합니다. 현재 세션을 폐기하거나 모든 세션에서 로그아웃하면 메모리의 자격 증명과 해당 저장 세션 JWT를 즉시 지웁니다. 세션 ID는 마스킹되며 원본 JWT와 전체 JTI는 표시되지 않습니다.

**팀 검색:** `GET /teams?search_query=engineering`은 현재 호출자가 볼 수 있는 팀만 대상으로 이름 또는 설명에서 대소문자를 구분하지 않고 부분 문자열을 검색합니다(최대 500자). 검색어가 없거나 공백이면 기존 전체 목록을 반환하고, 중복 매개변수·제어 문자·초과 길이는 HTTP 400으로 거부합니다. 검색을 통해 권한이 없는 팀이 노출되지 않습니다. 상위 서비스의 `slug`, 커서 및 `skip`/`limit` 페이지네이션은 아직 지원하지 않으므로 ContextForge 팀 검색과는 **부분 호환** 상태입니다.

사용자 목록에서 로컬 대화형 세션으로 일반 전역 `platform_viewer` 역할을 추가할 수 있습니다. 기존 역할을 대체하지 않으며 현재 API는 전역 역할 조회나 취소를 제공하지 않습니다. 최종 권한 검사는 서버에서 수행합니다.

## 감사 로그

`/console/`에 로그인한 뒤 **감사 로그** 탭을 엽니다. 이 화면은 읽기 전용이며 서버의 `audit.read` 권한이 필요합니다. 로그인했더라도 권한이 없으면 HTTP 403이 반환됩니다. 사용자 ID, 작업 종류, 성공/실패로 필터링할 수 있습니다. 페이지당 20건은 `/audit?limit=21&offset=0`으로 조회합니다. API의 `count`는 **이번 응답의 항목 수**이며 전체 레코드 수가 아닙니다. 인증 정보를 변경하거나 지우면 기존 목록을 제거하고 진행 중인 요청을 취소합니다. 이 화면에서 현재 필터로 감사 기록을 내보낼 수 있으며 서버가 별도의 `audit.export` 권한을 확인합니다. 페이지당 최대 250건을 별도의 JSON 파일로 다운로드합니다. 다음 페이지가 있으면 각 페이지를 순서대로 다운로드하여 저장하고, 필요하면 현재 페이지를 다시 다운로드할 수 있습니다. 필터나 사용자 자격 증명을 변경하면 이어받기 상태가 지워집니다. 파일에는 서버가 반환한 레코드 지문이 유지되며 민감한 정보가 포함될 수 있습니다. 다운로드는 보관 확인을 의미하지 않습니다. 내보내기 시간 상한은 데이터베이스 트랜잭션 스냅샷이 아니므로 동시 쓰기나 보존 정책에 따른 정리가 완전성에 영향을 줄 수 있습니다.

**JVM RC 비정상 종료 복구 검증:** GA 후보는 데이터가 채워진 MySQL에서 동일한 JVM 배포 파일을 실행하여 Gateway/Tool 영속성과 익명 관리 요청의 HTTP 401을 확인합니다. 확인된 JVM에 `SIGKILL`을 전달하고 동일한 배포 파일을 다시 실행하여 상태와 인가를 재검증합니다. 이 절차는 독립 JVM RC와 이중 배포 RC의 Native 빌드 전에만 실행되며 일상 CI에는 추가되지 않습니다. 버전 간 DB 스키마 다운그레이드 또는 롤백 검증을 대신하지 않습니다.

**레거시 코어 마이그레이션 이력 호환성:** 실제 PostgreSQL/MySQL과 H2 테스트에서 기존 `clever_schema_version`(1–8) 이력을 모듈별 이력으로 안전하게 연결하면서 Gateway/Resource 데이터를 보존하는지 확인합니다. 테스트는 현재 물리 스키마를 사용하므로 **이전 Clever 실행 파일 또는 실제 이전 DB 스키마 업그레이드의 증거가 아닙니다**. 이를 입증하려면 고정된 이전 릴리스와 해당 버전의 DB 백업을 사용한 별도 검증이 필요합니다.

**데이터베이스 다운그레이드 보호:** 시작할 때 현재 로드된 마이그레이션 모듈과 레거시 코어 이력을 검사합니다. 기존 데이터베이스에 이 Clever 바이너리가 인식하지 못하는 마이그레이션 버전이 있으면 추가 DDL 전에 시작을 거부하여 오래된 바이너리가 새 스키마를 잘못 수정하지 못하게 합니다. DB에 이전 마이그레이션 기록이 있지만 현재 배포판에 해당 모듈이 **로드되지 않은 경우에도** 시작을 거부합니다. 해당 모듈을 복원하거나 테스트된 데이터/스키마 해제 절차를 적용해야 하며, 마이그레이션 기록을 직접 삭제해 우회해서는 안 됩니다. 자동 롤백이나 백업 복원을 제공하는 기능이 아니므로 실제 롤백에는 검증된 백업과 버전별 복원 절차가 필요합니다.

**RC MySQL 논리 백업 복원 검증:** JVM 비정상 종료 복구 이후 데이터가 채워진 테스트 MySQL 스키마를 일시 백업하고 **별도의 임시 스키마**로 복원합니다. 동일한 JVM 후보를 한 번만 실행해 Gateway/Tool 영속성과 익명 관리 요청 HTTP 401을 다시 확인합니다. 기밀 정보가 포함될 수 있는 SQL 덤프는 CI Runner 임시 디렉터리에서만 사용하며 배포 아티팩트로 업로드하지 않습니다. 이 검증은 **동일 버전 MySQL 논리 백업 복원**에 한정되며 버전 간 업그레이드/롤백 또는 PostgreSQL 복원 검증을 의미하지 않습니다.

**첫 GA의 업그레이드 범위:** 이전 프리릴리스는 변경 이력을 확인하는 데 사용할 수 있습니다. 버전 간 업그레이드를 지원하려면 공개된 기준 릴리스와 대표적인 원본 스키마가 필요합니다.

## 운영 명령

systemd/Docker에서는 포그라운드 `run`을 권장합니다. 수동 백그라운드 관리에는 `start`, `status`, `stop`, `restart`를 사용합니다. 서비스 중지 시 `status`는 종료 코드 3을 반환할 수 있습니다. 오류는 `logs/clever.log`에서 확인하세요. 실행 스크립트는 PID 재사용에 따른 잘못된 종료를 방지합니다.

```bash
./bin/clever run
./bin/clever start
./bin/clever status
./bin/clever stop
./bin/clever restart
```

## MCP 프로토콜

다운스트림 데이터 플레인은 **MCP `2026-07-28`만** 지원합니다. 이전 초기화 핸드셰이크와 레거시 세션 ID는 지원하지 않으므로 클라이언트 버전을 맞춰야 합니다.

## 보안 및 운영 체크리스트

- 운영 환경에서는 TLS와 인증을 사용하고 토큰을 코드 저장소에 커밋하지 마세요.
- 기본 TCP 포트는 6011이며 HTTP/3 UDP 포트는 TCP 포트를 따릅니다. 인증서와 키를 설정하면 TCP TLS가 기본적으로 활성화됩니다. 격리 테스트에서 평문 h1/h2c와 TLS HTTP/3을 같은 포트로 사용하려면 `CLEVER_TCP_TLS_ENABLED=false`로 설정하고 h2c와 HTTP/3을 활성화하세요.
- Linux에서 Clever는 기본적으로 단발 `POLLIN`으로 io_uring을 시작합니다. JVM 옵션 `-Dio.netty.iouring.pollAddMultishotEnabled=true`로 멀티샷 폴링을 활성화할 수 있습니다.
- DB 비밀번호, JWT 서명 키, 암호화 키를 보호하고 `conf/clever.env`는 관리자 전용 비공개 파일로 유지하세요.
- SSRF 보호를 위해 필요한 내부 백엔드 호스트만 허용하세요.
- JVM과 Native는 독립적으로 검증하며 배포 전에 정확한 SHA, 아카이브 해시, 실행 증거를 확인하세요.
- 공개 GA 바이너리 전에 LICENSE, NOTICE, 서드파티 라이선스 고지를 승인받으세요.

## 문제 해결

- `java`를 찾지 못함: Java 25를 설치하고 `JAVA_HOME` 또는 `CLEVER_JAVA`를 설정하세요.
- 401/403: 세션/API 토큰, RBAC 권한, 팀 범위를 확인하고 인증을 끄지 마세요.
- 내부 백엔드 접근 실패: 허용 호스트, 네트워크, TLS 설정을 확인하세요.
- HTTP/3 실패: 인증서, 호스트 이름 검증 및 UDP 포트를 확인하세요.
- 잠금 또는 심볼릭 링크 오류: 실행 상태를 확인하고 실제 디렉터리를 사용하세요. 활성 잠금을 임의로 제거하지 마세요.

## 스냅샷, 플러그인 및 요청 제한 고급 설정

등록된 LLM HTTP 경로와 Realtime/FunASR WebSocket 연결에서는 검증된 JDBC 플러그인 런타임 정책을 호출자 권한 및 라우팅과 같은 백그라운드 트랜잭션 스냅샷에서 읽습니다. 활성 HTTP 훅은 실행하고 비활성 훅은 건너뜁니다. 세대가 바뀌거나 스냅샷을 사용할 수 없으면 훅이나 업스트림 호출을 재실행하지 않고 요청을 거부합니다. 사용자 정의 런타임 저장소는 기존 동작을 유지하며, 활성 LLM 캐시는 요청 중 데이터베이스에 접근할 수 있습니다. 마운트된 통과 경로 후보에도 이 정책이 적용되므로 스냅샷을 사용할 수 없으면 알 수 없는 경로가 503을 반환할 수 있습니다. LLM HTTP 핸들러의 처리 시작 후 정책이 바뀌면 게이트웨이는 결과를 알 수 없는 HTTP 409와 `retryable:false`, `x-should-retry:false`를 반환하며 요청을 재실행하지 않습니다. 아직 전송하지 않은 스트림은 중단합니다. 클라이언트는 결과가 불확실하므로 자동 재시도하면 안 됩니다. FunASR 핸드셰이크가 업그레이드되기 전에 정책 세대가 바뀌면 HTTP 503을 반환합니다.

Tool 또는 A2A 플러그인 바인딩이 있어도 지원되는 MCP 목록 요청, 서버 검색 및 취소 알림은 스냅샷을 사용하며 전역 MCP 훅을 실행합니다. `tools/call`은 데이터베이스 경로로 돌아갈 수 있습니다.

카탈로그 Tool의 팀 바인딩은 백그라운드의 일관된 트랜잭션에서 데이터베이스 규칙대로 최대 256개의 팀/Tool 조합과 일치하는 바인딩 20,000개까지 미리 해석합니다. 상한 이내이고 지원되지 않는 Agent 바인딩이 없으면 스냅샷을 사용할 수 있습니다. Tool 바인딩이 있는 Direct Proxy 동적 호출, 상한 초과 등은 기존 데이터베이스 경로를 사용하며 스냅샷에 없는 대상은 거부합니다.

Agent의 `on_error: fail` 및 `ignore` 바인딩도 같은 트랜잭션에서 최대 256개의 팀/Agent 조합과 일치하는 바인딩 20,000개까지 미리 해석합니다. `on_error: disable`은 실패 후 영구 비활성화가 필요하므로 데이터베이스 경로를 유지합니다.

실험적인 Gateway/Tool 스냅샷 섀도 모드는 기본적으로 꺼져 있으며 MCP 요청의 데이터베이스 조회를 줄이지 않습니다. 설정과 제한 사항은 [설명](../../snapshot-shadow.md)을 참조하세요.

운영 MCP 스냅샷은 섀도 모드와 별개입니다. 전역 비활성화된 플러그인을 다시 활성화한 후에도 스냅샷 요청은 갱신 또는 만료 전까지 비활성 상태를 볼 수 있습니다. 정상 상태의 최대 유효 기간은 기본 5초이며 `CLEVER_SNAPSHOT_MAX_STALENESS_MS`로 조정합니다. 데이터베이스가 새 스냅샷을 제공할 수 없으면 운영 MCP는 마지막으로 성공한 스냅샷을 기본 최대 1시간 사용합니다. 이 시간은 `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS`로 조정할 수 있으며 그동안 권한 취소가 반영되지 않을 수 있습니다. 데이터베이스 프록시와 복제 지연은 별도로 검증해야 합니다.

MCP, LLM, 파일, 작업, 동영상, 거버넌스 및 섀도 스냅샷의 기본 갱신 주기는 5초입니다. `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS`로 변경할 수 있습니다. 스케줄러는 현재 스냅샷이 만료되기 전에 다음 스냅샷을 불러올 시간을 확보합니다.

사용자가 위임한 API Token을 사용하면 프로그램이 사용자가 허용한 범위에서 모델을 호출할 수 있습니다. 예를 들어 팀 스크립트는 팀원이 로그인 상태를 유지하지 않아도 해당 팀원이 발급한 토큰을 사용할 수 있습니다. 팀원이 호출 권한을 잃으면 게이트웨이는 변경 사항을 확인한 시점부터 토큰을 거부합니다.

스냅샷을 사용하면 대상 MCP 요청의 기본값은 `CLEVER_MCP_AUTHORIZATION_MODE=memory`입니다. 각 복제본은 검증된 스냅샷으로 위임된 API Token, 소유자, 팀 멤버십과 역할을 확인합니다. 권한 취소는 각 복제본이 변경 사항을 포함한 스냅샷을 성공적으로 갱신한 후 적용되며 데이터베이스 장애 시 지연될 수 있습니다. 기존의 실시간 검증을 유지하려면 `CLEVER_MCP_AUTHORIZATION_MODE=database`를 설정하세요. `memory`를 명시하면 시작할 때 스냅샷을 지원하고 활성화해야 합니다.

LLM 데이터 플레인에서는 사용자가 위임한 API Token과 이 토큰에 매핑된 OIDC 호출자에게 기본적으로 [스냅샷 권한 확인](../../llm-replica-contract.md#snapshot-authorization-in-memory-mode)을 적용합니다. 관리 API, 직접 A2A 호출, 기존 MCP 경로 및 `database` 모드의 데이터 플레인에서는 요청마다 데이터베이스에서 토큰, 계정 상태, 팀 멤버십 및 역할 권한을 확인합니다. 직접 조회가 필요한데 권한 저장소에 접근할 수 없으면 업스트림으로 보내지 않고 HTTP 503을 반환합니다. 이미 전송한 요청은 취소할 수 없습니다. Bootstrap 주체의 API Token에는 계속 bootstrap 신뢰 앵커 설정이 필요합니다.

로컬 `prompts/get`과 `resources/read`는 로컬 해시가 정규 형식이고 고유하며 인증과 정책이 지원되면 스냅샷을 사용할 수 있습니다. 연합 행이 있으면 모든 연합 해시가 정규 형식이어야 하며, Resource 읽기는 설치된 플러그인이 전역 비활성화되어야 하고 완전히 검증된 대상 해시와 충돌하지 않아야 합니다. 모호하거나 지원되지 않는 요청은 기존 데이터베이스 경로를 사용합니다.

조건을 충족하는 로컬 요청에서 이미 매핑되어 활성화됐고 일치하는 대기 초대가 없는 OIDC 사용자는 인증, 권한, 리소스와 플러그인 정책에 같은 스냅샷을 사용할 수 있습니다. 최초 프로비저닝과 초대 수락은 데이터베이스 경로를 사용합니다. OIDC 서명 키 검색이나 갱신은 ID 공급자에 연결할 수 있습니다.

완전히 검증된 확장 알림은 `Mcp-Method` 헤더가 없거나 확장 헤더를 사용하고, 플러그인이 없거나 전역 비활성화되어 있으며, 인증과 정책이 지원되고 Direct Proxy를 선택하지 않은 경우 인증 스냅샷을 사용할 수 있습니다. 다른 알림은 기존 경로를 유지하며 `notifications/initialized`는 계속 지원하지 않습니다. HTTP 사전/사후 훅이 설치되지 않은 경우 지원되는 알림은 전역 MCP 플러그인이 활성화되어도 검증된 운영 스냅샷을 사용하며 선택한 세대의 MCP 사전 요청 훅을 실행합니다. 전체 플러그인 체인 실행 전후에 세대와 호출자를 확인하며 개별 훅 사이에서는 확인하지 않습니다. 세대 변경 또는 권한 취소가 관찰되면 요청을 거부하고 훅을 다시 실행하지 않습니다.

조건을 충족하는 로컬 Prompt/Resource 읽기는 활성 HTTP, MCP 및 가져오기 훅에 동일한 스냅샷을 사용합니다. 훅 실행 중 세대 변경이 감지되면 훅을 재실행하지 않고 요청을 거부합니다. 플러그인 자체의 외부 접근은 이 보장에 포함되지 않습니다. 검증된 확장 알림에는 별도의 조건이 적용되며 다른 경로에서는 동기 데이터베이스 접근이 남을 수 있습니다.

조건을 충족하는 루트 및 Virtual Server의 카탈로그 Tool `tools/list`, `tools/call`은 검증되고 매핑된 OIDC 사용자를 포함해 호출자와 HTTP 플러그인 정책의 동일한 세대를 사용합니다. Tool 처리 시작 후 세대가 변경되면 해당 요청 ID와 `outcome: unknown`, `retryable: false`가 포함된 MCP 오류를 반환하므로 자동 재전송하지 마세요. 지원하지 않는 정책은 HTTP와 업무 처리 모두 기존 데이터베이스 경로를 사용합니다. OIDC 최초 계정 생성, 초대 처리 및 Task 저장도 기존 데이터베이스 경로를 사용합니다.

운영 MCP 스냅샷을 사용하는 gRPC Tool 목록 조회와 호출은 서비스 등록 정보와 Reflection 결과를 메모리에서 읽습니다. gRPC 관리 API, Tool 미리 보기, 기존 MCP의 gRPC 경로는 요청 시 데이터베이스를 조회합니다. 실행 중인 인스턴스에서 조건을 충족하는 직접 A2A 호출에도 동일한 장애 시 사용 기한이 적용되며, 전송 전에 현재 스냅샷으로 호출자와 Agent를 다시 확인합니다. 스냅샷이 없거나 만료되면 HTTP 503을 반환합니다. 기존 A2A 경로와 프로세스 시작에는 데이터베이스 연결이 필요합니다. [데이터베이스 장애 시 경로별 동작](../../CONFIGURATION.md#database-outage-behavior-by-route)

Gateway 서킷 브레이커 정책은 저장되고 백그라운드에서 갱신됩니다. 상태와 반개방 탐색은 복제본별로 독립적이며 상태 조회와 초기화는 해당 관리 요청을 처리한 복제본에만 적용됩니다. 정책을 설정하지 않으면 요청을 제한하지 않습니다. 정책 변경은 스냅샷 갱신 후 적용되며 스냅샷을 사용할 수 없거나 만료되면 요청을 거부합니다.

선택적인 Tool 서킷 브레이커 플러그인도 이동 시간창과 반개방 탐색을 복제본별로 관리합니다. 복제본을 재시작하면 로컬 상태가 초기화됩니다.

MCP 및 Tool 속도 제한은 설정하지 않으면 비활성화됩니다. 각 복제본은 Bucket4j 토큰 버킷으로 독립적으로 계산하고 재시작 시 초기화하므로 복제본 수가 늘면 전체 허용량도 늘 수 있습니다. Tool 바인딩은 `backend: memory`와 `algorithm: token_bucket`만 지원하며 기존 `fixed_window`와 `sliding_window` 설정은 직접 변경해야 합니다.

MCP의 `requests`는 `window`마다 보충되는 토큰 수이자 버킷 용량입니다. 유휴 상태 후에는 최대 그 수만큼 한꺼번에 허용합니다. 이는 정확한 슬라이딩 윈도나 복제본 간 공유 할당량이 아닙니다.

선택적인 MCP 데이터 평면 감사는 제한된 메모리 큐에서 백그라운드로 저장하며 직접 A2A 감사는 별도로 활성화됩니다. 큐 기본 크기는 10,000건(`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`)이며 가득 차면 새 기록을 버립니다. 쓰기 실패 후 기본적으로 최대 3회 재시도하고(`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`) 간격은 1초(`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`, 밀리초 단위)입니다. 재시도에 같은 기록 ID를 사용하며 횟수를 소진하면 버립니다. 종료 시 제한된 시간 동안 큐 비우기를 시도하지만 충돌이나 강제 종료로 기록이 손실될 수 있습니다. `clever_audit_data_plane_dropped_total` 및 `clever_audit_writes_failed_total`을 모니터링하세요. 무손실은 보장되지 않습니다.

직접 A2A 호출 감사는 MCP 감사 설정과 관계없이 활성화되며 같은 큐를 사용합니다.

## LLM 엔드포인트와 정책

| 엔드포인트 또는 필드 | 지원 범위 |
| --- | --- |
| `GET /v1/models` | 권한이 있고 활성 상태이며 라우팅 가능한 별칭 |
| `POST /v1/chat/completions` | 공개 별칭을 사용한 단일 JSON 또는 SSE 텍스트 응답 |
| `POST /v1/embeddings` | 임베딩 기능을 사용하는 별칭으로 단일 또는 일괄 벡터 반환 |
| `POST /v1/rerank` | Rerank 별칭으로 텍스트 문서의 순위 지정 |
| `POST /v1/audio/speech` | 텍스트 음성 변환 별칭으로 오디오 생성 |
| `POST /v1/images/generations` | 이미지 생성 별칭으로 래스터 이미지 생성 |
| `POST /v1/responses` | JSON과 SSE를 지원하는 상태 비저장 텍스트 및 함수 도구 Responses |
| `messages` | 비어 있지 않은 배열, developer/system/user/assistant 역할과 문자열 본문 |
| `temperature`, `top_p`, `presence_penalty`, `frequency_penalty` | 순서대로 0–2, 0–1, −2–2, −2–2 |
| `max_tokens` 또는 `max_completion_tokens`, `n`, `stop` | 양의 32비트 상한 하나, 후보 하나, 문자열 하나 또는 1–4개 |
| `stream`, `stream_options.include_usage` | 불리언. 최종 사용량은 공급자 보고에 따름 |

단일 공급자에 직접 연결하는 `vendor/*` 같은 별칭을 등록하고 업스트림 모델을 `*`로 지정하면 여러 모델을 사용할 수 있습니다. 호출자에게 와일드카드 별칭을 허용하세요. 정확히 일치하는 별칭이 우선하며 같은 와일드카드에 일치하는 모델은 한도를 공유합니다. [와일드카드 모델 별칭](../../llm-registry.md#wildcard-model-aliases)

라우팅 정책에서 Messages 또는 Responses를 Chat으로 변환할 때 대화 중간 지시를 대상별로 설정할 수 있습니다. **기존 동작**은 현재 동작을 유지하고, **지시 역할 유지**는 system/developer 역할을 유지하며, **사용자 알림**은 권한이 더 낮은 표시된 메시지를 보냅니다. 대체 대상에는 해당 대상의 설정이 적용됩니다. [자세히](../../llm-registry.md#mid-conversation-instructions-on-translated-chat-targets)

호출자에게 `decisions` 별칭을 사용할 권한을 부여하면 텍스트를 분류하거나 점수를 매길 수 있습니다. `openai`, `typesafe`, `openrouter`를 선택할 수 있으며 Microsoft Foundry에는 `azure-openai`를 사용합니다. `POST /v1/decisions`에는 질문 배열을, `POST /v1/systemone`에는 이름을 붙인 질문을 보냅니다. [결정 모델](../../llm-registry.md#decision-models)

Foundry Cohere용 `azure-cohere` 어댑터는 한 번에 최대 96개의 텍스트를 받습니다. `encoding_format`에 `float` 또는 `base64`를 지정하면 공급자가 해당 형식으로 반환합니다. 선택 사항인 `embedding_types` 배열에는 같은 값 하나만 넣습니다. Vertex SDK는 Clever 토큰과 `gemini_generate` 별칭으로 `v1beta1` Google 게시자 경로를 사용할 수 있습니다. 프로젝트와 위치는 등록된 Vertex Gemini 공급자와 일치해야 합니다.

OpenAI 호환 공급자에 파일 별칭을 만들고 호출자에게 권한을 부여합니다. 업로드할 때 `X-Clever-Model`로 별칭을 지정하고 반환된 파일 ID로 메타데이터 조회, 다운로드 또는 삭제를 수행합니다. [파일 API](../../llm-registry.md#files)

동일한 공급자의 배치 또는 미세 조정 별칭과 파일 별칭을 호출자에게 부여합니다. 데이터 세트를 업로드하고 공개 파일 ID로 작업을 만든 다음 작업 ID로 최신 상태를 조회합니다. [비동기 작업](../../llm-registry.md#batch-and-fine-tuning-jobs) 프로덕션 스냅샷을 사용하면 파일 연결과 삭제가 비동기로 저장됩니다. 업로드된 파일은 데이터베이스에서 연결이 확인된 뒤 읽거나 작업 입력으로 사용할 수 있으며, 다른 노드에는 스냅샷 갱신 후 반영됩니다. 쓰기 큐가 가득 차면 업스트림 전송 전에 변경을 거부하며 비정상 종료 시 미저장 연결이 유실될 수 있습니다. 배치 및 미세 조정 작업의 연결, 상태와 이벤트 커서도 비동기로 저장됩니다. 새 작업은 데이터베이스에서 연결이 확인된 뒤 조회할 수 있습니다. 저장 대기 중인 상태는 노드마다 일시적으로 다를 수 있으며 최종적으로 데이터베이스에 먼저 저장된 종료 상태가 적용됩니다. 생성된 파일은 저장 및 스냅샷 갱신 후 읽을 수 있습니다. 공급자 작업 ID가 중복되면 미확인 핸들이 무효화됩니다. 관련 팀이나 리소스가 삭제되어 데이터베이스 제약 조건으로 거부된 연결은 무효화되며 이후 쓰기를 막지 않습니다.

허용된 Zhipu AI 동영상 생성 별칭으로 텍스트를 제출하고 작업 상태를 조회한 뒤 MP4를 내려받습니다. Gemini GenerateContent 별칭은 Gemini SDK의 텍스트 생성 및 지원되는 함수 호출을 처리합니다. [동영상 작업](../../llm-registry.md#asynchronous-video-generation) · [Gemini API](../../llm-registry.md#gemini-generatecontent) 프로덕션 스냅샷을 사용하면 동영상 작업 연결과 상태가 비동기로 저장됩니다. 요청을 보낸 노드는 저장 대기 중인 상태를 읽을 수 있으며 다른 노드에는 저장과 스냅샷 갱신 후 반영됩니다. 쓰기 큐가 가득 차면 업스트림 전송 전에 새 변경을 거부하며, 비정상 종료 시 미저장 연결이 유실될 수 있습니다. 요청 식별자를 검증할 수 없는 제공업체는 데이터베이스에서 연결을 확인한 뒤에만 동영상 작업을 조회하거나 내려받을 수 있습니다. 저장 중 같은 제공업체 작업 ID가 이미 연결된 것으로 확인되면 대기 중인 핸들은 무효화됩니다.

Zhipu의 `PROCESSING`은 제출 시점부터 `in_progress`로 표시됩니다. 기본적으로 게이트웨이가 MP4를 중계하고 서명된 URL을 공개하지 않습니다. 클라이언트가 서명된 URL을 볼 권한이 있는 경우에만 신뢰하는 HTTPS 출처를 `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS`에 추가하세요. 302 리디렉션을 따르기 전에 게이트웨이 인증 정보를 제거하고 클라이언트에서 다운로드 크기를 제한하세요. [다운로드 정책](../../CONFIGURATION.md#video-asset-delivery)

동영상 프롬프트를 검사하려면 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS`에서 로컬 입력 규칙을 `"surface":"video"`에 연결하세요. 강제 모드에서 차단 또는 마스킹 규칙과 일치하면 제출하거나 할당량을 사용하기 전에 422를 반환합니다. 모니터링 모드에서는 원문을 유지합니다. 폴링, 다운로드 및 생성된 미디어는 검사 대상에서 제외됩니다. [동영상 프롬프트 규칙](../../llm-registry.md#video-prompt-rules)

권한이 부여된 Realtime 별칭으로 텍스트 및 오디오 WebSocket 세션을 시작합니다. 관리형 패스스루에서 공급자의 고정 HTTP 메서드와 경로를 호출자에게 허용할 수 있습니다. [Realtime WebSocket](../../llm-registry.md#realtime-websocket) · [관리형 패스스루](../../llm-registry.md#governed-passthrough)

Realtime은 기본적으로 바이너리 메시지를 거부합니다. 콘텐츠 검사가 필요 없는 경우에만 신뢰하는 모델 및 공급자 버전에 대해 [양방향 바이너리 전달을 활성화하세요](../../llm-realtime-traffic.md#realtime-binary-messages).

`passthrough_match`에 경로 접두사, 인바운드 Host 또는 둘 다를 설정하면 허용된 패스스루 작업을 사용자 지정 경로에서 호출할 수 있습니다. [공급자 작업 마운트](../../llm-registry.md#mount-a-provider-operation)

기존 클라이언트 경로를 유지하려면 모든 복제본에서 `CLEVER_LLM_URL_REWRITES`를 설정하고 다시 시작하세요. 수신 Host와 경로가 모두 일치하는 첫 번째 규칙이 기존 추론 엔드포인트 또는 허가된 마운트를 선택합니다. 기본값은 꺼짐입니다. [LLM URL 다시 쓰기](../../llm-registry.md#llm-url-rewrites)

임베딩 모델 별칭을 설정할 때 모델 기능을 **Embeddings**로 지정하고 호출 토큰에 해당 별칭을 부여합니다. SDK에서 `client.embeddings.create(model="search-embedding", input=["문서 1", "문서 2"])`를 호출합니다. 사용량은 토큰, 별칭, 실제 사용한 공급자별로 집계합니다. [Embeddings API](../../llm-registry.md#embeddings)

모델 기능을 **Rerank**로 설정하고 호환되는 `/rerank` 엔드포인트를 제공하는 공급자를 선택한 다음 호출 토큰에 별칭을 부여합니다. 쿼리, 텍스트 문서 목록 및 선택 사항인 `top_n`을 보냅니다. 결과는 원본 문서의 인덱스로 표시됩니다. [Rerank API](../../llm-registry.md#rerank)

Speech 엔드포인트를 제공하는 OpenAI 호환 공급자에서 **텍스트 음성 변환** 기능을 선택하고 호출 토큰에 별칭을 부여합니다. `client.audio.speech.create(model="speaker", voice="alloy", input="안녕하세요")`를 호출해 바이너리 오디오를 생성합니다. SDK는 스트리밍 다운로드도 지원합니다. [Speech API](../../llm-registry.md#speech)

OpenAI 호환 공급자의 모델 별칭에서 **이미지 생성** 기능을 선택하고 호출 토큰에 별칭을 부여합니다. `client.images.generate(model="illustrator", prompt="파란색 자전거")`를 호출하고 `data[0].b64_json`을 디코딩합니다. 요청마다 PNG, JPEG 또는 WebP 이미지 한 장을 버퍼링해 반환합니다. [Image Generation API](../../llm-registry.md#image-generation)

파일을 업로드하려면 호환 별칭에서 **이미지 편집**, **오디오 전사** 또는 **오디오 번역**을 선택하고 호출 토큰에 별칭을 부여합니다. OpenAI SDK의 `client.images.edit`, `client.audio.transcriptions.create`, `client.audio.translations.create`는 multipart 업로드를 지원합니다. **할당량 → 조건부 할당량 정책**에서 호출자, 팀 구성원, 모델, 공급자 조건에 따라 요청 한도와 일시 중지 시간을 구성할 수 있습니다. [Image Editing API](../../llm-image-editing.md) · [Audio Upload API](../../llm-audio-upload.md) · [Conditional Quotas](../../llm-registry.md#conditional-request-quotas)

[스트리밍 음성 인식](../../llm-audio-upload.md)에서 `stream=true`와 `json` 또는 `diarized_json`을 지정하고 `transcript.text.done`까지 SSE 이벤트를 읽습니다. 번역은 전체 결과를 한 번에 반환합니다.

특정 팀 구성원에게만 한도를 적용하려면 **팀 구성원 ID**(`match.member_id`)에 해당 구성원의 사용자 ID를 입력합니다. 해당 구성원 소유로 확인된 로컬 API 토큰을 사용하는 요청에만 정책이 적용됩니다. 비워 두면 구성원으로 필터링하지 않습니다.

[조건부 할당량](../../llm-registry.md#conditional-request-quotas)에서 최대 8개 차원을 조합합니다. `member`, `model`, `tag:region`을 선택하면 각 게이트웨이가 조합별로 집계합니다. 값이 하나라도 없으면 정책을 건너뜁니다. 모든 요청에 적용하려면 팀 규칙을 추가합니다.

검증된 호출자 태그로 그룹을 나누려면 `caller_tag:region`을 입력합니다. 기존 `tag:region`은 계정 태그를 먼저 사용하고 값이 없으면 공급자 태그를 사용합니다. 추가 조건은 AND, OR, 부정을 사용해 최대 3단계, 16개까지 조합할 수 있습니다. 값이 없는 차원은 개별 조건을 부정해도 일치하지 않습니다. 분, 시간, 일 단위에서는 슬라이딩 윈도우를 선택해 고정 구간의 경계를 넘어 집계할 수 있습니다. 각 게이트웨이가 메모리에 따로 보관하며 다시 시작하면 슬라이딩 집계가 초기화됩니다. 기본값은 고정 윈도우입니다.

**Combine multiple limits**를 켜면 요청 수, 토큰 수, 동시 실행 수를 함께 제한할 수 있습니다. 제한하지 않을 항목은 비워 두고 해당 요청을 모두 차단하려면 0을 입력합니다. 예를 들어 분당 20회, 동시 실행 3회로 설정하면 1분 동안 최대 20회를 허용하며 동시에 최대 3회까지 실행합니다. 모든 과금 모드에서 게이트웨이마다 메모리에 따로 집계하며 다시 시작하면 초기화됩니다.

분당 또는 일일 토큰 한도를 설정하면 **Token charge time**의 기본값은 **At admission**입니다. 게이트웨이는 토큰 하나를 예약하고 사용량을 받으면 시작 시점의 집계를 조정합니다. **At completion**을 선택하면 보고된 사용량이나 추정치를 완료 시점의 집계에 더합니다. 사용량을 알 수 없으면 0으로 처리합니다. 동시 요청이 한도를 초과할 수 있습니다. 직접 설정한 할당량과 실제 요금에는 영향을 주지 않습니다.

복합 요청 한도의 **Count requests by** 기본값은 **Each admitted attempt**입니다. 대상에 따라 달라지지 않는 정책에서만 **Once across retries**를 선택하면 동일 호출의 재시도와 장애 조치를 최초 승인과 합쳐 한 번으로 계산합니다. 직접 한도, 대상별 규칙, 동시 실행, 토큰 및 비용은 매번 적용됩니다. 각 패널, 판정 및 검색 후속 호출은 별도로 계산합니다. 활성화하기 전에 모든 복제본을 업그레이드하세요.

**Once per Headroom turn**(`ccr_turn`)을 선택하면 처음 승인된 요청과 동일한 대상 및 계정에서 수행하는 추가 검색을 한 번으로 계산합니다. 재시도와 대상 전환은 각각 계산합니다. 모델 태그로 필터링할 수 있습니다. 공급자와 계정 조건에는 별도 정책을 사용하세요. 각 단계에서 권한, 직접 한도, 토큰, 동시 실행 수와 비용을 확인합니다.

지원되는 별칭의 기능을 **Responses API**로 설정하고 호출 토큰에 별칭을 부여합니다. `client.responses.create(model="respond", input="안녕하세요")`로 호출합니다. 대화를 이어갈 때 이전 메시지와 도구 결과를 다음 요청에 포함합니다. 업스트림이 Chat Completions 또는 Anthropic Messages를 지원하면 Chat 어댑터를 통한 Responses API를 선택합니다. 호출자는 그대로 `/v1/responses`를 사용합니다. 응답을 저장하는 네이티브 업스트림에는 상태 저장 Responses API를 선택합니다. 같은 별칭으로 다음 요청을 보낼 때 반환된 ID를 `previous_response_id`에 전달합니다. [Responses API](../../llm-registry.md#responses-api)

상태를 저장하지 않는 Responses 별칭에서 Chat 브리지를 사용하면 같은 입력에 일치하는 호출이 먼저 나온 경우 `function_call_output`에 JSON 객체를 넣을 수 있습니다. `tool_choice.type=allowed_tools`와 `mode=auto` 또는 `required`를 지정하면 목록에 포함된 활성 함수와 사용자 지정 도구만 업스트림에 전달합니다. 유형, 이름, 네임스페이스가 정확히 일치해야 합니다. 네이티브 호출과 저장된 대화의 연속 요청은 기존 형식을 사용합니다.

Responses는 호환되는 Chat 대상으로 인라인 WAV 또는 MP3 오디오를, 호환되는 OpenAI 대상으로 인라인 PDF를 받습니다. [인라인 오디오 및 PDF](../../llm-registry.md#inline-audio-and-pdfs)

레거시 엔드포인트를 지원하는 OpenAI 호환 공급자의 별칭 기능을 **Text Completions**로 지정하고 호출 토큰에 부여합니다. `client.completions.create(model="text", prompt="한 문장을 써 주세요.")`로 JSON을 받고, `stream=True`를 추가하면 SSE를 사용할 수 있습니다. [레거시 텍스트 완성](../../llm-registry.md#legacy-text-completions)

공급자 프로토콜을 **Anthropic Messages**로 설정하고 Anthropic API 접두사와 키를 입력합니다. Claude의 Chat 별칭을 `client.chat.completions`로 호출합니다. 게이트웨이가 JSON, SSE, 함수 도구 및 사용량을 변환합니다. [Anthropic Messages](../../llm-registry.md#anthropic-messages-provider)

네이티브 Claude 별칭은 모델 별칭 설정에서 Anthropic 프롬프트 캐싱을 켜고 5분 또는 1시간의 유지 시간과 1개 또는 2개의 중단점을 선택할 수 있습니다. 사용량 보고서에 캐시 읽기와 쓰기가 별도로 표시됩니다. [Anthropic 프롬프트 캐싱](../../llm-registry.md#anthropic-prompt-caching)

Azure OpenAI를 사용하려면 공급자 프로토콜로 **Azure OpenAI**를 선택하고 리소스 주소를 입력합니다. 업스트림 모델 ID에는 Azure 배포 이름을 지정합니다. API 키 또는 Entra 서비스 주체 자격 증명을 사용할 수 있습니다. [Azure 설정 및 API 버전](../../llm-registry.md#azure-openai-provider)

Azure의 무상태 네이티브 Responses는 Chat에서 날짜 기반 API 버전을 사용하더라도 `/openai/v1/responses`로 요청하며 `model`에 배포 이름을 지정합니다. `responses`를 선택하거나 `responses_auto`의 Azure 대상을 `native`로 설정하세요. Azure 자동 모드는 기본적으로 Chat 브리지를 사용합니다. Azure 네이티브 경로에서는 저장된 응답으로 대화를 이어갈 수 없습니다.

**AWS Bedrock**에는 리전별 Runtime 주소와 SigV4 자격 증명 JSON을 입력합니다. **Google Vertex AI**에는 프로젝트와 위치가 포함된 주소 및 서비스 계정 키를 입력합니다. 두 프로토콜 모두 Chat과 지정된 텍스트 임베딩 모델을 지원합니다. [Bedrock 설정](../../llm-registry.md#aws-bedrock-provider) · [Vertex AI 설정](../../llm-registry.md#google-vertex-ai-provider)

Anthropic SDK는 Clever 호출 토큰을 API 키로 사용하고 허용된 Chat 별칭으로 `/v1/messages`를 호출할 수 있습니다. Anthropic 또는 요청한 필드를 지원하는 OpenAI 호환 Chat 공급자를 대상으로 사용할 수 있습니다. SSE는 `message_stop`으로 종료됩니다. `/v1/messages/count_tokens`는 네이티브 Anthropic 또는 토큰 계산을 지원하는 Vertex AI 또는 Bedrock Runtime Claude 대상을 사용할 수 있습니다. 요청 빈도와 동시 요청 제한이 적용되며 추정값은 추론 사용량에 포함되지 않습니다. [Anthropic 클라이언트 설정](../../llm-registry.md#anthropic-messages-clients)

호출자, 모델 및 공급자의 한도를 모두 통과해야 합니다. RPM/TPM은 UTC 분 단위로, 일일 한도는 UTC 자정에 초기화됩니다. 토큰 단위로 측정하는 요청은 승인 시 토큰 하나를 예약하고 최초 시간대에 실제 사용량을 한 번 반영합니다. 처리 중인 요청은 한도를 넘길 수 있습니다. 공급자가 사용량을 보고하지 않으면 대상 Chat 텍스트 및 도구 호출에 기본적으로 추정치를 적용합니다. 사용량 보고서에 추정치가 따로 표시됩니다. 캐시 입력은 입력 합계에 포함되며 알 수 없는 값은 0과 구분합니다. 완료, 연결 해제 또는 시간 초과 시 동시 실행 슬롯을 반환합니다. 복제본 장애 시 업스트림 요청 제한 시간에 1초를 더한 뒤 임대가 만료됩니다.

모든 정산 모드에서 기본적으로 추정치를 토큰 한도에 반영합니다. `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=true` 설정을 사용하면 추정 사용량에 대해 분당 및 일일 토큰 예약을 해제합니다. 입력이나 출력 중 하나라도 추정하면 해당 호출의 모든 토큰이 제외됩니다. 같은 요청의 다른 호출은 개별 정산합니다. 모든 호출자를 신뢰할 수 있는 경우에만 활성화하세요. 공급자가 사용량을 보고하기 전에 호출자가 스트림을 종료하면 이미 수신한 부분의 추정치도 제외됩니다. 조건부 토큰 한도에도 이 설정이 적용됩니다. 활성화하면 추정 사용량에 대한 예약이 취소되고 완료 시점 집계에는 토큰을 추가하지 않습니다. 사용량을 알 수 없는 경우 직접 한도와 승인 시점 집계에서는 토큰 하나를 유지하고 완료 시점 집계에서는 0개로 처리합니다. 요청 횟수, 동시 실행 한도, 공급자가 전량을 보고한 사용량, 예산 예약 및 추정 사용량 기록은 기존 방식대로 처리합니다. 활성화하기 전에 [저널을 읽는 모든 인스턴스를 업그레이드](../../llm-replica-contract.md#estimated-token-quota-policy)하세요. 재생 시에는 각 항목을 기록할 당시의 결정을 적용합니다.

모델 별칭의 Routing policy에서 같은 팀의 다른 공급자를 최대 두 개 추가하고 각 공급자의 모델 ID를 입력한 뒤 우선순위대로 저장합니다. 우선순위가 높은 그룹의 대상을 먼저 시도하고 같은 우선순위에서는 선택한 전략을 적용합니다. 우선순위가 같으면 순차 장애 조치에서 기본 공급자를 먼저 호출합니다. Quotas에서 공급자별 공유 한도를 설정하고 Usage에서 공급자별 실제 시도 횟수를 확인할 수 있습니다. 스트리밍 시작 후 연결이 끊어지면 해당 요청이 종료됩니다. 순서대로 장애 조치, 가중 라운드 로빈 또는 세션 선호도를 선택할 수 있습니다. 가중치는 1~100이며 세션 선호도의 기본 키는 `X-Clever-Session-ID`입니다. 같은 화면에서 최대 대체 대상 수, 대상별 재시도 횟수, 재시도 간격, 재시도할 업스트림 상태 코드, Retry-After 상한을 설정할 수 있습니다. 같은 화면에서 대상 상태 확인을 활성화해 연속 실패 기준과 대기 시간을 설정하고 각 대상의 상태를 확인할 수 있습니다. 일반 추론 요청으로 복구를 확인합니다. 라우팅 전략에 최저 비용, 최저 지연 시간, 최저 부하도 있습니다. 최저 비용은 동일 통화의 현재 가격을 사용하며 프로덕션 LLM 스냅샷을 사용하면 최저 지연, 최저 부하 및 상태 대기 시간은 각 게이트웨이 프로세스의 로컬 상태를 사용하고 재시작 시 초기화됩니다. 복구 임대는 복제본 간에 공유되지 않습니다. 스냅샷을 사용하지 않으면 기존 데이터베이스 공유 상태를 사용합니다.

가중 라운드 로빈의 대체 순서는 기본적으로 등록 순서입니다. **Cyclic**을 선택하면 처음 선택한 대상의 다음 항목부터 같은 우선순위 안에서 순환합니다. 팀의 OpenAI Chat 기본 대상에 구체적인 모델을 지정한 경우 공급자 요금이 추가될 수 있음을 확인한 후 백그라운드 검사를 켜세요. 검사할 게이트웨이에 `CLEVER_LLM_BACKGROUND_HEALTH_ENABLED=true`를 설정한 뒤 공개 프롬프트, 출력 한도, 간격, 제한 시간, 무시할 HTTP 상태 및 만료 시간을 지정합니다. 만료 시간을 비우면 검사 간격의 세 배가 적용됩니다. 시간 초과는 408로 처리하며 기본적으로 408과 429를 무시합니다. 목록을 비우면 모든 상태를 검사합니다. 라우팅용 헤더와 쿠키에 자격 증명을 넣지 마세요.

시맨틱 라우팅을 사용하지 않을 때 첫 추론 전에 상태 검사로 모든 대상이 제외되면 게이트웨이가 HTTP 503과 `upstream_unavailable`을 반환합니다. 대기 시간을 계산할 수 있는 경우에만 `Retry-After`에 초 단위로 표시합니다. 재시도 시점을 정하는 참고값이며 다음 상태 검사나 복구 시도도 실패할 수 있습니다.

모든 복제본을 업그레이드한 뒤 **Same-target wait**에서 **Exponential with jitter**를 선택합니다. 추론 재시도 대기 시간은 250밀리초부터 최대 2초까지 두 배씩 늘어납니다. 허용된 `Retry-After`는 이 기준을 대체합니다. 설정한 재시도 간격을 하한으로 사용하고 0~250밀리초의 임의 지연을 더하되 총 5초를 넘지 않습니다. 대상 또는 계정 전환에는 설정한 간격만 적용합니다. 요청 기한과 재시도 횟수 제한은 유지됩니다. **Fixed delay**를 선택하면 기본값으로 돌아갑니다.

모든 복제본을 업그레이드한 후 모델 별칭의 라우팅 정책에서 [대상 상태 검사](../../llm-registry.md#target-health-and-cooldown)를 사용 설정합니다. 기본값은 HTTP 408, 429와 모든 5xx입니다. 상태 코드는 최대 16개까지 지정할 수 있으며 사용자 지정 목록을 비우면 HTTP 상태를 무시합니다. 시간 초과와 전송 실패는 각각 끌 수 있습니다. 대기 시간의 `Retry-After` 상한이 0이면 고정 시간을 사용합니다. 250~600,000밀리초로 설정하면 상한 내에서 공급자의 양수 값을 적용합니다. 재시도 횟수는 늘어나지 않습니다.

라우팅 정책에서 헤더, Cookie, 호출자 키 ID, 클라이언트 IP를 우선순위대로 설정합니다. 처음으로 비어 있지 않은 값을 사용합니다. 사용자 지정 목록은 응답 캐시를 건너뜁니다. 대상별 재시도 횟수는 0~5회입니다. 비워 두면 모델 기본값을 따르고 0을 입력하면 해당 대상의 재시도를 끕니다. 최초 호출, 재시도, 계정 전환, 장애 조치를 합쳐 최대 9회까지 시도합니다. 시맨틱 조회와 Headroom CCR 후속 호출은 별도로 계산합니다.

Responses 모델 별칭의 **Headroom policy** 에서 신뢰할 수 있는 압축 서비스를 선택합니다. 상태 저장 별칭은 이번 요청에 포함된 대상 기록만 보내며 CCR을 항상 비활성화합니다. 지원되는 무상태 경로에서는 CCR을 켜고 OpenAI Chat 또는 Anthropic Messages 브리지를 별도로 허용할 수 있습니다. 공급자 호출마다 사용량을 따로 기록합니다. 기본적으로 합계를 표시하려면 모든 라운드에서 사용량을 보고해야 합니다. 선택 사항인 `X-Clever-Headroom-Affinity` 헤더를 켜면 같은 키의 요청이 같은 Headroom 인스턴스로 전달되도록 로드 밸런서를 설정하세요.

모든 복제본을 업데이트한 후 `turn_id_utf8` 을 켜면 Headroom 턴 ID를 UTF-8 기준 128바이트로 제한합니다. CCR과 합계 표시를 켠 경우에만 `estimate_missing_usage` 를 사용할 수 있습니다. 추정값이 포함된 비스트리밍 응답에는 `X-Clever-Usage-Estimated: true` 가 붙습니다. 추정값은 기본적으로 토큰 할당량에 포함되며 예약 금액은 미확정 지출로 남습니다. 두 옵션은 기본적으로 꺼져 있습니다. 버전을 내리기 전에 끄세요.

같은 호출자가 동일한 Chat 요청을 보낼 때 완료된 CCR 응답을 재사용하려면 `cache_retrieval`, 검색, 사용량 합산을 켜고 양수 TTL을 설정하세요. 호출자별 정확히 일치하는 캐시와 직접 라우팅이 필요합니다. 적중해도 권한과 가드레일을 다시 확인하고 압축, 생성 및 추가 과금 없이 처음 집계한 값을 반환합니다. 사용량을 추정한 경우, 단일 호출로 끝난 경우 또는 애플리케이션 도구가 포함된 경우에는 저장하지 않습니다.

[사용량 내보내기](../../llm-registry.md#object-storage-usage-export)에서 S3 호환 HTTPS 엔드포인트, Google Cloud Storage, Azure Blob을 각각 설정할 수 있습니다. 전용 자격 증명을 사용하세요. 비동기 전송 시 이벤트가 누락될 수 있습니다. Azure Blob 기본 주소를 변경할 때만 `CLEVER_LLM_AZURE_BLOB_ENDPOINT`에 신뢰할 수 있는 HTTPS 오리진을 지정하세요. GCS XML API 주소를 변경하려면 `CLEVER_LLM_GCS_ENDPOINT`에 신뢰할 수 있는 HTTPS 오리진만 지정하세요. Google에서 발급한 스토리지 액세스 토큰이 이 주소로 전송됩니다.

기본 Amazon S3와 GCS만 [워크로드 ID](../../llm-registry.md#cloud-identity-for-usage-export)를 지원합니다. `CLEVER_LLM_S3_AUTH_MODE` 또는 `CLEVER_LLM_GCS_AUTH_MODE`를 `cloud_identity`로 설정하고 해당 대상의 명시적 내보내기 자격 증명과 사용자 지정 엔드포인트를 제거하세요. 워크로드에 대상 버킷에서 객체를 생성할 권한이 있는지 확인하세요.

객체 저장소 대상별로 [경로 접두사와 압축 방식](../../llm-registry.md#object-prefixes-and-compression)을 설정할 수 있습니다. Amazon S3에 압축하지 않은 NDJSON을 쓰려면 `CLEVER_LLM_S3_COMPRESSION=none`을 설정하세요.

[객체 업로드 재시도](../../llm-registry.md#object-upload-retries)는 기본적으로 꺼져 있습니다. `CLEVER_LLM_S3_MAX_RETRIES=1`을 설정하면 지정된 일시적 HTTP 오류가 발생했을 때 한 번 더 시도합니다. 모든 시도는 2초의 제한 시간과 새로 만들기 전용 객체 키를 공유합니다. 쓰기 결과가 불확실하면 실패로 기록될 수 있습니다.

[캐시 적중 기록](../../llm-registry.md#cache-hit-objects)은 기본적으로 꺼져 있습니다. `CLEVER_LLM_S3_CACHE_EVENTS=true`를 설정하면 최종 검사를 통과한 Chat의 정확 일치 및 의미 기반 캐시 적중을 `cache_hit/`에 따로 기록합니다. 토큰 수가 있다면 원래 응답의 값이므로 청구 내역과 분리하여 집계하세요. 임베딩 조회에는 여전히 비용이 발생할 수 있습니다.

`CLEVER_LLM_S3_JOB_EVENTS=true`를 설정하면 [작업 종료 요약](../../llm-registry.md#terminal-job-objects)을 `job_terminal/`에 기록합니다. 기본적으로 꺼져 있습니다. 배치 또는 미세 조정 작업의 종료 상태가 처음으로 커밋된 후 기록합니다. 폴링으로 추론 요금이 추가되지 않으며 보고되지 않은 토큰 수는 생략합니다.

비용 및 예산에서 업스트림 모델 요금, 시도당 예약액, 팀의 일일, 주간, 월간 또는 분기 한도를 설정하고 통화별 비용 추정치와 진행 중이거나 미확정인 예약액을 확인합니다. JDBC 백엔드는 MCP 프로덕션 스냅샷을 비활성화해도 LLM 스냅샷을 사용합니다. 스토리지 트랜잭션 영역을 검증할 수 없으면 시작이 실패합니다. `memory` 모드에서는 각 게이트웨이가 마지막으로 읽은 정책에 따라 금액을 로컬에서 예약합니다. 다른 복제본은 다음 스냅샷 갱신에 성공하면 커밋된 요금을 반영합니다.

`clever.properties`에서 `clever.llm.accounting.mode=memory`를 설정합니다. 생략해도 기본값은 `memory`입니다. 이전 값인 `local`을 사용하면 시작할 수 없습니다. 업그레이드 전에 비동기 과금이 필요하면 `memory`로, 위임 권한을 실시간으로 확인하거나 여러 게이트웨이가 예약 한도를 공유해야 하면 `database`로 변경하세요. 환경 변수 `CLEVER_LLM_ACCOUNTING_MODE=database`가 우선하며 여러 게이트웨이가 같은 기본 데이터베이스에서 TPM, 일일 토큰 한도 및 예산을 예약합니다. 한도를 소진하면 429를, 승인을 확인할 수 없으면 503을 반환합니다. 실제 사용량은 예약량을 초과할 수 있습니다. 모든 모드에서 RPM, 조건부 속도 제한 및 동시 요청 수는 프로세스별로 집계합니다. 전환 전에 진행 중인 요청을 마치고 로컬 저널을 재생한 뒤 원장과 대조합니다. 모든 복제본에 같은 모드를 설정하고 `database`를 활성화하기 전에 저널 설정을 제거합니다. 아래 비동기 전송 및 저널 안내는 `memory` 모드에 적용됩니다. [과금 모드 및 복구](../../llm-replica-contract.md#choose-a-billing-topology)를 참조하세요.

**LLM 스냅샷 권한 확인.** `CLEVER_LLM_ACCOUNTING_MODE=memory`를 설정하거나 과금 모드를 생략하면 다음 스냅샷 갱신 시 권한 취소가 반영됩니다. 외부 트래픽 제어를 통해 게이트웨이 한 대만 추론 요청을 받도록 설정하세요. 모델 검색 및 추론에서는 로컬 API Token(JWT)과 해당 토큰에 매핑된 OIDC 호출자의 위임 권한을 현재 유효한 LLM 통합 스냅샷으로 확인하고 전송 전에 다시 확인합니다. 관리 API, MCP 및 A2A의 권한 확인 방식은 그대로 유지됩니다. `database` 모드에서는 JDBC로도 위임 권한을 실시간 확인합니다.

스냅샷이 갱신되거나 만료될 때까지 취소된 권한을 계속 사용할 수 있습니다. 마지막으로 성공한 로드의 시작 시점을 기준으로 기본 최대 유효 기간은 평상시 5초이며 데이터베이스 장애로 연장되는 경우 1시간입니다. `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0`으로 연장을 끌 수 있습니다. 스냅샷이 없거나 만료된 경우 요청을 전송하지 않습니다. 시작, 스냅샷 갱신 및 과금 기록 전송에는 JDBC가 필요합니다. 선택적 로컬 저널의 디스크 동기화, 공유 캐시, JWKS 갱신, 외부 연동 및 업스트림 요청에도 I/O가 발생할 수 있습니다.

**로컬 배포.** 최대 부하를 감당할 수 있다면 게이트웨이 한 대로 운영할 수 있습니다. 예비 게이트웨이를 두는 경우 두 대 모두 같은 기본 데이터베이스에 연결하고 정책, 서명 키, 자격 증명 암호화 키를 일치시킵니다. 외부 로드 밸런서로 한 대에만 외부 트래픽을 허용합니다. Clever는 리더를 자동으로 선출하지 않습니다. 전환 전에 기존 활성 게이트웨이의 모든 추론 경로를 차단하고 요청과 스트림이 끝날 때까지 기다립니다. 요금 커밋 및 재전송 결과와 예비 게이트웨이의 예산 갱신을 확인합니다. 원래 구성으로 돌아갈 때는 역할을 바꿔 같은 절차를 수행합니다. 여러 대에서 동시에 처리하면 일시적으로 예산을 초과할 수 있습니다. RPM과 TPM은 프로세스별로 집계합니다. [전환 및 디스크 손실 대응](../../llm-replica-contract.md#active-and-standby-handover)을 참고하세요.

**기본 메모리 전송.** 여러 소비자가 병렬로 처리하는 공유 큐의 기본 용량은 `memory` 모드에서 131,072건, `database` 모드에서 10,000건입니다. 요청 하나가 사용량 기록과 라우팅 설명을 각각 큐에 넣을 수 있습니다. 큐를 늘리면 일시적인 트래픽 급증을 흡수할 수 있지만 대기 중인 쓰기가 많아지면 힙 사용량과 처리 시간이 늘어납니다. 데이터베이스의 지속적인 쓰기 처리량은 증가하지 않습니다. 대기, 재시도 대기 및 실행 중인 쓰기를 모두 포함하며 `CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY`에 양의 정수를 설정해 변경할 수 있습니다. 진행 중인 요청의 회계 추적에는 별도의 고정 한도 8,192건이 있으며, 한도에 도달하면 큐에 공간이 있어도 새 요청의 회계가 유실될 수 있습니다. 같은 요청의 이벤트는 제출 순서대로 처리하고, 실패한 그룹이 재시도를 기다리는 동안 다른 요청은 처리할 수 있습니다. 재시도 가능한 SQL 쓰기 오류는 최초 시도 후 최대 3회, 고정된 1초 간격으로 재시도합니다. `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES`로 횟수(0 이상의 정수, 0은 재시도 안 함), `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS`로 간격(양의 정수, 밀리초)을 설정합니다. 재시도를 모두 사용한 쓰기와 큐가 가득 찼을 때 들어온 새 쓰기는 버립니다. 확인된 데이터·제약 오류와 관련 없는 런타임 오류도 즉시 버립니다. 버릴 때마다 `clever_llm_usage_write_failures_total`을 증가시키며, 누적 폐기 수가 2의 거듭제곱에 도달하면 로그를 기록합니다. 정상 종료 시 모든 소비자를 최대 10초 기다리므로 남은 쓰기는 유실될 수 있습니다. 타입 지정 이벤트 경계는 영속 저장이나 메시지 브로커 전달을 제공하지 않습니다. 계정 쿨다운 쓰기는 기존 동작을 유지합니다. 데이터베이스 커밋은 성공했지만 확인 응답이 유실되면 재시도로 제한 횟수가 다시 증가하고 쿨다운이 길어질 수 있습니다. 이는 사용 요금 정산과는 별개입니다.

**일괄 기록.** `memory` 모드의 프로세스 내 큐는 요청별 이벤트 순서를 유지합니다. 하나의 수집기가 서로 다른 요청을 최대 128개까지 모으고 여러 작업자가 병렬로 기록합니다. 동일한 요청의 과금 내역과 라우팅 설명이 연달아 큐에 들어와 있으면 한 트랜잭션으로 저장할 수 있습니다. 두 이벤트는 큐에서 각각 한 칸씩 차지합니다. 기본 대기 시간은 배치에서 가장 먼저 큐에 들어온 이벤트를 기준으로 1초입니다. `CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS` 값은 밀리초 단위이며 0으로 설정하면 기다리지 않습니다. 배치가 차거나 종료할 때는 곧바로 기록합니다. 대기열, 재시도, 데이터베이스 처리로 인해 반영이 더 늦어질 수 있습니다. PostgreSQL에서는 라우팅 설명과 대상 사용량 및 비용 명세를 하나의 트랜잭션으로 일괄 저장할 수 있습니다. 팀 예산이 활성화되고 공급자가 토큰 수를 보고한 성공 요청은 호출자, 구성원, 공급자 예산과 호출자, 모델, 대상별 할당량 및 영구 저장되는 고정 시간 구간 요청 수를 함께 처리할 수 있습니다. 조건부 예산, 범위별 예산 알림 임계값, 리소스 또는 예산 태그가 있으면 개별 정산합니다. 나머지는 개별 정산합니다. `clever_llm_usage_write_pending`으로 대기, 재시도 및 처리 중인 전체 이벤트 수를 확인합니다. 트래픽을 차단한 뒤 이 수가 0이 되면 실패 횟수와 원장을 대조하고 게이트웨이를 종료하세요.

**과금 기록 전송 실패.** `CLEVER_LLM_BUDGET_FAIL_MODE`의 기본값인 `sticky`는 로컬 예산 정보를 계속 사용합니다. 비동기 전송 실패가 `CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS`(기본 600초, 범위 1~86,400초) 이상 지속되면 `closed`는 차단 예산이 적용되는 새 시도에만 HTTP 503 `budget_unverified`를 반환합니다. 데이터베이스가 복구되면 해당 게이트웨이에서 전송이 성공했는지 확인하세요. 저널이 없으면 예산을 설정하지 않은 테스트 팀에서 과금 대상 확인 요청을 보내야 할 수 있습니다.

**선택적 로컬 저널.** 프로세스마다 전용 영구 POSIX 디렉터리(`0700`)의 절대 경로를 `CLEVER_LLM_USAGE_JOURNAL_DIR`에 설정하고 표준 Base64로 인코딩한 별도의 32바이트 키를 `CLEVER_LLM_USAGE_JOURNAL_KEY`에 설정합니다. `CLEVER_LLM_USAGE_JOURNAL_CAPACITY`는 기본 10,000건(범위 1~100,000건, 암호화 후 건당 최대 256 KiB)입니다. 시도 종료 시 기록은 로컬 디스크 동기화를 기다립니다. JDBC 쓰기는 계속 비동기로 처리됩니다. 저널이 가득 차거나 쓰기가 불가능하면 새 시도를 즉시 거부할 수 있습니다. [재전송](../../llm-registry.md#billing-delivery-and-local-replay)을 위해 기존 볼륨, 키, 경로, JDBC URL과 데이터베이스 방언을 유지하세요. 디스크가 유실되거나 저장 전에 프로세스가 비정상 종료되면 기록이 누락될 수 있습니다.

사용자, OIDC 발급자 또는 매핑 규칙별 토큰 사용량을 집계하려면 모든 복제본에 동일한 `CLEVER_LLM_USAGE_ATTRIBUTION_KEY`를 설정합니다. 기본적으로 수집은 꺼져 있습니다. 해당 팀의 `llm.read`와 `llm.manage` 권한을 모두 가진 운영자는 [가명 처리된 사용량을 조회하고 내보낼 수 있습니다](../../llm-attribution-export.md). 공급자 보고값과 추정값은 별도로 표시되며 기존 호출자 할당량은 유지됩니다. 중단 전에 받은 실제 사용량도 공급자 보고값에 포함됩니다. 공급자 합계에서 추론 토큰이 별도 집계되었음을 확인할 수 있으면 출력 단가로 한 번만 과금합니다.

DashScope Fun-ASR 모델은 오디오 초당 요금을 설정합니다. Clever는 연결이 끊어지기 전에 보고된 사용량을 포함해 공급자가 보고한 오디오 길이로 WebSocket 작업마다 비용을 정산합니다. [모델 요금](../../llm-registry.md#spend-estimates-and-team-budgets)

업로드한 오디오의 전사와 번역에는 기본적으로 예약 금액이 유지됩니다. 모든 복제본을 업그레이드하고 공급자를 신뢰할 수 있는지 확인한 후 초당 요금을 설정하세요. `CLEVER_LLM_AUDIO_REPORTED_DURATION=true`로 설정하면 성공한 요청 중 공급자가 재생 시간을 명확히 보고한 요청만 초 단위로 정산합니다. 파일 헤더의 재생 시간은 요금 계산에 사용하지 않습니다. [업로드 요금](../../llm-audio-upload.md#charging-for-uploaded-audio)

`/v1/chat/completions`에서 `tools`로 함수를 정의하고 응답의 `tool_calls`를 읽습니다. 애플리케이션에서 인수를 검증한 후 실행하고, `tool_call_id`를 포함하는 `tool` 메시지로 결과를 보냅니다. [함수 호출 형식](../../llm-registry.md#function-tools) 최상위 `functions: null` / `function_call: null`과 assistant 기록의 `function_call: null`은 생략된 것으로 처리합니다. 이 이전 형식은 OpenAI 호환 대상, 전용 Anthropic 어댑터, Vertex Claude, 최신 함수 호출을 지원하는 Vertex AI Gemini 2.0 및 2.5 모델, 그리고 Bedrock Converse Chat에서 동작합니다. 전용 Anthropic 어댑터, Vertex Gemini 경로와 Bedrock Converse Chat은 단일 choice만 지원합니다. Bedrock Converse Chat은 응답마다 함수 호출을 한 번만 허용하고 `strict: true`를 거부하며, 이전 필드와 최신 함수 호출 필드를 함께 사용할 수 없고, 버퍼링된 응답과 바이너리 스트림 모두 이전 Chat 결과와 SSE로 매핑됩니다. Vertex Claude는 `functions`를 명시해야 하며 선택지는 하나, 응답당 함수 호출은 최대 한 번만 허용합니다. 원격 이미지와 `strict: true`는 거부합니다. 일반 Claude 대화와 최신 도구 호출에는 Messages API를 사용하세요. Vertex Gemini 3.x 및 기타 변환 어댑터에서는 동작하지 않습니다.

OpenAI 호환 Chat 서버가 스트림에서 `index` 없이 완전한 도구 호출을 반환하는 경우 각 복제본을 시작할 때 `CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS=true`를 설정하세요. 기본값은 비활성화입니다. 각 호출에는 고유 ID와 완전한 JSON 객체 형식의 인수가 필요합니다. 같은 응답 후보에 인덱스가 있는 호출과 없는 호출을 혼합할 수 없습니다. [스트리밍 도구 호출 규칙](../../llm-registry.md#function-tools)

OpenAI 호환 서비스가 중간 사용량 보고를 지원하면 모든 복제본에서 `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS=true`를 설정하고 다시 시작하세요. 기본값은 꺼짐입니다. 이 설정을 켜면 선택지가 하나인 Chat 스트림에서 불리언 `stream_options.continuous_usage_stats`를 전달할 수 있습니다. `include_usage=true`를 지정한 호출자는 최종 사용량 요약만 한 번 받습니다. [제한 및 과금](../../llm-stream-usage.md#optional-upstream-progress-counts)

JSON 출력이 필요하면 `/v1/chat/completions`에서 `response_format`을 지원하는 OpenAI 호환 모델을 선택합니다. JSON 모드는 `json_object`로, 구조화된 출력은 `json_schema`로 요청합니다. SSE에도 같은 옵션을 사용합니다. [구조화된 출력](../../llm-registry.md#structured-output) Vertex Gemini도 두 형식을 모두 지원합니다. 일부 Bedrock Converse 모델에서는 `json_schema`를 사용할 수 있습니다. 대상 모델을 확인하고 애플리케이션에서 완성된 JSON을 검증하세요.

[Bedrock Titan](../../llm-registry.md#aws-bedrock-provider)은 임베딩 요청당 텍스트 1–9개를 처리하며 각 텍스트의 할당량과 비용을 개별적으로 확인합니다. 첫 번째 호출이 성공한 뒤 후속 호출이 실패하면 처리를 중단하고 벡터를 반환하지 않습니다. 완료된 호출에는 요금이 부과됩니다.

`/v1/chat/completions`에서 추론 모델을 호출할 때 OpenAI 호환 대상을 선택하고 모델이 지원하는 `reasoning_effort`를 설정합니다. `reasoning_content`는 답변과 별도로 읽고, 공급자가 도구 호출 후 재전송을 요구하면 어시스턴트 메시지 기록에 보존합니다. [추론 모델](../../llm-registry.md#reasoning-models)

이미지를 지원하는 모델을 호출할 때 사용자 메시지에 `text`와 `image_url` 항목을 함께 넣을 수 있습니다. 공급자가 HTTPS 이미지를 가져오며, 인라인 Base64 이미지는 요청 크기 제한에 포함됩니다. [이미지 입력 형식](../../llm-registry.md#typed-content-and-image-input)

Chat에서 오디오를 입력하려면 별칭 기능을 **Chat Completions with audio input**으로 설정하고 오디오를 지원하는 OpenAI 호환 또는 Azure OpenAI 대상을 선택합니다. 사용자 메시지의 `input_audio` 항목에 Base64로 인코딩한 WAV 또는 MP3를 넣습니다. JSON과 SSE는 일반 텍스트 또는 도구 호출을 반환합니다. [오디오 입력 형식](../../llm-registry.md#chat-audio-input)

Chat 오디오 출력 기능을 선택하고 `modalities=["text","audio"]`를 요청합니다. 버퍼링된 오디오는 `message.audio`에서, PCM16 스트림의 조각은 `delta.audio`에서 읽습니다. [오디오 출력 계약](../../llm-registry.md#chat-audio-output)

**Spend & budgets**에서 팀, 호출자, 공급자별 UTC 일일 예산이나 IANA 시간대를 기준으로 한 달력 주간, 월간 또는 분기 예산을 설정할 수 있습니다. 호출자와 공급자 예산은 경고 또는 차단을 선택할 수 있으며 임계값 알림은 콘솔과 운영 웹훅에서 확인할 수 있습니다. [범위별 지출 예산](../../llm-registry.md#caller-and-provider-spend-budgets)

팀원별 예산을 선택하면 같은 팀원의 토큰이 개인 한도를 공유합니다. 지출은 전체 팀원의 합계입니다. [예산 태그 API](../../llm-registry.md#budget-tag-assignments)에서 호출자 및 모델 태그를 설정한 뒤 콘솔에서 조건을 추가하세요. Chat 별칭의 모든 대상이 업스트림 시도 전에 각각의 대상 예산으로 거부되면 응답은 설정 순서에서 첫 번째 대상의 규칙을 보고합니다.

추론용 OIDC 발급자가 [검증된 비용 태그](../../llm-registry.md#apply-verified-cost-tags)를 제공하려면 모든 복제본의 `CLEVER_LLM_OIDC_ISSUERS`에서 해당 발급자의 `tag_claims`를 설정하고 다시 시작하세요. 유효한 클레임은 해당 요청에서만 같은 이름의 호출자 또는 팀 태그를 덮어씁니다. 클레임이 없거나 유효하지 않으면 기존 값이 유지됩니다. 과금 대상 사용량에는 적용된 값이 평문으로 기록되므로 발급자가 관리하는 민감하지 않은 레이블만 지정하세요.

Chat 별칭에서 공급자 또는 특정 자격 증명의 예산이 소진되면 게이트웨이는 대체 시도 횟수를 차감하지 않고 해당 대상을 건너뜁니다. 팀이나 호출자의 예산이 소진되면 요청을 중단합니다. 모든 대상의 예산이 소진되면 HTTP 429 `budget_exceeded`를 반환합니다.

**모델 별칭 → Chat policy**에서 로컬 Chat 가드레일을 설정하고 지원되는 텍스트 요청에 완전 일치 응답 캐시를 활성화할 수 있습니다. 캐시 TTL은 1–604,800초이며 3,600초를 초과하는 값을 설정하기 전에 모든 복제본을 업그레이드해야 합니다. 이전 버전으로 되돌리기 전에 해당 TTL을 3,600초 이하로 낮추고 모든 복제본이 변경을 확인했는지 확인하세요. [Chat 정책](../../llm-registry.md#chat-guardrails-and-exact-response-caching)

Chat 캐시는 기본적으로 호출자에게만 적용됩니다. 같은 팀에서 이 별칭을 사용할 권한이 있는 신뢰할 수 있는 호출자에 한해 관리 API로 `cache_scope`를 `team`으로 설정하세요. 의미 기반 재사용은 다른 프롬프트에서도 팀원의 응답을 노출할 수 있습니다. PUT에서 생략하면 현재 범위가 유지되며 `caller`로 설정하면 되돌립니다.

호출자에게 Chat 캐시 진단 정보를 제공하려면 각 복제본을 시작할 때 `CLEVER_LLM_CACHE_DEBUG_HEADERS=true`를 설정하세요. 기본값은 비활성입니다. 캐시 적중 시 `x-clever-cache-layer`를 반환하며 의미 기반 적중 시에만 `x-clever-cache-similarity`도 반환합니다. 캐시에 저장하지 못한 새 응답에도 `x-clever-cache: miss`가 표시될 수 있습니다. 조건에 맞는 순서가 있는 텍스트 전용 블록 배열을 TTL이 양수인 Chat 별칭의 정확한 캐시에 포함하려면 모든 복제본을 시작할 때 `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true`를 설정하세요. 기본값은 비활성입니다. 시맨틱 캐시가 필요 없으며 임베딩 호출을 활성화하거나 기존 include_history 동작을 변경하지 않습니다. 순수 문자열 프롬프트에 `response_format.type=json_object`를 사용하는 요청을 TTL이 양수인 Chat 별칭의 정확한 캐시에 포함하려면 모든 복제본을 시작할 때 `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true`(`clever.llm.cache.exact.json.object=true`에 해당)를 설정하세요. 기본값은 비활성입니다. 이 옵션은 정확한 일치만 수행하고 메모리 또는 JDBC 캐시를 사용하며 임베딩이나 시맨틱 일치를 활성화하지 않고 도구, 미디어, 스트리밍 또는 `json_schema`를 지원하지 않습니다. 어시스턴트 내용이 정확히 하나의 유효한 JSON 객체일 때만 캐시에 기록하며 재생 시 다시 검증하고 schema는 변경하지 않습니다. JSON 모드에서 텍스트 블록 배열을 캐시하려면 두 옵션을 모두 켜야 합니다. 텍스트 길이 제한은 동일합니다. 시맨틱 캐시의 `include_history`는 텍스트 블록 설정을 대신할 수 없습니다.

빈 문자열 응답, 본문이 null인 명시적 거부 응답, `length`로 잘렸지만 공백 이외의 문자가 있는 답변을 재사용하려면 각 복제본을 시작할 때 `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true`를 설정하세요. 기본값은 꺼짐이며 양수 TTL과 호출자 범위가 필요합니다. 같은 호출자의 텍스트 요청이 정확히 일치하면 만료 전까지 동일한 거부 응답이나 불완전한 답변이 반환될 수 있습니다. JSON 객체와 팀 범위의 규칙은 그대로 유지됩니다.

Chat 출력 가드레일은 스트리밍 조각을 포함하여 반환된 각 도구 호출의 인수를 별도로 검사합니다. 강제 모드에서 구조화된 인수가 마스킹 규칙에 일치하면 인수를 변경하지 않고 응답을 차단합니다. 입력 가드레일도 선택한 기록의 함수 이름과 인수를 검사하며 도구 호출 ID는 검사하지 않습니다. 강제 모드에서 구조화된 필드가 마스킹 규칙에 일치하면 요청을 차단합니다. 외부 또는 시맨틱 입력 검사는 이 값을 설정된 서비스로 전송할 수 있습니다.도구 호출의 인수는 하나의 문자열로 담긴 JSON 문서이므로 JSON 문자열 이스케이프를 해석한 형태로 한 번 더 검사되며, Unicode 이스케이프로 숨겨진 단어도 발견됩니다. 이 방식으로 검사되는 것은 인수뿐입니다. 함수 이름, 메시지 내용, 기타 필드는 그대로의 형태로 검사됩니다. 해석된 텍스트는 일치를 찾는 데만 사용되며, 일치한 인수는 변경하지 않고 거부됩니다. 외부 또는 시맨틱 검사를 설정한 경우에도 각 필드는 하나의 텍스트로 전송됩니다. 이스케이프가 있는 인수는 그대로의 값 대신 해석된 텍스트로 전송되므로 전송되는 텍스트 수와 총 길이는 늘어나지 않습니다. 모니터 모드에서는 스트리밍 응답을 프레임 단위로 검사하고 그대로 전달합니다. 키워드 규칙은 그대로의 텍스트와 해석된 텍스트 모두와 대조되며 결과는 공급자가 프레임을 어떻게 나누든 같습니다. 정규식 규칙은 완전한 인수의 두 형태 모두와 대조됩니다. 외부 또는 시맨틱 출력 검사를 설정하면 해당 인수가 선택한 검사 또는 임베딩 서비스로 전송될 수 있습니다.

운영자는 MCP 게이트웨이, 가상 서버, 패스스루 경로와 지원되는 추론 프로토콜에 가드레일을 연결할 수 있습니다. [프로토콜 및 경로 설정](../../llm-registry.md#protocol-and-route-guardrail-bindings)

WebSocket 텍스트를 검사하려면 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS`에 `realtime`과 `fun_asr`를 각각 설정하세요. Chat 설정만으로는 두 경로를 검사하지 않습니다. [WebSocket 텍스트 규칙](../../llm-realtime-traffic.md#what-the-websocket-guardrails-inspect)은 재조립된 메시지를 하나씩 검사하며 오디오는 검사하지 않습니다.

`speech`, `image_generation`, `image_editing`, `embeddings`, `batches`, `fine_tuning`에 로컬 입력 규칙을 연결하면 전송 전에 텍스트나 작업 생성 매개변수를 검사합니다. `audio_transcription`과 `audio_translation`에서는 선택적 프롬프트와 응답의 전사 또는 번역 텍스트를 검사할 수 있습니다. 출력 검사를 강제하면 전사 스트림이 끝나고 검사를 통과할 때까지 응답을 보류합니다. 업로드한 바이너리 파일과 생성된 미디어는 검사하지 않습니다.

로컬 입력 규칙은 전체 메시지(기본값) 또는 최신 턴만 검사할 수 있습니다. 각 규칙은 규칙 집합의 설정을 상속하거나 개별적으로 변경할 수 있습니다. Presidio의 입력 범위는 `external_guardrails.input_messages`로 별도 설정하며 기본값은 `all`입니다. `latest_turn`을 선택하면 해당 검사에서 이미 답변한 기록과 system/developer 지시를 제외합니다. Presidio에는 선택한 범위의 입력 텍스트만 전송합니다. 출력 검사는 계속 전체 답변에 적용합니다. 규칙별 설정 또는 Presidio 입력 범위를 변경하기 전에 모든 서비스 복제본을 업그레이드하세요.

규칙은 대소문자를 무시하는 키워드와 실행량이 제한된 정규식을 지원합니다. 운영자는 배포, 모델, 팀, 호출자 범위에서 정책을 재사용하고 Chat Completions에 의미 기반 허용 및 차단 검사를 설정할 수 있습니다. [Chat guardrail bindings](../../llm-registry.md#reusable-chat-guardrail-bindings)

모든 서비스 복제본을 업데이트한 후 **Chat policy** 에서 [로컬 민감 정보 규칙](../../llm-registry.md#local-sensitive-data-rules)을 추가하세요. 규칙마다 일치 방식을 하나만 선택합니다. `pii` 로 기본 제공 탐지기 9개 중 하나를 선택하거나 사용자 지정 정규식에 `capture_group: 1` 을 설정하여 첫 번째 그룹만 가릴 수 있습니다. `monitor` 에서 가상 데이터로 오탐과 누락을 확인한 후 `enforce` 로 전환하세요. 버전을 내리기 전에 이 규칙을 삭제하세요.

같은 편집기에서 Presidio Analyzer를 연결하고 권한이 있는 Embeddings 별칭으로 시맨틱 캐시를 활성화할 수 있습니다. 대화 기록 포함은 기본적으로 꺼져 있으며 켜면 system 및 developer 지시를 포함한 대상 기록이 임베딩 공급자에게 전송됩니다. 활성화 전에 모든 복제본을 업그레이드하고 이전 버전으로 되돌리기 전에 옵션을 끄세요. [외부 검사](../../llm-registry.md#external-content-safety-with-presidio) · [시맨틱 캐시](../../llm-registry.md#semantic-chat-response-caching)

별도의 익명화 서비스를 사용하려면 **Presidio Analyzer and Anonymizer** 를 선택하고 두 HTTPS 기본 URL을 입력합니다. 출처가 같을 때만 인증 정보를 공유할 수 있습니다. **Redact** 를 선택하면 엔터티별 처리를 지정할 수 있습니다. 강제 모드에서 **Block** 을 선택하면 모든 일치를 차단합니다. 엔터티 목록을 비우면 모든 인식기를 사용합니다. 일치한 텍스트가 두 서비스로 전달될 수 있으므로 활성화하기 전에 두 주소를 모두 확인하세요. [연동 설정](../../llm-registry.md#presidio-pipeline)

Chat 정책에서 `semantic_cache.include_user_role`을 켜면 단일 사용자 메시지를 임베딩할 때 앞에 사용자 역할을, 끝에 줄바꿈을 추가합니다. 기본값은 꺼짐이며 대화 기록은 별도로 설정합니다. 모든 복제본을 업그레이드한 후 켜고 유사도 임곗값을 다시 조정하세요. 이전 버전으로 돌아가기 전에 끄세요.

모든 서비스 복제본을 업데이트한 다음 **External guardrails** 를 켜고 **OpenAI Moderation** 을 선택하세요. 별도의 OpenAI 키를 입력하고 시간 제한을 50~2,000ms로 설정합니다. 서비스를 변경하면 키를 재사용하지 않습니다. 저장하기 전에 `external_guardrails.input_messages`를 확인하세요. 모니터링 모드에서도 선택한 범위의 입력 텍스트를 `https://api.openai.com/v1/moderations`로 보내 `omni-moderation-latest`로 검사합니다. 기본값 `all`은 전체 메시지를 검사하며 `latest_turn`은 이미 답변한 기록과 system/developer 지시를 제외합니다.

**Monitor** 모드는 탐지 결과를 기록하고 요청을 계속 처리합니다. **Enforce** 모드는 탐지된 입력을 추론 전에 차단합니다(HTTP 422). 원격 검사 실패 시 Enforce 모드는 기본적으로 HTTP 503을 반환합니다. 이 경우에도 처리를 계속해도 될 때만 `fail_open`을 켜세요. [OpenAI Moderation 설정](../../llm-registry.md#openai-moderation-for-input-text)

출력도 검사하려면 **Configure Moderation service and output checks** 를 켜고 HTTPS 기본 주소, 모델, 전송할 필드를 확인하세요. 모드나 주소를 바꾸면 키를 다시 입력하세요. 선택한 텍스트는 줄바꿈으로 연결됩니다. 모니터 모드에서도 출력에 캐시된 응답과 도구 인수가 포함될 수 있습니다. `category_thresholds` 가 비어 있지 않으면 지정된 범주만 비교하며 점수가 임곗값 이상이면 탐지합니다. `output_fail_open` 으로 출력 검사 실패 시 허용 여부를 별도로 설정할 수 있습니다. 기본값은 꺼짐입니다.

모든 복제본을 업데이트한 뒤 **Lakera Guard** 를 선택하고 별도 API 키를 입력하세요. 입력, 출력 또는 양쪽을 검사할 수 있습니다. 모니터링 모드에서도 선택한 입력은 `user` 역할로, 캐시된 응답과 도구 인수를 포함한 출력은 `assistant` 역할로 설정된 서비스(기본값 `api.lakera.ai`) 에 전송됩니다. 차단하려면 Lakera에서 해당 역할에 대해, Clever에서 해당 정책에 대해 Enforce를 켜세요. 실행 모드는 검사가 끝날 때까지 스트리밍 출력을 보류하고 모니터링 모드는 즉시 전달합니다. 장애 시 통과 설정은 입력과 출력에 각각 적용되며 기본값은 모두 꺼짐입니다. 입력과 출력에 공통으로 적용할 `project_id` 를 지정하세요. 비워 두면 기본 정책을 사용합니다. 프로젝트를 변경하거나 기본 정책으로 돌아갈 때는 API 키를 다시 입력하세요. [제한 및 장애 처리](../../llm-registry.md#lakera-guard-for-input-text) 신뢰할 수 있는 HTTPS 서비스에만 `lakera_base_url` 을 입력하세요. Clever는 `/v2/guard` 를 추가하고 키와 선택한 텍스트를 보냅니다. 사용자 지정 주소를 변경하거나 지우면 키를 다시 입력해야 합니다.

**채팅 정책**에서 Bedrock Guardrails, Azure Prompt Shield, Azure 텍스트 조정, 두 가지 Aliyun 서비스 중 하나 또는 신뢰할 수 있는 사용자 지정 HTTPS 서비스를 선택합니다. 별도 자격 증명을 설정하고 입력, 출력 또는 둘 다 검사하도록 지정합니다. 모니터링 모드에서도 텍스트가 해당 서비스로 전송됩니다. 적용 모드는 스트리밍 출력을 보류하며 캐시된 응답도 다시 검사합니다. Lakera에서는 위치가 확인된 개인 정보를 마스킹할 수 있습니다. 모든 복제본을 업그레이드한 후 설정을 활성화하세요. [자격 증명, 제한 및 장애 처리](../../llm-registry.md#external-chat-screening-services)

사용자 지정 서비스에서 모델별로 규칙을 선택해야 할 때만 `include_model`을 켜세요. 입력, 출력, 캐시를 검사할 때 `model`에 공개 별칭을 보냅니다. 공급자 배포 이름과 호출자 자격 증명은 전달하지 않습니다.

Messages, Responses, Gemini, 텍스트 완성 및 재정렬에는 [프로토콜 바인딩](../../llm-registry.md#external-review-for-text-protocols)에서 `external` 정의를 선택할 수 있습니다. `action=block`으로 설정하고 모든 입력 메시지를 검사하세요. 모니터링 모드에서도 선택한 서비스에 텍스트를 보냅니다. 배포 시 키를 주입하고 변경 후 모든 복제본을 다시 시작하세요. 강제 모드는 전체 출력을 검사한 뒤에 스트림을 전송합니다.

Chat policy에서 의미 기반 모델 선택이나 제한된 패널과 평가 모델을 설정할 수 있습니다. [시맨틱 라우팅](../../llm-registry.md#semantic-model-routing) · [앙상블](../../llm-registry.md#multi-model-ensemble-and-judge)

**Chat policy → Semantic routing**에서 **Keep the selected provider for this session**을 켜면 같은 호출자가 일치한 공급자를 다시 사용할 수 있습니다. 각 Chat 요청에 `X-Clever-Session-ID` 또는 `X-Aisix-Session-ID`를 하나만 보냅니다. 기본 유휴 시간은 3,600초입니다. 각 게이트웨이가 별도로 관리하며 재시작하면 사라집니다. 재사용할 때는 임베딩 또는 분류 호출을 건너뛰며 Chat 권한 검사와 과금은 그대로 적용됩니다.

예시마다 다른 기준을 쓰려면 **Example similarity threshold**에 0부터 1까지 값을 입력합니다. 비워 두면 정책의 기준값이 적용됩니다. 조건을 충족한 예시 중 가장 높은 점수를 받은 예시가 경로를 결정합니다.

**Chat policy → Ensemble**에서 **Allow streamed judge replies**를 켜면 일반 텍스트 사용자 메시지 하나에 `stream: true`를 사용할 수 있습니다. 패널의 답변은 내부에서만 사용됩니다. `stream_options.include_usage`를 요청하고 성공한 모든 답변이 사용량을 보고하면 `[DONE]` 전에 합계를 한 번 반환합니다. 청구 내역은 각 호출 기록에서 확인합니다.

일반 응답은 기본적으로 심사 모델의 사용량만 표시합니다. **Show combined usage in buffered replies**를 켜면 성공한 패널의 사용량도 합산합니다. 총량을 확인할 수 없으면 `usage`를 생략합니다. 스트리밍 응답과 호출별 요금은 달라지지 않습니다.

플랫폼 카탈로그에서 OpenAI 호환 또는 Anthropic 공급자의 API 키 계정을 열어 예비 키를 설정하고 재시도 대기 시간과 공급자가 보고한 사용량을 확인합니다. [공급자 계정](../../llm-registry.md#manage-a-secondary-provider-api-key)

팀 모델 별칭 화면에서 클라이언트 설정을 열어 Claude Code 또는 Codex 명령을 복사합니다. 해당 별칭이 허용된 Clever 호출자 토큰을 사용합니다. [CLI 설정](../../llm-registry.md#connect-claude-code-or-codex)

Codex가 네임스페이스가 있는 도구를 보내면 Chat을 경유하는 Responses 별칭(`responses_bridge`)을 선택하세요. 타사 네이티브 Responses 별칭은 이 선언을 거부합니다.

24시간 이내에 SDK 응답의 `x-clever-request-id`를 라우팅 설명 화면에 붙여 넣습니다. 호출자는 자신의 요약을 볼 수 있고 해당 범위의 `llm.manage` 권한을 가진 운영자는 선택된 대상과 시도 타임라인을 볼 수 있습니다. [요청 및 시도 진단](../../llm-registry.md#request-and-attempt-diagnostics) 호출자 설명은 노드별로 최근 접근한 최대 8,192개의 메모리 뷰를 사용합니다. 다른 노드나 이전 요청의 첫 조회는 백그라운드 읽기 중 빈 설명을 반환할 수 있으므로 다시 조회하세요. 데이터베이스 장애 중에는 해당 노드에 이미 있는 설명만 조회할 수 있습니다.

**401**은 만료와 폐기 여부, **403**은 팀 권한·모델 허용·활성 상태를 점검합니다. **409**는 버전을 다시 읽고 **429**는 오류 코드와 `Retry-After`를 확인합니다. **502/504**는 공급자 설정과 시간 제한, **503**은 의존 서비스와 DB를 확인합니다. SSE 오류 또는 `[DONE]` 이전 종료는 불완전한 응답입니다. [API 및 임대 규칙](../../llm-registry.md)

## 관련 기술 문서

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge 호환 범위](../../COMPATIBILITY.md)
