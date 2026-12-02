# LanVox: Connection Reliability Fix Prompt

> Copy everything below the line into your AI coding assistant (or hand it to Claude with the repo attached).

---

## Role and goal

You are a senior Android engineer (Kotlin, `android.net.wifi.p2p`, NSD/mDNS, raw TCP sockets). Work in the repo `codahabiude/LanVox` (package `com.example.wifip2pchat`, minSdk 24, target/compile SDK 34, Kotlin, no Compose).

LanVox is an offline chat/call app. Phones find each other through **Wi-Fi Direct** (`WiFiDirectManager`) or through a shared **LAN / hotspot** using NSD (`LocalMeshDiscovery`). Chat runs over TCP port 8988 in `ChatServerService`, with files on 8991, audio on 8989 and video on 8990. A challenge-response handshake and E2EE sit in `CryptoManager`.

**Goal:** make connections form quickly, stay up, recover on their own, and fail visibly instead of silently. Work through the fixes below in priority order. Do not weaken the existing cryptography or the key-change blocking.

## Ground rules

- Make the smallest change that fixes each issue. Keep the existing architecture and the wire protocol (`ENV|...`, `CHAL:`, `KEYX:`, `E2E1:`), so a build with these fixes still talks to v5.x phones.
- Every fix must compile with the existing GitHub Actions build (`./gradlew assembleDebug`). Run it and fix any errors before finishing.
- Add short log lines (`Log.d/w`) at each new decision point so a connection can be debugged from `adb logcat`.
- After each priority group, list what you changed and the file and line.
- `ChatClient.kt` is **unused dead code** (only mentioned in comments). Do not spend time on it. Delete it if nothing else references it.

---

## P0: Fixes most likely to stop phones connecting

### 1. Both phones refuse to be the group owner
`WiFiDirectManager.connectToDevice()` (about line 221) sets `groupOwnerIntent = 0` with the comment "let the system decide". Intent 0 means "I never want to be group owner". When both phones run LanVox and both use 0, negotiation can stall or fail.
**Fix:** remove the line, so the default `-1` lets the framework negotiate. Update the misleading comment.

### 2. Sockets are not bound to the right network
Nothing in the code binds sockets to a network (no `bindProcessToNetwork`, `requestNetwork` or `Network.socketFactory`). On Android, when a phone is on a hotspot or Wi-Fi with no internet, the system may send "default" traffic over mobile data, so `Socket.connect()` to `192.168.x.x` times out even though the peer is right there.
**Fix:**
- Add a small `NetworkBinder` helper that uses `ConnectivityManager.registerNetworkCallback` for `TRANSPORT_WIFI` (and the Wi-Fi Direct interface where possible), and keeps the current local `Network`.
- Open all outbound sockets through that network's `SocketFactory` (`network.socketFactory.createSocket()`) in `ChatServerService.connectToPeerInternal`, `FileTransferManager`, and the audio and video services. Fall back to a plain `Socket()` if no network is known.
- Re-run discovery and reconnects when the network changes.

### 3. Dead peers are never detected (no heartbeat, no read timeout)
Chat sockets set `keepAlive = true` but have no `soTimeout` and no ping. `PING:`/`PONG:` already exist and are answered by `MainActivity` and `CallListenerService`, but only the diagnostics screen (`MeshDiagnosticsBus`) sends a ping, on demand, so nothing checks connections automatically. A phone that leaves Wi-Fi without closing the socket stays "connected" until the OS gives up (minutes), so messages vanish into a dead socket.
**Fix:** in `ChatServerService.handleSocketLoop`, send `PING` every ~10 s per connection and treat no traffic for ~25 s as dead: close the socket and trigger the reconnect logic. Reuse the existing `MSG_TYPE_PING` / `MSG_TYPE_PONG`.

### 4. A peer found on the LAN gets only 3 connection attempts, then never again
`ChatServerService.connectToPeerInternal` uses `val attempts = if (isGroupOwnerUplink) 20 else 3`. In `MainActivity.startLocalMeshDiscovery`, only the phone with the **lower** `selfId` connects out (`PeerRegistry.selfId < peerId`), so if those 3 attempts fail (the other phone's server was not ready yet), neither phone ever tries again and the peer sits in the list forever, unconnected. NSD does not fire `onServiceFound` again.
**Fix:**
- Replace the fixed attempts with exponential backoff (2 s → 4 s → 8 s … capped at ~30 s) that keeps going while the peer is still in `PeerRegistry` and not connected.
- Let the higher-id side also connect out after a delay (for example 5–10 s with no inbound connection), and drop the duplicate socket with the same tie-break (keep the connection opened by the lower id).

### 5. Wi-Fi Direct discovery fails silently on Android 12 and below
On Android ≤ 12, `discoverPeers` returns zero peers unless **Location services** are switched on, and `startDiscoveryIfReady()` (`MainActivity.kt` about line 1131) only checks `isP2pEnabled`. Users see an empty list with no explanation.
**Fix:** before discovery, check `LocationManager.isLocationEnabled` (API 28+, `isProviderEnabled` below) on SDK ≤ 32 and show a snackbar with a button to `Settings.ACTION_LOCATION_SOURCE_SETTINGS`. Also detect Wi-Fi turned off (`WifiManager.isWifiEnabled`) and prompt the same way.

---

## P1: Make recovery automatic

### 6. Retry `discoverPeers` and `connect` on `BUSY`
`WiFiDirectManager.startDiscovery()` and `connectToDevice()` report `BUSY` (`reasonCode 2`) as a hard failure. `BUSY` is normal and usually clears in about a second.
**Fix:** retry up to 3 times with 1 s, 2 s, 3 s delays. Call `stopPeerDiscovery` before `connect()` (the platform recommends it). Add `NO_SERVICE_REQUESTS` (code 3) to `reasonToString`. If `connect` still fails, call `cancelConnect` and `removeGroup` once and retry.

### 7. Wi-Fi Direct channel is never re-created
`manager.initialize(context, mainLooper, null)` passes a null `ChannelListener`, so if the framework drops the channel (common after Wi-Fi toggles) every later call silently fails.
**Fix:** pass a `ChannelListener`; on `onChannelDisconnected`, re-initialise once and call `restoreConnectionState()`.

### 8. NSD (mDNS) robustness in `LocalMeshDiscovery`
- **A hung resolve blocks the whole queue forever.** `drainResolveQueue` sets `isResolving = true` and relies on a callback. Android sometimes never calls it back. Add a ~5 s watchdog that resets `isResolving` and moves to the next service.
- **Failures are never retried.** `onStartDiscoveryFailed` and `onRegistrationFailed` just log. Retry with a delay (2–5 s, max 5 times). On `FAILURE_ALREADY_ACTIVE` stop first, then start again.
- **Discovery does not follow the network.** Restart advertise + discover when the connected Wi-Fi network changes (use the network callback from fix #2).
- **`onServiceLost` removes live peers.** `MainActivity` (about line 1590) calls `PeerRegistry.remove(peerId)` even when the TCP socket is still open. Only remove the peer if there is no active connection to it.
- On Android 14+, prefer `NsdManager.registerServiceInfoCallback` over the deprecated `resolveService`, keeping the old path for older versions.

### 9. NSD only runs while the Main screen exists
`MainActivity.onDestroy` (line 737) calls `localMeshDiscovery?.stop()`. When the user closes the app, the phone stops advertising and discovering, so nobody on the LAN can reach it, even though `CallListenerService` keeps the process alive.
**Fix:** own `LocalMeshDiscovery` in `CallListenerService` (the foreground service), and let `MainActivity` only observe. Also make sure `ChatServerService` is started from that service, so the server socket is up with the app closed.

---

## P2: Make failures visible (no more silent drops)

### 10. Messages disappear with only a log line
`ChatServerService` returns after a log line when there is no peer key (`~line 733`: "Cannot broadcast — no peer public keys registered yet") or the key is blocked (`~line 676`). The sender sees a normal sent message that never arrives.
**Fix:**
- Give each outgoing message a state: `SENDING → SENT → DELIVERED → READ` plus `QUEUED` and `FAILED(reason)` (reuse the existing ACK/READ types).
- If the key handshake is not finished, **queue** the message, re-send `HELLO_REQ` to trigger the challenge-response, and flush the queue when `onPeerHandshakeReady` fires. Show "Securing connection…" in the chat header.
- If the key is blocked, show a clear banner ("Contact's security key changed — verify to continue") that opens the existing `EncryptionInfoBottomSheet`.

### 11. Handshake failures give no retry
When a signed HELLO or KEYX fails verification, the code logs "rejecting" and gives up. One lost line or an expired nonce (`CHALLENGE_TTL_MS` = 5 min) leaves the pair permanently unauthenticated.
**Fix:** on verification failure, close the socket and let the reconnect logic (fix #4) start a fresh handshake, with a limit of 3 tries per peer per minute. Do not loosen the signature or key checks.

### 12. Clear connection status in the UI
Show one status chip per peer: `Discovering / Connecting / Securing / Connected (P2P | LAN) / Reconnecting / Failed: <reason>`. Reuse `MeshDiagnosticsBottomSheet` for details (last PING round trip, transport, reconnect count).

---

## P3: Hardening and future-proofing

- `ChatServerService` is a plain service with no `startForeground` (only `CallListenerService` is foreground). Calling `startService` from a background broadcast can throw on Android 8+. Wrap it in try/catch and start through the foreground listener instead.
- Add `android:foregroundServiceType="connectedDevice"` (and the matching permission) to `CallListenerService`; `dataSync` is time-limited from Android 15 and `BOOT_COMPLETED` cannot start it there. This matters if `targetSdk` goes to 35.
- Request `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` at a sensible moment and explain why, since Doze kills idle sockets.
- Hold a `WifiManager.WifiLock` (`WIFI_MODE_FULL_HIGH_PERF`, or `LOW_LATENCY` on API 29+) while a chat session or call is active.
- Read lines with a maximum length (for example 1 MB) so a huge or malformed `AVATAR:` / file line cannot cause an out-of-memory crash.

---

## Test plan (please run and report)

Using at least two real Android phones (one Android ≤ 12 and one Android 13+ if possible):

1. **Wi-Fi Direct:** both on LanVox, tap Discover on both, connect, send text, a voice note and a file. Repeat 10 times; count failures.
2. **Hotspot LAN:** phone A shares its hotspot, phone B joins it (no internet), both open LanVox. Peers should appear and connect within ~10 s with **mobile data on and off**.
3. **Kill test:** switch phone B's Wi-Fi off mid-chat. Phone A must show "Reconnecting" within ~25 s. Switch it back on; the chat should resume without restarting the app.
4. **Closed app:** close LanVox on phone B, send from phone A. The message should arrive (or be queued and delivered when B comes back).
5. **Location off (Android ≤ 12):** discovery should show the prompt instead of an empty list.
6. **Unit tests:** keep existing tests green and add tests for the backoff schedule, heartbeat timeout and message queue states.

## Deliverable

Open one pull request (or one commit per priority group) with:
- the code changes,
- a short `CONNECTION_NOTES.md` explaining the connection flow and each fix,
- a passing `./gradlew assembleDebug` and `./gradlew test`.

If something here conflicts with what you find in the code, trust the code, explain the difference, and choose the safest option.
