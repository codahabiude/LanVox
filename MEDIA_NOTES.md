# LanVox Sound, Video & Image Compression Notes

## 1. Video Call Architecture Choice: Option A (WebRTC Video + v5.x Legacy Fallback)

We implemented **Option A: WebRTC video inside `AudioCallService` (`WebRtcAudioCallManager`)**, paired with automatic capability detection for backward compatibility with LanVox v5.x builds:

- **Why Option A over Option B (`MediaCodec` NAL units over TCP `8990`):**
  1. WebRTC `PeerConnection` already handles hardware-backed `H.264`/`VP8` encoding/decoding (`DefaultVideoEncoderFactory` / `DefaultVideoDecoderFactory` sharing a single root `EglBase`), RTP packetization, keyframe recovery (PLI/FIR), jitter buffering, and Google Congestion Control (GCC) bitrate adaptation without inventing a custom NAL framing or keyframe-request protocol over TCP.
  2. Audio and video share the existing DTLS-SRTP transport and peer-authenticated ECDH/HKDF-SHA256 signaling tunnel (`AudioCallService`, port `8989`, `E2ES:`).
  3. **Backward compatibility with v5.x phones:** `DeviceIdentity.buildProfilePayload` advertises `"videoCaps":"rtc_v1"`, and `CallListenerService` negotiates `"video|rtc_v1"` on `CALL_ACCEPT` while keeping the wire `CALL_REQ:video|<localIp>` format unchanged. If the remote peer lacks `rtc_v1`, `VideoCallActivity` automatically launches the legacy encrypted Camera2 JPEG-over-TCP stream (`VideoCallService` on port `8990`, `LVV2`) alongside `AudioCallService`.

---

## 2. Implemented Optimization Summary

| Area | Component | Configuration & Behavior |
| --- | --- | --- |
| **Voice Notes** | `VoiceNoteManager.kt` | Probed via `MediaCodecList`: prefers **Opus/OGG** (`16 kHz`, mono, `24 kbps`, `.ogg`, `audio/ogg`) on Android 10+ (API 29+), falling back to **HE-AAC/M4A** (`16 kHz`, mono, `24 kbps`) or **AAC-LC/M4A** (`16 kHz`, mono, `28 kbps`). Retains 180 s cap and live amplitude readout. |
| **Audio Calls** | `SdpMediaOptimizer.kt`, `WebRtcAudioCallManager.kt` | Rewrites Opus `fmtp` before `setLocalDescription`/`setRemoteDescription` on both offers and answers: `maxaveragebitrate` (14–32 kbps, default `28000` / tier `24000`), `useinbandfec=1`, `usedtx=1`, `stereo=0`, `sprop-stereo=0`, `a=ptime:20`. Polls `PeerConnection.getStats` every 2 s (`LanVoxMediaStats`). |
| **Video Calls** | `WebRtcAudioCallManager.kt`, `AdaptiveCallQualityController.kt`, `VideoCallActivity.kt`, `AudioCallService.kt` | Camera2 capturer inside WebRTC track targeting `480p @ 20–24 fps` (`550 kbps` Balanced / `1.2 Mbps` Optimal), stepping down via hysteresis (`degrade=2`, `recover=4`) to `360p @ 15 fps (350 kbps)` and `240p @ 12 fps (180 kbps)` on sustained loss (`>= 4%`) or RTT (`>= 180 ms`), and keeping `LVV2` JPEG fallback for v5.x peers. |
| **Gallery Videos** | `MediaCompressor.kt` (`Media3 Transformer 1.4.1`) | Transcodes picked videos on plaintext before `FileTransferManager` encryption: **H.264 + AAC `.mp4`**, max `720p` (`~2.0 Mbps`, `96 kbps` audio in Balanced; `480p`, `~1.1 Mbps` in Data saver), keeping orientation & audio, cancellable `0–100%` bubble progress, enforces `250 MB` limit *after* compression, falls back to original if compressed `>=` original. |
| **Photos** | `MediaCompressor.kt` (`ExifInterface` + `Bitmap`) | Reads EXIF orientation, computes power-of-2 `inSampleSize`, applies orientation matrix, scales long edge (`1080 px` Data saver / `1600 px` Balanced / `2048 px` Original), strips GPS/location EXIF data, writes **WebP lossy (API 30+)** or **JPEG** at quality `75/80/85` (preserving PNG only when actual non-opaque alpha exists). Receiver thumbnails continue using `MessageAdapter.decodeSampledBitmap`. |
| **Shared Audio Files** | `MediaCompressor.kt` | WAV files (any size) and MP3/M4A/AAC/FLAC `> 2 MB` offer re-encoding via `MediaExtractor` + `MediaCodec` + `MediaMuxer` to **AAC `.m4a` (`64 kbps` Balanced / `48 kbps` Data saver)**; small/compact audio sends as picked. |
| **UI & Presets** | `MediaQualityPrefs.kt`, `AttachmentConfirmHelper.kt`, `MainActionsBottomSheet.kt`, `MessageAdapter.kt` | **Media quality** preset (`Data saver` / `Balanced` / `Original`, default Balanced), pre-send confirmation sheet with original size, estimated compressed size, and **Send original** toggle (bypassed for docs/zips/GIFs/SVGs/small audio), live `"Compressing… XX%"` + **Cancel** inside chat bubbles, and full English + Swahili (`values-sw`) strings. |

---

## 3. Before / After Table & Verification Status

> **Environment Limitation Notice:** This repository was built and verified inside an automated Linux build container with **no Android emulator, no ADB, and no physical Android phones**. In accordance with strict honesty rules, **no device runtime measurements were fabricated**. Below are the theoretical/design targets verified by JVM unit tests alongside the exact physical-device benchmarks that still need to be recorded on two real Android devices.

| Metric | Before (v5.x / Prior Commit) | After (Design & Code Target) | Real-Device Measurement Status |
| --- | --- | --- | --- |
| **60 s Voice Note Size** | `MediaRecorder` AAC `22.05 kHz` `64 kbps` (~480 KB/min raw AAC payload + container) | Opus/OGG or HE-AAC `16 kHz` mono `24 kbps` (**target ~180–210 KB/min**, ~56–62% reduction) | *Pending 2-phone recording test* — inspect staged file size in `VoiceNoteManager` |
| **Audio Call Bitrate (`getStats`)** | WebRTC default Opus (unconstrained stereo/bitrate, DTX/FEC default) | Tuned Opus mono `maxaveragebitrate=28000` (`14/24/32 kbps` adaptive tiers), FEC=1, DTX=1, `ptime=20` | *Pending 2-min live call* — capture via `adb logcat -s LanVoxMediaStats` (`audio=XXkbps`) |
| **Video Call Bandwidth (`B/s`)** | Legacy `VideoCallService` per-frame `JPEG` 640×480 @ 15 fps (`~6–30 Mbps` / `750 KB–3.75 MB/s`) | WebRTC H.264/VP8 inter-frame (`180–1200 kbps` ≈ `22.5–150 KB/s`, **>10× expected reduction**) + `LVV2` fallback | *Pending 60 s 2-phone call (close & ~10 m)* — capture `adb logcat -s LanVoxMediaStats` (`video=XXB/s`) |
| **Camera Photo (4–8 MB)** | Sent raw at original camera resolution & full EXIF | Scaled `1600 px` long edge, WebP lossy (API 30+) / JPEG q=80, GPS EXIF stripped (unit estimate ≤ 450 KB) | *Pending real 6 MB gallery photo test* — capture `adb logcat -s MediaCompressor` |
| **Camera Video (100+ MB, 60 s)** | Sent raw uncompressed (`100+ MB`, rejected if `> 250 MB`) | Media3 Transformer H.264/AAC `720p @ ~2.0 Mbps + 96 kbps audio` (unit estimate `~15.7 MB`) | *Pending real 100 MB video test + v5.4 interop call* — capture `adb logcat -s MediaCompressor` |

### Manual 2-Phone Verification Checklist (To Run With Physical Devices)
1. **Voice note**: Record 60 s clip on Android 10+ (`.ogg` Opus) and Android 7–9 (`.m4a` HE-AAC/AAC), send to peer, verify inline playback and file size savings ≥ 45%.
2. **Audio call (2 min)**: Run 2-minute call with `adb logcat -s LanVoxMediaStats`, confirm `audio=` kbps hovers ≤ 28 kbps and drops during speech silence (`usedtx=1`).
3. **Video call (60 s + 10 m range + v5.4 interop)**: Run close-range and ~10 m Wi-Fi Direct WebRTC video calls verifying tier adaptation in `LanVoxMediaStats`, and verify calling a v5.4 device automatically falls back to encrypted `LVV2` JPEG on port `8990`.
4. **Gallery 100 MB video & 6 MB photo**: Pick both via attach button, check pre-send size estimates, test bubble **Cancel** mid-transcode (verifying `cacheDir/media_compress/` cleanup), then send & verify playback/EXIF GPS stripping on the receiving phone.
