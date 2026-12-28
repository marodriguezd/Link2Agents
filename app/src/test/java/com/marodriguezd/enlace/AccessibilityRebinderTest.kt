package com.marodriguezd.enlace

import com.marodriguezd.enlace.accessibility.AccessibilityRebindPolicy
import com.marodriguezd.enlace.accessibility.AccessibilityRebinder
import com.marodriguezd.enlace.accessibility.AccessibilityStatus.State
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.ShellResult
import com.marodriguezd.enlace.executor.ShellRunner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccessibilityRebinderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeRunner(
        var result: ShellResult = ShellResult(0, "", ""),
    ) : ShellRunner {
        val commands = mutableListOf<List<String>>()
        override fun run(argv: List<String>, timeoutMs: Long): ShellResult {
            commands += argv
            return result
        }
    }

    private val own = AccessibilityRebinder.ownComponent()
    private val other = "com.example.otro/com.example.otro.SuServicio"

    // -- cirugía de la lista -------------------------------------------------

    @Test
    fun `withoutOwn removes only our component and keeps the rest in order`() {
        assertEquals(
            other,
            AccessibilityRebinder.withoutOwnComponent("$other:$own"),
        )
        assertEquals(
            other,
            AccessibilityRebinder.withoutOwnComponent("$own:$other"),
        )
        // La forma relativa (pkg/.Clase) también es la nuestra.
        assertEquals(
            other,
            AccessibilityRebinder.withoutOwnComponent(
                "$other:com.marodriguezd.enlace/.accessibility.EnlaceAccessibilityService",
            ),
        )
        assertEquals("", AccessibilityRebinder.withoutOwnComponent(own))
        assertEquals("", AccessibilityRebinder.withoutOwnComponent(null))
        assertEquals("", AccessibilityRebinder.withoutOwnComponent(""))
    }

    @Test
    fun `withOwn adds our component exactly once`() {
        assertEquals(own, AccessibilityRebinder.withOwnComponent(null))
        assertEquals("$other:$own", AccessibilityRebinder.withOwnComponent(other))
        assertEquals(
            "$other:$own",
            AccessibilityRebinder.withOwnComponent("$own:$other"),
        )
    }

    // -- la política -----------------------------------------------------------

    @Test
    fun `policy acts only after the state persists, with cooldown and a cap`() {
        val policy = AccessibilityRebindPolicy(
            badTicksToAct = 3,
            maxAttempts = 2,
            cooldownMs = 60_000,
        )
        // No actúa en los dos primeros ticks malos; sí en el tercero.
        assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 0))
        assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 30_000))
        assertTrue(policy.onState(State.ENABLED_NOT_CONNECTED, 60_000))
        // Cooldown: aunque el estado persista, no reintenta enseguida.
        repeat(3) { assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 90_000)) }
        // La persistencia no se rompió: en cuanto el cooldown expira,
        // el siguiente tick es el segundo y último intento.
        assertTrue(policy.onState(State.ENABLED_NOT_CONNECTED, 120_000))
        // Tope alcanzado: no más intentos en esta vida del proceso.
        repeat(3) { assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 300_000)) }
    }

    @Test
    fun `policy never acts on not-enabled and resets on connected`() {
        val policy = AccessibilityRebindPolicy(badTicksToAct = 2)
        repeat(5) { assertFalse(policy.onState(State.NOT_ENABLED, it * 30_000L)) }
        assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 200_000))
        // Un tick conectado reinicia la cuenta de persistencia.
        assertFalse(policy.onState(State.CONNECTED, 230_000))
        assertFalse(policy.onState(State.ENABLED_NOT_CONNECTED, 260_000))
        assertTrue(policy.onState(State.ENABLED_NOT_CONNECTED, 290_000))
    }

    // -- el pegamento ------------------------------------------------------------

    @Test
    fun `tick runs the two writes with the computed lists and records history`() {
        val runner = FakeRunner()
        val historyFile = File(tmp.root, "history.jsonl")
        val history = OperationHistory(historyFile)
        var now = 0L
        val rebinder = AccessibilityRebinder(
            state = { State.ENABLED_NOT_CONNECTED },
            currentList = { "$other:$own" },
            runner = runner,
            history = history,
            nowMs = { now },
            policy = AccessibilityRebindPolicy(badTicksToAct = 2, cooldownMs = 0),
        )
        rebinder.tick()
        assertTrue(runner.commands.isEmpty())
        now = 30_000
        rebinder.tick()
        assertEquals(1, runner.commands.size)
        val argv = runner.commands.single()
        assertEquals(other, argv[argv.size - 2])
        assertEquals("$other:$own", argv[argv.size - 1])
        val entries = history.load()
        assertEquals(1, entries.size)
        assertEquals("accessibility_rebind", entries.single().op)
        assertTrue(entries.single().ok)
    }

    @Test
    fun `tick records a failed attempt as not ok`() {
        val runner = FakeRunner(ShellResult(1, "", "sin permiso"))
        val history = OperationHistory(File(tmp.root, "history.jsonl"))
        val rebinder = AccessibilityRebinder(
            state = { State.ENABLED_NOT_CONNECTED },
            currentList = { own },
            runner = runner,
            history = history,
            nowMs = { 0L },
            policy = AccessibilityRebindPolicy(badTicksToAct = 1),
        )
        rebinder.tick()
        val entries = history.load()
        assertEquals(1, entries.size)
        assertFalse(entries.single().ok)
        assertTrue(entries.single().detail.contains("sin permiso"))
    }
}
