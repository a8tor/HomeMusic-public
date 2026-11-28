"""Bounded, internal-only Deezer preview analysis and queue ingestion."""

import asyncio
import re
import tempfile
from pathlib import Path

import httpx
import numpy as np

from .audio import AudioError, _run
from .energy import energy_score

MAX_ITEMS = 4
MAX_BYTES = 1024 * 1024
TIMEOUT = 2.5
PCM_SCALE = "pcm-v1"
# Match the whole authority and a Deezer MP3 object path; never follow redirects.
_URL = re.compile(r"https://(?:cdnt-preview|cdn-preview)\.dzcdn\.net/"
                  r"api/[0-9]+/[0-9]+/(?:[0-9a-f]/){4}[0-9a-f]{32}\.mp3(?:\?[!-~]+)?")


def valid_url(url: str) -> bool:
    return len(url) <= 2048 and bool(_URL.fullmatch(url))


async def pcm(url: str, *, sr: int, seconds: float, client: httpx.AsyncClient) -> np.ndarray:
    if not valid_url(url):
        raise AudioError("invalid Deezer preview")
    with tempfile.TemporaryDirectory(prefix="dz-preview-") as directory:
        path = Path(directory) / "preview.mp3"
        try:
            async with asyncio.timeout(TIMEOUT):
                async with client.stream("GET", url, follow_redirects=False,
                                         headers={"Accept-Encoding": "identity"}) as response:
                    if response.status_code != 200 or response.headers.get("content-encoding", "identity") != "identity":
                        raise AudioError("not a Deezer audio response")
                    size = 0
                    with path.open("wb") as output:
                        async for chunk in response.aiter_raw(chunk_size=32768):
                            size += len(chunk)
                            if size > MAX_BYTES:
                                raise AudioError("Deezer preview too large")
                            output.write(chunk)
                code, out, _ = await _run(
                    "ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file", "-f", "mp3",
                    "-i", str(path), "-t", str(min(seconds, 30)), "-vn", "-ac", "1", "-ar", str(sr), "-f", "f32le", "-",
                )
        except (httpx.HTTPError, TimeoutError) as exc:
            raise AudioError("Deezer preview download/decode failed", retry=True) from exc
    if code or len(out) < sr * 4 or len(out) % 4:
        raise AudioError("invalid or short Deezer preview")
    wav = np.frombuffer(out, dtype="<f4")
    if not np.isfinite(wav).all() or np.max(np.abs(wav)) < 1e-4:
        raise AudioError("invalid or silent Deezer preview")
    return wav


async def estimate(url: str, client: httpx.AsyncClient) -> float | None:
    try:
        wav = await pcm(url, sr=16000, seconds=12, client=client)
        return await asyncio.to_thread(energy_score, wav, 16000)
    except (AudioError, OSError):
        return None
