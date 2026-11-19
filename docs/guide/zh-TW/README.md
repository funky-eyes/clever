# Clever 部署與使用指南

## 設定檔

將 `conf/clever.properties.example` 複製為 `conf/clever.properties`，設定 `clever.jwt.secret`、`clever.bootstrap.admin.username` 和 `clever.bootstrap.admin.password` 等值。直接執行 JAR 時可在工作目錄使用 `application.properties`；`CLEVER_CONFIG_FILE` 可指定其他檔案。`CLEVER_JWT_SECRET` 等環境變數優先於檔案設定，其次使用內建預設值。含有密鑰的檔案應設定適當權限。原有 `conf/clever.env` 仍受支援。

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever 是採用 Java/GraalVM 資料平面及 JDBC 持久化控制平面的 MCP 閘道。本文介紹 JVM 與 AOT（Native Image）兩種完整部署套件；兩者共用目錄結構與管理腳本。

## 選擇發行套件

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.3.42-jvm-linux-amd64.tar.gz` | 需要相容的 Java 25 執行環境（建置驗證採用 GraalVM JDK 25），套件不包含 JDK。 |
| AOT | `clever-0.3.42-aot-linux-amd64.tar.gz` | 以 Linux amd64 原生執行檔運作，不需要 Java，但仍須具備相容的系統函式庫，並通過獨立的 Native Image 發行驗證。 |

JVM 套件包含 PostgreSQL 與供開發使用的 H2；使用 MySQL 時，需自行取得 Connector/J 並放入 `libs/`。Native 僅支援 PostgreSQL：未將 Connector/J 隨原生程式散布，因其獨立的再散布授權尚未確認；H2 也不在此 PostgreSQL-only 發行範圍內。這是發行選擇，並非 GraalVM 不支援。兩種安裝套件的 PostgreSQL、安全預設值及設定檔與環境變數優先順序一致；直接執行 Native 時需明確設定 PostgreSQL。

> 目前仍屬候選發行格式。JVM RC 通過不代表 Native GA，也不表示可以立即公開發行；正式發布之前必須補齊經專案核准的 LICENSE 與 NOTICE。

## 解壓縮與啟動

下載適合目標平台且已通過驗證的壓縮檔。若使用 Native 套件，請將指令中的 `jvm` 改成 `aot`。

```bash
VERSION=0.3.42
tar -xzf "clever-$VERSION-jvm-linux-amd64.tar.gz"
cd "clever-$VERSION-jvm-linux-amd64"
./bin/clever run
```

## 安全設定

複製範例設定檔，在部署環境中提供真正的密鑰。此檔案會以可信任的 POSIX Shell 程式碼載入，務必由管理員維護並限制權限；不得直接使用不可信來源的檔案。正式環境建議使用外部密鑰管理及 MySQL/PostgreSQL，預設 H2 檔案資料庫不適合作為叢集正式部署。

```bash
cp conf/clever.env.example conf/clever.env
chmod 600 conf/clever.env
# Edit conf/clever.env: protect real passwords, signing/encryption keys,
# and configure CLEVER_DB_URL/CLEVER_DB_USER/CLEVER_DB_PASSWORD.
# Typical production: CLEVER_AUTH_REQUIRED=true
```

### 可選的 Direct Proxy 多輪互動

根路徑 `/mcp` 的 Direct Proxy `input_required` **預設停用**。僅在使用持久化 JDBC、已設定 `CLEVER_ENCRYPTION_KEY`，且明確開啟 `CLEVER_DIRECT_PROXY_ENABLED=true` 與 `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true` 時啟用。非同步 Tasks 使用獨立開關。上游續傳狀態在資料庫中加密保存，客戶端只取得有效期限兩分鐘的一次性本機不透明權杖；每輪互動核發新權杖，並綁定原始 Tool 參數、身分、Gateway 版本與請求方法。領取權杖後若遇上游失敗或 OAuth 401，**不會自動重試**，請重新啟動 Tool 互動。上游未同時提供非空的 `requestState` 與 `inputRequests` 時將拒絕續傳。本功能不適用於 Virtual Server 或 AppBridge 路由。

## 管理主控台與登入

開啟服務 HTTP(S) 位址下的 `/console/`。前端僅提供**簡體中文和英文**介面；繁體中文支援限於文件。介面只儲存語言偏好，Bearer 憑證只留在頁面記憶體。以合法帳戶或受限範圍的 Bearer Token 操作，授權與團隊可見性由伺服器執行。

```text
https://your-clever-host.example/console/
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

## 使用者與團隊管理

在 `/console/` 的**使用者與團隊**頁面，**使用者**分頁透過 `GET /users` 取得清單，僅限平台管理員；建立使用者使用 `POST /users`，遵守伺服器的密碼政策。新使用者**不會自動取得平台管理員權限**。密碼不會儲存於瀏覽器，無論提交成功或失敗，表單密碼均會清除。

**團隊**分頁透過 `GET /teams` 顯示伺服器授權的可見團隊。建立團隊使用 `POST /teams`，必須具備 `teams.create` 權限；權限不足會得到 HTTP 403，介面不會繞過權限。點選**查看成員**以 `GET /teams/{id}/members` 讀取可見團隊的成員。只有伺服器傳回 `can_manage_members=true` 才顯示新增/移除功能，`POST /teams/{id}/members` 與 `DELETE /teams/{id}/members/{user}` 仍須通過指定團隊的 `teams.manage_members` 授權。此介面僅允許指派 `viewer`、`developer`，不得授予管理員角色。

新增團隊成員的 API 僅回傳本次請求影響的使用者紀錄。新增或移除成員時，若使用者 ID 與其他人的名稱或電子郵件衝突，優先使用精確且不變的使用者 ID，避免操作錯誤的帳號。團隊清單、詳細資料、成員及待加入外部成員的查詢都會驗證**目標團隊**的 `teams.read` 權限，僅有團隊成員身分或其他團隊的讀取權限仍不足以存取。

**OIDC 外部待加入成員：**在團隊成員畫面展開「Pending external OIDC members」，透過 `GET /teams/{id}/external-members` 查看規則；具備 `teams.manage_members` 權限後，使用 `POST /teams/{id}/external-members` 新增、`DELETE /teams/{id}/external-members/{pending}` 移除。每條規則綁定可信任的 HTTPS issuer，並且只能選擇區分大小寫的 `sub` 或由 IdP 確認 `email_verified=true` 的電子郵件之一。不得僅憑電子郵件自動連結既有本地使用者，介面僅允許 `viewer`、`developer` 角色。

**原子化團隊角色變更：**成員列表中的「修改角色」僅適用於一般 `viewer`、`developer`。`PUT /teams/{id}/members/{user}/role` 的 JSON 請求必須包含 `expected_role` 與 `role`。不同於舊版僅追加授權的 `POST /teams/{id}/members`，新接口會在同一資料庫交易內鎖定成員、核對舊角色、刪除舊的一般團隊角色並設定唯一新角色。並行導致舊角色不一致時回應 HTTP 409。不得透過此流程修改 `team_admin`、其他團隊或全域角色。撤銷的權限會在後續 Session/API Token 請求中重新評估；受影響的委託型 Token 可能需重新簽發。

**過期角色與授權撤銷：**角色更新回應 HTTP 409 時，主控台關閉過期編輯視窗，重新讀取團隊與成員後要求管理員再確認。收到 HTTP 403 時，立即停用目前團隊的成員修改入口；若已無法檢視團隊，則關閉對應視窗。**管理員移交與相容性：**`DELETE /teams/{id}/members/{user}` 現在禁止移除最後一名 `team_admin`，此時回傳 **HTTP 409**。這是公開 HTTP API 的安全性調整，原先依賴刪除唯一管理員的呼叫端必須先移交。`POST /teams/{id}/admin-transfer` 的 JSON 需要 `from_user_id` 和 `to_user_id`，接任者須是既有團隊成員。僅允許離任管理員使用互動式 Session 自行移交，或由互動式平台管理員代為移交；API Token 不可使用。交易鎖定團隊與兩筆成員資料，先授予接任者 `team_admin`，再撤銷原管理員角色，保留其他一般團隊角色；沒有時授予 `viewer`。過期、停用或已是管理員的接任者會使請求回傳 409 並回復交易。底層 Java `IdentityStore.removeTeamMember()` 為內部相容保留原語意，這項保護僅涵蓋 HTTP 安全刪除路徑。

**GA 安全變更——管理員權限授予：**一般 `POST /teams/{id}/members`、建立團隊時的初始成員清單及 `POST /teams/{id}/external-members` OIDC 待加入規則只允許 `viewer` 與 `developer`。明確傳入 `team_admin` 或舊別名 `owner` 均回應 **HTTP 403**，管理員 Session 或高權限 API Token 也不例外；批次請求在寫入前整批拒絕。建立新團隊的使用者仍依 `teams.create` 原有契約成為新團隊的初始管理員。對既有本機使用者授予管理員角色，必須由**互動式平台管理員**透過獨立稽核的 `POST /users/{id}/roles` 處理。API Token 不得授予 `platform_admin`、`team_admin`，也不得藉由 `is_admin=true` 或特權 `role_assignments` 建立管理員；一般使用者與一般團隊角色的自動化維持可用。**移轉：**過去已儲存的 OIDC 待加入 `team_admin` 規則，會在登入兌現、使用者建立及成員授權變更之前拒絕，已經對應的 OIDC 使用者亦然。具備 `teams.manage_members` 的管理員須刪除舊規則、以 `viewer`/`developer` 重新登記，然後由互動式平台管理員核准升權。系統不會靜默降權或自動授予管理員；Java 儲存層的內部種子 API 為相容性保留。

**已停用管理員保護：**受保護的 HTTP 成員刪除同時檢查 `team_admin` 授權數量，以及刪除時仍為**啟用狀態**的管理員帳號數。已停用的備援管理員不視為可接任者，刪除唯一可用管理員將回應 HTTP 409。若仍有啟用的管理員，則可清理已停用的備援管理員。若團隊僅剩已停用管理員，互動式平台管理員可透過原子移交，把管理員角色交給既有且啟用的團隊成員。此規則不是禁止直接 SQL 狀態變更或舊版 Java 內部刪除方法的資料庫全域不變條件。

### 身分與 API Token 安全

身分與 API Token 管理回應（包括驗證失敗）會設定 `Cache-Control: no-store`、`Pragma: no-cache`，避免快取敏感資料。由使用者委託簽發的 API Token 在**每次驗證**時，都會重新向 JDBC 確認帳戶啟用狀態、團隊成員資格與角色權限。移除成員、撤銷權限或停用帳戶後，舊 Token 即使 JWT 尚未過期也不得繼續使用已撤銷權限；維運上仍應明確撤銷並重新簽發。過去由 bootstrap 身分簽發的 Token 只在管理初始化憑證仍設定時有效。清單的 `is_active` 僅代表 Token 目錄的過期／撤銷狀態，不表示目前的授權仍有效。

### 互動式工作階段管理

主控台「我的會話」使用 `GET /auth/sessions` 查詢目前使用者的有效會話。API **僅接受互動式 Session JWT**，不接受 API Token 或初始化管理憑證。最多回傳 100 筆，時間欄位使用 Unix **秒**；`count` 僅代表此次回傳筆數，並非所有會話總數。透過 `DELETE /auth/sessions/{sessionId}` 撤銷自己的單一會話，或透過 `POST /auth/logout-all` 撤銷全部會話。撤銷目前會話或全部登出後，主控台立即清除記憶體中的 Bearer 憑證，不顯示或儲存原始 JWT 或完整 JTI。

**搜尋團隊：**`GET /teams?search_query=engineering` 僅搜尋呼叫者原本可讀取的團隊，依名稱或描述進行不區分大小寫的子字串比對（最多 500 字元）。未指定或空白搜尋詞時保留原有清單；重複參數、控制字元及超長內容會回應 HTTP 400。搜尋不會洩漏無權查看的團隊。尚未支援上游的 `slug`、游標或 `skip`/`limit` 分頁，因此僅為 ContextForge 團隊搜尋的**部分對齊**。


## 稽核日誌

登入 `/console/` 後，開啟**稽核日誌**分頁。此介面僅供讀取，伺服器必須授予 `audit.read` 權限；已登入但未取得權限的使用者會收到 HTTP 403。可依使用者 ID、操作類型及成功或失敗篩選。每頁 20 筆記錄時使用 `/audit?limit=21&offset=0`；API 的 `count` 是**本次回傳的數量**，不是總筆數。切換或清除憑證時會卸載列表並取消未完成的請求。完整稽核匯出需要額外的 `audit.export` 權限，本唯讀頁面不提供匯出。

**JVM RC 異常終止恢復驗收：**GA 候選以既有 MySQL 資料啟動同一 JVM 發行套件，驗證 Gateway/Tool 持久化狀態與匿名管理 API 的 HTTP 401，再以 `SIGKILL` 強制終止已驗證的 JVM，使用相同套件重啟並再次檢查。僅在 JVM RC 以及雙套件 RC 的 Native 編譯之前執行，日常 CI 不執行；此證據不能取代跨版本 Schema 降級或回滾驗證。

**舊版核心遷移歷史相容驗收：**真實 PostgreSQL/MySQL 與 H2 測試會檢查舊式 `clever_schema_version`（版本 1–8）是否能安全橋接至模組化歷史紀錄，同時保留 Gateway/Resource 資料。此測試使用的是目前的實體 Schema，**不代表**已驗證舊版 Clever 執行檔與其原始 Schema 的跨版本升級；仍須以固定的歷史發行包及舊版資料庫備份另外驗證。

**資料庫降級防護：**啟動時先檢查目前 Clever 已載入的各個遷移模組以及舊版核心遷移紀錄。若資料庫包含此二進位無法識別的遷移版本，將在執行後續 DDL 之前拒絕啟動，避免舊版程式錯誤寫入新版 Schema。即使已載入模組的遷移版本全都可識別，只要資料庫仍保存某個模組的歷史紀錄，但目前發行套件**沒有載入該模組**，也會拒絕啟動。必須復原對應模組，或執行經驗證的資料與 Schema 退役程序，不得直接刪除歷史紀錄來繞過檢查。這**不代表**支援自動回滾或備份還原；實際回滾仍須依版本方案還原經驗證的資料庫備份。

**RC 階段的 MySQL 邏輯備份還原驗收：**JVM 異常終止復原後，對已有測試資料的 MySQL 資料庫進行邏輯備份，並還原至**另一個獨立的暫存 Schema**。再以完全相同的 JVM 候選啟動一次，重新檢查 Gateway/Tool 的持久化狀態與匿名管理 API 的 HTTP 401。可能包含敏感資訊的 SQL 備份只保留在 CI Runner 暫存目錄，不會上傳為發行資產。此驗收僅證明**同版本 MySQL 邏輯備份還原**，並非跨版本升級、資料庫回滾或 PostgreSQL 還原已通過。

**首次 GA 的升級範圍：**Clever 尚無已發布的歷史版本，首次 GA 不要求從未發布的 Draft 建置升級。未來宣稱跨版本升級支援時，須使用已發布的前一版本與具代表性的受支援來源資料庫 Schema。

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

## 相關技術文件

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge capability baseline](../../CONTEXTFORGE_V1_0_11_PARITY.md)
