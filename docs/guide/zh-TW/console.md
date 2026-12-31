# Clever 主控台圖解

登入 `/console/` 後，「快速入门」會依目前憑證可讀取的頁面顯示入口。離開引導後，同一瀏覽器下次會開啟「MCP 服务」，可隨時從側欄返回。

以下使用簡體中文介面與虛構資料，亦可切換至英文。操作時請改用實際位址，伺服器會逐次檢查權限。[部署指南](README.md)

![快速入門](../images/start.png)

<a id="models"></a>

## 設定模型路由

1. 開啟「LLM 网关」。平台管理員可在「平台目录 → 供应商」選擇介接器，輸入基底位址及供應商金鑰。設定團隊時請先在「团队访问」選擇團隊。若無自建供應商，可使用平台授權的模型。

![平台供應商](../images/llm.png)

2. 在「模型别名」將 `support-chat` 對應至主要供應商的 `atlas-chat`，用戶端使用別名。

![團隊模型別名](../images/llm-models.png)

3. 在 `support-chat` 的「路由策略」選擇「顺序故障切换」，新增備援供應商的 `atlas-chat-dr`，允許切換一次並勾選 429。主要供應商限流且請求允許重試時即可切換。平台管理的別名須在平台目錄編輯。

![切換與重試條件](../images/llm-routing.png)

4. 團隊已啟用的 Responses 別名 `code-review` 可在「客户端接入」取得 Codex 指令。Anthropic 介接器的 Chat 別名可取得 Claude Code 指令。請先確認位址，到「调用方令牌」授權所需別名，安全保存只顯示一次的權杖。執行後依提示輸入權杖。

![Codex 用戶端設定](../images/llm-client.png)

![呼叫端權杖](../images/llm-callers.png)

<a id="budget"></a>

## 核對配額、預算與用量

在「配额」選取 `support-chat`，範例的每分鐘上限為 120 個請求和 60,000 個 Token。在「费用与预算」確認團隊、幣別、週期、時區和模型單價。每日預算 100 美元扣除預估費用 31.20 與保留額 0.80，剩餘 68.00 美元。

![模型限額](../images/llm-quotas.png)

![團隊費用與預算](../images/llm-budget.png)

以獲准使用 `support-chat` 的權杖執行 [Python 範例](README.md#llm-start)。在「用量」比較請求數與嘗試次數。將程式印出的第一次請求的 `x-clever-request-id` 貼到「路由解释」。圖中首次嘗試遭限流，第二次由 `provider-backup` 成功處理。

![請求與嘗試次數](../images/llm-usage.png)

![查詢選路過程](../images/llm-explain.png)

<a id="mcp"></a>

## 註冊上游 MCP 服務

1. 在 MCP Services 選擇註冊，輸入名稱和實際上游 MCP 端點。
2. 選擇 Streamable HTTP、模式和可見範圍。Catalog 會探索並儲存上游工具、資源和提示詞。Direct Proxy 直接代理上游能力。建立後無法切換模式。
3. 依上游需求設定認證及請求標頭並儲存。Catalog 服務可使用 Discover 更新能力，再確認探索結果。切勿將真實密鑰放入圖片或文件。

![已註冊的服務](../images/gateways.png)

![註冊 Example Weather](../images/gateway-register.png)

在 `Example Weather` 這一列按「发现」，在工具清單確認 `city_forecast`。如果找不到，請檢查端點、驗證及可見範圍。

![探索到的 city_forecast](../images/discovery.png)

## 建立 MCP 虛擬服務

1. 先註冊並探索上游服務，或準備本機工具。在 MCP Virtual Services 選擇建立。
2. 輸入名稱、描述與可見範圍並啟用。團隊範圍需填寫團隊 ID。
3. 選擇 MCP 服務或本機來源，選取要公開的工具等項目並儲存。有權限時也可選擇 A2A 智能體及 gRPC 服務。
4. 在清單確認啟用，使用具備所需權限及範圍的憑證連線至 `/servers/{id}/mcp`。後續可逐項管理關聯。清單只顯示目前使用者有權查看的關聯。

![虛擬服務清單](../images/servers.png)

![選擇城市天氣工具](../images/server-create.png)

以僅限 **Support Demo** 的憑證授予 `servers.use`、`tools.read` 及 `tools.execute`。向虛擬服務傳送 `tools/list`，確認只顯示 `city_forecast`，再用 `tools/call` 核對回應。

<a id="openapi"></a>

## 將 REST 操作轉為工具

在「工具、资源与提示词 → 工具」選取「导入 OpenAPI」。貼上 JSON，輸入基底網址並按「预览」。範例的 `GET /stock` 將建立 `lookupStock`。預覽不會儲存變更，請核對操作和警告後再匯入。將查詢操作關聯至虛擬服務並驗證回應。

![預覽庫存工具](../images/openapi-preview.png)

## 其他選單操作

### 概覽

查看執行個體的健康回應及 Prometheus 指標，另行確認資料庫就緒狀態。

![概覽](../images/overview.png)

### A2A 代理程式

呼叫前確認端點、協定版本與驗證方式。

![A2A 代理程式](../images/a2a.png)

### gRPC 服務

設定目標與 TLS，再探索可用的一元方法。

![gRPC 服務](../images/grpc.png)

### 工具

檢查輸入結構與來源。在此編輯本機項目，探索到的項目須在上游修改。

![工具](../images/catalog.png)

### 資源

共用前確認 Support Handbook 的 URI。

![資源](../images/catalog-resources.png)

### 提示詞

使用前檢查 `summarize_ticket` 的參數。

![提示詞](../images/catalog-prompts.png)

### MCP 目錄

依分類或提供者篩選，確認服務是否已註冊。

![MCP 目錄](../images/registry.png)

### API 權杖

透過互動式工作階段簽發限定範圍的權杖，安全保存僅顯示一次的值，撤銷閒置權杖。

![API 權杖](../images/tokens.png)

### 工作負載身分

先限制團隊與虛擬服務範圍，再簽發憑證。

![工作負載身分](../images/workloads.png)

### 根目錄

根目錄只保存在目前程序，重新啟動後會清除。

![根目錄](../images/roots.png)

### 外掛管理

調整團隊繫結前先確認全域開關、掛鉤與執行模式。

![外掛管理](../images/plugins.png)

### 匯入與匯出

保護匯出檔案，先預覽衝突策略再匯入，操作可能僅部分成功。

![匯入與匯出](../images/import-export.png)

### 變更密碼

變更本機密碼會撤銷現有工作階段，請重新登入。

![變更密碼](../images/password.png)

### 稽核記錄

依操作與結果篩選，核對使用者、資源與時間。

![稽核記錄](../images/audit.png)

### 團隊

指派角色前開啟目標團隊並確認成員。

![團隊](../images/identity.png)

### 使用者

平台管理員可在此檢查帳號狀態，僅具團隊權限無法讀取清單。

![使用者](../images/identity-users.png)

### 我的工作階段

以遮罩 ID 確認自己的工作階段，撤銷目前工作階段會登出。

![我的工作階段](../images/sessions.png)
