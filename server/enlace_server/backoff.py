"""Backoff exponencial de reconexión del cliente: 5 s, doblando, con
tope de 60 s. Espejo de la BackoffPolicy que la app usaba en el diseño
original (retirada de la app con la inversión del canal; la política
vive ahora en este extremo, que es quien marca).
"""

from __future__ import annotations

INITIAL_MS = 5_000
MAX_MS = 60_000


class BackoffPolicy:
    def __init__(self, initial_ms: int = INITIAL_MS, max_ms: int = MAX_MS) -> None:
        self.initial_ms = initial_ms
        self.max_ms = max_ms

    def delay_ms(self, attempt: int) -> int:
        delay = self.initial_ms * (2**attempt)
        return min(delay, self.max_ms)
