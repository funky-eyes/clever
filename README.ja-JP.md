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

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP の HTTP/2 1 時間連続負荷試験（2026-11-29）

目標は各メソッド 2,000 QPS です。送信した 14,398,953 件はすべて有効な応答を返し、1,047 件が未送信でした。1,078 回の状態サンプルすべてで両 Gateway は Ready を維持し、再起動と OOM kill は 0 件でした。

**試験経路。** Java 負荷生成器 → HTTP/2 h2c → Gateway の ClusterIP（6011）→ 別々のノードに配置した Clever 2 レプリカ。`tools/call` はアップストリームの ClusterIP（18081）を経由して Spring AI 2 レプリカに到達します。両 Gateway は PostgreSQL 16 を共有しました。

**試験ノードと上限。** 共用 k3s ノードは 3 台で、各 4 vCPU、約 7.5 GiB RAM です。負荷生成 Pod は Xeon Silver 4114 ノードで上限 4 CPU / 1,536 MiB を使用し、アップストリームの一方と PostgreSQL と同じノードに配置しました。Gateway とアップストリームは各 Pod 上限 2 CPU / 2 GiB、GraalVM JDK 25、ZGC、1,300 MiB ヒープです。

![HTTP/2 のスループット、遅延、Gateway の CPU・メモリ、CFS スロットリング、Ready 状態の分単位グラフ](docs/images/benchmarks/mcp-ha-soak-2026-11-29.png)

| メソッド | 有効 / 予定 | QPS | 平均 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

[連続負荷試験の詳細と測定条件](docs/benchmarks/README.ja-JP.md#mcp-ha-soak-2026-11-29) · [連続負荷試験の構成とリソース設定](docs/benchmarks/README.ja-JP.md#mcp-ha-soak-topology)

<a id="java-comparison-500k"></a>

## MCP ゲートウェイ比較 · Java 50 万件ベンチマーク

同じ Reactor Netty 1.3.7 の Java ベンチマークを使い、HTTP/1.1 の閉ループ 4 並列で測定しました。Clever と AISIX は各メソッド 50 万件です。各試験で list と call をそれぞれ 15,000 件ウォームアップし、5 秒待機しました。各製品は同じ Spring AI アップストリームの 4 ツールを公開しました。

この構成では Context Forge のスループットが低かったため、当初の 50 万件を短縮しました。list は 5 万件（43.49 QPS）、call は追加で 1 万件（33.72 QPS）を測定しました。

**試験経路。** Java 負荷生成器、各 Gateway、Spring AI アップストリームをそれぞれ異なるノードに配置しました。クライアントは各製品の ClusterIP に HTTP/1.1 で接続します。`tools/call` では Clever はアップストリーム Pod に直接接続し、AISIX と Context Forge はアップストリームの ClusterIP を経由しました。

**Pod の上限。** 負荷生成器は Xeon E5-2630 v4 ノードで上限 4 CPU / 1 GiB、各製品の Gateway は 1 Pod で 2 CPU / 4 GiB、アップストリームは 2 CPU / 2 GiB です。

![MCP ゲートウェイ比較 · Java 50 万件ベンチマーク](docs/images/benchmarks/mcp-java-comparison-500k.png)

| 製品 / バージョン | メソッド | 成功 / エラー | QPS | 平均 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms |

今回 Clever のスループットは AISIX に対し list が 3.83 倍、call が 1.33 倍でした。AISIX のコンテナメモリは少なく、call の P99 と P99.9 もわずかに低くなりました。前回の Clever HTTP/1.1 Java 測定に対し、list QPS は 3.3% 増加し、call QPS は 5.9% 減少しました。

[比較の詳細、過去の Java 結果、測定条件](docs/benchmarks/README.ja-JP.md#java-comparison-500k) · [比較試験の構成とリソース設定](docs/benchmarks/README.ja-JP.md#java-comparison-topology) · [11 月 25 日の比較](docs/benchmarks/README.ja-JP.md#earlier-comparison)

### 最大ヒープのみを明示した Clever ZGC の再測定

この HTTP/1.1 再測定では Gateway の `-Xms` 設定だけを変えました。各設定でメソッドごとに 4 並列で 50 万件を測定しました。表は QPS / 平均コンテナメモリ（MiB）です。AISIX の列は以前の比較結果です。

| メソッド | Clever · 固定ヒープ | Clever · `-Xms` 省略 | AISIX 1.11.0 · 前回比較 |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,919.4 / 1,622 | 4,674.9 / 1,543 | 1,337.2 / 52 |
| `tools/call` | 1,722.5 / 1,626 | 1,578.2 / 1,538 | 1,480.0 / 53 |

`-Xms` を省略すると、Clever の平均コンテナメモリは固定ヒープより list で 4.9%、call で 5.4% 減りました。同じ再測定のスループットは list で 5.0%、call で 8.4% 低下しました。 [遅延、CPU、ヒープサンプルを含む ZGC 再測定の詳細](docs/benchmarks/README.ja-JP.md#clever-zgc-xms-ab)

### 最大ヒープのみを指定した G1 と ZGC の比較

両設定で `-Xmx1300m` を指定し、`-Xms` は省略しました。同一バッチの HTTP/1.1 再測定で、各コレクタはメソッドごとに 4 並列で 50 万件をエラーなしで処理しました。表は QPS / 平均コンテナメモリ（MiB）/ P99.9（ms）です。

| メソッド | G1 | ZGC |
| --- | ---: | ---: |
| `tools/list` | 4,998.5 / 400 / 7.724 | 4,469.1 / 1,545 / 10.781 |
| `tools/call` | 2,177.9 / 415 / 22.825 | 2,141.8 / 1,543 / 24.802 |

ZGC に対し、G1 の平均コンテナメモリは list で -74.1%、call で -73.1%、スループットはそれぞれ +11.8% と +1.7% 変化しました。 [G1 と ZGC の再測定の詳細](docs/benchmarks/README.ja-JP.md#clever-g1-zgc-xmx)

## 配布物とライセンス

[配布ガイド](distribution/README.md)には JVM と Native Image のアーカイブ構成、および正確なリリース候補の検証方法が記載されています。[日本語運用ガイド](docs/guide/ja-JP/README.md)を利用できます。運用ガイドは英語、簡体字／繁体字中国語、韓国語にも対応しています。管理コンソールの UI は簡体字中国語と英語のみをサポートします。

Clever が権利を持つコードには [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt) の**両方の条件が同時に適用**されます。どちらか一方を選べる OR 方式ではありません。[LICENSE](LICENSE)、[NOTICE](NOTICE)、[ライセンス方針](docs/LICENSE_POLICY.md)、[サードパーティのリリース整合性](docs/GA_RELEASE_LEGAL_GATE.md)をご確認ください。外部依存ライブラリは個別のライセンスに従います。
