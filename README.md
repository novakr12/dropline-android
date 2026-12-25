# Dropline Android

Native Android companion app for [Dropline](https://github.com/novakr12/dropline). Shares files, clipboard text, links, and notes with your desktop over LAN and Tailscale using mutual TLS (1.3, or 1.2 on Android 9 and older).

## Features

- Scan the desktop pairing QR code (`dropline://pair?...`) or paste a URI / `host:port`
- Android Share Sheet target (`Share → Dropline`) for files, links, and notes
- Automatic LAN discovery (NSD `_dropline._tcp.`) with Tailscale fallback
- Works over other VPNs such as WireGuard: pair once using the desktop's VPN address and Dropline remembers it
- Photo backup: press **Back up now** to copy new photos and videos to a paired computer over Wi-Fi. Only the camera folder by default, press **Folders** to add screenshots, WhatsApp and others
- Progress notifications while sending, receiving and backing up
- Background receiver foreground service saving files to `Downloads/Dropline`
- Monochrome dark UI matching Dropline desktop

## Build

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`

## Signing

Release builds in GitHub Actions require four repository secrets:

- `DROPLINE_KEYSTORE_BASE64`: base64-encoded release keystore (`base64 -w0 release.keystore`)
- `DROPLINE_KEYSTORE_PASSWORD`: keystore password
- `DROPLINE_KEY_ALIAS`: key alias inside the keystore
- `DROPLINE_KEY_PASSWORD`: key password

Generate a keystore locally with:

```bash
keytool -genkeypair -v -keystore release.keystore -alias dropline -keyalg RSA -keysize 2048 -validity 10000
```

## License

AGPL-3.0-or-later
