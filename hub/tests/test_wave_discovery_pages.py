from unittest.mock import AsyncMock

import pytest

from app.api.schemas import WaveFilters
from app.mixes import build, filters, wave
from app.mixes.taste import TasteTrack

from .test_wave import profile, tr


@pytest.mark.parametrize("source,start,step", [("deezer", 0, 12), ("lastfm", 1, 1)])
async def test_page_cursor_is_independent_persisted_and_stops_on_repeat(source, start, step):
    state = wave.State()
    fetch = AsyncMock(side_effect=lambda query, offset, limit: ([query], offset + step))

    async def page(st, query):
        return await wave._discovery_page(st, source, query, start, 12, fetch, str)

    assert await page(state, "a") == ["a"]
    assert await page(state, "b") == ["b"]
    state = wave.State.load(state.dump())
    assert await page(state, "a") == []
    assert await page(state, "a") == []
    assert [call.args[:2] for call in fetch.await_args_list] == [("a", start), ("b", start), ("a", start + step)]


def test_language_queries_are_hints_not_matches():
    for lang in ("ru", "foreign"):
        f = WaveFilters(lang=lang)
        assert wave._deezer_queries(f) and wave._lastfm_tags(f)
    f = WaveFilters(lang="foreign", genres=["jazz"])
    assert "english jazz" in wave._deezer_queries(f) and "english jazz" in wave._lastfm_tags(f)
    item = build.Cand(tr(1, "Artist").model_copy(update={"title": "Song", "genre": "Jazz"}))
    assert not filters.fit(item, f, 4)


async def test_known_profile_is_served_in_distinct_batches(monkeypatch):
    monkeypatch.setattr(wave, "POOL_LOW", 2)
    p = profile()
    for i in range(1, 4):
        t = tr(i)
        p.tracks[t.ref] = TasteTrack(key=t.ref, ref=t.ref, artist=t.artist, title=t.title, score=10-i, track=t)
        p.by_id[t.ref] = t.ref
    f = WaveFilters(lang="ru", familiarity="known")
    rt = wave.Runtime(1, "normal", wave.State(filters=f), profile=p)
    assert [t.ref for t in await wave._discovery_profile(rt, f)] == ["dz:1", "dz:2"]
    assert [t.ref for t in await wave._discovery_profile(rt, f)] == ["dz:3"]
    assert not await wave._discovery_profile(rt, f)


async def test_pcm_filters_first_and_rechecks_index_projection(monkeypatch):
    f = WaveFilters(energy="low", genres=["jazz"])
    st = wave.State(taste_model="v2", filters=f)
    rt = wave.Runtime(1, "normal", st)
    eligible = build.Cand(tr(1).model_copy(update={"genre": "Jazz"}))
    excluded = build.Cand(tr(2).model_copy(update={"genre": "Rock"}))
    previews = AsyncMock(return_value="https://cdnt-preview.dzcdn.net/api/1/1/a/b/c/0/abcdef0123456789abcdef0123456789.mp3")
    monkeypatch.setattr(wave.svc, "deezer", object())
    monkeypatch.setattr(build, "_preview", previews)
    monkeypatch.setattr(wave.embedder, "configured", lambda: True)
    energies = AsyncMock(side_effect=[{eligible.key: None}, {eligible.key: 0.3}])
    pcm = AsyncMock(return_value={eligible.key: 0.3})
    monkeypatch.setattr(wave.embedder.EmbedderClient, "energies", energies)
    monkeypatch.setattr(wave.embedder.EmbedderClient, "preview_energies", pcm)
    await wave._fetch_energy(st, [excluded, eligible])
    previews.assert_awaited_once_with(eligible.track)
    assert pcm.await_args.kwargs == {"index": True}
    assert st.energy == {eligible.key: None} and eligible.wave_pcm_energy == 0.3
    st.put(eligible)
    assert eligible.track.ref in st.pool_relaxed  # PCM 0.3 isn't calm; projection 0.3 is.
    await wave._refresh_energy(rt)
    assert energies.await_count == 1
    st.energy_checks[eligible.key] = (1, 0)
    await wave._refresh_energy(rt)
    assert eligible.track.ref in st.pool and st.energy[eligible.key] == 0.3
    pcm.assert_awaited_once()
