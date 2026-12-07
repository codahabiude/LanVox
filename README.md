# LanVox

Offline peer-to-peer chat, voice notes, compressed media sharing, and audio/video calling for Android over **Wi-Fi Direct** and **local Wi-Fi / Mobile Hotspot mDNS (`NSD`)** — with no internet connection, router account, or central server required.

Requires Android 7.0 (API 24) or newer.

## Highlights

- **Direct P2P Discovery**: Combines Wi-Fi Direct (`WiFiDirectManager`) with local LAN/Hotspot mDNS (`LocalMeshDiscovery`, `_lanvox._tcp.`) and `NetworkBinder` socket pinning so local traffic never routes over mobile data.
- **1:1 & Group Mesh Chat**: Symmetric `ChatServerService` (port `8988`) connects peers directly, supports multi-peer group broadcasts (`*`), per-message deduplication (`MID:`), delivery/read receipts (`ACK:`/`READ:`), quote-replies, message editing, pinning, disappearing message timers, emoji reactions, polls, and quick-reply templates.
- **Standby Reception**: `CallListenerService` (`connectedDevice` foreground service, restarted by `BootReceiver`) keeps discovery and TCP listeners alive while the app is closed.
- **Voice Notes & Compressed Media**: Records speech-tuned Opus/OGG (API 29+) or HE-AAC/AAC (16 kHz mono) voice notes (`VoiceNoteManager`), compresses gallery videos via Media3 `Transformer` (`1.4.1`, H.264/AAC), scales photos with EXIF GPS stripping (`WebP`/`JPEG`), and re-encodes large audio (`MediaCodec` AAC) before encryption, with configurable **Data saver / Balanced / Original** presets and live bubble cancellation.
- **Audio & Video Calling**: WebRTC (`io.github.webrtc-sdk:android`) Opus calls with SDP optimization (`useinbandfec=1`, `usedtx=1`, `ptime=20`) and `getStats` adaptive quality scaling (`AdaptiveCallQualityController`), plus WebRTC H.264/VP8 video calling (`rtc_v1`) and automatic fallback to Camera2 JPEG-over-TCP (`LVV2`, port `8990`) for older builds.
- **End-to-End & At-Rest Encryption**:
  - Hardware-backed `AndroidKeyStore` AES-256-GCM master key (`CryptoManager`), ECDH P-256 + HKDF-SHA256 pairwise (`E2E1:`) and ECDSA-signed broadcast (`E2EM:`) encryption with persisted replay defense.
  - Purpose-separated ECDSA labels (`LANVOX-SIG-HANDSHAKE-V1`, `LANVOX-SIG-GROUP-V1`, `LANVOX-SIG-FILE-V1`) and dual-nonce challenge-response handshakes (`CHAL:`/`KEYX_CHAL:`).
  - Nonce + ECDSA authenticated binary file server/relay (port `8991`) with streaming 64 KB AES-256-GCM chunk encryption (`LVXE1`).
  - Peer-authenticated directional-key call signaling (`8989`, `E2ES:`) and video frames (`8990`, `LVV2`), plus WebRTC DTLS-SRTP media.
  - Local Room database (`LanvoxDatabase` v6), avatars (`LVXB1`), and profile prefs encrypted at rest (`allowBackup="false"`), plus 60-digit Safety Number verification (`EncryptionInfoBottomSheet`).
  - *Transparency notes*: Peer display names, node IDs, and connection/routing headers (`ENV|...`, `PEERS:...`, `PING:`, `TYPING:`) travel unencrypted; long-term ECDH chat keys do not provide forward secrecy.

## Build & Test

### Debug APK

```bash
gradle assembleDebug
```

*(Use `./gradlew assembleDebug` in a standard Android Studio checkout.)*

### Unit Tests

```bash
gradle :app:testDebugUnitTest
```

### Install on Connected Devices

```bash
gradle installDebug
```

### CI Signing (GitHub Actions)

`.github/workflows/build-apk.yml` runs `:app:testDebugUnitTest` and `assembleDebug` on pushes and `v*` tags. To sign CI APKs consistently across updates, configure repository secrets `LANVOX_KEYSTORE_BASE64`, `LANVOX_KEYSTORE_PASSWORD`, `LANVOX_KEY_ALIAS`, and `LANVOX_KEY_PASSWORD` (otherwise CI generates a temporary debug keystore).

## App Structure

```
app/src/main/java/com/example/wifip2pchat/
├── Constants.kt                    — Ports (8988–8991), codec/file limits & envelope prefixes
├── CryptoManager.kt                — AndroidKeyStore vault, ECDH P-256 + HKDF-SHA256, AES-GCM & Safety Numbers
├── DeviceIdentity.kt               — Persistent node ID, encrypted profile name/bio, presence & IP resolver
├── AvatarManager.kt                — Downscaled circular avatar storage, Base64 sync & StateFlow updates
├── Envelope.kt                     — Wire envelope (`ENV|...|MID:<id>:<payload>`) parser & builder
├── PeerRegistry.kt                 — Multi-peer membership, presence, bio & IP registry
├── LocalMeshDiscovery.kt           — LAN / Hotspot mDNS (`NSD`) discovery, API 34+ callbacks & retry watchdog
├── NetworkBinder.kt                — Tracks local Wi-Fi / P2P Network and binds outbound TCP sockets
├── ConnectionStateBus.kt           — Per-peer link states, backoff schedule, heartbeat & handshake limiter
├── PendingMessageQueue.kt          — Queues messages during handshakes and flushes when ready
├── LineReaderUtil.kt               — Bounded UTF-8 socket line reader (1 MB limit)
├── WiFiDirectManager.kt            — Wi-Fi Direct lifecycle, BUSY retries & channel recovery
├── WiFiDirectBroadcastReceiver.kt  — Wi-Fi Direct system broadcast receiver
├── ChatServerService.kt            — Multi-peer TCP mesh service (8988), heartbeat & deduplication
├── FileTransferManager.kt          — Authenticated TCP file server/relay (8991) & FileProvider helper
├── FileTransferTracker.kt          — Live compression, cancellation & multi-peer transfer StateFlow
├── MediaQualityPrefs.kt            — Data saver / Balanced / Original presets & size estimator
├── MediaCompressor.kt              — Pre-encryption Media3 Transformer video, EXIF photo & AAC compression
├── AttachmentConfirmHelper.kt      — Pre-send size/quality confirmation dialog
├── CallListenerService.kt          — connectedDevice foreground service owning discovery & standby alerts
├── BootReceiver.kt                 — Restarts CallListenerService after boot or package update
├── LastSession.kt                  — Persists recent peer/role session metadata
├── ChatMessage.kt                  — Domain message model, replies, reactions, polls & receipt states
├── PollModels.kt                   — Poll serialization & deterministic multi-peer vote updates
├── ChatMessageEntity.kt            — Room @Entity ("messages")
├── ChatMessageDao.kt               — Room @Dao reactive Flow & suspend queries
├── LanvoxDatabase.kt               — Room @Database v6 ("lanvox_room_chat.db") with v1→v6 migrations
├── ChatRepository.kt               — Repository layer, encrypted fields, receipts & thread mutations
├── ChatBus.kt                      — Foreground thread, incoming message & typing indicator bus
├── VoiceNoteManager.kt             — Opus/OGG & HE-AAC/AAC recorder + single-track MediaPlayer manager
├── EphemeralPrefs.kt               — Per-thread disappearing-messages TTL preferences
├── QuickReplyPrefs.kt              — Encrypted custom quick-reply template storage
├── QuickReplyStripHelper.kt        — Collapsible composer quick-reply strip controller
├── NudgeManager.kt                 — Peer nudge haptics, tone & standby alert helper
├── MeshDiagnosticsBus.kt           — Live per-peer RTT (`PING:`/`PONG:`) latency tracker
├── CallSessionBus.kt               — Shared call state, monotonic elapsed timer, mute & AudioFocus
├── SdpMediaOptimizer.kt            — Opus SDP bitrate/FEC/DTX/ptime optimizer
├── AdaptiveCallQualityController.kt — Hysteresis controller stepping call audio/video tiers on getStats
├── WebRtcAudioCallManager.kt       — WebRTC PeerConnection (Opus audio + H.264/VP8 video) & stats poller
├── AudioCallService.kt             — Microphone/Camera foreground service for WebRTC A/V calls
├── VideoCallService.kt             — Legacy fallback video service (Camera2 + encrypted LVV2 JPEG stream)
├── AudioCallActivity.kt            — 1:1 audio call screen with floating timer & call logging
├── VideoCallActivity.kt            — 1:1 video call screen (WebRTC + LVV2 fallback), PiP & call logging
├── IncomingCallActivity.kt         — Incoming call screen with accept/decline handling
├── MainActivity.kt                 — Main HUD, peer discovery trigger, inline mesh chat & 1:1 call routing
├── MainActionsBottomSheet.kt       — 3-line menu bottom sheet (profile, keys, polls, media, quality, About, clear)
├── AboutBottomSheet.kt             — App version, offline P2P overview, device specs & info copy sheet
├── EncryptionInfoBottomSheet.kt    — Encryption overview, key fingerprint & 60-digit Safety Number verifier
├── ProfileBottomSheet.kt           — Profile editor (Photo Picker avatar, display name, status & bio)
├── PollCreatorDialog.kt            — Live poll composer dialog
├── MediaGalleryBottomSheet.kt      — Thread media/voice/docs gallery bottom sheet
├── MeshDiagnosticsBottomSheet.kt   — Node/IP telemetry & live per-peer RTT diagnostics
├── MessageActionBottomSheet.kt     — Message reaction & action sheet
├── PeerPickerBottomSheet.kt        — Peer discovery sheet with RadarView & connect/call actions
├── ChatFeatureActions.kt           — Clipboard copy, starred filter, quote scroll & forwarding helpers
├── ChatsActivity.kt                — Conversations list with unread counts, typing previews & status ticks
├── ChatsAdapter.kt                 — RecyclerView adapter for conversations
├── ChatActivity.kt                 — Per-contact / Group thread screen
├── PeerAdapter.kt                  — RecyclerView adapter for discovered/connected peers
├── MessageAdapter.kt               — RecyclerView adapter for chat bubbles, polls, voice notes & transfers
├── ChatSearchHelper.kt             — Live message search by text, sender, file, or timestamp
├── MessageSwipeHelper.kt           — Swipe-right to reply & swipe-left to delete (with Undo)
├── GlassEffects.kt                 — Blur & glow view effects
├── OnboardingActivity.kt           — First-launch walkthrough
├── OnboardingAdapter.kt            — ViewPager2 adapter for onboarding pages
├── CallRingtoneManager.kt          — System ringtone & vibration controller
├── RadarView.kt                    — Animated peer-discovery radar view
└── SplashActivity.kt               — Launch screen
```

## Permissions

- **Discovery**: `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `NEARBY_WIFI_DEVICES` (Android 13+), `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` (Android 7–12).
- **Networking & Background**: `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **Media & Alerts**: `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `CAMERA`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `VIBRATE`.

## Tech Stack

- **Language & Build**: Kotlin, AGP 9.1.1, Gradle 9.3.1, KSP 2.3.5, ViewBinding (`minSdk 24`, `compileSdk 34`, `targetSdk 34`)
- **Storage**: AndroidX Room `2.7.1` (schema v6) with AES-256-GCM at-rest encryption
- **Media & Calls**: WebRTC (`io.github.webrtc-sdk:android:137.7151.01`), Media3 `Transformer` `1.4.1`, `ExifInterface` `1.3.7`
- **UI**: Material Components `1.11.0`, `RecyclerView`, `BottomSheetDialog`, `Space Grotesk`, `Plus Jakarta Sans`, `JetBrains Mono`

## License

MIT
