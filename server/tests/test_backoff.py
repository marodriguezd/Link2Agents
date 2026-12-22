from enlace_server.backoff import BackoffPolicy


def test_delays_double_from_five_seconds():
    policy = BackoffPolicy()
    assert policy.delay_ms(0) == 5_000
    assert policy.delay_ms(1) == 10_000
    assert policy.delay_ms(2) == 20_000
    assert policy.delay_ms(3) == 40_000


def test_delays_cap_at_sixty_seconds():
    policy = BackoffPolicy()
    assert policy.delay_ms(4) == 60_000
    assert policy.delay_ms(30) == 60_000


def test_custom_initial_delay_for_tests():
    policy = BackoffPolicy(initial_ms=100)
    assert policy.delay_ms(0) == 100
    assert policy.delay_ms(1) == 200
