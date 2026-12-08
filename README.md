# 文件閱讀器

Android 閱讀器：PDF、CHM、EPUB、TXT、Markdown，支援全文搜尋。主要在 Samsung Galaxy S26 Ultra（Android 16）上使用為目標。

- 開啟 PDF（需 Android 15 以上）、CHM、EPUB、TXT、Markdown
- 全文搜尋、目錄、上下章、字級調整、記住閱讀位置
- 不申請網路權限

第三方元件與授權見 `app/src/main/assets/licenses/sources.txt`。

## 建置

需要 JDK 17 與 Android SDK，在 `local.properties` 設定 `sdk.dir`。Windows 可直接雙擊 `開啟.cmd`（建置、產生 APK，有接手機就安裝），或執行 `gradlew assembleDebug`。
