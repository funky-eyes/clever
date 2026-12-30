# Clever 문서

**언어:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**프로젝트 개요:** [README](../README.ko-KR.md).

**라이선스:** [Apache-2.0 AND Anti-996](LICENSE_POLICY.md) — Clever 자체 저작물에는 두 조건이 모두 적용됩니다. [LICENSE](../LICENSE) 참고.

## 권장 읽기 순서

| 필요한 정보 | 기준 문서 |
| --- | --- |
| 구성 요소와 프로토콜 아키텍처 | [ARCHITECTURE.md](ARCHITECTURE.md) |
| 운영 설정과 예제 | [CONFIGURATION.md](CONFIGURATION.md) |
| OAuth, OIDC 및 아웃바운드 네트워크 신뢰 정책 | [OAUTH_SECURITY.md](OAUTH_SECURITY.md) |
| 데이터베이스 백엔드와 영속적인 Task 상태 | [STORAGE.md](STORAGE.md) |
| 위임된 Workload ID 및 감사 | [WORKLOAD_IDENTITY_PROPAGATION.md](WORKLOAD_IDENTITY_PROPAGATION.md) |
| 메트릭, 추적 및 감사 보존 | [OPERATIONS.md](OPERATIONS.md) |
| 알림 outbox 성능 의사결정 근거 | [NOTIFICATION_OUTBOX_PERFORMANCE.md](NOTIFICATION_OUTBOX_PERFORMANCE.md) |
| ContextForge 비교(동등성 인증 아님) | [COMPATIBILITY.md](COMPATIBILITY.md) |
| AISIX OSS LLM 이전 시 확인 사항과 검증 결과 | [소스 코드 비교표](llm-aisix-matrix/README.md) |
| Native Image 엔지니어링 불변 조건 | [NATIVE_IMAGE.md](NATIVE_IMAGE.md) |

## 릴리스 및 검증

- [JVM GA 검증 가이드](jvm-ga.md) — GraalVM 25 shaded JAR의 정확한 후보 산출물에 대한 별도 검증 근거.
- [Native Image GA 검증 가이드](release-candidate.md) — Native 바이너리 및 QUIC/HTTP/3 런타임에 대한 독립적인 엄격한 검증.
- [에이전트/기여자 규칙](../AGENTS.md) — 프로젝트 에이전트가 읽을 수 있도록 루트에 유지합니다.

## 추가 통합 가이드

- [JVM 우선 메인라인 계획](development/MAINLINE.md)
- [배포 패키지 및 런처](../distribution/README.md), [한국어 운영 가이드](guide/ko-KR/README.md), [서드파티 릴리스 무결성](GA_RELEASE_LEGAL_GATE.md).
- [JVM 부하 검증 근거](JVM_LOAD_EVIDENCE.md)
- [MCP 데이터 플레인](MCP_DATA_PLANE_DESIGN_REVIEW.md) 및 [공급자 간 연결 설계](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md)
- [MCP 및 LLM 벤치마크 보고서](benchmarks/README.ko-KR.md) 및 [측정 방법](../benchmark/README.md)
- 운영과 범위: [지표](GATEWAY_METRICS.md), [스냅샷 섀도 모드](snapshot-shadow.md), [콘솔 검증](CONSOLE_PARITY_STATUS.md), [외부 Bearer 프로파일 제안](architecture/external-bearer-auth-profiles.md).

## 문서 유지보수 기준

1. **코드와 워크플로가 기준입니다.** `pom.xml`, `CleverConfig.java`, 실제 코드 및 `.github/workflows/`가 체크아웃한 커밋의 구현을 정의합니다. 동작, 설정, 버전 또는 릴리스 관문이 바뀌면 **같은 PR**에서 해당 문서를 수정하세요.
2. **검증 성공이나 GA 상태를 추정하지 마세요.** *소스에 구현됨*, *테스트로 커버됨*, *정확한 SHA에서 통과*, *병합 대기 PR*, *GA 승격됨*을 구분하세요. 정적 검사는 Native 런타임을 증명하지 않으며 병합되지 않은 PR 기능은 `main`에 포함되지 않습니다.
3. **정보마다 기준 문서를 하나만 유지하세요.** 명령과 설정은 CONFIGURATION, 시스템 구조는 ARCHITECTURE, 검증 기준은 각 릴리스 가이드에 작성하고 다른 곳에서는 링크하세요.
4. **이전 버전은 Git 기록에서 확인하세요.** 일일 진행 상황, 패치, 작업 트리 복구 메모는 문서에 추가하지 마세요.
5. **리뷰 가능한 문서를 유지하세요.** 짧은 절, 구체적인 소스/테스트 참조, 상대 Markdown 링크를 사용하고 자격 증명과 환경별 비밀을 포함하지 마세요. 충돌하는 두 번째 명세 대신 기준 문서를 수정하세요.
6. **README 네 언어를 동기화하세요.** 루트 README와 이 문서 목록은 영어, 중국어 간체, 한국어, 일본어로 제공됩니다. 영어 원문을 변경할 때 같은 PR에서 번역, 언어 선택 링크, 명령, 버전, 링크 대상 및 GA 단서를 갱신하세요. 상세 기술 명세는 복제하지 말고 영어 기준 문서로 링크하세요.

**검증 결과는 해당 후보 커밋에서 실행한 워크플로를 기준으로 확인하세요.**
