<p align="center">
  <img src="art/icon.png" alt="OpenDash-AA logo" width="150" height="150">
</p>

<h1 align="center">OpenDash-AA</h1>

<p align="center">
  <a href="README.md">繁體中文</a> | <strong>English</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/status-alpha-orange" alt="alpha">
  <img src="https://img.shields.io/badge/platform-Android-3DDC84" alt="Android">
  <img src="https://img.shields.io/badge/iOS-planned-A2AAAD?logo=apple&logoColor=white" alt="iOS planned">
  <a href="../../releases"><img src="https://img.shields.io/github/v/release/jasonliu539-hub/OpenDash-AA?include_prereleases&label=release" alt="release"></a>
  <a href="../../releases"><img src="https://img.shields.io/github/downloads/jasonliu539-hub/OpenDash-AA/total?label=downloads" alt="downloads"></a>
  <img src="https://img.shields.io/badge/license-PolyForm%20NC-blue" alt="PolyForm Noncommercial">
</p>

> **Fork notice.** This project is a fork of [Pillion](https://github.com/alexandrevega/pillion) by
> Alexandre Vega and contributors, modified by Jason Liu. Original copyright and the PolyForm
> Noncommercial License are retained; see [LICENSE.md](LICENSE.md).

> **🚧 Alpha.** Under active development — road-tested on a **2026 Yamaha NMAX**, still rough around
> the edges, and the protocol/UI may still change. **iOS support is planned (TBD)** — Android is
> currently the primary focus. Expect bugs, and please
> [report them](../../issues) (especially compatibility on other bikes).

**Project Android Auto to your Yamaha motorcycle's TFT dash over Bluetooth** — run Google Maps
navigation and media controls right on the bike's built-in display instead of being limited to
Garmin StreetCross.

OpenDash-AA is an independent, open-source implementation of a **NaviLite**-compatible protocol,
built for interoperability. It is **not** affiliated with, authorized by, or endorsed by Yamaha or
Garmin.

> **Measured:** ~**6–7 fps** steady (up to **15 fps**, ~150 ms ACK) at 480×234 over Bluetooth on a
> **2026 Yamaha NMAX** while simultaneously streaming music to a Bluetooth helmet headset — smooth
> and clear for real-world Android Auto navigation.

<p align="center">
  <img src="art/nmax-demo-nav.jpg" alt="OpenDash-AA Android Auto navigation and music split-screen on a 2026 Yamaha NMAX" width="46%">
  &nbsp;
  <img src="art/nmax-demo.jpg" alt="OpenDash-AA Android Auto full-screen Google Maps on a 2026 Yamaha NMAX" width="46%">
  <br>
  <em>2026 Yamaha NMAX TFT real-world projection: turn-by-turn nav + music split-screen (left) and map view (right)</em>
</p>

---

## ⚠️ Safety first

This puts arbitrary content on a **moving motorcycle's dashboard**. Read **[SAFETY.md](SAFETY.md)**
before using it. Short version: **do not watch video or anything distracting while riding.** Use a
glanceable navigation view, or use it parked. You are responsible for riding safely and for any
local laws about screens/displays while riding.

---

## What it does

- **Android Auto-first projection**: renders the **Android Auto** head-unit interface (Google Maps
  navigation, media controls — purpose-built for glanceable riding) off-screen and streams it
  natively to your Yamaha TFT dash (auto-sized to 480×234 or 480×240 at ~6–15 fps), so **your phone
  can stay locked in your pocket**.
- **Handlebar media controls**: repurposes the Yamaha handlebar navigation `+` / `-` buttons to skip
  tracks (Next / Previous) while riding with a Bluetooth helmet headset.
- **Automated session flow**: optionally auto-starts and stops the Android Auto Head Unit Server via
  Accessibility and cleanly ends the session on ignition off / Bluetooth disconnect.
- **Pure Bluetooth, no extra hardware**: connects directly to the bike's CCU over Bluetooth — no
  cables or external head unit needed (works offline with offline maps).
- **Privacy-first**: no ads, no analytics or telemetry SDKs, and no screen or location data is ever
  uploaded to any server (the only network request is a single launch-time check against GitHub
  Releases for updates).

## Supported bikes

Any Yamaha that uses the **Garmin "Communication Control Unit" (CCU)** / works with the Garmin
StreetCross app — confirmed so far on the **2026 NMAX**, XMAX, MT-07, MT-09, R9, and XSR900, and
very likely on other models with the same CCU platform.

See **[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md)** for the full list of confirmed bikes, fps
reports, and how to add yours. **More reports welcome!**

## Install & Usage (Android)

1. Download the latest `OpenDash-AA` APK from [**Releases**](../../releases).
2. Sideload it (enable "install unknown apps" for your browser/file manager).
3. Pair your phone to the bike's Bluetooth (`YCCU_...`) as you normally would.
   > Tip: Yamaha YCCU uses Bluetooth Classic RFCOMM, so Android's Bluetooth settings will show it as
   > "Paired" rather than "Connected" until OpenDash-AA starts — this is normal.
4. Open **OpenDash-AA**, enable the Android Auto Head Unit Server (or grant Accessibility permission
   for automatic start/stop), and tap **Start**.
5. On the bike, **switch to the main navigation map view** on the TFT (if the dash opens the native
   Home / Work / Favorites menu first, press Back to enter the map view and Android Auto will appear).

> Note: only run **one** projection app at a time — close Garmin StreetCross / Yamaha MyRide first,
> or they'll fight **OpenDash-AA** for the connection.

## Updates

**OpenDash-AA** checks **[GitHub Releases](../../releases)** once on launch and shows an in-app
**"Update available"** banner (with the changelog) when a newer build exists — tap **Get** to
download the new APK. Each release also lists what changed; see **[CHANGELOG.md](CHANGELOG.md)**.

## How it works

**OpenDash-AA** connects locally to the Android Auto Head Unit Server (AAP), decodes the H.264
Android Auto stream directly into an off-screen native viewport (480×234 or 480×240), JPEG-encodes
each frame, and streams it over Bluetooth Classic RFCOMM (SPP UUID `0x7220`) using the **NaviLite**
framed protocol (with CRC-32/MPEG-2 checksums and handshake).

The full wire spec is documented in **[docs/PROTOCOL.md](docs/PROTOCOL.md)**.

## Build from source

A Kotlin Multiplatform + Compose Multiplatform project; the shared code is in `composeApp` and the Android app in `androidApp`.
Requires the Android SDK + JDK 17 (or just Android Studio).

```bash
git clone https://github.com/jasonliu539-hub/OpenDash-AA.git
cd OpenDash-AA
./gradlew :androidApp:assembleDebug   # -> androidApp/build/outputs/apk/debug/
./gradlew :composeApp:testAndroidHostTest   # protocol unit tests (CRC + auth vectors)
```

Or open the project in Android Studio and Run. The shared protocol/engine lives in
`composeApp/src/commonMain`, and Android specifics are in `composeApp/src/androidMain`
(`composeApp/src/iosMain` + `iosApp/` are reserved for planned iOS support).

## License

**[PolyForm Noncommercial 1.0.0](LICENSE.md)** — free to use, modify, and share for **non-commercial**
purposes. Commercial use requires a separate license. This is a hobby / interoperability project.

## Legal / disclaimer

- Independent interoperability project. **Not affiliated with Yamaha or Garmin.** "Yamaha", "Garmin",
  "StreetCross", and "Motorize" are trademarks of their respective owners, used here only descriptively;
  OpenDash-AA is not endorsed by or sponsored by them.
- Contains **no** Garmin/Yamaha code or binaries — only an original, independent implementation of an
  observed protocol and original documentation of it.
- Provided **as-is, with no warranty.** Use at your own risk; you are responsible for safe and lawful
  use. See [LICENSE.md](LICENSE.md) and [SAFETY.md](SAFETY.md).

## Community

Questions, setup help, or a compatibility report? Please open an [issue](../../issues).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Bug reports, bike-compatibility reports, and PRs welcome.
