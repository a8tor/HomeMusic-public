"""Equalizer API against a migrated Hub database and real login sessions."""

import pytest
from sqlalchemy import select

from app.auth import NavidromeClient
from app.db import session_scope
from app.main import create_app
from app.models import UserEqSettings
from tests.support import app_client

PRESETS = "/api/equalizer/presets"
SETTINGS = "/api/equalizer/settings"
FREQS = (60, 170, 310, 600, 1000, 3000, 6000, 12000, 14000, 16000)


def bands(gain=0.0):
    return [{"freq_hz": freq, "gain_db": gain} for freq in FREQS]


@pytest.fixture
async def app(hub_env, monkeypatch):
    async def ping(self):
        pass

    async def get_user(self):
        return {}

    monkeypatch.setattr(NavidromeClient, "ping", ping)
    monkeypatch.setattr(NavidromeClient, "get_user", get_user)
    app = create_app()
    async with app.router.lifespan_context(app):
        yield app


async def create_preset(client, name, snapshot):
    response = await client.post(PRESETS, json={"name": name, "bands": snapshot})
    assert response.status_code == 201, response.text
    return response.json()


async def test_preset_crud(app):
    async with app_client(app) as client:
        assert (await client.get(PRESETS)).json() == []
        z = await create_preset(client, "Z", bands(2.5))
        a = await create_preset(client, "A", bands(-15))
        assert z["bands"] == bands(2.5)
        assert z["created_at"] and z["updated_at"]
        assert "is_builtin" not in z
        assert (await client.get(PRESETS)).json() == [a, z]

        url = f"{PRESETS}/{z['id']}"
        response = await client.put(url, json={"name": "B"})
        assert response.status_code == 200
        assert response.json()["name"] == "B"
        assert response.json()["bands"] == z["bands"]
        response = await client.put(url, json={"bands": bands(15)})
        assert response.status_code == 200
        assert response.json()["name"] == "B"
        assert response.json()["bands"] == bands(15)

        response = await client.delete(url)
        assert response.status_code == 204
        assert response.content == b""
        assert (await client.get(PRESETS)).json() == [a]
        assert (await client.delete(url)).status_code == 404
        assert (await client.put(url, json={"name": "Missing"})).status_code == 404


async def test_user_isolation(app):
    async with app_client(app) as owner:
        preset = await create_preset(owner, "Shared name", bands(1.5))
        url = f"{PRESETS}/{preset['id']}"
        async with app_client(app, login=("other", "otherpw")) as other:
            assert (await other.get(PRESETS)).json() == []
            assert (await other.put(url, json={"name": "Forbidden"})).status_code == 404
            assert (await other.delete(url)).status_code == 404
            for changes in ({"active_preset_id": preset["id"]},
                            {"active_preset_id": preset["id"], "bands": bands(7)},
                            {"active_preset_id": 9999}):
                response = await other.put(SETTINGS, json=changes)
                assert response.status_code == 404
            await create_preset(other, preset["name"], bands(3))
            assert (await other.put(SETTINGS, json={"enabled": True})).status_code == 200
        assert (await owner.get(PRESETS)).json() == [preset]
        assert (await owner.get(SETTINGS)).json()["enabled"] is False


async def test_duplicate_preset_name(app):
    async with app_client(app) as client:
        a = await create_preset(client, "A", bands())
        b = await create_preset(client, "B", bands())
        response = await client.post(PRESETS, json={"name": "A", "bands": bands()})
        assert response.status_code == 400, response.text
        url = f"{PRESETS}/{b['id']}"
        response = await client.put(url, json={"name": "A"})
        assert response.status_code == 400, response.text
        assert (await client.get(PRESETS)).json() == [a, b]
        assert (await client.put(url, json={"name": "B"})).status_code == 200


@pytest.mark.parametrize(("invalid", "detail"), [
    (bands()[:-1], "10"),
    (bands() + bands()[:1], "10"),
    (bands()[::-1], "freq_hz"),
    ([{"freq_hz": 61, "gain_db": 0}] + bands()[1:], "freq_hz"),
    ([{"freq_hz": 60.0, "gain_db": 0}] + bands()[1:], "freq_hz"),
    (bands(-15.01), "gain_db"),
    (bands(15.01), "gain_db"),
    (bands("NaN"), "gain_db"),
    (None, "must not be null"),
])
async def test_invalid_bands(app, invalid, detail):
    async with app_client(app) as client:
        preset = await create_preset(client, "A", bands())
        for response in (
            await client.post(PRESETS, json={"name": "B", "bands": invalid}),
            await client.put(f"{PRESETS}/{preset['id']}", json={"bands": invalid}),
            await client.put(SETTINGS, json={"bands": invalid}),
        ):
            assert response.status_code == 400, response.text
            error = response.json()["detail"]
            assert "bands" in error
            # POST has a required list field, so pydantic reports null as a list type error there.
            assert (invalid is None and "list" in error) or detail in error


async def test_default_settings_do_not_create_a_row(app):
    async with app_client(app) as client:
        response = await client.get(SETTINGS)
        assert response.status_code == 200
        assert response.json() == {"enabled": False, "bands": bands(), "active_preset_id": None}
    async with session_scope() as s:
        assert await s.scalar(select(UserEqSettings)) is None


async def test_partial_settings_updates(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "A", bands(2.5))
        expected = {"enabled": True, "bands": bands(), "active_preset_id": None}
        for changes in ({"enabled": True}, {"bands": bands(2.5)}, {"active_preset_id": preset["id"]},
                        {"enabled": False}, {"active_preset_id": None}):
            expected.update(changes)
            response = await client.put(SETTINGS, json=changes)
            assert response.status_code == 200, response.text
            assert response.json() == expected
            assert (await client.get(SETTINGS)).json() == expected


async def test_active_preset_copies_bands_when_omitted(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "A", bands(5.5))
        assert (await client.put(SETTINGS, json={"enabled": True, "bands": bands(2)})).status_code == 200
        response = await client.put(SETTINGS, json={"active_preset_id": preset["id"]})
        assert response.status_code == 200, response.text
        expected = {"enabled": True, "bands": preset["bands"], "active_preset_id": preset["id"]}
        assert response.json() == expected
        assert (await client.get(SETTINGS)).json() == expected


async def test_null_active_preset_preserves_bands(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "A", bands(5.5))
        response = await client.put(SETTINGS, json={"active_preset_id": preset["id"]})
        assert response.status_code == 200, response.text
        assert response.json()["active_preset_id"] == preset["id"]
        response = await client.put(SETTINGS, json={"active_preset_id": None})
        assert response.status_code == 200, response.text
        expected = {"enabled": False, "bands": preset["bands"], "active_preset_id": None}
        assert response.json() == expected
        assert (await client.get(SETTINGS)).json() == expected


async def test_active_preset_snapshot(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "A", bands(5.5))
        url = f"{PRESETS}/{preset['id']}"
        snapshot = bands(7)
        response = await client.put(SETTINGS, json={"active_preset_id": preset["id"], "bands": snapshot})
        assert response.status_code == 200, response.text
        expected = {"enabled": False, "bands": snapshot, "active_preset_id": preset["id"]}
        assert response.json() == expected
        assert (await client.get(SETTINGS)).json() == expected
        assert (await client.put(url, json={"name": "Renamed"})).status_code == 200
        assert (await client.get(SETTINGS)).json()["active_preset_id"] == preset["id"]
        assert (await client.put(url, json={"bands": bands(8)})).status_code == 200
        assert (await client.get(SETTINGS)).json() == {"enabled": False, "bands": snapshot, "active_preset_id": None}


async def test_delete_active_preset_preserves_bands(app):
    async with app_client(app) as client:
        snapshot = bands(4.5)
        preset = await create_preset(client, "A", snapshot)
        response = await client.put(SETTINGS, json={"enabled": True, "bands": snapshot, "active_preset_id": preset["id"]})
        assert response.status_code == 200
        assert (await client.delete(f"{PRESETS}/{preset['id']}")).status_code == 204
        assert (await client.get(SETTINGS)).json() == {"enabled": True, "bands": snapshot, "active_preset_id": None}


async def test_authentication_required(app):
    async with app_client(app, login=None) as client:
        assert (await client.get(PRESETS)).status_code == 401
        assert (await client.put(SETTINGS, json={"enabled": True})).status_code == 401
