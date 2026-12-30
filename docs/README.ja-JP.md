# Clever ドキュメント

**言語:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

**プロジェクト概要：** [README](../README.ja-JP.md)。

**ライセンス：** [Apache-2.0 AND Anti-996](LICENSE_POLICY.md) — Clever が権利を持つ著作物には両方の条件が適用されます。[LICENSE](../LICENSE) を参照。

本ページは、現在のプロジェクトドキュメントへの**単一のナビゲーション入口**です。リポジトリのルートで継続管理する Markdown の入口は `README.md`、各 `README.<locale>.md` 訳、`AGENTS.md` です。過去の日次開発メモ、作業ツリーの復元一覧、パッチの記録は[開発履歴アーカイブ](archive/development-history.md)に要約し、現在の技術仕様とは扱いません。

## 推奨する閲覧順

| 知りたい内容 | 正本ドキュメント |
| --- | --- |
| 過去のソース評価（2026-11-15）と検証範囲 | [CURRENT_STATE.md](CURRENT_STATE.md) |
| コンポーネントとプロトコルのアーキテクチャ | [ARCHITECTURE.md](ARCHITECTURE.md) |
| 本番設定と設定例 | [CONFIGURATION.md](CONFIGURATION.md) |
| OAuth、OIDC、アウトバウンド通信の信頼ポリシー | [OAUTH_SECURITY.md](OAUTH_SECURITY.md) |
| データベースバックエンドと永続化された Task 状態 | [STORAGE.md](STORAGE.md) |
| 委任された Workload ID と監査 | [WORKLOAD_IDENTITY_PROPAGATION.md](WORKLOAD_IDENTITY_PROPAGATION.md) |
| メトリクス、トレーシング、監査ログの保持 | [OPERATIONS.md](OPERATIONS.md) |
| 通知 outbox の性能に関する判断根拠 | [NOTIFICATION_OUTBOX_PERFORMANCE.md](NOTIFICATION_OUTBOX_PERFORMANCE.md) |
| ContextForge との比較（互換性認証ではない） | [COMPATIBILITY.md](COMPATIBILITY.md) |
| AISIX OSS の LLM 移行時の確認項目と検証結果 | [ソースコード比較表](llm-aisix-matrix/README.md) |
| Native Image のエンジニアリング制約 | [NATIVE_IMAGE.md](NATIVE_IMAGE.md) |

## リリースと検証

- [JVM GA 検証手順](jvm-ga.md) — GraalVM 25 shaded JAR の厳密な候補成果物に対する独立した検証根拠。
- [Native Image GA 検証手順](release-candidate.md) — Native バイナリと QUIC/HTTP/3 ランタイムに対する独立した厳格な検証。
- [過去の開発履歴](archive/development-history.md) — 設計判断やソース復元の背景を保存したもので、**現在の QA 報告ではありません**。
- [エージェント／コントリビューターの規則](../AGENTS.md) — プロジェクトのエージェントが参照できるようルートに置きます。

## 追加の統合ガイド

- [アーキテクチャ概要とレビュー](architecture/OVERVIEW.md) / [JVM 優先のメインライン計画](development/MAINLINE.md).
- [配布物とランチャー](../distribution/README.md), [日本語運用ガイド](guide/ja-JP/README.md), [サードパーティのリリース整合性](GA_RELEASE_LEGAL_GATE.md).
- [JVM 負荷検証の根拠](JVM_LOAD_EVIDENCE.md) / [日付付き ContextForge v1.0.11 監査](CONTEXTFORGE_V1_0_11_PARITY.md).
- [MCP の過去の診断](archive/mcp-diagnostics-2026-11-21.md) — 2026-11-21 の調査要約と完全なレポートの取得方法。
- 設計：[MCP データプレーン](MCP_DATA_PLANE_DESIGN_REVIEW.md)、[単一ディスパッチ](LOCAL_TOOL_SINGLE_DISPATCH_DESIGN.md)、[プロバイダー間関連付けの保護](SERVER_ASSOCIATION_PROVIDER_FENCE_DESIGN.md)、[HTTP マルチプロトコルのレビュー](HTTP_MULTIPROTOCOL_REFERENCE_REVIEW_2026-11-21.md)。
- [MCP と LLM のベンチマークレポート](benchmarks/README.ja-JP.md)にスループット、テールレイテンシ、測定条件とデータの出典を掲載しています。
- 性能：[ベースラインと測定手順](MCP_PERFORMANCE_BASELINE_2026-11-20.md)、[2 CPU / 2 GiB 計画](MCP_2C2G_BENCHMARK_PLAN_2026-11-21.md)、[2026-11-24 の測定と分析](benchmarks/README.ja-JP.md#historical-diagnostics)。ベンチマークの生データはリポジトリに含まれません。
- 運用と対象範囲：[メトリクス](GATEWAY_METRICS.md)、[スナップショットのシャドーモード](snapshot-shadow.md)、[コンソール受け入れ](CONSOLE_PARITY_STATUS.md)、[外部 Bearer プロファイル案](architecture/external-bearer-auth-profiles.md)。

## 文書の保守基準

1. **コードとワークフローを正とします。** `pom.xml`、`CleverConfig.java`、本番コード、`.github/workflows/` がチェックアウトしたコミットの実装を定義します。動作、設定、バージョン、リリース条件を変更する際は**同じ PR**で該当ドキュメントを更新してください。
2. **検証成功や GA 状態を推測しません。** *ソースに実装済み*、*テストでカバー*、*厳密な SHA で合格*、*未マージの PR*、*GA 昇格済み*を区別します。静的チェックだけでは Native ランタイムを証明できず、未マージ PR の機能は `main` にありません。
3. **事実ごとに正本を一つにします。** コマンドや設定は CONFIGURATION、アーキテクチャは ARCHITECTURE、進捗や証拠不足は CURRENT_STATE、リリース検証は各手順書を参照してください。長文を複製せずリンクします。
4. **日付入りの進捗メモを乱立させません。** 過去の要約は `docs/archive/` に置き、過去の正確なスナップショットやパッチは Git 履歴を使います。ルートに `DEV_PROGRESS_*`、`CHECKPOINT_*`、復元関連 Markdown を増やしません。
5. **レビューしやすい文書にします。** 短い節、具体的なソース／テスト参照、相対 Markdown リンクを使い、認証情報や環境固有の秘密を含めません。競合する仕様書を増やさず正本を更新してください。
6. **README の四言語を同期します。** ルート README と本索引は英語・簡体字中国語・韓国語・日本語で提供します。英語原文を変更する際は同じ PR で翻訳、切替リンク、コマンド、バージョン、リンク先、GA の注意書きを更新してください。詳細技術仕様は複製せず英語の正本にリンクします。

**更新時点：** CURRENT_STATE は記載されたソースコミットに対する日付付き評価であり、**リアルタイム CI ダッシュボードではありません**。現在の状態は候補 SHA に対応するワークフローを確認し、基準が変わったら評価を更新してください。
