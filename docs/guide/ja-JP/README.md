# Clever デプロイと利用ガイド

## 設定ファイル

`conf/clever.properties.example` を `conf/clever.properties` にコピーし、`clever.jwt.secret`、`clever.bootstrap.admin.username`、`clever.bootstrap.admin.password` などを設定します。JAR を直接実行する場合は作業ディレクトリの `application.properties` を使用できます。`CLEVER_CONFIG_FILE` で別のファイルを指定できます。`CLEVER_JWT_SECRET` などの環境変数はファイル設定より優先され、最後に組み込み既定値が適用されます。秘密情報を含むファイルの権限を保護してください。従来の `conf/clever.env` も利用できます。

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever は Java/GraalVM のデータプレーンと JDBC 永続化コントロールプレーンを備えた MCP ゲートウェイです。JVM 版と AOT（Native Image）版は、共通のディレクトリ構成と運用スクリプトを使用します。

## 配布パッケージの選択

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.3.42-jvm-linux-amd64.tar.gz` | 互換性のある Java 25 ランタイムが必要です（ビルド検証には GraalVM JDK 25 を使用）。JDK は同梱されません。 |
| AOT | `clever-0.3.42-aot-linux-amd64.tar.gz` | Java を必要としない Linux amd64 向けネイティブ実行ファイルです。互換性のあるシステムライブラリと、独立した Native Image リリース検証が必要です。 |

JVM パッケージには PostgreSQL と開発用 H2 が含まれ、MySQL には別途入手した Connector/J を `libs/` に配置します。Native は PostgreSQL のみをサポートします。Connector/J のネイティブ実行ファイルへの再配布権が未確認であり、H2 も PostgreSQL 限定の配布対象外だからです。これは配布方針であり、GraalVM の制限ではありません。両インストーラーの PostgreSQL・セキュリティ既定値と設定ファイル／環境変数の優先順位は同じです。Native 実行ファイルを直接起動する場合は PostgreSQL を明示的に設定してください。

> 現在はリリース候補の配布形式です。JVM RC の成功は Native GA や正式公開の承認を意味しません。公開前にプロジェクトで承認された LICENSE と NOTICE が必要です。

## 展開と起動

対象プラットフォーム向けの検証済みアーカイブを取得します。Native 版の場合は、以下の `jvm` を `aot` に置き換えてください。

```bash
VERSION=0.3.42
tar -xzf "clever-$VERSION-jvm-linux-amd64.tar.gz"
cd "clever-$VERSION-jvm-linux-amd64"
./bin/clever run
```

## 安全な設定

設定テンプレートをコピーし、運用環境で秘密情報を指定してください。このファイルは信頼済みの POSIX シェルコードとして読み込まれるため、管理者が所有し、アクセスを制限する必要があります。不審なソースの設定ファイルを実行しないでください。本番環境では外部のシークレット管理と MySQL/PostgreSQL を推奨します。デフォルトの H2 ファイル DB はクラスタ運用向けではありません。

```bash
cp conf/clever.env.example conf/clever.env
chmod 600 conf/clever.env
# Edit conf/clever.env: protect real passwords, signing/encryption keys,
# and configure CLEVER_DB_URL/CLEVER_DB_USER/CLEVER_DB_PASSWORD.
# Typical production: CLEVER_AUTH_REQUIRED=true
```

### オプションの Direct Proxy 多段階対話

ルート `/mcp` の Direct Proxy `input_required` は**デフォルトで無効**です。有効にするには、永続 JDBC ストレージと `CLEVER_ENCRYPTION_KEY` を設定し、`CLEVER_DIRECT_PROXY_ENABLED=true` および `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true` を明示してください。非同期 Tasks の設定は別です。上流の継続状態は暗号化され、クライアントには有効期限 2 分の使い捨てローカルハンドルのみを返します。ハンドルは元の Tool 引数、認証情報、Gateway バージョン、要求メソッドに結び付き、各段階で新しく発行されます。消費済みハンドルの上流失敗や OAuth 401 を**自動再送しません**。その場合は Tool 対話を最初からやり直してください。上流応答に空でない `requestState` と `inputRequests` の両方がない場合は拒否します。Virtual Server と AppBridge には適用されません。

## 管理コンソールと認証

サービスの HTTP(S) アドレスの `/console/` を開きます。UI は**簡体字中国語と英語のみ**に対応し、日本語はドキュメントで提供します。画面は言語設定だけを保存し、Bearer 認証情報はページメモリ内に保持します。RBAC とチームの可視性はサーバー側で検証されます。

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

## ユーザーとチームの管理

`/console/` の **Identity & Teams** を開きます。**ユーザー**タブの `GET /users` はプラットフォーム管理者のみが使用できます。ユーザーの作成は `POST /users` を使用し、サーバー側のパスワードポリシーが適用されます。UI は新しいユーザーに**管理者権限を自動付与しません**。パスワードはブラウザストレージに保存されず、成功・失敗のいずれの場合もフォームから消去されます。

**チーム**タブの `GET /teams` は、サーバーが許可した可視範囲のチームだけを返します。`POST /teams` には `teams.create` 権限が必要です。権限がない場合は HTTP 403 となり、UI は認可を回避しません。**View members** から可視チームの `GET /teams/{id}/members` を表示します。サーバーが `can_manage_members=true` を返した場合にのみ追加・削除 UI を表示し、`POST /teams/{id}/members` と `DELETE /teams/{id}/members/{user}` は対象チームの `teams.manage_members` 権限をサーバー側で再確認します。UI で付与できるロールは `viewer` と `developer` のみで、管理者への昇格はできません。

チームメンバー追加 API は今回対象となったユーザーのみを返します。追加・削除時にユーザー ID と別ユーザーの名前やメールが衝突した場合は、正確な不変ユーザー ID を優先し、誤ったアカウントへの操作を防ぎます。チーム一覧・詳細・メンバー・外部招待待機中のメンバーを参照する際は、対象チームの `teams.read` 権限を検証します。他チームの権限や所属だけではアクセスできません。

**保留中の OIDC 外部 ID：**チームのメンバー画面で **Pending external OIDC members** を展開し、`GET /teams/{id}/external-members` を確認します。`teams.manage_members` 権限がある場合のみ `POST /teams/{id}/external-members` で追加し、`DELETE /teams/{id}/external-members/{pending}` で削除できます。ルールは信頼された HTTPS issuer と、正確な大文字小文字を保持する `sub` または IdP が `email_verified=true` と確認したメールアドレスのいずれか一つを紐づけます。既存ローカルユーザーへのメールだけによる自動統合は行いません。UI で指定できる役割は `viewer`、`developer` に限定します。

**チームロールの原子的な置き換え：**メンバー一覧の **Change role** は `viewer` と `developer` のみを対象とします。`PUT /teams/{id}/members/{user}/role` の JSON 本文に `expected_role` と `role` の両方が必要です。追加専用の従来の `POST /teams/{id}/members` と異なり、同一トランザクションでメンバー行をロックし、旧ロールを照合してから通常のチームロールを削除・置換します。古い画面からの競合は HTTP 409 となります。`team_admin`、他チーム、グローバルロールは変更できません。失効した権限は後続の Session/API Token リクエストで再評価され、委任トークンの再発行が必要になる場合があります。

**競合と権限失効：**ロール変更で HTTP 409 が返された場合、古い編集画面を閉じ、チームとメンバーを再読込して再確認を求めます。HTTP 403 の場合、開いているチームの変更操作を無効化します。チーム自体が参照不可になった場合はダイアログを閉じます。**管理者移譲と互換性：**`DELETE /teams/{id}/members/{user}` は最後の `team_admin` を削除しようとすると **HTTP 409** を返します。これは HTTP API の意図的な安全性向上であり、唯一の管理者を削除していたクライアントは先に移譲が必要です。`POST /teams/{id}/admin-transfer` の本文には `from_user_id` と `to_user_id` を指定し、後任は既存チームメンバーである必要があります。インタラクティブなセッションで本人が移譲するか、インタラクティブなプラットフォーム管理者が代行する場合のみ許可され、API Token は拒否します。トランザクション内でチームと両メンバーをロックし、後任に `team_admin` を付与してから前任者の権限を削除します。前任者の一般ロールは保持され、何もなければ `viewer` を付与します。競合、無効な後任アカウント、すでに管理者の後任は 409 です。従来の Java `IdentityStore.removeTeamMember()` は内部互換のため以前の動作を維持します。

**GA セキュリティ変更 — 管理者権限の付与：**通常の `POST /teams/{id}/members`、`POST /teams` の初期メンバー、`POST /teams/{id}/external-members` の OIDC 招待は、`viewer` と `developer` のみを許可します。`team_admin` と旧別名 `owner` は、管理者セッションや高権限 API Token からの要求でも **HTTP 403** です。バッチ要求は全件を更新前に拒否します。新しいチームの作成者には `teams.create` の既存仕様どおり初期 `team_admin` が付与されます。既存のユーザーに管理者ロールを付与するには、**インタラクティブなプラットフォーム管理者**が監査対象の `POST /users/{id}/roles` を使用します。API Token からの `team_admin` / `platform_admin` 付与、`is_admin=true` や特権 `role_assignments` を伴うユーザー作成は拒否されます。通常のユーザー/ロール自動化は継続可能です。**移行：**既存の OIDC 待機レコードに `team_admin` がある場合、ログイン時のユーザー作成・チーム権限の適用前に認証を拒否します。既にマッピングされたユーザーも同様です。`teams.manage_members` 権限を持つ管理者が旧レコードを削除し、通常ロールで再登録してから、対話的なプラットフォーム管理者が昇格を承認してください。Java ストアの内部シード API は互換性のため保持されます。

**無効化された管理者の保護：**保護付き HTTP メンバー削除では `team_admin` の付与数だけでなく、削除時点で**有効な**管理者アカウント数も確認します。無効化された予備管理者は利用可能な後任と見なさず、唯一有効な管理者の削除は HTTP 409 となります。有効な管理者が残る場合は、無効化された予備管理者を削除できます。無効化された管理者しかいないチームは、対話的なプラットフォーム管理者が既存の有効なメンバーに役割を移譲して復旧できます。直接 SQL 変更や旧 Java 内部削除 API を制約するデータベース全体の不変条件ではありません。

### ID と API トークンの安全性

ID 管理と API トークン管理の応答（認証失敗を含む）には `Cache-Control: no-store` と `Pragma: no-cache` が付与されます。ユーザーが委任した API トークンは**リクエストごとに** JDBC のアカウント状態、チーム所属、ロール権限を再確認します。メンバー削除、権限取り消し、アカウント無効化後、古い JWT が有効期限まで以前の権限を保持することはありません。運用では対象トークンを明示的に失効させて再発行してください。bootstrap 身分で発行された旧トークンは bootstrap 管理資格情報が設定されている間に限り有効です。`is_active` はトークン記録の期限・失効状態であり、現在のユーザー権限の保証ではありません。

### インタラクティブセッション管理

コンソールの **My Sessions** で `GET /auth/sessions` から本人の有効セッションを確認できます。API は**インタラクティブなセッション JWT のみ**を受け入れ、API Token と bootstrap 資格情報を拒否します。最大 100 件を返し、日時は Unix **秒**です。`count` は返却された件数で、アカウント全体の総数ではありません。`DELETE /auth/sessions/{sessionId}` で本人のセッションを個別に失効させ、`POST /auth/logout-all` で全セッションを失効させます。現在のセッションを失効させた場合、ブラウザー内の Bearer 資格情報は直ちに消去されます。JWT と完全な JTI は表示・保存しません。

**チーム検索：**`GET /teams?search_query=engineering` は、呼び出し元に閲覧権限のあるチームだけを対象とし、名前と説明文の大文字・小文字を区別しない部分一致検索を行います（最大 500 文字）。検索語が未指定または空白なら従来の一覧を返し、重複パラメーター・制御文字・超過長は HTTP 400 となります。権限のないチームは検索でも公開されません。上流の `slug`、カーソル、`skip`/`limit` のページングには未対応のため、ContextForge と**部分的に**一致する機能です。


## 監査ログ

`/console/` でサインイン後、**監査ログ**タブを開きます。この画面は読み取り専用で、サーバー側の `audit.read` 権限が必要です。ログイン済みでも権限がなければ HTTP 403 を返します。ユーザー ID、操作の種類、成否で絞り込めます。20 件表示する場合は `/audit?limit=21&offset=0` を使用します。API の `count` は**今回取得した件数**であり、全件数ではありません。認証情報を切り替えたり削除したりすると、古い一覧を破棄し、処理中のリクエストを中止します。完全な監査エクスポートには別途 `audit.export` 権限が必要で、この読み取り専用画面には含めません。

**JVM RC の異常終了からの回復テスト：**GA 候補はデータが入った MySQL で同じ JVM パッケージを起動し、Gateway/Tool の永続化と匿名管理 API の HTTP 401 を確認します。その後、検証済み JVM を `SIGKILL` で強制終了し、同一パッケージを再起動して再検証します。スタンドアロン JVM RC と二つの配布形式を持つ RC の Native ビルド前にのみ実施し、通常 CI では実行しません。バージョン間のスキーマ・ダウングレードやロールバックの証拠にはなりません。

**旧コア移行履歴の互換性：**実際の PostgreSQL/MySQL と H2 テストで、従来の `clever_schema_version`（バージョン 1–8）からモジュール別履歴へ安全に橋渡しし、Gateway/Resource データを保持することを確認します。このテストは現在の物理スキーマを使用しており、**過去の Clever バイナリや旧スキーマからのアップグレードを証明しません**。その検証には固定された旧版リリースと旧版のデータベースバックアップが必要です。

**データベースのダウングレード保護：**起動時、ロードされた各移行モジュールと旧コア履歴を確認し、現在の Clever バイナリが知らない移行バージョンがあれば、新たな DDL の適用前に起動を拒否します。古いバイナリが新しいスキーマへ誤って書き込むことを防ぐための保護であり、データベースに移行履歴が存在するモジュールが現在の配布物から**欠落**している場合も、既知バージョンがすべて正常でも起動を拒否します。対応するモジュールを復元するか、検証済みのデータ・スキーマ廃止手順を使用してください。移行履歴の削除による回避は禁止です。自動ロールバックやバックアップ復元を実行する機能ではなく、実際の復旧には検証済みバックアップとバージョン別手順が必要です。

**RC の MySQL 論理バックアップ復元テスト：**JVM の異常終了回復後、データが入ったテスト用 MySQL スキーマを一時ディレクトリへダンプし、**別の**使い捨てスキーマへ復元します。同じ JVM 候補を一度だけ起動し、Gateway/Tool の永続化と匿名管理 API の HTTP 401 を再確認します。機密情報を含むダンプは CI Runner の一時領域だけに保持し、配布物へアップロードしません。この証拠は**同一バージョンの MySQL 論理バックアップ復元**に限り、バージョン間のアップグレード／ロールバックや PostgreSQL 復元の保証ではありません。

**初回 GA のアップグレード範囲：**Clever に公開済みの旧バージョンはないため、未公開 Draft からのアップグレード検証は初回 GA の要件ではありません。将来バージョン間のアップグレードをサポートする場合は、公開済みの旧版と代表的なサポート対象スキーマによる検証が必要です。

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
