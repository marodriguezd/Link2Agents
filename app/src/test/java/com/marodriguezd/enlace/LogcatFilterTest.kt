package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.LogcatFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatFilterTest {

    private val pkg = "com.marodriguezd.aura"

    @Test
    fun `crash filter keeps whole records that name the package`() {
        val raw = listOf(
            "--------- beginning of crash",
            "F libc: Fatal signal 11 in tid 1 (com.otra.app)",
            "#00 pc 0000 /lib/otra.so",
            "--------- beginning of crash",
            "F libc: Fatal signal 6 in tid 2 ($pkg)",
            "#00 pc 1111 /lib/aura.so",
            "#01 pc 2222 /lib/aura.so",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "crash", 500)
        assertTrue(out.contains("Fatal signal 6"))
        assertTrue(out.contains("#01 pc 2222"))
        assertFalse(out.contains("com.otra.app"))
        assertFalse(out.contains("Fatal signal 11"))
    }

    @Test
    fun `crash filter keeps a record whose only package mention is the last line`() {
        val raw = listOf(
            "--------- beginning of crash",
            "F libc: Fatal signal 6 in tid 2 (proceso)",
            "#00 pc 1111 /lib/sin_nombre.so",
            "Cmdline: $pkg",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "crash", 500)
        assertTrue(out.contains("Fatal signal 6"))
        assertTrue(out.contains("#00 pc 1111"))
    }

    @Test
    fun `main filter keeps only lines naming the package`() {
        val raw = listOf(
            "I ActivityManager: Start proc 2000:$pkg/u0a1 for service",
            "I ActivityManager: Start proc 3000:com.otra.app/u0a2 for service",
            "E AndroidRuntime: Process: $pkg, PID: 2000",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 500)
        assertEquals(2, out.lines().size)
        assertFalse(out.contains("com.otra.app"))
    }

    @Test
    fun `the line cap keeps the newest lines`() {
        val raw = (1..10).joinToString("\n") { "línea $it de $pkg" }
        val out = LogcatFilter.filter(raw, pkg, "main", 3)
        assertEquals(listOf("línea 8 de $pkg", "línea 9 de $pkg", "línea 10 de $pkg"), out.lines())
    }

    @Test
    fun `no match is an empty string`() {
        assertEquals("", LogcatFilter.filter("nada que ver", pkg, "crash", 500))
        assertEquals("", LogcatFilter.filter("nada que ver", pkg, "main", 500))
    }
}
