<p align="center">
  <img src="docs/icon.png" width="128" alt="BooxNoter icon">
</p>

<h1 align="center">BooxNoter</h1>

<p align="center">給 BOOX 電子紙平板的原生手寫筆記 app：寫科學解說筆記，也錄製講解影片的素材。<br>
在 BOOX Go 10.3（Android 12）上開發與實測。</p>

---

## 功能

- **低延遲手寫**：使用 Onyx 筆 SDK，由韌體直接畫筆跡；鉛筆有壓感，有三種筆寬。
- **橡皮擦**：整筆擦、局部擦，以及在字上快速來回塗抹就能刪除。
- **套索**：圈選後可以移動、縮放、旋轉、複製、剪下、刪除，也能貼到別頁。
- **章節**：在頁面頂端的標題帶寫字，那一頁就自動成為新章節。手寫標題可以在裝置上辨識成文字（繁體中文，離線可用）。
- **頁面總覽**：縮圖依章節分組，可以排序、刪除、搬到別的筆記本。
- **整理**：多層資料夾和標籤。
- **錄影素材**：橫式 16:9 錄影頁，下方有提詞區；可以暫停（切點）、加標記，在裝置上重播。錄下筆跡事件和聲音，不錄螢幕，影片在雲端產生。
- **匯出 PDF**：向量筆跡、檔案小，章節會變成書籤。
- **Google Drive**：單向上傳到**使用者自己的** Drive，只在 Wi-Fi 下傳，只傳有變動的檔案。

## 安裝

需要一台裝了 [Android platform-tools](https://developer.android.com/tools/releases/platform-tools)（`adb`）的電腦，以及一條 USB 線。

1. **在 BOOX 上打開 USB 偵錯**：設定 → 關於 → 連點「版本號」7 次，開啟開發者選項 → 開發者選項 →「USB 偵錯」。
2. 用 USB 線接上電腦。BOOX 問「允許 USB 偵錯嗎？」時，按允許。
3. 下載最新版並安裝：
   ```bash
   curl -L -o boox-noter.apk https://github.com/JingJerYen/boox-noter/releases/latest/download/boox-noter.apk
   ```
   ```bash
   adb install -r boox-noter.apk
   ```
4. 在 BOOX 上打開 BooxNoter，允許「**所有檔案存取權**」。

**更新**：重新執行第 3 步就好。`-r` 會保留 app 的設定；筆記本來就存在共用空間，不受影響。

所有版本都在 [Releases](https://github.com/JingJerYen/boox-noter/releases)。

## 資料存放在哪裡

```
文件/BooxNoter/
  library.sqlite           資料夾、標籤、筆記本清單
  notebooks/<id>.bnote     一本筆記本一個 SQLite 檔
  recordings/rec_*/        錄影素材（manifest.json、snapshot.sqlite、events.bin、audio_*.ogg）
  exports/                 匯出的 PDF
  logs/                    當機日誌
```

解除安裝 app，這些檔案也**不會**被刪除。`.bnote` 是標準 SQLite 檔，任何 SQLite 工具都能讀。

## 錄影素材的雲端處理

[`tools/booxnoter_rec.py`](tools/booxnoter_rec.py) 讀取一份錄影素材（只用 Python 標準函式庫），也能把錄影畫成一張張 PNG，交給 ffmpeg 合成影片：

```bash
python3 tools/booxnoter_rec.py summary recordings/rec_xxx
```
```bash
python3 tools/booxnoter_rec.py frames recordings/rec_xxx out/ --fps 15
```

## 開發

| 目錄 | 內容 |
|---|---|
| `core/` | 純 Kotlin（JVM）：筆畫模型與編碼、橡皮擦、塗抹刪除、套索、章節、錄影事件格式與重播、PDF 匯出。 |
| `app/` | Android app：書庫、編輯器、Onyx 筆、錄影、Drive 上傳。不用 AndroidX UI、不用 Compose。 |
| `tools/` | 錄影素材的 Python 讀取程式，以及它和 app 重播結果的比對測試。 |

```bash
./gradlew :core:test :app:testDebugUnitTest
```
```bash
./gradlew :app:assembleDebug
```

需要 JDK 17 以上和 Android SDK（platform 35）。規格與設計決定寫在 [SPEC.md](SPEC.md)。

每次 push，GitHub Actions 都會跑全部測試、編譯 release APK，並發布 Release。發布需要 repo 設定以下 Secrets：`SIGNING_KEYSTORE_B64`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。

**簽章金鑰務必備份。** 換了金鑰，`adb install -r` 就不能直接更新，只能先解除安裝再裝。

## 隱私與授權

- 隱私權政策：[PRIVACY.md](PRIVACY.md)。app 沒有廣告、分析或追蹤，資料只存在你的裝置和你自己的 Drive。
- 授權：GPLv3。Onyx raw drawing 的開關時序參考並移植自 [ethran/notable](https://github.com/ethran/notable)。
