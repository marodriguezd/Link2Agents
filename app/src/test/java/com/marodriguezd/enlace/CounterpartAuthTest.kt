package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.CounterpartAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CounterpartAuthTest {

    private val stored = mapOf(
        "VM del agente" to "a".repeat(64),
        "Portátil" to "b".repeat(64),
    )

    @Test
    fun `a valid token resolves to its counterpart`() {
        assertEquals("VM del agente", CounterpartAuth.authenticate("a".repeat(64), stored))
        assertEquals("Portátil", CounterpartAuth.authenticate("b".repeat(64), stored))
    }

    @Test
    fun `unknown blank or missing tokens are rejected`() {
        assertNull(CounterpartAuth.authenticate("c".repeat(64), stored))
        assertNull(CounterpartAuth.authenticate("", stored))
        assertNull(CounterpartAuth.authenticate("   ", stored))
        assertNull(CounterpartAuth.authenticate(null, stored))
        assertNull(CounterpartAuth.authenticate("a".repeat(64), emptyMap()))
    }

    @Test
    fun `a revoked counterpart no longer authenticates`() {
        val afterRevoke = stored - "VM del agente"
        assertNull(CounterpartAuth.authenticate("a".repeat(64), afterRevoke))
    }

    @Test
    fun `generated tokens are 64 lowercase hex and differ`() {
        val one = CounterpartAuth.generateToken()
        val two = CounterpartAuth.generateToken()
        assertTrue(one.matches(Regex("[0-9a-f]{64}")))
        assertTrue(two.matches(Regex("[0-9a-f]{64}")))
        assertTrue(one != two)
    }
}
