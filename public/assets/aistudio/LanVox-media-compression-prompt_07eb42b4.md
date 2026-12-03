# LanVox: Sound and Video Compression Prompt

> Copy everything below the line into your AI coding assistant (or hand it to Claude with the repo attached).

---

## Role and goal

You are a senior Android engineer experienced with `MediaCodec`, Media3 Transformer, `MediaRecorder` and WebRTC. Work in the repo `codahabiude/LanVox` (package `com.example.wifip2pchat`, minSdk 24, target/compile SDK 34, Kotlin, no Compose).

LanVox is an offline chat/call app on Wi-Fi Direct and LAN links. Those links are fast when strong but drop sharply at range, so **less data means calls that survive and files that finish**.

**Goal:** make sound and video use far less bandwidth, storage and battery, without ruining quality and without breaking encryption, old versions or the existing UI. Measure everything. Do not guess.

## What the code does today (verified by reading it)

| Area | Where | Today |
| --- | --- | --- |
| Voice notes | `VoiceNoteManager.kt` ~lines 220–235 | `MediaRecorder`, MPEG-4 / AAC, 22.05 kHz, 64 kbps, max 180 s (`.m4a`). Already compressed but not tuned for speech. |
| Audio calls | `AudioCallService.kt`, `WebRtcAudioCallManager.kt` | WebRTC `PeerConnection` with Opus. Already efficient; codec settings are left at defaults. |
| Video calls | `VideoCallService.kt` (Camera2, `ImageFormat.JPEG` ~line 551), `VideoCallActivity.kt`, `Constants.kt` | **Every frame is a separate JPEG** sent over TCP, 640×480 at 15 fps. `Constants.kt` itself notes frames of 50–250 KB, so roughly **6–30 Mbps**. No inter-frame compression, no adaptive bitrate. |
| Sending files | `MainActivity.kt` (`filePickerLauncher` ~line 439), `FileTransferManager.kt`, `Constants.MAX_FILE_TRANSFER_BYTES` (250 MB) | Files are sent **as picked**. Photos and videos from the camera (often 5–50 MB, even hundreds of MB for video) go uncompressed. |
| Dependencies | `app/build.gradle.kts` | WebRTC (`io.github.webrtc-sdk:android`) is already included. No Media3. |

## Ground rules

- **Compress before you encrypt.** Encrypted data does not compress, so every transform runs on the plaintext, then the existing encryption and transfer code takes over. Do not touch `CryptoManager` or the wire envelope.
- **Stay compatible with v5.x phones.** Receivers must be able to play whatever you send (standard MP4/H.264/AAC, JPEG/WebP). If a feature needs both phones to support something new (such as a new call codec), negotiate it and fall back to the current behaviour.
- **User choice.** Compression for attachments is a clear option, not a surprise: the picker shows **Original / Compressed** with the estimated size, defaulting to Compressed for photos and videos, and never for documents or zips.
- **Never block the UI thread.** Show progress and let the user cancel. Delete temporary files in all cases (success, fail, cancel).
- **Budget the battery.** Prefer hardware encoders (`MediaCodec`). Avoid keeping the CPU busy during calls.
- Keep changes small and reviewable. After each part, list what changed with file and line.

---

## Part 1: Sound

### 1.1 Voice notes (`VoiceNoteManager.kt`)
- Speech does not need 22 kHz or 64 kbps. Switch the recorder to **16 kHz mono, 24–32 kbps AAC** (use the HE-AAC profile if the device supports it through `MediaCodecList`; otherwise keep plain AAC).
- Optionally record **Opus in an OGG container** on Android 10+ (`MediaRecorder.OutputFormat.OGG` with `AudioEncoder.OPUS`), with automatic fallback to AAC on older phones. Keep the file extension and the stored MIME type correct so the player and receivers still work.
- Keep the 180 s limit. Keep the waveform/amplitude code working.
- **Acceptance:** a 60 s note is at least **45% smaller** than today, and speech is still clearly understandable on phone speakers.

### 1.2 Audio calls (WebRTC Opus, `WebRtcAudioCallManager.kt`)
- Tune Opus for voice over a local link: `maxaveragebitrate` about 24–32 kbps, `useinbandfec=1`, `usedtx=1` (silence suppression), `ptime` 20 ms, mono. Apply it by adjusting the SDP (the codec `fmtp` line) before `setLocalDescription`/`setRemoteDescription`, on both offer and answer.
- Add a simple **quality fallback**: if packet loss or round-trip time (from `PeerConnection.getStats`) is bad for several seconds, lower the Opus bitrate; raise it again when it recovers.
- **Acceptance:** log the real audio bitrate from WebRTC stats during a 2-minute call before and after, and report both numbers.

### 1.3 Shared audio files
- When the user sends a large audio file (WAV, or an AAC/MP3 over about 2 MB), offer **Compressed** by re-encoding to AAC 64 kbps through `MediaCodec`. Small or already compact files are sent as they are.

---

## Part 2: Video and images

### 2.1 Video calls: replace "JPEG per frame" (`VideoCallService.kt`)
Pick **one** approach after reading the code, and explain your choice in the notes:

- **Option A (recommended): WebRTC video.** Add a video track to the same `PeerConnection` that already carries audio (H.264 or VP8, hardware-accelerated when available, with built-in bitrate adaptation and congestion control). Reuse the existing call signalling. Target 480p, 15–24 fps, start at about 400–600 kbps and let WebRTC adapt up to about 1.2 Mbps.
- **Option B: `MediaCodec` H.264 over the existing TCP stream.** Encode with a surface-input encoder at about 500 kbps (`Constants.VIDEO_BITRATE` already says 500_000 but nothing enforces it), I-frame every 2 s, and send NAL units. You must handle keyframe requests and late joiners.

Either way:
- Keep the **old JPEG path as a fallback** for a peer on an older version. Detect support through the call handshake (a capability flag in the call request/accept) and do not break calls between versions.
- Add a quality fallback that lowers resolution and fps when the link is poor.
- **Acceptance:** with the same camera and scene, measure bytes per second sent in a 60 s call before and after. Expect at least a **10× reduction**. Report real numbers.

### 2.2 Sending videos from the gallery (`FileTransferManager` / picker flow)
- Add **androidx.media3:media3-transformer** (pin an exact, current stable version) and transcode picked videos to **H.264 + AAC MP4**, max **720p** (480p option), about **1.5–2.5 Mbps** video and 96 kbps audio, keeping orientation and audio.
- Show a progress dialog with a **Cancel** button. If the transcode result is not smaller than the original, send the original.
- Respect `MAX_FILE_TRANSFER_BYTES` after compression, so a big video that becomes small enough can now be sent.
- **Acceptance:** a 1-minute phone video (for example 100+ MB) comes out about **10–30 MB** and plays on a second phone.

### 2.3 Photos
- Before sending a photo, scale the long edge to **1600 px** (2048 px option for "high quality"), apply EXIF orientation, and write **JPEG (or WebP lossy on API 30+) at quality about 80**. Strip location EXIF data (privacy). Keep transparent PNGs and screenshots as PNG only when needed.
- Reuse the thumbnail and decode code already in `MessageAdapter` (`decodeSampledBitmap`) so receiving stays fast and memory-safe.
- **Acceptance:** a typical 4–8 MB camera photo becomes under about 500 KB with no visible loss on a phone screen.

---

## Part 3: UI and settings

- In the attach flow, show for each photo or video: original size, estimated compressed size, and a switch **Send original**. Add a setting **Media quality: Data saver / Balanced / Original** (default Balanced) used for the defaults above.
- Show "Compressing… 45%" in the chat bubble while a transform runs, and let the user cancel from there.
- Add Swahili-ready string resources for every new label (no hard-coded text).

## Part 4: Verification

- Add unit tests for pure logic: the size-estimate and "send original if not smaller" rule, the Opus SDP editing, and the quality-fallback thresholds.
- Run `./gradlew assembleDebug` and `./gradlew :app:testDebugUnitTest`. Both must pass in CI (`.github/workflows/build-apk.yml`).
- Write a short `MEDIA_NOTES.md` with a **before/after table**: voice note size, call audio kbps, call video bytes per second, photo size, video size. Use numbers you measured, not estimates.
- Test on at least two real phones: a video call over Wi-Fi Direct at close range and at about 10 m, sending a 100 MB video and a 6 MB photo, and a call between a new build and a v5.4 build to confirm the fallback works.

## Deliverable

One pull request, or one commit per part, containing the code, the notes file, and passing builds. If something here conflicts with what you find in the code, trust the code, say what is different, and choose the safest option.
