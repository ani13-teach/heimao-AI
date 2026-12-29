# 黑貓 AI

基於 [RikkaHub](https://github.com/rikkahub/rikkahub) 的 Android AI 聊天客戶端，增加可攜式工作區、本機 Python、歷史檢索和提示詞快取診斷。本分支獨立維護，沿用上游 [AGPL-3.0](LICENSE)，來源與差異見 [UPSTREAM.md](UPSTREAM.md)。

[简体中文](README.md) · [English](README_EN.md) · **繁體中文**

## 下載與使用

從[本倉庫 Releases](https://github.com/ani13-teach/heimao-AI/releases)選擇安裝包，`nightly` 為開發預發佈版。需求為 Android 8.0 以上，支援 arm64-v8a、x86_64。

1. 安裝 APK，在供應商設定中填寫自己的接口網址與 API Key。
2. 新增模型並分配給助手，先確認普通聊天可用。
3. 按需啟用記憶、搜尋、MCP 和工作區工具；工具呼叫需要模型支援。

正式套件名稱保留為 `me.rerere.rikkahub`。與 RikkaHub 或其他分支的簽章不同，升級前先備份並核對簽章，不要直接解除安裝既有應用程式。

## 功能

- OpenAI、Google、Anthropic 類型供應商，自訂模型、請求標頭和內容。
- 串流輸出、訊息分支、多模態附件，以及 Markdown、公式、表格、Mermaid 顯示。
- 獨立助手、提示詞範本、Mode Injection、MCP 和網路搜尋。
- 聊天繪圖，可在「助手設定 → 本地工具 → 聊天繪圖」中按助手開關，預設開啟；關閉後，後續聊天請求移除繪圖工具與說明，獨立生圖頁繼續可用。
- 長期記憶、永久對話編號、歷史檢索和多對話摘要。
- 上下文自動壓縮與原文回查，保留聊天原件。
- 內建有限命令、本機 Python、工作區檔案及獨立 HOME，無需安裝 Linux。檔案頁可依名稱搜尋目前目錄及所有子目錄，並顯示符合項目的所在路徑。
- 原生 Code Mode：以 JavaScript 呼叫目前助手的 MCP、搜尋和工作區工具，在本機篩選、統計後只將腳本輸出交給模型；預設只提供工具用途，完整參數與範例按需查詢；列目錄、讀取檔案與能力查詢保留簡短參數定義；執行詳情隨聊天儲存。
- 提示詞快取設定、用量記錄、工作區完整備份恢復。
- 本機 Token 用量統計：依供應商、模型和日期篩選，突出顯示快取命中率與累計 Token；供應商依所選日期範圍的用量降序排列，支援搜尋選擇。明細可展開查看輸入／輸出／快取 Token 與平均首字回應時間，收合時仍顯示命中率。從啟用功能後累計，刪除聊天或清理記錄不影響統計，不隨備份遷移；首字時間僅統計串流請求。
- 錯誤、快取和思考記錄可獨立勾選並匯出；只勾選錯誤記錄，也會保留 Code Mode 解析 MCP 回傳失敗時的脫敏回應診斷，包含有大小限制的片段及截斷標記。

目前預設執行環境不提供完整 Bash 或 apt。舊版 Web 多端存取、ASR／TTS、Lorebook 和角色卡匯入已移除。

## 建置

需要 JDK 21、Android SDK 37、NDK 28.2.13676358、CMake 3.22.1 和 Python 3.13。Gradle 使用倉庫自帶 Wrapper；Python 透過 Chaquopy 接入。

~~~sh
git clone --recurse-submodules https://github.com/ani13-teach/heimao-AI.git
cd heimao-AI
~~~

在忽略提交的 `local.properties` 填寫本機 SDK 路徑，完整 APK 建置還需自己的 `app/google-services.json`。

~~~sh
./gradlew :app:assembleDebug
~~~

PowerShell 使用 `.\gradlew.bat`。Debug 產物位於 `app/build/outputs/apk/debug/`，套件名稱帶 `.debug`。正式簽署、測試和相依細節見[開發與維護指南](docs/PROJECT_GUIDE.md)。

## 資料與權限

- 模型、搜尋和 MCP 請求會把相關內容傳送到所設定的服務。
- 新備份為明文 ZIP，包含聊天、設定和工作區，可能含 API Key 與同步憑證，應私密保存。
- 工作區檔案工具限於 `/workspace`；Python 與應用程式使用相同 UID，路徑映射沒有獨立系統帳號的隔離能力。
- 可攜式備份保存檔案與 HOME，不攜帶舊 Linux 環境。舊包匯入相容範圍見維護指南。

## 文件與回報

[文件目錄](docs/README.md) · [提示詞快取](docs/prompt-cache-optimization-plan.md) · [協作規範](AGENTS.md)

本分支問題請在本倉庫回報，附版本、裝置、重現步驟和去除敏感資訊的記錄。RikkaHub 官網、商店和社群負責上游官方版本。

## 授權

[GNU Affero General Public License v3.0](LICENSE)。保留 RikkaHub 作者與貢獻者的版權；分發修改版時提供對應原始碼，提供適用的網路服務時履行 AGPL 的原始碼提供要求。第三方元件遵循各自授權。
