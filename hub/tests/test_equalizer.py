"""Equalizer API against a migrated Hub database and real login sessions."""

import pytest
from sqlalchemy import select

from app.auth import NavidromeClient
from app.db import session_scope
from app.main import create_app
from app.models import AndroidEqRoutePreset, UserEqSettings
from tests.support import app_client

PRESETS = "/api/equalizer/presets"
SETTINGS = "/api/equalizer/settings"
ROUTE_PRESETS = "/api/equalizer/route-presets"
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


async def test_route_preset_upsert(app):
    async with app_client(app) as client:
        first = await create_preset(client, "First", bands())
        second = await create_preset(client, "Second", bands(2))
        url = f"{ROUTE_PRESETS}/speaker"
        response = await client.put(url, json={"preset_id": first["id"], "route_label": "x" * 150})
        assert response.status_code == 200, response.text
        expected = {"route_key": "speaker", "route_label": "x" * 128,
                    "preset_id": first["id"], "preset_name": first["name"]}
        assert response.json() == expected

        response = await client.put(url, json={"preset_id": second["id"], "route_label": ""})
        assert response.status_code == 200, response.text
        expected.update(route_label=None, preset_id=second["id"], preset_name=second["name"])
        assert response.json() == expected
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": [expected]}
    async with session_scope() as s:
        row = (await s.scalars(select(AndroidEqRoutePreset))).one()
        assert (row.route_key, row.route_label, row.preset_id) == ("speaker", None, second["id"])


async def test_route_preset_category_and_device_coexist(app):
    async with app_client(app) as client:
        category = await create_preset(client, "Category", bands())
        device = await create_preset(client, "Device", bands(4))
        device_key = "bluetooth:AA:BB:CC:DD:EE:FF"
        device_response = await client.put(f"{ROUTE_PRESETS}/{device_key}",
                                           json={"preset_id": device["id"], "route_label": "Sony WH-1000XM4"})
        assert device_response.status_code == 200, device_response.text
        category_response = await client.put(f"{ROUTE_PRESETS}/bluetooth", json={"preset_id": category["id"]})
        assert category_response.status_code == 200, category_response.text
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": [category_response.json(), device_response.json()]}
        assert (await client.delete(f"{ROUTE_PRESETS}/{device_key}")).status_code == 204
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": [category_response.json()]}


async def test_route_preset_normalizes_bluetooth_mac(app):
    async with app_client(app) as client:
        first = await create_preset(client, "First", bands())
        second = await create_preset(client, "Second", bands(2))
        key = "bluetooth:AA:BB:CC:DD:EE:FF"
        response = await client.put(f"{ROUTE_PRESETS}/{key.lower()}", json={"preset_id": first["id"]})
        assert response.status_code == 200, response.text
        assert response.json()["route_key"] == key
        response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": second["id"]})
        assert response.status_code == 200, response.text
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": [response.json()]}
        async with session_scope() as s:
            row = (await s.scalars(select(AndroidEqRoutePreset))).one()
            assert (row.route_key, row.preset_id) == (key, second["id"])
        assert (await client.delete(f"{ROUTE_PRESETS}/{key.lower()}")).status_code == 204
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": []}


@pytest.mark.parametrize("key", ["headphones", "bluetooth:", "bluetooth:AA%20BB", "usb:port/one"])
async def test_route_preset_invalid_key(app, key):
    async with app_client(app, login=None) as client:
        url = f"{ROUTE_PRESETS}/{key}"
        for response in (await client.put(url, json={"preset_id": 1}), await client.delete(url)):
            assert response.status_code == 422, response.text
            assert response.json()["detail"][0]["loc"] == ["path", "route_key"]


async def test_route_preset_v2_phones_and_legacy_speaker_coexist(app):
    async with app_client(app) as client:
        expected = []
        for gain, key in enumerate(("speaker", "v2:aaaaaaaa:speaker", "v2:bbbbbbbb:speaker")):
            preset = await create_preset(client, f"Output {gain}", bands(gain))
            response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": preset["id"]})
            assert response.status_code == 200, response.text
            item = {"route_key": key, "route_label": None, "preset_id": preset["id"], "preset_name": preset["name"]}
            assert response.json() == item
            expected.append(item)
        phone_a = {"phone_id": "aaaaaaaa"}
        phone_b = {"phone_id": "bbbbbbbb"}
        assert (await client.get(ROUTE_PRESETS, params=phone_a)).json() == {"items": expected[:2]}
        assert (await client.get(ROUTE_PRESETS, params=phone_b)).json() == {"items": [expected[0], expected[2]]}
        assert (await client.delete(f"{ROUTE_PRESETS}/v2:aaaaaaaa:speaker")).status_code == 204
        assert (await client.get(ROUTE_PRESETS, params=phone_a)).json() == {"items": [expected[0]]}
        assert (await client.get(ROUTE_PRESETS, params=phone_b)).json() == {"items": [expected[0], expected[2]]}


async def test_route_preset_v2_normalizes_phone_id_and_bluetooth_mac(app):
    async with app_client(app) as client:
        first = await create_preset(client, "First", bands())
        second = await create_preset(client, "Second", bands(2))
        key = "v2:abcd-1234:bluetooth:AA:BB:CC:DD:EE:FF"
        variant = "v2:ABCD-1234:bluetooth:aa:bb:cc:dd:ee:ff"
        response = await client.put(f"{ROUTE_PRESETS}/{variant}", json={"preset_id": first["id"]})
        assert response.status_code == 200, response.text
        assert response.json()["route_key"] == key
        response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": second["id"]})
        assert response.status_code == 200, response.text
        params = {"phone_id": "abcd-1234"}
        assert (await client.get(ROUTE_PRESETS, params=params)).json() == {"items": [response.json()]}
        async with session_scope() as s:
            row = (await s.scalars(select(AndroidEqRoutePreset))).one()
            assert (row.route_key, row.preset_id) == (key, second["id"])
        assert (await client.delete(f"{ROUTE_PRESETS}/{variant}")).status_code == 204
        assert (await client.get(ROUTE_PRESETS, params=params)).json() == {"items": []}


@pytest.mark.parametrize("key", [
    "v2:",
    "v2::speaker",
    "v2:id:",
    "v2:id:headphones",
    "v2:id:speaker:",
    "v2:aaaaaaaa:",
    "v2:aaaaaaaa:headphones",
    "v2:aaaaaaaa:speaker:",
    "v2:aaaaaaa:speaker",
    "v2:" + "a" * 65 + ":speaker",
    "v2:aaaaaaag:speaker",
    "v2:aaaaaaaa:usb:port/one",
    "v2:aaaaaaaa:speaker%0A",
])
async def test_route_preset_v2_invalid_key(app, key):
    async with app_client(app, login=None) as client:
        url = f"{ROUTE_PRESETS}/{key}"
        for response in (await client.put(url, json={"preset_id": 1}), await client.delete(url)):
            assert response.status_code == 422, response.text
            assert response.json()["detail"][0]["loc"] == ["path", "route_key"]


async def test_route_preset_v2_key_length_limit(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "Output", bands())
        key = f"v2:{'a' * 64}:bluetooth:{'X' * 111}yZ"
        assert len(key) == 191
        response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": preset["id"]})
        assert response.status_code == 200, response.text
        assert response.json()["route_key"] == key
        for invalid_key in (key + "x", key + "x" * 7):
            url = f"{ROUTE_PRESETS}/{invalid_key}"
            for invalid in (await client.put(url, json={"preset_id": preset["id"]}), await client.delete(url)):
                assert invalid.status_code == 422, invalid.text
                assert invalid.json()["detail"][0]["loc"] == ["path", "route_key"]
        assert (await client.get(ROUTE_PRESETS, params={"phone_id": "a" * 64})).json() == {"items": [response.json()]}


async def test_route_preset_rejects_foreign_or_missing_preset(app):
    async with app_client(app) as owner:
        preset = await create_preset(owner, "Private", bands())
        async with app_client(app, login=("other", "otherpw")) as other:
            url = f"{ROUTE_PRESETS}/speaker"
            foreign = await other.put(url, json={"preset_id": preset["id"]})
            missing = await other.put(url, json={"preset_id": preset["id"] + 1})
            assert foreign.status_code == missing.status_code == 404
            assert foreign.json() == missing.json()
    async with session_scope() as s:
        assert await s.scalar(select(AndroidEqRoutePreset)) is None


async def test_route_preset_delete_is_idempotent(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "Wired", bands())
        url = f"{ROUTE_PRESETS}/wired"
        assert (await client.put(url, json={"preset_id": preset["id"]})).status_code == 200
        for _ in range(2):
            response = await client.delete(url)
            assert response.status_code == 204
            assert response.content == b""
        assert (await client.get(ROUTE_PRESETS)).json() == {"items": []}


async def test_route_presets_cascade_on_preset_delete(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "Output", bands())
        for key in ("speaker", "usb:device-1"):
            assert (await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": preset["id"]})).status_code == 200
        assert (await client.delete(f"{PRESETS}/{preset['id']}")).status_code == 204
    # Check the table directly: the list endpoint's join would also hide orphaned rows.
    async with session_scope() as s:
        assert await s.scalar(select(AndroidEqRoutePreset)) is None


async def test_list_route_presets_does_not_create_rows(app):
    async with app_client(app) as client:
        response = await client.get(ROUTE_PRESETS)
        assert response.status_code == 200
        assert response.json() == {"items": []}
    async with session_scope() as s:
        assert await s.scalar(select(AndroidEqRoutePreset)) is None


async def test_route_preset_user_isolation(app):
    async with app_client(app) as owner:
        preset = await create_preset(owner, "Owner", bands())
        url = f"{ROUTE_PRESETS}/speaker"
        response = await owner.put(url, json={"preset_id": preset["id"]})
        assert response.status_code == 200, response.text
        owner_item = response.json()
        async with app_client(app, login=("other", "otherpw")) as other:
            assert (await other.get(ROUTE_PRESETS)).json() == {"items": []}
            assert (await other.delete(url)).status_code == 204
            assert (await owner.get(ROUTE_PRESETS)).json() == {"items": [owner_item]}
            other_preset = await create_preset(other, "Other", bands(3))
            response = await other.put(url, json={"preset_id": other_preset["id"]})
            assert response.status_code == 200, response.text
            assert (await other.get(ROUTE_PRESETS)).json() == {"items": [response.json()]}
        assert (await owner.get(ROUTE_PRESETS)).json() == {"items": [owner_item]}


async def test_list_route_presets_filters_by_phone(app):
    async with app_client(app) as client:
        preset = await create_preset(client, "Output", bands())
        headset = "bluetooth:AA:BB:CC:DD:EE:FF"
        phone_speaker = "v2:abcd-1234:speaker"
        phone_usb = "v2:abcd-1234:usb:port-1"
        other_speaker = "v2:abcd-1234a:speaker"
        items = {}
        for key in (other_speaker, phone_usb, "speaker", phone_speaker, headset):
            response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": preset["id"], "route_label": "Output"})
            assert response.status_code == 200, response.text
            items[key] = response.json()

        legacy = [items[headset], items["speaker"]]
        scoped = [*legacy, items[phone_speaker], items[phone_usb]]
        for params, expected in (
            ({}, legacy),
            ({"phone_id": "abcd-1234"}, scoped),
            ({"phone_id": "ABCD-1234"}, scoped),
            ({"phone_id": "cccccccc"}, legacy),
        ):
            response = await client.get(ROUTE_PRESETS, params=params)
            assert response.status_code == 200, response.text
            assert response.json() == {"items": expected}


@pytest.mark.parametrize("phone_id", ["", "aaaaaaa", "a" * 65, "aaaaaaag", "abcde%12", "abcde_12", "abcd1234\n"])
async def test_list_route_presets_rejects_invalid_phone_id(app, phone_id):
    async with app_client(app) as client:
        response = await client.get(ROUTE_PRESETS, params={"phone_id": phone_id})
        assert response.status_code == 422, response.text
        assert response.json()["detail"][0]["loc"] == ["query", "phone_id"]


async def test_list_route_presets_for_phone_does_not_create_rows(app):
    async with app_client(app) as client:
        response = await client.get(ROUTE_PRESETS, params={"phone_id": "aaaaaaaa"})
        assert response.status_code == 200, response.text
        assert response.json() == {"items": []}
    async with session_scope() as s:
        assert await s.scalar(select(AndroidEqRoutePreset)) is None


async def test_list_route_presets_for_phone_isolates_users(app):
    async with app_client(app) as owner, app_client(app, login=("other", "otherpw")) as other:
        accounts = ((owner, "Owner"), (other, "Other"))
        for client, name in accounts:
            preset = await create_preset(client, name, bands())
            for key in ("speaker", "v2:aaaaaaaa:speaker", "v2:bbbbbbbb:speaker"):
                response = await client.put(f"{ROUTE_PRESETS}/{key}", json={"preset_id": preset["id"]})
                assert response.status_code == 200, response.text

        for client, name in accounts:
            response = await client.get(ROUTE_PRESETS, params={"phone_id": "aaaaaaaa"})
            assert response.status_code == 200, response.text
            assert [(item["route_key"], item["preset_name"]) for item in response.json()["items"]] == [
                ("speaker", name), ("v2:aaaaaaaa:speaker", name),
            ]
