<div align="center">

# PhantomVoice Architecture

[简体中文](./ARCHITECTURE.md) · **English** · [Back to README](./README_EN.md)

</div>

> This document strictly reflects the **v2.4.10** codebase for developers exploring the Zero-Hook dual-independent `AudioPolicy` bridge, bidirectional live translation & Record-and-Send voice translation pipelines, Android 16+ standard Live Updates, three-layer floating orb architecture, and local loopback MCP server.

---

## 1. Package & Module Layout

PhantomVoice is a single-module Android application (Kotlin + Jetpack Compose + Coroutines, `minSdk 34` / `compileSdk 37 (minorApiLevel 2)` / `targetSdk 37`, Android 14–17, `arm64-v8a`) cleanly organized into 9 packages:

```text
com.phantomvoice.app
├── MainActivity.kt / PhantomVoiceApp.kt       # App entry, process-shared SettingsStore, edge-to-edge & permissions
├── bridge/                                    # Zero-Hook AudioPolicy dual-backend bridge & IPC
│   ├── AudioBridgeHost.kt                     # Host manager: spawn, supervise & tear down Root/Shizuku child
│   ├── AudioBridgeChildMain.kt                # Controlled child process (uid=1000 / uid=2000)
│   ├── AudioBridgeProtocol.kt                 # Binary framing (magic sync, 24B token, audio & telemetry)
│   ├── ShizukuBridgeHelper.kt                 # Shizuku availability, permission & status helper
│   └── PcmResampler.kt                        # 16k/24k ↔ 48kHz linear resampling & decimation
├── engine/                                    # Core audio pipelines & acoustic safety
│   ├── VoiceChangerPipeline.kt                # 3-mode state machine (Realtime Chat / Translate / Record & Send)
│   ├── RemoteTranslationPipeline.kt           # Whitelisted downlink capture → live translation → subtitles / TTS
│   ├── HostMicCapture.kt                      # Host 16kHz physical mic capture (Root backend)
│   ├── LocalAudioPlayers.kt                   # SmoothPreviewPlayer (preview) & LocalMonitorPlayer (ear monitor)
│   └── HeadsetAudioGuard.kt                   # Headset output observer & speaker echo protection
├── doubao/                                    # Volcengine Doubao streaming protocols
│   ├── DoubaoCodecs.kt                        # Binary WebSocket codecs (BigModel ASR / Seed TTS 3.0)
│   └── DoubaoStreamingClients.kt              # Streaming ASR, TTS 3.0 connection pool & clause emitter
├── translation/                               # Decoupled dual translation engines
│   ├── TranslationModels.kt                   # Language normalization, pair resolution & engine interfaces
│   ├── VolcArkTranslationEngine.kt            # Engine A: Volcengine Ark Seed Translation (ordered prefetch)
│   └── VolcLiveInterpret2Engine.kt            # Engine B: Seed LiveInterpret 2.0 (Protobuf voice cloning)
├── service/                                   # Foreground orchestration, Live Updates & state hub
│   ├── VoiceChangerService.kt                 # Primary FGS coordinating bridge, pipelines, overlays & call yield
│   ├── LiveUpdateNotificationHelper.kt        # Android 16+ AOSP Live Updates (Promoted Ongoing / ProgressStyle)
│   ├── PhantomRuntimeHub.kt                   # Unidirectional reactive RuntimeSnapshot hub (+ withSettings projection)
│   └── StartPreflightGuard.kt                 # Shared SSOT preflight checks (apps, keys, Shizuku/Root) for UI/Service/MCP
├── overlay/                                   # Dedicated WindowManager overlay layer
│   ├── FloatingOverlayController.kt           # Three-layer decoupled wavy floating orb (+ optional expand SFX)
│   ├── SubtitleOverlayController.kt           # Adaptive compact click-through bilingual subtitle bar
│   └── OverlayTextInputActivity.kt            # Floating warm-paper text-to-voice sheet (live state sync + tags)
├── mcp/                                       # Local loopback MCP server
│   ├── McpServerService.kt                    # Lightweight standby service & optional 1px keep-alive anchor
│   ├── LocalMcpHttpServer.kt                  # Loopback 127.0.0.1 HTTP server + constant-time token check
│   ├── McpProtocolRouter.kt                   # JSON-RPC 2.0 / Streamable HTTP router
│   ├── PhantomMcpToolExecutor.kt              # 7 business tools with strict isolation checks
│   ├── McpRuntimeHub.kt                       # MCP runtime snapshot
│   └── McpEngineLaunchActivity.kt             # Controlled trampoline for background MCP engine start
├── data/                                      # Persistence, pure domain transitions, voice presets & whitelist
│   ├── PhantomSettings.kt                     # Immutable kotlinx.serialization settings model
│   ├── SettingsStore.kt                       # DataStore persistence & bounds sanitization (shared via PhantomVoiceApp)
│   ├── SettingsTransitions.kt                 # Pure Kotlin SSOT state reducers (scene rules, anti-idle-burn, fallbacks)
│   ├── JsonSafeExt.kt                         # Null-safe Android org.json string helpers (prevents literal "null")
│   ├── DoubaoVoicePresets.kt                  # 69 built-in Doubao 3.0 voices & custom voice-cloning presets
│   └── AppWhitelistProvider.kt                # Third-party app scanner, hard isolation & icon cache
└── ui/                                        # Warm Minimalism Jetpack Compose UI
    ├── MainScreen.kt                          # 3-tab kept-alive shell (Console / Apps / Settings)
    ├── TargetAppsTab.kt                       # Whitelist search & grouped paper cards
    ├── SettingsTab.kt                         # Sections 01–07 settings, diagnostics & open-source info
    ├── ManualScreen.kt                        # Built-in 4-chapter swipeable manual
    ├── VoicePickerSheet.kt                    # Voice picker, custom 3.0 editor & inline preview
    ├── RemoteListenSheet.kt                   # Downlink remote-listen configuration sheet
    ├── LanguagePickerSheet.kt                 # 5-way independent language picker sheet (incl. Record & Send translate)
    ├── EditorialBottomSheet.kt                # Gesture-dismissible warm paper bottom sheet container
    ├── PhantomDesignTokens.kt                 # Color palette, haptic press modifiers & shared components
    └── PhantomViewModel.kt                    # UI state orchestration, preflight & connectivity tests
```

---

## 2. Zero-Hook Dual-Backend Audio Bridge (`bridge/`)

### 2.1 Native AudioPolicy Routing
PhantomVoice never injects into or modifies target processes. Instead, a short-lived controlled child process registers two scoped `r_submix` mixes via Android's native `AudioPolicy`:

1. **Independent Uplink Virtual Microphone `AudioPolicy` (Mix 1: `MIX_ROLE_INJECTOR` + `ROUTE_FLAG_LOOP_BACK`)**:
   - Scoped via `RULE_MATCH_UID` strictly to user-selected third-party app UIDs (hard-excluding `< 10000` system processes, this app, and protected packages).
   - Registered once per bridge lifetime and never unregistered when switching scenes, toggling remote voice dubbing, or editing downlink tracks, keeping active VoIP uplink unbroken.
   - When a whitelisted app opens recording, AudioFlinger routes its input to the virtual track where synthesized 48kHz stereo PCM16 (with -78 dBFS idle comfort noise) is continuously injected.
2. **Independent Downlink Whitelisted Playback Capture `AudioPolicy` (Mix 2: `MIX_ROLE_PLAYERS`, in-place `LOOP_BACK_AND_RENDER` / `LOOP_BACK` hot-swap)**:
   - Dynamically activated only in Live Translation mode when *Listen to Remote* is enabled.
   - Defaults to `LOOP_BACK_AND_RENDER` across user-selected downlink tracks (defaulting to Voice Communication + Media + Unknown while excluding `USAGE_GAME`), so original remote speech and game footsteps render losslessly alongside floating bilingual subtitles (LiveInterpret 2.0 `s2t` / Ark text-only).
   - When the user enables *Translate Remote Voice* while wearing a headset (or adjusts the 4 selectable downlink tracks), the host sends `TYPE_RECONFIG_REMOTE_POLICY` with an incrementing `policyRev` to hot-rebuild Mix 2 in place without touching Mix 1: all selected tracks switch to `ROUTE_FLAG_LOOP_BACK` (unselected tracks such as `USAGE_GAME` continue rendering normally), LiveInterpret 2.0 switches to `s2s` (real-time streaming subtitles + bounded whole-sentence / 2.4s high-watermark adaptive streaming audio fed in 160ms slices for gapless low-latency playback) and Ark uses its independent 3.0 TTS pool (with onset prewarm). The child echoes `policyRev`, `remoteCaptureReady`, and `muteOriginalActive`, automatically falling back to `LOOP_BACK_AND_RENDER` if capture fails or headset is unplugged.
3. **System Awareness, Real Readiness & Auto-Yield**:
   - The child only reports `state="running"` after the virtual injector track and required mic capture are initialized, while host launch uses cancellation-safe handoff to prevent orphan processes on rapid cancel.
   - `AudioRecordingCallback` detects target app recording start/stop and simultaneous active whitelisted UID counts (driving *Record & Send* auto-injection, immediate early-release abort, and multi-target conflict pausing).
   - `TelephonyCallback` + `AudioManager.mode` polling + child-process 250ms watchdog monitor cellular calls (`MODE_IN_CALL` / `MODE_RINGTONE`), advancing launch generation, unregistering `AudioPolicy` on calls, and restoring only if the user still intends to run.
4. **Concurrent Recording Policy**:
   - Both backends use standard AOSP `AudioSystem.setA11yServicesUids` to permit concurrent capture (with an extra ColorOS safeguard on OPLUS Root devices) and recompute/restore system accessibility UIDs on exit.

### 2.2 Root vs Shizuku IPC Architecture

```mermaid
flowchart LR
    subgraph Host["PhantomVoice Host Process (App UID)"]
        SVC["VoiceChangerService"]
        HOST["AudioBridgeHost"]
        MIC["HostMicCapture\n(Root Mode)"]
    end

    subgraph ChildRoot["Root Child (uid=1000 / KernelSU)"]
        CR["AudioBridgeChildMain\nAbstract LocalSocket\nSO_PEERCRED + 24B Token"]
    end

    subgraph ChildShizuku["Shizuku Child (uid=2000 / shell)"]
        CS["AudioBridgeChildMain\nAnonymous stdio Pipe\nMagic Sync + 24B Token\nIn-Child Mic Capture"]
    end

    SVC --> HOST
    MIC --> HOST
    HOST -- "Root Backend" --> CR
    HOST -- "Shizuku Backend" --> CS
    CR --> AP["Android AudioFlinger\nAudioPolicy + r_submix"]
    CS --> AP
```

- **Root (KernelSU)**: Launches `uid=1000` via `su --ksu-no-new-privs`, communicating over an abstract-namespace `LocalSocket` verified with `SO_PEERCRED` and a per-session 24-byte random token.
- **Shizuku (Non-Root)**: Launches the same `AudioBridgeChildMain` as `com.android.shell` (`uid=2000`) via `Shizuku.newProcess`, exchanging binary protocol frames over process-private anonymous `stdin/stdout` pipes (magic sync + 24-byte token) with physical mic capture performed directly inside the child process to stay fully compliant with non-Root `u:r:shell:s0` SELinux rules. Includes explicit `Context` fallback for Android 16/17 `AudioPolicy` track creation.

---

## 3. Voice Changing & Bidirectional Translation Pipelines (`engine/` + `doubao/` + `translation/`)

### 3.1 Uplink Pipeline (You → Remote)

```mermaid
flowchart TD
    M["Physical Mic 16kHz MONO PCM16"] --> VAD["VoiceChangerPipeline\nDual-Threshold Hysteresis VAD + 400ms Pre-roll + Speaker Echo Gate"]
    VAD -->|"Passthrough"| INJ["AudioBridgeHost\n24k/16k → 48kHz Inject"]
    VAD -->|"Mute"| SIL["Silence / Comfort Noise"]
    VAD -->|"Realtime Chat / Record & Send (opt. Translate)"| ASR["Doubao Streaming ASR\nBigModel Async"]
    ASR --> SPLIT["IncrementalClauseEmitter / Optional Record Ark Translate"]
    SPLIT --> TTS["Doubao TTS 3.0 Pool\n69 Built-in + Custom Clones"]

    VAD -->|"Translate · Engine A (Ark)"| ASR2["Doubao ASR (zh/en Streaming / Multilingual Nostream)"]
    ASR2 --> ARK["VolcArkTranslationEngine\nOrdered Parallel Prefetch"]
    ARK --> TTS

    VAD -->|"Translate · Engine B (AST 2.0)"| AST["VolcLiveInterpret2Engine\nProtobuf End-to-End Speech Translation\nauto→zh/en & Float32 → PCM16"]

    TTS --> PACE["450ms Gap-Safe Prebuffer / AST2 2.4s High-Watermark + HW-Clock Direct Feed (≤2.5s cap)"]
    AST --> PACE
    PACE --> INJ
    PACE -. "Optional (Headset-Gated)" .-> MON["LocalMonitorPlayer\nLow-Latency Monitor"]
```

### 3.2 Downlink Pipeline (Remote → You)

```mermaid
flowchart LR
    APP["Whitelisted App Downlink Audio"] --> CAP["AudioPolicy MIX_ROLE_PLAYERS (4 selectable tracks)\nSubtitles: LOOP_BACK_AND_RENDER (keeps original)\nVoice Dubbing: LOOP_BACK (mutes selected tracks)"]
    CAP -->|"48k → 16kHz"| REM["RemoteTranslationPipeline"]
    REM -->|"Engine A: Ark"| R1["Doubao ASR (zh/en Streaming / Multilingual Route)\n→ Ark Translate (Subtitles / Independent 3.0 TTS Pool)"]
    REM -->|"Engine B: AST 2.0"| R2["LiveInterpret 2.0\nSubtitles s2t / Spoken s2s"]
    R1 --> SUB["SubtitleOverlayController\nClick-Through Bilingual Bar (independently toggleable)"]
    R2 --> SUB
    R1 -. "Translate Remote Voice (Headset-Gated)" .-> EAR["LocalMonitorPlayer\nStreaming Translated Audio to Headset"]
    R2 -. "Translate Remote Voice (Headset-Gated)" .-> EAR
```

### 3.3 Acoustic Safety & Concurrency Guarantees
- **Actual AudioTrack Routing & Lock-Free Flush (`HeadsetAudioGuard` + `LocalMonitorPlayer`)**: Live ear-monitor and remote translated readout require a connected wired/USB/Bluetooth headset; `LocalMonitorPlayer` uses generation-tagged queue chunks (`TaggedAudioChunk`) and non-blocking silence keepalive to eliminate flush deadlocks, stale-chunk writes, and dropped first chunks; `AudioRouting.OnRoutingChangedListener` immediately flushes and resets state if the actual route falls back to the built-in speaker/earpiece. Unplugging disables both after an 800ms debounce.
- **Record & Send Transaction Ownership & Voice Translation**: New record or text synthesis requests disarm any prior `READY` clip synchronously before local validation; ASR requires a confirmed server `isFinal` packet (`AsrEndReason.FINAL_PACKET`) before auto-staging; when *Voice-Changing Translation* is enabled, both pre-recorded speech and text synthesis route through `VolcArkTranslationEngine` (auto-detect source -> independent `recordTargetLang`) before Seed TTS 3.0 synthesis while preserving bilingual source/translated state; commits, clears, rearms, and target-app recording callbacks coordinate under `stagedLock` and `activeStagedOwnerSeq`, preventing naturally completed `DONE` clips from resurrecting to `READY` on concurrent release.
- **Same-Epoch Ordering & Multilingual ASR**: All 12 non-zh/en languages pass official `audio.language` tags on `bigmodel_nostream`; uplink and downlink enforce bounded same-epoch `turnSeq` ordering (`1800ms` wait cap) to prevent `[2, 1]` reversal or mismatched subtitles; Ark language switches cancel in-flight OkHttp calls immediately; floating subtitles fade strictly on real subtitle events with errors prioritized over stale translations.
- **Record & Send Ear-Monitor**: Injection targets the virtual track while strictly isolating real-mic passthrough, allowing safe ear-monitor across both headset and speaker output.

---

## 4. Three-Layer Decoupled Floating Orb (`overlay/FloatingOverlayController.kt`)

Instead of resizing a single overlay window, the floating orb mounts **3 strictly ordered decoupled `WindowManager` windows**:

| Z-Order | Window | Size & Flags | Role |
| :--- | :--- | :--- | :--- |
| **Z=3 (Top)** | `orbWindow` | **Permanently fixed `64dp × 64dp`** | Hosts the 5-petal spinning orb (`WavyOrbView`) and long-press edge peek tab (`EdgeDockPeekView`). Zero `relayoutWindow` during expand/collapse/drawer transitions; instant full-screen drag, 2D spring edge snap, optional Edge Liquid Gravity, and optional expand tap SFX (`SoundPool`, loaded on demand only while visible and muted in silent/vibrate ringer modes) |
| **Z=2 (Middle)** | `panelWindow` | Pre-allocated once per open: `316dp × (76dp + adaptive drawer)` | Hosts the unified wavy-cloud control bar and scrollable voice/language drawer (`WavyPanelLayout`, shared across Live Translation and Record & Send). Chooses expand direction & drawer height from real available screen space in portrait and landscape; pure GPU 120Hz morph with zero window resizing |
| **Z=1 (Bottom)** | `badgeWindow` | `68dp × 28dp`, `FLAG_NOT_TOUCHABLE` | Centered text-only warm-paper status pill beneath the orb; fades out on expand and in on collapse with full touch passthrough |

**Unified Wavy-Cloud Morph**: `morphX` and drawer height `morphY` are driven by a 2nd-order velocity-preserving spring on the same VSync loop across `panelWindow` and `orbWindow`. Between `0 → 0.30`, `orbWindow` smoothly relaxes its petals, shadow, and edge gravity into a clean circular avatar embedded seamlessly inside `panelWindow`'s single outer wavy cloud with continuous velocity on mid-flight direction reversals.

**Android 16+ Standard Live Updates (`service/LiveUpdateNotificationHelper.kt`)**: Uses standard AOSP APIs (`POST_PROMOTED_NOTIFICATIONS`, `Notification.EXTRA_REQUEST_PROMOTED_ONGOING`, `setShortCriticalText`, `Notification.ProgressStyle`) on API 36+ to display channel state, translation language, and Record & Send synthesis/injection progress in the status-bar pill with quick actions, falling back cleanly to a silent foreground notification on Android 14–15 or when disabled.

---

## 5. Local Loopback MCP Architecture (`mcp/`)

- **Network Boundary**: `LocalMcpHttpServer` binds strictly to `127.0.0.1` (default port `18765`) with bounded concurrent and queued connection limits. `McpProtocolRouter` validates `Origin` per MCP 2025-11-25 (returning `403` on non-loopback origins against DNS rebinding) and enforces fail-closed constant-time verification of a 128-bit (32-hex-char) random `Bearer Token` on all `/mcp` business requests (`OPTIONS` and `/health` are unauthenticated lightweight probes exposing no secrets).
- **Protocol**: `McpProtocolRouter` speaks JSON-RPC 2.0 / Streamable HTTP (`initialize`, `tools/list`, `tools/call`) alongside local AI agent discovery.
- **Security & Privacy**: Exposes 7 controlled tools (`get_status`, `list_voices`, `list_target_apps`, `start_voice_changer`, `stop_voice_changer`, `update_voice_settings`, `prepare_voice_message`); `get_status` omits sensitive live transcripts unless `include_transcript=true` is explicitly requested; `start_voice_changer` validates preflight checks before atomically persisting field-level setting patches; never reads or returns Volcengine API keys, and enforces three-layer UID hard isolation.

---

## 6. State Flow, UI & Tests (`ui/` + `service/` + `data/`)

- **Unidirectional State**: Persistent config flows from `SettingsStore` (DataStore + `kotlinx.serialization`) as `StateFlow<PhantomSettings>`; live telemetry, headset state, subtitles, and run state flow via `PhantomRuntimeHub`'s immutable `RuntimeSnapshot`.
- **UI, Overlay & Focus Discipline**: `MainScreen` keeps 3 tabs alive with `graphicsLayer` transitions while pairing `adjustResize|stateAlwaysHidden`, lifecycle/tab/scroll/sheet focus clearing, and `imePadding()`. `SubtitleOverlayController` adapts `WRAP_CONTENT` width to portrait/landscape/foldable screens (capped at 76% / 320dp), hides its header when locked, and fades only on new sentences (zero streaming flicker). `OverlayTextInputActivity` observes `PhantomRuntimeHub.snapshot` live while open.
- **Unit & Integration Test Suite**: **100+** tests under `app/src/test` (deterministic offline tests + 1 env-var-gated live cloud smoke test) covering binary bridge bounds, Shizuku Binder `isAlive` safety, gap-safe streaming prebuffer & stalled-turn skip, staged-clip transaction ownership (local-validation disarm, ASR missing-final rejection, late-commit isolation, mid-injection multi-target/UID conflict abort, natural-completion anti-resurrection guard, Record & Send bilingual voice translation, mute disarm, clear subtitle wipe & scoped cancel), Record & Send mic isolation, uplink/downlink cross-language & same-epoch ordering with stale-translation clearing, cancellable Ark translation & TTL fallback, 12-language ASR `audio.language` payload verification, AST 2.0 `auto→zh/en`, generation-tagged monitor flush guards, audio-verified downlink failure auto-restore, actual headset route guard, Android 16+ Live Update spec/dedup, floating orb mid-reversal continuity, subtitle error priority, and MCP Origin/auth/ambiguous-remove/truthful-ack/overflow/translation-preflight protections.
