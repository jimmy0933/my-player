# My Player

Android 影片與照片播放器，可備份到多個 Google 雲端帳號。各版本的更新內容請看 [Release](https://github.com/jimmy0933/my-player/releases/latest)。

## 功能

- **本機相簿**：收藏的資料夾、影片、照片、資料夾；搜尋、排序、日期分組、收藏、多選、複製／移動／刪除、檔案細節、重複影片檢查
- **播放**：左右滑快轉、上下滑換影片、雙指縮放、接續播放、進度條外觀設定、修復不能快轉的 MP4
- **Google 雲端備份**：多個帳號合併使用，依順序存放，每個帳號保留 1 GB；上傳與下載可續傳並核對內容
- **雲端瀏覽**：直接播放備份，可建立、改名、移動、複製、刪除資料夾，或下載回手機
- **只用 Wi-Fi**：可限制備份與下載只在 Wi-Fi 進行（播放不受限）
- **主雲端帳號**：只存 App 設定（備份帳號清單、收藏、播放器設定）與觀看紀錄，不放影片照片

## 重裝或換手機

1. 平常先在「設定 → 主雲端帳號」選好主帳號，確認顯示「自動儲存中」。
2. 新手機先登入所有 Google 帳號。
3. 在「雲端」分頁按「匯入主帳號」，備份帳號與設定會自動帶回並逐一連結。

也可以用「設定 → 匯出設定」在手機的 `Documents/MyPlayer` 留一份。

## 隱私

App 使用 Google 的 `drive.file` 權限，只看得到自己上傳的檔案。設定檔含帳號 email，不含密碼或登入權杖。

## 建置

```bash
gradle :app:testDebugUnitTest
gradle :app:assembleDebug
```

Android SDK 36、JDK 17、Gradle 8.13，Kotlin + Jetpack Compose，Android 11（API 30）以上。

## GitHub Actions 自動簽章及僅最新 Release

每次推送 `main` 會執行單元測試、編譯、簽章、驗證 APK、更新 [最新 Release](https://github.com/jimmy0933/my-player/releases/latest)，並刪除舊 Release。

**請在此新儲存庫設定以下 GitHub Actions Secrets**，與舊 APK 使用同一個簽章金鑰，才有機會在手機上直接更新：

- `KEYSTORE_BASE64`：JKS／PKCS12 憑證檔的 base64
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

若沒有設定，Workflow 可產生有明確標示的 **debug-signed** APK 供先行測試，但它不能用來覆蓋不同憑證簽章的舊版 App，且不同 CI 執行的預設 debug 金鑰也不保證相同。
