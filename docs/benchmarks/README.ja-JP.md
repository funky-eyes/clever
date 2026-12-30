# Clever MCP ベンチマーク報告書

[English](README.md) | [简体中文](README.zh-CN.md) | 日本語 | [한국어](README.ko-KR.md)

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP HTTP/1.1 再測定 · B1（2026-12-30）

B1 は最適化後の 1 回目の測定です。各メソッドで 50 万件が成功し、エラーは 0 件でした。最適化後の 2 回を合わせると list は 4,849.8 QPS、call は 1,997.8 QPS でした。

| B1 メソッド | QPS | クライアント平均 / P99 / P99.9（ms） | ゲートウェイ単体の平均 / P99 / P99.9（ms） | 上流の平均往復時間（ms） | 上流の実行回数 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 | 0.000 | 0 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 | 0.966 | 500,000 |

ゲートウェイ単体の時間は、リクエストヘッダーのデコード完了から応答の書き込み完了までの時間から、各リクエストの上流待ち時間を引き、分位点を求めました。クライアントは往復全体を測定しました。call の測定中に Spring AI は 50 万件の HTTP 転送と 50 万回の `immediate` 実行を記録しました。list は 4 ツールを返し、上流呼び出しはありませんでした。

| B1 メソッド | JVM 平均使用コア数 | 平均 / 最大 RSS（MiB） | G1 停止回数 | 合計 / 最長停止（ms） | CFS 制限周期の割合 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 1.539 | 321.8 / 338.1 | 441 | 711.53 / 21.08 | 0.098% |
| `tools/call` | 1.345 | 320.1 / 344.7 | 1,105 | 2,009.53 / 29.48 | 0.000% |

### ABBA 交差測定 · バージョン別集計

A は最適化前、B はリクエスト処理の最適化後です。

| 集計対象 | QPS | JVM 平均使用コア数 | 平均 RSS（MiB） | G1 停止合計（ms） | ゲートウェイ単体の P99 / P99.9（ms） |
| --- | ---: | ---: | ---: | ---: | ---: |
| A · `tools/list` | 4,465.1 | 1.621 | 347.1 | 1,881.2 | 1.445 / 5.526 |
| B · `tools/list` | 4,849.8 | 1.555 | 320.9 | 1,440.3 | 1.383 / 4.668 |
| A · `tools/call` | 1,886.6 | 1.375 | 350.7 | 3,555.4 | 1.386 / 3.683 |
| B · `tools/call` | 1,997.8 | 1.339 | 326.6 | 3,696.5 | 1.215 / 3.513 |

A1 → B1 → B2 → A2 の順で、毎回ゲートウェイと負荷生成器を起動し直しました。各バージョン、各メソッドで 100 万件が成功し、エラーは 0 件でした。QPS は総成功件数を測定時間の合計で割り、分位点は全サンプルを合わせて求めました。list と call のスループットはそれぞれ 8.62% と 5.89% 向上しました。call の停止時間の合計は 3.97% 増加し、B1 では G1 Remark による 29.48 ms の停止が発生しました。

<details>
<summary>測定条件とハッシュ値</summary>

k3s の 3 ノードで GraalVM JDK 25 を使用しました。ゲートウェイは CPU 0–1 に固定し、上限は 2 CPU / 4 GiB です。G1、`-Xmx1300m`、H2、`memory` 認可、委任 API トークンを使用し、`-Xms` は省略しました。負荷生成器は CPU 1–3（上限 4 CPU / 1 GiB）、Spring AI は CPU 2–3（上限 2 CPU / 2 GiB）を使用しました。CPU と RSS はゲートウェイの JVM プロセスで測定しました。

Apache HttpClient 5.6.5 で閉ループ 4 並列を使用しました。各メソッドを 15,000 件ずつウォームアップし、認証付きで `/metrics` を 8 回取得して 5 秒間待機しました。各測定の直前に list 12 万件、call 7.5 万件を追加で実行しました。B1 の測定時間は 07:06–07:13 UTC です。

両テスト用 JAR に同じ計測処理を追加し、別の負荷生成器で測定区間を制御しました。下記のコミットは本番コードに対応し、測定後にテストのみ追加しました。[11 月の比較](#java-comparison-500k) ではクライアントとウォームアップ条件が異なります。今回は AISIX と Context Forge を再測定していません。結果はこの負荷条件に限ります。

[A · c76a64844](https://github.com/funky-eyes/clever/commit/c76a64844d1270a5cd43883f0459b83d0b94f1db) → [B · 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474)

| 成果物 | SHA-256 |
| --- | ---: |
| A · Gateway JAR | `2a55f730c56a99f287a0c41da021b84890cb6324c36cff5127a47047a94e4041` |
| B · Gateway JAR | `1733227ce39f87a045ebbc5ddfe0e5092ddd87290c99101af59fbbee743efb34` |
| clever-benchmark.jar | `41360d3b6a904ff350f81cd17933b7c5696feb9c2f943c3ec55ced5a4f2e97c4` |
| BenchmarkMain.class | `1030deb1a72feabd86e64c0c605b04e11788dbc2eae8b32a1741ddbd79ff486f` |
| Spring AI JAR | `662d14fad7bcd9f5fc63047b5241dee937f8c7564d46d9df458a127d50de9b07` |

</details>

<a id="java-comparison-500k"></a>

## MCP ゲートウェイ比較 · Java 50 万件ベンチマーク

同じ Reactor Netty 1.3.7 の Java ベンチマークを使い、HTTP/1.1 の閉ループ 4 並列で測定しました。Clever と AISIX は各メソッド 50 万件です。各試験で list と call をそれぞれ 15,000 件ウォームアップし、5 秒待機しました。各製品は同じ Spring AI アップストリームの 4 ツールを公開しました。

この構成では Context Forge のスループットが低かったため、当初の 50 万件を短縮しました。list は 5 万件（43.49 QPS）、call は追加で 1 万件（33.72 QPS）を測定しました。

![MCP ゲートウェイ比較 · Java 50 万件ベンチマーク](../images/benchmarks/mcp-java-comparison-500k.png)

2026-11-29 18:48:59 – 20:13:59 · Context Forge call 2026-11-29 20:56:07 – 21:01:04 (UTC+8)

| 製品 / バージョン | メソッド | 成功 / エラー | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（コア） | メモリ平均 / ピーク | CFS スロットリング | アップストリーム呼び出し |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms | 1.513 | 1,615 / 1,653 MiB | 6.392% | 0 |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms | 1.427 | 1,711 / 1,766 MiB | 3.781% | 500,000 |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms | 0.705 | 52.0 / 52.3 MiB | 0.000% | 0 |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms | 0.865 | 52.9 / 53.3 MiB | 0.000% | 500,000 |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms | 1.071 | 815 / 964 MiB | 4.044% | 0 |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms | 1.262 | 807 / 809 MiB | 0.068% | 10,000 |

今回 Clever のスループットは AISIX に対し list が 3.83 倍、call が 1.33 倍でした。AISIX のコンテナメモリは少なく、call の P99 と P99.9 もわずかに低くなりました。前回の Clever HTTP/1.1 Java 測定に対し、list QPS は 3.3% 増加し、call QPS は 5.9% 減少しました。

当初の list 50 万件は低スループットのため中断しました。5 万件の再測定では 49,998 件が成功し、SocketException が 2 件ありました。call の追加試験は新しい一時名前空間で実施し、同じ Context Forge イメージ、リソース上限、ノード配置、ベンチマークバイナリ、Spring AI アップストリーム JAR を使いました。

<a id="java-comparison-topology"></a>

### 比較試験の構成と Pod 設定

比較は k3s `v1.35.5+k3s1` の共用 amd64 ノード 3 台で実施しました。Kubernetes が報告する容量は各 4 vCPU、約 7.5 GiB です。ノード A は Xeon E5-2630 v4（2.20 GHz）、ノード B は Xeon E5-2630 v3（2.40 GHz）で、どちらも Rocky Linux 9.4 です。ノード C は Xeon Silver 4114（2.20 GHz）と Rocky Linux 9.6 です。ノード仕様は試験後のインベントリで確認し、表の requests と limits は試験設定から取得しました。

ノード A の Java 負荷生成器は各製品の ClusterIP に HTTP/1.1 で接続しました。Clever と AISIX の入口は `/mcp`、Context Forge は `/servers/<id>/mcp` です。各製品をノード B で順に測りました。`tools/call` の本測定で Clever は平文 HTTP でアップストリーム Pod に直接接続し、AISIX と Context Forge は平文 HTTP でアップストリームの ClusterIP を経由しました。接続先はいずれもノード C の Spring AI `:18081/mcp` です。`tools/list` の本測定ではアップストリームのツール呼び出しは 0 件でした。

| 役割 | ノード | CPU / メモリ要求 | CPU / メモリ上限 |
| --- | --- | --- | --- |
| Java 負荷生成器 | A | 0 CPU / 256 MiB | 4 CPU / 1 GiB |
| Clever | B | 100m CPU / 384 MiB | 2 CPU / 4 GiB |
| AISIX | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Context Forge | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Spring AI アップストリーム | C | 100m CPU / 384 MiB | 2 CPU / 2 GiB |

負荷生成器は GraalVM JDK 25 上で Reactor Netty 1.3.7 のベンチマークを実行しました。Clever とアップストリームは GraalVM JDK 25、ZGC、`-Xms1300m -Xmx1300m` を使用しました。アップストリームは即時応答ツールを提供する Spring AI 2.1.0 WebMVC のベンチマークサーバーです。

Clever は委任 Bearer トークンとインメモリ H2、AISIX は API キーと単独のリソース設定を使用しました。Context Forge は一時管理者 JWT、フェデレーション仮想サーバー、SQLite、Gunicorn worker 2 個を使用し、今回の一時環境でルートのレート制限を解除しました。認証、カタログの表現、永続化は製品ごとに異なります。

いずれも同じ応答検証と遅延計算を使用しました。Context Forge 用のアダプターは仮想サーバーのパスと長いタイムアウトを既存ベンチマークに渡します。トランスポート、ウォームアップ、サンプル形式、結果検証は共通です。

メモリは cAdvisor のコンテナ cgroup 使用量です。ファイルメモリを含みます。CPU と CFS は Java の測定時間に合わせて補間しました。共有ノードの背景負荷が結果に影響する可能性があります。

| 製品 / バージョン | 成果物 ID |
| --- | --- |
| Clever 87adbaeb | `e2d657327c9093fd44c046a3a9f55e0594a6f38f668a698d6f9dd5d72fefcda2` |
| AISIX 1.11.0 | `ghcr.io/api7/aisix@sha256:d9afc83cfac6f743380ac0af1cc009907a6c6d234a1c9505367af1145834f449` |
| IBM Context Forge v1.1.1 | `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

Spring AI JAR SHA-256 `b16f84d080989ad4fbbaf45e7e164b7939a260867ca362bdad253b080d696e21`

<a id="clever-zgc-xms-ab"></a>

### 最大ヒープのみを明示した Clever ZGC の再測定

再測定は 2026-11-29 21:45:57 から 2026-11-29 22:05:02（UTC+8）に実施しました。各測定区間で、ノード B に新しい Clever Gateway Pod を作成しました。ノード A の同じ Java 負荷生成 Pod が HTTP/1.1 で Gateway の ClusterIP に接続し、call はノード C の同じ Spring AI Pod に直接接続しました。Clever `87adbaeb` の JAR、アップストリーム JAR、ベンチマークアーカイブ、GraalVM CE 25.4.4.1.1、ZGC、Gateway の上限 2 CPU / 4 GiB、インメモリ H2 は以前の比較と同じです。4 並列の閉ループで各メソッドを 15,000 件ずつ成功するまでウォームアップし、5 秒待ってから 50 万件を測定しました。試験順は固定 list、省略 list、省略 call、固定 call です。

両方に `-Xmx1300m` を指定し、固定ヒープには `-Xms1300m` も指定しました。`-Xms` 省略時に JVM が報告した初期ヒープは 64 MiB、最小ヒープは 8 MiB でした。ZGC は最小ヒープを下限として未使用領域を OS に返せます。JVM の実測値は固定ヒープで `ZUncommit=false`、`-Xms` 省略時に `ZUncommit=true` でした。コミット済みヒープは JVM が使用可能なヒープ容量で、コンテナの cgroup 使用量にはその他のメモリも含まれます。初期ヒープの指定を省略したとき、ZGC のアンコミット遅延は 300 秒でした。以下は負荷試験中の測定です。 [Oracle JDK 25 ZGC ガイド](https://docs.oracle.com/javase/jp/25/gctuning/z-garbage-collector.html)

| Gateway JVM | メソッド | 成功 / エラー | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（コア） | コンテナ平均 / ピーク | CFS スロットリング | コミット済みヒープ平均 / ピーク | 使用ヒープ平均 / ピーク |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `-Xms1300m -Xmx1300m` | `tools/list` | 500,000 / 0 | 4,919.4 | 0.804 / 2.296 / 11.640 ms | 1.566 | 1,622 / 1,658 MiB | 12.403% | 1,300 / 1,300 MiB | 636 / 1,168 MiB |
| `-Xmx1300m` | `tools/list` | 500,000 / 0 | 4,674.9 | 0.845 / 3.542 / 10.739 ms | 1.449 | 1,543 / 1,585 MiB | 5.744% | 1,217 / 1,220 MiB | 557 / 1,202 MiB |
| `-Xms1300m -Xmx1300m` | `tools/call` | 500,000 / 0 | 1,722.5 | 2.314 / 13.049 / 23.058 ms | 1.336 | 1,626 / 1,679 MiB | 5.966% | 1,300 / 1,300 MiB | 533 / 1,140 MiB |
| `-Xmx1300m` | `tools/call` | 500,000 / 0 | 1,578.2 | 2.521 / 12.558 / 22.149 ms | 1.225 | 1,538 / 1,585 MiB | 4.324% | 1,216 / 1,216 MiB | 565 / 1,140 MiB |

`-Xms` を省略すると、Clever の平均コンテナメモリは固定ヒープより list で 4.9%、call で 5.4% 減りました。同じ再測定のスループットは list で 5.0%、call で 8.4% 低下しました。

コンテナのメモリには以前の比較と同じ cAdvisor の cgroup 使用量を用い、ヒープは Gateway の Prometheus 指標を使用しました。`-Xms` 省略時も平均コミット済みヒープは上限の 93.6%（list）と 93.5%（call）でした。共用ノードでメソッドと設定ごとに本測定を 1 区間行いました。固定ヒープの call の cAdvisor カウンタは測定終了の約 3 秒前までをカバーしています。AISIX は以前の比較結果です。

<a id="clever-g1-zgc-xmx"></a>

### 最大ヒープのみを指定した G1 と ZGC の比較

本測定は 2026-11-29 22:17:05 から 2026-11-29 22:34:10（UTC+8）まで実施しました。Clever `87adbaeb` の成果物、ノード、アップストリーム Pod への直接接続、HTTP/1.1 Gateway ClusterIP、GraalVM CE 25.4.4.1.1、Gateway 上限 2 CPU / 4 GiB は共通です。各区間の開始時に Gateway JVM を新規起動し、両メソッドを各 15,000 件ウォームアップしてから 5 秒待ち、50 万件を測定しました。試験順は G1 list、ZGC list、ZGC call、G1 call です。

Gateway に `-XX:+UseG1GC -Xmx1300m` または `-XX:+UseZGC -Xmx1300m` を指定しました。初期ヒープ / 最小ヒープの実測値は G1 が 64/8 MiB、ZGC が 64/8 MiB でした。G1 の停止時間目標は 200 ms でした。G1 は GC 中にコミット済みヒープ容量を調整でき、以下は負荷測定中の値です。 [Oracle JDK 25 G1 ガイド](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html)

| コレクタ | メソッド | 成功 / エラー | QPS | 平均 RT / P99 / P99.9 | 平均 CPU（コア） | コンテナ平均 / ピーク | CFS スロットリング | コミット済みヒープ平均 / ピーク | 使用ヒープ平均 / ピーク |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| G1 | `tools/list` | 500,000 / 0 | 4,998.5 | 0.797 / 2.251 / 7.724 ms | 1.469 | 400 / 445 MiB | 6.682% | 108 / 112 MiB | 53 / 88 MiB |
| ZGC | `tools/list` | 500,000 / 0 | 4,469.1 | 0.879 / 4.078 / 10.781 ms | 1.354 | 1,545 / 1,579 MiB | 6.627% | 1,219 / 1,220 MiB | 649 / 1,196 MiB |
| G1 | `tools/call` | 500,000 / 0 | 2,177.9 | 1.833 / 4.744 / 22.825 ms | 1.597 | 415 / 452 MiB | 13.844% | 118 / 118 MiB | 72 / 103 MiB |
| ZGC | `tools/call` | 500,000 / 0 | 2,141.8 | 1.865 / 4.710 / 24.802 ms | 1.619 | 1,543 / 1,579 MiB | 13.532% | 1,217 / 1,218 MiB | 608 / 1,214 MiB |

ZGC に対し、G1 の平均コンテナメモリは list で -74.1%、call で -73.1%、スループットはそれぞれ +11.8% と +1.7% 変化しました。

メモリは cAdvisor のコンテナ cgroup 使用量、ヒープは Gateway の Prometheus 指標です。共用ノードで各コレクタとメソッドを 1 区間ずつ測定しました。アップストリームのカウンタから、各コレクタで本測定の call が 50 万件であることを確認しました。

### 過去の Clever Java 実測 · 各プロトコル、各メソッド 50 万件

以下は 2026-11-29 のマージ前の三プロトコル参考値です。同一バッチの比較は HTTP/1.1 を使い、マージ後の Clever で再測定しました。

ノードの役割は比較試験と共通です。ノード A の負荷生成器は要求 0 CPU / 256 MiB、上限 4 CPU / 1 GiB、ノード B の Gateway は要求 100m CPU / 512 MiB、上限 2 CPU / 4 GiB、ノード C のアップストリームは要求 100m CPU / 512 MiB、上限 2 CPU / 2 GiB でした。クライアントは ClusterIP の `:6011/mcp` に接続し、HTTP/1.1 と h2c では TCP、HTTP/3 では証明書を検証して UDP を使いました。Gateway はアップストリーム Pod の `:18081/mcp` に平文 HTTP で直接接続しました。Clever はインメモリ H2、Gateway と Spring AI は GraalVM JDK 25、ZGC、`-Xms1300m -Xmx1300m` を使用しました。

この試験で使用した別のアップストリーム JAR の SHA-256 は `e3bac3c59c92600d47aa432c5acdcf52a83f31d115743eac71cdf32459f7cf8b` です。

| HTTP | メソッド | 成功 / エラー | QPS | 平均 RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| HTTP/1.1 | `tools/list` | 500,000 / 0 | 4,962.1 | 0.796 / 1.582 / 7.318 ms |
| HTTP/1.1 | `tools/call` | 500,000 / 0 | 2,097.6 | 1.904 / 6.373 / 16.779 ms |
| HTTP/2 h2c | `tools/list` | 500,000 / 0 | 4,757.2 | 0.838 / 1.627 / 5.286 ms |
| HTTP/2 h2c | `tools/call` | 500,000 / 0 | 2,036.4 | 1.964 / 5.588 / 13.106 ms |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,564.7 | 1.558 / 2.579 / 6.196 ms |
| HTTP/3 TLS | `tools/call` | 500,000 / 0 | 1,643.9 | 2.432 / 6.166 / 12.746 ms |

[AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP の HTTP/2 1 時間連続負荷試験（2026-11-29）

目標は各メソッド 2,000 QPS です。送信した 14,398,953 件はすべて有効な応答を返し、1,047 件が未送信でした。1,078 回の状態サンプルすべてで両 Gateway は Ready を維持し、再起動と OOM kill は 0 件でした。

![HTTP/2 のスループット、遅延、Gateway の CPU・メモリ、CFS スロットリング、Ready 状態の分単位グラフ](../images/benchmarks/mcp-ha-soak-2026-11-29.png)

| メソッド | 有効 / 予定 | QPS | 平均 RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

<a id="mcp-ha-soak-topology"></a>

### 連続負荷試験の構成と Pod 設定

k3s のバージョンとノード A/B/C の仕様は[比較試験の構成](#java-comparison-topology)を参照してください。ノード C の Java 負荷生成器は HTTP/2 h2c で Gateway の ClusterIP `:6011/mcp` に接続し、Service はノード A、B の Clever レプリカへ接続を振り分けました。両 Gateway は登録情報と認証データを PostgreSQL 16 の単一 Service（5432）で共有しました。`tools/call` は平文 HTTP でアップストリームの ClusterIP `:18081/mcp` を経由し、ノード A、C の Spring AI レプリカが処理しました。負荷生成器はアップストリームの一方とデータベースとノード C を共有しました。

| 役割 | ノード | CPU / メモリ要求 | CPU / メモリ上限 |
| --- | --- | --- | --- |
| Java 負荷生成器 | C | 100m CPU / 256 MiB | 4 CPU / 1,536 MiB |
| Gateway A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Gateway B | B | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI アップストリーム A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI アップストリーム B | C | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| PostgreSQL 16 | C | 0 CPU / 256 MiB | 1 CPU / 1,536 MiB |

負荷生成器は GraalVM CE 25.4.4.1.1、Reactor Netty 1.3.7、`-Xms256m -Xmx768m`、Netty イベントループ 4 スレッド、h2c 接続プール 32 個を使用しました。各メソッドを 2,000 リクエスト/秒で送信するようスケジュールし、処理中の上限は 512 件でした。Clever Gateway 2 台（コミット `87adbaeb`、`bin/clever run` で起動）と Spring AI 2.1.0 WebMVC アップストリーム 2 台は GraalVM CE 25.4.4.1.1、ZGC、`-Xms1300m -Xmx1300m` を使用しました。各メソッドを約 1,000 QPS で 15,000 件成功するまでウォームアップし、5 秒待ってから 1 分間の事前試験を通過しました。

最初の 1 分は生成側のスケジューリング遅延で 23 件が未送信でした。48 分目には同時処理中の上限 512 に達し、1,024 件が未送信でした。同じ 15 秒間の HTTP/2 request フェーズ平均は Gateway A が 21.75 ms、Gateway B が 1.68 ms でした。cgroup サンプルには継続的な CPU スロットリングは見られず、翌分に各メソッドが 2,000 QPS に回復しました。アップストリームは本測定の call を 7,199,474 件記録しました。

| Pod | 平均 CPU（コア） | メモリ平均 / ピーク | CFS スロットリング |
| --- | ---: | ---: | ---: |
| gateway-a | 1.159 | 1,522 / 1,561 MiB | 0.512% |
| gateway-b | 1.126 | 1,870 / 2,048 MiB | 0.474% |
| upstream-a | 0.330 | 1,473 / 1,508 MiB | 0.000% |
| upstream-b | 0.366 | 1,479 / 1,516 MiB | 0.003% |
| postgres | 0.025 | 50 / 98 MiB | 0.000% |
| client | 0.878 | 307 / 375 MiB | 0.000% |

遅延は 60 分間の成功応答を集計しました。メモリはファイルメモリを含むコンテナ cgroup を 5 秒ごとにサンプリングした値です。CFS はスロットリングしたスケジューリング周期の割合です。Gateway B は 2 GiB の上限に達し、OOM kill はなく、平均ヒープは前半 588 MiB、後半 587 MiB でした。
