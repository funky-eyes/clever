# Clever デプロイと利用ガイド

Tool または A2A プラグインのバインディングがある場合も、対応する MCP 一覧要求、サーバー検出、キャンセル通知はスナップショットを使用してグローバル MCP フックを実行できます。`tools/call` はデータベース経由に戻る場合があります。

カタログ Tool のチームバインディングは、一貫したバックグラウンドトランザクション内でデータベースの規則に従い、最大 256 組のチームと Tool、および 20,000 件の一致するバインディングを事前解決します。上限内で未対応の Agent バインディングがない場合はスナップショットを使用できます。Tool バインディングがある Direct Proxy の動的呼び出しや上限超過などは従来のデータベース経路を使い、スナップショットにない対象は拒否します。

Agent の `on_error: fail` と `ignore` のバインディングも同じトランザクションで事前解決でき、上限はチームと Agent の 256 組および一致するバインディング 20,000 件です。`on_error: disable` は失敗後の永続的な無効化を要するため、データベース経路を使います。

Gateway/Tool スナップショットの実験的なシャドーモードは既定で無効で、MCP リクエストのデータベース照会は減りません。設定と制限は[説明](../../snapshot-shadow.md)を参照してください。

本番 MCP スナップショットはシャドーモードとは別です。全体で無効化したプラグインを再度有効にしても、スナップショットを使うリクエストには更新または期限切れまで無効状態が見える場合があります。通常の最大有効期間は既定で 5 秒で、`CLEVER_SNAPSHOT_MAX_STALENESS_MS` で変更できます。データベースが新しいスナップショットを提供できない場合、本番 MCP は最後に取得できたスナップショットを既定で最大 1 時間使用できます。この上限は `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS` で変更でき、その間は権限の取り消しが反映されない場合があります。データベースプロキシや複製の遅延は別途検証してください。

人間のユーザーから委任された API Token は、スナップショット利用時もリクエストごとにデータベースでトークン、アカウント状態、チーム所属、ロール権限を検証します。このトークンに紐づく OIDC LLM 呼び出しも同様です。送信前に認可ストアを利用できない場合は HTTP 503 を返し、上流へ送信しません。送信済みのリクエストは取り消せません。Bootstrap 主体の API Token には引き続き bootstrap 信頼アンカーの設定が必要です。

ローカルの `prompts/get` がスナップショットを使えるのは、フェデレーション Prompt が存在せず、ローカル Prompt のハッシュが正規形式で一意であり、プラグインが未導入または全体で無効で、認証とポリシーの経路が対応している場合だけです。それ以外の Prompt 要求は既存のデータベース経路を使います。

ローカルの `resources/read` がスナップショットを使えるのは、フェデレーション Resource が存在せず、ローカル Resource の URI ハッシュが正規形式で一意であり、プラグインが未導入または全体で無効で、認証とポリシーの経路が対応している場合だけです。それ以外の Resource 要求は既存のデータベース経路を使います。

完全に検証された拡張通知は、`Mcp-Method` ヘッダーがないか拡張ヘッダーを使用し、プラグインが未導入または全体で無効で、認証とポリシーが対応し、Direct Proxy が選択されていない場合に認証スナップショットを使えます。その他の通知は従来の経路を使い、`notifications/initialized` は引き続き未対応です。

条件を満たすローカル Prompt/Resource の読み取りと検証済み拡張通知では、HTTP プラグインが全体で無効なら、導入済み HTTP フックにも選択したスナップショットを使います。その他の経路では同期的なデータベースアクセスが残ります。

本番 MCP スナップショットを使う gRPC Tool の一覧取得と呼び出しでは、サービスの登録情報と Reflection の結果をメモリから参照します。gRPC 管理 API、Tool のプレビュー、従来の MCP gRPC 経路はリクエスト時にデータベースを参照します。稼働中のインスタンスでは、条件を満たす A2A の直接呼び出しにも同じ障害時の利用期限が適用され、送信前に現在のスナップショットで呼び出し元と Agent を再確認します。スナップショットが存在しないか期限切れの場合は HTTP 503 を返します。従来の A2A 経路とプロセスの起動にはデータベース接続が必要です。[データベース障害時の経路別動作](../../CONFIGURATION.md#database-outage-behavior-by-route)

Gateway のサーキットブレーカーポリシーは永続化され、バックグラウンドで更新されます。状態と半開時の試行はレプリカごとに独立し、状態照会とリセットは管理要求を処理したレプリカにのみ適用されます。ポリシー未設定時は制限されません。変更はスナップショット更新後に反映され、スナップショットを利用できない場合や期限切れの場合は要求を拒否します。

任意の Tool サーキットブレーカープラグインも、移動ウィンドウと半開時の試行をレプリカごとに管理します。レプリカを再起動するとローカル状態はリセットされます。

MCP と Tool のレート制限は設定するまで無効です。各レプリカは独立した Bucket4j トークンバケットを使い、再起動時にリセットされます。レプリカ数が増えると全体の許容量も増える場合があります。Tool バインディングは `backend: memory` と `algorithm: token_bucket` のみをサポートし、既存の `fixed_window` と `sliding_window` は明示的な設定変更が必要です。

MCP の `requests` は `window` ごとに補充されるトークン数とバケット容量の両方を表します。アイドル後には最大その数の要求を一度に受け付けます。これは厳密な移動ウィンドウやレプリカ間の共有クォータではありません。

任意の MCP データプレーン監査は最大 4,096 件のメモリーキューを使い、バックグラウンドで保存します。キュー満杯時は記録を破棄し、プロセスのクラッシュ時には未保存の記録が失われる場合があります。`clever_audit_data_plane_dropped_total` と `clever_audit_writes_failed_total` を監視してください。損失ゼロは保証されません。

直接 A2A 呼び出しの監査は MCP 監査スイッチとは無関係に有効で、同じキューを使います。

## 設定ファイル

`conf/clever.properties.example` を `conf/clever.properties` にコピーし、`clever.jwt.secret`、`clever.bootstrap.admin.username`、`clever.bootstrap.admin.password` などを設定します。JAR を直接実行する場合は作業ディレクトリの `clever.properties` を使用できます。`CLEVER_CONFIG_FILE` で別のファイルを指定できます。`CLEVER_JWT_SECRET` などの環境変数はファイル設定より優先され、最後に組み込み既定値が適用されます。秘密情報を含むファイルの権限を保護してください。従来の `conf/clever.env` も利用できます。


初期管理者パスワードはアカウントの初回作成時にのみ使用され、設定変更では既存アカウントのパスワードは更新されません。有効な対話セッションから `POST /users/me/change-password` で変更すると、既存セッションは失効します。起動設定の変更後は再起動してください。
[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever は Java/GraalVM のデータプレーンと JDBC 永続化コントロールプレーンを備えた MCP ゲートウェイです。JVM 版と AOT（Native Image）版は、共通のディレクトリ構成と運用スクリプトを使用します。

## 配布パッケージの選択

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.3.42-RC2-jvm.tar.gz` | 互換性のある Java 25 ランタイムが必要です（ビルド検証には GraalVM JDK 25 を使用）。JDK は同梱されません。 |
| AOT | `clever-<version>-aot-linux-amd64.tar.gz` | Java を必要としない Linux amd64 向けネイティブ実行ファイルです。互換性のあるシステムライブラリと、独立した Native Image リリース検証が必要です。 |

`main` のソースから作成する JVM パッケージは `clever-<version>-jvm-linux-amd64-worktree.tar.gz` です。`main` のパッケージングツールで作成する、バージョンを固定した Linux amd64 JVM 候補のファイル名は `clever-<version>-jvm-linux-amd64.tar.gz` です。[ソースからのパッケージ作成](../../../distribution/README.md#build-an-installation-archive-with-maven)

JVM パッケージには PostgreSQL と開発用 H2 が含まれ、MySQL には別途入手した Connector/J を `libs/` に配置します。Native は PostgreSQL のみをサポートします。Connector/J のネイティブ実行ファイルへの再配布権が未確認であり、H2 も PostgreSQL 限定の配布対象外だからです。これは配布方針であり、GraalVM の制限ではありません。両インストーラーの PostgreSQL・セキュリティ既定値と設定ファイル／環境変数の優先順位は同じです。Native 実行ファイルを直接起動する場合は PostgreSQL を明示的に設定してください。

> RC2 の GitHub Release は `lib/clever-core.jar` を含む JVM パッケージを提供します。パッケージにはプロジェクトの `LICENSE` と `NOTICE` が含まれます。Native Image には独立したリリース検証があります。 [0.3.42-RC2](https://github.com/funky-eyes/clever/releases/tag/0.3.42-RC2)

<a id="展開と起動"></a>

## ダウンロードと展開

リリースページから `clever-0.3.42-RC2-jvm.tar.gz`、`jvm-checksums.sha256`、`jvm-build-provenance.json` を同じディレクトリにダウンロードし、検証してから展開します。

```bash
sha256sum -c jvm-checksums.sha256
```

macOS では `shasum -a 256 -c jvm-checksums.sha256` を使います。両方の検証に成功したら展開します。

```sh
tar -xzf clever-0.3.42-RC2-jvm.tar.gz
cd clever-0.3.42-RC2-jvm
```

## 安全な設定

新規インストールでは properties のテンプレートをコピーし、作成したファイルを非公開にします。

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

`conf/clever.properties` に以下のキーを設定し、それぞれ生成した秘密値でプレースホルダーを置き換えます。たとえば、署名鍵には `openssl rand -hex 32`、初期パスワードには `openssl rand -hex 16` を使います。

```properties
clever.auth.required=true
clever.jwt.secret=<generated-signing-secret>
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=<generated-admin-password>
```

インストーラーの既定データベースは PostgreSQL です。デプロイでは `clever.db.url`、`clever.db.user`、`clever.db.password`、継続して使う `clever.encryption.key`、TLS を設定します。`CLEVER_DB_URL` や `CLEVER_AUTH_REQUIRED` などの環境変数が対応するファイル設定より優先されます。[ローカル H2 の実行例](https://github.com/funky-eyes/clever/blob/cc23457c16d9882e23509302e129443018292ca7/README.ja-JP.md#2-ローカルインスタンスの起動)

## Clever の起動と準備状態の確認

`conf/clever.properties` の保存後、展開したインストールディレクトリで次のコマンドを実行し、Clever をフォアグラウンドで起動します。macOS でバックグラウンド運用が必要な場合はプロセス監視ツールを使います。

```sh
./bin/clever run
```

ローカルのループバック環境で TLS を無効にしている場合は、別のターミナルで準備状態を確認します。

```sh
curl -fsS http://127.0.0.1:6011/health
```

[管理コンソール](http://127.0.0.1:6011/console/)を開き、設定した管理者の認証情報でログインします。TLS を有効にした場合は、設定済みの HTTPS ホストとポートで `/health` と `/console/` にアクセスします。プライベート CA を使う場合は curl の `--cacert` でその証明書を指定します。

## その他の設定

### JVM / AOT のメモリ設定

起動時のメモリ値は、サービス環境または非公開の `conf/clever.env` で設定できます。JVM パッケージは G1 を既定で使い、Seata に合わせた `-Xms2048m -Xmx2048m -Xss512k` を設定します。`CLEVER_JVM_GC` で `G1`、`Parallel`、`Serial`、`ZGC` を選び、`CLEVER_JVM_XMS`、`CLEVER_JVM_XMX`、`CLEVER_JVM_XSS` でヒープとスレッドスタックを変更できます。AOT パッケージは GraalVM Native Image の Serial GC を使い、最大ヒープ比率 75% とスレッドスタック 512k を既定値とします。`CLEVER_AOT_MAX_HEAP_PERCENT=60` で比率を変更でき、`CLEVER_AOT_XMX=2g` を指定すると固定上限が優先されます。`CLEVER_AOT_XMS` は初期ヒープ、`CLEVER_AOT_STACK_SIZE` はスレッドスタックの任意設定です。フォアグラウンドの `run` とバックグラウンドの `start` / `restart` に同じ設定が適用されます。

### 上流 OAuth 認証情報のキャッシュ

ユーザー OAuth アクセストークンと動的登録クライアントは別々のプロセス内キャッシュを使います。ストレージの再確認間隔は既定 300 秒で、`CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS` と `CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS` で変更できます。保持件数はそれぞれ既定 10,000 件で、`CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES` と `CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES` で変更できます。これは要求の同時実行数制限ではなく、実行中の要求が保持する件数は完了まで一時的に上限を超える場合があります。検証済みスナップショット経路では、ユーザートークンの初回キャッシュミスでバックグラウンド読み取りを開始し、JSON-RPC エラー `-32001`（HTTP 200）を返します。呼び出し元は再試行が必要で、上流への要求は送信されません。回復可能なデータベース接続障害が確認された場合は、以前取得した実際に期限切れでないアクセストークンを再利用できます。解析・復号・認証の失敗時は要求を拒否します。動的クライアント登録（DCR）、トークン更新、更新リース、対話的認可、従来の経路では引き続き永続ストレージを待つ場合があります。[AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/user_oauth/mod.rs) と同様に、ストレージ障害中はローカルトークンを使い続ける場合があります。このため障害中は他のレプリカでの取消反映がキャッシュ間隔を超え、トークンの期限が不明なら上限はありません。期限が明確に切れた未使用のアクセストークンスナップショットはバックグラウンドで削除します。処理中の要求は終了までスナップショットを保持する場合があります。復旧後に再確認します。ユーザー OAuth の MCP 要求が HTTP 401 を受けた場合は認証情報を更新して最大 1 回再送します。再実行できない対話的な継続要求は 1 回だけ送信します。送信済み要求は取り消せません。各レプリカとデータベースプロキシの構成で時効を検証してください。

検証済みスナップショット経路で OAuth 発行者が一致しない場合、上流へ送信せず認可要求（`-32004`）を返し、制限付きのバックグラウンド再読込を開始します。同じアクセストークンを使う並行認可を誤って削除しないよう、不一致の永続認証情報は保持し、後の有効な認可で置き換えます。他のレプリカは各自のキャッシュ更新で変更を検出します。

検証済みスナップショット経路で client ID、token URL、発行者（または認可 URL と token URL の両方）を明示した場合、更新期間に入ったユーザートークンは実際の期限まで使用でき、更新は制限付きバックグラウンドで実行します。期限切れなら上流に送らず `-32001` を返し、更新後に再試行できます。このレプリカが `invalid_grant` を確認すると、DB 削除に失敗しても旧認証情報を拒否し、永続化された新しい認可を再読込します。確認前は期限内のトークンが送られる場合があり、他のレプリカは各自の観測に従います。DCR、探索、401 処理、旧経路の更新は引き続きストレージを待つ場合があります。バックグラウンド保守は失敗した条件付き削除を再試行し、更新頻度を制限します。refresh token がない認証情報は期限前に繰り返し更新しません。拒否状態と削除の再試行はメモリ内にあり、削除成功前の停止や再起動で失われる場合があります。 終了時は新しい更新と拒否状態の保守を停止し、それらのワーカーを最大 2 秒待ちます。認証情報キャッシュの読込は別スレッドで実行され、中断を無視する JDBC は継続し、遅れて取得した更新リースは 60 秒の期限まで残る場合があります。

`client_credentials` トークンは各レプリカのメモリにキャッシュし、有効期限の 60 秒前から使用しません。`expires_in` がない場合は 1 時間、指定された期限は最大 30 日として扱い、60 秒以下のトークンはキャッシュしません。設定項目数に上限はありません。期限切れの項目は直ちに再利用を停止し、バックグラウンドで 60 秒ごとに削除します。上流の 401 で該当トークンは後続要求用に無効化されますが、現在の MCP 要求は再送しません。ユーザー認可コードの再送は上記の別ルールに従います。token-exchange でも 401 後にトークンを再取得し、1 回再送する場合があります。交換後のトークンは有効期限の 60 秒前まで各レプリカにキャッシュされ、期限未指定時は 1 時間、最長 30 日として扱います。データベースのリースは使わず、あるレプリカの 401 は他のレプリカを直ちに無効化しません。期限切れの交換トークンはバックグラウンドで 60 秒ごとに削除します。ユーザー OAuth トークンを交換元に使う場合、その取得は永続ストレージに依存することがあります。

ユーザー認可トークンは Gateway の上流 URL と設定された `oauth_config.token_url` に紐付けられます。旧版の未紐付けトークンや設定変更後に一致しないトークンは再認可が必要です。この紐付けには URL の平文コピーを保存しません。token URL が未設定の場合、同一 issuer のディスカバリー結果の変更をこの紐付けだけでは検出できません。

OIDC の未処理の招待と初回ユーザー作成は従来のデータベース経路を使います。スナップショット切替中は一時的に HTTP 503 を返す場合があります。Tool の処理開始後に結果を確認できない場合、MCP エラーは `retryable: false` を含み、クライアントは自動再送しないでください。

OIDC 署名鍵とディスカバリー先は既定で 600 秒キャッシュされ、`CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS` で変更できます。[AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-proxy/src/jwt.rs) と同様に IdP が利用できない間は取得済みの鍵を使うため、失効した署名鍵が更新成功まで受け入れられる場合があります。鍵が未取得の場合は認証に失敗し、署名、issuer、audience、トークンの有効期限は引き続き検証します。

MCP スナップショットの条件を満たす場合、対応付け済みで有効かつ一致する保留中の招待がない OIDC ユーザーは、ルートおよび Virtual Server の Tool 経路でスナップショットを利用できます。ID と権限は同じスナップショットから取得します。初回プロビジョニング、招待の適用、未対応の要求は引き続きデータベース経路を使います。鮮度は権威データベースからの読み取りに依存し、送信済み要求は取り消せません。署名鍵の期限切れや未取得時には IdP への通信が必要な場合があります。

### オプションの Direct Proxy 多段階対話

Direct Proxy の `tools/call` では Tool 実行前プラグインを適用し、転送前に変換後の引数を検証します。完了結果と Task 結果には実行後プラグインを適用します。対話ハンドルはクライアントの元の引数に結び付いたままです。

スナップショットの条件を満たす場合、ルート Direct Proxy のオープンな上流に対する `tools/list` と `tools/call` はメモリ上のスナップショットを使います。ユーザー別の認証情報上書きが無効なら、静的 Bearer および API Key の上流でも使用できます。権限の取り消しや設定変更には、上記の通常時と障害時の本番スナップショットの規則が適用されます。適用される期限を超えると要求を拒否します。送信済みの要求は取り消せません。Tasks、MRTR、OAuth 上流は従来の経路を使います。Vault の認証情報取得にはネットワーク通信が必要な場合があります。

ルート `/mcp` の Direct Proxy `input_required` は**デフォルトで無効**です。有効にするには、永続 JDBC ストレージと `CLEVER_ENCRYPTION_KEY` を設定し、`CLEVER_DIRECT_PROXY_ENABLED=true` および `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true` を明示してください。非同期 Tasks の設定は別です。上流の継続状態は暗号化され、クライアントには有効期限 2 分の使い捨てローカルハンドルのみを返します。ハンドルは元の Tool 引数、認証情報、Gateway バージョン、要求メソッドに結び付き、各段階で新しく発行されます。消費済みハンドルの上流失敗や OAuth 401 を**自動再送しません**。その場合は Tool 対話を最初からやり直してください。上流応答に空でない `requestState` と `inputRequests` の両方がない場合は拒否します。Virtual Server と AppBridge には適用されません。

## 管理コンソールと認証

サービスの HTTP(S) アドレスの `/console/` を開きます。UI は**簡体字中国語と英語のみ**に対応し、日本語はドキュメントで提供します。利用可能な場合、対話型ログインのセッション JWT をブラウザーの `localStorage` に保存し、再読み込み後もログインを維持します。貼り付けた API および Workload の認証情報はページのメモリ内だけに保持します。RBAC とチームの可視性はサーバー側で検証されます。

```text
https://your-clever-host.example/console/
```

## MCP バックエンドの登録

認証後、コンソールまたは管理 API から到達可能な MCP バックエンドを登録します。バックエンドによっては別途 OAuth 認可が必要です。検出とアクセスには RBAC、可視性、OAuth、およびアウトバウンドのネットワーク制限が適用されます。

```bash
# Read a scoped token interactively to avoid shell command history exposure.
read -rs CLEVER_TOKEN
echo
curl --fail-with-body -H "Authorization: Bearer $CLEVER_TOKEN" \
  https://your-clever-host.example/gateways
curl --fail-with-body -X POST \
  -H "Authorization: Bearer $CLEVER_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"my-mcp","url":"https://mcp.example.com/mcp","transport":"streamable-http","enabled":true,"visibility":"private"}' \
  https://your-clever-host.example/gateways
unset CLEVER_TOKEN
```

## エージェント、仮想サーバー、API トークン

コンソールで A2A エージェントの登録、認証設定、呼び出しができます。MCP 仮想サービスの作成時に MCP サービスとその Tool・Resource・Prompt、またはローカル項目、A2A、gRPC を選択できます。既存の関連は呼び出し元に見えるものだけが表示されます。Tool/Resource/Prompt、A2A、gRPC の単項追加・削除には、`is_admin=true` の制限されていないローカルセッションと、標準 JDBC ストレージファクトリのトランザクションドメインを共有する ID・セッション・サーバー・対象ストア、およびトランザクション outbox が必要です。無効化済みまたは存在しない対象は操作できません。非表示の関連がある場合、基本情報の更新も拒否されることがあります。操作はサーバー側の権限と有効なストアに依存します。

ローカルと上流のカタログは別々の一意インデックスを使用するため、両テーブルへの同一 ID の同時挿入は防げません。行ロックは既存の対象行を保護します。

ローカル対話型セッションではパスワードを変更できます。変更後はすべてのセッションが失効します。有効化されている場合、ログイン画面からメールによる再設定を申請できます。再設定 URL の基点を `CLEVER_PASSWORD_RESET_URL_BASE=https://<host>/console` に設定し、SMTP を構成してください。応答はアカウントの存在を明かしません。

コンソールは gRPC の登録とリフレクション（MCP Tool に投影されるのは単項メソッドのみ）、ローカルの Tools/Resources/Prompts、プラグイン設定とチームへのバインド、有効な場合はローカル YAML MCP カタログも扱えます。インポートのプレビューは状態をロックせず、適用が部分的に成功する場合があります。エクスポートには機密設定や暗号化された秘密が含まれることがあります。

A2A 呼び出し、Tool 実行、または OpenAPI の実際のインポートが中断されたり応答を確認できなかったりした場合、操作は既に実行済みか、後から完了する可能性があります。再試行前に対象システムやインポート結果を確認し、画面の警告に従って確認してください。OpenAPI インポートでは、確認操作の前に Tool 一覧を正常に再読み込みする必要があります。プレビューは書き込みません。コンソールが現在のタブの `sessionStorage` に保存するのは真偽値のマーカーのみで、リクエスト内容や認証情報は保存しません。ストレージを利用できない場合、該当する呼び出し、実行、または実際のインポートはブロックされます。タブ間の連携やバックエンドの冪等性を保証するものではありません。

コンソールで Gateway、A2A Agent または仮想サーバーを削除すると、画面に表示されたバージョンを送信します。古い場合は HTTP 409 が返るため、再読み込みして確認してください。このバージョン保護を利用できるのは標準 JDBC ファクトリのトランザクションドメインのみです。対応しないカスタムストアは HTTP 503 を返し、コンソールからその削除はできません。バージョンを指定しない従来の API 呼び出しは引き続き互換です。A2A の直接呼び出しではサーバーが JSON-RPC リクエスト ID を生成するため、コンソールは応答 ID の一致を検証できません。応答の表示は関連性を検証した証拠ではありません。

A2A リクエストの数値は値としての精度を保持しますが、指数表記や末尾のゼロの元の表記は保証されません。コンソールは上流の応答テキストを再シリアライズせずに表示します。

従来のバージョンのみの前提条件では、削除されたレコードと同じ ID・同じバージョンで再作成されたレコードを区別できず、仮想サーバー管理ルートで再現済みです。コンソールは現在、専用の安全な削除ルートに incarnation とバージョンを送信します。識別子がない場合、ストアが保証できない場合、またはレプリカが新ルートに未対応の場合は削除できず、従来ルートへフォールバックしません。旧クライアントや旧レプリカは従来の動作を保持するため、これだけで混在バージョンの書き込み安全性は保証できません。Gateway と A2A のインポートでも同様の事象が起こり得ますが、実行検証していません。

設定インポートのプレビューと実行は異なる ID を使うため、応答を失った実行をプレビュー ID では確認できません。実行が `running` を返したら実行 ID をコピーして状態を照会します。同じ ID の `dry_run=false` で検証済みの終端状態だけがブロックを解除します。再読み込み後に実行 ID は残らず、現在のタブのセッションストレージに真偽値の警告だけが残ります。安全に保存できなければ実行は無効です。中断や結果不明の場合、実際の設定を独立して確認し、元の要求が後から完了する可能性を理解したうえで再プレビュー・再試行してください。保存可能な場合は同じタブの再読み込み後も警告が残りますが、他のタブや終了したセッションは対象外で、サーバー側の冪等性も保証しません。

コンソールでワークロード ID とスコープ付き認証情報を管理できます。既存の認証情報にはワークロードの現在の権限とスコープが適用され、スコープを広げると既存の認証情報の権限も広がります。認証情報は一度だけ表示されます。発行結果が不明な場合は再試行前に一覧を確認してください。バージョン検査付きの発行には、管理ルートと認証情報サービスが同じワークロードストアを使用し、標準 JDBC ストレージファクトリーが作成した権威あるトランザクション領域を共有する必要があります。ストレージが未対応または不一致の場合は HTTP 503 を返します。期待バージョンを指定しない従来の発行 API の動作は変わりません。概要はヘルスと権限のあるメトリクスを別々に取得し、システムログや依存先の準備完了を保証しません。

gRPC 管理の `timeout_ms` と `max_message_bytes` は許容範囲内の整数である必要があり、小数は拒否されます。作成時は省略または null で既定値を使い、更新時は省略すると既存値を保持し、明示的な null は拒否します。 gRPC 更新時に `version` を指定する場合、符号付き 64 ビット整数で表現できる非負の JSON 整数が必要です。省略時は従来どおりです。

**Roots** はプロセスのメモリに保持され、再起動で消去され、レプリカ間で共有されません。バージョン条件がないため、変更や削除の前に現在値を確認してください。

**API トークン**の管理には対話型セッションが必要です。権限と任意のチーム ID を指定します。チームを空にすると公開スコープです。発行されたトークンは一度だけ表示され、ページのメモリにのみ保持されます。不要なトークンは一覧から失効できます。

権限の横の「?」で権限名の説明と例を確認できます。トークンの権限は選択範囲における本人の権限を超えられません。有効期間は正の整数を入力し、分・時間・日・年（1 年は 365 日）を選択します。日数の固定上限はありませんが、正確に表現できない値やサーバーの時刻範囲外の値は拒否されます。

## ユーザーとチームの管理

`/console/` の **Identity & Teams** を開きます。**ユーザー**タブの `GET /users` はプラットフォーム管理者のみが使用できます。ユーザーの作成は `POST /users` を使用し、サーバー側のパスワードポリシーが適用されます。UI は新しいユーザーに**管理者権限を自動付与しません**。パスワードはブラウザストレージに保存されず、成功・失敗のいずれの場合もフォームから消去されます。

**チーム**タブの `GET /teams` は、サーバーが許可した可視範囲のチームだけを返します。`POST /teams` には `teams.create` 権限が必要です。権限がない場合は HTTP 403 となり、UI は認可を回避しません。**View members** から可視チームの `GET /teams/{id}/members` を表示します。サーバーが `can_manage_members=true` を返した場合にのみ追加・削除 UI を表示し、`POST /teams/{id}/members` と `DELETE /teams/{id}/members/{user}` は対象チームの `teams.manage_members` 権限をサーバー側で再確認します。UI で付与できるロールは `viewer` と `developer` のみで、管理者への昇格はできません。

チームメンバー追加 API は今回対象となったユーザーのみを返します。追加・削除時にユーザー ID と別ユーザーの名前やメールが衝突した場合は、正確な不変ユーザー ID を優先し、誤ったアカウントへの操作を防ぎます。チーム一覧・詳細・メンバー・外部招待待機中のメンバーを参照する際は、対象チームの `teams.read` 権限を検証します。他チームの権限や所属だけではアクセスできません。

**保留中の OIDC 外部 ID：**チームのメンバー画面で **Pending external OIDC members** を展開し、`GET /teams/{id}/external-members` を確認します。`teams.manage_members` 権限がある場合のみ `POST /teams/{id}/external-members` で追加し、`DELETE /teams/{id}/external-members/{pending}` で削除できます。ルールは信頼された HTTPS issuer と、正確な大文字小文字を保持する `sub` または IdP が `email_verified=true` と確認したメールアドレスのいずれか一つを紐づけます。既存ローカルユーザーへのメールだけによる自動統合は行いません。UI で指定できる役割は `viewer`、`developer` に限定します。

**チームロールの原子的な置き換え：**メンバー一覧の **Change role** は `viewer` と `developer` のみを対象とします。`PUT /teams/{id}/members/{user}/role` の JSON 本文に `expected_role` と `role` の両方が必要です。追加専用の従来の `POST /teams/{id}/members` と異なり、同一トランザクションでメンバー行をロックし、旧ロールを照合してから通常のチームロールを削除・置換します。古い画面からの競合は HTTP 409 となります。`team_admin`、他チーム、グローバルロールは変更できません。失効した権限は後続の Session/API Token リクエストで再評価され、委任トークンの再発行が必要になる場合があります。

**競合と権限失効：**ロール変更で HTTP 409 が返された場合、古い編集画面を閉じ、チームとメンバーを再読込して再確認を求めます。HTTP 403 の場合、開いているチームの変更操作を無効化します。チーム自体が参照不可になった場合はダイアログを閉じます。**管理者移譲と互換性：**`DELETE /teams/{id}/members/{user}` は最後の `team_admin` または最後の有効な `team_admin` を削除しようとすると **HTTP 409** を返します。無効化された予備管理者では、管理可能な状態を維持できません。これは HTTP API の意図的な安全性向上であり、唯一の管理者を削除していたクライアントは先に移譲が必要です。`POST /teams/{id}/admin-transfer` の本文には `from_user_id` と `to_user_id` を指定し、後任は既存チームメンバーである必要があります。インタラクティブなセッションで本人が移譲するか、インタラクティブなプラットフォーム管理者が代行する場合のみ許可され、API Token は拒否します。トランザクション内でチームと両メンバーをロックし、後任に `team_admin` を付与してから前任者の権限を削除します。前任者の一般ロールは保持され、何もなければ `viewer` を付与します。競合、無効な後任アカウント、すでに管理者の後任は 409 です。従来の Java `IdentityStore.removeTeamMember()` は内部互換のため以前の動作を維持します。

**GA セキュリティ変更 — 管理者権限の付与：**通常の `POST /teams/{id}/members`、`POST /teams` の初期メンバー、`POST /teams/{id}/external-members` の OIDC 招待は、`viewer` と `developer` のみを許可します。`team_admin` と旧別名 `owner` は、管理者セッションや高権限 API Token からの要求でも **HTTP 403** です。バッチ要求は全件を更新前に拒否します。新しいチームの作成者には `teams.create` の既存仕様どおり初期 `team_admin` が付与されます。既存のユーザーに管理者ロールを付与するには、**インタラクティブなプラットフォーム管理者**が監査対象の `POST /users/{id}/roles` を使用します。API Token からの `team_admin` / `platform_admin` 付与、`is_admin=true` や特権 `role_assignments` を伴うユーザー作成は拒否されます。通常のユーザー/ロール自動化は継続可能です。**移行：**既存の OIDC 待機レコードに `team_admin` がある場合、ログイン時のユーザー作成・チーム権限の適用前に認証を拒否します。既にマッピングされたユーザーも同様です。`teams.manage_members` 権限を持つ管理者が旧レコードを削除し、通常ロールで再登録してから、対話的なプラットフォーム管理者が昇格を承認してください。Java ストアの内部シード API は互換性のため保持されます。

**無効化された管理者からの復旧：**有効な管理者が残る場合、無効化された予備管理者は削除できます。無効な管理者しか残っていない場合、対話的なプラットフォーム管理者が既存の有効なメンバーに役割を移譲できます。上記 HTTP 保護は直接 SQL 変更や旧 Java 内部削除 API を制約しません。

### ID と API トークンの安全性

ID 管理と API トークン管理の応答（認証失敗を含む）には `Cache-Control: no-store` と `Pragma: no-cache` が付与されます。ユーザーが委任した API トークンは**リクエストごとに** JDBC のアカウント状態、チーム所属、ロール権限を再確認します。メンバー削除、権限取り消し、アカウント無効化後、古い JWT が有効期限まで以前の権限を保持することはありません。運用では対象トークンを明示的に失効させて再発行してください。bootstrap 身分で発行された旧トークンは bootstrap 管理資格情報が設定されている間に限り有効です。`is_active` はトークン記録の期限・失効状態であり、現在のユーザー権限の保証ではありません。

### インタラクティブセッション管理

コンソールの **My Sessions** で `GET /auth/sessions` から本人の有効セッションを確認できます。API は**インタラクティブなセッション JWT のみ**を受け入れ、API Token と bootstrap 資格情報を拒否します。最大 100 件を返し、日時は Unix **秒**です。`count` は返却された件数で、アカウント全体の総数ではありません。`DELETE /auth/sessions/{sessionId}` で本人のセッションを個別に失効させ、`POST /auth/logout-all` で全セッションを失効させます。現在のセッションの失効または全セッションのログアウト時には、メモリ内の資格情報と該当する保存済みセッション JWT を直ちに消去します。セッション ID はマスクされ、生の JWT と完全な JTI は表示されません。

**チーム検索：**`GET /teams?search_query=engineering` は、呼び出し元に閲覧権限のあるチームだけを対象とし、名前と説明文の大文字・小文字を区別しない部分一致検索を行います（最大 500 文字）。検索語が未指定または空白なら従来の一覧を返し、重複パラメーター・制御文字・超過長は HTTP 400 となります。権限のないチームは検索でも公開されません。上流の `slug`、カーソル、`skip`/`limit` のページングには未対応のため、ContextForge と**部分的に**一致する機能です。


ユーザー一覧ではローカル対話型セッションから通常のグローバル `platform_viewer` ロールを追加できます。既存ロールの置換ではなく、現在の API ではグローバルロールの一覧表示や取り消しはできません。最終的な認可はサーバー側で行います。

## 監査ログ

`/console/` でサインイン後、**監査ログ**タブを開きます。この画面は読み取り専用で、サーバー側の `audit.read` 権限が必要です。ログイン済みでも権限がなければ HTTP 403 を返します。ユーザー ID、操作の種類、成否で絞り込めます。20 件表示する場合は `/audit?limit=21&offset=0` を使用します。API の `count` は**今回取得した件数**であり、全件数ではありません。認証情報を切り替えたり削除したりすると、古い一覧を破棄し、処理中のリクエストを中止します。この画面では現在のフィルターで監査記録をエクスポートできます。サーバーは別途 `audit.export` 権限を検証します。1 ページは最大 250 件で、ページごとに個別の JSON ファイルとしてダウンロードされます。続きがある場合は各ページを順にダウンロードして保存し、必要なら現在のページを再ダウンロードできます。フィルターまたは認証主体を変更すると続行状態は消去されます。ファイルにはサーバーが返す記録のフィンガープリントが保持され、機密情報が含まれる場合があります。ダウンロードはアーカイブ確認ではありません。エクスポートの時刻上限はデータベースのトランザクションスナップショットではなく、同時書き込みや保持期間による削除が完全性に影響する場合があります。

**JVM RC の異常終了からの回復テスト：**GA 候補はデータが入った MySQL で同じ JVM パッケージを起動し、Gateway/Tool の永続化と匿名管理 API の HTTP 401 を確認します。その後、検証済み JVM を `SIGKILL` で強制終了し、同一パッケージを再起動して再検証します。スタンドアロン JVM RC と二つの配布形式を持つ RC の Native ビルド前にのみ実施し、通常 CI では実行しません。バージョン間のスキーマ・ダウングレードやロールバックの証拠にはなりません。

**旧コア移行履歴の互換性：**実際の PostgreSQL/MySQL と H2 テストで、従来の `clever_schema_version`（バージョン 1–8）からモジュール別履歴へ安全に橋渡しし、Gateway/Resource データを保持することを確認します。このテストは現在の物理スキーマを使用しており、**過去の Clever バイナリや旧スキーマからのアップグレードを証明しません**。その検証には固定された旧版リリースと旧版のデータベースバックアップが必要です。

**データベースのダウングレード保護：**起動時、ロードされた各移行モジュールと旧コア履歴を確認し、現在の Clever バイナリが知らない移行バージョンがあれば、新たな DDL の適用前に起動を拒否します。古いバイナリが新しいスキーマへ誤って書き込むことを防ぐための保護であり、データベースに移行履歴が存在するモジュールが現在の配布物から**欠落**している場合も、既知バージョンがすべて正常でも起動を拒否します。対応するモジュールを復元するか、検証済みのデータ・スキーマ廃止手順を使用してください。移行履歴の削除による回避は禁止です。自動ロールバックやバックアップ復元を実行する機能ではなく、実際の復旧には検証済みバックアップとバージョン別手順が必要です。

**RC の MySQL 論理バックアップ復元テスト：**JVM の異常終了回復後、データが入ったテスト用 MySQL スキーマを一時ディレクトリへダンプし、**別の**使い捨てスキーマへ復元します。同じ JVM 候補を一度だけ起動し、Gateway/Tool の永続化と匿名管理 API の HTTP 401 を再確認します。機密情報を含むダンプは CI Runner の一時領域だけに保持し、配布物へアップロードしません。この証拠は**同一バージョンの MySQL 論理バックアップ復元**に限り、バージョン間のアップグレード／ロールバックや PostgreSQL 復元の保証ではありません。

**初回 GA のアップグレード範囲：** 前回のプレリリースは変更履歴の参照に使用できます。バージョン間のアップグレードをサポートするには、リリース済みの基準版と代表的な移行元スキーマで検証が必要です。

## 運用コマンド

systemd/Docker ではフォアグラウンドの `run` を推奨します。手動のバックグラウンド運用では `start`、`status`、`stop`、`restart` を使用します。停止中の `status` は終了コード 3 を返すことがあります。起動エラーは `logs/clever.log` を確認してください。PID の再利用による誤停止を防止します。

```bash
./bin/clever run
./bin/clever start
./bin/clever status
./bin/clever stop
./bin/clever restart
```

## MCP プロトコル

下流データプレーンは **MCP `2026-07-28` のみ**をサポートします。旧版の初期化ハンドシェイクやセッション ID はサポートしません。クライアントのプロトコル版を合わせてください。

## セキュリティと本番チェック

- 本番では TLS と認証を必須にし、Bearer Token をリポジトリへ保存しないでください。
- TCP の既定ポートは 6011 で、HTTP/3 の UDP ポートは TCP ポートに従います。証明書と鍵を設定すると TCP の TLS は既定で有効です。隔離テストで平文 h1/h2c と TLS HTTP/3 を同じポート番号で使う場合は、`CLEVER_TCP_TLS_ENABLED=false` を設定し、h2c と HTTP/3 を有効にします。
- Linux 上の Clever は、既定で単発の `POLLIN` を使用して io_uring を起動します。JVM オプション `-Dio.netty.iouring.pollAddMultishotEnabled=true` でマルチショットポーリングを有効にできます。
- DB パスワード、JWT 署名鍵、暗号鍵を保護してください。`conf/clever.env` は管理者管理の非公開ファイルとしてのみ使用してください。
- SSRF 対策を維持するため、必要な内部ホストだけを許可してください。
- JVM と Native の検証は独立して行い、正確な SHA、アーカイブのダイジェスト、実行結果を確認してください。
- 公開 GA バイナリの前に LICENSE、NOTICE、サードパーティーのライセンス表記を承認してください。

## トラブルシューティング

- `java` が見つからない場合：Java 25 をインストールし、`JAVA_HOME` または `CLEVER_JAVA` を指定します。
- 401/403：セッション/API Token、RBAC 権限、チーム範囲を確認します。認証を無効化して回避しないでください。
- 内部バックエンドに接続できない：許可ホスト、ネットワーク、TLS 設定を確認します。
- HTTP/3 の失敗：証明書、ホスト名の検証、UDP ポートを確認します。
- 起動ロックやシンボリックリンクの警告：実行状態と実ディレクトリを確認し、有効なロックを無断で削除しないでください。

## 関連技術資料

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge capability baseline](../../CONTEXTFORGE_V1_0_11_PARITY.md)

## LLM ゲートウェイの設定

1. 両レプリカに共通のプライマリ DB、JWT 署名鍵、暗号鍵を設定します。プラットフォーム管理者として `/console/` にサインインし、**LLM gateway → Platform catalog** を開きます。
2. **Providers** に上流 URL と認証情報を登録します。**Model aliases** で `chat` を作成し、プロバイダーと上流モデル ID を指定します。チーム単位で利用する場合は **Manage team access** でモデルを付与します。キーを保存済みの上流 URL を変更するときは、同時にキーを置き換えるか消去します。
3. **Platform catalog → Caller tokens** でトークンを作成して `chat` を許可します。一度だけ表示される値をシークレット管理ツールに保存します。モデルを選択しない場合はどのモデルも利用できません。ローテーションは、新規発行、クライアントの切り替え、旧トークンの失効の順で行います。 **Granted models** ではモデルの許可を変更し、同じトークンを一時停止・再開できます。再開後も元のトークン値を使用でき、使用量とクォータは同じ呼び出し元 ID に紐づきます。
4. **Quotas** でモデルまたは呼び出し元トークン ID を指定し、RPM、同時実行数、TPM、UTC 日別トークン数を正の整数で設定します。空欄は制限解除です。**Usage** ではモデルと呼び出し元で絞り込めます。プラットフォームカタログにはグローバルの `llm.manage` が必要です。チームの読み取りには `llm.read`、変更には `llm.manage`、トークン管理には権限を持つ管理セッションが必要です。

OpenAI Python SDK をインストールし、`CLEVER_BASE_URL` にゲートウェイのルート URL、`CLEVER_CALLER_TOKEN` にトークンを設定します。

```python
import os
from openai import OpenAI

with OpenAI(base_url=os.environ["CLEVER_BASE_URL"].rstrip("/") + "/v1",
            api_key=os.environ["CLEVER_CALLER_TOKEN"], max_retries=0) as client:
    print([m.id for m in client.models.list().data])
    chat = {"model": "chat", "messages": [{"role": "user", "content": "Hello"}]}
    print(client.chat.completions.create(**chat).choices[0].message.content)
    with client.chat.completions.create(**chat, stream=True,
            stream_options={"include_usage": True}) as stream:
        for chunk in stream:
            if chunk.choices:
                print(chunk.choices[0].delta.content or "", end="")
            elif chunk.usage:
                print(chunk.usage.total_tokens)
```

| エンドポイント・項目 | 対応範囲 |
| --- | --- |
| `GET /v1/models` | 許可済みで利用可能なモデル別名 |
| `POST /v1/chat/completions` | 公開別名を指定し JSON または SSE のテキスト応答を一件取得 |
| `POST /v1/embeddings` | 埋め込み対応のエイリアスで単件またはバッチのベクトルを取得 |
| `POST /v1/rerank` | Rerank エイリアスでテキスト文書を順位付け |
| `POST /v1/audio/speech` | 音声合成エイリアスで音声を生成 |
| `POST /v1/images/generations` | 画像生成エイリアスでラスター画像を生成 |
| `POST /v1/responses` | ステートレスなテキストと関数ツールの Responses。JSON と SSE に対応 |
| `messages` | 空でない配列。ロールは developer/system/user/assistant、内容は文字列 |
| `temperature`、`top_p`、`presence_penalty`、`frequency_penalty` | 順に 0–2、0–1、−2–2、−2–2 |
| `max_tokens` または `max_completion_tokens`、`n`、`stop` | 正の32ビット整数を一つ、候補一つ、文字列一つまたは1–4個 |
| `stream`、`stream_options.include_usage` | 真偽値。最終使用量はプロバイダーの報告に依存 |

単一プロバイダーに直接接続する `vendor/*` のようなエイリアスを登録し、上流モデルに `*` を指定すると、モデル群を利用できます。呼び出し元にワイルドカードエイリアスを許可します。完全一致のエイリアスが優先され、同じワイルドカードに一致するモデルは上限を共有します。[ワイルドカードモデルエイリアス](../../llm-registry.md#wildcard-model-aliases)

OpenAI 互換プロバイダーの決定モデルにエイリアスを設定し、呼び出し元に権限を付与すると、テキストの分類や段階評価ができます。`POST /v1/decisions` には質問の配列を、`POST /v1/systemone` には名前付きの質問を送信します。[決定モデル](../../llm-registry.md#decision-models)

OpenAI 互換プロバイダーにファイル用のエイリアスを作成し、呼び出し元に権限を付与します。アップロード時に `X-Clever-Model` で指定し、返されたファイル ID でメタデータの取得、ダウンロード、削除を行います。[ファイル API](../../llm-registry.md#files)

同じプロバイダーのバッチまたはファインチューニング用エイリアスとファイル用エイリアスを呼び出し元に付与します。データセットをアップロードし、公開ファイル ID でジョブを作成します。ジョブ ID で最新の状態を取得できます。[非同期ジョブ](../../llm-registry.md#batch-and-fine-tuning-jobs)本番スナップショットを使う場合、ファイルのひも付けと削除は非同期で保存されます。アップロードしたファイルはデータベースでひも付けが確認されるまで読み取りやジョブ入力に使えず、他のノードには更新後に反映されます。キュー満杯時は上流送信前に変更を拒否し、異常終了時は未保存のひも付けが失われる場合があります。 バッチとファインチューニングのジョブの紐付け、状態、イベントカーソルも非同期で保存されます。新しいジョブはデータベースで紐付けが確認されるまで照会できません。保存待ちの状態はノード間で一時的に異なり、最終的にはデータベースに最初に保存された終端状態が優先されます。生成ファイルは保存とスナップショット更新後に読み取れます。同じプロバイダーのジョブ ID が重複すると、未確認のハンドルは無効になります。 関連するチームやリソースが削除され、データベース制約で拒否された紐付けは無効になり、後続の書き込みを妨げません。

認可された智譜 AI の動画生成エイリアスでテキストを送信し、ジョブの状態を確認して MP4 をダウンロードします。Gemini GenerateContent エイリアスでは Gemini SDK のテキスト生成と対応する関数呼び出しを利用できます。[動画ジョブ](../../llm-registry.md#asynchronous-video-generation) · [Gemini API](../../llm-registry.md#gemini-generatecontent)本番スナップショットを使う場合、動画ジョブのひも付けと状態は非同期で保存されます。送信ノードでは未保存の状態を読めますが、他のノードには保存と更新の後に反映されます。書き込みキュー満杯時は上流への送信前に新しい変更を拒否し、異常終了時は未保存のひも付けが失われる場合があります。リクエスト識別子を検証できないプロバイダーでは、動画ジョブの照会やダウンロードにデータベースでのひも付け確認が必要です。保存時に同じプロバイダーのタスク ID が既にひも付いていると判明した場合、未保存のハンドルは無効になります。

認可された Realtime エイリアスでテキストと音声の WebSocket セッションを開始できます。管理されたパススルーでは、プロバイダーの固定 HTTP メソッドとパスを呼び出し元に許可できます。[Realtime WebSocket](../../llm-registry.md#realtime-websocket) · [管理されたパススルー](../../llm-registry.md#governed-passthrough)

`passthrough_match` にパス接頭辞、受信 Host、または両方を設定すると、許可されたパススルー操作を独自のパスで呼び出せます。[プロバイダー操作のマウント](../../llm-registry.md#mount-a-provider-operation)

埋め込みモデルのエイリアスを設定するときは、モデルの機能を **Embeddings** にし、呼び出しトークンにそのエイリアスを許可します。SDK では `client.embeddings.create(model="search-embedding", input=["文書1", "文書2"])` を使用できます。使用量はトークン、エイリアス、実際のプロバイダー別に集計されます。 [Embeddings API](../../llm-registry.md#embeddings)

モデル機能を **Rerank** に設定し、互換性のある `/rerank` エンドポイントを提供するプロバイダーを選びます。呼び出しトークンにエイリアスを許可し、クエリ、テキスト文書の一覧、必要に応じて `top_n` を送信します。結果は並べ替え前の文書インデックスで示されます。 [Rerank API](../../llm-registry.md#rerank)

Speech エンドポイントを提供する OpenAI 互換プロバイダーで**音声合成**を選び、呼び出しトークンにエイリアスを許可します。`client.audio.speech.create(model="speaker", voice="alloy", input="こんにちは")` でバイナリ音声を生成できます。SDK はストリーミングでのダウンロードにも対応しています。 [Speech API](../../llm-registry.md#speech)

OpenAI 互換プロバイダーのモデルエイリアスで**画像生成**を選び、呼び出しトークンにエイリアスを許可します。`client.images.generate(model="illustrator", prompt="青い自転車")` を呼び出し、`data[0].b64_json` をデコードすると画像を取得できます。応答には PNG、JPEG、WebP のいずれかの画像が 1 枚含まれます。 [Image Generation API](../../llm-registry.md#image-generation)

ファイルをアップロードするには、互換エイリアスに**画像編集**、**音声文字起こし**、または**音声翻訳**の権限を設定し、呼び出しトークンに許可します。OpenAI SDK の `client.images.edit`、`client.audio.transcriptions.create`、`client.audio.translations.create` で multipart を送信できます。**クォータ → 条件付きクォータポリシー**で、呼び出し元、モデル、プロバイダーの一致条件に応じたリクエスト上限と停止時間帯を設定できます。 [Image Editing API](../../llm-image-editing.md) · [Audio Upload API](../../llm-audio-upload.md) · [Conditional Quotas](../../llm-registry.md#conditional-request-quotas)

対応するエイリアスの機能を **Responses API** に設定し、呼び出しトークンにそのエイリアスを許可します。`client.responses.create(model="respond", input="こんにちは")` で呼び出し、会話を続ける場合は履歴とツールの結果を次のリクエストに含めます。 上流が Chat Completions または Anthropic Messages に対応する場合は、Chat アダプター経由の Responses API を選択します。呼び出し側は引き続き `/v1/responses` を使用します。 応答を保存できるネイティブ上流では、ステートフル Responses API を選択し、同じエイリアスの次のリクエストで返された ID を `previous_response_id` に指定します。 [Responses API](../../llm-registry.md#responses-api)

Responses は対応する Chat ターゲットでインライン WAV または MP3 音声を、対応する OpenAI ターゲットでインライン PDF を受け付けます。[インライン音声と PDF](../../llm-registry.md#inline-audio-and-pdfs)

旧式のエンドポイントに対応する OpenAI 互換プロバイダーで、エイリアスの機能を **Text Completions** に設定し、呼び出しトークンに許可します。`client.completions.create(model="text", prompt="一文を書いてください。")` で JSON を取得し、`stream=True` を追加すると SSE を使用できます。[旧式のテキスト補完](../../llm-registry.md#legacy-text-completions)

プロバイダーのプロトコルに **Anthropic Messages** を選び、Anthropic API のプレフィックスとキーを入力します。Claude 用の Chat エイリアスを `client.chat.completions` で呼び出せます。JSON、SSE、関数ツール、使用量が変換されます。 [Anthropic Messages](../../llm-registry.md#anthropic-messages-provider)

ネイティブ Claude のエイリアスでは、モデルエイリアスで Anthropic プロンプトキャッシュを有効にし、有効期間を 5 分または 1 時間、ブレークポイントの上限を 1 または 2 に設定できます。使用量レポートではキャッシュの読み取りと書き込みを分けて表示します。 [Anthropic プロンプトキャッシュ](../../llm-registry.md#anthropic-prompt-caching)

Azure OpenAI を使用する場合は、プロバイダーのプロトコルで **Azure OpenAI** を選び、リソースのオリジンを入力します。上流モデル ID には Azure のデプロイ名を指定し、API キーまたは Entra サービス プリンシパルの資格情報を使用します。[Azure の設定と API バージョン](../../llm-registry.md#azure-openai-provider)

**AWS Bedrock** にはリージョンの Runtime URL と SigV4 の認証情報 JSON を、**Google Vertex AI** にはプロジェクトとロケーションを含む URL とサービス アカウントの鍵を設定します。どちらも Chat と特定のテキスト埋め込みモデルに対応します。 [Bedrock の設定](../../llm-registry.md#aws-bedrock-provider) · [Vertex AI の設定](../../llm-registry.md#google-vertex-ai-provider)

Anthropic SDK は Clever の呼び出しトークンを API キーに使い、許可済みの Chat エイリアスで `/v1/messages` を呼び出せます。Anthropic または指定したフィールドに対応する OpenAI 互換 Chat プロバイダーを利用できます。SSE は `message_stop` で終了します。`/v1/messages/count_tokens` ではネイティブの Anthropic またはトークン計数に対応する Vertex AI または Bedrock Runtime の Claude ターゲットを使用できます。リクエスト数と同時実行数の制限が適用され、見積もりは推論使用量に含まれません。 [Anthropic クライアント設定](../../llm-registry.md#anthropic-messages-clients)

呼び出し元とモデルの両方で受付可能なことが条件です。RPM/TPM は UTC の分単位、日次上限は UTC の午前零時に更新されます。受付時に1トークンを仮計上し、元の時間枠に一度だけ実績を反映します。実行中の要求により上限を超える場合があります。プロバイダーの報告がない場合、対象の Chat テキストまたはツール呼び出しには推定値を適用します。使用量レポートでは推定値を別に表示し、使用量が不明なときは仮計上の1を維持します。キャッシュ分は入力に含まれ、不明はゼロと区別されます。 完了、切断、タイムアウトで同時実行枠を解放します。レプリカ停止時は上流要求の制限時間に1秒を加えた時点でリースが失効します。

モデル別名の「Routing policy」で、同じチームの別のプロバイダーを最大 2 件追加します。それぞれのモデル ID を入力して優先順に保存します。優先度の高いグループを先に試し、同じ優先度の中で選択した方式を適用します。優先度が同じ場合、順序付きフェイルオーバーでは最初にプライマリを使います。Quotas ではプロバイダーの共有上限を設定でき、Usage ではプロバイダー別の試行数を確認できます。ストリーム開始後に中断すると、そのリクエストは終了します。 順序付きフェイルオーバー、重み付きラウンドロビン、セッションアフィニティを選択できます。重みは 1〜100 です。セッションアフィニティでは `X-Clever-Session-ID` を送信します。 同じ画面で切り替え先の上限、ターゲットごとの再試行回数、待機時間、再試行する上流ステータス、Retry-After の上限を設定できます。 同じ画面でターゲットのヘルスチェックを有効にし、連続失敗のしきい値、クールダウン時間、各ターゲットの状態を設定・確認できます。通常の推論リクエストで復旧を確認します。 ルーティングでは最小コスト、最小遅延、最小負荷も選べます。最小コストは同じ通貨の最新価格を使い、本番 LLM スナップショットが有効な場合、最小遅延、最小負荷、ヘルスのクールダウンは各ゲートウェイプロセスのローカル状態を使い、再起動で初期化されます。復旧リースはレプリカ間で共有されません。無効な場合は従来のデータベース共有状態を使います。

「費用と予算」で上流モデルの料金、試行ごとの仮確保額、チームの日次、週次、月次、四半期の上限を設定し、通貨ごとに推定費用と仮確保額を確認できます。 本番 LLM スナップショットを有効にすると、クォータと予算の受付は最後に読み込んだ設定と各プロセスのローカル仮確保を使います。レプリカ間で共有上限が厳密に適用される保証はありません。使用量とクォータのカウンターは非同期で保存され、キュー満杯やプロセスの異常終了により未保存の記録が失われる場合があります。JDBC バックエンドは MCP 本番スナップショットを無効にしても LLM スナップショットを使用します。ストレージのトランザクション領域を検証できない場合は起動しません。

プロセス内の使用量パブリッシャーは並列コンシューマーを使い、既定の共有容量は 10,000 件です。待機中、再試行待ち、実行中の書き込みを含み、`CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY` に正の整数を設定して変更できます。処理中の要求の記帳追跡には別途 8,192 件の固定上限があり、上限到達後はキューに空きがあっても新規要求の記帳が失われる場合があります。同じ要求のイベントは投入順に処理し、失敗したグループの待機中も他の要求を処理できます。再試行可能な SQL 書き込みエラーは、初回試行の後に最大 3 回、固定の 1 秒間隔で再試行します。`CLEVER_LLM_USAGE_WRITE_MAX_RETRIES` で回数（0 以上、0 は再試行なし）、`CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS` で間隔（正の整数、ミリ秒）を設定できます。再試行を使い切った書き込みと、満杯のキューに追加された新規書き込みは破棄します。確認されたデータ・制約エラーや無関係な実行時エラーも直ちに破棄します。破棄のたびに `clever_llm_usage_write_failures_total` を増やし、累計破棄数が 2 のべき乗に達したときにログを記録します。正常終了時も全コンシューマーを最大 10 秒しか待たないため、残った書き込みは失われる場合があります。型付きイベント境界は永続化やメッセージブローカーへの配送を提供しません。 アカウントのクールダウン書き込みは従来どおりです。データベースのコミットが成功しても確認応答が失われた場合、再試行で制限回数が再加算され、クールダウンが延長されることがあります。これは使用料金の精算とは別です。

DashScope Fun-ASR モデルには音声 1 秒あたりの単価を設定します。Clever は切断前に報告された分も含め、プロバイダーが報告した音声の長さに基づいて WebSocket タスクごとに精算します。[モデル料金](../../llm-registry.md#spend-estimates-and-team-budgets)

`/v1/chat/completions` で `tools` に関数を定義し、応答の `tool_calls` を読み取ります。アプリケーションで引数を検証して実行し、`tool_call_id` を含む `tool` メッセージで結果を返します。[関数呼び出しの形式](../../llm-registry.md#function-tools)

JSON 出力には、`response_format` に対応する OpenAI 互換モデルを `/v1/chat/completions` で指定します。JSON モードには `json_object`、構造化出力には `json_schema` を使用します。SSE でも同じ指定を使えます。[構造化出力](../../llm-registry.md#structured-output)

`/v1/chat/completions` で推論モデルを使う場合は、OpenAI 互換のターゲットを選び、モデルが対応する `reasoning_effort` を指定します。`reasoning_content` は回答と個別に読み取り、プロバイダーがツール呼び出しの履歴に要求する場合はアシスタントメッセージに保持します。[推論モデル](../../llm-registry.md#reasoning-models)

画像対応モデルでは、ユーザーメッセージに `text` と `image_url` のパートを混在させられます。HTTPS の画像はプロバイダーが取得し、インラインの Base64 画像はリクエストサイズの上限に含まれます。[画像の入力形式](../../llm-registry.md#typed-content-and-image-input)

Chat で音声を入力するには、エイリアスの機能を **Chat Completions with audio input** に設定し、音声対応の OpenAI 互換または Azure OpenAI のターゲットを選択します。ユーザーメッセージの `input_audio` パートに Base64 でエンコードした WAV または MP3 を指定します。JSON と SSE は通常のテキストまたはツール呼び出しを返します。[音声入力の形式](../../llm-registry.md#chat-audio-input)

Chat で音声を出力するには、音声出力用の機能を選択して `modalities=["text","audio"]` を指定します。バッファー応答では `message.audio`、PCM16 ストリームでは `delta.audio` を使用します。 [音声出力の仕様](../../llm-registry.md#chat-audio-output)

**Spend & budgets** では、チーム、呼び出し元、プロバイダーごとに UTC 日次予算、または IANA タイムゾーンに基づく暦週、暦月、暦四半期の予算を設定できます。呼び出し元とプロバイダーの予算は警告またはブロックを選択でき、しきい値の通知をコンソールと運用用 webhook で受け取れます。 [スコープ別予算](../../llm-registry.md#caller-and-provider-spend-budgets)

**モデルエイリアス → Chat policy** でローカルの Chat ガードレールを設定し、対象となるテキストリクエストの完全一致レスポンスキャッシュを有効にできます。 [Chat ポリシー](../../llm-registry.md#chat-guardrails-and-exact-response-caching)

同じ画面で Presidio Analyzer を接続し、認可された Embeddings エイリアスでセマンティックキャッシュを有効にできます。 [外部検査](../../llm-registry.md#external-content-safety-with-presidio) · [セマンティックキャッシュ](../../llm-registry.md#semantic-chat-response-caching)

Chat policy で意味に基づくモデルの選択、または範囲を限定したパネルと評価モデルを設定できます。 [セマンティックルーティング](../../llm-registry.md#semantic-model-routing) · [アンサンブル](../../llm-registry.md#multi-model-ensemble-and-judge)

プラットフォームカタログで OpenAI 互換または Anthropic プロバイダーの API キーアカウントを開くと、予備キーの設定、クールダウンと上流の報告使用量の確認ができます。[プロバイダーアカウント](../../llm-registry.md#manage-a-secondary-provider-api-key)

チームのモデルエイリアス画面でクライアント設定を開き、Claude Code または Codex のコマンドをコピーします。そのエイリアスに許可された Clever 呼び出しトークンを使用します。[CLI の設定](../../llm-registry.md#connect-claude-code-or-codex)

24 時間以内に SDK レスポンスの `x-clever-request-id` をルーティングの説明画面に貼り付けます。呼び出し元は自分の概要を確認できます。該当範囲の `llm.manage` 権限を持つ運用者は、選択先と試行のタイムラインを確認できます。[リクエストと試行の診断](../../llm-registry.md#request-and-attempt-diagnostics) 呼び出し元の説明は、各ノードで最近アクセスした最大 8,192 件のメモリービューを使います。他ノードや古いリクエストの最初の照会では、バックグラウンド読み取り中に説明が null になることがあります。再試行してください。データベース障害中は、そのノードに既にある説明だけを参照できます。

**401** は期限と失効、**403** はチーム権限・モデル許可・有効状態を確認します。**409** は再読込、**429** はエラーコードを確認し `Retry-After` があれば従います。**502/504** はプロバイダーと期限、**503** は依存サービスと DB を確認します。SSE 開始後のエラーや `[DONE]` を伴わない終了は不完全な応答です。[API とリースの詳細](../../llm-registry.md)
