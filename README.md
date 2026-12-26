# My Player

Android 影片與照片播放器（Android 11 以上），可把檔案備份到自己的 Google 雲端硬碟並直接播放。Kotlin + Jetpack Compose + Media3。

[下載最新 APK](https://github.com/jimmy0933/my-player/releases/latest) · [隱私權政策](https://jimmy0933.github.io/my-player/privacy.html)

## 功能

- **瀏覽**：雲端、全部、影片、照片、資料夾；搜尋、排序、日期分組、縮圖或清單。
- **播放**：左右滑快轉、上下滑切換、雙擊兩側跳 10 秒、雙指縮放；記住播放位置。
- **整理**：長按多選後複製、移動、刪除、收藏；找出重複影片；為不能快轉的 MP4 建立修復副本。
- **Google 雲端**：多帳號備份、中斷後續傳、邊看邊存、下載回手機；可限定只用 Wi-Fi。只使用 `drive.file` 權限，看不到雲端硬碟裡的其他檔案。
- **設定**：可匯出、匯入，或由主帳號自動保存在 Google 雲端；除錯紀錄以代號代替檔名。

刪除與移動由 Android 確認。不使用雲端功能時，影片與照片不會離開手機。

## 建置

需要 JDK 17、Android SDK 36、Gradle 8.13。

```bash
gradle :app:testDebugUnitTest :app:assembleDebug
```

## 發佈

1. 改 `app/build.gradle.kts` 的 `versionCode`、`versionName`，並重寫 `RELEASE_NOTES.md`（只寫這一版）。
2. 推送到 `main`：GitHub Actions 會測試、簽章並發佈 Release。舊版會保留，方便退回。

簽章用的 Secrets：`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`。缺少時只會產生 debug 簽章的預覽版，不能覆蓋安裝正式版。

推送到 `claude/**` 或 `main` 時，`Device test` 會在模擬器上實際操作正式版 APK。
