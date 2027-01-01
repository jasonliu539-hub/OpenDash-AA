# Changelog

All notable changes to Pillion are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/), and the project aims for
[Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.5.10] - 2027-01-02

### Added
- **Restricted Settings Accessibility setup guide.** Tapping Enable Accessibility now opens a
  step-by-step dialog with one-tap buttons for both Android Accessibility Settings and this app's
  system App Info page (`ACTION_APPLICATION_DETAILS_SETTINGS`), making Android 13+ / Samsung One UI
  7–8.5 sideloaded restricted-settings unlock effortless without returning to the home screen.

### Changed
- **Finalized full-width `0 px` layout & streamlined Quick Setup.** Locked the left safe-area margin
  to `0 px` (`DisplaySafeArea.NONE`), removed all adjustable margin controls and preference wiring
  from both Standard and Dev builds, and simplified the Quick Setup guide to 3 clear riding steps.

## [0.5.9] - 2027-01-02

### Changed
- **Simplified handlebar control settings.** Removed the legacy Media Skip option from Settings
  (now a clean **AA Cursor** / **Off** selector) and updated the in-app description to document the
  native rotary controls (single `▲`/`▼` move, double `▼` select, double `▲` jump to right dock,
  triple `▲` back).

## [0.5.8] - 2027-01-02

### Improved
- **Cross-panel jump into Android Auto right-hand dock rail (`DPAD_RIGHT`).** Double-pressing `+`
  now sends native `KEYCODE_DPAD_RIGHT` to jump AA's focus ring directly into the right-hand Coolwalk
  dock rail (Maps, Music, All Apps, Gemini) without any stateful overlay; triple-pressing `+` sends
  `KEYCODE_BACK`, while single `+`/`-` drives native rotary focus and double-pressing `-` selects
  (`DPAD_CENTER`).

## [0.5.7] - 2027-01-02

### Changed
- **Pure native NConnect-style Android Auto rotary control.** Removed the synthetic dock highlight
  overlays and 2-zone state machine so handlebar `▲`/`▼` always drives Android Auto's real native
  rotary focus ring directly (`KEYCODE_ROTARY_CONTROLLER`), double-press `▼` selects (`DPAD_CENTER`),
  and double-press `▲` goes back (`KEYCODE_BACK`) with a crisp `350 ms` double-tap window — 100%
  WYSIWYG and never out of sync with the screen.

### Fixed
- **Prevent black screen when tapping the in-AA `OpenDash-AA` Exit icon.** When Android Auto sends
  `VIDEO_FOCUS_NATIVE` or `CHAN_VID MediaStop` after tapping its built-in Exit icon, `LocalAaClient`
  now performs a fast background reconnect to `127.0.0.1:5277` so Android Auto immediately relaunches
  live projection instead of streaming a black screen.
- **Preserve timestamp in shared diagnostic log filename.** Set `Intent.EXTRA_SUBJECT` and
  `Intent.EXTRA_TITLE` to the timestamped zip filename (`opendash-aa-logs-yyyyMMdd-HHmmss.zip`) so
  Samsung Quick Share, Drive, and other share targets keep the timestamped name.

## [0.5.6] - 2027-01-02

### Fixed
- **Stop AA Accessibility automation from hijacking the screen when AA Developer Mode is off.**
  `AaServerAccessibilityService` now detects a missing Head Unit Server menu item after 2 overflow
  opens (~1.5 s), immediately disarms and returns to OpenDash-AA with a clear status prompt, and
  `CaptureService` limits automatic AA Settings launches to once per session and cancels any pending
  automation on service stop or task removal.
- **Prevent freeze when tapping the in-AA `OpenDash-AA` Exit icon.** `LocalAaClient` now keeps
  `VIDEO_FOCUS_PROJECTED` when Android Auto requests `VIDEO_FOCUS_NATIVE` and reclaims projection
  focus after `CHAN_VID MediaStop`, keeping the stream alive seamlessly without freezing.
- **Clearer App Drawer mode indicator & smoother first-icon skip.** Increased App Drawer wake/skip
  delays (`480 ms` + `160 ms`) so rotary focus reliably skips past the top-left `OpenDash-AA` icon,
  and added an amber left-area border while in App Drawer control mode so riders can immediately tell
  whether handlebar `▲`/`▼` controls the right dock (cyan box) or the App Drawer (amber border).

## [0.5.5] - 2027-01-02

### Fixed
- **Snappier & more forgiving handlebar double-tap.** Dispatched incoming Yamaha handlebar commands
  (`svc=51`/`52`) before acquiring the outbound socket write lock in `MirrorEngine` (eliminating
  JPEG-frame write jitter) and widened the double-tap window from `420 ms` to `600 ms`.
- **Auto-skip & freeze-proof `OpenDash-AA` exit icon in App Drawer.** Entering the Android Auto App
  Drawer now automatically advances rotary focus past the top-left `OpenDash-AA` exit icon onto the
  first real app; if the exit icon is still accidentally triggered (`ByeByeRequest USER_SELECTION`),
  `LocalAaClient` now seamlessly auto-reconnects instead of shutting down and freezing the display.

## [0.5.4] - 2027-01-02

### Fixed
- **Aligned 4-slot right-dock coordinates.** Expanded the right-hand AA dock cursor to all 4 icons
  (App 1 `0.42`, App 2 `0.58`, All Apps / Split-screen `0.735`, Gemini voice `0.88`, X centered at
  `0.955`) so the highlight box and tap targets match the real Android Auto Coolwalk dock precisely.
- **Reliable return to OpenDash-AA after auto-toggling AA Head Unit Server.** Slowed down
  `AaServerAccessibilityService.finishTaskAfterDelay` (450 ms commit wait + 380 ms post-Back settle
  delay + 550 ms foreground verification retry) so Android 14–16 no longer drops the transition back
  to `MainActivity`.

## [0.5.3] - 2027-01-02

### Improved
- **2-Zone Smart Right-Dock + App Drawer Handlebar Control.** While inside any Android Auto app (e.g.,
  Google Maps or Spotify), handlebar `▲`/`▼` now locks strictly to the 3 right-hand dock icons with a
  crisp cyan highlight box (never wandering into map buttons). Double-press `▼` confirms (taps the
  highlighted dock icon); confirming slot 3 (All Apps) automatically switches `▲`/`▼` to full Android
  Auto drawer rotary navigation, and double-press `▼` (enter app) or `▲` (back) automatically returns
  control to the right dock.

## [0.5.2] - 2027-01-01

### Added
- **Android Auto rotary cursor control via Yamaha handlebar `+`/`-` buttons.** Supports switching apps
  (Maps, Spotify, dock icons, and buttons) directly from the handlebar: single press `+`/`-` moves the AA
  focus ring (`KEYCODE_ROTARY_CONTROLLER`), double-press `-` selects (`DPAD_CENTER`), and double-press `+`
  goes back (`KEYCODE_BACK`).
- **3-way handlebar control mode in Settings.** Switch live between **AA Cursor** (default), **Media Skip**,
  and **Off**, with direction swap support.
- **Standard vs Dev Android build flavors.** `standard` (`OpenDash-AA`) provides a clean rider UI with
  3-tier image quality presets (`流暢` / `均衡` / `高畫質`) and diagnostic log export, while `dev`
  (`OpenDash-AA Dev`, installable side-by-side) retains all calibration, safe-area, DPI, simulator, and
  packet-sniffer tools.

### Changed
- Completed full user-facing rebrand from `Pillion` / `Pillion AA` to `OpenDash-AA`.

## [0.5.1] - 2026-12-30

### Added
- **Live road name on Yamaha dash bottom bar.** Parses Android Auto's `CHAN_NAV` (`NavigationStatusService`)
  road-name updates (`NavigationCurrentPosition.currentRoad` with `NextTurnDetail.road` fallback) and
  forwards them to the Yamaha CCU via `CUR_ROAD_NAME_UPDATE` (`svc=3`, UTF-8 boundary-safe ≤ 64 bytes),
  replacing the static `道路` placeholder during active navigation.
- **2026 NMAX demo showcase & OpenDash-AA README refresh.** Added real-world 2026 Yamaha NMAX TFT
  projection photos and aligned both `README.md` and `README.en.md` on Android Auto projection.

## [0.5.0] - 2026-12-30

First real-world road-tested milestone on a Yamaha NMAX (`006-B3952-01`, 480×234 TFT) with Android Auto
projection and simultaneous Bluetooth headset audio.

### Added
- **New OpenDash-AA branding & icon.** Updated app launcher icons across Android, iOS, Compose UI, and
  documentation (`art/icon.png`).
- **Bilingual documentation.** Rewrote `README.md` in Traditional Chinese with a language switcher to
  `README.en.md`, GitHub Release / download badges, and a clear privacy statement.

### Fixed
- **Continuous handlebar media track skipping.** `MirrorEngine` now replies with `MAP_ZOOM_LEVEL_UPDATE`
  (`svc=14`, keeping `current` strictly between `min` and `max`) upon every handlebar `+`/`-` press
  (`svc=51`/`52`), preventing the Yamaha CCU from locking out subsequent skips after the first track
  change.
- **Navigation screen re-entry sync.** Refreshes `NAV_STATUS`, `GPS`, `APP_SETTING`, and `ZOOM` whenever
  the dash enters or returns to the navigation image screen (`svc=55`, `contentType=1`).

## [0.3.0-alpha] - 2026-11-08

Third alpha. Scooter dashes (XMAX/NMAX) connect, Android reconnects on its own, iOS copes with a bike that
isn't ready yet, and testers can now send logs straight from Settings.

### Added
- **XMAX/NMAX scooter support.** Dash frames are sized per CCU so the scooter dashes connect, on Android
  and iOS; Android's dedicated-display (dash) mode uses the same size. Thanks @backpapp (#8, #9, #10) and
  @mrbnd (iOS size logic).
- **Bluetooth auto-reconnect (Android).** A dropped NaviLite link reconnects by itself, but only after a
  successful handshake so a wrong device doesn't loop. Thanks @backpapp.
- **iOS waits for the bike and retries.** The NaviLite session waits for the bike to show up and retries
  instead of giving up on the first failed attempt.
- **Share debug logs.** Settings -> *Share debug logs* sends the debug log (iOS: the broadcast extension's
  log; Android: a zip of the app + SDL router logcat with a summary of USB/AOA state, installed SDL
  routers and networks) so testers can report problems without adb. Nearby Wi-Fi networks are never
  logged; only the network the phone is joined to. Android part thanks @brunohorta82 (#14).
- **SDL over Wi-Fi (experimental, Android).** Settings -> *Wi-Fi link* lets the Motorize-compatible
  profile connect to the dash over the bike's Wi-Fi hotspot (SDL TCP transport) instead of the USB cable.
  *Scan bike Wi-Fi* finds the dash's gateway and SDL port; the process is bound to the hotspot so traffic
  doesn't leak to mobile data. Reported working on a Tracer 9 GT. Thanks @brunohorta82 (#14).
- The home screen shows the selected bike/profile and the active transport (Bluetooth / USB / Wi-Fi),
  with the Pillion logo on the header.
- **Virtual-display controls (Android).** Pin one app to the dash, with persistent app selection, DPI
  and layout margins; system decorations are hidden and a STATUS frame shows while the dash waits for a
  fresh image. Thanks @waiasu (#23).
- **Handlebar buttons (Android, SDL).** The bike's handlebar buttons drive the mirrored app — up / down /
  left / right / OK and back/home — synthesized as key presses over the in-app ADB channel, with a
  log-only fallback when no ADB session is live. Thanks @ArmarosThrane (#19).

### Changed
- **Dash helper requires a secret.** The privileged dash helper now only talks to callers that present
  its per-session token, so other apps on the phone can't drive it.
- **Faster iOS streaming.** Adaptive streaming reaches 10-12 fps on the bike link (was 1-3); NaviLite is
  stop-and-wait on both platforms and the Android default max FPS is now 15.
- **Build:** migrated to AGP 9.0 / the KMP library plugin with the Android app split into `androidApp`
  (thanks @roinuj39, #6); `androidx.fragment` is pinned so release builds pass lint. Removed the inert
  Compatibility-mode toggle.
- **Legal:** added third-party license notices (`THIRD-PARTY-NOTICES.md`) and hardened `.gitignore`.
  Thanks @ArmarosThrane (#18).

### Fixed
- Starting a session twice (tapping Start again) no longer leaves the first mirror engine, screen capture
  and threads running.
- `enableTcpip` no longer hangs the ADB bootstrap for the dash helper (@backpapp).
- **Capture, ADB and virtual-display reliability (@waiasu, #23).** RFCOMM sockets from failed connection
  attempts are closed and the initial CCU connection retries; the ADB helper reuses an active loopback
  transport and no longer stalls the watchdog (ANR); stopped MediaProjection sessions are released and
  stale mirror frames are never shown; mirror and virtual-display lifecycles are separated; IMAGE_ACK
  waits are bounded with a verified 16-bit sequence; a stalled CCU authentication recovers; and the dash
  preserves CCU aspect ratio, gates frames on `SIZE_READY`, and coordinates phone lock/unlock and display
  transitions. Supersedes #15, #16 and #17. Validated on a Pixel 10a + Yamaha XMAX commute.
- iOS: Compose resources ship in the app again (fixes a crash opening Settings).
- Host tests stub `android.util.Log`.

### Known issues
- The dash goes black when the phone locks (mirroring).
- Pair the bike with MyRide or Y-Connect first; Pillion needs the bike already paired.
- On Android, disable battery optimization for Pillion or the system may kill the session.
- iPhone on XMAX / Tracer 7 GT is still being tested; if it doesn't connect, send the debug log
  (Settings -> *Share debug logs*).

## [0.2.0-alpha] - 2026-06-28

Second alpha. iOS joins Android, and a SOLID head-unit architecture lands so the app can drive more than
one dash type — including **SDL over USB** (full-motion H.264) alongside the original NaviLite slideshow.

### Added
- **iOS app** (Kotlin Multiplatform + SwiftUI shell). NaviLite mirroring over the MFi External Accessory
  session, captured via a ReplayKit broadcast upload extension; TCP fallback to the dev emulator.
- **Bike / app onboarding.** First launch (and a "Change" action in Settings) lets you pick the head unit;
  the choice is persisted per platform and the shared UI resolves the right session for it.
- **SDL "Path B" — USB full-motion video** to SDL head units, registering under the Garmin *Motorize*
  identity (NAVIGATION, high bandwidth):
  - Android: AOA transport via the SDL router service + `MediaProjection` mirror, auto-streaming on the
    dash's `FULL` HMI state with a graceful screen-off stop so the bike doesn't hang.
  - iOS: `SDLManager` + CarWindow projection via `sdl_ios` (SPM), declaring the iAP2 EAP protocols and
    `external-accessory` background mode. Renders the app's own dash content (not a phone mirror).
- **Open head-unit model (SOLID).** `HeadUnitProfile` / `HeadUnitRegistry` / `SessionFactory`, an extensible
  `LinkKind`, and a `VideoPreference` (JPEG slideshow vs negotiated H.264) — new bikes/transports plug in
  without touching existing code. See `docs/ARCHITECTURE_HEADUNITS.md` and `docs/SDL_INTEGRATION.md`.
- **Per-platform versioning** + in-app update check sourcing each build's own version.
- Android: self-healing dedicated dash via loopback ADB (survives Wi-Fi loss) and locked-screen dash
  rendering on Android 16.
- **Unit tests + code coverage** (Kover): protocol codec/CRC, captured echo-auth vectors, frame-reader
  resync, the full NaviLite handshake sequence, and the head-unit registry/profiles/identity.

### Known limitations
- iOS SDL/USB connection to a physical head unit is pending on-bike verification (the build is complete and
  ad-hoc/placeholder-signed; no Apple Developer certificate is used).
- SDL/USB requires a USB-capable head unit; Bluetooth-only bikes (e.g. MT-07) use the NaviLite path.

## [0.1.0-alpha] - 2026-06-12

First alpha. Android-only; the shared protocol/engine is ready for an iOS target later.

### Added
- Mirror the phone screen to a Garmin-powered Yamaha dash over Bluetooth (NaviLite), ~480×240.
- NaviLite protocol implementation: framing, CRC-32/MPEG-2, and the universal echo-auth (no per-bike
  key). Unit-tested against captured frames.
- `MirrorEngine` with platform-agnostic `ByteChannel` / `ScreenSource` abstractions.
- Android: RFCOMM transport, MediaProjection screen capture, foreground service with a wake lock.
- Compose UI (light/dark): connect guide, live FPS, Start/Stop, and a Settings screen with
  **Battery & quality** controls (JPEG quality + frame-rate cap).
- Launch-time experimental-safety disclaimer.
- In-app update check against GitHub Releases.
- Adaptive launcher icon.

### Known limitations
- Field-testing is limited to a single MT-07 (2025); other bikes are untested — reports welcome.
- The phone must be mounted in landscape (auto-rotate on) for the map to fill the dash.
- No iOS build yet.

[Unreleased]: https://github.com/jasonliu539-hub/OpenDash-AA/compare/v0.2.0-alpha...HEAD
[0.2.0-alpha]: https://github.com/jasonliu539-hub/OpenDash-AA/compare/v0.1.0-alpha...v0.2.0-alpha
[0.1.0-alpha]: https://github.com/jasonliu539-hub/OpenDash-AA/releases/tag/v0.1.0-alpha
