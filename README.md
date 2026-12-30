<img src="icon.svg" width="96" alt="Chumpy" />

# FChumpy

Chumpy with a sing-box core and Mozilla account sign-in: a Material 3 Expressive VPN client for Android built on the Chumpy interface.

Author: wafla ([wafladev](https://github.com/wafladev)).

## What it is

FChumpy keeps the Chumpy app on the front end and replaces the old Xray engine with sing-box. The account, server directory, and connection flow are handled by the sing-box-based VPN service, and servers are managed by the signed-in Mozilla account instead of subscription URLs. There is no subscription screen.

## How it works

- Sign in with a Mozilla account in the in-app WebView. The page runs inside the app; the Firefox Accounts session token is captured when sign-in completes and stored in encrypted storage.
- On startup the stored session is restored and validated. The app obtains a proxy pass through Mozilla's Guardian API and loads Mozilla's VPN server list.
- The server list is shown in Chumpy's Servers screen as a "Mozilla VPN" subscription with one entry per city. Pick a country or city.
- The selected city becomes the saved connection candidate. FoxyVpnService owns Android's VpnService and runs a sing-box (libbox) configuration with a TUN inbound and an HTTP proxy outbound that authenticates with the proxy pass.
- The orb widget and Quick Settings tile talk to the same VPN service and use the same saved server selection.
- Signing out in Settings -> About disconnects the VPN and clears the session, cookies, cached server directory, and saved candidate. The app returns to the sign-in screen.

## Features

- Chumpy's Material 3 Expressive interface: Home, Servers, Settings, themes, wallpapers, orb widget, Quick Settings tile.
- Mozilla account sign-in inside the app.
- Mozilla VPN server directory grouped by country and city.
- sing-box core (libbox) running as an Android VpnService.
- Lightweight motion and a staged server list for smooth scrolling with large server lists.
- Controller and D-pad navigation, with an Android TV launcher entry and TV banner.
- English and Russian interface languages.

## Requirements and supported devices

- Android 8.0 (API 26) or newer.
- A Mozilla account. Available locations and traffic quota depend on the account's Mozilla VPN entitlement.
- Phones and tablets.
- Android TV. Use the TV remote or a gamepad; the app declares leanback launcher support and controller navigation. Android TV devices must support Android's VpnService (some OEM firmware may restrict VPN apps).
- CPU architectures: arm64-v8a, armeabi-v7a, x86_64. Release APKs are split per ABI.

## Releases

- [v1](https://github.com/wafladev/FChumpy/releases/tag/v1): first FChumpy release with the sing-box core, Mozilla account sign-in, and the Mozilla VPN server directory.
- [v2](https://github.com/wafladev/FChumpy/releases/tag/v2): lightweight motion, faster page switching, staged server list and row optimizations, and the mod Telegram channel link in About.

APKs for each ABI are attached to the GitHub releases.

## Building

```shell
./gradlew :app:assembleRelease
```

Build numbers count up from `build_number.properties`. Signing reads `keystore.properties` at the repo root (not committed); without it, the build falls back to the debug key.

## Links

- Upstream project: [ChumpyXray/Chumpy](https://github.com/ChumpyXray/Chumpy)
- This repository: [wafladev/FChumpy](https://github.com/wafladev/FChumpy)
- sing-box core: [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- Backend and account flow based on: [Vauth/FoxyVPN](https://github.com/Vauth/FoxyVPN)
- Mod Telegram channel: [t.me/wafdev](https://t.me/wafdev)
- Upstream Telegram channel: [t.me/ChumpyXray](https://t.me/ChumpyXray)
- License: [MIT](https://github.com/wafladev/FChumpy/blob/main/LICENSE)

## Thanks to

- [Chumpy](https://github.com/ChumpyXray/Chumpy): the interface, widget, tile, and Android app foundation (MIT)
- [sing-box](https://github.com/SagerNet/sing-box): the sing-box core and `libbox` Android library (GPL-3.0)
- [FoxyVPN](https://github.com/Vauth/FoxyVPN): the account, Guardian, server directory, and VPN service logic
- [v2rayNG](https://github.com/2dust/v2rayNG): share-link parsers ported from its `fmt/` package (Apache-2.0)
- [zxing](https://github.com/zxing/zxing): QR scanning
- [Material Symbols](https://fonts.google.com/material): the icons
- [Twemoji](https://github.com/jdecked/twemoji): the flags (CC-BY 4.0)

## License

MIT, see [LICENSE](LICENSE). The bundled sing-box `libbox` library is a separate component distributed under its own GPL-3.0 license.
