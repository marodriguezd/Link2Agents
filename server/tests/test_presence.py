"""El registro de presencia refleja el estado de accesibilidad
(pieza A de los avisos de estado): el agente lo lee de
presence.json sin mirar la pantalla del teléfono."""

from enlace_server.app import PresenceRegistry


def test_heartbeat_records_accessibility_state(tmp_path):
    registry = PresenceRegistry(tmp_path / "presence.json")
    registry.record_heartbeat(
        "Nothing A059",
        {
            "appVersion": "0.1.0",
            "batteryPct": 74,
            "charging": False,
            "network": "wifi",
            "foregroundApp": "com.marodriguezd.enlace",
            "shizukuPresent": True,
            "shizukuPackage": "moe.shizuku.privileged.api",
            "accessibility": "enabled_not_connected",
        },
        at_ms=1_766_000_000_000,
    )
    record = registry.devices["Nothing A059"]
    assert record["accessibility"] == "enabled_not_connected"
    assert record["connected"] is True
    # Y llega al fichero consultable.
    import json

    saved = json.loads((tmp_path / "presence.json").read_text())
    assert (
        saved["devices"]["Nothing A059"]["accessibility"]
        == "enabled_not_connected"
    )


def test_heartbeat_without_accessibility_field_records_none(tmp_path):
    # Una app anterior a la pieza A no manda el campo: se registra
    # None, nunca un valor inventado.
    registry = PresenceRegistry(tmp_path / "presence.json")
    registry.record_heartbeat("Nothing A059", {"batteryPct": 50}, at_ms=1)
    assert registry.devices["Nothing A059"]["accessibility"] is None
