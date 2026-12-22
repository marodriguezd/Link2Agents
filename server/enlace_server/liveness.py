"""Vigilancia de viveza del lado del servidor: la mitad simétrica del
stay alive bidireccional (docs/PROTOCOL.md).

La app late cada 30 s; si no llega ningún latido en el umbral de silencio
(~5 min por defecto), el dispositivo se presume caído o sin red, y así
debe constar. Cuando un latido vuelve, consta la recuperación.

Lógica pura, sin E/S, probada en tests/test_liveness.py. Espejo de
LivenessWatchdog en la app.
"""

from __future__ import annotations

DEFAULT_SILENCE_MS = 5 * 60 * 1000


class SilenceTracker:
    """Sigue el último latido de un dispositivo y detecta el silencio."""

    def __init__(self, silence_ms: int = DEFAULT_SILENCE_MS) -> None:
        self.silence_ms = silence_ms
        self.last_heartbeat_ms: int | None = None
        self.silent = False

    def beat(self, now_ms: int) -> bool:
        """Registra un latido. Devuelve True si es una recuperación."""
        recovered = self.silent
        self.last_heartbeat_ms = now_ms
        self.silent = False
        return recovered

    def check(self, now_ms: int) -> bool:
        """Evalúa el silencio en `now_ms`.

        Devuelve True solo en la transición a silencio (para registrarla
        una vez); mientras el silencio dura, devuelve False.
        """
        if self.last_heartbeat_ms is None or self.silent:
            return False
        if now_ms - self.last_heartbeat_ms > self.silence_ms:
            self.silent = True
            return True
        return False
