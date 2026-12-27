# Pillion AA — 專案技術架構、目前進度與下一階段討論簡報

> **用途說明**：本文件彙整目前 **Pillion AA** 的完整系統架構、已實測驗證的技術細節、核心程式碼清單，以及目前已拍板／待討論的產品設計決策。可直接將本 `.md` 貼給或上傳至網頁版 Gemini 進行 UI/UX 與功能規劃討論，定案後再帶回 IDE 直接執行改碼。

---

## 1. 專案定位與核心目標

- **目標設備**：
  - **機車車機**：**2026 Yamaha XMAX 300**（4.2 吋 TFT 儀表，`131.4 PPI`，實體可視區 `92.8 × 52.6 mm`，Garmin CCU 料號 `006-B3952-xx`，導航視窗原生解析度 **`480 × 234` px**，走藍牙 Classic RFCOMM / SPP `NaviLite` 協議，UUID `0x7220`）。
  - **測試手機**：**Samsung Galaxy S23 Ultra (`SM-S9180`, Android 16 / API 36)**。
- **產品形態**：
  - **單一整合式個人自用 App（All-in-One APK，不上架 Google Play）**。
  - **免外接硬體盒、免付費第三方車機 App、免授權 Android `MediaProjection` 螢幕錄製權限**。
  - **純離屏渲染（Off-screen Rendering）**：支援**手機按電源鍵鎖屏關螢幕放口袋／車廂**持續穩定輸出至機車儀表，不耗手機面板電力。
  - **使用情境哲學（台灣騎乘習慣）**：日常短途通勤熟路**完全不需自動連線**；僅在**出遊／跑山／長途導航**時由騎士手動一鍵啟動，下車停止後自動把背景服務收乾淨（狀態列不留常駐圖示）。

---

## 2. 已完成並於 S23 Ultra 實測通過的核心技術架構（完成度約 80%）

### 2.1 整體資料流管線（端對端零二次縮放）

```text
[Google Android Auto 本地伺服器 (127.0.0.1:5277)]
       │  (mTLS 1.2 + GAL 6.1 協議 / 720p @ 256 DPI / 安全區比例 Margin 裁切)
       ▼
[LocalAaClient] 硬體 MediaCodec("video/avc") + 獨立輸出 Drain Thread + 非同步 IO 寫入佇列
       │  (SurfaceTexture / GL_TEXTURE_EXTERNAL_OES)
       ▼
[OffscreenGlSurfaceRenderer] 離屏 EGL14 PbufferSurface (鎖定 160 DPI, 1dp = 1px)
       │  (單次 GPU Pass 直接繪入 DisplaySafeArea 可視矩形，嚴格禁止 createScaledBitmap 二次縮放)
       ├──► 手機端預覽 (~15 FPS)：支援「滿版 AA」裁切檢視、雙指縮放、全螢幕橫向大觸控板
       ▼
[AdaptiveJpegEncoder] 動靜分離 + 單幀 Byte Budget 預算控制 JPEG 編碼器
       │  (動態轉彎 Q=42 ≤10.2KB 保流暢 / 靜止看路名 Q=88 4:2:0 ≤12.5KB 消蚊噪)
       ▼
[MirrorEngine + NaviLite 協議] 藍牙 RFCOMM SPP (實車 YCCU) 或 TCP (電腦 receiver.py 模擬器)
       │  (實測藍牙 145 KB/s 頻寬限制下穩定 10 ~ 14+ FPS，ACK 延遲 ~75ms)
       ▼
[機車 TFT 儀表] 原生點對點 480×234 (XMAX/NMAX) 或 480×240 (MT-07/09/R7/R9)
```

### 2.2 六大關鍵技術特點與已解決的底層坑點

1. **純 Kotlin/Java 內嵌 Android Auto Loopback 引擎（`LocalAaClient` + `AaSslSession`）**
   - 直連手機內建 Android Auto `headunit_server`（`127.0.0.1:5277`），採用 Conscrypt mTLS 憑證握手與 GAL `6.1`（向下相容 `1.6` / `1.2`）。
   - **解除 170 DPI 限制**：直接以 `1280 × 720 @ 256 DPI`（可於設定 `140 ~ 320 DPI` 即時調整）向 AA 宣告，讓繁體中文路名卡、轉彎箭頭與媒體字體在 4.2 吋儀表上清晰可讀。
   - **宣告機車車型（`VEHICLE_TYPE_MOTORCYCLE = 3`）**：不註冊假車機麥克風，讓 Android Auto 語音助理直接使用手機本體／安全帽藍牙耳機麥克風收音。
   - **鐵律：嚴禁對 Port `5277` 發送空 TCP 探測連線**：實測證實 Google `headunit_server` 只要 `accept()` 到未送出 AAP 封包即斷開的空 Socket 就會永久卡死（`0 bytes` 回應）。目前已由 `LocalAaClient` 獨佔連線，結束時送出加密 `ByeByeRequest(USER_SELECTION)` 優雅斷線，並內建 `5 秒 PingRequest` 保活與獨立 `MediaCodec` 輸出執行緒（解決 Snapdragon 8 Gen 2 靜態畫面首幀卡住與 20 秒逾時問題）。
   - **非同步 IO 寫入佇列與 TLS 序號保護**：所有 UI 觸控、按鍵與即時設定皆透過 `Channel<OutboundProto>` 交由專屬 `Dispatchers.IO` 協程依序加密送出，根絕 `NetworkOnMainThreadException` 與 TLS AES-GCM MAC 序號錯位斷線。

2. **多車廠／多車型原生 1:1 點對點架構（零二次縮放）**
   - 內建 `MotorcycleFleetRegistry`，支援三種模式並保留未來擴充其他車廠（Honda / BMW / Kawasaki 等）：
     - **Yamaha 自動識別（Auto CCU）**：於 NaviLite `AUTH_REQUEST_SEC_DATA (svc 83)` 握手時自動解析車機料號——`006-B3952`（XMAX / NMAX 車系）自動切換原生 **`480 × 234`**；`006-B4160` / `006-B4920`（MT-07 / MT-09 / R7 / R9 / XSR900）自動切換原生 **`480 × 240`**。
     - 亦可手動強制鎖定 `480 × 234` 或 `480 × 240`。
   - 切換解析度時直接重建對應尺寸的 `EGL14 PbufferSurface` 並透過 GAL 6.1 `UpdateUiConfigRequest` 即時更新 AA 邊界，**整條管線零 `createScaledBitmap` 二次插值縮放**。

3. **原廠韌體疊層避讓安全區（`DisplaySafeArea`）**
   - Yamaha 儀表在導航模式下由底層韌體強制疊加左側 `+` / `-` 縮放圖示與上下狀態列。
   - 抽出獨立 `DisplaySafeArea`（`topInset`、`bottomInset`、`leftInset`、`rightInset`、`leftOverlayExclusionRect`，XMAX 預設避開左側 `x: 0..54 px`）。
   - GPU 渲染將整張原生畫布清為純黑後，僅在 `usableContentRect`（如 `426 × 234`）繪製依安全區長寬比裁切後的 AA 畫面——左側導覽列完全不被原廠 `+` / `-` 蓋住，且像素維持 1:1 正方形不變形。

4. **針對 131 PPI 與藍牙 SPP 頻寬的「動靜分離 + 容量預算」JPEG 編碼（`AdaptiveJpegEncoder`）**
   - 抽樣比對前後幀像素差異（Luma SAD）：
     - **動態捲動／轉彎時**：自動降為 `Q ≈ 42`（預算上限 `≤ 10.2 KB`），在藍牙 `~145 KB/s` 頻寬下維持 **11 ~ 15 FPS** 流暢度。
     - **畫面靜止／微動看路名時**：自動補發 **`Q = 88`** 高清精修幀（刻意定於 `88` 以保留 Android Skia `4:2:0` 色度抽樣與 100% Y 亮度銳利度，預算上限 `≤ 12.5 KB`，避免 `Q ≥ 90` 觸發 `4:4:4` 暴增至 46 KB 導致掉到 3 FPS），消除中文字邊緣蚊噪。

5. **無障礙全自動開關 AA 本地主機 ＋ 3.5 秒卡死自癒（`AaServerAccessibilityService`）**
   - 僅限定監聽 `com.google.android.projection.gearhead`，支援台灣繁體中文官方譯名 **`啟用資訊娛樂主機伺服器` / `中止資訊娛樂主機伺服器`**（相容港／簡／英文介面）與 `220ms` 主動輪詢：
     - 點擊啟動投影時：若 `5277` 未開啟，自動跳轉開啟後切回 Pillion AA。
     - 3.5 秒卡死自癒：若 `5277` 有連上但 3.5 秒內 `0 bytes` 無回應，自動觸發 `RESTART_SERVER`（先點中止、等 650ms、再點啟用）自動救活。
     - 點擊停止投影時：自動幫點「中止資訊娛樂主機伺服器」，清除系統狀態列常駐的 AA 通知。

6. **手機端互動操控、1:1 實車尺規校準頁與電腦實吋模擬器**
   - **手機端操控**：支援單指點擊／上下拖曳（已解決外層 ScrollView 搶手勢問題）、雙指捏合縮放、「滿版 AA / 全框 480」切換、實體快捷鍵（返回／首頁），以及一鍵 **「⛶ 全螢幕橫向操控」**（撐滿 S23U 橫向高度 + 右側不遮擋控制列，方便出門前輸入地址與選歌）。
   - **1:1 尺規校準頁（`CalibrationFrameRenderer`）**：四邊 `1px` 紅框 + 每 `4px` 刻度、左側 `0..100px` 青黃座標網格尺規、右側 `8×8` DCT 對齊 `1px/2px` 黑白棋盤格與 `12/14/16/20px` 繁中路名測試，實車拍一張照即可讀出精準遮擋像素。
   - **電腦模擬器（`receiver.py` + `start_xmax_sim.bat`）**：已針對 **27 吋 2K (2560×1440) @ Windows 125% 縮放** 去除系統雙線性模糊，提供真實 `9.28 × 5.26 cm` 物理尺寸檢視、原廠疊層模擬與藍牙 `145 KB/s` 限速模擬。

---

## 3. 核心程式碼檔案地圖

| 模組 / 檔案路徑 | 職責說明 |
|---|---|
| `composeApp/src/commonMain/kotlin/app/pillion/core/display/BikeDisplayModels.kt` | `DashViewportSpec` (`480×234` / `480×240`, `160 DPI`)、`DisplaySafeArea`、`JpegEncodingPolicy`、`MotorcycleFleetRegistry` 多車廠註冊表 |
| `composeApp/src/commonMain/kotlin/app/pillion/core/i18n/AppStrings.kt` | 繁體中文 (`zh-TW`) ／ 英文 (`en`) 雙語字典 |
| `composeApp/src/commonMain/kotlin/app/pillion/core/MirrorEngine.kt` | NaviLite 握手協調、車機指令回呼 (`onDashCommand`)、串流發送與 ACK 節流迴圈 |
| `composeApp/src/commonMain/kotlin/app/pillion/ui/App.kt` | 頂層狀態管理、設定持久化綁定與畫面路由 |
| `composeApp/src/commonMain/kotlin/app/pillion/ui/HomeScreen.kt` | 目前的 Dev 版首頁、即時觸控預覽框（支援雙指與滿版裁切）與全螢幕橫向操控介面 |
| `composeApp/src/commonMain/kotlin/app/pillion/ui/SettingsScreen.kt` | 車款選擇、安全區像素微調、AA DPI、無障礙自動化、JPEG 品質與電腦模擬器設定頁 |
| `androidApp/src/main/kotlin/app/pillion/MainActivity.kt` | 權限請求（僅藍牙與通知，無螢幕錄製）、全螢幕橫向切換與前景服務啟動 |
| `androidApp/src/main/kotlin/app/pillion/android/CaptureService.kt` | 前景服務生命週期、即時參數熱更新、觸控／按鍵轉發與 AA 自動啟停協調 |
| `androidApp/src/main/kotlin/app/pillion/android/RfcommByteChannel.kt` | 實車藍牙 Classic RFCOMM (`UUID 0x7220`) 連線通道 |
| `androidApp/src/main/kotlin/app/pillion/android/aa/LocalAaClient.kt` | Android Auto `127.0.0.1:5277` 協議客戶端、硬體 H.264 解碼、非同步觸控與按鍵輸出 |
| `androidApp/src/main/kotlin/app/pillion/android/aa/AaSslSession.kt` | Conscrypt mTLS 握手與 AAP 加密封包封裝（含寫入失敗序號保護） |
| `androidApp/src/main/kotlin/app/pillion/android/aa/OffscreenGlSurfaceRenderer.kt` | 離屏 `EGL14 PbufferSurface` 1:1 渲染器 |
| `androidApp/src/main/kotlin/app/pillion/android/aa/AdaptiveJpegEncoder.kt` | 動靜分離 ＋ Byte Budget 容量控制 JPEG 編碼器 |
| `androidApp/src/main/kotlin/app/pillion/android/aa/CalibrationFrameRenderer.kt` | 1:1 銳利度與原廠遮擋座標尺規校準頁繪製器 |
| `androidApp/src/main/kotlin/app/pillion/android/aa/AaServerAccessibilityService.kt` | 自動啟用／中止／自癒重啟 Android Auto 資訊娛樂主機伺服器之無障礙服務 |
| `receiver.py` / `start_xmax_sim.bat` | 2026 Yamaha XMAX 300 4.2" TFT 電腦端 1:1 真實物理尺寸模擬器 |

---

## 4. 已確認的產品決策與待討論清單（供 Gemini 網頁版接續討論）

### 4.1 已確認但尚未改碼的變更（下一輪直接執行）

1. **移除「把手 `+` / `-` 縮放地圖」功能，改規劃為「媒體切歌控制」**
   - **現況**：目前 `CaptureService.kt` 收到車機 `NaviLite` 的 `svc 51`（把手 `+`）與 `svc 52`（把手 `-`）時，會觸發 `LocalAaClient.triggerMapZoom()` 在地圖上模擬雙指縮放，另外 UI 快捷列也有 `放大 +` / `縮小 -` 按鈕。
   - **決策**：地圖放大縮小在騎乘與實際操作上不好用，**確定拿掉地圖縮放邏輯**。
   - **下一步設計**：保留 `onDashCommand` 接收車機把手指令的管線，改對接**「切歌（上一首 `KEYCODE_MEDIA_PREVIOUS` / 下一首 `KEYCODE_MEDIA_NEXT`）」**（可同時支援透過 AAP `CHAN_INP` 送給 AA 或透過 Android 系統 `AudioManager.dispatchMediaKeyEvent` 控制背景音樂 App），待實車連線擷取實際按鍵封包後即可直接驗證對應關係。

2. **不實作「藍牙連上自動啟動投影」**
   - **決策**：符合台灣騎士使用情境——日常短途通勤熟路完全不想連線，只有**出遊／長途導航**時才手動打開 App 點擊啟動。維持**純手動啟動**，不背景常駐監聽藍牙自動彈出。

3. **列入未來擴充 Backlog（Future Enhancements，暫不急做）**
   - **藍牙車機裝置選擇器／UUID `0x7220` 容錯匹配**：目前 `RfcommByteChannel.kt` 依裝置名稱包含 `YCCU` 或 `CCU` 過濾已配對裝置；未來可加入「手動指定已配對藍牙裝置」或依 SPP UUID 識別，避免使用者在系統藍牙把車機改名後找不到。
   - **更多車型與他廠協議擴充**：架構已預留 `MotorcycleFleetRegistry` 與 `BikeVendor`，未來有實車數據時可直接新增設定檔。

---

### 4.2 建議在網頁版 Gemini 重點討論的議題

你可以直接請網頁版 Gemini 針對以下三個方向幫你發想並產出具體規格（定案後貼回來即可直接寫碼）：

1. **正式版使用者介面（Production UI/UX）排版設計**
   - 目前 `HomeScreen.kt` 是偏工程直觀的 **Dev 監控排版**（上方車款標籤、模式切換、中間小預覽框＋快捷鍵、下方 FPS 數據與啟動鈕）。
   - 出遊情境下，正式版首頁怎麼排最順手？（例如：啟動前簡潔大按鈕＋狀態檢查燈號；啟動後首頁是否直接以更舒服的比例呈現操控區／常用快捷鍵「上一首／播放暫停／下一首／返回／首頁／全螢幕觸控／鎖屏提示」，把工程用的校準頁與細部參數收進設定或開發者分頁？）
2. **實車把手按鍵對應與切歌機制細節**
   - 當 XMAX 儀表處於「導航頁」時，左把手按鍵送出 `svc 51 (+)` / `svc 52 (-)`（以及 `docs/PROTOCOL.md` 中列出的 `svc 48~56` 如停止路線、跳過航點等）：
     - `svc 51` / `svc 52` 哪一個設為「下一首」、哪一個設為「上一首」最符合左把手上下撥桿直覺？（例如：上撥 `+` = 下一首或上一首？是否要在設定提供「上下鍵切歌方向反轉」開關？）
     - 是否需要在實車測試時加一個「車機按鍵封包即時顯示 Toast / Log 偵測器」，方便一按把手就知道車機送了哪個 `serviceType`？
3. **出遊熄火休息時的行為細節**
   - 雖然「上車不自動啟動」，但當你已經手動啟動投影出遊、中途停超商**轉鑰匙熄火（藍牙斷線）**時：希望 App「在背景保持待命，發動後自動接回畫面」，還是「斷線超過 N 分鐘自動停止投影並關閉 AA 本地伺服器省電」？
