# LanVox Connection Architecture & Reliability Notes

## How LanVox Connects Phones

1. **Always-On Background Mesh (`CallListenerService` + `ChatServerService`)**:
   - `CallListenerService` runs as a `connectedDevice` foreground service (`BootReceiver` / `MainActivity` / `WiFiDirectBroadcastReceiver`), ensuring TCP port `8988` (`ChatServerService`) and NSD discovery/advertising (`LocalMeshDiscovery`, `_lanvox._tcp.`) remain active even while the UI activity is closed.
2. **Dual Discovery Paths**:
   - **Wi-Fi Direct (`WiFiDirectManager`)**: Discovers P2P peers and negotiates a group (`groupOwnerIntent` left at system default `-1`), then connects peers directly on port `8988` and exchanges `PEERS:` membership.
   - **LAN / Hotspot mDNS (`LocalMeshDiscovery`)**: Uses `NsdManager` (`registerServiceInfoCallback` on API 34+, `resolveService` fallback below) to advertise and discover LanVox devices on the same Wi-Fi or mobile hotspot subnet.
3. **Network-Pinned Sockets (`NetworkBinder`)**:
   - `NetworkBinder` tracks active local Wi-Fi / Wi-Fi Direct `Network` objects via `ConnectivityManager.NetworkCallback`.
   - All outbound sockets (`ChatServerService`, `FileTransferManager`, `AudioCallService`, `VideoCallService`) bind through `NetworkBinder.createSocket(...)` so local `192.168.x.x` traffic never routes out over mobile data when a hotspot/Wi-Fi has no internet.
4. **Mutual-Nonce Handshake & Wire Protocol (`ENV|...`, `CHAL:`, `KEYX_CHAL:`, `E2E1:`, `E2EM:`)**:
   - Unchanged wire envelopes and cryptographic checks (`CryptoManager`), plus an active `10s` `PING:` cadence and `25s` dead-peer timeout in `ChatServerService`.

---

## Implemented Reliability Fixes

### P0 — Connecting & Staying Connected
- **Removed `groupOwnerIntent = 0` (`WiFiDirectManager.kt`)**: Stopped both devices from refusing Group Owner role; framework now negotiates automatically (system default `-1`).
- **Wi-Fi / P2P Network Socket Binding (`NetworkBinder.kt`, `ChatServerService.kt`, `FileTransferManager.kt`, `AudioCallService.kt`, `VideoCallService.kt`)**: Outbound TCP sockets use the tracked local Wi-Fi/P2P `Network.socketFactory`, and network transitions notify `LocalMeshDiscovery` and reconnect logic.
- **Heartbeat & Dead-Peer Detection (`ChatServerService.kt`, `ConnectionStateBus.kt` `HeartbeatEvaluator`)**: Each peer socket sets `soTimeout = 12_000`, emits `PING:<ts>` every `10s`, and closes + triggers reconnect after `25s` without RX traffic.
- **Unlimited Exponential-Backoff Reconnects & Symmetric Connect (`ChatServerService.kt`, `ConnectionStateBus.kt`)**: Outbound retries follow `2s → 4s → 8s → 16s → 30s` (capped at `30s`) while the peer remains in `PeerRegistry`. Both sides can initiate (higher-ID peer waits `6s` before dialing; lower-ID connection wins deterministic tie-breaker).
- **Pre-Discovery Location & Wi-Fi Checks (`MainActivity.kt`)**: On Android ≤ 12 (SDK ≤ 32), `startDiscoveryIfReady()` checks `LocationManager` (`Settings.ACTION_LOCATION_SOURCE_SETTINGS` CTA) and checks `WifiManager.isWifiEnabled` (`Settings.ACTION_WIFI_SETTINGS` CTA) before starting discovery.

### P1 — Automatic Recovery
- **Wi-Fi Direct `BUSY` Retries & Connect Cleanup (`WiFiDirectManager.kt`)**: Added `NO_SERVICE_REQUESTS` (`3`) to `reasonToString`, 3x retries (`1s, 2s, 3s`) on `BUSY` for discovery & connect, `stopPeerDiscovery()` before `connect()`, and single `cancelConnect()` / `removeGroup()` cleanup retry.
- **Channel Re-Initialization (`WiFiDirectManager.kt`, `MainActivity.kt`, `CallListenerService.kt`)**: Added `WifiP2pManager.ChannelListener` to re-initialize the P2P channel once on `onChannelDisconnected` and invoke `restoreConnectionState()`.
- **NSD Robustness (`LocalMeshDiscovery.kt`, `ChatServerService.kt`)**: Added a `5s` resolve watchdog, bounded retries (`2s..5s`, max 5) with stop/unregister recovery on `FAILURE_ALREADY_ACTIVE`, network-change restart, active-socket guard on `onServiceLost` (`ChatServerService.isPeerConnected`), and API 34+ `registerServiceInfoCallback`.
- **Service-Owned NSD & Mesh Listener (`CallListenerService.kt`, `MainActivity.kt`)**: Moved `LocalMeshDiscovery` ownership and `ChatServerService` lifecycle into `CallListenerService` so devices stay discoverable and reachable when `MainActivity` closes; deleted dead `ChatClient.kt`.

### P2 — Visible States & Non-Dropping Messages
- **Outgoing Message Queue & States (`PendingMessageQueue.kt`, `ChatMessage.kt`, `LanvoxDatabase.kt` v6 `MIGRATION_5_6`, `ChatRepository.kt`, `ChatServerService.kt`, `MessageAdapter.kt`, `ChatsAdapter.kt`)**: Added `QUEUED`, `SENDING`, and `FAILED(failureReason)` states. Unready keys/links queue messages in `PendingMessageQueue`, prompt handshake (`HELLO_REQ`/`KEYX`), display `"Securing connection…"` in chat headers, and flush automatically when handshake finishes.
- **Key-Changed Blocking Banners (`MainActivity.kt`, `ChatActivity.kt`, `activity_main.xml`, `activity_chat.xml`)**: Displays `"Contact's security key changed — verify to continue"` with a direct **Review** button opening `EncryptionInfoBottomSheet`.
- **Handshake Failure Retry Limiter (`HandshakeFailureLimiter` in `ConnectionStateBus.kt`, `ChatServerService.kt`)**: Verification failures close the socket to retry with a fresh nonce, capped at 3 failures per peer per 60 seconds, after which the peer enters `FAILED` and queued messages become `FAILED`.
- **Per-Peer Status Chips & Diagnostics (`ConnectionStateBus.kt`, `PeerAdapter.kt`, `MeshDiagnosticsBottomSheet.kt`)**: Shows `Discovering`, `Connecting`, `Securing`, `Connected (P2P|LAN)`, `Reconnecting (#N)`, or `Failed: <reason>` with RTT, transport, and reconnect counts in diagnostics.

### P3 — Hardening & Future-Proofing
- **Foreground-Safe Service Launch & `connectedDevice` Type (`AndroidManifest.xml`, `CallListenerService.kt`, `WiFiDirectBroadcastReceiver.kt`, `BootReceiver.kt`)**: Added `FOREGROUND_SERVICE_CONNECTED_DEVICE` and `android:foregroundServiceType="connectedDevice"` on `CallListenerService`; safe foreground service start guards around `ChatServerService`.
- **Sensible Battery Optimization Prompt (`MainActivity.kt`)**: Prompts `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` on first active Discover/Connect intent rather than cold launch.
- **`WifiManager.WifiLock` (`ChatServerService.kt`, `CallListenerService.kt`)**: Acquires `WIFI_MODE_FULL_LOW_LATENCY` (API 29+) or `WIFI_MODE_FULL_HIGH_PERF` (older) while sockets are active.
- **Bounded Socket Line Reader (`LineReaderUtil.kt`, `ChatServerService.kt`, `CallListenerService.kt`)**: Enforces a `1 MB` maximum incoming text line length (`LineTooLongException`) to prevent OOM from malformed lines.
