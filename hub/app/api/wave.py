"""«Моя волна» (MIXES.md 7): see app/mixes/wave.py."""

from __future__ import annotations

import logging
import time

from fastapi import APIRouter, Depends, HTTPException
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.schemas import PlayEventsOut, WaveNextIn, WaveNoFileIn, WaveOut, WaveStartIn, WaveTrackOut
from app.auth import current_user
from app.db import get_session
from app.library.owned import annotate_tracks
from app.mixes import wave
from app.models import User

router = APIRouter(prefix="/api/wave", tags=["wave"])
log = logging.getLogger(__name__)


async def track_outs(s: AsyncSession, cands: list, user_id: int) -> list[WaveTrackOut]:
    """The candidates as the API's tracks: the catalog record with the library state, the generator, the sound."""
    annotated = await annotate_tracks(s, [c.track for c in cands if c.track.source not in ("nd", "file")], user_id)
    by_ref = {t.ref: t for t in annotated}
    tracks: list[WaveTrackOut] = []
    for c in cands:
        base = by_ref.get(c.track.ref)
        d = base.model_dump() if base is not None else c.track.model_dump()
        d["preview_url"] = None  # waveform analysis is not a playback source
        if c.nd_song_id:
            d.update(owned=True, nd_song_id=c.nd_song_id, library_track_id=c.library_track_id or d.get("library_track_id"))
        g = wave.top_generator(c)
        tracks.append(WaveTrackOut(**d, generator=g, generator_title=wave.generator_title(g), familiar=bool(c.familiar),
                                   sim=c.sim))
    return tracks


async def wave_out(s: AsyncSession, b: wave.Batch, user_id: int) -> WaveOut:
    started = time.monotonic()
    tracks = await track_outs(s, b.tracks, user_id)
    recorded = None
    if b.recorded is not None:
        r = b.recorded
        recorded = PlayEventsOut(accepted=r.accepted, duplicates=r.duplicates, rejected=r.rejected)
    kept = [t if t.ref == ref else t.model_copy(update={"ref": ref}) for ref, t in zip(b.keep, tracks)]
    added = tracks[len(b.keep):]
    result = WaveOut(session_id=b.session_id, title=b.title, mode=b.mode,  # type: ignore[arg-type]
                     seed=b.seed, tracks=kept + added, keep=b.keep, add=added, target_len=b.target_len,
                     pending=b.pending, recorded=recorded, filters=b.filters, filter_relaxed=b.filter_relaxed)
    log.info("wave %s: annotate_tracks/response=%.2fs tracks=%d", b.session_id, time.monotonic() - started,
             len(tracks))
    return result


@router.post("/start", response_model=WaveOut)
async def start(body: WaveStartIn | None = None, user: User = Depends(current_user),
                s: AsyncSession = Depends(get_session, scope="function")):
    """A new wave: the user's own, or from a track / an artist. The first 5 tracks (the seed first)."""
    body = body or WaveStartIn()
    try:
        b = await wave.start(user, body.seed.model_dump(exclude_none=True) if body.seed else None, body.mode,
                             origin=body.origin, client=body.client, restart_of=body.restart_of, filters=body.filters,
                             request=body.model_dump(mode="json", exclude_none=True))
    except wave.WaveError as e:
        raise HTTPException(e.status, str(e)) from e
    return await wave_out(s, b, user.id)


@router.post("/{session_id}/no_file", response_model=dict[str, bool])
async def no_file(session_id: str, body: WaveNoFileIn, user: User = Depends(current_user)):
    """A track with no full source is excluded from this and future waves for 24 hours."""
    return {"ok": await wave.no_file(user, session_id, body.ref)}


@router.post("/{session_id}/next", response_model=WaveOut)
async def next_(session_id: str, body: WaveNextIn, user: User = Depends(current_user),
                s: AsyncSession = Depends(get_session, scope="function")):
    """Record events, keep the valid part of `queued`, and fill the remaining slots with new tracks."""
    try:
        b = await wave.next_batch(user, session_id, body.played, body.queued)
    except wave.WaveError as e:
        raise HTTPException(e.status, str(e)) from e
    return await wave_out(s, b, user.id)
