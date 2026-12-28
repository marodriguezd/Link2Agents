package com.marodriguezd.enlace.accessibility

import com.marodriguezd.enlace.executor.Commands
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.ShellRunner

/**
 * Self-healing for the accessibility binding (28 Dec 2026).
 *
 * The failure this answers, measured on the owner's phone more
 * than once: the process dies (a crash, a force-stop, the system),
 * Android keeps the accessibility switch ON in Settings but never
 * rebinds the service — state [AccessibilityStatus.State
 * .ENABLED_NOT_CONNECTED] — and every screen operation fails
 * until the owner toggles the switch off and on by hand.
 *
 * The toggle is mechanical, so the app performs it itself: with
 * its Shizuku shell identity it rewrites the secure setting
 * `enabled_accessibility_services` twice — without its own
 * component, then with it — which is exactly the off/on gesture,
 * and the system binds the service again. Rails:
 *
 * - It touches ONLY its own component in the list; every other
 *   service's entry is preserved verbatim and in order.
 * - It acts ONLY in ENABLED_NOT_CONNECTED: never when the owner
 *   has the service off (NOT_ENABLED is the owner's choice), and
 *   never when already connected.
 * - Bounded: it waits for the state to persist across several
 *   presence ticks (a transient rebind window is normal), spaces
 *   attempts by a cooldown, and gives up after a few attempts
 *   per process run — the manual toggle remains the fallback.
 * - Every attempt is recorded in the visible history.
 *
 * The decision logic is a pure policy ([AccessibilityRebindPolicy])
 * and the list surgery is pure too; this class is the glue.
 */
class AccessibilityRebinder(
    private val state: () -> AccessibilityStatus.State,
    private val currentList: () -> String?,
    private val runner: ShellRunner,
    private val history: OperationHistory,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val policy: AccessibilityRebindPolicy = AccessibilityRebindPolicy(),
    private val canRun: () -> Boolean = { true },
) {

    /** One presence tick: maybe attempt a rebind. Never throws. */
    fun tick() = runCatching {
        // The shell route is the only way to write the setting; if
        // it is down, do not even feed the policy — attempts spent
        // on commands that never ran would burn the budget and
        // leave the self-healing silently dead (fresh critic,
        // PR #36, H-1). Same gate the Executor and BridgeManager
        // already receive.
        if (!canRun()) return@runCatching
        val current = state()
        if (!policy.onState(current, nowMs())) return@runCatching
        // The owner may have toggled by hand in the milliseconds
        // since the state was read: re-check before writing.
        if (state() != AccessibilityStatus.State.ENABLED_NOT_CONNECTED) return@runCatching
        val list = currentList()
        val result = runner.run(
            Commands.accessibilityRebind(
                withoutOwn = withoutOwnComponent(list),
                withOwn = withOwnComponent(list),
                ownComponent = ownComponent(),
            ),
            timeoutMs = REBIND_TIMEOUT_MS,
        )
        history.record(
            OperationHistory.Entry(
                timestampMs = nowMs(),
                counterpart = "sistema",
                op = "accessibility_rebind",
                summary = "re-enganche del servicio de accesibilidad",
                ok = result.ok,
                detail = if (result.ok) {
                    "activado en Ajustes pero no conectado: lista de servicios " +
                        "reescrita sin y con el componente propio (el gesto de " +
                        "apagar/encender, hecho por la propia app)"
                } else {
                    "el re-enganche falló (código ${result.exitCode}): " +
                        (result.stderr.ifBlank { result.stdout }).take(200)
                },
            ),
        )
    }

    companion object {

        /** Two settings writes do not need the shell default minute. */
        private const val REBIND_TIMEOUT_MS = 15_000L

        /** Our component in absolute flattened form. */
        fun ownComponent(): String =
            "${AccessibilityStatus.SERVICE_PACKAGE}/${AccessibilityStatus.SERVICE_CLASS}"

        /** The list with our component removed; others preserved, in order. */
        fun withoutOwnComponent(list: String?): String =
            entries(list).filterNot { isOwn(it) }.joinToString(":")

        /** The list with our component present exactly once, at the end. */
        fun withOwnComponent(list: String?): String =
            (entries(list).filterNot { isOwn(it) } + ownComponent()).joinToString(":")

        private fun entries(list: String?): List<String> =
            list?.split(':')?.filter { it.isNotBlank() } ?: emptyList()

        private fun isOwn(entry: String): Boolean =
            AccessibilityStatus.isOwnComponent(entry)
    }
}

/**
 * When to attempt a rebind, as a pure state machine: the state
 * must persist [badTicksToAct] consecutive ticks (the presence
 * tick is 30 s, so ≈90 s — long enough that a normal rebind
 * window never triggers it), attempts are spaced by
 * [cooldownMs] and capped at [maxAttempts] per process run.
 * Any other state resets the persistence count.
 */
class AccessibilityRebindPolicy(
    private val badTicksToAct: Int = 3,
    private val maxAttempts: Int = 3,
    private val cooldownMs: Long = 5 * 60_000L,
) {
    private var badTicks = 0
    private var attempts = 0
    private var lastAttemptMs = Long.MIN_VALUE / 2

    /** Feeds one observed state; returns true exactly on the tick that should act. */
    fun onState(state: AccessibilityStatus.State, nowMs: Long): Boolean {
        if (state != AccessibilityStatus.State.ENABLED_NOT_CONNECTED) {
            badTicks = 0
            return false
        }
        badTicks++
        if (badTicks < badTicksToAct) return false
        if (attempts >= maxAttempts) return false
        if (nowMs - lastAttemptMs < cooldownMs) return false
        attempts++
        lastAttemptMs = nowMs
        badTicks = 0
        return true
    }
}
