package com.marodriguezd.enlace

import com.marodriguezd.enlace.accessibility.AccessibilityStatus
import com.marodriguezd.enlace.accessibility.AccessibilityStatus.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three-state accessibility status (23 Dec 2026): after the app
 * crashed, Settings showed the switch ON while the service was not
 * bound — the app said «sin activar» and sent the owner to a switch
 * that already showed on. Detection must separate the setting from
 * the connection.
 */
class AccessibilityStatusTest {

    private val ours =
        "com.marodriguezd.enlace/com.marodriguezd.enlace.accessibility.EnlaceAccessibilityService"
    private val oursRelative = "com.marodriguezd.enlace/.accessibility.EnlaceAccessibilityService"
    private val other = "com.example.otro/com.example.otro.SuServicio"

    @Test
    fun `wire names are the stable snake case of each state`() {
        assertEquals("connected", AccessibilityStatus.wireName(State.CONNECTED))
        assertEquals(
            "enabled_not_connected",
            AccessibilityStatus.wireName(State.ENABLED_NOT_CONNECTED),
        )
        assertEquals("not_enabled", AccessibilityStatus.wireName(State.NOT_ENABLED))
    }

    @Test
    fun `connected wins over every setting`() {
        assertEquals(State.CONNECTED, AccessibilityStatus.evaluate(true, null, false))
        assertEquals(State.CONNECTED, AccessibilityStatus.evaluate(true, ours, true))
    }

    @Test
    fun `listed and enabled but not connected is the post-crash state`() {
        assertEquals(
            State.ENABLED_NOT_CONNECTED,
            AccessibilityStatus.evaluate(false, "$other:$ours", true),
        )
        assertEquals(
            State.ENABLED_NOT_CONNECTED,
            AccessibilityStatus.evaluate(false, oursRelative, true),
        )
    }

    @Test
    fun `listed but accessibility master switch off is not enabled`() {
        assertEquals(State.NOT_ENABLED, AccessibilityStatus.evaluate(false, ours, false))
    }

    @Test
    fun `not listed is not enabled`() {
        assertEquals(State.NOT_ENABLED, AccessibilityStatus.evaluate(false, other, true))
        assertEquals(State.NOT_ENABLED, AccessibilityStatus.evaluate(false, null, true))
        assertEquals(State.NOT_ENABLED, AccessibilityStatus.evaluate(false, "", true))
    }

    @Test
    fun `the listing parser matches only our component`() {
        assertTrue(AccessibilityStatus.isOurServiceListed(ours))
        assertTrue(AccessibilityStatus.isOurServiceListed(oursRelative))
        assertTrue(AccessibilityStatus.isOurServiceListed("$other:$ours"))
        assertFalse(AccessibilityStatus.isOurServiceListed(other))
        assertFalse(AccessibilityStatus.isOurServiceListed("com.marodriguezd.enlace"))
        assertFalse(AccessibilityStatus.isOurServiceListed(null))
    }

    @Test
    fun `the op detail names the remedy for the post-crash state`() {
        val detail = AccessibilityStatus.screenOpDetail(State.ENABLED_NOT_CONNECTED)
        assertTrue(detail.contains("activado en Ajustes pero no conectado"))
        assertTrue(detail.contains("desactívalo y vuelve a activarlo"))
        assertEquals(
            "servicio de accesibilidad no activo (se concede en Ajustes del sistema)",
            AccessibilityStatus.screenOpDetail(State.NOT_ENABLED),
        )
    }
}
