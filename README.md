# Dropline Android

Native Android companion app for [Dropline](https://github.com/novakr12/dropline). Shares files, clipboard text, links, and notes with your desktop over LAN and Tailscale using mutual-TLS 1.3.

## Features

- Scan the desktop pairing QR code (`dropline://pair?...`) or paste a URI / `host:port`
- Android Share Sheet target (`Share → Dropline`) for files, links, and notes
- Automatic LAN discovery (NSD `_dropline._tcp.`) with Tailscale fallback
- Background receiver foreground service saving files to `Downloads/Dropline`
- Monochrome dark UI matching Dropline desktop

## Build

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`

## License

AGPL-3.0-or-later
