# Pillion AA 程式碼導讀大綱 (`v0.4.0-xmax`)

這份文件幫你快速掌握整個專案的目錄分工、資料流向、每個核心檔案在做什麼，以及後續自己看碼或改碼時最重要的「架構紅線」。

---

## 1. 一張圖看懂整體運作流程

整個 App 是一套 **All-in-One 單一 APK**，不依賴螢幕錄影（無 `MediaProjection` 彈窗、手機可鎖屏放口袋），直接把手機內建的 Android Auto 畫面以 **1:1 原生點對點（`480×234`）** 送進 Yamaha XMAX 300 儀表：

```text
[Android Auto 內建主機伺服器 (127.0.0.1:5277)]
       │  (mTLS 加密連線 + H.264 視訊流 + 觸控輸入回傳)
       ▼
  LocalAaClient.kt ──(硬體 MediaCodec 解碼)──► SurfaceTexture (OES 紋理)
                                                     │
                                                     ▼
                                       OffscreenGlSurfaceRenderer.kt
                                  (離屏 EGL14 Pbuffer GPU 1:1 點對點合成)
                                  (扣除左側 SafeArea 36~64px，零二次縮放)
                                                     │
                         ┌───────────────────────────┴───────────────────────────┐
                         ▼ (乾淨的 480×234 Bitmap)                                ▼ (UI 預覽複本)
               AdaptiveJpegEncoder.kt                                      HomeScreen.kt
        (動靜分離 JPEG 壓縮：靜止 Q=88 / 動態自動降質)            (疊加純 UI 模擬 38px 頂欄 + 左側 +/- 遮罩)
                         │
                         ▼ (JPEG ByteArray)
                  MirrorEngine.kt  ◄───(Stop-and-Wait 逐幀 ACK 迴圈 + 斷線偵測)
                         │
          ┌──────────────┴──────────────┐
          ▼ (實車模式)                   ▼ (測試模式)
  RfcommByteChannel.kt           TcpByteChannel.kt
  (藍牙 SPP UUID 0x7220)         (Wi-Fi / ADB 28220)
          │                             │
          ▼                             ▼
 [Yamaha XMAX 300 儀表]           [receiver.py 模擬器]
  (回傳 IMAGE_ACK 與把手 svc 51/52)
```

---

## 2. 專案目錄三大區塊

專案採用 Kotlin Multiplatform 架構，但我們的核心功能集中在以下三個區塊：

| 目錄 / 檔案 | 角色定位 | 一句話說明 |
| :--- | :--- | :--- |
| `composeApp/src/commonMain/...` | **共用邏輯 ＆ UI 層** | NaviLite 通訊協定封裝、串流狀態機 `MirrorEngine`、車型與安全區資料結構、多語系字串、所有 Compose 畫面（首頁與設定頁）。 |
| `androidApp/src/main/...` | **Android 原生核心層** | 真正負責連 `5277` 解碼 AA、OpenGL 離屏渲染、動靜分離 JPEG 壓縮、藍牙 RFCOMM / TCP 通道、前景服務、把手切歌、無障礙自動開關 AA 伺服器。 |
| `receiver.py` | **PC 端實車模擬器** | 在電腦上完整模擬 2026 XMAX 300 儀表（`006-B3952-03`）握手、藍牙頻寬限制（`~145 KB/s`）、27" 2K 螢幕 1:1 實體尺寸顯示、把手按鍵與模擬熄火。 |

> **小提醒**：專案裡若看到 `sdl/`、`SdlService.kt`、`DashServer`、`MediaProjectionScreenSource.kt` 或 `iosApp/`，那些是原作者舊版（螢幕鏡像／USB SDL 模式）留下的相容程式碼，**目前 Pillion AA 主流程完全不會跑它們**，閱讀時可以直接跳過！

---

## 3. 核心程式碼逐檔導覽（按功能分組）

### A. 系統總控與前景服務（生命週期、切歌、回首頁）
位在 `androidApp/src/main/kotlin/app/pillion/`：

1. **`MainActivity.kt`**
   - **做什麼**：App 入口 Activity（`singleTop` 模式）。負責請求藍牙與通知權限、將 Compose UI 綁定到 `CaptureService` 的即時狀態流（預覽圖、FPS、按鍵 Log）、轉發手機預覽區的多點觸控事件給 AA，以及接收 `ACTION_RETURN_HOME` 自動退回首頁。
2. **`android/CaptureService.kt`** ⭐ *(核心樞紐)*
   - **做什麼**：常駐前景服務（Foreground Service），把「畫面來源 `AaDashScreenSource`」與「傳輸引擎 `MirrorEngine`」接在一起。
   - **重點函式**：
     - `startAaDirectSession()`：初始化車型解析度、安全區、藍牙或模擬器通道，啟動串流。
     - `handleInboundDashCommand(svc, payload)`：攔截車機傳來的封包，將左把手 `svc 51` / `svc 52` 轉為 `dispatchSystemMediaKey()`（呼叫 `AudioManager.dispatchMediaKeyEvent` 切換上下首歌），並寫入 40 筆即時封包診斷紀錄 `dashCommandLogs`。
     - `stopSessionAndReturnHome(reason)`：當 AA 主機關閉或實車熄火斷線時，統一停止服務並導回 App 首頁。
     - `onDestroy()`：釋放 WakeLock、停止渲染與編碼執行緒、清空殘留預覽畫面，並視設定觸發無障礙自動關閉 AA 伺服器。
3. **`android/aa/AaServerAccessibilityService.kt`**
   - **做什麼**：Android 無障礙自動化服務。當偵測到 `127.0.0.1:5277` 沒開或卡死時，自動跳轉 Android Auto 開發者設定點擊右上角選單的「啟用／中止資訊娛樂主機伺服器」（支援繁體中文與英文介面），點完自動切回 Pillion AA。

---

### B. Android Auto 本機通訊與硬體解碼
位在 `androidApp/src/main/kotlin/app/pillion/android/aa/`：

1. **`LocalAaClient.kt`** ⭐ *(AA 通訊核心)*
   - **做什麼**：純 Kotlin 實作的 Android Auto Projection (AAP / GAL 6.1) 客戶端，直接連線本機 `127.0.0.1:5277`。
   - **重點機制**：
     - 偽裝成機車儀表（`VEHICLE_TYPE_MOTORCYCLE`），向 AA 宣告 `1280×720 @ 256 DPI` 並透過 `computeAspectMatchedMargins()` 算出對齊安全區後的精準長寬比邊距（Margin），讓 AA 原生排版自動適應扣除左側按鍵後的寬扁比例，不變形。
     - `ensureDecoderStarted()` / `feedDecoder()`：把收到的 H.264 視訊流交給手機硬體 `MediaCodec("video/avc")` 解碼，並用獨立輸出執行緒（`pillion-aa-codec-out`）直接渲染到 OpenGL 的 `Surface`。
     - `sendSafeAreaTouch()`：把使用者在預覽窗點擊／滑動／雙指縮放的座標換算回 AA 畫布座標，丟進 `activeOutboundQueue`（由 `Dispatchers.IO` 專職寫入 Socket）。
     - 偵測伺服器關閉（`MESSAGE_BYEBYE_REQUEST` 或 `0xFFFFFFFF`）時觸發 `onServerClosed` 自動回首頁。
2. **`AaSslSession.kt`**
   - **做什麼**：負責 AAP Channel 0 的 Conscrypt mTLS 雙向憑證加密握手，以及每個 AAP 封包的 TLS `wrap`（加密）與 `unwrap`（解密）。

---

### C. 1:1 點對點離屏渲染 ＆ 動靜分離 JPEG 編碼
位在 `androidApp/src/main/kotlin/app/pillion/android/aa/`：

1. **`AaDashScreenSource.kt`**
   - **做什麼**：實作 `ScreenSource` 介面，管理「Android Auto 模式」與「1:1 尺規校準模式」的即時切換，也是連接 OpenGL 渲染器與 JPEG 編碼器的橋樑。
2. **`OffscreenGlSurfaceRenderer.kt`** ⭐ *(畫質銳利關鍵)*
   - **做什麼**：建立獨立的 `EGL14 PbufferSurface`（精確鎖定 `480×234` 或 `480×240`），用 OpenGL Shader 直接把 AA 解碼出來的 OES 紋理貼到右側可用安全區（`x = safeLeftPx .. 480`），左側遮擋區填純黑（省 JPEG 體積且不干擾原廠 `+`/`-` 圖示），再用 `glReadPixels` 讀出 1:1 `Bitmap`。全程 **零 `createScaledBitmap` 二次縮放**。
3. **`AdaptiveJpegEncoder.kt`** ⭐ *(藍牙流暢度關鍵)*
   - **做什麼**：針對藍牙 SPP 僅 `~145 KB/s` 頻寬設計的「動靜分離 ＋ 檔案大小預算控制」JPEG 編碼器：
     - 抽樣比對前後幀像素差異（MAD）：畫面靜止時拉高到 **`Q = 88`**（且控制在 `<= 12.5 KB`），徹底消除繁體中文路名邊緣的蚊噪；地圖快速移動時自動降到 `Q ≈ 42~52`（控制在 `<= 10.2 KB`），維持 10~15 FPS 不卡頓。
4. **`CalibrationFrameRenderer.kt`**
   - **做什麼**：用原生 `Canvas`（固定 `densityDpi = 160`，即 `1dp = 1px`）繪製 1:1 像素校準頁（外圍 1px 紅框、4px 邊界刻度、左側青黃色座標尺規、右側 1px/2px 棋盤格與 12~20px 繁中路名字級測試）。

---

### D. NaviLite 車機通訊協定與串流引擎
位在 `composeApp/src/commonMain/kotlin/app/pillion/` 與 `androidApp/.../android/`：

1. **`protocol/NaviLiteCodec.kt` ＆ `protocol/Crc32Mpeg2.kt`**
   - **做什麼**：Yamaha / Garmin `NaviLite` 底層封包編解碼器（`NAVI` 魔術字元、12 bytes 檔頭、CRC-32/MPEG-2 校驗碼）。詳見 `docs/PROTOCOL.md`。
2. **`core/Handshake.kt`**
   - **做什麼**：與 Yamaha CCU 儀表進行連線認證握手（接收 `ESN_UPDATE` ➔ 送出 `AUTH_REQUEST` ➔ 接收 `SEC_DATA` 並用 `XOR 0x0A` 解出車機料號如 `006-B3952-03` 與 4-byte Nonce ➔ 回傳認證並根據料號自動判定目標螢幕是 `480×234` 或 `480×240`）。
3. **`core/MirrorEngine.kt`** ⭐ *(串流與斷線控制核心)*
   - **做什麼**：管理「連線 ➔ 握手 ➔ Stop-and-Wait 影像推送迴圈」。
   - **重點邏輯**：
     - **Stop-and-Wait**：每送出一張 `ServiceType.IMAGE`（附帶 16-bit 序號），必須等車機回傳對應序號的 `IMAGE_ACK` 才送下一張最新畫面，保證藍牙緩衝區永遠零延遲堆積。
     - **獨立讀取協程**：背景即時讀取車機封包，`IMAGE_ACK` 交給發送迴圈，其他封包（如把手按鍵 `svc 51` / `52`）立刻觸發 `onDashCommand`。
     - **熄火即停（`reconnectOnDrop = false`）**：一旦連線成功後車機端斷線（EOF / Socket 關閉），不重連，立刻結束迴圈並呼叫 `onPassiveDisconnect` 關閉服務回首頁。
4. **`android/RfcommByteChannel.kt` ＆ `android/TcpByteChannel.kt`**
   - **做什麼**：底層位元組傳輸實作。`RfcommByteChannel` 負責找手機已配對名稱含 `YCCU` / `CCU` 的藍牙裝置並撥號 `UUID 00007220-...`；`TcpByteChannel` 負責連線電腦 `receiver.py` 模擬器（Port `28220`）。

---

### E. 車型配置、設定儲存與 Compose UI 畫面
位在 `composeApp/src/commonMain/kotlin/app/pillion/`：

1. **`core/display/BikeDisplayModels.kt`**
   - **做什麼**：定義 `DisplaySafeArea`（左側避讓預設 `54 px`、可調範圍 `36~64 px` 步進 `2 px`、XMAX 面板常數 `480×272` / 頂欄 `38 px` / 畫布 `480×234`）、`JpegEncodingPolicy` 以及 `MotorcycleFleetRegistry`（支援 XMAX 300、MT-07/09 等未來多車廠擴充）。
2. **`core/MirrorSettings.kt`、`core/SettingsStore.kt`、`android/AndroidSettingsStore.kt`**
   - **做什麼**：使用 `SharedPreferences` 持久化儲存所有設定值（左側避讓 px、模擬遮罩開關、把手切歌開關與方向對調、模擬器 IP 等）。
3. **`ui/App.kt`**
   - **做什麼**：Compose 頂層狀態管理，負責切換 `HomeScreen` 與 `SettingsScreen`，並在設定變更時透過 `onLiveSettingsUpdate` 即時同步給執行中的 `CaptureService`。
4. **`ui/HomeScreen.kt`**
   - **做什麼**：App 首頁、預覽觸控板與全螢幕橫向觸控模式。
   - **視覺模擬疊加層（純 UI）**：`SimulatedYamahaTopStatusBar`（上方外加 `38 px` 模擬 Yamaha 時間／訊號狀態列）＋ `AaPreviewCanvasBox`（左側 `0~45 px` 半透明 `+`/`-` 按鍵框與 `x = safeLeftPx` 黃色虛線安全線）。**這些只畫在手機螢幕的 Compose UI 上，完全不影響送往車機的 `480×234` JPEG**。
5. **`ui/SettingsScreen.kt` ＆ `core/i18n/AppStrings.kt`**
   - **做什麼**：設定頁面（左側避讓滑桿、把手切歌設定、即時封包監聽視窗、模擬熄火測試鈕、Log 匯出）以及繁體中文／英文雙語字串表。

---

### F. 電腦端實車模擬器
位在專案根目錄：

1. **`receiver.py`（搭配 `start_xmax_sim.bat` 啟動）**
   - **做什麼**：用 Python + Tkinter + Pillow 寫的 2026 XMAX 300 儀表模擬器。
   - 支援完整 NaviLite 握手驗證、模擬藍牙 `145 KB/s` 傳輸延遲、針對 27 吋 2K 螢幕（關閉 Windows 125% 縮放模糊）換算真實 `4.2 吋 (9.28 × 5.26 cm)` 物理大小、發送 `svc 51` / `svc 52` 把手切歌指令，以及 `🔌 模擬熄火`（由接收端主動 `shutdown` + `close` TCP 連線測試手機端被動斷線回收）。

---

## 4. 推薦看碼順序（30 分鐘逛完一圈）

如果你想自己順過一遍邏輯，照這個順序看最輕鬆：

1. **`docs/PROTOCOL.md`** ➔ 先花 3 分鐘看懂 Yamaha 儀表的 NaviLite 封包長什麼樣子。
2. **`BikeDisplayModels.kt`** ➔ 看 `480×234` 畫布尺寸與左側 `36~64 px` 安全區常數定義。
3. **`CaptureService.kt`**（只看前 380 行即可）➔ 看整個服務怎麼啟動、怎麼接把手切歌與自動回首頁。
4. **`MirrorEngine.kt`** ➔ 看握手後怎麼一張接一張送圖、怎麼偵測車機熄火斷線。
5. **`OffscreenGlSurfaceRenderer.kt` ＆ `AdaptiveJpegEncoder.kt`** ➔ 看為什麼畫面能做到 1:1 點對點不模糊又能跑 11~15 FPS。
6. **`LocalAaClient.kt`** ➔ 想深入了解 Android Auto 底層協定與 H.264 硬體解碼時再看這支。

---

## 5. 之後自己改碼時的「4 條架構紅線」（避坑指南）

這 4 個是我們在實機除錯過程中踩過並解決的底層陷阱，未來修改時請務必保留：

1. **絕對不要用「空 TCP Socket」去探測 `127.0.0.1:5277` 是否開啟**
   - Android Auto 的 `headunit_server` 只要 `accept()` 連線就會死等 AAP 握手且沒有 Timeout；如果連上去沒講話就關掉，Port `5277` 會直接卡死失聰。全專案只能由 `LocalAaClient` 連線 `5277`。
2. **絕對不要在 Android 主執行緒（UI Thread）直接寫入 AA Socket**
   - Conscrypt `SSLEngine.wrap()` 加密後若在主執行緒寫 Socket 觸發 `NetworkOnMainThreadException`，會導致 TLS 序號錯位（`BAD_RECORD_MAC`）整條連線崩潰。所有送往 AA 的觸控與指令都必須丟進 `LocalAaClient` 的 `activeOutboundQueue`。
3. **靜態 JPEG 品質上限請維持在 `Q = 88~89`，不要設 `>= 90`**
   - Android 底層 Skia 編碼器在 `Q >= 90` 會關閉色度抽樣（從 `4:2:0` 切換成 `4:4:4`），單張 `480×234` 檔案會瞬間暴增到 `45 KB` 以上，在藍牙 SPP 上會掉到只剩 3 FPS。`Q = 88` 保留了 100% 亮度銳利度且單張僅約 `10~12 KB`。
4. **模擬儀表遮罩（頂部 38px 狀態列、左側按鍵框與安全虛線）只能留在 Compose UI 層**
   - 任何視覺輔助線都只能畫在 `HomeScreen.kt`，絕不能畫進 `OffscreenGlSurfaceRenderer` 的 OpenGL 畫布，否則會真的被壓成 JPEG 送到實車儀表上造成雙重疊影。
