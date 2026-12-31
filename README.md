# LocalAI v2.1 — Hardened 100% On-Device Vibe Coding & Talking Agent for Android

LocalAI runs **100% locally on your Android phone** using bundled native **`llama.cpp` (`b13854`) ARM64** binaries (with dynamic ARMv9.2 CPU backends and 16 KB page alignment) — **zero cloud APIs, zero Antigravity dependency, zero telemetry, zero shell execution**.

## Direct APK Download (Pixel / Android ARM64)
- **APK:** [`releases/LocalAI-debug.apk`](https://github.com/TrevinCrew/LocalAI/raw/main/releases/LocalAI-debug.apk) (`com.localai.app`, **v2.1.0**, 28 MB)
- **Upgrade Note:** If you previously installed `LocalAI-debug.apk` from `TrevinCrew/TapAgent`, **uninstall the old LocalAI app first** (different debug signing certificate) and close any running background LocalAI server before installing v2.1.0.

## Built-In Hardware & OS Fail-Safes (v2.1.0)
- **Pre-Flight RAM, Thermal & Battery Guard:** Refuses to load a model if Android reports low memory, free RAM is below the model tier's safe floor, device temperature is `SEVERE+`, or unplugged battery is ≤ 12%.
- **Live 2-Second Watchdog:** Continuously monitors free RAM (< 1.5 GiB), Android `lowMemory`, thermal status (`SEVERE+`), unplugged battery (≤ 8%), and 10-minute idle timeout — automatically force-kills `llama-server` to protect your phone.
- **OS Memory & Crash Hooks (`LocalAiApplication`):** Instant lock-free kill of `llama-server` on `onTrimMemory`, `onLowMemory`, uncaught exceptions, and app exit (when TapAgent API server is stopped).
- **Crash-Loop Safe-Mode Recovery:** Tracks unclean exits while a model is active and automatically recovers in Safe Mode (`ctx 4096`, `q4_0` KV, `4` threads, no auto-load).
- **1-Tap Emergency `Free RAM` Kill Switch:** Always visible in the top header bar.
- **4 GiB Storage Buffer Guard:** Enforces ≥ 4 GiB free OS storage before and during every HTTPS GGUF download.
- **Zero Shell Execution & Sealed Offline Preview:** No `/system/bin/sh` tool; agent tools are strictly confined to app-private workspaces (2 MB/file, 100 files, 25 MB max) and lazy-loaded `WebView` previews block all external network requests.

## Included Abliterated / Uncensored GGUF Catalog (16 GB RAM Pixel Tuned)
| Tier | Models | Size | Auto-Tuned Defaults |
| :--- | :--- | :--- | :--- |
| **8B / 9B (Fast & Coolest)** | `Qwen3 8B Abliterated (Q4_K_M)`, `Qwen3.5 9B Abliterated (Q4_K_M)` | 4.68–5.24 GiB | `ctx 8192`, `q8_0` KV |
| **12B (Balanced)** | `Gemma 4 12B IT Abliterated (Q4_K_M)`, `Gemma 3 12B IT Abliterated (Q4_K_M)` | 6.80–6.87 GiB | `ctx 6144`, `q4_0` KV |
| **14B (Max 16 GB RAM)** | `Qwen3 14B Abliterated (IQ4_XS / Q4_K_M)`, `Qwen2.5-Coder 14B Abliterated (IQ4_XS / Q4_K_M)` | 7.55–8.38 GiB | `ctx 4096`, `q4_0` KV |

## Building from Source
```bash
gradle :localai:testDebugUnitTest :localai:assembleDebug --no-daemon
```
