# ITACHI 0.9.0 Android Edition

A hardened, native **Kotlin + Jetpack Compose** Android port of [techgptoffical/ITACHI (v0.9.0)](https://github.com/techgptoffical/ITACHI) — a local-first personal AI assistant with Guardian permissions, deterministic planning, knowledge-graph memory, dual-mode voice, GGUF offline model management, and holographic cockpit UI.

## Key Features
- **Holographic Cockpit & MIT Deep Focus Oculus**: 60 FPS animated iris with AGSL `RuntimeShader` (Android 13+) / Canvas fallback, featuring the MIT-licensed golden 12-line Deep Focus lattice.
- **Zero-Latency Sticky DecisionRouter (`< 1 ms`)**: Deterministic on-device 3-lane router (`LOCAL_FAST` / `CLOUD_FAST` / `CLOUD_DEEP`) with natural colloquial mobile voice fast-paths, 3-minute sticky phase continuity (preserving KV/prompt caching without extra cellular RTT or RAM), automatic golden Deep Focus iris activation, and optional Fast/Deep dual-model selection per provider.
- **Guardian Security Engine**: 43-capability risk taxonomy, one-time SHA-256 argument-bound approvals, instant Emergency Stop, SQLite append-only triggers, and `AndroidKeyStore` HMAC-SHA256 hash-chained audit ledger with signed JSONL export.
- **Multi-Provider BYOK AI + Privacy Gate**: Supports Gemini, OpenAI, Anthropic, OpenRouter, Groq, and Custom/Ollama (`127.0.0.1` / `[::1]`). When `cloud.private` is off, private tools and private user turns are strictly stripped from cloud requests.
- **Dual-Mode Voice**: Hardened Gemini Live bidirectional audio WebSocket (`VOICE_COMMUNICATION` + OEM hardware AEC/NS) with automatic Android native `SpeechRecognizer` + `TextToSpeech` fallback.
- **Android-Native Hands & Innovations**:
  - Optional `AccessibilityService` (blocks password fields, system settings, password managers, banking/payment apps, and cross-app stale clicks)
  - Optional draggable Floating Cockpit Orb (`specialUse` foreground service, Android 14/15 safe)
  - Android Quick Settings Tile (`ItachiTileService`)
  - Smart Share-Sheet Action Dialog (`ACTION_SEND` -> Save as `ASSUMED` memory / Extract task / AI summarize)
  - Customizable Workflow Macro chips (`workflows` SQLite table)
  - `WorkManager` daily WAL-checkpointed SQLite backup (7 rolling copies) + `BOOT_COMPLETED` reminder rescheduler
  - GGUF Offline Model Manager with RAM/Vulkan/storage checks, HTTP 416 recovery, and SHA-256 verification.

## Build & Test
```bash
gradle testDebugUnitTest assembleDebug
```
APK output: `app/build/outputs/apk/debug/app-debug.apk`

## Licence & Notice
Ported under the **MIT Licence** from `techgptoffical/ITACHI` v0.9.0. Uses the original MIT-covered cyan iris and golden 12-line Deep Focus lattice pattern (`NOTICE.md`).
