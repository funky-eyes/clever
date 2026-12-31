# Clever コンソール操作ガイド

`/console/` にサインインすると、**Get started** に現在の認証情報で参照できる画面が表示されます。別の画面へ移ると、同じブラウザーでは次回から MCP Services が開きます。サイドバーからいつでも戻れます。

画面は英語版で、ブラウザーで架空のデータを使っています。簡体字中国語にも切り替えられます。接続先は実際の値に変更してください。権限は操作ごとにサーバーが確認します。[導入ガイド](README.md)

![最初の操作](../images/start-en.png)

<a id="models"></a>

## モデルのリクエストを振り分ける

1. **LLM gateway** を開きます。管理者は **Platform catalog → Providers** でアダプターを選び、接続先とキーを設定します。チームの設定では **Team access** で先にチームを選びます。独自のプロバイダーがない場合は管理者から許可されたモデルを使います。

![プロバイダー一覧](../images/llm-en.png)

2. **Model aliases** で `support-chat` を主プロバイダーの `atlas-chat` に対応付けます。クライアントには別名を指定します。

![チームのモデル別名](../images/llm-models-en.png)

3. `support-chat` の **Routing policy** で **Ordered failover** を選びます。予備に `atlas-chat-dr` を追加し、切り替えを 1 回まで許可します。再試行対象に 429 を含めると、主プロバイダーが制限した再試行可能なリクエストを切り替えられます。プラットフォーム管理の別名はカタログで編集します。

![切り替えと再試行の条件](../images/llm-routing-en.png)

4. 有効なチームの Responses 別名 `code-review` で **Client setup** を選ぶと Codex 用のコマンドが表示されます。Anthropic の Chat 別名なら Claude Code 用です。接続先を確認し、**Caller tokens** で別名を許可して一度だけ表示されるトークンを安全に保存します。コマンドの入力待ちでトークンを渡します。

![Codex の設定](../images/llm-client-en.png)

![呼び出し用トークン](../images/llm-callers-en.png)

<a id="budget"></a>

## 割り当て、予算、使用量の確認

**Quotas** で `support-chat` を選びます。例では毎分 120 リクエスト、60,000 トークンです。**Spend & budgets** でチーム、通貨、期間、タイムゾーン、単価を確認します。日額 100 米ドルから見積額 31.20 と保留額 0.80 を引くと残額は 68.00 です。

![モデルの上限](../images/llm-quotas-en.png)

![チームの支出と予算](../images/llm-budget-en.png)

`support-chat` の使用を許可されたトークンで [Python の例](README.md#llm-start) を実行し、**Usage** でリクエスト数と試行数を比較します。最初のリクエストで表示された `x-clever-request-id` を **Explain routing** に貼り付けます。この例では初回が制限され、2 回目に `provider-backup` で成功しています。

![リクエストと試行数](../images/llm-usage-en.png)

![選択先を追跡](../images/llm-explain-en.png)

<a id="mcp"></a>

## MCP サービスを登録

1. MCP Services で登録を選び、名前と上流 MCP エンドポイントを入力します。
2. Streamable HTTP、モード、公開範囲を選択します。Catalog は上流のツール・リソース・プロンプトを検出して保存し、Direct Proxy は上流に直接転送します。作成後はモードを変更できません。
3. 上流に必要な認証とヘッダーを設定して保存します。Catalog の場合は Discover を実行し、検出結果を確認します。実際の秘密情報を画像や文書に載せないでください。

![登録した接続先](../images/gateways-en.png)

![Example Weather の登録](../images/gateway-register-en.png)

`Example Weather` の **Discover** を押し、ツール一覧に `city_forecast` があるか確認します。表示されない場合は接続先、認証、公開範囲を確認してください。

![検出した city_forecast](../images/discovery-en.png)

## MCP 仮想サービスを作成

1. 上流サービスを登録・検出するか、ローカルツールを用意します。MCP Virtual Services で作成を選びます。
2. 名前、説明、公開範囲を指定し、有効にします。チーム公開の場合はチーム ID を入力します。
3. MCP サービスまたはローカルを選択し、公開するツールなどを選んで保存します。権限があれば A2A と gRPC も選択できます。
4. 一覧で有効状態を確認し、適切な権限と範囲を持つ認証情報で `/servers/{id}/mcp` に接続します。関連の変更は個別に行い、表示は現在の権限に制限されます。

![仮想サービス一覧](../images/servers-en.png)

![都市予報ツールの選択](../images/server-create-en.png)

**Support Demo** だけを対象とする認証情報に `servers.use`、`tools.read`、`tools.execute` を付与します。仮想サービスの `tools/list` で `city_forecast` だけが表示されることを確認し、`tools/call` で応答を確認します。

<a id="openapi"></a>

## REST 操作をツールに変換する

**Tools, Resources & Prompts → Tools** で **Import OpenAPI** を選び、JSON とベース URL を入力して **Preview** を押します。例では `GET /stock` から `lookupStock` を作成できます。プレビューは保存しません。操作と警告を確認してから取り込み、読み取り操作だけを仮想サービスに関連付けて応答を確認します。

![在庫ツールのプレビュー](../images/openapi-preview-en.png)

## その他のメニュー

### 概要

インスタンスの状態と Prometheus 指標を表示します。DB の準備状態は別に確認します。

![概要](../images/overview-en.png)

### A2A エージェント

呼び出す前に接続先、バージョン、認証を確認します。

![A2A エージェント](../images/a2a-en.png)

### gRPC サービス

接続先と TLS を設定して単項メソッドを検出します。

![gRPC サービス](../images/grpc-en.png)

### ツール

入力スキーマと提供元を確認します。ローカルの項目はここで、検出項目は上流で変更します。

![ツール](../images/catalog-en.png)

### リソース

共有前に Support Handbook の URI を確認します。

![リソース](../images/catalog-resources-en.png)

### プロンプト

使用前に `summarize_ticket` の引数を確認します。

![プロンプト](../images/catalog-prompts-en.png)

### MCP カタログ

分類や提供元で絞り込み、登録状況を確認します。

![MCP カタログ](../images/registry-en.png)

### API トークン

対話セッションで権限を限定して発行し、一度だけ表示される値を保管します。不要なものは取り消します。

![API トークン](../images/tokens-en.png)

### ワークロード ID

チームと仮想サービスの範囲を制限してから認証情報を発行します。

![ワークロード ID](../images/workloads-en.png)

### ルート

設定はこのプロセスだけに保持され、再起動で消えます。

![ルート](../images/roots-en.png)

### プラグイン

チームへの適用前に全体設定、フック、実行モードを確認します。

![プラグイン](../images/plugins-en.png)

### インポートとエクスポート

出力ファイルを保護し、競合時の動作を確認します。一部だけ取り込まれる場合があります。

![インポートとエクスポート](../images/import-export-en.png)

### パスワード変更

ローカルパスワードの変更で既存セッションが無効になります。再度ログインします。

![パスワード変更](../images/password-en.png)

### 監査ログ

操作と結果で絞り込み、利用者、対象、時刻を確認します。

![監査ログ](../images/audit-en.png)

### チーム

ロールを割り当てる前に対象チームのメンバーを確認します。

![チーム](../images/identity-en.png)

### ユーザー

アカウント状態の一覧はプラットフォーム管理者専用です。

![ユーザー](../images/identity-users-en.png)

### 自分のセッション

マスクされた ID で確認します。現在のセッションを取り消すとログアウトします。

![自分のセッション](../images/sessions-en.png)
