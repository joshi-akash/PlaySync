<div align="center">

# 🎧 PairSync 🔊
### Two Phones. Two Audio Devices. One Beat.

**An Android wireless audio sync app that turns two everyday phones into a synchronized multi-output listening setup — playing simultaneously on two Bluetooth devices (or Bluetooth + wired) over local Wi-Fi, with no root and no external transmitter.**

[![Android](https://img.shields.io/badge/Android-10%E2%80%9316-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-Core%20%26%20DSP-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![UDP](https://img.shields.io/badge/UDP-Binary%20Protocol-0ea5e9?style=for-the-badge)](https://en.wikipedia.org/wiki/User_Datagram_Protocol)

[![Version](https://img.shields.io/badge/version-1.3.0-7c3aed?style=flat-square)](https://github.com/joshi-akash/PlaySync/releases)
[![APK](https://img.shields.io/badge/APK-2.14%20MB-ff6b6b?style=flat-square)](https://github.com/joshi-akash/PlaySync/releases)
[![Tests](https://img.shields.io/badge/unit%20tests-32%2F32-22c55e?style=flat-square)](#-build-and-test)
[![Audio](https://img.shields.io/badge/output-32--bit%20float-f59e0b?style=flat-square)](#-technical-deep-dive)
[![License](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Issues](https://img.shields.io/github/issues/joshi-akash/PlaySync?style=flat-square)](https://github.com/joshi-akash/PlaySync/issues)
[![Stars](https://img.shields.io/github/stars/joshi-akash/PlaySync?style=flat-square)](https://github.com/joshi-akash/PlaySync/stargazers)

[Overview](#-overview) • [Architecture](#️-system-architecture) • [Deep Dive](#-technical-deep-dive) • [Screenshots](#-screenshots) • [Installation](#-installation) • [How to Use](#-how-to-use) • [Build](#️-build-and-test)

</div>

---

## 📖 Overview

**PairSync** lets you share the same song or video across two outputs at once — a Bluetooth speaker for the room and headphones for one person, or two separate Bluetooth headsets — without buying an external dual-link transmitter or rooting your phone.

Inspired by **WinSync** (which mirrors audio to multiple outputs on Windows), live testing on real **Android 16** and **Android 11** phones using `dumpsys` confirmed three OS-level barriers that block a *single* unrooted phone from driving two outputs simultaneously:

| 🚧 Android Barrier | 🔍 Live Evidence | 💥 Effect |
|---|---|---|
| **One active A2DP sink** | `mActiveDevice` holds a single MAC | Multiple headsets stay connected, but only one receives media |
| **LE Audio / Auracast off** | `bap.broadcast.source.enabled: false` | No broadcast audio on tested ROMs; classic SBC headsets lack LE Audio |
| **Wired preempts Bluetooth** | `FORCE_NO_BT_A2DP` | Plugging in 3.5 mm headphones disables Bluetooth media routing |

> 🎯 **The core idea:** two phones + lossless 48 kHz UDP streaming + acoustic chirp auto-calibration = tight, studio-clean multi-output sync over any local Wi-Fi network or Mobile Hotspot.

---

## ✨ Features

| | Feature | What you get |
|---|---|---|
| 📡 | **System audio streaming** | Captures the Host's pre-Bluetooth mix via `AudioPlaybackCapture` |
| 🎵 | **Lossless local song player** | Built-in decoder for MP3, FLAC, M4A, WAV, and OGG (no capture prompt) |
| 🎯 | **Acoustic auto-calibration** | Client mic measures the true end-to-end speaker delay across 5 chirp rounds |
| 🎚️ | **Unified Sync Delay slider** | `-500` to `+500 ms`, controlled exclusively from the Host with live ACK |
| 🩹 | **Continuous mirror-fold PLC** | Smooth packet loss concealment with raised-cosine recovery fade |
| 🔎 | **Zero-config auto-discovery** | Finds Hosts on any Wi-Fi / Hotspot subnet via UDP beacon (plus manual IP) |
| 🔋 | **Screen-off streaming** | Android 14+ foreground service with CPU `WakeLock` and low-latency `WifiLock` |

---

## 🏗️ System Architecture

```text
┌───────────────────────────┐        UDP :48721        ┌───────────────────────────────┐
│   📱 Phone 1: Host        │   48 kHz PCM (~1.57 Mbps)│   📱 Phone 2: Join (Client)   │
│   AudioPlaybackCapture    │ ───────────────────────► │   Reorder Buffer (64 slots)   │
│   LocalAudioDecoder       │ ◄─────────────────────── │   RingBuffer + Drift Control  │
│   5 ms Frame Packetizer   │  Discovery :48720 / ACK  │   16-tap Sinc → 32-bit Float  │
└───────────────────────────┘                          └───────────────────────────────┘
                                                                       │
                                                                       ▼
                                                        ┌─────────────────────────────┐
                                                        │   🎯 Acoustic Calibration   │
                                                        │   UNPROCESSED raw mic       │
                                                        │   5 rounds • echo rejection │
                                                        └─────────────────────────────┘
```

PairSync splits cleanly into focused modules inside a single lightweight Android app (`2.14 MB` R8-shrunk release APK):

| Component | Path | Stack | Responsibility |
|---|---|---|---|
| 📱 **Host Engine** | `audio/HostNetworkEngine.kt` | Kotlin, `AudioPlaybackCapture` | Audio capture, 5 ms packetizer, Host delay buffer, chirp TX |
| 🎵 **Local Decoder** | `audio/LocalAudioDecoder.kt` | `MediaExtractor`, `MediaCodec` | Bit-exact MP3 / FLAC / M4A / WAV / OGG decoding |
| 🎧 **Receiver Engine** | `audio/ReceiverNetworkEngine.kt` | `AudioTrack` (32-bit float) | Low-latency playback, calibration mic recorder, ACK replies |
| 📐 **DSP Pipeline** | `audio/SincResampler.kt`, `VariSpeedResampler.kt` | Kotlin (zero-alloc hot path) | 512-phase 16-tap sinc SRC, unity bypass, soft `tanh` limiter |
| 📨 **Wire Protocol** | `net/PairSyncProtocol.kt`, `PacketReorderBuffer.kt` | Binary UDP | 24-byte header, jitter reorder, mirror-fold PLC |
| 🔎 **Discovery & Net** | `net/NetworkUtils.kt`, `audio/HostDiscoveryClient.kt` | IPv4 broadcast | Dynamic multi-subnet Host beacons (no hardcoded IPs) |
| ⚙️ **Foreground Service** | `service/AudioMirrorService.kt` | Android 14+ Service | Lifecycle, wake/Wi-Fi locks, background `controlExecutor` |
| 🎨 **Compose UI** | `ui/MirrorScreen.kt`, `ui/theme/Theme.kt` | Jetpack Compose, Material 3 | Clean 2-tab **Host** \| **Join** interface & live telemetry |

---

## 🔬 Technical Deep Dive

### 📨 Binary UDP Wire Protocol

Each audio packet is **984 bytes**: a 24-byte big-endian header plus 240 stereo 16-bit PCM frames (5 ms). That stays comfortably under the 1500-byte Wi-Fi MTU to prevent IP fragmentation. At 200 packets/second, bandwidth is roughly **1.57 Mbps**.

| Offset | Field | Size | Purpose |
|:---:|---|:---:|---|
| 0 | `magic` | 4 B | ASCII `PSYN` (`0x5053594E`) |
| 4 | `version` | 1 B | Protocol version (`1`) |
| 5 | `type` | 1 B | Audio or control message ID |
| 6–7 | `flags / rsv` | 2 B | Calibration flag and reserved |
| 8 | `seq` | 4 B | 32-bit sequence number |
| 12 | `timestampMs` | 8 B | Sender wall timestamp (jitter calculation) |
| 20 | `payloadLen` | 4 B | Validated payload byte length |

Discovery runs on UDP port **`48720`** and audio streams on **`48721`**. Delay updates are retried 3× on a background executor and confirmed with `TYPE_DELAY_ACK`.

### 🎧 Client DSP Pipeline — *Studio-Clean 32-bit Float*

Live `AudioFlinger` dumps showed both test devices mix internally in **32-bit IEEE float**, so PairSync preserves full precision end to end:

<details>
<summary><b>Click to expand DSP implementation details</b></summary>

- **32-bit float output:** writes `ENCODING_PCM_FLOAT` directly into `AudioFlinger` (with `PCM_16BIT` + TPDF dither fallback).
- **16-tap windowed sinc:** precomputed 512-phase Blackman-windowed sinc table (~32 KB) with zero trig inside the hot loop (`>45 dB SNR @ 8 kHz`).
- **Unity bypass:** strict bit-exact passthrough when `speed == 1.0` and `gain == 1.0f`.
- **Smooth drift control:** EMA-filtered (`α = 0.10`) with a **±5 ms deadband**, slew-rate limit (`80 ppm/tick`), and correction clamped to `±0.25%` to eliminate vibrato.
- **Reorder buffer & PLC:** 64-slot / 60 ms window; packet loss uses continuous `C⁰` mirror-fold fill with raised-cosine decay and 1 ms cosine recovery fade-in.
- **Soft peak limiter:** untouched below `0.90f`; smooth `tanh` compression above `0.90f` during software volume boost (`>100%`).
- **Zero-alloc hot paths:** preallocated buffers and reusable `DatagramPacket` instances prevent GC glitches at 200 pkt/s.

</details>

### 🎯 Acoustic Auto-Calibration

Budget Bluetooth headsets rarely report internal DSP delay over AVRCP (`Delay Reporting: 0`). PairSync measures the **true acoustic difference** directly through the Client's microphone with zero NTP clock sync required:

```mermaid
sequenceDiagram
    participant H as 📱 Host
    participant C as 📱 Client
    loop 5 rounds (Round 1 discarded as BT warmup)
        C->>H: CAL_REQ
        H->>C: CHIRP_GO (incl. exact hostQueuedMs)
        Note over H,C: Both emit 30 ms chirp (1.2-4.2 kHz), Client records both
        H->>C: CAL_DONE
    end
    C->>H: CALIBRATION_REPORT (signedDelayMs)
```

Because both chirps land inside **one continuous recording** anchored at the sub-sample interpolated trigger arrival `s₀`:

```text
targetBufMs   = (τ₁ − hostQueuedMs) − (τ₂ − actualWaitMs)
signedDelayMs = round(targetBufMs − 60 ms cushion)
```

- Uses the **exact same streaming `CONTENT_TYPE_MUSIC` `AudioTrack`** used for music (eliminating the 45–70 ms bias of `MODE_STATIC` tracks).
- Uses `AudioSource.UNPROCESSED` raw mic input (fallback `VOICE_RECOGNITION` → `MIC`) and picks the *earliest* peak ≥ 72% of global max to lock onto direct sound over wall echoes.
- Filters out any round > 15 ms from the median and averages the tight cluster.

---

## 📸 Screenshots

<div align="center">

| Host (Sender) | Join (Client / Receiver) |
|:---:|:---:|
| <img src="docs/screenshots/host.png" alt="PairSync Host Screen" width="280"/> | <img src="docs/screenshots/join.png" alt="PairSync Join Screen" width="280"/> |
| Unified Sync Delay slider (`-500` to `+500 ms`), system audio host, and lossless local song playback | Auto-discovery, manual IP fallback, 5-round acoustic auto-calibration, and read-only Sync Status |

</div>

---

## 📥 Installation

### Requirements

- **Two phones** running **Android 10 (API 29) or newer**
- **Two audio outputs** (two Bluetooth devices, or one Bluetooth + one wired headset)
- **Local network:** same **5 GHz Wi-Fi**, or enable **Mobile Hotspot** on the Host phone and connect the Client to it

### Option 1 — Install the Pre-Built APK (Recommended)

1. Download **`PairSync-1.3.0.apk`** (`2.14 MB`) from the [Releases page](https://github.com/joshi-akash/PlaySync/releases) on **both phones**.
2. Open the downloaded file and tap **Install**.
3. If Android asks, enable **"Install unknown apps"** for your browser or file manager. *(On MIUI / HyperOS, you may need to confirm the security countdown prompt.)*
4. Launch **PairSync** on both phones and allow the requested permissions when prompted:
   - **Host phone:** Notifications + Screen/Audio Capture *(only when using System Audio Host; not needed for local songs)*
   - **Client (Join) phone:** Microphone *(used only while running Auto-Calibrate Delay)* + Notifications

### Option 2 — Install via ADB (Computer)

```bash
# Verify both phones are connected over USB debugging
adb devices

# Install on one phone
adb install -r PairSync-1.3.0.apk

# Or install on a specific phone by serial
adb -s <SERIAL> install -r PairSync-1.3.0.apk
```

### Option 3 — Build from Source

If you prefer compiling yourself, jump to [Build and Test](#️-build-and-test).

---

## 🚀 How to Use

### 1️⃣ Pair Your Audio Devices & Network

- Connect **both phones** to the same **5 GHz Wi-Fi** (or turn on **Mobile Hotspot** on Phone 1 and join it from Phone 2).
- Pair the **slower** Bluetooth device (usually a Bluetooth speaker) to **Phone 1 (Host)**.
- Pair the second Bluetooth device (or plug in wired headphones) to **Phone 2 (Join)**.

### 2️⃣ Start the Host (Phone 1)

Open **PairSync → Host**, then choose your playback source:

- **Mode A — System Audio (YouTube, YouTube Music, Chrome, VLC, etc.)**
  1. Tap **Start System Audio Host**.
  2. Approve Android's **"Start recording or casting?"** prompt (this captures audio only — no video is recorded).
  3. Play your music or video in the other app normally.
- **Mode B — Lossless Local Song *(recommended for best sync & negative Host delay)***
  1. Tap **Pick & Play Song** and select any `MP3`, `FLAC`, `M4A`, `WAV`, or `OGG` file.
  2. No screen-capture prompt is needed, and negative (`-ms`) Host delay works directly so the Host genuinely waits for the Client.

Once active, the Host card displays its local IP address, connected client count, packets sent, and a live capture level meter.

### 3️⃣ Connect the Client (Phone 2)

1. Open **PairSync → Join**.
2. Tap your auto-discovered Host chip (or type the Host's IP address shown under **Connection Info**).
3. *(Optional)* Choose a specific output under **Client Output**, or leave it on **Active BT / Default**.
4. Tap **Join Host Stream** — no screen-capture permission is required on the Client.

### 4️⃣ Auto-Calibrate Delay (Recommended)

1. Place **Phone 2's microphone** roughly equidistant between both audio outputs (in a quiet room if possible).
2. Tap **Auto-Calibrate Delay** on the **Join** tab.
3. PairSync runs **5 acoustic chirp rounds** (Round 1 warms up Bluetooth; outliers are automatically discarded) and sends the measured offset back to the **Host**.
4. Wait for the confirmation banner — the Host slider updates automatically and Client confirms receipt (`Client confirmed +XX ms ✓`).

### 5️⃣ Fine-Tune Sync Manually (Host Controls Both)

All delay adjustments happen on the **Host** tab (`-500` to `+500 ms` slider plus `-10` / `-1` / `0` / `+1` / `+10` nudge buttons):

| Setting | Effect | Supported Sources |
|---|---|---|
| `+ms` (slide right) | Delays the **Client** so it matches a slower Host speaker | All supported sources |
| `-ms` (slide left) | Delays the **Host** so it waits for a slower Client | Local songs & 1 Hz Sync Tick only |

Tap **Save** next to the slider to store your preferred offset as a preset.

> [!TIP]
> - Adjust loudness with PairSync's **Client Volume** slider — hardware volume buttons can change internal delay on budget Bluetooth speakers.
> - Disable or match **Dolby Atmos / EQ** settings on both phones.
> - On MIUI / HyperOS and similar ROMs, set PairSync battery usage to **No restrictions** so streaming stays active with the screen off.
> - Need to test sync without music? Start hosting and tap **Play 1 Hz Sync Tick** on the Host.

### Troubleshooting

| Symptom | Fix |
|---|---|
| Host doesn't appear automatically | Type its IP manually (some routers block UDP broadcast) |
| An app streams silence | That app blocks capture — use another app or **Pick & Play Song** |
| Calibration says too noisy / low signal | Move Phone 2's mic closer to both outputs and raise volume slightly |
| Sync drifts after a volume change | Recalibrate, then use PairSync's software **Client Volume** slider |
| Audio stops when screen locks | Remove battery optimization restrictions for PairSync |

---

## 📊 Measured Performance

Live measurements between an **Android 16 Host** and an **Android 11 Client** on 5 GHz Wi-Fi *(results vary by device and network)*:

| Metric | Measured Result |
|---|---|
| 🎯 Calibration spread | **1.4 – 5.7 ms** (4/4 matched rounds) |
| 🔁 Repeatability (16 min apart) | **+81 ms vs +80 ms** (1 ms delta) |
| 📉 Packet loss | **0.00%** |
| 〰️ Jitter | **0.3 – 1.1 ms** |
| ⏱️ Steady-state drift | **0 ppm** (bit-exact 1.0×) |
| 🧯 New playback underruns | **0** (overruns: 0) |

---

## 🐛 Engineering War Stories

| Problem | Root Cause | Fix |
|---|---|---|
| Delay slider had zero effect | `sock.send()` ran on the UI thread and failed silently | Background `controlExecutor`, 3× retry, and `TYPE_DELAY_ACK` |
| Calibration biased by 45–70 ms | Chirps used `MODE_STATIC` while music used `MODE_STREAM` | Injected chirps directly into the active streaming music track |
| Rounds jumped `-30 / -30 / +90 ms` | Unaccounted Host queue & Client sleep boundaries | Subtracted exact `hostQueuedMs` and `actualWaitMs` |
| 1,200+ underruns & echo | Client routed to `DEEP_BUFFER` (145.7 ms) | Switched to `PRIMARY\|FAST` output path + 60 ms cushion |
| Dull, warbly audio on Client | Linear interpolation, aggressive drift, hard-zero loss | 32-bit float, 16-tap sinc, ±5 ms deadband, mirror-fold PLC |
| 59.33 MB APK | Unshrunk debug build | R8 + resource shrinking → **2.14 MB** (96% smaller) |

---

## ⚠️ Known Limitations

- **Capture-blocked apps:** DRM-protected services (Netflix, Prime Video, Disney+) and recent **Spotify 9.2.x** builds block `AudioPlaybackCapture` (`ALLOW_CAPTURE_BY_NONE`). Use YouTube, YouTube Music, Chrome web player, VLC, or PairSync's built-in **Pick & Play Song**.
- **Host delay:** Android prevents unrooted apps from delaying external apps' direct playback on the Host — use positive (`+ms`) Client delay or pair the slower Bluetooth speaker to Host.
- **Budget Bluetooth headsets:** many SBC devices don't report internal DSP delay changes triggered by hardware volume buttons.

---

## 🛠️ Build and Test

```bash
git clone https://github.com/joshi-akash/PlaySync.git
cd PlaySync

./gradlew testDebugUnitTest   # runs all 32 JVM unit tests
./gradlew assembleRelease     # builds R8-shrunk release APK (~2.14 MB)
```

On Windows PowerShell, use `.\gradlew.bat`. Set `sdk.dir` in `local.properties`.

> [!WARNING]
> The default release build is signed with the **debug keystore**. Configure your own release keystore before publishing to a store.

| Test Suite | Tests | Status |
|---|:---:|:---:|
| `ChirpSignalTest` | 7 | ✅ |
| `PacketReorderBufferTest` | 5 | ✅ |
| `PairSyncProtocolTest` | 5 | ✅ |
| `RingBufferTest` | 5 | ✅ |
| `VariSpeedResamplerTest` | 10 | ✅ |

---

## 🗂️ Repository Structure

```text
PlaySync/
├── app/
│   └── src/
│       ├── main/java/com/pairsync/audio/
│       │   ├── MainActivity.kt      # Compose host, permissions, file picker
│       │   ├── audio/               # Capture, local decoder, playback, DSP, calibration
│       │   ├── data/                # Persistent user presets
│       │   ├── net/                 # Binary protocol, reorder buffer, subnet discovery
│       │   ├── service/             # Foreground service & CPU/Wi-Fi wake locks
│       │   └── ui/                  # Host / Join screens & Material 3 theme
│       └── test/                    # 32 JVM unit tests
├── docs/
│   └── screenshots/                 # App UI screenshots
├── gradle/                          # Gradle wrapper
├── LICENSE                          # MIT License
└── README.md
```

---

## 🧭 Roadmap

- [ ] Active streaming & live network telemetry screenshots
- [ ] Optional Opus compressed mode for congested 2.4 GHz Wi-Fi
- [ ] Multi-client broadcast sync presets (3+ phones)
- [ ] Dedicated release signing config via environment variables

---

## 🤝 Contributing

Contributions are welcome! Whether it's tuning the drift controller, improving auto-calibration across tricky rooms, or refining the Compose UI:

1. Fork the repository
2. Create your feature branch (`git checkout -b feature/amazing-feature`)
3. Commit your changes (`git commit -m 'Add some amazing feature'`)
4. Push to the branch (`git push origin feature/amazing-feature`)
5. Open a Pull Request

---

## 📄 License

Distributed under the **MIT License**. See [`LICENSE`](LICENSE) for more information.

---

<div align="center">

**Two phones. Two outputs. One beat.** 🎧🔊

⭐ If **PairSync** helped you out, consider starring [**joshi-akash/PlaySync**](https://github.com/joshi-akash/PlaySync) on GitHub!

</div>
