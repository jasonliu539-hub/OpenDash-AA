<p align="center">
  <img src="art/icon.png" alt="OpenDash-AA logo" width="150" height="150">
</p>

<h1 align="center">OpenDash-AA</h1>

<p align="center">
  <strong>繁體中文</strong> | <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/status-alpha-orange" alt="alpha">
  <img src="https://img.shields.io/badge/platform-Android-3DDC84" alt="Android">
  <img src="https://img.shields.io/badge/iOS-%E5%BE%85%E9%96%8B%E7%99%BC-A2AAAD?logo=apple&logoColor=white" alt="iOS 待開發">
  <a href="../../releases"><img src="https://img.shields.io/github/v/release/jasonliu539-hub/OpenDash-AA?include_prereleases&label=release" alt="release"></a>
  <a href="../../releases"><img src="https://img.shields.io/github/downloads/jasonliu539-hub/OpenDash-AA/total?label=downloads" alt="downloads"></a>
  <img src="https://img.shields.io/badge/license-PolyForm%20NC-blue" alt="PolyForm Noncommercial">
</p>

> **Fork 聲明**：本專案 Fork 自 Alexandre Vega 與貢獻者開發的 [Pillion](https://github.com/alexandrevega/pillion)，由 Jason Liu 進行修改與延伸開發。原專案版權與 PolyForm Noncommercial 授權條款均完整保留，詳見 [LICENSE.md](LICENSE.md)。

> **🚧 Alpha 開發中**：目前處於積極開發階段——已在 **2026 Yamaha NMAX** 上完成實路測試可正常運作，但仍持續打磨中，通訊協定與介面可能隨時變動。**iOS 版本目前待開發**（現階段以 Android 版本為優先）。使用上可能會遇到 Bug，歡迎至 [Issues](../../issues) 回報（特別是其他車款的相容性回報）。

**透過藍牙將 Android Auto 投影至 Yamaha 機車的 TFT 儀表板**——讓你在原廠儀表上直接使用 Android Auto 的 Google 地圖導航與音樂控制，不再受限於 Garmin StreetCross。

本專案為針對 **NaviLite** 相容通訊協定所開發的獨立開源實作，旨在提供跨系統顯示互通性。本專案與 Yamaha 或 Garmin **無任何關聯、授權或背書**。

> **實測表現**：在 **2026 Yamaha NMAX**（480×234 TFT，搭配安全帽藍牙耳機同時聽歌）上透過藍牙實路測試，穩態約 **6–7 fps**（最高可達 **15 fps**，ACK 延遲 ~150 ms），Android Auto 導航畫面清晰流暢。

<p align="center">
  <img src="art/nmax-demo-nav.jpg" alt="OpenDash-AA Android Auto navigation and music split-screen on a 2026 Yamaha NMAX" width="46%">
  &nbsp;
  <img src="art/nmax-demo.jpg" alt="OpenDash-AA Android Auto full-screen Google Maps on a 2026 Yamaha NMAX" width="46%">
  <br>
  <em>2026 Yamaha NMAX TFT 實車投影：導航＋音樂雙分割畫面（左）與地圖畫面（右）</em>
</p>

---

## ⚠️ 安全第一

本工具會將任意畫面顯示在**行駛中的機車儀表板**上。使用前請務必閱讀 **[SAFETY.md](SAFETY.md)**。簡而言之：**騎乘時切勿觀看影片或任何會分散注意力的內容。** 請僅使用一目了然的導航畫面，或在停車狀態下操作。你必須自行承擔騎乘安全以及遵守當地關於騎乘時使用螢幕／顯示器的法規責任。

---

## 功能特色

- **以 Android Auto 為核心**：將 Android Auto 車機介面（Google 地圖導航、音樂資訊等專為行車設計的大字體畫面）直接離屏渲染並投影至 Yamaha TFT 儀表（自動適配 480×234 / 480×240，約 6–15 fps），**手機放口袋鎖屏也能持續導航**。
- **原生把手切歌控制**：支援透過 Yamaha 把手按鍵（導航 `+` / `-`）直接切換上一首／下一首音樂，並可與安全帽藍牙耳機同時使用。
- **自動化連線體驗**：支援自動啟動／關閉 Android Auto 資訊娛樂主機伺服器，熄火或藍牙斷線時自動停止投影，減少手動操作。
- **純藍牙無線投影**：直接透過藍牙與車機 CCU 連線，免接線、免加裝外掛車機（搭配離線地圖時騎乘無需網路）。
- **重視隱私**：無任何廣告、追蹤碼或使用量統計 SDK，也不會將螢幕畫面或定位資料上傳至任何伺服器（僅於啟動時檢查一次 GitHub Releases 是否有新版本）。

## 支援車款

凡是搭載 **Garmin「Communication Control Unit」(CCU)** 或支援 Garmin StreetCross App 的 Yamaha 車款皆有機會支援——目前已確認支援 **2026 NMAX、XMAX、MT-07、MT-09、R9、XSR900**，其他採用相同 CCU 平台的車款也極大機率可用。

完整已確認支援車款清單、FPS 實測回報與新增車款方式，請見 **[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md)**。**非常歡迎提交更多車款測試回報！**

## 安裝與使用方式（Android）

1. 前往 [**Releases**](../../releases) 下載最新的 `OpenDash-AA` APK。
2. 側載安裝（請先在瀏覽器或檔案管理員開啟「允許安裝未知應用程式」）。
3. 將手機與機車藍牙（`YCCU_...`）完成配對。
   > 小提醒：Yamaha YCCU 採用藍牙資料通道，配對後手機藍牙設定只會顯示「已配對」、不會顯示「已連線」，這是正常現象。
4. 開啟 **OpenDash-AA**，依引導啟用 Android Auto 資訊娛樂主機伺服器（可搭配無障礙權限自動啟停），並點擊開始連線。
5. 在機車 TFT 儀表上**切換至導航地圖主畫面**（若先看到住家／公司／我的最愛選單，按一下返回退回地圖頁即可顯示 Android Auto）。

> 注意：同一時間只能執行**一個**投影 App——請先關閉 Garmin StreetCross 或 Yamaha MyRide，否則它們會與 **OpenDash-AA** 搶佔藍牙連線。

## 更新機制

**OpenDash-AA** 啟動時會檢查一次 **[GitHub Releases](../../releases)**，若有新版本會在介面中顯示 **「Update available」** 橫幅與更新日誌——點擊 **Get** 即可下載新版 APK。各版本變更內容請見 **[CHANGELOG.md](CHANGELOG.md)**。

## 運作原理

**OpenDash-AA** 在手機端直接連線至 Android Auto 資訊娛樂主機伺服器（AAP），將解碼後的 H.264 Android Auto 畫面離屏渲染為車機原生解析度（480×234 或 480×240），再編碼為 JPEG 透過傳統藍牙 RFCOMM（SPP UUID `0x7220`）以 **NaviLite** 協定（具 CRC-32/MPEG-2 校驗碼與握手驗證）逐幀串流至儀表板。

完整的通訊協定規格文件請見 **[docs/PROTOCOL.md](docs/PROTOCOL.md)**。

## 從原始碼建置

本專案採用 Kotlin Multiplatform + Compose Multiplatform 架構；共用程式碼位於 `composeApp`，Android 應用程式位於 `androidApp`。
建置需求：Android SDK + JDK 17（或直接使用 Android Studio）。

```bash
git clone https://github.com/jasonliu539-hub/OpenDash-AA.git
cd OpenDash-AA
./gradlew :androidApp:assembleDebug         # 產出位於 androidApp/build/outputs/apk/debug/
./gradlew :composeApp:testAndroidHostTest   # 協定單元測試（CRC 與驗證向量）
```

也可以直接用 Android Studio 開啟專案並執行。共用的協定與核心引擎位於 `composeApp/src/commonMain`；Android 專屬實作位於 `composeApp/src/androidMain`（`composeApp/src/iosMain` 與 `iosApp/` 為待開發之 iOS 目標）。

## 授權條款

採用 **[PolyForm Noncommercial 1.0.0](LICENSE.md)** 授權——**非商業用途**可免費使用、修改與分享；商業用途需另行取得授權。本專案為個人興趣與系統互通性研究專案。

## 法律與免責聲明

- 本專案為獨立的系統互通性研究專案，**與 Yamaha 或 Garmin 無關**。「Yamaha」、「Garmin」、「StreetCross」與「Motorize」皆為其各自擁有者之註冊商標，此處僅作描述用途，本專案未受其背書或贊助。
- 本專案**不包含任何** Garmin 或 Yamaha 的程式碼或二進位檔案，僅包含基於觀測協定所撰寫的原創獨立實作與技術文件。
- 本軟體以**「現況（as-is）」提供，不附帶任何明示或暗示之擔保**。使用風險由使用者自行承擔，並須對安全與合法使用負責。詳情請見 [LICENSE.md](LICENSE.md) 與 [SAFETY.md](SAFETY.md)。

## 社群與回報

有任何問題、設定協助或車款相容性回報，歡迎提交 [Issue](../../issues)。

## 貢獻指南

請參閱 [CONTRIBUTING.md](CONTRIBUTING.md)。歡迎回報 Bug、分享各車款相容性資訊與提交 Pull Request。
