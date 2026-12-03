# boox-noter

給 BOOX Go 10.3 用的原生手寫筆記 app，主要用來寫科學解說筆記、錄製講解影片的素材。

- 規格與架構：[SPEC.md](SPEC.md)
- 授權：GPLv3（raw drawing 時序等部分參考或移植自 [ethran/notable](https://github.com/ethran/notable)）

## 結構

| 模組 | 內容 |
|---|---|
| `core/` | 純 Kotlin（JVM）：筆畫模型、編碼、橡皮擦、塗抹刪除、套索、復原。單元測試幾秒就跑完。 |
| `app/` | Android app：書庫、編輯器、工具列、SQLite 儲存。不用 AndroidX、不用 Compose。 |

## 建置

```bash
./gradlew :core:test :app:testDebugUnitTest   # 單元測試 + 把工具列和筆跡畫成 PNG（app/build/snapshots）
./gradlew :app:assembleDebug                  # app/build/outputs/apk/debug/app-debug.apk
```

需要 JDK 17 以上和 Android SDK（platform 35）。

## 發布（Obtainium）

每次 push，GitHub Actions 都會跑測試並編譯 release APK。
設定好以下 Secrets 之後，才會同時發布 GitHub Release，讓 Obtainium 自動更新：

`SIGNING_KEYSTORE_B64`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`

**簽章金鑰請務必備份。** 金鑰遺失的話，只能先解除安裝再重裝。筆記存在「文件/BooxNoter」，解除安裝不會消失。
