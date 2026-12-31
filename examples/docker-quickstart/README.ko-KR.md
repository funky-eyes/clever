# Docker로 로컬에서 Clever 체험하기

> **Clever 0.4.0 JVM** · 정식 패키지가 공개되고 체크섬이 확인되면 시작 스크립트를 0.4.0으로 전환합니다. 그전까지 기본 데모에서는 스크립트에 고정된 공개 빌드를 사용합니다.

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

Clever **JVM** 배포 패키지를 임시 인메모리 데이터베이스, 자동 생성된 관리자 비밀번호, 로컬 MCP 테스트 서버와 함께 실행합니다. 일회용 데모로, 호스트에 Java를 설치하거나 외부 데이터베이스 또는 모델 제공업체 계정을 준비할 필요가 없습니다.

## 사전 준비

- Unix 소켓으로 연결하는 로컬 Docker 컨텍스트 및 Docker Engine **28 이상**. POSIX 셸과 `sha256sum` 또는 `shasum` 중 하나도 필요합니다.
- 이 저장소를 체크아웃하고, 인터넷에 연결되어 있으며, 호스트의 TCP 포트 6011이 비어 있어야 합니다. 두 실행 방식 모두 로컬에서 이미지를 빌드합니다.
- `--candidate`는 로컬 압축 파일의 매니페스트를 읽기 위해 gzip을 지원하는 `tar`와 `awk`를 사용합니다. 기본 실행 방식은 `curl`로 지정된 공개 배포본을 내려받습니다. 아래 포트 확인에도 `curl`이 필요합니다.
- 선택 사항: 아래 자동 확인을 실행하려면 호스트에 Python 3가 필요합니다. 표준 라이브러리만 사용합니다.

Docker 28 이전 버전에서는 루프백 주소에 공개한 포트에 같은 네트워크 세그먼트의 다른 호스트가 접근할 수 있습니다. 실행 스크립트는 이전 버전과 원격 Docker 컨텍스트를 거부합니다. [Docker 포트 공개 문서](https://docs.docker.com/engine/network/port-publishing/)를 참고하세요.

## 시작하기

Linux x86-64에서 검토를 마친 **0.4.0 JVM 출시 후보**를 사용하려면 승인된 검증 기록에서 압축 파일의 SHA-256 값을 확인하고 `REVIEWED_SHA256`에 설정하세요. 아래 명령은 로컬 파일과 매니페스트를 확인한 후 `clever-local-demo:0.4.0` 이미지를 빌드합니다. 두 실행 방법 중 하나만 선택하세요.

```sh
./examples/docker-quickstart/run.sh --candidate ./clever-0.4.0-jvm-linux-amd64.tar.gz "$REVIEWED_SHA256"
```

스크립트에 고정된 공개 빌드를 실행하려면 아래 명령을 사용하세요.

```sh
./examples/docker-quickstart/run.sh
```

기본 실행 방식에서는 내려받은 아카이브의 SHA-256을 검증하고 로컬 이미지 `clever-local-demo:published`를 빌드한 뒤 포그라운드에서 시작합니다. 첫 빌드에는 시간이 걸릴 수 있습니다. `Clever local demo ready`가 표시될 때까지 기다리세요. Docker 호스트에서 공개되는 주소는 **`127.0.0.1:6011`뿐**입니다. Docker가 포트를 전달할 수 있도록 Clever는 컨테이너의 인터페이스에서 수신합니다. Docker 데몬 또는 컨테이너 네트워크에 접근할 수 있는 다른 프로세스는 여전히 컨테이너에 접속할 수 있습니다. 신뢰할 수 있는 로컬 머신에서만 사용하고 공유 호스트나 운영 환경에서는 실행하지 마세요.

## 에이전트로 재고 조회하기

준비 완료 메시지가 표시되면 다른 터미널에서 아래 명령을 실행하세요. 데모는 두 개의 REST 작업을 가져옵니다. 한 시간 동안 유효한 워크로드 자격 증명으로 조회 도구만 제공하는 가상 MCP 서버 하나에 접근할 수 있습니다.

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

```text
Reader tools/list: check_inventory
check_inventory: {"item": "notebook", "available": 12, "writes": 0}
reserve_item: excluded (-32602) | root /mcp: HTTP 403 | inventory writes: 0
```

스크립트는 두 요청이 거부되기 전후의 재고를 확인하며 로컬 서비스가 실제 쓰기 횟수를 기록합니다. 이 제한은 해당 워크로드에만 적용되므로 관리자는 루트 경로를 통해 예약할 수 있습니다. 자격 증명을 갱신하려면 데모를 다시 시작하세요. [MCP Inspector 재현 방법(영어)](INVENTORY.md).

## 공개 포트 확인 및 로그인

두 번째 터미널에서 다음 명령을 실행합니다.

```sh
curl -fsS http://127.0.0.1:6011/health
docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password
```

[로컬 콘솔](http://127.0.0.1:6011/console/)을 열고 사용자 이름 `admin`과 출력된 비밀번호로 로그인합니다. 비밀번호는 컨테이너를 시작할 때마다 생성되며 컨테이너 안에 권한이 0600인 파일로 저장됩니다. **컨테이너 로그에는 출력되지 않습니다.** Docker 관리자가 읽을 수 있으므로 다른 곳에서 재사용하거나 공유하지 마세요.

## 호스트에서 MCP 호출하기

데모를 실행한 채로 두 번째 터미널에서 **Docker 호스트**의 저장소 루트에서 데모를 시작할 때와 동일한 Docker 컨텍스트로 다음 명령을 실행합니다.

```sh
python3 examples/docker-quickstart/smoke.py
```

이 확인 스크립트는 `docker exec`로 임시 비밀번호를 읽지만 출력하지 않습니다. 로그인과 MCP 도구 호출은 컨테이너 내부가 아니라 호스트에서 `127.0.0.1:6011`을 통해 보내는 HTTP 요청입니다. 도구 결과에 `Hello from Clever!`가 포함되어야 합니다.

호스트에 Python 3가 없거나 포트 전달 문제와 게이트웨이 문제를 구분하려면 **컨테이너 내부**에서 확인할 수 있습니다.

```sh
docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call
```

이 대체 방법은 Docker 내부의 게이트웨이와 테스트 서버만 확인합니다. 호스트에서 공개 포트로 MCP 도구를 호출할 수 있는지는 검증하지 않습니다.

Clever가 시작하고 테스트 업스트림이 등록되고 첫 인증된 `tools/call`이 성공할 때까지 컨테이너 상태 검사는 정상으로 바뀌지 않습니다. 이 테스트 서버는 모의 서비스이므로 외부 MCP 서버와의 호환성을 보장하지 않습니다. 업스트림 두 개를 사용하는 예는 [첫 MCP 요청](../mcp-first-request/README.md)을 참고하세요.

## 중지 및 운영 환경에서 사용하기

첫 터미널에서 Ctrl-C를 누르거나 `docker stop clever-local-demo`를 실행합니다. `--rm` 옵션으로 컨테이너가 제거되며 인메모리 데이터베이스, 임시 비밀번호 및 자격 증명은 사라집니다. Docker 로깅 드라이버는 전달된 로그를 보관할 수 있습니다. 로컬에서 빌드한 이미지는 캐시에 남습니다. 이미지를 삭제하려면 출시 후보는 `docker image rm clever-local-demo:0.4.0`, 기본 배포본은 `docker image rm clever-local-demo:published`를 실행하세요.

데모에는 평문 HTTP, 임시 H2 데이터베이스, 루프백 업스트림 허용 목록, 기본값과 다른 워밍업 설정이 사용됩니다. 운영 설정을 실수로 사용하지 않도록 상속한 `CLEVER_*` 설정은 무시합니다. 운영용 이미지나 배포 가이드가 아닙니다. 영구 저장소, TLS 및 운영 설정은 [배포 설정](../../docs/CONFIGURATION.md)과 [배포 패키지 가이드](../../distribution/README.md)를 참고하세요.
