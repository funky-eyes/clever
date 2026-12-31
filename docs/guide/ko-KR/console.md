# Clever 콘솔 사용 가이드

`/console/`에 로그인하면 **Get started**에 현재 자격 증명으로 조회할 수 있는 화면이 표시됩니다. 다른 화면으로 이동한 뒤에는 같은 브라우저에서 MCP Services가 먼저 열립니다. 사이드바에서 언제든 다시 열 수 있습니다.

영어 UI에서 가상 데이터로 촬영한 화면입니다. 중국어 간체도 지원합니다. 실제 주소로 바꿔 사용하세요. 서버는 작업마다 권한을 확인합니다. [배포 가이드](README.md)

![시작 화면](../images/start-en.png)

<a id="models"></a>

## 모델 요청 라우팅

1. **LLM gateway**를 엽니다. 관리자는 **Platform catalog → Providers**에서 어댑터를 고르고 기본 주소와 공급자 키를 설정합니다. 팀 설정은 **Team access**에서 팀을 먼저 선택하세요. 자체 공급자가 없으면 관리자가 허용한 모델을 사용합니다.

![공급자 목록](../images/llm-en.png)

2. **Model aliases**에서 `support-chat`을 기본 공급자의 `atlas-chat`에 연결합니다. 클라이언트에는 별칭을 지정합니다.

![팀 모델 별칭](../images/llm-models-en.png)

3. `support-chat`의 **Routing policy**에서 **Ordered failover**를 고르고 예비 공급자의 `atlas-chat-dr`을 추가합니다. 전환 횟수를 1로 제한하고 재시도 상태에 429를 추가합니다. 기본 공급자가 제한한 요청 중 재시도 가능한 요청만 전환됩니다. 플랫폼 관리 별칭은 플랫폼 카탈로그에서 수정합니다.

![전환 및 재시도 조건](../images/llm-routing-en.png)

4. 활성화된 팀 Responses 별칭 `code-review`에서 **Client setup**을 열면 Codex 명령을 볼 수 있습니다. Anthropic 어댑터의 Chat 별칭에는 Claude Code 명령이 표시됩니다. 주소를 확인하고 **Caller tokens**에서 별칭을 허용한 뒤 한 번만 표시되는 토큰을 안전하게 저장하세요. 명령 실행 후 입력 메시지에 토큰을 붙여 넣습니다.

![Codex 설정](../images/llm-client-en.png)

![호출자 토큰](../images/llm-callers-en.png)

<a id="budget"></a>

## 할당량, 예산 및 사용량 확인

**Quotas**에서 `support-chat`을 선택합니다. 예시는 분당 요청 120건과 토큰 60,000개를 허용합니다. **Spend & budgets**에서 팀, 통화, 기간, 시간대와 단가를 확인하세요. 일일 예산 100달러에서 추정 비용 31.20달러와 보류액 0.80달러를 빼면 68.00달러가 남습니다.

![모델 한도](../images/llm-quotas-en.png)

![팀 비용과 예산](../images/llm-budget-en.png)

`support-chat` 사용 권한이 있는 토큰으로 [Python 예제](README.md#llm-start)를 실행합니다. **Usage**에서 요청 수와 시도 횟수를 비교하고 첫 번째 요청에서 출력된 `x-clever-request-id`를 **Explain routing**에 붙여 넣으세요. 예시에서는 첫 시도가 제한되고 두 번째에 `provider-backup`이 성공했습니다.

![요청 및 시도 횟수](../images/llm-usage-en.png)

![공급자 선택 과정 추적](../images/llm-explain-en.png)

<a id="mcp"></a>

## MCP 서비스 등록

1. MCP Services에서 등록을 선택하고 이름과 실제 업스트림 MCP 엔드포인트를 입력합니다.
2. Streamable HTTP, 모드와 공개 범위를 선택합니다. Catalog는 업스트림 도구·리소스·프롬프트를 검색해 저장하고 Direct Proxy는 업스트림으로 직접 전달합니다. 생성 후 모드는 변경할 수 없습니다.
3. 업스트림에 필요한 인증과 헤더를 설정해 저장합니다. Catalog 서비스는 Discover로 기능을 검색하고 결과를 확인합니다. 실제 비밀 정보는 이미지나 문서에 넣지 마세요.

![등록된 서비스](../images/gateways-en.png)

![Example Weather 등록](../images/gateway-register-en.png)

`Example Weather` 행의 **Discover**를 클릭하고 도구 목록에서 `city_forecast`를 찾습니다. 표시되지 않으면 주소, 인증 및 공개 범위를 확인하세요.

![검색된 city_forecast](../images/discovery-en.png)

## MCP 가상 서비스 생성

1. 업스트림 서비스를 등록하고 검색하거나 로컬 도구를 준비합니다. MCP Virtual Services에서 생성을 선택합니다.
2. 이름, 설명, 공개 범위를 입력하고 활성화합니다. 팀 범위라면 팀 ID를 입력합니다.
3. MCP 서비스 또는 로컬 항목을 선택하고 공개할 도구 등을 선택한 뒤 저장합니다. 권한이 있는 A2A 및 gRPC 항목도 선택할 수 있습니다.
4. 목록에서 활성 상태를 확인하고 필요한 권한과 범위가 있는 자격 증명으로 `/servers/{id}/mcp`에 연결합니다. 연결은 개별적으로 관리하며 현재 사용자에게 보이는 항목만 표시됩니다.

![가상 서비스 목록](../images/servers-en.png)

![도시 예보 도구 선택](../images/server-create-en.png)

**Support Demo**로 범위를 제한한 자격 증명에 `servers.use`, `tools.read`, `tools.execute`를 부여합니다. 가상 서비스의 `tools/list`에 `city_forecast`만 보이는지 확인한 뒤 `tools/call`로 응답을 검사합니다.

<a id="openapi"></a>

## REST 작업을 도구로 변환하기

**Tools, Resources & Prompts → Tools**에서 **Import OpenAPI**를 선택합니다. JSON과 기본 URL을 입력하고 **Preview**를 누릅니다. 예시의 `GET /stock`은 `lookupStock`을 생성합니다. 미리 보기는 저장하지 않습니다. 작업과 경고를 확인한 후 가져오고 읽기 작업만 가상 서비스에 연결해 결과를 확인합니다.

![재고 도구 미리 보기](../images/openapi-preview-en.png)

## 다른 메뉴 살펴보기

### 개요

인스턴스 상태와 Prometheus 지표를 보고 데이터베이스 준비 상태는 따로 확인합니다.

![개요](../images/overview-en.png)

### A2A 에이전트

호출 전 주소와 프로토콜 버전 및 인증 방식을 확인합니다.

![A2A 에이전트](../images/a2a-en.png)

### gRPC 서비스

대상과 TLS를 설정하고 사용 가능한 단항 메서드를 찾습니다.

![gRPC 서비스](../images/grpc-en.png)

### 도구

입력 스키마와 출처를 확인합니다. 로컬 항목은 여기서, 검색된 항목은 원본에서 수정합니다.

![도구](../images/catalog-en.png)

### 리소스

공유하기 전에 Support Handbook의 URI를 확인합니다.

![리소스](../images/catalog-resources-en.png)

### 프롬프트

사용 전 `summarize_ticket`의 인수를 확인합니다.

![프롬프트](../images/catalog-prompts-en.png)

### MCP 카탈로그

분류나 제공자별로 필터링하고 등록 여부를 확인합니다.

![MCP 카탈로그](../images/registry-en.png)

### API 토큰

대화형 세션에서 범위를 제한해 발급하고 한 번 표시되는 값을 보관합니다. 사용하지 않는 토큰은 취소합니다.

![API 토큰](../images/tokens-en.png)

### 워크로드 ID

팀과 가상 서비스 범위를 제한한 뒤 자격 증명을 발급합니다.

![워크로드 ID](../images/workloads-en.png)

### 루트

현재 프로세스에서만 유지되며 재시작하면 삭제됩니다.

![루트](../images/roots-en.png)

### 플러그인

팀 연결을 바꾸기 전에 전체 활성화 상태, 훅 및 실행 모드를 확인합니다.

![플러그인](../images/plugins-en.png)

### 가져오기 및 내보내기

내보낸 파일을 보호하고 충돌 정책을 미리 확인합니다. 일부 항목만 적용될 수 있습니다.

![가져오기 및 내보내기](../images/import-export-en.png)

### 비밀번호 변경

로컬 비밀번호를 변경하면 기존 세션이 취소됩니다. 다시 로그인하세요.

![비밀번호 변경](../images/password-en.png)

### 감사 기록

작업과 결과로 필터링한 후 사용자, 리소스 및 시간을 확인합니다.

![감사 기록](../images/audit-en.png)

### 팀

역할을 지정하기 전에 대상 팀의 구성원을 확인합니다.

![팀](../images/identity-en.png)

### 사용자

플랫폼 관리자만 이 목록에서 계정 상태를 확인할 수 있습니다.

![사용자](../images/identity-users-en.png)

### 내 세션

마스킹된 ID로 확인합니다. 현재 세션을 취소하면 로그아웃됩니다.

![내 세션](../images/sessions-en.png)
