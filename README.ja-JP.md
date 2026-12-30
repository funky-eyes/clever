<div align="center">

# Clever

### LLM・MCP・Agent のための統合 AI ゲートウェイ

AI インフラのルーティング、保護、監視を一か所で。

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[クイックスタート](#quick-start)** &nbsp; · &nbsp; **[ドキュメント](docs/guide/ja-JP/README.md)** &nbsp; · &nbsp; **[ベンチマーク](docs/benchmarks/README.ja-JP.md)** &nbsp; · &nbsp; **[貢献する](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

<img src="docs/images/clever-console-preview.png" alt="Clever console preview" width="920">

<sub>コンソールプレビュー · 架空のデータを使用。バックエンド検証ではありません</sub>

</div>

**正式版:** [0.3.42 JVM](https://github.com/funky-eyes/clever/releases/tag/0.3.42) · Java 25 · Native Image は含まれません。`main` は 0.4.0-SNAPSHOT であり、文書には新しい機能が含まれる場合があります。[リリースノート](https://github.com/funky-eyes/clever/blob/0.3.42/docs/releases/0.3.42.md)。

## Clever でできること

| 🔌 複数の MCP サーバーを統合 | 🤖 モデルプロバイダーを統合 | 🛠️ REST API を Agent ツールに |
| --- | --- | --- |
| 複数の MCP エンドポイントのツール検出とアクセス管理を一元化。 | OpenAI 互換 API で振り分け、フェイルオーバーとクォータを設定。 | OpenAPI 操作をインポートし、対応するエンドポイントを MCP から呼び出し。 |
| [サンプルを実行 →](examples/mcp-first-request/README.md) | [サンプルを実行 →](examples/llm-routing/README.md) | [サンプルを実行 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>主な機能</summary>

<a id="capabilities"></a>

## 主な機能

以下は開発版の機能であり、すべてが 0.3.42 に含まれるとは限りません。

| 分野 | 対応機能 |
| --- | --- |
| MCP | MCP `2026-07-28` のツール、リソース、プロンプトをカタログに集約し、仮想サーバーごとに公開範囲を指定できます。Tasks とサブスクリプションにも対応します。[アーキテクチャ](docs/ARCHITECTURE.md) |
| エージェントと API | A2A エージェントを呼び出し、HTTP/OpenAPI からローカルツールを作成できます。対象の A2A エージェントや gRPC の unary メソッドは MCP ツールとして公開できます。 [運用ガイド](docs/guide/ja-JP/README.md) |
| LLM API | OpenAI 互換のモデル一覧、Chat Completions、Embeddings、ステートレスな Responses API に対応します。Chat は JSON/SSE、関数ツール、画像入力を扱えます。Anthropic Messages は Chat のアップストリームに設定できます。[LLM API](docs/llm-registry.md#use-an-openai-client) |
| LLM の管理 | チーム単位でプロバイダーの認証情報、モデルエイリアス、呼び出し元の権限を管理できます。利用量の記録、呼び出し元・モデル・プロバイダーごとのクォータ、優先順位付きのフェイルオーバーに対応します。[LLM レジストリ](docs/llm-registry.md) |
| 管理とセキュリティ | React 管理コンソールでユーザー、チーム、API トークン、LLM プロバイダー、モデルエイリアスを管理できます。ローカル認証、JWT、OIDC、ロールベースのアクセス制御を利用できます。[設定](docs/CONFIGURATION.md) |
| 通信と可観測性 | 受信時は HTTP/1.1、HTTP/2、QUIC の HTTP/3 で共通のルーティングと認可を適用します。送信 HTTP は Apache HttpClient Async を使います。Prometheus メトリクス、JDBC 監査ログ、オプションの OTLP/HTTP トレースを利用できます。[運用](docs/OPERATIONS.md) |

</details>

<a id="quick-start"></a>

## クイックスタート

> **エージェントに在庫照会だけを許可する** · [Docker デモを実行](examples/docker-quickstart/README.ja-JP.md)
>
> JVM 正式版で OpenAPI のサンプルを取り込み、読み取り専用アクセスを確認します。初回はローカルでイメージをビルドします。

互換性のある POSIX ホストと Java 25 を用意します。0.3.42 JVM 正式版のビルドと検証には GraalVM JDK 25.4 系列を使用しました。下のローカル構成例では初回ログイン用の認証情報を OpenSSL で生成します。

### 1. JVM パッケージのダウンロード・検証・展開

[0.3.42 Release](https://github.com/funky-eyes/clever/releases/tag/0.3.42) から `clever-0.3.42-jvm.tar.gz`、`jvm-checksums.sha256`、`jvm-build-provenance.json` を同じディレクトリにダウンロードします。パッケージには `lib/clever-core.jar` が含まれます。ソースからのビルドは[配布ガイド](distribution/README.md)を参照してください。

```bash
sha256sum -c jvm-checksums.sha256
```

macOS では `shasum -a 256 -c jvm-checksums.sha256` を使います。両方の検証に成功したら展開します。

```sh
tar -xzf clever-0.3.42-jvm.tar.gz
cd clever-0.3.42-jvm
```

<a id="2-ローカルインスタンスの起動"></a>

### 2. ローカル設定ファイルの作成

新規インストール用に非公開の `conf/clever.properties` を作成します。この例はループバックで待ち受け、`data/` に H2 のデータを保存し、OpenSSL で認証情報を生成します。

```sh
(
  set -euC
  umask 077
  jwt_secret=$(openssl rand -hex 32)
  encryption_key=$(openssl rand -base64 32)
  admin_password=$(openssl rand -hex 16)
  cat > conf/clever.properties <<EOF
clever.auth.required=true
clever.jwt.secret=$jwt_secret
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=$admin_password
clever.encryption.key=$encryption_key
clever.host=127.0.0.1
clever.port=6011
clever.tcp.tls.enabled=false
clever.http3.enabled=false
clever.db.dialect=h2
clever.db.url=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
clever.db.user=sa
clever.db.password=
EOF
)
```

### 3. Clever の起動とヘルスチェック

`conf/clever.properties` を保存したら、展開したインストーラーのディレクトリ（`clever-0.3.42-jvm/`）で次のコマンドを実行します。

```sh
./bin/clever run
```

Clever はフォアグラウンドで動作します。この端末は開いたままにし、別の端末でヘルスチェックを実行します。

```sh
curl -fsS http://127.0.0.1:6011/health
```

[管理コンソール](http://127.0.0.1:6011/console/) を開き、ユーザー名 `admin` と `conf/clever.properties` の `clever.bootstrap.admin.password` でログインします。

ローカルで使うヒープを小さくする場合は、起動前に環境変数 `CLEVER_JVM_XMS=256m` と `CLEVER_JVM_XMX=768m` をエクスポートします。

インストーラーの既定データベースは PostgreSQL です。デプロイ時は `conf/clever.properties.example` を非公開の `conf/clever.properties` にコピーし、データベース、継続して使う署名鍵と暗号化鍵、初期管理者の認証情報、TLS を設定します。[デプロイ設定](docs/CONFIGURATION.md)

[MCP の最初のリクエスト](examples/mcp-first-request/README.md)でローカル上流を登録し、ツールの検出と呼び出しを試せます。追加のローカル設定が必要です。起動済みの場合は設定後に再起動してください。

## IDE から実行する

リポジトリのルートで、ローカル用の IDE 設定ファイルがまだなければ作成します。

```sh
(
  set -eu
  umask 077
  ide_config=core/src/main/resources/clever.properties
  if [ ! -e "$ide_config" ] && [ ! -L "$ide_config" ]; then
    cp core/src/main/resources/clever-defaults.properties "$ide_config"
    chmod 600 "$ide_config"
  fi
)
```

上の例と同様に認証、署名鍵、初期管理者を設定します。このファイルは Git の管理対象外で、JAR にも含まれません。IntelliJ IDEA または VS Code でルートの Maven プロジェクトを開き、GraalVM JDK 25 で `mvn install` を実行します。リポジトリのルートを作業ディレクトリにし、`core` モジュールの `icu.funkye.clever.CleverApplication` を起動します。[IDE の設定ファイルの検索順序](docs/CONFIGURATION.md#ide-run-with-local-properties)

<a id="runtime-settings"></a>

## ランタイム設定

このソースからビルドした配布版の JVM ランチャーでは、次の設定を `run`、`start`、`restart` に適用します。ヒープの割合は、JVM が検出したコンテナのメモリ上限を考慮します。

| 環境変数 | 既定値 | 用途 |
| --- | --- | --- |
| `CLEVER_JVM_XMS` | JVM が利用できるメモリの 70% | 初期ヒープサイズ（`-Xms`） |
| `CLEVER_JVM_XMX` | JVM が利用できるメモリの 70% | 最大ヒープサイズ（`-Xmx`） |
| `CLEVER_JVM_XSS` | `512k` | スレッドスタックサイズ（`-Xss`） |
| `CLEVER_JVM_GC` | `G1` | GC を選択。指定できる値は `G1`、`Parallel`、`Serial`、`ZGC` |

設定を保存するには、次の例のように権限を `600` にした `conf/clever.env` またはサービスの環境変数に値を指定します。ファイル内の代入は起動元から継承した環境変数より優先されます。アプリケーションの環境変数は `conf/clever.properties` より優先されます。サイズや GC の値が空または未設定の場合は既定値が使われます。

```bash
CLEVER_JVM_XMS=512m
CLEVER_JVM_XMX=1536m
CLEVER_JVM_GC=ZGC
```

| よく使う環境変数 | 既定値または指定方法 |
| --- | --- |
| `CLEVER_HOST`、`CLEVER_PORT` | `127.0.0.1`、`6011` |
| `CLEVER_AUTH_REQUIRED` | `true`。保護されたルートで認証を要求 |
| `CLEVER_DB_DIALECT`、`CLEVER_DB_URL`、`CLEVER_DB_USER` | `postgresql`、`jdbc:postgresql://127.0.0.1:5432/clever`、`clever`。パスワードは `CLEVER_DB_PASSWORD` に設定 |
| `CLEVER_JWT_SECRET`、`CLEVER_ENCRYPTION_KEY` | 署名用のシークレットと保存データの暗号化キーを設定 |
| `CLEVER_BOOTSTRAP_ADMIN_USERNAME`、`CLEVER_BOOTSTRAP_ADMIN_PASSWORD` | 初回起動時に作成する管理者の認証情報を設定 |
| `CLEVER_LOG_HOME` | `$HOME/logs/clever` |
| `CLEVER_JAVA` | Java 実行ファイルのパス。未設定時は `JAVA_HOME/bin/java`、次いで `PATH` の `java` を使用 |

[配布版ガイド](distribution/README.md) · [設定リファレンス](docs/CONFIGURATION.md)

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

## ベンチマーク

- [MCP の B1 測定](docs/benchmarks/README.ja-JP.md#mcp-comparison)で、Clever は `tools/list` で 4,911.9 QPS、`tools/call` で 1,995.0 QPS を記録しました。AISIX と IBM Context Forge の値は 11 月の測定結果です。
- [LLM 測定（100 RPS）](docs/benchmarks/README.ja-JP.md#llm-comparison)でのクライアント側 P99 は、Clever 経由で直接接続時より 22.40 ms 増加しました。増加幅の公開値は LiteLLM Rust が 0.90 ms、Bifrost が 4.40 ms です。測定環境と有効な機能が異なるため、順位は付けていません。

<details>
<summary>ベンチマークの証拠と測定条件</summary>

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 再測定 · B1（2026-12-30）

B1 は最適化後の 1 回目の測定です。各メソッドで 50 万件が成功し、エラーは 0 件でした。最適化後の 2 回を合わせると list は 4,849.8 QPS、call は 1,997.8 QPS でした。

| B1 メソッド | QPS | クライアント平均 / P99 / P99.9（ms） | ゲートウェイ単体の平均 / P99 / P99.9（ms） |
| --- | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 |

[B1 単独の結果、2 回の集計と測定条件](docs/benchmarks/README.ja-JP.md#mcp-http1-b1-2026-12-30)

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

</details>

## 配布物とライセンス

[配布ガイド](distribution/README.md)には JVM と Native Image のアーカイブ構成、および正確なリリース候補の検証方法が記載されています。[日本語運用ガイド](docs/guide/ja-JP/README.md)を利用できます。運用ガイドは英語、簡体字／繁体字中国語、韓国語にも対応しています。管理コンソールの UI は簡体字中国語と英語のみをサポートします。

Clever が権利を持つコードには [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt) の**両方の条件が同時に適用**されます。どちらか一方を選べる OR 方式ではありません。[LICENSE](LICENSE)、[NOTICE](NOTICE)、[ライセンス方針](docs/LICENSE_POLICY.md)、[サードパーティのリリース整合性](docs/GA_RELEASE_LEGAL_GATE.md)をご確認ください。外部依存ライブラリは個別のライセンスに従います。
