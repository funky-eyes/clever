# Clever

**言語:** [English](README.md) | [简体中文](README.zh-CN.md) | [한국어](README.ko-KR.md) | [日本語](README.ja-JP.md)

Clever は Java 25 / Netty ベースの AI・MCP ゲートウェイです。JDBC ベースのコントロールプレーンと MCP `2026-07-28` のデータプレーンを備え、Redis の実行時依存を必要としない ContextForge 型のゲートウェイ用途を想定しています。

**リリース状況：** 開発バージョンは `0.3.42-SNAPSHOT` で、このソースツリーは**GA リリースとして宣言されていません**。リリース候補では `-SNAPSHOT` のないバージョンを固定し、JVM と Native Image の成果物を個別に厳密検証します。[現在の状態](docs/CURRENT_STATE.md)と[リリース・検証](docs/README.ja-JP.md#リリースと検証)を参照してください。

## クイックスタート

**GraalVM JDK 25**（CI は GraalVM 25.4 系列）と Maven を使用してください。Maven のマルチモジュールビルドは `--release 25` でコンパイルします。

毎回環境変数を設定せずにログインを構成するには、`distribution/conf/clever.properties.example` を作業ディレクトリの `clever.properties` にコピーし、`clever.jwt.secret`、`clever.bootstrap.admin.username`、`clever.bootstrap.admin.password` を設定します。環境変数はファイルより優先されます。

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42-SNAPSHOT.jar
```

IDE でバックエンドを実行する場合は、リポジトリのルートを作業ディレクトリにして `icu.funkye.clever.CleverApplication` を起動します。フロントエンドの成果物がない場合もバックエンドは起動し、`/console/` は HTTP 404 を返します。`mvn package` は npm ビルドを自動実行し、コンソールを JAR に含めます。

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

## MCP ゲートウェイのベンチマーク：2 CPU / 4 GiB（2026-11-25）

同じ Spring AI demo アップストリームと 4 並列の HTTP/1.1 クライアントを使い、Clever、AISIX、IBM Context Forge を比較しました。Clever と AISIX は `call`、`list` をそれぞれ 50 万回完了しました。Context Forge は性能が非常に低かったため、`tools/call` を約 39,500 回のアップストリーム成功後に早期終了しました。別途 `tools/list` は 15,000 回のウォームアップと 5 秒待機後、10,000 回測定しました。中断した `call` にはクライアントの遅延・エラー集計がありません。

| 製品 / バージョン | メソッド | リクエスト数 | QPS | クライアント平均 RT / P99 | 平均 CPU | 平均メモリ |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Clever `0.3.42`（`f2756fa`） | `tools/call` | 500,000 / エラー 0 件 | 2,022.7 | 1.977 / 5.776 ms | 1.572 コア（78.6%） | 604 MiB |
| Clever `0.3.42`（`f2756fa`） | `tools/list` | 500,000 / エラー 0 件 | 4,451.5 | 0.898 / 2.595 ms | 1.342 コア（67.1%） | 698 MiB |
| AISIX `1.11.0` | `tools/call` | 500,000 / エラー 0 件 | 1,795.7 | 2.227 / 4.595 ms | 1.034 コア（51.7%） | 17.32 MiB |
| AISIX `1.11.0` | `tools/list` | 500,000 / エラー 0 件 | 1,724.1 | 2.320 / 5.386 ms | 1.031 コア（51.6%） | 17.09 MiB |
| IBM Context Forge `v1.1.1` | `tools/call`（部分測定） | アップストリーム成功 約 39,541 回 / 目標 500,000 回；エラー数不明 | 約 48.8 | 取得できず | 1.820 コア（91.0%） | 817.7 MiB |
| IBM Context Forge `v1.1.1` | `tools/list` | 10,000 / エラー 0 件 | 78.878 | 50.699 / 98.203 ms | 2.024 コア（101.2%*） | 781.5 MiB |

これは診断データであり、条件を完全に揃えた容量比較ではありません。公開 Tool 数と認証方式が異なります。Context Forge は Gunicorn worker を 2 個に設定し、SQLite を使用しました。また今回の測定設定ではルートレベルのレート制限を無効にしました。メモリ値は Clever が `memory.current`、AISIX と Context Forge が cAdvisor working set に基づくため、直接比較できません。*CPU カウンターの補間値は 2.024 コアで、設定された 2 コア上限付近です。詳細はサンプリング注記をご覧ください。バージョン識別子、CFS スロットリング、測定方法を含む[詳細レポート](docs/benchmarks/README.ja-JP.md#earlier-comparison)を参照してください。

## 配布物とライセンス

[配布ガイド](distribution/README.md)には JVM と Native Image のアーカイブ構成、および正確なリリース候補の検証方法が記載されています。[日本語運用ガイド](docs/guide/ja-JP/README.md)を利用できます。運用ガイドは英語、簡体字／繁体字中国語、韓国語にも対応しています。管理コンソールの UI は簡体字中国語と英語のみをサポートします。

Clever が権利を持つコードには [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt) の**両方の条件が同時に適用**されます。どちらか一方を選べる OR 方式ではありません。[LICENSE](LICENSE)、[NOTICE](NOTICE)、[ライセンス方針](docs/LICENSE_POLICY.md)、[サードパーティのリリース整合性](docs/GA_RELEASE_LEGAL_GATE.md)をご確認ください。外部依存ライブラリは個別のライセンスに従います。
