# Clever 배포 및 사용 가이드

## 설정 파일

`conf/clever.properties.example`을 `conf/clever.properties`로 복사하고 `clever.jwt.secret`, `clever.bootstrap.admin.username`, `clever.bootstrap.admin.password` 등을 설정합니다. JAR를 직접 실행할 때는 작업 디렉터리의 `application.properties`를 사용할 수 있습니다. `CLEVER_CONFIG_FILE`로 다른 파일을 지정할 수 있습니다. `CLEVER_JWT_SECRET` 등의 환경 변수가 파일 설정보다 우선하며, 마지막으로 기본값이 적용됩니다. 비밀 정보가 포함된 파일의 권한을 보호하세요. 기존 `conf/clever.env`도 지원합니다.

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever는 Java/GraalVM 데이터 플레인과 JDBC 기반 제어 플레인을 사용하는 MCP 게이트웨이입니다. JVM 및 AOT(Native Image) 배포 패키지는 동일한 디렉터리 구조와 운영 스크립트를 공유합니다.

## 배포 패키지 선택

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.3.42-jvm-linux-amd64.tar.gz` | 호환되는 Java 25 런타임이 필요합니다(빌드 검증에는 GraalVM JDK 25 사용). JDK는 패키지에 포함되지 않습니다. |
| AOT | `clever-0.3.42-aot-linux-amd64.tar.gz` | Java 없이 실행되는 Linux amd64 네이티브 바이너리입니다. 호환되는 시스템 라이브러리와 별도의 Native Image 릴리스 검증이 필요합니다. |

JVM 패키지에는 PostgreSQL과 개발용 H2가 포함되며, MySQL을 사용하려면 별도로 구한 Connector/J를 `libs/`에 넣어야 합니다. Native는 PostgreSQL만 지원합니다. Connector/J를 네이티브 실행 파일에 재배포할 권한이 확인되지 않았고 H2도 PostgreSQL 전용 배포 범위에 포함되지 않기 때문입니다. 이는 배포 범위의 선택이며 GraalVM의 제약이 아닙니다. 두 설치 패키지는 PostgreSQL 및 보안 기본값과 설정 파일·환경 변수 우선순위가 같으며, Native 실행 파일을 직접 실행할 때는 PostgreSQL을 명시적으로 설정해야 합니다.

> 현재는 후보 배포 형식입니다. JVM RC 통과는 Native GA 또는 공개 배포 승인을 의미하지 않습니다. 공식 공개 전에 프로젝트에서 승인한 LICENSE와 NOTICE가 필요합니다.

## 압축 해제 및 실행

운영체제 및 런타임에 맞는 검증된 아카이브를 내려받습니다. Native 버전을 사용하려면 다음 명령의 `jvm`을 `aot`로 변경하세요.

```bash
VERSION=0.3.42
tar -xzf "clever-$VERSION-jvm-linux-amd64.tar.gz"
cd "clever-$VERSION-jvm-linux-amd64"
./bin/clever run
```

## 안전한 설정

설정 템플릿을 복사하고 운영 환경에서 실제 비밀값을 입력하세요. 설정 파일은 신뢰할 수 있는 POSIX 셸 코드로 실행되므로 관리자만 편집할 수 있도록 권한을 제한해야 합니다. 신뢰할 수 없는 파일은 실행하지 마세요. 프로덕션에서는 외부 비밀 관리와 MySQL/PostgreSQL을 권장하며 기본 H2 파일 DB는 클러스터 운영용이 아닙니다.

```bash
cp conf/clever.env.example conf/clever.env
chmod 600 conf/clever.env
# Edit conf/clever.env: protect real passwords, signing/encryption keys,
# and configure CLEVER_DB_URL/CLEVER_DB_USER/CLEVER_DB_PASSWORD.
# Typical production: CLEVER_AUTH_REQUIRED=true
```

### 선택적 Direct Proxy 다중 라운드 상호작용

루트 `/mcp`의 Direct Proxy `input_required` 기능은 **기본적으로 비활성화**되어 있습니다. 영구 JDBC 스토리지와 `CLEVER_ENCRYPTION_KEY`를 설정한 후 `CLEVER_DIRECT_PROXY_ENABLED=true` 및 `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true`를 명시적으로 활성화해야 합니다. 비동기 Tasks 설정은 별개입니다. 업스트림 연속 상태는 암호화되며 클라이언트에는 만료 시간이 2분인 일회용 로컬 핸들만 전달됩니다. 핸들은 원래 Tool 인수, 인증 주체, Gateway 버전 및 요청 메서드에 연결되고 매 라운드 새로 발급됩니다. 이미 소비한 핸들이 업스트림 실패 또는 OAuth 401을 만나면 **자동 재시도하지 않습니다**. Tool 상호작용을 처음부터 다시 시작하세요. 업스트림에 비어 있지 않은 `requestState`와 `inputRequests`가 모두 없으면 거부합니다. Virtual Server 및 AppBridge 경로는 지원하지 않습니다.

## 관리 콘솔 및 로그인

서비스 HTTP(S) 주소의 `/console/`로 접속합니다. **웹 UI는 중국어 간체 및 영어만** 지원하며 한국어는 문서로 제공합니다. 언어 설정만 저장하고 Bearer 인증 정보는 페이지 메모리에만 둡니다. RBAC 및 팀 가시성은 서버가 강제 적용합니다.

```text
https://your-clever-host.example/console/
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

## 사용자 및 팀 관리

`/console/`에서 **Identity & Teams**를 선택합니다. **사용자** 탭의 `GET /users`는 플랫폼 관리자에게만 허용됩니다. 사용자 생성은 `POST /users`를 사용하며 서버의 비밀번호 정책을 따릅니다. 새 사용자에게는 **플랫폼 관리자 권한이 자동으로 부여되지 않습니다**. 비밀번호는 브라우저 저장소에 기록하지 않으며 제출 성공과 실패 시 모두 입력 양식에서 제거합니다.

**팀** 탭의 `GET /teams`는 서버가 현재 사용자에게 허용한 팀만 반환합니다. 팀을 만들려면 `POST /teams`와 `teams.create` 권한이 필요하며 권한이 없으면 HTTP 403을 반환합니다. UI는 인가를 우회하지 않습니다. **View members**에서 보이는 팀의 `GET /teams/{id}/members`를 조회합니다. 서버가 `can_manage_members=true`를 반환하는 경우에만 추가/삭제 UI가 표시되며, `POST /teams/{id}/members`와 `DELETE /teams/{id}/members/{user}` 요청에는 해당 팀의 `teams.manage_members` 인가가 다시 적용됩니다. UI에서 지정할 수 있는 역할은 `viewer`, `developer`뿐이며 관리자 권한은 부여할 수 없습니다.

팀 구성원 추가 API는 이번 요청에서 영향을 받은 사용자만 반환합니다. 추가/삭제 요청의 식별자가 다른 사용자의 이름이나 이메일과 충돌하면 불변 사용자 ID를 우선하여 잘못된 계정 변경을 방지합니다. 팀 목록/상세/구성원/외부 대기 구성원 조회는 해당 팀의 `teams.read` 권한까지 확인합니다. 단순한 팀 소속이나 다른 팀의 읽기 권한으로는 조회할 수 없습니다.

**OIDC 외부 대기 구성원:** 팀 구성원 화면에서 **Pending external OIDC members**를 펼치면 `GET /teams/{id}/external-members` 목록이 표시됩니다. `teams.manage_members` 권한이 있을 때만 `POST /teams/{id}/external-members`로 추가하거나 `DELETE /teams/{id}/external-members/{pending}`로 삭제할 수 있습니다. 각 규칙은 신뢰하는 HTTPS issuer와 정확한 대소문자를 보존하는 `sub` 또는 IdP가 `email_verified=true`로 표시한 이메일 중 하나만 연결합니다. 이메일만으로 기존 로컬 사용자를 자동 연결하지 않으며 UI 역할은 `viewer`, `developer`로 제한합니다.

**원자적 팀 역할 교체:** 구성원 목록의 **Change role**은 일반 `viewer`, `developer` 역할만 대상으로 합니다. `PUT /teams/{id}/members/{user}/role` 요청에는 `expected_role`과 `role`이 모두 필요합니다. 역할을 추가만 하는 기존 `POST /teams/{id}/members`와 달리, 동일한 트랜잭션에서 구성원을 잠그고 현재 역할을 확인한 뒤 기존 일반 팀 역할을 제거하고 하나의 새 역할만 지정합니다. 경쟁 상태에서 오래된 예상 역할은 HTTP 409로 거부됩니다. `team_admin`, 다른 팀 및 전역 역할은 변경하지 않습니다. 폐기된 권한은 이후 Session/API Token 요청에서 다시 평가하며 위임 토큰을 재발급해야 할 수 있습니다.

**오래된 역할과 권한 회수:** 역할 변경에서 HTTP 409가 발생하면 오래된 편집 창을 닫고 팀 및 구성원 목록을 다시 읽은 후 재검토하도록 안내합니다. HTTP 403이 발생하면 현재 열린 팀의 구성원 변경 기능을 즉시 비활성화합니다. 팀이 더 이상 보이지 않으면 대화 상자를 닫습니다. **관리자 이관 및 호환성:** `DELETE /teams/{id}/members/{user}`는 마지막 `team_admin`을 제거하려 할 때 **HTTP 409**를 반환합니다. 공개 HTTP API의 의도적인 보안 강화이므로 마지막 관리자 제거에 의존하던 클라이언트는 먼저 역할을 이관해야 합니다. `POST /teams/{id}/admin-transfer`의 JSON 본문에는 `from_user_id`, `to_user_id`를 지정하며 후임자는 기존 팀 구성원이어야 합니다. 떠나는 관리자의 대화형 세션 또는 대화형 플랫폼 관리자만 이관할 수 있으며 API Token은 거부됩니다. 트랜잭션은 팀과 양쪽 구성원 행을 잠그고 후임자에게 `team_admin`을 부여한 후 기존 관리자의 권한을 제거합니다. 기존 일반 역할은 보존하고 일반 역할이 없으면 `viewer`를 부여합니다. 충돌, 비활성 후임자 또는 이미 관리자인 후임자는 HTTP 409를 반환합니다. 기존 Java `IdentityStore.removeTeamMember()`는 내부 호환성을 위해 변경하지 않았습니다.

**GA 보안 변경 — 관리자 역할 부여:** 일반 `POST /teams/{id}/members`, `POST /teams`의 초기 구성원 목록, `POST /teams/{id}/external-members`의 OIDC 대기 구성원은 `viewer` 또는 `developer`만 허용합니다.`team_admin` 또는 기존 별칭 `owner`는 관리자 세션이나 고권한 API Token으로 요청해도 **HTTP 403**으로 거부됩니다. 일괄 요청은 데이터 수정 전에 전체 거부됩니다. 새 팀의 생성자는 기존 `teams.create` 규약에 따라 해당 팀의 초기 `team_admin`이 됩니다. 기존 로컬 사용자를 관리자 역할로 승격하려면 **대화형 플랫폼 관리자**가 별도로 감사되는 `POST /users/{id}/roles`를 사용해야 합니다. API Token을 통한 `platform_admin`/`team_admin` 부여, `is_admin=true` 또는 관리자 `role_assignments`를 포함한 사용자 생성은 불가합니다. 일반 사용자와 일반 역할 자동화는 계속 지원됩니다. **마이그레이션:** 이전 버전에서 저장된 OIDC 대기 `team_admin` 레코드는 기존 매핑 사용자라도 로그인 과정에서 계정 생성이나 권한 적용 전에 차단됩니다.`teams.manage_members` 권한자가 기존 레코드를 삭제하고 일반 역할로 다시 등록한 뒤, 대화형 플랫폼 관리자가 승격을 승인해야 합니다. Java 저장소의 내부 시드 API는 호환성을 위해 유지됩니다.

**비활성 관리자 보호:** 보호된 HTTP 구성원 삭제에서는 `team_admin` 역할 수와 함께 삭제 시점의 **활성화된** 관리자 계정 수를 확인합니다. 비활성화된 예비 관리자는 사용 가능한 후임자로 간주하지 않으며 마지막 활성 관리자를 삭제하면 HTTP 409를 반환합니다. 활성 관리자가 남아 있는 경우 비활성 예비 관리자는 삭제할 수 있습니다. 비활성 관리자만 남은 팀은 대화형 플랫폼 관리자가 이미 팀에 속한 활성 사용자에게 관리자 역할을 이관하여 복구할 수 있습니다. 이는 직접 SQL 상태 변경 또는 기존 Java 내부 삭제 메서드까지 막는 전역 DB 불변 조건은 아닙니다.

### ID 및 API 토큰 보안

ID/API 토큰 관리 응답에는 인증 실패를 포함하여 `Cache-Control: no-store`, `Pragma: no-cache`가 적용됩니다. 사용자가 위임한 API 토큰은 **요청마다** JDBC의 계정 활성 상태, 팀 소속, 역할 권한을 다시 검증합니다. 팀에서 제거하거나 권한을 회수하거나 계정을 비활성화하면 과거 JWT는 만료 전이라도 해당 권한으로 사용할 수 없습니다. 운영자는 영향받은 토큰을 명시적으로 폐기하고 재발급해야 합니다. bootstrap 주체로 발급된 기존 토큰은 bootstrap 관리 자격 증명이 계속 설정된 경우에만 유효합니다. `is_active`는 토큰 카탈로그의 만료/폐기 상태일 뿐 현재 권한을 보장하지 않습니다.

### 대화형 세션 관리

콘솔의 **My Sessions**는 `GET /auth/sessions`를 통해 현재 사용자의 활성 세션만 조회합니다. API는 **대화형 세션 JWT만** 허용하며 API Token 또는 bootstrap 자격 증명은 허용하지 않습니다. 최대 100개를 반환하고 시간 필드는 Unix **초** 단위입니다. `count`는 반환된 레코드 수이며 모든 세션의 총수가 아닙니다. `DELETE /auth/sessions/{sessionId}`로 본인 세션 하나를 폐기하거나 `POST /auth/logout-all`로 본인의 모든 세션을 폐기합니다. 현재 세션을 폐기하면 콘솔은 메모리의 Bearer 자격 증명을 즉시 지웁니다. JWT 및 전체 JTI는 화면이나 브라우저 저장소에 남기지 않습니다.

**팀 검색:** `GET /teams?search_query=engineering`은 현재 호출자가 볼 수 있는 팀만 대상으로 이름 또는 설명에서 대소문자를 구분하지 않고 부분 문자열을 검색합니다(최대 500자). 검색어가 없거나 공백이면 기존 전체 목록을 반환하고, 중복 매개변수·제어 문자·초과 길이는 HTTP 400으로 거부합니다. 검색을 통해 권한이 없는 팀이 노출되지 않습니다. 상위 서비스의 `slug`, 커서 및 `skip`/`limit` 페이지네이션은 아직 지원하지 않으므로 ContextForge 팀 검색과는 **부분 호환** 상태입니다.


## 감사 로그

`/console/`에 로그인한 뒤 **감사 로그** 탭을 엽니다. 이 화면은 읽기 전용이며 서버의 `audit.read` 권한이 필요합니다. 로그인했더라도 권한이 없으면 HTTP 403이 반환됩니다. 사용자 ID, 작업 종류, 성공/실패로 필터링할 수 있습니다. 페이지당 20건은 `/audit?limit=21&offset=0`으로 조회합니다. API의 `count`는 **이번 응답의 항목 수**이며 전체 레코드 수가 아닙니다. 인증 정보를 변경하거나 지우면 기존 목록을 제거하고 진행 중인 요청을 취소합니다. 전체 감사 내보내기에는 별도의 `audit.export` 권한이 필요하며 읽기 전용 화면에서는 제공하지 않습니다.

**JVM RC 비정상 종료 복구 검증:** GA 후보는 데이터가 채워진 MySQL에서 동일한 JVM 배포 파일을 실행하여 Gateway/Tool 영속성과 익명 관리 요청의 HTTP 401을 확인합니다. 확인된 JVM에 `SIGKILL`을 전달하고 동일한 배포 파일을 다시 실행하여 상태와 인가를 재검증합니다. 이 절차는 독립 JVM RC와 이중 배포 RC의 Native 빌드 전에만 실행되며 일상 CI에는 추가되지 않습니다. 버전 간 DB 스키마 다운그레이드 또는 롤백 검증을 대신하지 않습니다.

**레거시 코어 마이그레이션 이력 호환성:** 실제 PostgreSQL/MySQL과 H2 테스트에서 기존 `clever_schema_version`(1–8) 이력을 모듈별 이력으로 안전하게 연결하면서 Gateway/Resource 데이터를 보존하는지 확인합니다. 테스트는 현재 물리 스키마를 사용하므로 **이전 Clever 실행 파일 또는 실제 이전 DB 스키마 업그레이드의 증거가 아닙니다**. 이를 입증하려면 고정된 이전 릴리스와 해당 버전의 DB 백업을 사용한 별도 검증이 필요합니다.

**데이터베이스 다운그레이드 보호:** 시작할 때 현재 로드된 마이그레이션 모듈과 레거시 코어 이력을 검사합니다. 기존 데이터베이스에 이 Clever 바이너리가 인식하지 못하는 마이그레이션 버전이 있으면 추가 DDL 전에 시작을 거부하여 오래된 바이너리가 새 스키마를 잘못 수정하지 못하게 합니다. DB에 이전 마이그레이션 기록이 있지만 현재 배포판에 해당 모듈이 **로드되지 않은 경우에도** 시작을 거부합니다. 해당 모듈을 복원하거나 테스트된 데이터/스키마 해제 절차를 적용해야 하며, 마이그레이션 기록을 직접 삭제해 우회해서는 안 됩니다. 자동 롤백이나 백업 복원을 제공하는 기능이 아니므로 실제 롤백에는 검증된 백업과 버전별 복원 절차가 필요합니다.

**RC MySQL 논리 백업 복원 검증:** JVM 비정상 종료 복구 이후 데이터가 채워진 테스트 MySQL 스키마를 일시 백업하고 **별도의 임시 스키마**로 복원합니다. 동일한 JVM 후보를 한 번만 실행해 Gateway/Tool 영속성과 익명 관리 요청 HTTP 401을 다시 확인합니다. 기밀 정보가 포함될 수 있는 SQL 덤프는 CI Runner 임시 디렉터리에서만 사용하며 배포 아티팩트로 업로드하지 않습니다. 이 검증은 **동일 버전 MySQL 논리 백업 복원**에 한정되며 버전 간 업그레이드/롤백 또는 PostgreSQL 복원 검증을 의미하지 않습니다.

**첫 GA의 업그레이드 범위:** Clever에는 이전에 정식 배포된 버전이 없으므로 미공개 Draft에서 업그레이드하는 검증은 첫 GA의 필수 조건이 아닙니다. 향후 버전 간 업그레이드를 지원하려면 정식 배포된 이전 버전과 대표적인 지원 대상 원본 스키마를 검증해야 합니다.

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

## 관련 기술 문서

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge capability baseline](../../CONTEXTFORGE_V1_0_11_PARITY.md)
