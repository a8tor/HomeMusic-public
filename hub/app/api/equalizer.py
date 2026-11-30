"""User-owned equalizer presets and the current EQ snapshot."""

from __future__ import annotations

import re
from datetime import datetime
from sqlite3 import SQLITE_CONSTRAINT_UNIQUE
from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Query, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.routing import APIRoute
from pydantic import AfterValidator, BaseModel, ConfigDict, Field, StrictInt, TypeAdapter, ValidationError, field_validator
from sqlalchemy import delete, func, or_, select, update
from sqlalchemy.dialects.sqlite import insert
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth import current_user
from app.db import get_session
from app.models import AndroidEqRoutePreset, EqualizerPreset, User, UserEqSettings, utcnow

EQ_FREQS_HZ = (60, 170, 310, 600, 1000, 3000, 6000, 12000, 14000, 16000)
EQ_GAIN_MIN_DB = -15.0
EQ_GAIN_MAX_DB = 15.0


class BandOut(BaseModel):
    freq_hz: int
    gain_db: float


class BandIn(BandOut):
    freq_hz: StrictInt
    gain_db: Annotated[float, Field(strict=True, ge=EQ_GAIN_MIN_DB, le=EQ_GAIN_MAX_DB, allow_inf_nan=False)]


def _validate_grid(bands: list[BandIn]) -> list[BandIn]:
    if tuple(band.freq_hz for band in bands) != EQ_FREQS_HZ:
        raise ValueError(f"freq_hz must follow this order: {', '.join(map(str, EQ_FREQS_HZ))}")
    return bands


BandsIn = Annotated[list[BandIn], Field(min_length=len(EQ_FREQS_HZ), max_length=len(EQ_FREQS_HZ)),
                    AfterValidator(_validate_grid)]
PresetName = Annotated[str, Field(min_length=1, max_length=128)]


class PresetOut(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str
    bands: list[BandOut]
    created_at: datetime
    updated_at: datetime


class PresetCreateIn(BaseModel):
    name: PresetName
    bands: BandsIn


class PresetUpdateIn(BaseModel):
    name: PresetName | None = None
    bands: BandsIn | None = None

    @field_validator("name", "bands")
    @classmethod
    def reject_null(cls, value):
        if value is None:
            raise ValueError("must not be null")
        return value


class SettingsOut(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    enabled: bool
    bands: list[BandOut]
    active_preset_id: int | None


class SettingsUpdateIn(BaseModel):
    enabled: bool | None = None
    bands: BandsIn | None = None
    active_preset_id: StrictInt | None = None

    @field_validator("enabled", "bands")
    @classmethod
    def reject_null(cls, value):
        if value is None:
            raise ValueError("must not be null")
        return value


_PHONE_ID_PATTERN = r"[0-9A-Fa-f-]{8,64}"
_ROUTE_KEY = TypeAdapter(Annotated[str, Field(
    max_length=191,
    pattern=rf"^(?:v2:{_PHONE_ID_PATTERN}:)?"
            r"(?:speaker|wired|bluetooth|usb)(?::[A-Za-z0-9:._-]{1,120})?$",
)])
_BLUETOOTH_MAC = re.compile(r"bluetooth:(?:[A-Fa-f0-9]{2}:){5}[A-Fa-f0-9]{2}")


def _validated_route_key(route_key: str, request: Request) -> str:
    # Starlette's path regex can leave a final newline outside the captured parameter.
    if route_key.startswith("v2:") and request.scope["path"].endswith("\n"):
        route_key += "\n"
    # Fail before running the authentication and session dependencies.
    try:
        key = _ROUTE_KEY.validate_python(route_key)
    except ValidationError as exc:
        raise RequestValidationError([
            {**error, "loc": ("path", "route_key", *error["loc"])} for error in exc.errors()
        ]) from exc
    prefix = ""
    if key.startswith("v2:"):
        _, phone_id, key = key.split(":", 2)
        prefix = f"v2:{phone_id.lower()}:"
    if _BLUETOOTH_MAC.fullmatch(key):
        key = f"bluetooth:{key.split(':', 1)[1].upper()}"
    return prefix + key


RouteKey = Annotated[str, Depends(_validated_route_key)]


class RoutePresetIn(BaseModel):
    preset_id: StrictInt
    route_label: str | None = None

    @field_validator("route_label")
    @classmethod
    def normalize_label(cls, value: str | None) -> str | None:
        return value[:128] if value else None


class RoutePresetOut(BaseModel):
    route_key: str
    route_label: str | None
    preset_id: int
    preset_name: str


class RoutePresetsOut(BaseModel):
    items: list[RoutePresetOut]


class _EqualizerRoute(APIRoute):
    """Band validation uses 400; keep FastAPI's normal validation for other fields."""

    def get_route_handler(self):
        handler = super().get_route_handler()

        async def handle(request: Request) -> Response:
            try:
                return await handler(request)
            except RequestValidationError as exc:
                for error in exc.errors():
                    if error["loc"][:2] == ("body", "bands"):
                        field = ".".join(map(str, error["loc"][1:]))
                        raise HTTPException(400, f"{field}: {error['msg']}") from exc
                raise

        return handle


router = APIRouter(prefix="/api/equalizer", tags=["equalizer"], route_class=_EqualizerRoute)


def _flat_bands() -> list[dict[str, int | float]]:
    return [{"freq_hz": freq, "gain_db": 0.0} for freq in EQ_FREQS_HZ]


async def _owned_preset(s: AsyncSession, user_id: int, preset_id: int) -> EqualizerPreset:
    preset = await s.scalar(select(EqualizerPreset).where(
        EqualizerPreset.id == preset_id, EqualizerPreset.user_id == user_id,
    ))
    if preset is None:
        raise HTTPException(404, "Equalizer preset not found")
    return preset


async def _flush_preset(s: AsyncSession) -> None:
    try:
        await s.flush()
    except IntegrityError as exc:
        if getattr(exc.orig, "sqlite_errorcode", None) == SQLITE_CONSTRAINT_UNIQUE:
            raise HTTPException(400, "An equalizer preset with this name already exists") from exc
        raise


async def _clear_active_preset(s: AsyncSession, user_id: int, preset_id: int) -> None:
    await s.execute(update(UserEqSettings).where(
        UserEqSettings.user_id == user_id, UserEqSettings.active_preset_id == preset_id,
    ).values(active_preset_id=None))


@router.get("/presets", response_model=list[PresetOut])
async def list_presets(user: User = Depends(current_user), s: AsyncSession = Depends(get_session, scope="function")):
    return (await s.scalars(select(EqualizerPreset).where(EqualizerPreset.user_id == user.id)
                            .order_by(EqualizerPreset.name))).all()


@router.post("/presets", response_model=PresetOut, status_code=201)
async def create_preset(body: PresetCreateIn, user: User = Depends(current_user),
                        s: AsyncSession = Depends(get_session, scope="function")):
    preset = EqualizerPreset(user_id=user.id, **body.model_dump())
    s.add(preset)
    await _flush_preset(s)
    return PresetOut.model_validate(preset)


@router.put("/presets/{preset_id}", response_model=PresetOut)
async def update_preset(preset_id: int, body: PresetUpdateIn, user: User = Depends(current_user),
                        s: AsyncSession = Depends(get_session, scope="function")):
    preset = await _owned_preset(s, user.id, preset_id)
    changes = body.model_dump(exclude_unset=True)
    bands_changed = "bands" in changes and changes["bands"] != preset.bands
    for field, value in changes.items():
        setattr(preset, field, value)
    await _flush_preset(s)
    if bands_changed:
        await _clear_active_preset(s, user.id, preset_id)
    return PresetOut.model_validate(preset)


@router.delete("/presets/{preset_id}", status_code=204)
async def delete_preset(preset_id: int, user: User = Depends(current_user),
                        s: AsyncSession = Depends(get_session, scope="function")) -> Response:
    preset = await _owned_preset(s, user.id, preset_id)
    await _clear_active_preset(s, user.id, preset_id)
    await s.delete(preset)
    return Response(status_code=204)


@router.get("/settings", response_model=SettingsOut)
async def get_settings(user: User = Depends(current_user), s: AsyncSession = Depends(get_session, scope="function")):
    settings = await s.get(UserEqSettings, user.id)
    if settings is None:
        return {"enabled": False, "bands": _flat_bands(), "active_preset_id": None}
    return settings


@router.put("/settings", response_model=SettingsOut)
async def update_settings(body: SettingsUpdateIn, user: User = Depends(current_user),
                          s: AsyncSession = Depends(get_session, scope="function")):
    changes = body.model_dump(exclude_unset=True)
    if body.active_preset_id is not None:
        preset = await _owned_preset(s, user.id, body.active_preset_id)
        if "bands" not in changes:
            changes["bands"] = preset.bands

    settings = await s.get(UserEqSettings, user.id)
    if settings is None:
        settings = UserEqSettings(user_id=user.id, bands=_flat_bands())
        s.add(settings)
    for field, value in changes.items():
        setattr(settings, field, value)
    await s.flush()
    return SettingsOut.model_validate(settings)


@router.get("/route-presets", response_model=RoutePresetsOut)
async def list_route_presets(
    phone_id: Annotated[str | None, Query(pattern=rf"^{_PHONE_ID_PATTERN}$")] = None,
    user: User = Depends(current_user),
    s: AsyncSession = Depends(get_session, scope="function"),
):
    route = AndroidEqRoutePreset
    visible_routes = func.substr(route.route_key, 1, 3) != "v2:"
    if phone_id is not None:
        prefix = f"v2:{phone_id.lower()}:"
        visible_routes = or_(visible_routes, func.substr(route.route_key, 1, len(prefix)) == prefix)
    result = await s.execute(select(route.route_key, route.route_label, route.preset_id,
                                    EqualizerPreset.name.label("preset_name"))
                             .join(EqualizerPreset, route.preset_id == EqualizerPreset.id)
                             .where(route.user_id == user.id, EqualizerPreset.user_id == user.id, visible_routes)
                             .order_by(route.route_key))
    return {"items": result.mappings().all()}


@router.put("/route-presets/{route_key:path}", response_model=RoutePresetOut)
async def upsert_route_preset(route_key: RouteKey, body: RoutePresetIn, user: User = Depends(current_user),
                              s: AsyncSession = Depends(get_session, scope="function")):
    preset = await _owned_preset(s, user.id, body.preset_id)
    route = AndroidEqRoutePreset
    stmt = insert(route).values(user_id=user.id, route_key=route_key, route_label=body.route_label, preset_id=preset.id)
    await s.execute(stmt.on_conflict_do_update(
        index_elements=[route.user_id, route.route_key],
        set_={"route_label": stmt.excluded.route_label, "preset_id": stmt.excluded.preset_id, "updated_at": utcnow()},
    ))
    return RoutePresetOut(route_key=route_key, route_label=body.route_label, preset_id=preset.id, preset_name=preset.name)


@router.delete("/route-presets/{route_key:path}", status_code=204)
async def delete_route_preset(route_key: RouteKey, user: User = Depends(current_user),
                              s: AsyncSession = Depends(get_session, scope="function")) -> Response:
    await s.execute(delete(AndroidEqRoutePreset).where(
        AndroidEqRoutePreset.user_id == user.id, AndroidEqRoutePreset.route_key == route_key,
    ))
    return Response(status_code=204)
