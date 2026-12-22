package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.TailnetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailnetAddressTest {

    @Test
    fun `tailnet range is exactly 100_64_0_0 to 100_127_255_255`() {
        assertTrue(TailnetAddress.isTailnetIpv4("100.64.0.0"))
        assertTrue(TailnetAddress.isTailnetIpv4("100.64.0.20"))
        assertTrue(TailnetAddress.isTailnetIpv4("100.127.255.255"))
        assertFalse(TailnetAddress.isTailnetIpv4("100.63.255.255"))
        assertFalse(TailnetAddress.isTailnetIpv4("100.128.0.0"))
    }

    @Test
    fun `lan and public addresses are not tailnet`() {
        assertFalse(TailnetAddress.isTailnetIpv4("192.168.1.40"))
        assertFalse(TailnetAddress.isTailnetIpv4("10.0.0.2"))
        assertFalse(TailnetAddress.isTailnetIpv4("172.16.0.5"))
        assertFalse(TailnetAddress.isTailnetIpv4("8.8.8.8"))
        assertFalse(TailnetAddress.isTailnetIpv4("127.0.0.1"))
    }

    @Test
    fun `ipv6 and garbage are rejected`() {
        assertFalse(TailnetAddress.isTailnetIpv4("fd7a:115c:a1e0::dd2c:f302"))
        assertFalse(TailnetAddress.isTailnetIpv4("::1"))
        assertFalse(TailnetAddress.isTailnetIpv4("100.64.1"))
        assertFalse(TailnetAddress.isTailnetIpv4("100.64.1.999"))
        assertFalse(TailnetAddress.isTailnetIpv4(""))
    }

    @Test
    fun `select picks the tailnet address among all interfaces`() {
        val all = listOf("192.168.1.40", "fd7a:115c:a1e0::1", "100.85.224.72", "10.0.0.2")
        assertEquals("100.85.224.72", TailnetAddress.select(all))
        assertNull(TailnetAddress.select(listOf("192.168.1.40", "10.0.0.2")))
        assertNull(TailnetAddress.select(emptyList()))
    }
}
