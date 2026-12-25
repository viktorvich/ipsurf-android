<p align="center"><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_art.webp" width="88" alt="IPSurf"></p>

# IPSurf for Android

[Русский](README.ru.md) · [ipsurf.org](https://ipsurf.org/en/) · [iPhone](https://github.com/viktorvich/ip-browser) · [Mac](https://github.com/viktorvich/ipsurf-mac) · [v0.5.6](https://github.com/viktorvich/ipsurf-android/releases/tag/v0.5.6)

A GeckoView browser for ARM64 phones running Android 10 or later. IPSurf connects inside the browser, leaving Android’s VPN slot available to other apps.

[Download APK 0.5.6 (20)](https://ipsurf.org/download/ipsurf-android-0.5.6.apk) · [Changelog](CHANGELOG.md) · [Privacy](docs/PRIVACY.md)

## Quick start

1. Download the APK, verify the checksum and signing certificate, then approve installation from the selected source if prompted.
2. Add a server using a key, QR code or subscription. You can also configure your own Debian or Ubuntu VPS from the app.
3. Pick the server for your profile. Tap the shield in the address bar to inspect the connection. If the server is unavailable, the page waits. Only the Direct profile uses the device’s connection without an IPSurf server.

```sh
echo "efa195ea898db3ca783c05021b7d43640e3bcac4682c525075f1843f655118dc  ipsurf-android-0.5.6.apk" | sha256sum -c -
apksigner verify --print-certs ipsurf-android-0.5.6.apk
```

Signing certificate SHA-256 · `893f17ffc3021063ad9d2acf57b32b1d6196e203df1402365d780be6836ccab2`

## Profiles and servers

A profile keeps its tabs, history and site data. Several profiles can share a server. Switching servers keeps your sign-ins in the profile. IPSurf warns you that sites may see a different IP address and country.

In a server profile, IPSurf checks the exit IP before opening a page. An IPSurf server can offer Hysteria 2 over UDP and XHTTP over TCP. If a connection leads to a different exit, the browser leaves it out. If no verified connection is available, browsing waits for the server to recover.

Choose **Direct** to browse with the device’s usual network address. Other apps keep their own network settings.

## Keys and subscriptions

Scan a QR code, paste an IPSurf key or import an HTTPS subscription. Without a verified server, the app asks before contacting the provider directly. A direct request reveals your network address to that provider. Each document is limited to 500 accepted entries. Connections to one server can appear together.

Treat keys and subscription URLs like passwords. Keep them out of issue reports and screenshots.

## Permissions and updates

IPSurf uses internet access and network state for connections and the camera to scan QR codes. In-app updates use the package installation request and an app-defined permission for installer status. IPSurf checks the signed feed, file digest and signing certificate. Installation requires confirmation.

The built-in test shows the IP and time zone a test page can observe. The flag follows the most frequent country among at least three responses, with a unique lead and at least two matching votes. Google’s result is shown separately. If sources return a country without a time zone, the browser may use a default zone for that country. It can differ from the server’s actual location.

## Build from source

Use JDK 17, Android SDK 37.2, Build Tools 37.0.0, NDK 28.2.13676358, Go 1.27.4 and Python 3. The sibling Mac checkout at `v0.2.24` supplies the matching server installer. Set ANDROID_HOME, ANDROID_NDK_HOME, JAVA_HOME and TMPDIR. Sign the release APK with your own key.

```sh
git clone --branch v0.2.24 --depth 1 https://github.com/viktorvich/ipsurf-mac.git ../ipsurf-mac
tools/prepare-server.sh ../ipsurf-mac
tools/build-core.sh
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
```

[Architecture](docs/ARCHITECTURE.md) · [Testing](docs/TESTING.md) · [Routing limits](docs/LEAKS.md) · [GeckoView](docs/GECKO.md) · [License / Лицензия](LICENSE)

GeckoView · libXray · JSch · Bouncy Castle · ZXing Core
