# LocalAI v2.0 — 100% On-Device Vibe Coding & Talking Agent for Android

LocalAI runs **100% locally on your Android phone** using bundled native **`llama.cpp` (`b13854`) ARM64** binaries (with dynamic ARMv9.2 CPU backends and 16 KB page alignment) — **zero cloud APIs, zero Antigravity dependency, zero telemetry**.

## Direct APK Download (Pixel / Android ARM64)
- **APK:** [`releases/LocalAI-debug.apk`](https://github.com/TrevinCrew/LocalAI/raw/main/releases/LocalAI-debug.apk) (`com.localai.app`, v2.0.0, 28 MB)

## Included Abliterated / Uncensored GGUF Catalog (16 GB RAM Pixel Tuned)
Download directly inside the **Models** tab (with resumable HTTP Range support, live MB/s + ETA, local `.gguf` import, and custom HuggingFace URL support):

| Tier | Models | Size | Auto-Tuned Defaults |
| :--- | :--- | :--- | :--- |
| **8B / 9B (Fast)** | `Qwen3 8B Abliterated (Q4_K_M)`, `Qwen3.5 9B Abliterated (Q4_K_M)` | 4.68–5.24 GiB | `ctx 8192`, `q8_0` KV |
| **12B (Balanced)** | `Gemma 4 12B IT Abliterated (Q4_K_M)`, `Gemma 3 12B IT Abliterated (Q4_K_M)` | 6.80–6.87 GiB | `ctx 6144`, `q8_0` KV |
| **14B (Max 16 GB RAM)** | `Qwen3 14B Abliterated (IQ4_XS / Q4_K_M)`, `Qwen2.5-Coder 14B Abliterated (IQ4_XS / Q4_K_M)` | 7.55–8.38 GiB | `ctx 4096`, `q4_0` KV |

## Features
- **Vibe Agent Mode:** Multi-step autonomous on-device tool-calling agent (`list_files`, `read_file`, `write_file`, `patch_file`, `delete_file`, `search_files`, `run_shell`, `preview_app`) with Antigravity-style action cards.
- **Workspace + Offline Live Preview:** Manage local coding projects, edit & save code files, and run vibe-coded HTML/CSS/JS apps directly in an offline `WebView` with JS console output.
- **Local Voice Talking Agent:** On-device offline-preferred Speech-to-Text + sentence-by-sentence streaming Text-to-Speech, tap-to-interrupt barge-in, and optional hands-free continuous conversation loop.
- **TapAgent Local OpenAI API Server:** Foreground server on `http://127.0.0.1:8080/v1` with Local API Key auth so TapAgent and other local apps can call your on-device GGUF model offline.

## Building from Source
```bash
gradle :localai:testDebugUnitTest :localai:assembleDebug --no-daemon
```
