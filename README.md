<p align="center">
  <img src="docs/hero-banner.jpg" alt="Bloodify — Pure Native Android Music App built with Blood and Plasma" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/agnogad/bloodify/releases/latest">
    <img src="https://img.shields.io/badge/Download-APK%20(1.05%20MB)-CC0A16?style=for-the-badge&logo=android&logoColor=white" alt="Download Bloodify APK" />
  </a>
  <img src="https://img.shields.io/badge/Blood-0.0.27-8B0000?style=for-the-badge" alt="Blood 0.0.27" />
  <img src="https://img.shields.io/badge/Runtime-Blood%20Native%20Plasma-1A080C?style=for-the-badge" alt="Blood Native Plasma" />
  <img src="https://img.shields.io/badge/Architecture-ARM64--v8a-2B0A10?style=for-the-badge" alt="ARM64" />
  <img src="https://img.shields.io/badge/Tests-70%2F70%20Passing-CC0A16?style=for-the-badge" alt="70/70 Tests Passing" />
</p>

<p align="center">
  <strong>Bloodify</strong> is a pure native Android music streaming app written in <a href="https://blood-lang.org">Blood</a> and compiled directly to ARM64 native binaries via <a href="https://github.com/erkamyaman/blood-native">Blood Native Plasma</a>.<br/>
  A faithful 1:1 native port of <a href="https://github.com/chetan-kk/youtify">Youtify</a> wrapped in a realistic arterial crimson aesthetic — with <strong>zero Expo, zero React Native, zero Hermes, zero Gradle, and zero JavaScript runtime</strong>.
</p>

---

## App Preview

<p align="center">
  <img src="docs/app-showcase.jpg" alt="Bloodify Home, Now Playing, and Search screens" width="100%" />
</p>

<table align="center">
  <tr>
    <td align="center" width="160">
      <img src="assets/icon.png" alt="Bloodify App Icon" width="120" />
    </td>
    <td>
      <strong>Brand &amp; Visual Identity</strong><br/>
      Sculpted glossy 3D arterial blood-drop emblem housing a 5-bar luminous audio waveform, paired with an obsidian (<code>#0A0405</code>) &amp; deep crimson (<code>#CC0A16</code> / <code>#E50914</code> / <code>#6E050B</code>) palette, full-width top blood-drip accents, and native spring physics across the player, mini-player, and interactive controls.
    </td>
  </tr>
</table>

---

## Why Pure Plasma?

Migrating Bloodify from an Expo / React Native wrapper to a standalone **Blood Native Plasma** build eliminated the entire JavaScript/Gradle stack and shrank the APK by nearly **30×**:

| Metric | Expo + React Native | **Bloodify (Pure Plasma)** |
| :--- | :---: | :---: |
| **Release APK Size (ARM64)** | `31.7 MB` | **`1.05 MB`** |
| **JavaScript / Hermes Engine** | Included (~18 MB) | **None (0 KB)** |
| **Build System** | Node + Metro + Gradle | **Direct `blood` + `clang` + `javac` + `d8` + `aapt2`** |
| **Full Clean Build Time** | Minutes | **~14 seconds** |
| **Layout Engine** | Yoga / React Native bridge | **Compiled Blood Flexbox (`liblayout.so`)** |

### APK Binary Breakdown (`1.05 MB` compressed)

| Artifact | Compressed | Uncompressed | Role |
| :--- | ---: | ---: | :--- |
| `lib/arm64-v8a/libbloodapp.so` | `757 KB` | `1.43 MB` | Complete Bloodify UI, state machine, animations, API client |
| `classes.dex` | `71 KB` | `149 KB` | Minimal pure-Java Plasma Android host, audio service, artwork & SSE |
| `lib/arm64-v8a/liblayout.so` | `54 KB` | `106 KB` | Native Blood Flexbox layout engine |
| `lib/arm64-v8a/libbloodnative.so` | `11 KB` | `27 KB` | Thin C/JNI bridge with NEON pixel rounding |
| Icons & Tab Assets | `~145 KB` | `~145 KB` | Adaptive WebP launcher icons + tab bar assets |

---

## Features

- **Real Background Music Playback:** Dedicated Android foreground `MediaPlayback` service (`BloodifyAudioService`) with Android `MediaSession` lock-screen & notification transport controls, automatic ad skipping, EU/TR consent handling, and 3-stage stall recovery — plus native `MediaPlayer` support for direct audio URLs.
- **Full-Screen & Mini Player:** Spring-animated full-screen player with swipe-down / button collapse physics, live animated equalizer bars, dynamic artwork-tinted deep crimson gradients, continuous scrubber + tap-to-seek, 3-state shuffle (`Off` / `Shuffle` / `Smart Shuffle`), repeat modes, and manual queue management with upcoming shuffle, sort, duplicate cleanup and clear tools.
- **Home Speed Dial & Personal Library:** Pin songs and playlists to a persistent Home speed-dial grid, jump back into liked songs, and browse synced search, playlists, history and offline downloads.
- **SimpMusic-Inspired Extras:** Listening Wrapped with top artists/tracks and shareable personality stats, song radio queues built from server recommendations, Home Quick Picks with shuffle refresh and play-all, shareable synced lyrics with timing offset, tap-to-seek lines and three text sizes, ListenBrainz scrobbling with an offline retry queue, SponsorBlock auto-skip with configurable categories and saved-time stats, Return YouTube Dislike ratings cached locally with refresh/retry, a Home Replay Mix built from your most-played tracks, listening analytics with a 24-hour listening clock, session stats, favorite listening day, milestone-style insights and a shareable listening receipt, a Radio Builder for custom stations from artists, songs and moods with surprise mixes, refresh and save-as-playlist, and spring motion across tabs, cards, sheets and screens.
- **Instant Search:** Real-time debounced search suggestions, song & playlist search, animated result filters (All / Songs / Playlists), recent searches, and direct YouTube URL handling (`bloodify://` & `youtify://` deep links).
- **Library & Playlists:** Liked songs, user playlists (create, rename, reorder, delete, privacy toggle), liked albums/playlists, listening history, track availability checks, and Spotify playlist preview & batch import.
- **Real-Time Listening Rooms & Friends:** Create or join shared listening rooms synced over native Server-Sent Events (`BloodifySse`), live member presence, queue voting/reordering, host heartbeat sync, friend requests, and instant room invites.
- **Account & Settings:** OTP-verified authentication flow, profile editing, taste onboarding, swipe gesture preferences, searchable settings, update checker, and persistent local storage.

---

## Architecture

```mermaid
flowchart LR
    Blood["src/*.blood\nApp State, UI, Springs, API"] --> AppSO["libbloodapp.so\n(Blood ARM64)"]
    Layout["plasma/layout/*.blood\nFlexbox Engine"] --> LayoutSO["liblayout.so\n(Blood ARM64)"]
    AppSO --> JNI["libbloodnative.so\n(C / JNI Bridge)"]
    LayoutSO --> JNI
    JNI --> Engine["Engine.java & Renderer.java\nNative Android Views, SVG, LRU Images"]
    Engine --> Services["Native Android Services\nAudio · MediaSession · Artwork · SSE · HTTP · Storage"]
```

### Project Structure

```text
bloodify/
├── src/                        # Complete Blood application (models, state, API, screens, tests)
├── plasma/
│   ├── build-android.sh        # Self-contained ARM64 APK build script (zero Gradle/Node)
│   ├── native/                 # Blood Native UI & runtime library (Blood 0.0.27)
│   ├── host/                   # Blood FFI entry package (bn_host)
│   ├── layout/                 # Blood Flexbox layout engine + C adapter
│   └── android/                # Pure-Java Android host, JNI bridge, manifest & launcher icons
│       └── src/com/bloodify/app/
│           ├── MainActivity.java
│           ├── Engine.java
│           ├── Renderer.java
│           ├── Services.java
│           ├── BloodLayout.java
│           ├── BloodifyAudioService.java
│           ├── BloodifyAudio.java
│           ├── BloodifyArtwork.java
│           └── BloodifySse.java
├── assets/                     # App icon, splash artwork & tab icons
├── docs/                       # README showcase banner & UI previews
└── workspace.blood             # Blood 0.0.27 workspace manifest
```

---

## Download & Install

1. Grab the latest signed ARM64 APK from [**GitHub Releases**](https://github.com/agnogad/bloodify/releases/latest) (`Bloodify-v1.0.0-arm64-v8a.apk`, **1.05 MB**).
2. Install on any Android 9+ (`API 28+`, `arm64-v8a`) device.

---

## Building from Source

### Prerequisites

- [Blood compiler](https://blood-lang.org) `0.0.27` (`blood --version`)
- JDK `21` (`javac`, `jar`, `keytool`)
- Android SDK `platforms/android-36`, `build-tools/36.0.0` (`aapt2`, `d8`, `zipalign`, `apksigner`), and Android NDK `27.x` (`clang`, `llvm-strip`)
- Python 3 (for APK archive assembly)

### Commands

```sh
# 1. Type-check & ownership verification
blood check

# 2. Run the full Blood test suite (70 unit + UI + audio + room tests)
blood test app

# 3. Compile native ARM64 libraries, pure-Java host, and sign the 1.05 MB APK
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.1.12297006
export JAVA_HOME=/path/to/jdk-21
bash plasma/build-android.sh
```

The signed APK is written to `./Bloodify-v1.0.0-arm64-v8a.apk`.

---

## Credits

- Inspired by and ported 1:1 from [**Youtify**](https://github.com/chetan-kk/youtify) by [chetan-kk](https://github.com/chetan-kk).
- Powered by [**Blood**](https://blood-lang.org) and [**Blood Native Plasma**](https://github.com/erkamyaman/blood-native) by [erkamyaman](https://github.com/erkamyaman).
