# Clever

**言語:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever は Java 25 / Netty ベースの AI・MCP ゲートウェイです。JDBC ベースのコントロールプレーンと MCP `2026-07-28` のデータプレーンを備え、Redis の実行時依存を必要としない ContextForge 型のゲートウェイ用途を想定しています。

**リリース状況：** `0.3.42` のソースツリーは開発／リリース候補のベースラインであり、**GA リリースとして宣言されていません**。JVM JAR と Native Image は、それぞれ対象コミットの厳密な成果物に対して独立した検証が必要です。[現在の状態](docs/CURRENT_STATE.md)と[リリース・検証](docs/README.ja-JP.md#リリースと検証)を参照してください。

## クイックスタート

**GraalVM JDK 25**（CI は GraalVM 25.4 系列）と Maven を使用してください。Maven のマルチモジュールビルドは `--release 25` でコンパイルします。

毎回環境変数を設定せずにログインを構成するには、`distribution/conf/clever.properties.example` を作業ディレクトリの `application.properties` にコピーし、`clever.jwt.secret`、`clever.bootstrap.admin.username`、`clever.bootstrap.admin.password` を設定します。環境変数はファイルより優先されます。

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42.jar
```

設定なしで使える H2 データベースは**開発専用**です。本番デプロイ時はデータベース、暗号化キー、認証情報、TLS を明示的に設定してください。[設定](docs/CONFIGURATION.md)と[ストレージ](docs/STORAGE.md)を参照し、開発インスタンスを本番サービスとして公開しないでください。

## リポジトリの構成

| Module | 役割 |
| --- | --- |
| `dependencies/` | Maven の依存バージョンを固定・管理 |
| `core/` | Netty HTTP/1.1、HTTP/2、HTTP/3、MCP/REST/A2A/gRPC アダプター、認証、JDBC 永続化、プラグイン、可観測性 |
| `console/` | Maven でパッケージ化する React/TypeScript/Vite 管理コンソール |

基本設計：Netty I/O がサイズ制限のある不変リクエストを Java 仮想スレッドの業務処理へ渡します。HTTP/3 は HTTP/1.1 および HTTP/2 とルーティング・ポリシーを共有します。データプレーンはステートレスな MCP リクエスト、JDBC に永続化された Tasks とサブスクリプション、Virtual Servers、制御されたアップストリームアクセスで構成されます。現段階の gRPC-to-MCP Tool への投影は **unary 呼び出しのみ**に対応します。

## ドキュメント

文書一覧と保守ルールは **[docs/README.ja-JP.md](docs/README.ja-JP.md)** から確認してください。詳細な技術仕様についてはリンク先の英語原文を正とします。

- [現在の実装状況と未完了の GA 検証](docs/CURRENT_STATE.md)
- [アーキテクチャとプロトコル契約](docs/ARCHITECTURE.md)
- [ランタイム設定](docs/CONFIGURATION.md), [OAuth／セキュリティ](docs/OAUTH_SECURITY.md) & [ストレージ](docs/STORAGE.md)
- [運用と可観測性](docs/OPERATIONS.md), [Workload ID の伝播](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [通知 outbox の性能根拠](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image エンジニアリング](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge との互換範囲](docs/COMPATIBILITY.md) & [過去の開発アーカイブ](docs/archive/development-history.md)

コントリビューター／エージェント向け制約は [AGENTS.md](AGENTS.md) を参照してください。リリース候補は**正確なコミットと実際にパッケージ化されたバイナリ**に対して検証する必要があります。ユニットテストの成功だけでは GA の宣言になりません。

## 配布物とライセンス

[配布ガイド](distribution/README.md)には JVM と Native Image のアーカイブ構成、および正確なリリース候補の検証方法が記載されています。[日本語運用ガイド](docs/guide/ja-JP/README.md)を利用できます。運用ガイドは英語、簡体字／繁体字中国語、韓国語にも対応しています。管理コンソールの UI は簡体字中国語と英語のみをサポートします。

Clever が権利を持つコードには [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt) の**両方の条件が同時に適用**されます。どちらか一方を選べる OR 方式ではありません。[LICENSE](LICENSE)、[NOTICE](NOTICE)、[ライセンス方針](docs/LICENSE_POLICY.md)、[サードパーティのリリース整合性](docs/GA_RELEASE_LEGAL_GATE.md)をご確認ください。外部依存ライブラリは個別のライセンスに従います。
