from enlace_server.liveness import SilenceTracker

T0 = 1_766_000_000_000
THRESHOLD = 300_000


def test_no_verdict_before_first_heartbeat():
    tracker = SilenceTracker(THRESHOLD)
    assert tracker.check(T0 + THRESHOLD * 10) is False
    assert tracker.silent is False


def test_recent_heartbeat_is_alive():
    tracker = SilenceTracker(THRESHOLD)
    tracker.beat(T0)
    assert tracker.check(T0 + THRESHOLD - 1) is False
    assert tracker.silent is False


def test_silence_fires_once_on_transition():
    tracker = SilenceTracker(THRESHOLD)
    tracker.beat(T0)
    assert tracker.check(T0 + THRESHOLD + 1) is True
    assert tracker.silent is True
    # Mientras dura el silencio no vuelve a disparar (un solo registro).
    assert tracker.check(T0 + THRESHOLD * 3) is False


def test_recovery_is_reported_on_next_beat():
    tracker = SilenceTracker(THRESHOLD)
    tracker.beat(T0)
    tracker.check(T0 + THRESHOLD + 1)
    assert tracker.beat(T0 + THRESHOLD + 2) is True
    assert tracker.silent is False
    # Y un latido normal no es una recuperación.
    assert tracker.beat(T0 + THRESHOLD + 3) is False
