import httpx
import numpy as np
import pytest

from app import deezer_preview as dz
from app.audio import AudioError

URL = "https://cdnt-preview.dzcdn.net/api/1/1/a/b/c/0/abcdef0123456789abcdef0123456789.mp3"


@pytest.mark.parametrize("url", ["http://127.0.0.1/a.mp3", URL.replace(".net/", ".net.example/"),
                                 URL.replace(".net/", ".net:443/"), URL.replace(".net/", ".net@localhost/")])
async def test_preview_rejects_outside_allowlist(client, url):
    out = await client.post("/energy/deezer-preview", json={"items": [{"key": "dz:1", "url": url}], "index": True})
    assert out.status_code == 422
    assert client.app.state.store.get("dz:1") is None


@pytest.mark.parametrize("oversized", [False, True])
async def test_preview_never_follows_redirect_or_decodes_oversized_body(monkeypatch, oversized):
    seen = []

    class Stream(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield b"a" * (dz.MAX_BYTES + 1)

    def handler(request):
        seen.append(str(request.url))
        if oversized:
            return httpx.Response(200, stream=Stream())
        return httpx.Response(302, headers={"location": "https://example.org/redirect"})

    async def no_decode(*args):
        pytest.fail("unsafe response reached the decoder")

    monkeypatch.setattr(dz, "_run", no_decode)
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler), follow_redirects=True) as client:
        with pytest.raises(AudioError):
            await dz.pcm(URL, sr=16000, seconds=12, client=client)
    assert seen == [URL]


async def test_fast_pcm_is_separate_from_index_projection(client, monkeypatch):
    async def fake_pcm(url, *, sr, seconds, client):
        assert url == URL
        return (0.2 * np.sin(2 * np.pi * 440 * np.arange(sr * 2) / sr)).astype(np.float32)

    monkeypatch.setattr(dz, "pcm", fake_pcm)
    out = await client.post("/energy/deezer-preview", json={"items": [{"key": "dz:1", "url": URL}], "index": True})
    assert out.status_code == 200, out.text
    assert out.json()["scale"] == "pcm-v1"
    assert out.json()["scores"]["dz:1"] is not None
    assert client.app.state.store.get("dz:1").kind == "deezer_preview"
    assert (await client.post("/energy", json={"keys": ["dz:1"]})).json() == {"dz:1": None}
    assert await client.app.state.worker.step() == 1
    assert (await client.post("/energy", json={"keys": ["dz:1"]})).json()["dz:1"] is not None
