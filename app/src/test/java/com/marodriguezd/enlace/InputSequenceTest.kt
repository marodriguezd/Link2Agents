package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.InputSequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `input_sequence` parser (blind driving, 26 Dec 2026): the
 * steps face the same coordinate rails as the standalone ops — here
 * the injected coordinate check is the catalog cap, standing in for
 * the executor's screen-size-aware one.
 */
class InputSequenceTest {

    private val coordinate: (Map<String, String>, String, Boolean) -> Int? =
        { fields, name, _ -> fields[name]?.toIntOrNull()?.takeIf { it in 0..20_000 } }

    private fun parse(raw: String) = InputSequence.parse(raw, coordinate)

    @Test
    fun `a mixed sequence parses into typed steps`() {
        val parsed = parse(
            """[
              {"do":"tap_input","x":540,"y":1200},
              {"do":"wait","ms":800},
              {"do":"swipe_input","x1":540,"y1":1800,"x2":540,"y2":600}
            ]""",
        )
        assertNull(parsed.error)
        val steps = parsed.steps!!
        assertEquals(InputSequence.Step.Tap(540, 1200), steps[0])
        assertEquals(InputSequence.Step.Wait(800), steps[1])
        assertEquals(
            InputSequence.Step.Swipe(540, 1800, 540, 600, 300),
            steps[2],
        )
    }

    @Test
    fun `malformed shapes are rejected with their reason`() {
        assertNotNull(parse("esto no es json").error)
        assertNotNull(parse("""{"do":"tap_input"}""").error) // no es un array
        assertNotNull(parse("[]").error) // vacía
        assertNotNull(parse("""[42]""").error) // paso no objeto
        assertTrue(parse("[]").error!!.contains("vacía"))
    }

    @Test
    fun `unknown steps and bad coordinates are rejected`() {
        val unknown = parse("""[{"do":"press_key","key":"back"}]""")
        assertTrue(unknown.error!!.contains("fuera de la lista"))
        val badCoord = parse("""[{"do":"tap_input","x":20001,"y":0}]""")
        assertTrue(badCoord.error!!.contains("coordenada no válida"))
        val missing = parse("""[{"do":"tap_input","x":10}]""")
        assertNotNull(missing.error)
    }

    @Test
    fun `the caps hold — steps, one wait, total waits, swipe duration`() {
        val fiftyOne = (1..51).joinToString(",", "[", "]") { """{"do":"wait","ms":0}""" }
        assertTrue(parse(fiftyOne).error!!.contains("demasiado larga"))
        val longWait = parse("""[{"do":"wait","ms":30001}]""")
        assertTrue(longWait.error!!.contains("fuera de rango"))
        val totalOver = (1..5).joinToString(",", "[", "]") { """{"do":"wait","ms":30000}""" }
        assertTrue(parse(totalOver).error!!.contains("suma de esperas"))
        val badDuration = parse(
            """[{"do":"swipe_input","x1":0,"y1":0,"x2":1,"y2":1,"durationMs":10}]""",
        )
        assertTrue(badDuration.error!!.contains("durationMs fuera de rango"))
        // Justo en los topes: 50 pasos y 120 s de esperas pasan.
        val atCaps = (1..4).joinToString(",", "[", "]") { """{"do":"wait","ms":30000}""" }
        assertNull(parse(atCaps).error)
    }
}
