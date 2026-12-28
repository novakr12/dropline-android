# AGENTS.md

Architecture map for Dropline Android (`app/src/main/java/io/github/novakr12/dropline/`).

## Layout

### Protocol / engine core — `.../dropline/core/`

- `DroplineEngine` — orchestrator: ties identity, peers, discovery and transfer jobs together; single entry point used by the service and UI.
- `DroplineInbound` — receive path: accept sockets, run the handshake, write incoming files/text under `Downloads/Dropline`.
- `DroplineOutbound` — send path: connect to a peer, handshake, stream files/text with per-file and per-job progress.
- `DroplineProtocol` — framing, message types, version bytes, SAS derivation. Mirrors desktop `dropline-core`.
- `DroplineTls` — mutual TLS (1.3, falling back to 1.2 on Android 9 and older), certificate pinning, `SocketGuard` timeouts/limits.
- `SocketGuard` — socket read/write timeouts, size caps, and safe close helpers.
- `PhotoBackup` — incremental camera/media backup job to a paired desktop.
- Supporting: `DeviceIdentity`, `Models`, `NsdDiscovery` (NSD `_dropline._tcp_`), `PeerStorage`, `Updates`.

### UI layer — `.../dropline/` and `.../dropline/ui/`

- `MainActivity` — thin host: inflates the layout, wires listeners to controllers, observes engine state.
- `ui/TransferCardController` — transfer card state and progress rendering (two bars: job + current file).
- `ui/Adapters` — RecyclerView adapters for peers, transfers, and history rows.
- `ui/ContentUtils`, `ui/ClipboardUtils`, `ui/QrBitmap`, `ui/OpenReceived` — small UI-side helpers.
- `DroplineService` — foreground receiver/sender service plus completion notifications (with `BootReceiver`).
- `QrScannerActivity` — scans/pastes the desktop `dropline://pair?...` QR or URI, `host:port`.
- `ShareReceiverActivity` — Share Sheet target for files, links, and notes.
- Other activities: `SendClipboardActivity`, `SendSelectionActivity`, `SendClipboardTileService`, `OpenReceivedActivity`, `CameraPhotos`.

### Tests

- `app/src/test/java/.../` — JVM unit tests, including wire-protocol and SAS test vectors.

## Invariants

- Wire protocol bytes, message framing, and SAS test vectors must stay **identical** to desktop `dropline-core`. Never change them unilaterally; any change requires the matching desktop change and updated vectors on both sides.
- Keep `MainActivity` thin: new UI behaviour belongs in a controller (`ui/TransferCardController`, adapters) or an activity/service, not inline in `MainActivity`.
- No blocking network, crypto, or file I/O on the main thread; long work runs in the engine/service with progress reported through callbacks.
- Received content stays confined to `Downloads/Dropline`; keep `SocketGuard` limits in place on every socket.
- Secrets (keystore, passwords) never get committed; signing config comes from the four `DROPLINE_*` environment secrets.
- Run `make check` (unit tests + lint) before committing.
