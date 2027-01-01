# Clever 部署與使用指南

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever 是可自行託管的 AI 閘道，用於連接模型、MCP 服務與代理程式。0.4.0 適用於 Java 25 JVM，Native Image 將另行發布。

## 完成第一次呼叫

1. [連接模型，查詢實際處理請求的供應商](console.md#models)
2. [註冊 MCP 服務，確認用戶端可見的工具](console.md#mcp)
3. [預覽 OpenAPI 操作，呼叫唯讀工具](console.md#openapi)

[主控台圖解](console.md) · [升級至 0.4.0](../../releases/0.4.0.md)

> **0.4.0 預設使用 `memory` 記帳，只能由一個閘道接收 LLM 流量。若有多個閘道同時服務且共用預算，請在各執行個體設定 `CLEVER_LLM_ACCOUNTING_MODE=database`，啟動前移除舊的 `local` 設定。**

## 設定檔

將 `conf/clever.properties.example` 複製為 `conf/clever.properties`，設定 `clever.jwt.secret`、`clever.bootstrap.admin.username` 和 `clever.bootstrap.admin.password` 等值。直接執行 JAR 時可在工作目錄使用 `clever.properties`；`CLEVER_CONFIG_FILE` 可指定其他檔案。`CLEVER_JWT_SECRET` 等環境變數優先於檔案設定，其次使用內建預設值。含有密鑰的檔案應設定適當權限。原有 `conf/clever.env` 仍受支援。

初始化管理員密碼僅在帳號首次建立時使用；修改設定不會重設資料庫中既有帳號的密碼。持有有效互動式工作階段時，可透過 `POST /users/me/change-password` 修改密碼，現有工作階段會被撤銷。修改啟動設定後需要重新啟動。

## 選擇發行套件

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.4.0-jvm.tar.gz` | 需要相容的 Java 25 執行環境（建置驗證採用 GraalVM JDK 25），套件不包含 JDK。 |
| AOT | `clever-<version>-aot-linux-amd64.tar.gz` | 以 Linux amd64 原生執行檔運作，不需要 Java，但仍須具備相容的系統函式庫，並通過獨立的 Native Image 發行驗證。 |

從 `main` 原始碼建置的 JVM 安裝包名為 `clever-<version>-jvm-worktree.tar.gz`。使用 `main` 的封裝工具建置已凍結的 JVM 候選版本時，封裝檔名為 `clever-<version>-jvm.tar.gz`。[原始碼封裝](../../../distribution/README.md#build-an-installation-archive-with-maven)

自 RC1 的下一個候選版本起，Linux、macOS 與 Windows 共用同一個 JVM 安裝包。macOS 使用 `shasum -a 256 -c jvm-checksums.sha256` 驗證。Windows 請參閱 [PowerShell 安裝步驟](../../../distribution/README.md#windows)，以 `.\bin\clever.cmd run` 啟動。兩個入口都支援 `start`、`status`、`restart` 和 `stop`。

JVM 套件包含 PostgreSQL 與供開發使用的 H2；使用 MySQL 時，需自行取得 Connector/J 並放入 `libs/`。Native 僅支援 PostgreSQL：未將 Connector/J 隨原生程式散布，因其獨立的再散布授權尚未確認；H2 也不在此 PostgreSQL-only 發行範圍內。這是發行選擇，並非 GraalVM 不支援。兩種安裝套件的 PostgreSQL、安全預設值及設定檔與環境變數優先順序一致；直接執行 Native 時需明確設定 PostgreSQL。

> 0.4.0 JVM 安裝套件包含 `lib/clever-core.jar`、`LICENSE` 與 `NOTICE`。Native Image 另行發行。

<a id="解壓縮與啟動"></a>

## 下載與解壓縮

0.4.0 正式發行後，從 [GitHub Releases](https://github.com/funky-eyes/clever/releases) 的 0.4.0 項目下載以下四個檔案，存放於同一目錄。發行前請使用同一次驗證通過的 0.4.0 候選版本。

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

```bash
sha256sum -c jvm-checksums.sha256
```

三項校驗全部通過後，確認 `jvm-candidate.txt` 中的版本、提交與原始碼樹，再解壓縮安裝套件。

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
```

## 安全設定

全新安裝時複製 properties 範本並限制新檔案的權限。

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

在 `conf/clever.properties` 設定下列項目，分別產生金鑰與密碼並取代預留值。例如，以 `openssl rand -hex 32` 產生簽章金鑰，以 `openssl rand -hex 16` 產生初始密碼。

```properties
clever.auth.required=true
clever.jwt.secret=<generated-signing-secret>
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=<generated-admin-password>
```

安裝套件預設使用 PostgreSQL。正式部署時設定 `clever.db.url`、`clever.db.user`、`clever.db.password`、固定的 `clever.encryption.key` 及 TLS。`CLEVER_DB_URL`、`CLEVER_AUTH_REQUIRED` 等環境變數優先於對應的檔案設定。[可執行的本機 H2 範例](https://github.com/funky-eyes/clever/blob/cc23457c16d9882e23509302e129443018292ca7/README.md#configure-and-run-locally)

## 啟動並檢查就緒狀態

儲存 `conf/clever.properties` 後，在 Linux 或 macOS 的解壓縮目錄執行下列指令，於前景啟動 Clever。

```sh
./bin/clever run
```

使用本機回環位址且未啟用 TLS 時，請在另一個終端機檢查服務是否就緒。

```sh
curl -fsS http://127.0.0.1:6011/health
```

開啟[管理主控台](http://127.0.0.1:6011/console/)，使用設定的管理員帳號登入。若已啟用 TLS，請使用設定的 HTTPS 主機與連接埠存取 `/health` 與 `/console/`。使用私人 CA 時，請透過 curl 的 `--cacert` 參數指定其憑證。

## 其他設定

### JVM / AOT 記憶體設定

可在服務環境或私有 `conf/clever.env` 中設定啟動器參數。JVM 套件預設使用 G1，執行緒堆疊為 512k，初始與最大堆積均設為 JVM 可用記憶體的 70%，並納入 JVM 偵測到的容器記憶體上限。可透過 `CLEVER_JVM_GC` 選擇 `G1`、`Parallel`、`Serial` 或 `ZGC`，並以 `CLEVER_JVM_XMS`、`CLEVER_JVM_XMX` 和 `CLEVER_JVM_XSS` 設定堆積與執行緒堆疊大小。AOT 套件預設使用 GraalVM Native Image Serial GC，最大堆積比例為 75%，執行緒堆疊為 512k。可用 `CLEVER_AOT_MAX_HEAP_PERCENT=60` 調整比例，或設定 `CLEVER_AOT_XMX=2g` 固定最大堆積（固定值優先）。`CLEVER_AOT_XMS` 可選擇設定初始堆積，`CLEVER_AOT_STACK_SIZE` 設定執行緒堆疊。前景 `run` 和背景 `start` / `restart` 使用相同設定。

### 上游 OAuth 憑證快取

使用者 OAuth access token 與動態註冊用戶端分別使用程序內快取，重新讀取儲存的間隔預設皆為 300 秒，可透過 `CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS` 和 `CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS` 調整；各自保留的項目預設上限為 10,000，可透過 `CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES` 和 `CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES` 調整。這是快取容量，並非請求並行限制；執行中請求持有的項目可能暫時超過保留目標，請求結束後會在背景回收。在已驗證快照路由中，使用者 token 冷快取未命中會啟動背景讀取並回傳 JSON-RPC 錯誤 `-32001`（HTTP 200），呼叫端須重試，且不會傳送上游請求。確認發生可復原的資料庫連線故障時，可繼續使用先前載入且實際尚未過期的 access token；解析、解密和認證失敗會拒絕請求。管理操作和 legacy 路由中的動態用戶端註冊（DCR）、權杖更新、更新租約及互動式授權仍可能等待持久化儲存。與 [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/user_oauth/mod.rs) 一致，儲存故障時可能繼續使用本機 access token；因此故障期間其他副本的撤銷可能超過快取間隔才生效，若 token 過期時間未知則沒有撤銷上限。背景會清理明確已到期且閒置的 access token 快照，進行中的請求可能暫時持有快照至結束。儲存恢復後會再次檢查，使用者 OAuth 的 MCP 請求收到 HTTP 401 後，僅在符合條件時才會更新憑證並最多重送一次；若自訂儲存未提供可信的憑證 revision，則直接拒絕且不重送；不可重放的互動式續接仍只傳送一次。已送出的請求無法撤回。應分別驗證實際副本和資料庫代理拓撲的時效。

在已驗證的 MCP 快照路徑上，使用者 OAuth 憑證送出前必須具有儲存 revision。上游回傳 401 後，本機封鎖遭拒的 revision，並在有界背景工作中重新整理或條件刪除。目前 Tool 呼叫只有在已觀察到通過目前設定與授權檢查的後繼憑證時最多重試一次；否則不等待儲存，回傳既有不可重試的 MCP 錯誤，後續請求可使用恢復後的憑證。若儲存持續無法使用且大量不同 revision 遭拒，拒絕中繼資料可能在記憶體中增長；儲存恢復並確認憑證已替換或刪除後會回收。Legacy 路徑保留原有同步行為。

已驗證快照路由遇到 OAuth 簽發方不符時，立即回傳需要授權（`-32004`），不會傳送上游，並安排有界背景重讀。失配的持久憑證會保留，避免誤刪使用相同 access token 的並發新授權；後續有效授權會覆寫它。其他副本透過各自的快取更新觀察變化。

已驗證快照路由中，包括透過探索取得客戶端設定時，使用者令牌進入更新窗口後仍可使用至實際到期，更新由有界背景工作執行。令牌過期時回傳 `-32001` 且不傳送上游，直到更新完成。此副本一旦觀察到 `invalid_grant`，即使資料庫刪除失敗也會拒絕舊憑證，並在持久新授權出現後重新載入。觀察到錯誤前仍可能傳送未過期令牌；其他副本依各自觀察執行。管理操作以及舊路由的 DCR、探索、401 處理和更新仍可能等待儲存。背景巡檢會重試失敗的條件刪除並限制更新頻率；沒有 refresh token 的憑證在到期前不會反覆更新。拒絕狀態與待重試刪除保存在記憶體中；刪除成功前程序停止或重啟可能遺失它們。 關閉時停止新的更新與拒絕狀態巡檢工作，並最多等待這些工作執行緒 2 秒。憑證快取讀取使用獨立執行緒；忽略中斷的 JDBC 可能繼續執行，遲到的更新租約可能保留至 60 秒期限結束。

`client_credentials` 使用各副本獨立的記憶體快取，於到期前 60 秒停止使用 token；未提供 `expires_in` 時預設一小時，提供的有效期最長按 30 天處理，60 秒以內的 token 不快取。快取不限制設定項目數量；到期後立即停止重用，背景每 60 秒清理到期項目。上游回傳 401 時會使該 token 失效，供後續請求重新取得，但不會自動重送目前的 MCP 呼叫；使用者授權碼流程的重送規則見上文；token-exchange 流程也可能在 401 後重新交換 token 並重送一次。交換後的 token 按副本快取，於到期前 60 秒停止重用；未指定有效期時預設一小時，最長按 30 天處理。不再透過資料庫租約跨副本共用；某副本的 401 不會立即使其他副本的快取失效。背景每 60 秒清理到期的交換 token。若使用使用者 OAuth token 作為交換輸入，該 token 的讀取仍可能依賴持久化儲存。

使用者授權 token 綁定 Gateway 上游位址與設定的 `oauth_config.token_url`。舊版未綁定的 token 以及設定變更後不再相符的 token 需要重新授權；綁定不會儲存這些位址的明文副本。未明確設定 token URL 時，僅憑此綁定無法偵測相同 issuer 的動態探索結果變化。

OIDC 待處理邀請與首次建立使用者仍使用既有資料庫路徑。快照切換期間可能短暫回傳 HTTP 503；若 Tool 處理已開始且結果無法確認，MCP 錯誤會包含 `retryable: false`，用戶端不應自動重送。

OIDC 簽章金鑰及探索位址預設快取 600 秒，可用 `CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS` 調整。與 [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-proxy/src/jwt.rs) 一致，身分提供者不可用時會繼續使用之前成功取得的金鑰；因此故障期間已撤銷的簽章金鑰可能仍被接受，直到成功更新。沒有已快取金鑰時驗證失敗；簽章、issuer、audience 和 token 有效期仍會檢查。

符合 MCP 快照條件時，已對應、已啟用且沒有相符待處理邀請的 OIDC 使用者，可在根路徑或 Virtual Server 的 Tool 路徑使用快照；身分與權限來自同一份快照。首次建立使用者、處理邀請及不支援的請求仍走資料庫路徑。快照時效依賴權威資料庫讀取，已送出的請求無法撤回；簽章金鑰缺失或過期時仍可能需要連線 IdP。

### 可選的 Direct Proxy 多輪互動

Direct Proxy 的 `tools/call` 會套用 Tool 前置外掛，並在轉送前驗證外掛處理後的參數；完成結果與 Task 結果會套用 Tool 後置外掛。多輪互動權杖仍綁定用戶端原始參數。

符合快照條件時，根路徑 Direct Proxy 的開放上游 `tools/list` 和 `tools/call` 使用記憶體快照；停用依使用者覆寫憑證時，靜態 Bearer 和 API Key 上游也可使用快照。撤權與設定變更適用上述正式快照的正常有效期和故障續用規則。超過適用期限後拒絕請求。已送出的請求無法撤回。啟用 Tasks 或 MRTR 後，符合條件的 `tools/list` 仍可使用快照；`tools/call`、任務和互動續傳仍使用既有路徑。OAuth `client_credentials`、`authorization_code` 和以 `inbound_user_jwt` 或 `user_oauth_token` 為主體的 `token-exchange` 符合條件。使用者權杖適用上述獨立快取與故障、撤銷界限，使用者權杖的快取與故障規則獨立於正式快照故障期限；Vault 憑證查詢仍可能產生網路請求。 根路徑符合條件的 `tools/list` 和 `tools/call` 使用同一 HTTP 外掛策略快照，已驗證且已對應的 OIDC 使用者也適用。Tool 處理開始後快照若變更，回傳關聯請求 ID 並含 `outcome: unknown`、`retryable: false` 的 MCP 錯誤，客戶端不要自動重送。其他 Direct Proxy HTTP 路徑仍可能同步讀取資料庫。符合條件的使用者委派 API Token 遵循 MCP 授權設定。OIDC 首次建立帳號與邀請兌現仍使用既有資料庫路徑。

根路徑 `/mcp` 的 Direct Proxy `input_required` **預設停用**。僅在使用持久化 JDBC、已設定 `CLEVER_ENCRYPTION_KEY`，且明確開啟 `CLEVER_DIRECT_PROXY_ENABLED=true` 與 `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true` 時啟用。非同步 Tasks 使用獨立開關。上游續傳狀態在資料庫中加密保存，客戶端只取得有效期限兩分鐘的一次性本機不透明權杖；每輪互動核發新權杖，並綁定原始 Tool 參數、身分、Gateway 版本與請求方法。領取權杖後若遇上游失敗或 OAuth 401，**不會自動重試**，請重新啟動 Tool 互動。上游未同時提供非空的 `requestState` 與 `inputRequests` 時將拒絕續傳。本功能不適用於 Virtual Server 或 AppBridge 路由。

## 管理主控台與登入

開啟服務 HTTP(S) 位址下的 `/console/`。前端僅提供**簡體中文和英文**介面；繁體中文支援限於文件。瀏覽器 `localStorage` 可用時會儲存互動式登入的 Session JWT，以便重新載入後維持登入；手動輸入的 API 和 Workload 憑證只留在頁面記憶體。以合法帳戶或受限範圍的 Bearer Token 操作，授權與團隊可見性由伺服器執行。

```text
https://your-clever-host.example/console/
```

<a id="llm-start"></a>

## LLM 閘道快速入門

從 AISIX OSS 移轉前，請依供應商核對 [LLM 行為對照表](../../llm-aisix-matrix/README.md)與[後續變更](../../llm-aisix-matrix/evidence.md)。各閘道副本分別限制每分鐘要求數與並行數。資料庫計量模式可共用每分鐘及每日的 Token 預留額度。

1. 本例啟動一個閘道。平台管理員登入 `/console/`，開啟 **LLM 网关 → 平台目录**。
2. 在供應商頁籤設定上游網址和金鑰。建立模型別名 `support-chat`，選擇供應商並填寫上游模型 ID，如需團隊隔離，可透過 **管理团队授权** 將模型授權給團隊。已有金鑰時，變更目的網址須同時替換或清除金鑰。
3. 在 **平台目录** 的呼叫方權杖頁籤建立權杖，選取已授權的 `support-chat`，並將僅顯示一次的值儲存到祕密管理工具。模型清單為空時無法呼叫任何模型。輪替時先簽發新權杖並切換用戶端，再撤銷舊權杖。 在 **模型授權** 中可修改允許的模型、暫停或恢復同一個權杖。恢復後可沿用原權杖值，用量和配額仍以原呼叫方 ID 歸集。
4. 在配額分頁選擇模型或輸入權杖 ID，以正整數設定 RPM、並行數、TPM 和 UTC 每日 token 上限。留白會清除該限制。用量可依模型與呼叫方篩選。平台目錄需要全域 `llm.manage`。團隊讀取需要該團隊的 `llm.read`，寫入需要 `llm.manage`，權杖管理需要已授權的管理工作階段。

安裝 OpenAI Python SDK，將閘道根網址設為 `CLEVER_BASE_URL`，將權杖設為 `CLEVER_CALLER_TOKEN`。

範例會向 `support-chat` 傳送兩次 Chat 請求。程式會先印出第一次請求的 `x-clever-request-id`，再另外發出一次串流請求。

```python
import os
from openai import OpenAI

with OpenAI(base_url=os.environ["CLEVER_BASE_URL"].rstrip("/") + "/v1",
            api_key=os.environ["CLEVER_CALLER_TOKEN"], max_retries=0) as client:
    print([m.id for m in client.models.list().data])
    chat = {"model": "support-chat", "messages": [{"role": "user", "content": "Hello"}]}
    response = client.chat.completions.with_raw_response.create(**chat)
    print("x-clever-request-id", response.headers["x-clever-request-id"])
    print(response.parse().choices[0].message.content)
    with client.chat.completions.create(**chat, stream=True,
            stream_options={"include_usage": True}) as stream:
        for chunk in stream:
            if chunk.choices:
                print(chunk.choices[0].delta.content or "", end="")
            elif chunk.usage:
                print(chunk.usage.total_tokens)
```

## 註冊 MCP 後端

驗證身分後，可在主控台或管理 API 註冊可存取的 MCP 後端。某些後端另需完成 OAuth 授權；探索與存取受到 RBAC、可見範圍、OAuth 及對外網路政策限制。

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

## 智慧代理、虛擬伺服器與 API 令牌

主控台可註冊 A2A 智慧代理、設定驗證並呼叫。建立 MCP 虛擬服務時可選擇 MCP 服務及其 Tool、Resource、Prompt，也可選擇本機項目、A2A 與 gRPC 關聯。現有伺服器僅顯示呼叫者可見的關聯。Tool/Resource/Prompt、A2A 與 gRPC 關聯可逐項增刪，須使用 `is_admin=true` 的本機未縮減工作階段與共用標準 JDBC 儲存工廠交易網域的身分、工作階段、伺服器及目標儲存，並啟用交易 outbox。停用或不存在的目標不能在此操作；包含不可見關聯時，後端也可能拒絕基本資料更新。操作仍受伺服器端權限與部署時啟用的儲存元件限制。

本機與上游目錄使用各自的唯一索引，無法阻止兩張表同時寫入相同 ID；資料列鎖僅涵蓋已存在的目標紀錄。

本機互動式工作階段可修改密碼；成功後所有工作階段都會失效。部署啟用郵件找回後，可從登入頁申請重設。重設網址基底應設為 `CLEVER_PASSWORD_RESET_URL_BASE=https://<主機>/console`，寄送郵件需要設定 SMTP；回應不會透露帳號是否存在。

主控台也支援 gRPC 註冊與反射（僅一元方法投影為 MCP Tool）、本機 Tools/Resources/Prompts、外掛模式與團隊綁定，以及啟用時的本機 YAML MCP 目錄。匯入預覽不會鎖定狀態，執行可能部分成功；匯出檔案可能包含敏感設定與加密秘密。

A2A 呼叫、Tool 執行或 OpenAPI 實際匯入中斷或無法確認回應時，操作可能已經執行，也可能稍後完成；重試前請核對目標系統或匯入結果，並依畫面提示確認。OpenAPI 匯入還須成功重新整理 Tool 清單後才能確認複核；預覽不會寫入資料。主控台僅在目前分頁的 `sessionStorage` 儲存布林標記，不儲存請求內容或憑證；儲存空間不可用時，相關呼叫、執行或實際匯入會被阻止。這不保證跨分頁協調，也不保證後端冪等性。

主控台刪除 Gateway、A2A Agent 或虛擬伺服器時會送出畫面所見版本；版本過期會回傳 HTTP 409，請重新整理後確認。此版本保護僅適用標準 JDBC 工廠交易網域；不支援的自訂儲存會回傳 HTTP 503，主控台無法執行該刪除。既有 API 呼叫不傳版本仍保持相容。A2A 直接呼叫的 JSON-RPC 請求 ID 由伺服器產生，主控台無法核對回應 ID 是否相符；顯示回應不代表已驗證其關聯性。

A2A 請求中的數值會保留其數值精度，但不保證保留指數表示法或尾隨零的原始寫法。主控台顯示上游回應原文，不重新序列化。

舊的僅版本前置條件無法區分已刪除的紀錄與使用相同 ID、相同版本重建的紀錄，此情況已透過虛擬伺服器管理路由重現。主控台現在使用虛擬伺服器專用安全刪除路由，同時提交紀錄的 incarnation 和版本。標記缺失、儲存無法保障或副本不支援此路由時，安全刪除不可用，主控台不會退回舊路由。舊客戶端和舊副本仍保留原行為，不能據此宣稱混版寫入安全。原始碼顯示 Gateway 與 A2A 匯入也可能出現同類情況，但這兩項尚未執行驗證。

設定匯入的預覽和執行使用不同 ID，無法用預覽 ID 查詢回應遺失的執行。若執行回傳 `running`，請複製執行 ID 並查詢狀態；僅相同 ID、`dry_run=false` 且經驗證的終態可解除阻止。重新整理後不保留執行 ID，只在目前分頁的工作階段儲存空間保留布林警告；無法安全儲存標記時禁止執行。中斷或結果未知時，應獨立檢查實際設定，確認了解原請求仍可能完成，再重新預覽與重試。儲存空間可用時警告在同分頁重新整理後保留，但不涵蓋其他分頁或已結束的工作階段，也不保證匯入冪等。

主控台可管理工作負載身分及範圍受限的憑證。既有憑證使用工作負載目前的權限與範圍，日後擴大範圍也會擴大既有憑證的權限。新憑證只顯示一次；若簽發結果未知，請先檢查憑證清單再決定是否重試。版本檢查簽發要求管理路由與憑證服務使用同一工作負載儲存，並共用由標準 JDBC 儲存工廠建立的權威交易域；儲存不支援或不相符時回傳 HTTP 503。舊簽發 API 未提供預期版本時行為不變。概覽分別擷取健康介面和有權存取的指標，不提供系統日誌或相依服務就緒保證。

gRPC 管理中的 `timeout_ms` 與 `max_message_bytes` 必須是支援範圍內的整數，小數會被拒絕。建立時省略或傳入 null 使用預設值；更新時省略會保留原值，明確傳入 null 則會被拒絕。 gRPC 更新時若提供 `version`，必須是可表示為有號 64 位元整數的非負 JSON 整數；省略時維持既有行為。

**Roots** 保存在程序記憶體中，重啟後清除且不在副本之間共用。Roots 介面沒有版本前置條件，修改或刪除前請核對目前的值。

**API 令牌**需要互動式管理工作階段。輸入明確權限及選填的團隊 ID；團隊清單留空表示公開範圍。新令牌只顯示一次，僅保留於頁面記憶體，請在關閉提示前複製。可從清單撤銷洩露或不再需要的令牌。

權限旁的問號提供權限名稱說明及範例；令牌權限不得超過目前帳號在所選範圍內的權限。有效期限輸入正整數並選擇分鐘、小時、天或年（一年以 365 天計），不設固定天數上限；無法精確表示或超出伺服器時間範圍的值會被拒絕。

## 使用者與團隊管理

在 `/console/` 的**使用者與團隊**頁面，**使用者**分頁透過 `GET /users` 取得清單，僅限平台管理員；建立使用者使用 `POST /users`，遵守伺服器的密碼政策。新使用者**不會自動取得平台管理員權限**。密碼不會儲存於瀏覽器，無論提交成功或失敗，表單密碼均會清除。

**團隊**分頁透過 `GET /teams` 顯示伺服器授權的可見團隊。建立團隊使用 `POST /teams`，必須具備 `teams.create` 權限；權限不足會得到 HTTP 403，介面不會繞過權限。點選**查看成員**以 `GET /teams/{id}/members` 讀取可見團隊的成員。只有伺服器傳回 `can_manage_members=true` 才顯示新增/移除功能，`POST /teams/{id}/members` 與 `DELETE /teams/{id}/members/{user}` 仍須通過指定團隊的 `teams.manage_members` 授權。此介面僅允許指派 `viewer`、`developer`，不得授予管理員角色。

新增團隊成員的 API 僅回傳本次請求影響的使用者紀錄。新增或移除成員時，若使用者 ID 與其他人的名稱或電子郵件衝突，優先使用精確且不變的使用者 ID，避免操作錯誤的帳號。團隊清單、詳細資料、成員及待加入外部成員的查詢都會驗證**目標團隊**的 `teams.read` 權限，僅有團隊成員身分或其他團隊的讀取權限仍不足以存取。

**OIDC 外部待加入成員：**在團隊成員畫面展開「Pending external OIDC members」，透過 `GET /teams/{id}/external-members` 查看規則；具備 `teams.manage_members` 權限後，使用 `POST /teams/{id}/external-members` 新增、`DELETE /teams/{id}/external-members/{pending}` 移除。每條規則綁定可信任的 HTTPS issuer，並且只能選擇區分大小寫的 `sub` 或由 IdP 確認 `email_verified=true` 的電子郵件之一。不得僅憑電子郵件自動連結既有本地使用者，介面僅允許 `viewer`、`developer` 角色。

**原子化團隊角色變更：**成員列表中的「修改角色」僅適用於一般 `viewer`、`developer`。`PUT /teams/{id}/members/{user}/role` 的 JSON 請求必須包含 `expected_role` 與 `role`。不同於舊版僅追加授權的 `POST /teams/{id}/members`，新接口會在同一資料庫交易內鎖定成員、核對舊角色、刪除舊的一般團隊角色並設定唯一新角色。並行導致舊角色不一致時回應 HTTP 409。不得透過此流程修改 `team_admin`、其他團隊或全域角色。撤銷的權限會在後續 Session/API Token 請求中重新評估；受影響的委託型 Token 可能需重新簽發。

**過期角色與授權撤銷：**角色更新回應 HTTP 409 時，主控台關閉過期編輯視窗，重新讀取團隊與成員後要求管理員再確認。收到 HTTP 403 時，立即停用目前團隊的成員修改入口；若已無法檢視團隊，則關閉對應視窗。**管理員移交與相容性：**`DELETE /teams/{id}/members/{user}` 移除最後一名 `team_admin` 或最後一名啟用的 `team_admin` 時回傳 **HTTP 409**；已停用的備用管理員無法確保團隊仍有可用管理員。這是公開 HTTP API 的安全性調整，原先依賴刪除唯一管理員的呼叫端必須先移交。`POST /teams/{id}/admin-transfer` 的 JSON 需要 `from_user_id` 和 `to_user_id`，接任者須是既有團隊成員。僅允許離任管理員使用互動式 Session 自行移交，或由互動式平台管理員代為移交；API Token 不可使用。交易鎖定團隊與兩筆成員資料，先授予接任者 `team_admin`，再撤銷原管理員角色，保留其他一般團隊角色；沒有時授予 `viewer`。過期、停用或已是管理員的接任者會使請求回傳 409 並回復交易。底層 Java `IdentityStore.removeTeamMember()` 為內部相容保留原語意，這項保護僅涵蓋 HTTP 安全刪除路徑。

**GA 安全變更——管理員權限授予：**一般 `POST /teams/{id}/members`、建立團隊時的初始成員清單及 `POST /teams/{id}/external-members` OIDC 待加入規則只允許 `viewer` 與 `developer`。明確傳入 `team_admin` 或舊別名 `owner` 均回應 **HTTP 403**，管理員 Session 或高權限 API Token 也不例外；批次請求在寫入前整批拒絕。建立新團隊的使用者仍依 `teams.create` 原有契約成為新團隊的初始管理員。對既有本機使用者授予管理員角色，必須由**互動式平台管理員**透過獨立稽核的 `POST /users/{id}/roles` 處理。API Token 不得授予 `platform_admin`、`team_admin`，也不得藉由 `is_admin=true` 或特權 `role_assignments` 建立管理員；一般使用者與一般團隊角色的自動化維持可用。**移轉：**過去已儲存的 OIDC 待加入 `team_admin` 規則，會在登入兌現、使用者建立及成員授權變更之前拒絕，已經對應的 OIDC 使用者亦然。具備 `teams.manage_members` 的管理員須刪除舊規則、以 `viewer`/`developer` 重新登記，然後由互動式平台管理員核准升權。系統不會靜默降權或自動授予管理員；Java 儲存層的內部種子 API 為相容性保留。

**已停用管理員復原：**若仍有啟用的管理員，可清理已停用的備援管理員。若團隊僅剩已停用管理員，互動式平台管理員可把角色移交給既有且啟用的團隊成員。上述 HTTP 防護不約束直接 SQL 狀態變更或舊版 Java 內部刪除方法。

### 身分與 API Token 安全

身分與 API Token 管理回應（包括驗證失敗）會設定 `Cache-Control: no-store`、`Pragma: no-cache`，避免快取敏感資料。在這些管理介面上，由使用者委託簽發的 API Token 在**每次驗證**時，都會重新向 JDBC 確認帳戶啟用狀態、團隊成員資格與角色權限。移除成員、撤銷權限或停用帳戶後，舊 Token 即使 JWT 尚未過期也不得繼續使用已撤銷權限；維運上仍應明確撤銷並重新簽發。過去由 bootstrap 身分簽發的 Token 只在管理初始化憑證仍設定時有效。清單的 `is_active` 僅代表 Token 目錄的過期／撤銷狀態，不表示目前的授權仍有效。

### 互動式工作階段管理

主控台「我的會話」使用 `GET /auth/sessions` 查詢目前使用者的有效會話。API **僅接受互動式 Session JWT**，不接受 API Token 或初始化管理憑證。最多回傳 100 筆，時間欄位使用 Unix **秒**；`count` 僅代表此次回傳筆數，並非所有會話總數。透過 `DELETE /auth/sessions/{sessionId}` 撤銷自己的單一會話，或透過 `POST /auth/logout-all` 撤銷全部會話。撤銷目前會話或全部登出後，主控台立即清除記憶體憑證及對應的已儲存 Session JWT；會話 ID 以遮罩顯示，頁面不顯示原始 JWT 或完整 JTI。

**搜尋團隊：**`GET /teams?search_query=engineering` 僅搜尋呼叫者原本可讀取的團隊，依名稱或描述進行不區分大小寫的子字串比對（最多 500 字元）。未指定或空白搜尋詞時保留原有清單；重複參數、控制字元及超長內容會回應 HTTP 400。搜尋不會洩漏無權查看的團隊。尚未支援上游的 `slug`、游標或 `skip`/`limit` 分頁，因此僅為 ContextForge 團隊搜尋的**部分對齊**。

使用者清單可由本機互動式工作階段追加一般全域 `platform_viewer` 角色。這是追加授權，不會取代既有角色；目前介面無法查看或撤銷全域角色。最終授權由伺服器執行。

## 稽核日誌

登入 `/console/` 後，開啟**稽核日誌**分頁。此介面僅供讀取，伺服器必須授予 `audit.read` 權限；已登入但未取得權限的使用者會收到 HTTP 403。可依使用者 ID、操作類型及成功或失敗篩選。每頁 20 筆記錄時使用 `/audit?limit=21&offset=0`；API 的 `count` 是**本次回傳的數量**，不是總筆數。切換或清除憑證時會卸載列表並取消未完成的請求。此頁可依目前篩選條件匯出稽核記錄，伺服器會另行檢查 `audit.export` 權限。每頁最多 250 筆，並下載為獨立 JSON 檔案；若有後續頁，請依序下載並儲存每一頁，必要時可重新下載目前頁面。切換篩選條件或身分會清除續頁狀態。檔案保留伺服器回傳的記錄指紋，可能包含敏感資訊；下載不等於封存確認。匯出時間上限不是資料庫交易快照，並行寫入或保留政策清理可能影響記錄完整性。

**JVM RC 異常終止恢復驗收：**GA 候選以既有 MySQL 資料啟動同一 JVM 發行套件，驗證 Gateway/Tool 持久化狀態與匿名管理 API 的 HTTP 401，再以 `SIGKILL` 強制終止已驗證的 JVM，使用相同套件重啟並再次檢查。僅在 JVM RC 以及雙套件 RC 的 Native 編譯之前執行，日常 CI 不執行；此證據不能取代跨版本 Schema 降級或回滾驗證。

**舊版核心遷移歷史相容驗收：**真實 PostgreSQL/MySQL 與 H2 測試會檢查舊式 `clever_schema_version`（版本 1–8）是否能安全橋接至模組化歷史紀錄，同時保留 Gateway/Resource 資料。此測試使用的是目前的實體 Schema，**不代表**已驗證舊版 Clever 執行檔與其原始 Schema 的跨版本升級；仍須以固定的歷史發行包及舊版資料庫備份另外驗證。

**資料庫降級防護：**啟動時先檢查目前 Clever 已載入的各個遷移模組以及舊版核心遷移紀錄。若資料庫包含此二進位無法識別的遷移版本，將在執行後續 DDL 之前拒絕啟動，避免舊版程式錯誤寫入新版 Schema。即使已載入模組的遷移版本全都可識別，只要資料庫仍保存某個模組的歷史紀錄，但目前發行套件**沒有載入該模組**，也會拒絕啟動。必須復原對應模組，或執行經驗證的資料與 Schema 退役程序，不得直接刪除歷史紀錄來繞過檢查。這**不代表**支援自動回滾或備份還原；實際回滾仍須依版本方案還原經驗證的資料庫備份。

**RC 階段的 MySQL 邏輯備份還原驗收：**JVM 異常終止復原後，對已有測試資料的 MySQL 資料庫進行邏輯備份，並還原至**另一個獨立的暫存 Schema**。再以完全相同的 JVM 候選啟動一次，重新檢查 Gateway/Tool 的持久化狀態與匿名管理 API 的 HTTP 401。可能包含敏感資訊的 SQL 備份只保留在 CI Runner 暫存目錄，不會上傳為發行資產。此驗收僅證明**同版本 MySQL 邏輯備份還原**，並非跨版本升級、資料庫回滾或 PostgreSQL 還原已通過。

**首次 GA 的升級範圍：** 先前的預發行版本可用於查閱變更歷史。跨版本升級支援須以已發行的基線版本及有代表性的來源資料庫 Schema 驗證。

## 維運指令

建議在 systemd/Docker 使用前景 `run`；手動背景管理可使用 `start`、`status`、`stop` 與 `restart`。停止時 `status` 可能回傳結束碼 3；啟動失敗請檢查 `logs/clever.log`。啟動腳本驗證 PID 身分以避免誤殺其他程序。

```bash
./bin/clever run
./bin/clever start
./bin/clever status
./bin/clever stop
./bin/clever restart
```

## MCP 協定

下游資料平面**僅支援 MCP `2026-07-28`**，不支援舊版握手與舊式工作階段 ID。客戶端必須使用相符的協定版本。

## 安全與上線檢查

- 正式環境啟用 TLS 與身分驗證，不可將 Token 提交到程式庫。
- 預設 TCP 連接埠為 6011，HTTP/3 的 UDP 連接埠預設跟隨 TCP 連接埠。設定憑證與金鑰後，TCP 預設啟用 TLS；隔離測試若需明文 h1/h2c 與 TLS HTTP/3 共用連接埠，可設定 `CLEVER_TCP_TLS_ENABLED=false` 並啟用 h2c 與 HTTP/3。
- Linux 上 Clever 預設以單次 `POLLIN` 啟動 io_uring。透過 JVM 選項 `-Dio.netty.iouring.pollAddMultishotEnabled=true` 可以啟用多次輪詢。
- 保護資料庫密碼、JWT 簽章密鑰及加密金鑰；只有在無法安全注入環境變數時才使用管理員控制的私有 `conf/clever.env`。
- 僅在必要時開放特定內網後端主機，以維持 SSRF 防護。
- JVM 與 Native 必須分別驗收，上線前確認精確 SHA、套件摘要與實際執行證據。
- 公開發布 GA 二進位套件前，須確認 LICENSE、NOTICE 及第三方授權聲明。

## 疑難排解

- 找不到 `java`：JVM 套件需要 Java 25，請設定 `JAVA_HOME` 或 `CLEVER_JAVA`。
- 出現 401/403：檢查 Token、RBAC 權限與團隊範圍，不應關閉驗證來迴避問題。
- 無法連線內網後端：檢查允許清單、網路及 TLS 設定。
- HTTP/3 失敗：確認憑證、主機名稱驗證與 UDP 連接埠。
- `start` 遇到鎖定或符號連結路徑：先檢查運行狀態，使用實際目錄且不可任意移除有效鎖定。

## 快照、外掛與流量限制的進階設定

已註冊的 LLM HTTP 路由與 Realtime/FunASR WebSocket 建連，在使用已驗證的 JDBC 執行期策略時，從與呼叫者授權和路由相同的背景交易快照讀取外掛狀態：啟用的 HTTP 鉤子正常執行，關閉的鉤子跳過。代次變更或快照不可用時會拒絕請求，不會重放鉤子或上游呼叫。自訂執行期儲存保留原有行為；啟用的 LLM 快取仍可能在請求時存取資料庫。掛載透傳候選路徑也使用此策略，因此快照不可用時未知路徑可能回傳 503。 如果 LLM HTTP handler 開始處理後策略變更，閘道會回傳結果未知的 HTTP 409，包含 `retryable:false` 與 `x-should-retry:false`，不會重放請求；尚未送出的串流回應會中止。客戶端應將結果視為不確定，不可自動重試。FunASR 交握尚未升級時若策略代次變更，回傳 HTTP 503。

存在 Tool 或 A2A 外掛綁定時，受支援的 MCP 清單、服務探索及取消通知仍可使用快照並執行全域 MCP 鉤子；`tools/call` 仍可能回退至資料庫路徑。

目錄 Tool 的團隊綁定由背景一致性交易依資料庫規則預先解析；最多預先計算 256 個團隊與 Tool 組合及 20,000 筆符合的綁定，且沒有不支援的 Agent 綁定時可使用快照。有 Tool 綁定的 Direct Proxy 動態呼叫、超限及其他不支援情形仍使用資料庫路徑；快照未涵蓋的目標會被拒絕。

Agent 外掛的 `on_error: fail` 和 `ignore` 綁定也可在同一交易中預先解析，最多涵蓋 256 個團隊與 Agent 組合及 20,000 筆符合的綁定。`on_error: disable` 要求失敗後持久停用，仍使用資料庫路徑。

實驗性的 Gateway/Tool 快照影子模式預設關閉，只用於背景讀取，**不會減少 MCP 請求的資料庫查詢**。設定及限制見[快照影子模式](../../snapshot-shadow.md)。

正式 MCP 快照與影子模式互相獨立。全域停用的外掛重新啟用後，使用快照的請求可能在重新整理或快照到期前仍看到停用狀態；正常最長有效期為 5 秒，可用 `CLEVER_SNAPSHOT_MAX_STALENESS_MS` 調整。資料庫無法提供新鮮快照時，正式 MCP 可繼續使用上一次成功的快照，預設最多一小時，可用 `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS` 調整。這段期間可能還未反映撤權。資料庫代理或複寫延遲需另行驗證。

MCP、LLM、檔案、工作、影片、治理和影子快照的預設重新整理週期均為 5 秒，可透過 `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS` 調整。排程器會在目前的快照到期前為下一代快照預留載入時間。

使用者委派的 API Token 讓程式在使用者授權的範圍內呼叫模型。例如，團隊指令碼可以使用成員建立的權杖，無須該成員保持登入。如果這名成員失去呼叫權限，閘道在偵測到變更後會拒絕該權杖。

啟用快照時，符合條件的 MCP 請求預設使用 `CLEVER_MCP_AUTHORIZATION_MODE=memory`。各執行個體使用自己的已驗證快照檢查使用者委派的 API Token、帳戶、團隊成員資格和角色。各執行個體成功更新到包含變更的快照後，撤銷權限才會生效，資料庫故障期間可能延遲。需要沿用即時驗證時，請設定 `CLEVER_MCP_AUTHORIZATION_MODE=database`。明確指定 `memory` 時，啟動時必須支援並啟用快照。

LLM 資料平面預設使用[快照授權](../../llm-replica-contract.md#snapshot-authorization-in-memory-mode)，適用於使用者委派的 API Token 和對應到這些權杖的 OIDC 呼叫端。對於管理介面、直接 A2A 呼叫、傳統 MCP 路徑及使用 `database` 模式的資料平面，閘道每次都會即時驗證資料庫中的權杖、帳戶狀態、團隊成員資格與角色授權。需要即時驗證時，若無法存取授權儲存區，閘道會在派送前傳回 HTTP 503。已送出的請求無法撤回。Bootstrap 身分的 API Token 仍須設定有效的 bootstrap 信任錨。

本機 `prompts/get` 與 `resources/read` 在本機雜湊符合規範且唯一、驗證與政策受支援時可使用快照。存在聯邦紀錄時，還要求所有聯邦雜湊符合規範；資源讀取還要求已安裝外掛全域停用，且完整驗證後的目標雜湊不與聯邦紀錄衝突；有歧義或不支援的請求仍走既有資料庫路徑。

對符合條件的本機請求，已映射且啟用、沒有相符待處理邀請的 OIDC 使用者可使用同一快照進行驗證、授權、資源讀取及插件政策處理。首次開通及兌換邀請仍使用資料庫路徑。OIDC 簽章金鑰探索或更新仍可能連線身分提供者。

完整驗證通過、沒有 `Mcp-Method` 標頭或使用擴充標頭的擴充通知，在外掛未安裝或全域停用、驗證與政策受支援且未選擇 Direct Proxy 時可使用驗證快照。其他通知維持既有路徑；`notifications/initialized` 仍不受支援。 未安裝 HTTP 前置或後置鉤子時，受支援的通知也可在全域 MCP 外掛啟用時使用已驗證的正式快照，並依所選代次執行 MCP 前置鉤子。在整個外掛鏈執行前後檢查代次和呼叫者，不在各個鉤子之間檢查；觀察到代次變更或撤權時拒絕請求，不會重放鉤子。

符合條件的本機 Prompt/Resource 讀取在外掛啟用時也使用同一快照執行 HTTP、MCP 和資源或 Prompt 鉤子。鉤子執行期間觀察到快照代次變更會拒絕請求，不重放鉤子；外掛自身的外部存取不受此保證。已驗證擴充通知仍有個別的快照條件，其他路徑仍可能同步存取資料庫。

符合條件的根路徑與虛擬伺服器目錄 Tool `tools/list`、`tools/call` 使用同一代呼叫者與 HTTP 外掛政策，亦適用已驗證且已對應的 OIDC 使用者。Tool 處理開始後代次若變更，關聯請求 ID 的 MCP 錯誤包含 `outcome: unknown` 和 `retryable: false`，客戶端不要自動重送。不支援的政策固定使用完整資料庫路徑。OIDC 首次建立帳號、邀請兌現與 Task 持久化維持既有資料庫路徑。

使用正式 MCP 快照的 gRPC Tool 清單和呼叫會從記憶體讀取服務註冊與 Reflection 結果。gRPC 管理 API、工具預覽和舊版 MCP 的 gRPC 路徑仍在收到請求時查詢資料庫。已運行的執行個體上，符合條件的直接 A2A 呼叫適用相同的中斷續用期限，並在派送前依目前快照重新檢查呼叫者和 Agent。快照缺失或逾期時回傳 HTTP 503。舊版 A2A 路徑和程序啟動仍需要資料庫連線。[各路徑在資料庫中斷時的行為](../../CONFIGURATION.md#database-outage-behavior-by-route)

Gateway 熔斷策略會持久化並在背景重新整理；熔斷狀態和半開探測由各副本獨立維護，狀態查詢和重設只作用於處理該管理請求的副本。未設定熔斷策略時不限制請求。策略變更在快照更新後生效；策略快照不可用或過期時拒絕請求。

選用的 Tool 熔斷外掛也由各副本分別維護滾動視窗和半開探測；副本重新啟動後本機狀態重設。

MCP 和 Tool 限流預設關閉，僅設定後生效。各副本使用 Bucket4j 權杖桶獨立計數，重新啟動後重設；副本增加時總放行量可能隨之增加。Tool 綁定僅支援 `backend: memory` 和 `algorithm: token_bucket`；原 `fixed_window`、`sliding_window` 設定須改為權杖桶，不會自動轉換。

MCP 的 `requests` 同時表示每個 `window` 補充的權杖數及桶容量；閒置後最多可一次放行該數量。這不是精確滑動視窗，也不是副本間共用的配額。

選用的 MCP 資料平面稽核使用有界記憶體佇列在背景寫入；直接 A2A 稽核獨立啟用。佇列預設 10,000 筆（`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`），滿時丟棄新紀錄。寫入失敗後預設額外重試最多 3 次（`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`），每次間隔 1 秒（`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`，單位毫秒），耗盡後丟棄；重試使用相同紀錄 ID。關閉時在有限時間內盡力清空，崩潰或強制終止可能遺失紀錄。請監控 `clever_audit_data_plane_dropped_total` 和 `clever_audit_writes_failed_total`；此機制不保證零遺失。

直接 A2A 呼叫稽核不受 MCP 稽核開關影響，一律使用相同佇列非同步寫入。

## LLM 端點與原則

| 端點或欄位 | 支援範圍 |
| --- | --- |
| `GET /v1/models` | 已授權、啟用且可路由的別名 |
| `POST /v1/chat/completions` | 以公開別名取得一筆 JSON 或 SSE 文字回覆 |
| `POST /v1/embeddings` | 使用支援向量嵌入的別名，回傳單筆或批次向量 |
| `POST /v1/rerank` | 使用重新排序別名將文字文件排序 |
| `POST /v1/audio/speech` | 透過文字轉語音別名產生音訊 |
| `POST /v1/images/generations` | 透過圖像生成別名產生點陣圖像 |
| `POST /v1/responses` | 使用支援 Responses 的別名呼叫無狀態文字或函式工具，支援 JSON 和 SSE |
| `messages` | 非空陣列，角色為 developer、system、user、assistant，內容為字串 |
| `temperature`、`top_p`、`presence_penalty`、`frequency_penalty` | 依序為 0–2、0–1、−2–2、−2–2 |
| `max_tokens` 或 `max_completion_tokens`、`n`、`stop` | 一個正 32 位元上限、一個候選、一個字串或 1–4 個字串 |
| `stream`、`stream_options.include_usage` | 布林值，最終用量取決於供應商回報 |

將 `vendor/*` 註冊為直連別名，上游模型填入 `*`，即可接入同一供應商的一組模型。將萬用字元別名授權給呼叫端。精確別名優先，同一萬用字元別名所配對的模型共用配額。[萬用字元模型別名](../../llm-registry.md#wildcard-model-aliases)

在路由策略中，可為每個 Chat 目標設定 Messages 或 Responses 轉換後的對話中途指令：**保持舊行為**維持現有設定，**保留指令角色**保留 system/developer，**使用者提醒**傳送帶標記但優先權較低的訊息。切換備援時使用該目標自己的設定。[詳情](../../llm-registry.md#mid-conversation-instructions-on-translated-chat-targets)

授權呼叫端使用 `decisions` 別名後，即可將文字分類或按等級評分。可選 `openai`、`typesafe`、`openrouter`，要連接 Microsoft Foundry 請選 `azure-openai`。透過 `POST /v1/decisions` 提交問題陣列，或透過 `POST /v1/systemone` 提交具名問題。[決策模型](../../llm-registry.md#decision-models)

Foundry Cohere 的 `azure-cohere` 介面卡每次最多接收 96 筆文字，請用 `encoding_format` 指定上游傳回 `float` 或 `base64`。選填的 `embedding_types` 陣列只能有一個元素，且必須與前者一致。Vertex SDK 可使用 Clever 權杖和 `gemini_generate` 別名存取 `v1beta1` 的 Google 發布者路徑，專案和位置必須與已登錄的 Vertex Gemini 供應商一致。

為 OpenAI 相容供應商建立「檔案」別名並授權給呼叫端。上傳時以 `X-Clever-Model` 指定別名，再用傳回的檔案 ID 查詢中繼資料、下載或刪除檔案。[檔案 API](../../llm-registry.md#files)

在同一供應商上授予呼叫端批次處理或微調別名，以及檔案別名。上傳資料集後，用公開的檔案 ID 建立工作，再以工作 ID 查詢最新狀態。[批次處理與微調](../../llm-registry.md#batch-and-fine-tuning-jobs)啟用正式環境快照時，檔案綁定與刪除會非同步寫入。上傳後須等資料庫確認綁定才能讀取或作為工作輸入；其他節點須等候快照更新。寫入佇列已滿時會在呼叫上游前拒絕變更，程序異常終止可能遺失待寫入的綁定。 批次與微調工作綁定、狀態及事件游標也會非同步寫入。新工作須等待資料庫確認綁定後才能查詢；待寫入狀態可能暫時與其他節點不同，最終以資料庫中的首個終態為準。工作輸出檔案須等待寫入及快照更新後才能讀取；重複的供應商工作 ID 會使待確認控制代碼失效。 若關聯的團隊或資源已刪除，資料庫拒絕的綁定會失效，不會阻塞後續寫入。

使用已授權的智譜影片生成別名提交文字提示詞、查詢工作並下載 MP4。Gemini GenerateContent 別名支援 Gemini SDK 的文字生成和受支援的函式呼叫。[影片工作](../../llm-registry.md#asynchronous-video-generation) · [Gemini API](../../llm-registry.md#gemini-generatecontent)啟用正式環境快照時，影片工作綁定與狀態會非同步寫入資料庫。提交節點可立即讀取待寫入狀態；其他節點須等候寫入和快照更新。寫入佇列已滿時會在呼叫上游前拒絕新變更；程序異常終止可能遺失尚未寫入的綁定。無法驗證請求識別碼的供應商，其影片工作須等資料庫確認綁定後才能查詢或下載。若背景寫入發現供應商工作 ID 已被綁定，待寫入的工作識別碼會失效。

智譜的 `PROCESSING` 從提交起即顯示為 `in_progress`。預設由閘道代理 MP4，簽章網址不會傳回給用戶端。僅在用戶端獲准查看簽章網址時，才將受信任的 HTTPS 來源加入 `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS`。跟隨 302 重新導向前應移除閘道認證，並由用戶端限制下載大小。[下載原則](../../CONFIGURATION.md#video-asset-delivery)

如需審查影片提示詞，請在 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` 中將本機輸入規則繫結到 `"surface":"video"`。強制模式命中封鎖或遮蔽規則時，會在提交和使用配額前回傳 422。監測模式保留原文。輪詢、下載及產生的媒體均不在檢查範圍內。[影片提示詞規則](../../llm-registry.md#video-prompt-rules)

使用已授權的 Realtime 別名建立文字與音訊 WebSocket 工作階段。受控透傳可將供應商的固定 HTTP 方法和路徑授權給呼叫端。[Realtime WebSocket](../../llm-registry.md#realtime-websocket) · [受控透傳](../../llm-registry.md#governed-passthrough)

Realtime 預設拒絕二進位訊息。僅在無需檢查內容時，才為受信任的模型與供應商版本[啟用雙向二進位轉送](../../llm-realtime-traffic.md#realtime-binary-messages)。

在 `passthrough_match` 中設定路徑前綴、入站 Host 或兩者，即可用自訂路徑呼叫已授權的透傳操作。[掛載供應商操作](../../llm-registry.md#mount-a-provider-operation)

若要沿用用戶端的原始路徑，請在所有副本設定 `CLEVER_LLM_URL_REWRITES` 並重新啟動。第一條同時符合傳入 Host 和路徑的規則會將要求交給現有的推論端點或已授權的掛載。預設關閉。[LLM 路徑改寫](../../llm-registry.md#llm-url-rewrites)

設定向量模型別名時，將**模型能力**設為**向量嵌入**，並授權呼叫權杖使用該別名。SDK 可呼叫 `client.embeddings.create(model="search-embedding", input=["第一篇", "第二篇"])`。用量依權杖、別名和實際供應商彙整。 [Embeddings API](../../llm-registry.md#embeddings)

將模型能力設為**重新排序**，選擇提供相容 `/rerank` 端點的供應商，並將別名授權給呼叫權杖。請求包含查詢、文字文件清單及選填的 `top_n`。結果使用原始索引識別排序後的文件。 [Rerank API](../../llm-registry.md#rerank)

為提供 Speech 端點的 OpenAI 相容供應商選擇**文字轉語音**能力，並將別名授權給呼叫權杖。呼叫 `client.audio.speech.create(model="speaker", voice="alloy", input="你好")` 產生二進位音訊。SDK 也支援串流下載。 [Speech API](../../llm-registry.md#speech)

為 OpenAI 相容供應商的模型別名選擇**圖像生成**能力，並將別名授權給呼叫權杖。呼叫 `client.images.generate(model="illustrator", prompt="一輛藍色腳踏車")`，解碼 `data[0].b64_json` 即可取得圖像。每次呼叫緩衝傳回一張 PNG、JPEG 或 WebP 圖像。 [Image Generation API](../../llm-registry.md#image-generation)

處理上傳檔案時，為相容別名選擇**圖像編輯**、**音訊轉錄**或**音訊翻譯**能力，並授權給呼叫權杖。OpenAI SDK 可透過 `client.images.edit`、`client.audio.transcriptions.create` 和 `client.audio.translations.create` 提交 multipart 檔案。在**配額 → 條件配額策略**中，可以為符合條件的呼叫端、團隊成員、模型或供應商設定請求上限和暫停時段。 [Image Editing API](../../llm-image-editing.md) · [Audio Upload API](../../llm-audio-upload.md) · [Conditional Quotas](../../llm-registry.md#conditional-request-quotas)

[串流轉錄](../../llm-audio-upload.md)使用 `stream=true` 和 `json` 或 `diarized_json`，讀取 SSE 事件直到 `transcript.text.done`。翻譯仍一次傳回完整結果。

若只限制某位團隊成員，請在**團隊成員 ID**（`match.member_id`）填入該成員的使用者 ID。只有經驗證屬於該成員的本機 API 權杖請求才會符合條件。留空則不依成員篩選。

在[條件配額](../../llm-registry.md#conditional-request-quotas)中最多組合 8 個維度。例如選取 `member`、`model` 與 `tag:region`，每個閘道會依成員、模型和區域的組合分別計數。缺少任一維度時會略過該策略。需要涵蓋所有請求時，請另設團隊規則。

依已驗證的呼叫端標籤分組時，輸入 `caller_tag:region`。原有的 `tag:region` 仍優先使用帳號標籤，缺少時使用供應商標籤。在附加條件中，可用全部符合、任一符合及反向判斷組合最多 3 層、16 個條件。缺少維度時，單一條件即使反向判斷也不符合。分鐘、小時和天可選用滑動視窗，跨越固定邊界持續計數。各閘道在記憶體中獨立計數，重新啟動後滑動計數歸零。預設仍為固定視窗。

開啟「Combine multiple limits」即可一併設定請求次數、權杖用量與並行數。未使用的項目留空，填 0 會拒絕適用的請求。例如，將每分鐘請求數設為 20、並行數設為 3，表示每分鐘最多接受 20 次，同時最多執行 3 次。所有計費模式下，各閘道都在記憶體中獨立計數，重新啟動後歸零。

設定每分鐘或每日的權杖上限後，「Token charge time」預設為「At admission」。閘道先預留 1 個權杖，收到用量後再調整起始時段的計數。選擇「At completion」會將上游回報或估算的用量計入完成時段，缺少用量時計為零。並行請求可能超限。這項設定不影響直接配額和實際費用。

在組合請求限額中，預設每次准入均計數。僅與目標無關的策略可選擇重試和切換只計一次。同一呼叫的首次准入計一次，其後的重試和切換可共用該次數。直接限額、目標相關規則、並行限制、Token 和費用仍逐次計算。評審成員、裁判和檢索續接分別計數。請先升級所有副本再啟用。

選擇**每次 Headroom 檢索計一次**（`ccr_turn`）後，首次准入及在相同目標和帳號下的檢索續接共用一次請求額度。重試與切換各自計數。可依模型標籤比對，供應商和帳號規則須另設策略。每輪仍檢查權限、直接限額、Token、並行限制與費用。

將別名的**模型能力**設為 **Responses API** 並授權給呼叫權杖。可呼叫 `client.responses.create(model="respond", input="你好")`。繼續對話時，在下一次請求中傳入歷史訊息與工具結果。 如果上游提供 Chat Completions 或 Anthropic Messages，請選擇透過對話配接器的 Responses API。呼叫端仍使用 `/v1/responses`。 若原生上游支援儲存 Responses，請選擇具狀態的 Responses API，並在同一別名的下一次請求中將傳回的 ID 作為 `previous_response_id`。 [Responses API](../../llm-registry.md#responses-api)

無狀態 Responses 別名透過 Chat 橋接時，若同一輸入已有配對的呼叫，`function_call_output` 可攜帶 JSON 物件。使用 `tool_choice.type=allowed_tools` 和 `mode=auto` 或 `required`，只向上游提供清單中目前可用的函式或自訂工具。類型、名稱和命名空間須完全相符。原生呼叫與儲存續接沿用原有格式。

Responses 可透過相容的 Chat 目標接收內聯 WAV 或 MP3 音訊，並透過相容的 OpenAI 目標接收內聯 PDF。[內聯音訊與 PDF](../../llm-registry.md#inline-audio-and-pdfs)

為支援舊版補全的 OpenAI 相容供應商設定別名，將**模型能力**設為**文字補全**並授權給呼叫權杖。使用 `client.completions.create(model="text", prompt="寫一句話。")` 取得 JSON，或加入 `stream=True` 以使用 SSE。[舊版文字補全](../../llm-registry.md#legacy-text-completions)

將**供應商協定**選為 **Anthropic Messages**，填入 Anthropic API 前綴和金鑰。為 Claude 設定 Chat 別名後，可用 `client.chat.completions` 呼叫。閘道轉換 JSON、SSE、函式工具和用量。 [Anthropic Messages](../../llm-registry.md#anthropic-messages-provider)

原生 Claude 別名可在**模型別名**中啟用 **Anthropic 提示詞快取**，選擇 5 分鐘或 1 小時的有效期，以及 1 或 2 個自動中斷點。用量報告會分別顯示快取讀取及寫入。 [Anthropic 提示詞快取](../../llm-registry.md#anthropic-prompt-caching)

接入 Azure OpenAI 時，將**供應商協定**選為 **Azure OpenAI**，填寫資源位址，並將上游模型 ID 設為 Azure 部署名稱。可使用 API Key 或 Entra 服務主體認證。[Azure 設定及 API 版本](../../llm-registry.md#azure-openai-provider)

Azure 原生無狀態 Responses 固定使用 `/openai/v1/responses`，`model` 填入部署名稱，即使 Chat 使用日期版本也一樣。請選擇 `responses`，或在 `responses_auto` 中將對應的 Azure 目標設為 `native`。Azure 自動模式預設使用 Chat 橋接。原生 Azure 目標不支援使用已儲存的回應接續對話。

接入 **AWS Bedrock** 時填寫區域 Runtime 位址和 SigV4 憑證 JSON。接入 **Google Vertex AI** 時填寫含專案與位置的位址及服務帳戶金鑰。兩種協定皆支援 Chat 和指定文字嵌入模型。 [Bedrock 設定](../../llm-registry.md#aws-bedrock-provider) · [Vertex AI 設定](../../llm-registry.md#google-vertex-ai-provider)

Anthropic SDK 可將 Clever 呼叫權杖用作 API Key，使用已授權的 Chat 別名呼叫 `/v1/messages`。上游可為 Anthropic 或支援所用欄位的 OpenAI 相容 Chat 服務，SSE 以 `message_stop` 結束。`/v1/messages/count_tokens` 支援原生 Anthropic 或具備計數能力的 Vertex AI 或 Bedrock Runtime Claude 目標。計數請求受頻率和並行限制，估算值不計入推論用量。 [Anthropic 用戶端用法](../../llm-registry.md#anthropic-messages-clients)

呼叫方、模型與供應商的配額都須通過檢查。RPM/TPM 以 UTC 自然分鐘計算，每日配額於 UTC 午夜重設。以 Token 計量的要求每次放行時先預扣一個 Token，依原始時段結算一次，已放行的要求可能超額。供應商未回報用量時，符合條件的 Chat 文字或工具呼叫預設使用估算值結算。用量頁會另外顯示估算值。快取輸入已計入輸入總數，未知用量與零分開顯示。完成、用戶端斷線或逾時時釋放並行名額。副本當機後，租約於上游要求逾時再加一秒時到期。

所有記帳模式預設都會將估算值計入 Token 配額。設定 `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=true` 後，估算用量會釋放每分鐘與每日預扣的 Token。只要輸入或輸出有一項採用估算，該次呼叫的全部 Token 都可豁免。同一請求中的其他呼叫單獨結算。僅在所有呼叫方皆可信時啟用。若用戶端在供應商回報用量前中斷串流，已收到內容的估算用量也會豁免。條件式 Token 限額也遵循此設定。啟用後，按准入計數會退回估算呼叫的預留值，按完成計數則不增加用量。完全沒有用量時，前者與直接限額仍保留一個 Token，後者計零。請求次數、並行限制、供應商完整回報的用量、預算預留與估算用量紀錄均維持原有處理方式。啟用前請[升級所有日誌讀取端](../../llm-replica-contract.md#estimated-token-quota-policy)，重播時沿用每筆紀錄寫入時的決定。

在模型別名的路由策略中，最多加入兩個同團隊的其他供應商，填寫各自的上游模型 ID，再依優先順序儲存。閘道先嘗試較高優先級的目標，再依所選策略在同一級內選擇。優先級相同時，順序容錯移轉會先呼叫主要供應商。可在配額中設定供應商共用上限，在用量中依供應商查看實際嘗試次數。串流輸出開始後若中斷，本次請求即結束。可選擇順序容錯移轉、加權輪詢或工作階段黏性。權重範圍為 1–100，預設依 `X-Clever-Session-ID` 維持工作階段黏性。 在同一面板可設定最多切換目標數、每個目標的重試次數、重試間隔、可重試的上游狀態碼及 Retry-After 上限。 在同一面板啟用目標健康檢查後，可設定連續失敗閾值和冷卻時間並查看各目標狀態。冷卻後由正常推論請求驗證恢復。 路由策略也支援最低成本、最低延遲和最低負載。最低成本使用同幣別的目前價格，啟用正式環境 LLM 快照時，最低延遲、最低負載和健康冷卻使用目前閘道程序的本機狀態，重新啟動後重設；副本之間不共用復原租約。未啟用快照時繼續使用資料庫共用訊號與冷卻狀態。

加權輪詢的**回退順序**預設為註冊順序。選擇**循環**後，閘道從首選目標的下一項繼續，在同一優先級內循環。團隊的 OpenAI Chat 主要目標使用明確的模型時，可以啟用背景探測。探測可能產生額外的供應商費用。在執行探測的閘道設定 `CLEVER_LLM_BACKGROUND_HEALTH_ENABLED=true`，再選擇公開提示範本，設定輸出上限、間隔、逾時、忽略的 HTTP 狀態碼與選用的到期時間。到期時間留空時採用三個探測間隔。探測逾時按 408 處理，預設忽略 408 和 429，清空清單則不忽略任何狀態碼。請勿在選路標頭和 Cookie 中放入憑證。

未使用語意路由時，若首次推論前所有可選目標都因健康狀態被略過，閘道會回傳 HTTP 503 和 `upstream_unavailable`，並在可計算時附上 `Retry-After`。該值以秒為單位，僅供安排重試。探測或復原嘗試仍可能失敗。無法判斷等待時間時會省略此欄位。

所有副本升級後，可在同一目標重試等待中選用指數退避並加入隨機延遲。推論重試從 250 毫秒開始逐次加倍，最多 2 秒。接受的供應商 `Retry-After` 可取代此基準。設定的重試間隔為下限，另加 0–250 毫秒隨機延遲，合計最多 5 秒。切換目標或帳戶僅使用設定的間隔。請求總時限和重試次數上限不變。選擇固定間隔即可還原預設值。

所有副本升級後，在模型別名的路由原則開啟[目標健康檢查](../../llm-registry.md#target-health-and-cooldown)。預設計入 HTTP 408、429 和所有 5xx。自訂清單最多選 16 個狀態碼，留空則不依狀態碼冷卻。逾時和傳輸故障可分別關閉。冷卻的 `Retry-After` 上限為 0 時沿用固定時間，設為 250–600,000 毫秒可採用供應商的正值提示，超過上限時取上限。冷卻規則不會增加重試次數。

在路由策略中依優先順序加入標頭、Cookie、呼叫端金鑰 ID 與用戶端 IP。閘道採用第一個非空值，自訂來源會略過回應快取。主備目標的重試次數留空時沿用模型預設值，也可分別填入 0–5 次，0 代表不重試該目標。首次呼叫、重試、切換帳號和容錯移轉合計最多 9 次。語意查詢和 Headroom CCR 後續呼叫另計。

在 Responses 模型別名的 **Headroom 策略**中選擇信任的壓縮服務。有狀態別名只傳送本次請求中符合條件的歷史，一律停用 CCR。支援檢索的無狀態路由可啟用 CCR，並個別允許透過 OpenAI Chat 或 Anthropic Messages 橋接的請求。供應商的每次呼叫皆單獨計量。彙總用量時預設要求每輪都回報用量。啟用 `X-Clever-Headroom-Affinity` 後，請設定負載平衡器，讓路由鍵相同的請求送至同一個 Headroom 執行個體。

升級所有副本後，可啟用 `turn_id_utf8`，將 Headroom 回合 ID 限制在 128 個 UTF-8 位元組內。啟用 CCR 和用量彙總後，才可開啟 `estimate_missing_usage`。符合條件的非串流回應含估算值時會附上 `X-Clever-Usage-Estimated: true`。估算值預設計入權杖配額，預留費用仍記為不確定支出。兩項預設關閉，降版前請先關閉。

若要讓同一呼叫者重複送出相同 Chat 請求時重用已完成的 CCR 回覆，請啟用 `cache_retrieval`、檢索和用量彙總，並將快取期限設為正數。僅支援呼叫者範圍的精確快取與直接路由。命中時重新驗證授權及檢查規則，傳回首次彙總值，略過壓縮和生成，避免重複計費。用量經估算、沒有接續或包含應用工具時不寫入此快取。

[用量匯出](../../llm-registry.md#object-storage-usage-export)可分別設定 S3 相容 HTTPS 端點、Google Cloud Storage 與 Azure Blob。請使用專用憑證。非同步傳送可能遺失事件。如需替換 Azure Blob 預設位址，請將 `CLEVER_LLM_AZURE_BLOB_ENDPOINT` 設為受信任的 HTTPS 來源位址。如需自訂 GCS XML API 位址，請僅將 `CLEVER_LLM_GCS_ENDPOINT` 設為受信任的 HTTPS 來源位址。此位址會收到儲存空間存取權杖，權杖仍由 Google 核發。

僅原生 Amazon S3 和 GCS 支援[工作負載身分](../../llm-registry.md#cloud-identity-for-usage-export)。將 `CLEVER_LLM_S3_AUTH_MODE` 或 `CLEVER_LLM_GCS_AUTH_MODE` 設為 `cloud_identity`，並移除該目的地的明確匯出憑證及自訂端點。請驗證工作負載能否在目標儲存桶中建立物件。

可為每個物件儲存目的地個別設定[路徑前置詞和壓縮方式](../../llm-registry.md#object-prefixes-and-compression)。若要將未壓縮的 NDJSON 寫入 Amazon S3，請設定 `CLEVER_LLM_S3_COMPRESSION=none`。

[物件上傳重試](../../llm-registry.md#object-upload-retries)預設關閉。設定 `CLEVER_LLM_S3_MAX_RETRIES=1` 後，收到指定的暫時性 HTTP 錯誤時可再試一次。各次上傳共用兩秒時限及同一個僅可建立的物件鍵。寫入結果不明時仍可能回報失敗。

[快取命中記錄](../../llm-registry.md#cache-hit-objects)預設關閉。設定 `CLEVER_LLM_S3_CACHE_EVENTS=true` 後，通過複核的 Chat 精確及語意快取命中會另行寫入 `cache_hit/`。可選的權杖數來自快取中的原始回覆，請與計費分開統計。向量查詢仍可能產生費用。

設定 `CLEVER_LLM_S3_JOB_EVENTS=true` 可將[工作終態摘要](../../llm-registry.md#terminal-job-objects)寫入 `job_terminal/`。預設關閉。批次處理或微調工作首次提交終態後才會產生摘要。輪詢不會增加推論費用，缺少的權杖數欄位保持省略。

在**費用與預算**中設定上游模型單價、每次嘗試的預留金額和團隊的日、週、月或季限額，依幣別查看估算費用、進行中的預留及未確認的預留。即使關閉 MCP 正式環境快照，JDBC 後端仍一律使用 LLM 快照。若無法驗證儲存的交易一致性範圍，啟動會失敗。在 `memory` 模式下，各閘道依最近載入的原則在本機預留金額。其他副本下次成功重新整理快照時才會看到已提交的費用。

在 `clever.properties` 中設定 `clever.llm.accounting.mode=memory`，省略時也預設使用 `memory`。沿用舊值 `local` 會導致啟動失敗。升級前，如需非同步記帳，請改用 `memory`。如需即時驗證使用者委派或讓多台閘道共用預留額度，請改用 `database`。環境變數 `CLEVER_LLM_ACCOUNTING_MODE=database` 優先，讓多台閘道在同一主資料庫預留 TPM、每日 Token 額度及預算。額度耗盡時傳回 429，主資料庫無法確認放行時傳回 503。實際用量可能超過預留量。所有模式的 RPM、條件式限流及並行數均依程序計算。切換前等候請求結束、重播本機日誌並對帳。所有副本須採用同一模式，啟用 `database` 前請移除本機日誌設定。下文的非同步投遞及日誌說明適用於 `memory` 模式。請參閱[計費模式與復原](../../llm-replica-contract.md#choose-a-billing-topology)。

**LLM 快照授權。** 設定 `CLEVER_LLM_ACCOUNTING_MODE=memory` 或省略計費模式時，撤權會在快照重新整理後生效。請透過外部流量控制，確保只有一台閘道接收推論請求。模型探索與推論使用目前有效的 LLM 複合快照，驗證本機 API Token（JWT）及對應到這些權杖的 OIDC 呼叫端的委派權限，派送前再驗證一次。管理介面、MCP 和 A2A 的授權方式維持不變。`database` 模式還會透過 JDBC 即時驗證使用者委派。

快照重新整理或到期前，已撤銷的權限可能仍可使用。正常情況下快照最長有效期預設為 5 秒，資料庫故障觸發延長時預設為 1 小時，從上次成功載入的開始時間算起。設定 `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0` 可在故障期間保留正常上限。快照遺失或到期時停止派送。啟動、快照重新整理與帳單投遞仍需 JDBC。選用的本機日誌同步寫入磁碟、共用快取、JWKS 重新整理、外部整合及上游請求仍可能產生 I/O。

**本機模式部署。** 單機能負荷尖峰流量時可用單機。採用熱備援時，兩台閘道連線至同一主資料庫，維持原則、簽章金鑰及認證資料加密金鑰一致。由外部負載平衡器僅向一台閘道開放對外流量，Clever 不會自動選出主機。切換前封鎖原主機的所有推論入口，等候請求及串流結束，核對帳單提交和重播結果，確認備機已更新預算。切回時對調主備角色並重複檢查。多台同時服務可能短暫超支。RPM 與 TPM 仍依程序計數。請參閱[主備切換與磁碟遺失處理](../../llm-replica-contract.md#active-and-standby-handover)。

**預設記憶體投遞。** 多個消費者平行處理寫入，共用佇列預設容量在 `memory` 模式下為 131,072 筆，在 `database` 模式下為 10,000 筆。排隊、等待重試與執行中的寫入都會占用容量。一次請求可能同時產生用量紀錄與路由說明。加大佇列可緩衝突發流量，但積壓時會占用更多堆積記憶體，也需要更長時間排空，資料庫持續寫入的能力不會因此提高。可透過 `CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY` 設定正整數調整容量。進行中請求的記帳追蹤另有 8,192 筆固定上限；達到上限後，即使佇列未滿，新增請求的記帳也可能遺失。同一請求的事件依提交順序處理，失敗分組退避時其他請求仍可處理。資料庫寫入發生可重試的 SQL 錯誤後，首次嘗試之外最多重試 3 次，固定間隔 1 秒。可透過 `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES` 設定重試次數（非負整數，0 表示不重試），透過 `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS` 設定間隔（正整數，單位毫秒）。重試耗盡後丟棄該寫入；佇列已滿時立即丟棄新寫入。確認的資料或約束錯誤及無關執行期錯誤也會立即丟棄。每次丟棄都會增加 `clever_llm_usage_write_failures_total`；累計丟棄數達到 2 的次方時記錄日誌。正常關閉最多等待所有消費者 10 秒，剩餘寫入可能遺失；型別化事件介面不提供持久化或訊息中介軟體投遞。 帳號冷卻寫入沿用原有行為：資料庫提交成功但確認遺失時，重試可能再次累加限流次數並延長冷卻；這與用量費用結算無關。

**批次入帳。** `memory` 模式的行程內佇列保留同一請求的事件順序，由單一收集器組成批次，再由多個寫入執行緒平行提交。每批最多包含 128 個不同的請求。同一請求的計費明細與路由說明相鄰且均已入列時，可在同一筆交易中提交，仍各佔一個佇列名額。預設從批內最早的事件入列起等 1 秒。透過 `CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS` 設定毫秒數，設為 0 則不等待。滿批或關閉時提前寫入。排隊、重試與資料庫作業可能使入帳時間超過此窗口。PostgreSQL 可在同一交易內批次寫入路由說明及符合條件的用量、費用明細。啟用團隊預算且由供應商回報 Token 數的成功請求，可一併結算呼叫方、成員及提供方預算，彙總呼叫方、模型、目標配額和持久化的固定視窗請求計數。涉及條件預算、分層預算警示閾值或資源及預算標籤時仍逐筆結算。其他結算仍逐筆處理。使用 `clever_llm_usage_write_pending` 觀察排隊、等待重試和執行中的事件總數。停流後確認歸零，核對失敗計數與帳單後再關閉閘道。

**帳單投遞失敗。** `CLEVER_LLM_BUDGET_FAIL_MODE` 預設為 `sticky`，繼續使用本機的預算資料。若非同步投遞帳單持續失敗，`closed` 模式在 `CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS` 指定的寬限期後（預設 600 秒，範圍 1–86,400 秒），僅對適用封鎖型預算的新嘗試傳回 HTTP 503 `budget_unverified`。資料庫復原後請確認該閘道已成功投遞帳單。未啟用日誌時，可能需要使用未設定預算的測試團隊發出一次受控的計費請求。

**選用本機日誌。** 為每個程序分別設定 `CLEVER_LLM_USAGE_JOURNAL_DIR`，使用專屬且持久保存的 POSIX 目錄絕對路徑（`0700`）。`CLEVER_LLM_USAGE_JOURNAL_KEY` 使用標準 Base64 編碼的獨立 32 位元組金鑰。`CLEVER_LLM_USAGE_JOURNAL_CAPACITY` 預設 10,000 筆（範圍 1–100,000 筆，每筆加密後最多 256 KiB）。嘗試結束時記帳需等候本機寫入磁碟，JDBC 仍非同步寫入。日誌已滿或無法寫入時可能立即拒絕新嘗試。[重播](../../llm-registry.md#billing-delivery-and-local-replay)需保留原磁碟區、金鑰、路徑、JDBC URL 和資料庫方言。磁碟遺失或寫入前程序當機仍可能漏記。

如需依使用者、OIDC 簽發者或對應規則統計 Token 用量，請在各副本設定相同的 `CLEVER_LLM_USAGE_ATTRIBUTION_KEY`。預設關閉收集功能。同時具備該團隊 `llm.read` 和 `llm.manage` 權限的操作人員可[查詢並匯出使用假名識別碼的用量](../../llm-attribution-export.md)。報表分列供應商回報值與估算值，原有呼叫端配額維持不變。中斷前收到的實際用量也計入回報值。若供應商回報的總量確認推理 Token 另行列出，則按輸出單價計費一次。

為 DashScope Fun-ASR 模型設定每秒音訊單價。Clever 依供應商回報的時長結算每個 WebSocket 任務，包含中斷前已回報的部分用量。[模型計價](../../llm-registry.md#spend-estimates-and-team-budgets)

上傳音訊的轉錄及翻譯請求預設維持原先的預留金額。請先升級所有副本、確認供應商可信並設定每秒單價，再設定 `CLEVER_LLM_AUDIO_REPORTED_DURATION=true`。成功且有明確時長的請求依秒數結算。計費時不採用上傳檔案標頭中的時長。[上傳計費規則](../../llm-audio-upload.md#charging-for-uploaded-audio)

在 `/v1/chat/completions` 中以 `tools` 宣告函式，從回傳的 `tool_calls` 取得呼叫。應用程式驗證參數後執行，並使用包含 `tool_call_id` 的 `tool` 訊息提交結果。[函式呼叫格式](../../llm-registry.md#function-tools) 頂層 `functions: null`、`function_call: null` 與 assistant 歷史中的 `function_call: null` 會視為未提供。只有 OpenAI 相容目標、專用 Anthropic 轉接器、Vertex Claude、具備現代函式呼叫能力的 Vertex AI Gemini 2.0 和 2.5 模型，以及 Bedrock Converse Chat 支援部分舊版 `functions` 和 `function_call` 格式。專用 Anthropic 轉接器、Vertex Gemini 路徑和 Bedrock Converse Chat 僅支援單一 choice。Bedrock Converse Chat 每次回應只接受一次函式呼叫，拒絕 `strict: true`，舊版欄位與現代函式呼叫欄位不可混用，緩衝回應和二進位串流都會對應為舊版 Chat 結果和 SSE。Vertex Claude 要求明確宣告 `functions`，只支援單一 choice，每次回應最多傳回一次函式呼叫。它會拒絕遠端圖片和 `strict: true`。一般 Claude 對話和現代工具呼叫請使用 Messages 介面。Vertex Gemini 3.x 等其他轉換轉接器不支援舊版格式。

若相容於 OpenAI 的 Chat 上游在串流中回傳完整的工具呼叫但省略 `index`，可在每個副本啟動時設定 `CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS=true`。此選項預設關閉。每個呼叫須有獨立 ID，參數須為完整的 JSON 物件，同一個候選項目中不得混用有索引和無索引的呼叫。[串流工具呼叫規則](../../llm-registry.md#function-tools)

若 OpenAI 相容服務支援過程用量，可在所有複本設定 `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS=true` 並重新啟動。預設關閉。啟用後，單一選項 Chat 串流可轉送布林參數 `stream_options.continuous_usage_stats`。呼叫端設定 `include_usage=true` 後只會收到一次最終用量彙總。[限制與計費](../../llm-stream-usage.md#optional-upstream-progress-counts)

需要 JSON 輸出時，在 `/v1/chat/completions` 中選擇支援 `response_format` 的 OpenAI 相容模型，使用 `json_object` 啟用 JSON 模式，或用 `json_schema` 指定輸出結構。SSE 使用相同參數。[結構化輸出](../../llm-registry.md#structured-output) Vertex Gemini 也支援這兩種格式，部分 Bedrock Converse 模型支援 `json_schema`。請先確認目標模型，並在應用程式中驗證完整的 JSON 輸出。

[Bedrock Titan](../../llm-registry.md#aws-bedrock-provider) 每次向量請求可提交 1–9 筆文字，逐筆檢查配額和費用。首筆成功後若後續呼叫失敗，閘道會停止處理且不傳回任何向量。已完成的呼叫仍會計費。

在 `/v1/chat/completions` 中呼叫推理模型時，選擇 OpenAI 相容目標，並依模型支援範圍設定 `reasoning_effort`。單獨讀取 `reasoning_content`。供應商要求在函式呼叫後重送推理內容時，請將它保留在助理歷史中。[推理模型](../../llm-registry.md#reasoning-models)

呼叫支援視覺的模型時，可在使用者訊息中混用 `text` 和 `image_url` 內容片段。HTTPS 圖片由供應商讀取，內嵌 Base64 圖片計入請求大小上限。[圖片輸入格式](../../llm-registry.md#typed-content-and-image-input)

使用 Chat 音訊輸入時，將別名設為**對話補全（音訊輸入）**，並選擇支援音訊的 OpenAI 相容或 Azure OpenAI 目標。在使用者訊息的 `input_audio` 片段中傳入 Base64 編碼的 WAV 或 MP3。JSON 和 SSE 皆回傳原有的文字或工具呼叫結果。[音訊輸入格式](../../llm-registry.md#chat-audio-input)

使用 Chat 音訊輸出時，將別名設為**對話補全（音訊輸出）**，並請求 `modalities=["text","audio"]`。完整回應從 `message.audio` 讀取，PCM16 串流片段從 `delta.audio` 讀取。 [音訊輸出協定](../../llm-registry.md#chat-audio-output)

在**支出與預算**中為團隊、呼叫端或供應商選擇 UTC 日預算，或依 IANA 時區計算的曆季預算。呼叫端與供應商預算支援警告或封鎖，臨界值通知可在主控台查看，也可傳送到維運設定的 webhook。 [按範圍設定支出預算](../../llm-registry.md#caller-and-provider-spend-budgets)

選擇每位團隊成員的獨立預算，同一成員的權杖共用其額度。支出顯示所有成員的合計。請透過[預算標籤 API](../../llm-registry.md#budget-tag-assignments) 設定呼叫端和模型標籤，再於主控台新增條件。 如果 Chat 別名的每個目標都在任何上游嘗試之前被各自的目標預算拒絕，回應會回報設定順序中第一個目標的規則。

如需讓推論服務的 OIDC 簽發者提供[已驗證的費用標籤](../../llm-registry.md#apply-verified-cost-tags)，請在所有副本的 `CLEVER_LLM_OIDC_ISSUERS` 中為該簽發者設定 `tag_claims` 並重新啟動。有效宣告僅在本次請求中覆寫同名的呼叫端或團隊標籤。宣告缺少或無效時保留原值。計費用量會以明文記錄生效值，請僅對應由簽發者管理的非敏感標籤。

對於 Chat 別名，若供應商或指定憑證的預算用盡，閘道會略過該目標，不計入回退次數。團隊或呼叫端的預算用盡會阻擋整個請求。所有目標都超出預算時，Clever 會傳回 HTTP 429 `budget_exceeded`。

在**模型別名 → 聊天策略**中設定本機 Chat 護欄，也可為符合條件的文字請求啟用精確回應快取。快取 TTL 可設定為 1–604,800 秒；設定超過 3,600 秒前須升級所有副本。回退舊版本前，須將相關 TTL 降至 3,600 秒或以下，並確認所有副本已觀察到更新。 [聊天策略](../../llm-registry.md#chat-guardrails-and-exact-response-caching)

Chat 快取預設僅作用於呼叫端。只有經過授權、可在同一團隊使用該別名的可信呼叫端，才應透過管理 API 將 `cache_scope` 設為 `team`，因為語意重用可能在不同提示下也暴露隊友的回應。PUT 時省略該欄位會保留現有作用域，設為 `caller` 即可還原。

如需向呼叫端顯示 Chat 快取診斷資訊，請在各副本啟動時設定 `CLEVER_LLM_CACHE_DEBUG_HEADERS=true`，預設關閉。命中時傳回 `x-clever-cache-layer`，僅語意命中會傳回 `x-clever-cache-similarity`。即使未寫入快取，新產生的回應也可能帶有 `x-clever-cache: miss`。如需將符合條件的有序純文字內容區塊陣列納入 TTL 為正值的 Chat 別名的精確快取，請在每個副本啟動時設定 `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true`，預設關閉。該選項不需要語意快取，不會啟用嵌入呼叫，也不會改變現有的 include_history 行為。如需將單純字串提示且 `response_format.type=json_object` 的請求納入 TTL 為正值的 Chat 別名的精確快取，請在每個副本啟動時設定 `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true`（對應 `clever.llm.cache.exact.json.object=true`），預設關閉。此選項只做精確比對，使用記憶體或 JDBC 快取，不會啟用嵌入或語意比對，不支援工具、媒體、串流或 `json_schema`。只有當助理內容恰好是一個有效的 JSON 物件時才會寫入快取，重播時會再次驗證，且不改變任何 schema。JSON 模式下，純文字區塊陣列需要同時開啟上述兩個選項，文字長度限制不變。語意快取的 `include_history` 不能取代文字區塊開關。

如需重用空白字串、內容為 null 的明確拒答，以及因 `length` 截斷且含非空白字元的文字，請在各副本啟動時設定 `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true`。此選項預設關閉，須將有效期限設為正值並限定在呼叫端範圍。只有同一呼叫端的文字請求完全相符時才會重用這些回覆，到期前可能再次收到同一拒答或不完整的答案。JSON 物件和團隊範圍沿用原有規則。

Chat 輸出護欄會分別檢查每個回傳工具呼叫的參數，包括跨串流片段的參數。執行模式下，結構化參數符合遮罩規則時會阻止回應，而非修改參數。輸入護欄也會檢查所選歷史中的函式名稱與參數，不檢查工具呼叫 ID。結構化欄位符合執行模式的遮罩規則時會阻止請求。外部或語義輸入檢查可能將這些值傳送至設定的服務。工具呼叫的參數是一段以字串承載的 JSON 文件，因此還會在解析 JSON 字串跳脫後再檢查一次，以 Unicode 跳脫隱藏在參數中的詞同樣會被發現。只有參數會這樣檢查；函式名稱、訊息內容和其他欄位都依原文檢查。解析後的文字只用於比對：符合的參數會被拒絕，不會被改寫。設定外部或語義檢查時，每個欄位仍作為一條文字傳送；含有跳脫的參數以解析後的文字代替原文傳送，因此傳送的文字數量和總長度不會增加。監控模式下，串流回應逐影格檢查並原樣交付：關鍵詞規則既比對原文，也比對解析後的文字，且結果與提供方如何分影格無關；正則規則對完整的參數同時比對原文和解析後的文字。 設定外部或語義輸出檢查時，工具參數可能傳送至選定的檢查或向量服務。

維運人員可以為 MCP 閘道、虛擬伺服器、透傳路由和其他支援的推論協定綁定護欄。 [協定和路由綁定](../../llm-registry.md#protocol-and-route-guardrail-bindings)

如需檢查 WebSocket 文字，請在 `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` 中分別綁定 `realtime` 和 `fun_asr`。只設定 Chat 不會檢查這兩條路由。[WebSocket 文字規則](../../llm-realtime-traffic.md#what-the-websocket-guardrails-inspect)逐一檢查重組後的完整訊息，不檢查音訊。

對 `speech`、`image_generation`、`image_editing`、`embeddings`、`batches` 和 `fine_tuning`，可綁定本機輸入規則，在轉送前檢查文字或建立工作時的參數。`audio_transcription` 和 `audio_translation` 可檢查選填提示詞及傳回的轉錄或翻譯文字。強制檢查輸出時，閘道會等轉錄串流結束並通過檢查後再傳送。檢查範圍不含上傳的二進位檔案和產生的媒體。

本機輸入規則可檢查全部訊息（預設）或僅檢查最新一輪。每條規則可繼承規則集設定或單獨覆寫。Presidio 可透過 `external_guardrails.input_messages` 單獨設定輸入範圍，預設也是 `all`。選擇 `latest_turn` 後，該項檢查會略過已回答的歷史訊息和 system/developer 指令。Presidio 只會收到所選範圍內的輸入文字。輸出檢查仍涵蓋完整回答。啟用逐規則覆寫或變更 Presidio 輸入範圍前，請先升級所有服務副本。

規則支援忽略大小寫的關鍵詞及有界正規表示式。維運可按部署、模型、團隊及呼叫端重複使用策略，並為 Chat Completions 設定以語意範例判斷的允許與拒絕檢查。 [Chat guardrail bindings](../../llm-registry.md#reusable-chat-guardrail-bindings)

升級所有服務副本後，在**聊天策略**中選取[本機敏感資訊規則](../../llm-registry.md#local-sensitive-data-rules)。每條規則只能選一種比對方式。可用 `pii` 選取九種內建偵測器之一，也可為自訂正規表示式設定 `capture_group: 1`，只遮蔽第一個擷取群組。先用模擬樣本在 `monitor` 模式下檢查誤報和漏報，確認後再啟用 `enforce`。降版前請移除這些規則。

同一編輯器也可連接 Presidio Analyzer，並透過獲授權的向量嵌入別名啟用語意快取。包含對話歷史預設關閉；啟用後，符合條件的歷史文字（包括 system 和 developer 指令）會傳送給向量供應商。啟用前須升級所有副本，回退舊版本前須關閉此選項。 [外部檢查](../../llm-registry.md#external-content-safety-with-presidio) · [語意快取](../../llm-registry.md#semantic-chat-response-caching)

需要獨立的去識別化服務時，選擇 **Presidio 分析與去識別化服務**，填寫兩個 HTTPS 基底網址。僅同源網址可共用憑證。選擇**遮蓋**可依實體設定動作，在執行模式選擇**阻止**會攔截所有命中。實體清單留空時使用全部辨識器。命中的文字可能傳至兩個服務，啟用前請確認兩處網址均可信。[雙服務設定](../../llm-registry.md#presidio-pipeline)

在聊天策略中啟用單條使用者訊息的角色標記，可在向量化時為單條提示詞加入使用者角色和結尾換行。此選項（`semantic_cache.include_user_role`）預設關閉，對話歷史仍由獨立開關控制。啟用前須升級所有副本，啟用後請重新校準相似度閾值，回退舊版本前須關閉此選項。

升級所有服務副本後，啟用**外部護欄**並選擇 **OpenAI Moderation**。輸入獨立的 OpenAI 金鑰，將逾時設為 50–2,000 毫秒。切換檢查服務不會沿用金鑰。儲存前請確認 `external_guardrails.input_messages`。此選項會將所選範圍內的輸入文字傳送到 `https://api.openai.com/v1/moderations`，使用 `omni-moderation-latest` 審核，監測模式也會傳送。預設檢查全部訊息（`all`），選擇 `latest_turn` 可略過已回答的歷史訊息和 system/developer 指令。

**監測**模式記錄命中後放行。**執行**模式會在推論前攔截命中的輸入（HTTP 422）。遠端審核失敗時，執行模式預設傳回 HTTP 503。僅在允許這類故障期間繼續請求時啟用 `fail_open`。[OpenAI Moderation 設定](../../llm-registry.md#openai-moderation-for-input-text)

如需審查輸出，請啟用 **Configure Moderation service and output checks**，並確認 HTTPS 基底網址、模型與欄位。切換模式或變更網址時須重新輸入金鑰。系統以換行符號串接選取的文字。即使僅監測，輸出也可能包含快取回覆與工具參數。`category_thresholds` 非空時，僅比較列出的類別，分數達到或超過門檻即命中。`output_fail_open` 可單獨決定輸出審查失敗時是否放行，預設關閉。

升級所有副本後，選擇 **Lakera Guard** 並輸入獨立的 API 金鑰。可檢查輸入、輸出或兩者。Clever 會依所選方向將輸入以 `user` 角色、輸出（含快取回覆與工具參數）以 `assistant` 角色傳送至 設定的服務（預設 `api.lakera.ai`），監測模式也會傳送。若要攔截內容，請在 Lakera 為對應角色開啟攔截，並在 Clever 選擇**執行**。執行模式會暫存串流輸出直至檢查完成，監測模式則立即轉送。輸入與輸出的故障放行開關預設皆關閉。 可填入 `project_id` 為輸入和輸出指定同一專案，留空使用預設政策。切換專案或恢復預設政策時須重新輸入 API 金鑰。 [限制與故障處理](../../llm-registry.md#lakera-guard-for-input-text) 請只為信任的 HTTPS 服務填寫 `lakera_base_url`。Clever 會附加 `/v2/guard`，並傳送金鑰與所選文字。變更或清除自訂位址時須重新輸入金鑰。

在**聊天策略**中選擇 Bedrock 防護機制、Azure 提示防護或文字審核、兩種阿里雲服務之一，或可信任的自訂 HTTPS 服務。請設定獨立憑證，再選擇檢查輸入、輸出或兩者。監測模式也會將文字傳給該服務。執行模式會暫存串流輸出並重新檢查快取回覆。Lakera 可選擇遮蔽位置明確的個人資料。請先升級所有副本再啟用這些設定。[憑證、上限與故障處理](../../llm-registry.md#external-chat-screening-services)

僅在自訂服務需要依模型選擇規則時啟用 `include_model`。輸入、輸出和快取檢查會在 `model` 欄位傳送公開別名。閘道不會附加供應商部署名稱或呼叫者憑證。

Messages、Responses、Gemini、文字補全及重新排序可在[通訊協定繫結](../../llm-registry.md#external-review-for-text-protocols)中選用 `external` 定義。設為 `action=block` 並檢查所有輸入訊息。監控模式也會向所選服務傳送文字。部署時注入密鑰，變更後重新啟動每個複本。強制模式須等完整輸出檢查結束才傳送串流內容。

在聊天策略中設定語意選模，或讓有限數量的模型共同回答，再由評審模型生成最終回覆。 [語意路由](../../llm-registry.md#semantic-model-routing) · [多模型評審](../../llm-registry.md#multi-model-ensemble-and-judge)

在**聊天策略 → 語意路由**開啟同一工作階段沿用已選供應商的選項，同一呼叫端即可重用成功配對的結果。每次 Chat 請求只傳一個 `X-Clever-Session-ID` 或 `X-Aisix-Session-ID`。預設閒置 3,600 秒後失效，各閘道實例獨立維護，重新啟動後清空。命中時略過向量或分類呼叫，仍需通過授權並依實際 Chat 呼叫計費。

如需個別設定，請為該範例輸入 0 到 1 之間的相似度門檻。留空時沿用原則的門檻。符合資格且得分最高的範例決定路由。

在**聊天策略 → 多模型集成**中允許裁判串流回覆後，單則純文字使用者訊息可以設定 `stream: true`。評審組的回覆僅在內部傳遞。設定 `stream_options.include_usage` 後，若每個成功回覆均有用量報告，閘道會在 `[DONE]` 前傳回一次總用量。核對帳單時請逐筆查看呼叫紀錄。

非串流回覆預設只顯示裁判用量。開啟顯示非串流合計用量後，閘道會加上成功的評審組回覆用量。無法驗證總數時，回覆省略 `usage`。這項設定不影響串流回覆或個別呼叫的計費。

在平台目錄的 OpenAI 相容或 Anthropic 供應商上開啟 API Key 帳戶，可設定備用金鑰、查看冷卻和供應商回報的用量。[供應商帳戶](../../llm-registry.md#manage-a-secondary-provider-api-key)

在團隊的**模型別名**頁面開啟用戶端設定，複製 Claude Code 或 Codex 命令，並使用獲該別名授權的 Clever 呼叫權杖。[用戶端設定](../../llm-registry.md#connect-claude-code-or-codex)

若 Codex 傳送含命名空間的工具，請選擇透過 Chat 轉換的 Responses 別名（`responses_bridge`）。第三方原生 Responses 別名會拒絕這類宣告。

在 24 小時內將 SDK 回應的 `x-clever-request-id` 貼到路由解釋頁面。呼叫者可查閱自己的摘要，有相應範圍 `llm.manage` 權限的維運人員可查閱選取目標與嘗試時間軸。[請求和嘗試診斷](../../llm-registry.md#request-and-attempt-diagnostics) 呼叫者說明使用每節點最近 8,192 筆的有界記憶體檢視；跨節點或較早請求的首次查詢可能回傳空說明，背景讀取完成後可重試。資料庫中斷時只能讀取本節點已有的說明。

**401** 檢查效期及撤銷狀態。**403** 檢查團隊、工作階段權限、授權與啟用狀態。**409** 重新載入版本。**429** 查看錯誤碼並依 `Retry-After` 重試。**502/504** 檢查供應商及逾時設定。**503** 檢查相依服務或資料庫。SSE 出錯或未收到 `[DONE]` 即結束時，回覆不完整。[API 與租約規則](../../llm-registry.md)

## 相關技術文件

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge 相容範圍](../../COMPATIBILITY.md)
