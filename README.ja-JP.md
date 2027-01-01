<div align="center">

# Clever

### LLM・MCP・Agent のための統合 AI ゲートウェイ

AI インフラのルーティング、保護、監視を一か所で。

<a href="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml"><img alt="JVM build" src="https://github.com/funky-eyes/clever/actions/workflows/graalvm-jvm.yml/badge.svg?branch=main"></a> <a href="LICENSE"><img alt="Apache-2.0 AND Anti-996 1.0 Draft" src="https://img.shields.io/badge/license-Apache--2.0%20AND%20Anti--996%201.0%20%28Draft%29-blue"></a> <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&amp;logoColor=white"> <img alt="Netty" src="https://img.shields.io/badge/Netty-gateway-087f8c"> <img alt="MCP" src="https://img.shields.io/badge/MCP-tools-6750A4"> <img alt="A2A" src="https://img.shields.io/badge/A2A-agents-0066cc"> <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-JDBC-2e7d32">

**[クイックスタート](#quick-start)** &nbsp; · &nbsp; **[ドキュメント](docs/guide/ja-JP/README.md)** &nbsp; · &nbsp; **[ベンチマーク](docs/benchmarks/README.ja-JP.md)** &nbsp; · &nbsp; **[貢献する](CONTRIBUTING.md)**

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

**[モデルルーティング](docs/guide/ja-JP/console.md#models)** · **[MCP とエージェント](docs/guide/ja-JP/console.md#mcp)** · **[モデルの API キーなしで Docker を試す](examples/docker-quickstart/README.ja-JP.md)**

<a href="docs/guide/ja-JP/console.md"><img src="docs/guide/images/start-en.png" alt="モデル、MCP サービス、REST API の導入画面" width="920"></a>

<sub>コンソールプレビュー · 架空のデータを使用。バックエンド検証ではありません</sub>

</div>

[画面で見る操作ガイド](docs/guide/ja-JP/console.md) · [0.4.0 への移行](docs/releases/0.4.0.md)

<details>
<summary>MCP サービス、モデルのフェイルオーバーとチーム予算</summary>

**登録済みの MCP サービスからツールを検出する**

[![登録済みの MCP サービスからツールを検出する](docs/guide/images/gateways-en.png)](docs/guide/ja-JP/console.md#mcp)

**レート制限後に予備のプロバイダーへ切り替えたリクエスト**

[![レート制限後に予備のプロバイダーへ切り替えたリクエスト](docs/guide/images/llm-explain-en.png)](docs/guide/ja-JP/console.md#models)

**チームの推定費用、保留額、残額**

[![チームの推定費用、保留額、残額](docs/guide/images/llm-budget-en.png)](docs/guide/ja-JP/console.md#budget)

</details>

**Clever 0.4.0 JVM · リリースプレビュー** · Linux / macOS / Windows · GraalVM JDK 25 · [リリースノート](docs/releases/0.4.0.md)

[LLM の利用量管理](docs/llm-replica-contract.md#choose-a-billing-topology)の既定値は `memory` です。推論リクエストを受け付けるゲートウェイは 1 台に限定してください。複数台で受け付ける場合は、全インスタンスで `CLEVER_LLM_ACCOUNTING_MODE=database` を設定し、同じ書き込み可能なプライマリ DB に接続します。毎分（TPM）と 1 日あたりのトークン枠、予算の予約額を共有できます。毎分のリクエスト数（RPM）、条件付きレート制限、同時実行数の上限は引き続きインスタンスごとに適用されます。

## Clever でできること

| 🔌 複数の MCP サーバーを統合 | 🤖 モデルプロバイダーを統合 | 🛠️ REST API を Agent ツールに |
| --- | --- | --- |
| 複数の MCP エンドポイントのツール検出とアクセス管理を一元化。 | OpenAI 互換 API で振り分け、フェイルオーバーとクォータを設定。 | OpenAPI 操作をインポートし、対応するエンドポイントを MCP から呼び出し。 |
| [サンプルを実行 →](examples/mcp-first-request/README.md) | [サンプルを実行 →](examples/llm-routing/README.md) | [サンプルを実行 →](examples/openapi-to-mcp/README.md) |

<details>
<summary>主な機能</summary>

<a id="capabilities"></a>

## 主な機能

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
> OpenAPI のサンプルを取り込み、読み取り専用アクセスを確認します。既定では、スクリプトで指定した公開済みの JVM パッケージからローカルで Docker イメージをビルドします。0.4.0 を試すには、`--candidate` に手元のリリース候補アーカイブと確認済みの SHA-256 値を指定してください。

GraalVM JDK 25 を用意します。以下のコマンドは Linux と macOS 向けで、初期認証情報の生成に OpenSSL を使います。

RC1 の次の候補版から、Linux、macOS、Windows で同じ JVM アーカイブを使います。macOS では `shasum -a 256 -c jvm-checksums.sha256` で検証します。Windows は [PowerShell での導入手順](distribution/README.md#windows) に従い、`.\bin\clever.cmd run` で起動します。両方のランチャーで `start`、`status`、`restart`、`stop` を使えます。

### 1. JVM パッケージのダウンロード・検証・展開

0.4.0 の公開後、[GitHub Releases](https://github.com/funky-eyes/clever/releases) の 0.4.0 から次の 4 ファイルを同じディレクトリに保存します。公開前の検証には、同一の検証済み 0.4.0 候補のファイルを使用します。

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

[ソースから開発版をビルド](distribution/README.md#build-an-installation-archive-with-maven)

```bash
sha256sum -c jvm-checksums.sha256
```

3 件のチェックサムが一致し、`jvm-candidate.txt` のバージョン、コミット、ソースツリーが正しいことを確認してから展開します。

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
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

`conf/clever.properties` を保存したら、展開したインストーラーのディレクトリ（`clever-0.4.0-jvm/`）で次のコマンドを実行します。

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

- [アーキテクチャとプロトコル契約](docs/ARCHITECTURE.md)
- [ランタイム設定](docs/CONFIGURATION.md), [OAuth／セキュリティ](docs/OAUTH_SECURITY.md) & [ストレージ](docs/STORAGE.md)
- [運用と可観測性](docs/OPERATIONS.md), [Workload ID の伝播](docs/WORKLOAD_IDENTITY_PROPAGATION.md) & [通知 outbox の性能根拠](docs/NOTIFICATION_OUTBOX_PERFORMANCE.md)
- [Native Image エンジニアリング](docs/NATIVE_IMAGE.md), [JVM GA](docs/jvm-ga.md) & [Native GA](docs/release-candidate.md)
- [ContextForge との互換範囲](docs/COMPATIBILITY.md)

コントリビューター／エージェント向け制約は [AGENTS.md](AGENTS.md) を参照してください。リリース候補は**正確なコミットと実際にパッケージ化されたバイナリ**に対して検証する必要があります。ユニットテストの成功だけでは GA の宣言になりません。

## ベンチマーク

- [MCP ベンチマーク](docs/benchmarks/README.ja-JP.md#mcp-comparison)　HTTP/1.1 の 4 並列で、Clever は `tools/list` で **4,911.9 QPS**、`tools/call` で **1,995.0 QPS** を記録しました。
- [LLM ベンチマーク](docs/benchmarks/README.ja-JP.md#llm-comparison)　100 RPS で、Clever 経由のクライアント側の追加遅延は直接接続と比べて **P50 で 3.29 ms、P99 で 22.40 ms** でした。

## 配布物とライセンス

[配布ガイド](distribution/README.md)には JVM と Native Image のアーカイブ構成、および正確なリリース候補の検証方法が記載されています。[日本語運用ガイド](docs/guide/ja-JP/README.md)を利用できます。運用ガイドは英語、簡体字／繁体字中国語、韓国語にも対応しています。管理コンソールの UI は簡体字中国語と英語のみをサポートします。

Clever が権利を持つコードには [Apache License 2.0](LICENSES/Apache-2.0.txt) **AND** [Anti-996 License 1.0（草案）](LICENSES/Anti-996-1.0.txt) の**両方の条件が同時に適用**されます。どちらか一方を選べる OR 方式ではありません。[LICENSE](LICENSE)、[NOTICE](NOTICE)、[ライセンス方針](docs/LICENSE_POLICY.md)、[サードパーティのリリース整合性](docs/GA_RELEASE_LEGAL_GATE.md)をご確認ください。外部依存ライブラリは個別のライセンスに従います。
