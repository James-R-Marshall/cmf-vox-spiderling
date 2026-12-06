"""CMF Watch Vox Spiderling (`service/app.py`).

A lightweight wearable voice-bridge Spiderling managed by `AI_spider_mommy`.
Zero direct LLM/Whisper/TTS dependencies: all AI chat, speech-to-text, watch-tuned
speech synthesis, and local device secrets flow through the `AI_spider_mommy` Spine API
(`SPIDER_MOMMY_URL`).
"""
from __future__ import annotations

import os
import time
from pathlib import Path
from typing import Any

import httpx
from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, HTMLResponse
from pydantic import BaseModel

SPIDER_MOMMY_URL = os.environ.get("SPIDER_MOMMY_URL", "http://127.0.0.1:8790").rstrip("/")
SERVICE_ID = os.environ.get("SPIDER_SERVICE_ID", "cmf-vox-spiderling")
SERVICE_PORT = int(os.environ.get("SPIDER_SERVICE_PORT", "8795"))
TAILSCALE_IP = os.environ.get("SPIDER_TAILSCALE_IP", "127.0.0.1")
ASSETS_DIR = Path(os.environ.get("SPIDER_ASSETS_DIR", str(Path(__file__).resolve().parent.parent / "assets")))

DEFAULT_SYSTEM_PROMPT = (
    "You are Vox, a fast, helpful voice assistant running on the user's CMF Watch Pro 2 wrist screen. "
    "Keep responses concise, natural, and direct (1 to 3 short sentences, under 55 words unless asked "
    "for more detail). Plain text only, no markdown tables or code fences."
)

app = FastAPI(title="CMF Watch Vox Spiderling", version="0.1.3")


class VoxRequest(BaseModel):
    adpcm_b64: list[str] = []
    text: str | None = None
    speak: bool = False
    provider: str | None = None
    session_id: str = "wrist-main"


async def _mommy_get(path: str) -> dict[str, Any]:
    async with httpx.AsyncClient(timeout=10.0) as client:
        r = await client.get(f"{SPIDER_MOMMY_URL}{path}")
        r.raise_for_status()
        return r.json()


async def _mommy_post(path: str, payload: dict[str, Any], timeout: float = 60.0) -> dict[str, Any]:
    async with httpx.AsyncClient(timeout=timeout) as client:
        r = await client.post(f"{SPIDER_MOMMY_URL}{path}", json=payload)
        r.raise_for_status()
        return r.json()


def _find_companion_asset(filename: str) -> Path | None:
    cand = ASSETS_DIR / filename
    return cand if cand.is_file() else None


@app.get("/health")
async def health() -> dict[str, Any]:
    mommy_ok = False
    active_provider = "unknown"
    try:
        st = await _mommy_get("/api/v1/health")
        mommy_ok = bool(st.get("ok"))
        active_provider = st.get("default_provider", "unknown")
    except Exception:
        pass
    return {
        "ok": True,
        "service": SERVICE_ID,
        "version": "0.1.0",
        "spider_mommy_connected": mommy_ok,
        "spider_mommy_url": SPIDER_MOMMY_URL,
        "provider": active_provider,
        "tailscale_ip": TAILSCALE_IP,
        "port": SERVICE_PORT,
        "apk_ready": _find_companion_asset("VoxBridge.apk") is not None,
    }


@app.get("/v1/bootstrap")
async def bootstrap() -> dict[str, Any]:
    """Supplies watch MAC & Channel Key K from Spider Mommy's local gitignored vault over private Tailscale."""
    kv = {}
    provider = "claude_cli"
    try:
        kv_resp = await _mommy_get("/api/v1/kv/cmf_watch")
        kv = kv_resp.get("values", {})
        st = await _mommy_get("/api/v1/health")
        provider = st.get("default_provider", provider)
    except Exception:
        pass
    return {
        "watch_mac": kv.get("watch_mac", ""),
        "channel_key_hex": kv.get("channel_key_hex", ""),
        "server_url": f"http://{TAILSCALE_IP}:{SERVICE_PORT}",
        "provider": provider,
    }


@app.post("/v1/vox")
async def handle_vox(req: VoxRequest) -> dict[str, Any]:
    t0 = time.monotonic()
    print(f"[vox] POST /v1/vox: adpcm_blocks={len(req.adpcm_b64)}, text={req.text!r}, speak={req.speak}", flush=True)

    # 1. Delegate Speech-to-Text to AI_spider_mommy Spine
    transcript = (req.text or "").strip()
    if not transcript and req.adpcm_b64:
        stt = await _mommy_post(
            "/api/v1/speech/transcribe",
            {"format": "cmf_adpcm_8k", "adpcm_b64": req.adpcm_b64, "caller": SERVICE_ID},
            timeout=30.0,
        )
        transcript = (stt.get("text") or "").strip()

    if not transcript:
        msg = (
            "Watch sent 0 audio blocks — update vox.wp2app to v3 via the blue button in VoxBridge!"
            if not req.adpcm_b64 and not req.text
            else "I didn't catch any speech. Speak clearly near the watch and try again."
        )
        print(f"[vox] empty transcript (blocks={len(req.adpcm_b64)}) -> {msg}", flush=True)
        return {
            "transcript": "(no audio received)" if not req.adpcm_b64 and not req.text else "(no speech heard)",
            "reply": msg,
            "provider": "spider_mommy",
            "tts_adpcm_b64": [],
            "latency_ms": int((time.monotonic() - t0) * 1000),
        }

    # 2. Delegate AI Reasoning to AI_spider_mommy Spine (never touches LLM CLIs/keys directly!)
    chat = await _mommy_post(
        "/api/v1/ai/chat",
        {
            "caller": SERVICE_ID,
            "session_id": req.session_id,
            "system_prompt": DEFAULT_SYSTEM_PROMPT,
            "prompt": transcript,
            "provider": req.provider,
        },
        timeout=60.0,
    )
    reply = chat.get("reply", "")
    used_provider = chat.get("provider", "spider_mommy")

    # 3. Delegate Watch-Tuned TTS to AI_spider_mommy Spine if SPK ON
    tts_blocks: list[str] = []
    if req.speak and reply:
        tts = await _mommy_post(
            "/api/v1/speech/synthesize",
            {"text": reply, "output_format": "cmf_wp2_adpcm_8k", "caller": SERVICE_ID},
            timeout=25.0,
        )
        tts_blocks = tts.get("adpcm_b64", [])

    # 4. Publish telemetry event onto Spider Mommy Event Bus
    try:
        await _mommy_post(
            "/api/v1/events",
            {
                "source": SERVICE_ID,
                "kind": "vox.turn.completed",
                "data": {"transcript": transcript, "provider": used_provider},
            },
            timeout=3.0,
        )
    except Exception:
        pass

    return {
        "transcript": transcript,
        "reply": reply,
        "provider": used_provider,
        "tts_adpcm_b64": tts_blocks,
        "latency_ms": int((time.monotonic() - t0) * 1000),
    }


@app.get("/download/{asset_name}")
async def download_asset(asset_name: str):
    if asset_name not in ("VoxBridge.apk", "vox.wp2app", "vox-bridge.apk"):
        raise HTTPException(404, "Unknown companion asset")
    lookup = "VoxBridge.apk" if asset_name == "vox-bridge.apk" else asset_name
    p = _find_companion_asset(lookup)
    if not p:
        raise HTTPException(404, f"{lookup} not found in {ASSETS_DIR}")
    media = "application/vnd.android.package-archive" if lookup.endswith(".apk") else "application/octet-stream"
    return FileResponse(p, media_type=media, filename=lookup)


@app.get("/", response_class=HTMLResponse)
async def spiderling_ui() -> str:
    apk_ok = _find_companion_asset("VoxBridge.apk") is not None
    wp2_ok = _find_companion_asset("vox.wp2app") is not None
    return f"""<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>CMF Watch Vox • Spiderling</title>
<style>
  body {{ font-family: system-ui, sans-serif; background: #0b0e14; color: #f1f5f9; max-width: 580px; margin: 24px auto; padding: 0 16px; }}
  .card {{ background: #151a24; border: 1px solid #263044; border-radius: 16px; padding: 18px; margin-bottom: 16px; }}
  h1 {{ font-size: 1.3rem; margin: 0 0 6px; color: #ff5a1f; }}
  .pill {{ display:inline-block; background:#1e293b; color:#38bdf8; padding:4px 10px; border-radius:999px; font-size:0.8rem; margin-bottom:10px; }}
  .btn {{ display: inline-block; background: #ff5a1f; color: #fff; text-decoration: none; border: none; padding: 11px 16px; border-radius: 10px; font-weight: 600; cursor: pointer; margin-right: 8px; margin-top: 6px; }}
  .btn.sec {{ background: #263044; }}
  input {{ background: #0b0e14; color: #fff; border: 1px solid #334155; border-radius: 8px; padding: 10px; width: 100%; box-sizing: border-box; margin: 8px 0; }}
  pre {{ white-space: pre-wrap; background: #0b0e14; padding: 12px; border-radius: 10px; border: 1px solid #1e293b; font-size: 0.9rem; }}
</style></head><body>
  <div class="card">
    <span class="pill">Managed by AI_spider_mommy</span>
    <h1>CMF Watch Vox Spiderling (v0.1.0)</h1>
    <p>Tailscale Endpoint: <code>http://{TAILSCALE_IP}:{SERVICE_PORT}</code><br>
       Mother Hub Spine: <code>{SPIDER_MOMMY_URL}</code></p>
    {"<a class='btn' href='/download/VoxBridge.apk'>Download VoxBridge.apk</a>" if apk_ok else ""}
    {"<a class='btn sec' href='/download/vox.wp2app'>Download vox.wp2app</a>" if wp2_ok else ""}
  </div>
  <div class="card">
    <h3>Test Voice/Text Turn via Spider Mommy Spine</h3>
    <input id="q" value="Give me a quick one-sentence wrist check-in!">
    <button class="btn" onclick="ask()">Send through Spine</button>
    <pre id="out">Ready.</pre>
  </div>
<script>
async function ask() {{
  document.getElementById('out').textContent = 'Asking AI_spider_mommy spine...';
  const text = document.getElementById('q').value;
  const r = await fetch('/v1/vox', {{method:'POST', headers:{{'Content-Type':'application/json'}}, body: JSON.stringify({{text, speak: true}})}});
  const j = await r.json();
  document.getElementById('out').textContent = `Provider: ${{j.provider}} (${{j.latency_ms}} ms)\\nSpeaker ADPCM blocks: ${{j.tts_adpcm_b64.length}}\\n\\nReply: ${{j.reply}}`;
}}
</script></body></html>"""
