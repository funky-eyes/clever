# Docker で Clever をローカルで試す

> **Clever 0.4.0 JVM** · 公開後にチェックサムを確認してから起動スクリプトを 0.4.0 に切り替えます。それまではスクリプトで固定した公開済みのビルドを使用します。

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

Clever **JVM** 配布パッケージを、一時的なインメモリデータベース、自動生成した管理者パスワード、ローカルの MCP テスト用サーバーとともに実行します。使い捨てのデモなので、ホストに Java をインストールする必要はなく、外部データベースやモデルプロバイダーのアカウントも不要です。

## 前提条件

- Unix ソケットで接続するローカル Docker コンテキストと Docker Engine **28 以降**。POSIX シェルと、`sha256sum` または `shasum` のいずれかが必要です。
- このリポジトリのチェックアウト、インターネット接続、ホストの空き TCP ポート 6011。どちらの起動方法でもローカルでイメージをビルドします。
- `--candidate` ではローカルのアーカイブ内のマニフェストを読み取るために、gzip 対応の `tar` と `awk` が必要です。既定の起動方法では `curl` で指定の公開版をダウンロードします。以下のポート確認にも `curl` を使います。
- 任意: 下記の自動チェックにはホストに Python 3 が必要です。標準ライブラリのみを使用します。

Docker 28 より前のバージョンでは、ループバックに公開したポートに同じネットワークセグメントの別ホストから接続できることがあります。スクリプトは旧バージョンとリモート Docker コンテキストを拒否します。[Docker のポート公開の説明](https://docs.docker.com/engine/network/port-publishing/)を参照してください。

## 起動する

Linux x86-64 で確認済みの **0.4.0 JVM リリース候補** を試すには、承認済みの検証記録にあるアーカイブの SHA-256 を `REVIEWED_SHA256` に設定します。以下のコマンドでローカルファイルとマニフェストを検証してから `clever-local-demo:0.4.0` をビルドします。起動方法はどちらか一方を選びます。

```sh
./examples/docker-quickstart/run.sh --candidate ./clever-0.4.0-jvm-linux-amd64.tar.gz "$REVIEWED_SHA256"
```

固定された公開ビルドを使う場合は、以下を実行します。

```sh
./examples/docker-quickstart/run.sh
```

既定の起動方法では、ダウンロードしたアーカイブの SHA-256 を検証し、ローカルイメージ `clever-local-demo:published` をビルドしてフォアグラウンドで起動します。初回のビルドには時間がかかることがあります。`Clever local demo ready` が表示されるまで待ってください。コマンドが Docker ホストで公開するのは **`127.0.0.1:6011` のみ**です。Docker がポートを転送できるよう、Clever はコンテナのインターフェースで待ち受けます。Docker デーモンまたはコンテナネットワークにアクセスできる別プロセスは、引き続きコンテナに接続できます。信頼できるローカルマシンでのみ使用し、共有ホストや本番環境では実行しないでください。

## エージェントとして在庫を照会する

起動完了後、別のターミナルで次のコマンドを実行します。デモは二つの REST 操作を取り込み、照会だけを公開する仮想 MCP サーバーに限定した、有効期間 1 時間のワークロード認証情報を発行します。

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

```text
Reader tools/list: check_inventory
check_inventory: {"item": "notebook", "available": 12, "writes": 0}
reserve_item: excluded (-32602) | root /mcp: HTTP 403 | inventory writes: 0
```

拒否される二つのリクエストの前後で在庫を照会し、ローカルサービスが実際の書き込み回数を記録します。この制限は対象のワークロードにのみ適用され、管理者はルート経由で予約できます。認証情報を更新するにはデモを再起動してください。[MCP Inspector での検証手順（英語）](INVENTORY.md)。

## 公開ポートを確認してログインする

別のターミナルで実行します。

```sh
curl -fsS http://127.0.0.1:6011/health
docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password
```

[ローカルコンソール](http://127.0.0.1:6011/console/)を開き、ユーザー名 `admin` と表示されたパスワードでログインします。パスワードはコンテナの起動ごとに生成され、コンテナ内の権限 0600 のファイルに保存されます。**コンテナログには出力されません。** Docker の管理者は読み取り可能です。他の人と共有したり、別の用途に流用したりしないでください。

## ホストから MCP を呼び出す

デモを実行したまま、別のターミナルで **Docker ホスト**上のリポジトリのルートから、デモを起動したときと同じ Docker コンテキストで実行します。

```sh
python3 examples/docker-quickstart/smoke.py
```

このチェックは `docker exec` で一時パスワードを読み込みますが、出力はしません。ログインと MCP ツールの呼び出しは、コンテナ内ではなく、ホストから `127.0.0.1:6011` を経由する HTTP リクエストです。ツールの結果には `Hello from Clever!` が含まれます。

ホストに Python 3 がない場合や、ポート転送とゲートウェイのどちらに問題があるかを切り分ける場合は、**コンテナ内**で次の確認ができます。

```sh
docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call
```

この方法で検証できるのは Docker 内のゲートウェイとテスト用サーバーだけです。ホストの MCP クライアントが公開ポートを使えることは確認できません。

Clever の起動、テスト用上流サーバーの登録、最初の認証済み `tools/call` がすべて成功するまで、コンテナのヘルスチェックは正常になりません。テスト用サーバーは模擬サービスであり、外部 MCP サーバーとの互換性を保証するものではありません。上流サーバーを 2 台使う例は [MCP の最初のリクエスト](../mcp-first-request/README.md)を参照してください。

## 停止と本番環境での利用

最初のターミナルで Ctrl-C を押すか、`docker stop clever-local-demo` を実行します。`--rm` によりコンテナは削除され、インメモリデータベース、一時パスワード、認証情報は失われます。Docker のログドライバーが転送済みのログを保持することがあります。ローカルビルドのイメージはキャッシュに残ります。削除するには、リリース候補では `docker image rm clever-local-demo:0.4.0`、既定の公開版では `docker image rm clever-local-demo:published` を実行します。

デモは平文 HTTP、一時的な H2 データベース、ループバック上流の許可リスト、非標準のウォームアップ設定を使用します。本番設定の誤使用を防ぐため、継承された `CLEVER_*` 設定は無視します。本番用のイメージやデプロイ手順ではありません。永続化、TLS、運用設定は[デプロイ設定](../../docs/CONFIGURATION.md)および[配布パッケージガイド](../../distribution/README.md)を参照してください。
