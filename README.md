# Android Screen Recorder

A small, efficient screen recorder for Android with its own **Quick Settings tile**: pull down the shade, tap *Record screen*, tap again to stop.

No ads, no account, no internet permission, no third-party libraries. The whole app is about 70 KB.

## Features

- **Quick Settings tile** to start and stop from anywhere. It lights up while recording.
- **Hardware-encoded MP4** in H.264 (plays everywhere) or HEVC (smaller files).
- **Audio**: device audio, microphone, both mixed together, or none.
- **Resolution** native / 1080p / 720p / 480p, **30 or 60 fps**, three quality levels.
- **Optional floating button** you can drag anywhere: tap to start, tap to stop.
- **Stop from** the tile, the notification, the floating button, or the app.
- When a recording finishes, a notification lets you **open, share, or delete** it.
- Recordings land in `Movies/ScreenRecorder` and show up in your gallery.
- Follows the system light/dark theme.

## Requirements

- Android 10 (API 29) or newer. Built against and targeting Android 16 (API 36).

## Install

Prebuilt APKs, when published, are on the [Releases](../../releases) page. Download one on your phone, open it, and allow installing from that source when Android asks.

Or [build it yourself](#building).

## Using it

1. Open the app once and tap **Add Quick Settings tile** (Android 13+). On older versions, edit your Quick Settings panel and drag *Record screen* into it.
2. Pull down Quick Settings and tap **Record screen**.
3. The first time, Android asks for microphone access (needed for any audio, including device audio) and notification access (for the Stop button). Both are optional.
4. Android shows its own "start recording?" prompt. Confirm, and recording begins.
5. To stop, tap the tile again, tap the notification, tap the floating button, or use the button in the app.

Android asks for confirmation every time a capture starts. That is a system rule, and no app can skip it.

Long-press the tile to jump to the settings screen.

### Floating button

Switch on **Floating start/stop button** in the app. The first time, Android sends you to its "Display over other apps" screen to allow it. A small round button then stays on top of whatever you're doing. Drag it wherever you like; it remembers the spot. Tap it to start recording and tap it again to stop.

While the button is on, Android shows a small "Floating record button is on" notification with a **Turn off** action. The button does not come back by itself after a reboot; open the app to bring it back.

**Can the button be left out of the video?** Not cleanly. Android gives ordinary apps no way to exclude one window from a full-screen capture. The closest thing is marking the window "secure", which makes Android paint it solid black in the recording while you still see it normally on the screen. So you choose what happens while recording:

| Option | On your screen | In the video |
| --- | --- | --- |
| Black square in the video (default) | Button visible | A small black square where the button is |
| Show in the video | Button visible | Button visible |
| Hide until recording stops | Button gone | Nothing. Stop with the tile or the notification |

If you record a single app (set **Capture** to "Ask each time" on Android 14+ and pick the app), nothing outside that app is captured, so the button never appears in the video whichever option is set.

## Settings

| Setting | Options | Default |
| --- | --- | --- |
| Resolution | Native, 1080p, 720p, 480p (short side; never upscaled) | Native |
| Frame rate | 30 fps, 60 fps | 30 fps |
| Quality | High, Medium, Low | Medium |
| Audio | None, Microphone, Device audio, Device audio + microphone | Device audio |
| Video codec | H.264, HEVC | H.264 |
| Floating start/stop button | Off, On | Off |
| Floating button while recording | Black square in the video, Show in the video, Hide until recording stops | Black square in the video |
| Capture (Android 14+) | Entire screen, or ask each time whether to record one app or the entire screen | Entire screen |

Bitrate is derived from the frame size: roughly 15 / 7.5 / 4 Mbps for High / Medium / Low at 1080 × 2340, 30 fps, H.264. HEVC uses about a third less. If the phone's encoder can't do what was asked, the app steps down (plain H.264 profile, then 720p at 30 fps) instead of failing.

## Why it's efficient

```
screen ──► VirtualDisplay ──► encoder input Surface ──► hardware video encoder ──┐
                                                                                 ├──► MediaMuxer ──► .mp4
device audio / mic ──► AudioRecord ──► mix ──► AAC encoder ──────────────────────┘
```

- The compositor renders straight into the encoder's input surface. Frames never pass through the app as bitmaps, so there is no per-frame copying or CPU colour conversion.
- The encoder is capped at the chosen frame rate, so a 90 or 120 Hz display doesn't make it encode frames nobody asked for.
- A screen that isn't changing produces no frames, so idle time costs almost nothing in CPU or file size.
- H.264 is encoded in High profile when the device supports it, which compresses better than the Baseline default.
- Nothing runs when you aren't recording: no background service, no overlay, no wake-ups. The one exception is the floating button, which needs a small service to stay on screen, and only while you have it switched on.

## Permissions

| Permission | Why |
| --- | --- |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Android only allows screen capture from a foreground service of this type. |
| `RECORD_AUDIO`, `FOREGROUND_SERVICE_MICROPHONE` | Microphone and device-audio capture. Skip the permission to record silent video. |
| `POST_NOTIFICATIONS` | The "Recording" notification with its Stop button, and the "saved" notification. |
| `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_SPECIAL_USE` | The optional floating button: drawing it over other apps and keeping it alive. Unused unless you switch it on. |

There is no `INTERNET` permission. Recordings never leave the device unless you share them.

## Good to know

- **Device audio** captures media and game sound from apps that allow it. Android does not let apps record phone calls, and some apps (certain music and video services) opt out of being captured.
- **Protected content** such as DRM video and screens marked secure (banking apps, password fields) records as black. That is enforced by Android.
- **Rotation**: the video keeps the orientation it started in. If you rotate mid-recording, the picture is letterboxed to fit.
- **Locking the phone** ends the capture on recent Android versions; the recording is saved up to that point.
- If notifications are blocked, recording still works. Use the tile to stop.

## Building

You need JDK 17 or newer and the Android SDK (platform 36). The Gradle wrapper fetches everything else.

```sh
git clone https://github.com/evilgenius79/Android-Screen-Recorder.git
cd Android-Screen-Recorder
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/app-release.apk`.

Release builds are signed with your local debug key unless you provide your own. To use a real key, create `keystore.properties` in the repo root (it is git-ignored):

```properties
storeFile=my-release-key.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Android only installs an update over an existing copy when both are signed with the same key.

## Project layout

```
app/src/main/java/com/evilgenius79/screenrecorder/
├── MainActivity.kt        Settings screen and start/stop button
├── RecordActivity.kt      Invisible activity that asks for permissions and capture consent
├── RecordTileService.kt   The Quick Settings tile
├── OverlayService.kt      The optional floating start/stop button
├── RecorderService.kt     Foreground service that owns a recording; notifications; MediaStore
├── ScreenRecorder.kt      VirtualDisplay + video encoder
├── AudioEncoder.kt        Device audio / microphone capture, mixing, AAC
├── Mp4Sink.kt             Thread-safe MediaMuxer wrapper
└── Settings.kt            Stored options
```

The app is plain Kotlin on the Android framework: no AndroidX, no Compose, no other dependencies.
