# cmf-vox-spiderling

**CMF Watch Pro 2 Push-to-Talk Voice Agent & Android Tailscale Bridge** — built as a managed **Spiderling** service for [**AI_spider_mommy**](https://github.com/James-R-Marshall/AI_spider_mommy).

## Architecture

Instead of bundling heavy Whisper models or LLM credentials directly, `cmf-vox-spiderling` is a lightweight wearable gateway that delegates all AI & speech operations to the **AI_spider_mommy** host spine (`SPIDER_MOMMY_URL`):

```
[CMF Watch Pro 2: vox.wp2app]
   │ 8 kHz IMA ADPCM (4 KB/s) over BLE Channel Key K (coexists with Nothing X)
   ▼
[Android Companion: VoxBridge.apk]
   ├──► (Tailscale Primary) ──► [cmf-vox-spiderling :8795] ──► [AI_spider_mommy Spine :8790]
   │                                                              ├─ /api/v1/speech/transcribe (Whisper)
   │                                                              ├─ /api/v1/ai/chat (Claude/Codex CLI, Ollama, APIs)
   │                                                              ├─ /api/v1/speech/synthesize (Watch-EQ 8kHz TTS)
   │                                                              └─ /api/v1/kv/cmf_watch (Local Vault)
   └──► (Offline Fallback)  ──► [On-Phone Local LLM + Android TTS]
```

## Components Included

- **`service/` + `spiderling.json`:** Managed Python FastAPI spiderling installed & supervised automatically from GitHub Releases by `AI_spider_mommy`.
- **`watch-app/` (`vox.wp2app`):** Native `no_std` Rust app for CMF Watch Pro 2 (`1.0.0.73-fmc`, ABI 1.3) with AGC microphone capture, Crown-scrollable `Inter 20px` UI, and `SPK ON/OFF` watch-speaker playback.
- **`android-app/` (`VoxBridge.apk`):** Native Kotlin foreground BLE service implementing CMF Channel Key `K` (`0x90A5` / `0xB0A6`), Tailscale relay, and local offline fallback.

## Installing via AI_spider_mommy

1. Open your **AI_spider_mommy** Hub (`http://127.0.0.1:8790`).
2. Click **Install & Start** on **CMF Watch Vox Bridge** (`James-R-Marshall/cmf-vox-spiderling`).
3. Download **`VoxBridge.apk`** onto your Android phone directly from the Spider Mommy Hub (or from the GitHub Releases page), enter your Tailscale server URL (`http://<tailscale-ip>:8795`), tap **1-Tap Sync Config**, and tap **Start Watch Bridge**.
