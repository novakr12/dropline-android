<p align="center">
  <img src="screenshots/logo.svg" width="96" alt="Dropline Android logo">
</p>

<h1 align="center">Dropline Android</h1>

Native Android companion app for [Dropline](https://github.com/novakr12/dropline). Shares files, clipboard text, links, and notes with your desktop over LAN and Tailscale using mutual TLS (1.3, or 1.2 on Android 9 and older).

<p align="center">
  <img src="screenshots/devices.png" width="300" alt="Dropline on a phone, sending 100 files to a computer">
</p>

## Features

- Scan the desktop pairing QR code (`dropline://pair?...`) or paste a URI / `host:port`
- Android Share Sheet target (`Share → Dropline`) for files, links, and notes
- Send text to your computer's clipboard: select it and pick **Dropline** in the menu, or copy it and press **Send clipboard** on the Dropline notification or in Quick Settings. If several computers are online, Dropline asks which one
- Automatic LAN discovery (NSD `_dropline._tcp.`) with Tailscale fallback
- Works over other VPNs such as WireGuard: pair once using the desktop's VPN address and Dropline remembers it
- Photo backup: press **Back up now** to copy new photos and videos to a paired computer over Wi-Fi. Only the camera folder by default, press **Folders** to add screenshots, WhatsApp and others
- Two progress bars when several files or photos are on the way: one for the whole job and one for the current file
- Progress notifications while sending, receiving and backing up
- Background receiver foreground service saving files to `Downloads/Dropline`, or pick a custom folder per transfer with **Save to…** when auto-accept is off
- Expandable full clipboard text with one-tap **Copy** in the Activity tab
- Tells you when a new version is out: asks GitHub at most once a day when you open the app, and you can turn it off in settings
- Monochrome dark UI matching Dropline desktop

## Build

```bash
make check          # unit tests + lintDebug
make android-test   # Espresso instrumented tests on a connected device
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
