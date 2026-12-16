<div align="center">

# PhantomVoice · 幻声AI

[简体中文](./README.md) · **English**

**Zero-Hook Android real-time AI voice changer & bidirectional live translator with non-Root (Shizuku) & Root (KernelSU) support**

[![Release](https://img.shields.io/github/v/release/dafeiyu-ya/PhantomVoice?color=C85A32&style=flat-square)](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPL--3.0-4A7856?style=flat-square)](./LICENSE)
[![Android](https://img.shields.io/badge/Android-14%2B-B37B2C?style=flat-square)](https://developer.android.com)
[![Backend](https://img.shields.io/badge/Backend-Shizuku%20%7C%20KernelSU-1F1C18?style=flat-square)](#quick-start)

[Download Latest](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest) · [Screenshots](#screenshots) · [Highlights](#highlights) · [Quick Start](#quick-start) · [Architecture](./ARCHITECTURE_EN.md) · [License & Contact](#license--contact)

</div>

---

## Overview

**PhantomVoice** is a Zero-Hook Android real-time AI voice changer and bidirectional simultaneous translation app. It never injects into or modifies target apps (WeChat, QQ, Telegram, Discord, global multiplayer games, etc.) — simply whitelist the apps you want, start the engine, and everything unregisters cleanly when stopped.

---

## Screenshots

### App Interface (Warm Minimalism)

<table align="center">
  <tr>
    <td align="center"><img src="./docs/screenshots/app-console.jpg" width="230" alt="Voice Console" /><br /><sub><b>Voice Console</b> · 3 Modes & AI Voices</sub></td>
    <td align="center"><img src="./docs/screenshots/app-whitelist.jpg" width="230" alt="Target App Whitelist" /><br /><sub><b>Target Apps</b> · Zero-Hook Scoped Whitelist</sub></td>
    <td align="center"><img src="./docs/screenshots/app-settings.jpg" width="230" alt="Dual Backend & Orb Settings" /><br /><sub><b>Settings</b> · Root / Shizuku & Edge Gravity</sub></td>
  </tr>
</table>

### Wavy Floating Orb (Unified Wavy Cloud)

<table align="center">
  <tr>
    <td align="center"><img src="./docs/screenshots/orb-realtime.jpg" width="245" alt="Floating Orb Realtime Chat & Voice Drawer" /><br /><sub><b>Realtime Chat</b> · 69 Doubao 3.0 Voices Drawer</sub></td>
    <td align="center"><img src="./docs/screenshots/orb-translate.jpg" width="245" alt="Floating Orb Live Translation & Language Drawer" /><br /><sub><b>Live Translation</b> · Bidirectional Language Drawer</sub></td>
    <td align="center"><img src="./docs/screenshots/orb-record.jpg" width="245" alt="Floating Orb Record & Text-to-Voice" /><br /><sub><b>Record & Send</b> · Pre-record & Text-to-Voice</sub></td>
  </tr>
</table>

---

## Highlights

### 1. Three Purpose-Built Voice Modes

| Mode | Best For | Experience |
| :--- | :--- | :--- |
| **Realtime Chat** (Default) | Game voice chat & VoIP calls | Low-latency streaming voice conversion with instant hot-switch between `AI Voice / Passthrough / Mute` |
| **Live Translation** | International gaming & cross-language calls | Switch seamlessly between **Volcengine Ark + 69 Doubao 3.0 Voices** (ZH/EN streaming auto-detect + 12 explicit language routes) and **Seed LiveInterpret 2.0** (end-to-end voice cloning); defaults to lossless original audio + click-through bilingual subtitles, with optional headset-only **Translate Remote Voice** (hardware-mutes selected downlink tracks while leaving unselected `USAGE_GAME` footsteps untouched) |
| **Record & Send** | Voice messages (WeChat / QQ / Telegram) | Voice pre-recording or **Text-to-Voice** with quick-insert emotion tags (`[chuckle]`, `[sigh]`, `[whisper]`, etc.), plus optional **Voice-Changing Translation** (auto-detects source language, translates via Volcengine Ark into 14 target languages, and speaks with the selected Doubao 3.0 voice — switchable from both the main console and floating orb); automatically injects when the target app starts recording, with ear-monitor and haptic completion feedback |

### 2. Zero-Hook · Non-Root & Root Backends
- **No App Injection**: No Xposed, LSPosed, Zygisk, or Frida required. System partitions stay read-only, affecting only whitelisted apps.
- **Flexible Authorization**: Supports both **Shizuku (Non-Root)** and **KernelSU (Root)** built on standard Android audio routing APIs (verified on OnePlus/ColorOS and Google Pixel running Android 14–17; heavily modified ROMs may vary).
- **Acoustic Echo Protection**: Automatically detects connected headphones in Realtime Chat and Live Translation modes, preventing speaker feedback loops when no headset is connected.

### 3. 69 Built-in Voices & Custom Voice Cloning
- Ships with **69 Doubao 3.0 voices** (Mandarin female/male, regional dialects, and English) with instant inline preview.
- Save persistent **custom 3.0 voices & voice-cloning presets** without losing them when switching built-in voices.

### 4. Warm Paper UI, Floating Wavy Orb & Android 16+ Live Updates
- Editorial warm-paper design with terracotta accents, swipe-to-dismiss sheets, adaptive compact bilingual subtitle overlay (auto-hides header when locked), and a built-in 4-chapter interactive guide.
- 5-petal spinning floating orb morphs via a 2nd-order velocity-preserving spring into a unified wavy-cloud panel, adapts expansion direction to portrait/landscape space, glides freely on drag with spring edge snapping, and offers optional **Edge Liquid Gravity** and **Orb Tap Sound** toggles in Settings.
- **Android 16+ Standard Live Updates**: Pure AOSP Promoted Ongoing Notifications (zero vendor SDKs) showing status-bar pill state, translation language, and Record & Send progress (`Notification.ProgressStyle`) with quick actions.

### 5. Local MCP Voice Control (Optional)
- Built-in local-only MCP server (disabled by default, protected by a random Bearer token) enabling local AI agents to control voice modes, voices, translation, and previews.

---

## Quick Start

1. **Install**: Download the latest `PhantomVoice-v*-release.apk` from [Releases](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest) (**Android 14+**, `arm64-v8a`).
2. **Pick a Backend**:
   - **Non-Root (Recommended)**: Install and start [Shizuku](https://shizuku.rikka.app/) via Wireless Debugging, then select Shizuku and authorize under *Settings → 01*.
   - **Root (KernelSU)**: Grant superuser permission to `com.phantomvoice.app` in KernelSU Manager.
3. **Add API Key**: Open *Settings → 03 Doubao Speech Service*, paste your Volcengine `X-Api-Key` (with Streaming ASR & Seed TTS 3.0 enabled), and test voice preview. For Live Translation, configure Ark or LiveInterpret 2.0 in *Settings → 04*.
4. **Whitelist & Start**: Select target apps in the *Apps* tab, return to *Console*, and tap Start. Switch to a target app to bring up the floating wavy orb.

---

## Developers & Technical Docs

- For the Zero-Hook dual-backend audio bridge, IPC protocol, bidirectional translation pipelines, three-layer floating orb internals, and MCP security model, see **[ARCHITECTURE_EN.md](./ARCHITECTURE_EN.md)**.
- Build from source (requires **JDK 21**, **Gradle 9.x**, and **Android SDK 37.2** with `sdk.dir` in `local.properties`; without a release keystore, use `:app:assembleDebug`):
  ```bash
  gradle :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
  ```

---

## Privacy & Disclaimer

- **Strict Isolation**: Core system processes, this app itself, and cellular phone calls are excluded by design, yielding automatically during phone calls.
- **Privacy**: API keys stay strictly in private app storage with cloud backup disabled, connecting directly to official Volcengine APIs with zero third-party relay.
- **Disclaimer**: Provided strictly for personal research, accessibility, cross-language communication, and lawful entertainment. Please comply with applicable laws and platform terms of service.

---

## Acknowledgements

- **[Shizuku](https://github.com/RikkaApps/Shizuku)** — Enables clean, reliable non-Root access to Android system audio routing APIs.
- **[KernelSU](https://github.com/tiann/KernelSU)** — Provides controlled kernel-level privilege boundaries for the Root backend.

---

## License & Contact

- **License**: [GNU General Public License v3.0 (GPL-3.0)](./LICENSE)
- **Repository**: [github.com/dafeiyu-ya/PhantomVoice](https://github.com/dafeiyu-ya/PhantomVoice)
- **Contact**: [dafeiyu.ai@gmail.com](mailto:dafeiyu.ai@gmail.com)
