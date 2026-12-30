# CamLink

Turn an Android phone into a **USB video monitor and streaming encoder**.
Plug in a USB webcam or HDMI capture card, see it on the phone, and send the
H.264 stream to OBS — over UDP (CamIP-compatible MPEG-TS) or RTSP — with a
built-in web dashboard, MP4 recording and snapshots.

## Demo

Live preview on the phone — status HUD with resolution, fps, bitrate, phone
IP and endpoints, fullscreen mode, transport controls:

![CamLink preview monitor](docs/preview.png)

The same stream in OBS on the PC (UDP Media Source, 1080p30):

![Stream received in OBS](docs/obs.png)

Web dashboard at `http://<phone-ip>:8080/` — MJPEG live view, JSON control
API, endpoint cheat-sheets for OBS/ffplay:

![CamLink web dashboard](docs/dashboard.png)

Device list with USB permission state:

![CamLink device list](docs/device-list.png)

### State cards

Unplugging the capture card doesn't end the stream: the picture swaps to a
customizable **no-device card** while preview, UDP/RTSP and the dashboard
stay live — replug (or tap **Reconnect**) to resume. The same mechanism
shows a **no-signal card** when the capture card's HDMI input goes dark
(MS2109 D7 firmware flag read over USB, no root). Both cards take an
uploaded banner image with the text as fallback:

![No-device card on the phone](docs/capture-disconnected.png)

![No-signal card on the phone](docs/capture-no-signal.png)

OBS sees the same cards — the stream never drops when the source does:

![No-device card in OBS](docs/capture-disconnect-obs.png)

![No-signal banner in OBS](docs/capture-no-signal-obs.png)

Settings sheet: encoder/bitrate/UDP/RTSP, plus the **STATE CARDS** section
(toggles, messages, color chips, banner upload) — reachable from the main
screen with no device attached:

![Settings sheet — encoder and destinations](docs/Phone-Menu-top.png)

![Settings sheet — state cards](docs/Phone-Menu-bottom.png)

```
USB webcam / HDMI capture card
        │  UVC (isochronous + bulk)
        ▼
┌────────────────── Android phone ──────────────────┐
│  preview (OpenGL)      monitor HUD (Compose UI)   │
│  H.264 encoder ──┬──► UDP  MPEG-TS  udp://:5001   │
│                  ├──► RTSP server  rtsp://:8554   │
│                  ├──► MP4 recording (on demand)   │
│                  └──► web dashboard  http://:8080 │
└───────────────────────────────────────────────────┘
```

## Outputs

| Output   | Endpoint                        | For                                        |
| -------- | ------------------------------- | ------------------------------------------ |
| UDP/MPEG-TS | `udp://0.0.0.0:5001`         | OBS Media Source (`Input Format: mpegts`), ffplay, VLC, CamIP receivers |
| RTSP     | `rtsp://<phone-ip>:8554/live`   | OBS Media Source, ffplay, VLC, any RTSP client |
| Dashboard| `http://<phone-ip>:8080/`       | Browser: live MJPEG view + JSON control API |
| MP4      | `Movies/CamLink/`               | Recorded on demand from the app or dashboard |
| Snapshot | `Pictures/CamLink/`             | Still JPEG of the current frame            |

OBS over UDP: `Sources → + → Media Source → uncheck Local File →
Input: udp://0.0.0.0:5001 → Input Format: mpegts`.

ffplay with minimal latency:

```
ffplay -fflags nobuffer -flags low_delay -probesize 32 -analyzeduration 0 \
  -f mpegts udp://0.0.0.0:5001
ffplay -rtsp_transport udp -fflags nobuffer rtsp://<phone-ip>:8554/live
ffplay -rtsp_transport tcp -fflags nobuffer rtsp://<phone-ip>:8554/live   # through NAT/firewalls
```

The phone and the receiver must be on the same network. Everything is
local — there is no cloud component.

## Supported hardware

- Any **UVC webcam** (USB Video Class): isochronous transfer path via the
  Rust `usbdevfs-iso` transport.
- **HDMI capture cards** (bulk transfer), including Macrosilicon
  MS2109/MS2130 (0x534D) which some firmwares descriptor-report as
  vendor-specific — matched by VID as well as by class.

Requires a USB host port (USB-C) and Android 8.0+ (minSdk 26).

### Capture card firmware

HDMI-signal detection — the SIGNAL badge, the no-signal card and the
dashboard's signal row — reads the status flag exposed by the author's
capture-card firmware mod:
[**ms2109-d7-hdmi-led**](https://github.com/proot411/ms2109-d7-hdmi-led)
(LED & HDMI-signal EEPROM mod for the MS2109 D7 family, with its flash
guide and host tools). CamLink speaks the same protocol those tools use
— vendor HID command `0xB5` reading IRAM `0x20`, chip-id gated and
debounced — directly over usbfs from the phone, so no root and no
PC-side tooling are involved. Cards on stock firmware report the signal
state as *unknown* and everything else works unchanged. The link is
also in-app: Settings → CAPTURE CARD FIRMWARE.

## Building

```bash
./gradlew assembleDebug        # APK at app/build/outputs/apk/debug/
./gradlew testDebugUnitTest    # JVM unit tests (RTSP protocol, packetizer, SDP)
./gradlew lintDebug
```

A prebuilt debug APK is committed at [`releases/CamLink-debug.apk`](releases/CamLink-debug.apk).

JDK 17 and an Android SDK (API 35) are required. The native ISO transport
(`third_party/android-usb-iso`) ships prebuilt `libusb_iso.so` for arm64-v8a,
armeabi-v7a and x86_64; to rebuild it from source see
`third_party/android-usb-iso/.github/workflows/build-and-verify.yml` (cargo
+ NDK clang, 16 KB page alignment).

## Architecture

```
app/src/main/java/com/camlink/app/
├── uvc/          UvcSource interface, USB device watcher/permissions,
│                 kotlin-uvc-camera backend (swappable for saki4510t),
│                 HdmiSignalReader + SignalDebouncer (MS2109 D7 HDMI
│                 flag over usbfs — no root)
├── preview/      GlPipeline (EGL: preview + encoder input surface),
│                 MjpegBroadcaster (dashboard preview), PreviewBridge,
│                 PlaceholderCard (state-card bitmaps), StateCardImages
│                 (banner image import/store)
├── encoder/      H264Encoder (MediaCodec, surface input), NalUnitParser
├── stream/       MpegTsMuxer (H.264 → MPEG-TS), UdpStreamer (7×188B
│                 datagrams), rtsp/ (RTSP server, RTP packetizer, SDP)
├── server/       HttpServer (dashboard + JSON API), PipelineControl
├── record/       Mp4Recorder (MediaMuxer), SnapshotSaver (MediaStore)
├── service/      StreamService — foreground service owning the pipeline
├── model/        AppSettings (DataStore), StreamState (single source of
│                 truth for UI + dashboard status)
└── ui/           Compose device list + monitor screens
```

The UDP output is byte-compatible with the CamIP protocol (H.264 →
MPEG-TS → 1316-byte UDP datagrams; default port 5001, CamIP receivers
set to 5000 work by changing the port in Settings), so existing CamIP
receivers work unchanged.

## Design

Broadcast/video-gear dark: near-black surfaces, hairline borders, mono
instrument readouts, one accent (`#00E5A0` signal green) for live/active
states — red reserved strictly for REC/stop/error. No gradients, no
glassmorphism, one typeface used well.

## Third-party code

| Component | License | Role |
| --------- | ------- | ---- |
| `third_party/kotlin-uvc-camera` | MIT | UVC negotiation, frame assembly/decoding |
| `third_party/android-usb-iso` (Rust + Kotlin) | MIT/Apache-2.0 | Isochronous USB transport (usbdevfs via JNI) |

CamLink itself is MIT — see [LICENSE](LICENSE).

## Status

Verified end-to-end on real hardware: **Macrosilicon MS2109 HDMI capture
card** (bulk, 1080p) → phone preview → UDP MPEG-TS → OBS at 30 fps, plus
the RTSP path (ffprobe) and the web dashboard. The keep-alive state cards
(no-device / no-signal) are verified on the same card, on the phone and
in OBS (see Demo). Unit tests cover the pure-JVM parts (RTSP
handshake/session, RTP packetizer, SDP builder, HDMI-signal debouncer).

Note for Android 13+: the OS gates USB *video* devices behind the
**CAMERA** runtime permission — CamLink requests it on first launch;
without it the system silently auto-denies USB access.

Known environment quirks handled by the app: duplicate-start guards for
USB attach races, permission results surviving cable drops, and a
recovery path that auto-starts when a grant lands late. A physically
unstable OTG connection will still re-enumerate the device (the preview
recovers; the stream restarts).
