# Clever 문서

**언어:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**프로젝트 개요:** [README](../README.ko-KR.md).

**라이선스:** [Apache-2.0 AND Anti-996](LICENSE_POLICY.md) — Clever 자체 저작물에는 두 조건이 모두 적용됩니다. [LICENSE](../LICENSE) 참고.

이 페이지는 현재 프로젝트 문서의 **단일 탐색 진입점**입니다. 저장소 루트에는 유지보수하는 Markdown 진입점으로 `README.md`, `README.<locale>.md` 번역 및 `AGENTS.md`를 둡니다. 과거 일별 개발 메모, 작업 트리 복구 목록 및 패치 덤프는 [개발 기록 보관소](archive/development-history.md)에 요약했으며 현재 기술 명세가 아닙니다.

## 권장 읽기 순서

| 필요한 정보 | 기준 문서 |
| --- | --- |
| 과거 소스 평가(2026-11-15) 및 검증 범위 | [CURRENT_STATE.md](CURRENT_STATE.md) |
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
- [과거 개발 타임라인](archive/development-history.md) — 보관된 의사결정과 소스 복구 배경이며 **현재 QA 보고서가 아닙니다**.
- [에이전트/기여자 규칙](../AGENTS.md) — 프로젝트 에이전트가 읽을 수 있도록 루트에 유지합니다.

## 추가 통합 가이드

- [아키텍처 개요 및 검토](architecture/OVERVIEW.md) / [JVM 우선 메인라인 계획](development/MAINLINE.md).
- [배포 패키지 및 런처](../distribution/README.md), [한국어 운영 가이드](guide/ko-KR/README.md), [서드파티 릴리스 무결성](GA_RELEASE_LEGAL_GATE.md).
- [JVM 부하 검증 근거](JVM_LOAD_EVIDENCE.md) / [날짜가 명시된 ContextForge v1.0.11 감사](CONTEXTFORGE_V1_0_11_PARITY.md).
- [MCP 과거 진단](archive/mcp-diagnostics-2026-11-21.md) — 2026-11-21 조사 요약과 전체 보고서 조회 방법.
- 설계: [MCP 데이터 플레인](MCP_DATA_PLANE_DESIGN_REVIEW.md), [단일 디스패치](LOCAL_TOOL_SINGLE_DISPATCH_DESIGN.md), [공급자 간 연결 보호](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md), [HTTP 다중 프로토콜 검토](HTTP_MULTIPROTOCOL_REFERENCE_REVIEW_2026-11-21.md).
- [MCP 및 LLM 벤치마크 보고서](benchmarks/README.ko-KR.md)에서 처리량, 꼬리 지연 시간, 측정 조건과 데이터 출처를 확인할 수 있습니다.
- 성능: [기준선과 측정 절차](MCP_PERFORMANCE_BASELINE_2026-11-20.md), [2 CPU / 2 GiB 계획](MCP_2C2G_BENCHMARK_PLAN_2026-11-21.md), [2026-11-24 측정과 프로파일링](benchmarks/README.ko-KR.md#historical-diagnostics). 원시 벤치마크 데이터는 저장소에 포함되지 않습니다.
- 운영과 범위: [지표](GATEWAY_METRICS.md), [스냅샷 섀도 모드](snapshot-shadow.md), [콘솔 검증](CONSOLE_PARITY_STATUS.md), [외부 Bearer 프로파일 제안](architecture/external-bearer-auth-profiles.md).

## 문서 유지보수 기준

1. **코드와 워크플로가 기준입니다.** `pom.xml`, `CleverConfig.java`, 실제 코드 및 `.github/workflows/`가 체크아웃한 커밋의 구현을 정의합니다. 동작, 설정, 버전 또는 릴리스 관문이 바뀌면 **같은 PR**에서 해당 문서를 수정하세요.
2. **검증 성공이나 GA 상태를 추정하지 마세요.** *소스에 구현됨*, *테스트로 커버됨*, *정확한 SHA에서 통과*, *병합 대기 PR*, *GA 승격됨*을 구분하세요. 정적 검사는 Native 런타임을 증명하지 않으며 병합되지 않은 PR 기능은 `main`에 포함되지 않습니다.
3. **사실마다 하나의 기준 문서만 유지하세요.** 명령과 설정은 CONFIGURATION, 아키텍처는 ARCHITECTURE, 진행 상태와 증거 공백은 CURRENT_STATE, 릴리스 검증은 각 가이드에 둡니다. 문단을 복제하지 말고 링크하세요.
4. **날짜별 진행 문서를 남발하지 마세요.** 과거 요약은 `docs/archive/`에 두고 정확한 이전 스냅샷/패치는 Git 기록을 사용하세요. 루트에 `DEV_PROGRESS_*`, `CHECKPOINT_*` 또는 복구 관련 Markdown을 새로 만들지 마세요.
5. **리뷰 가능한 문서를 유지하세요.** 짧은 절, 구체적인 소스/테스트 참조, 상대 Markdown 링크를 사용하고 자격 증명과 환경별 비밀을 포함하지 마세요. 충돌하는 두 번째 명세 대신 기준 문서를 수정하세요.
6. **README 네 언어를 동기화하세요.** 루트 README와 이 문서 목록은 영어, 중국어 간체, 한국어, 일본어로 제공됩니다. 영어 원문을 변경할 때 같은 PR에서 번역, 언어 선택 링크, 명령, 버전, 링크 대상 및 GA 단서를 갱신하세요. 상세 기술 명세는 복제하지 말고 영어 기준 문서로 링크하세요.

**최신성:** CURRENT_STATE는 명시된 소스 커밋을 기준으로 날짜가 붙은 평가이며 **실시간 CI 대시보드가 아닙니다**. 실제 결과는 정확한 후보 SHA의 워크플로를 확인하고 기준선이 바뀌면 평가를 갱신하세요.
