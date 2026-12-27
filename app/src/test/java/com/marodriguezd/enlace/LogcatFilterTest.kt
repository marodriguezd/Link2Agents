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

    @Test
    fun `main filter with pids keeps the app own tagged lines`() {
        // The Aura M5 case (27 Dec 2026): the probe's lines carry
        // its tag, never the package name — substring-only dropped
        // them all; the pid set keeps them.
        val raw = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=4123",
            "12-27 01:00:01.000  3000  3050 I OtraApp: ruido ajeno",
            "12-27 01:00:02.000  2000  2000 I PostProcessor: pssKb=51200",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 500, setOf(2000))
        assertTrue(out.contains("initMs=4123"))
        assertTrue(out.contains("pssKb=51200"))
        assertFalse(out.contains("ruido ajeno"))
    }

    @Test
    fun `main filter continuation lines follow their header verdict`() {
        val raw = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: primera línea",
            "segunda línea del mismo mensaje, sin cabecera",
            "12-27 01:00:01.000  3000  3050 I OtraApp: mensaje ajeno",
            "continuación ajena que no debe pasar",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 500, setOf(2000))
        assertTrue(out.contains("segunda línea del mismo mensaje"))
        assertFalse(out.contains("continuación ajena"))
    }

    @Test
    fun `main filter with an empty pid set is the substring filter`() {
        val raw = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=4123",
            "12-27 01:00:01.000  2000  2000 E AndroidRuntime: Process: $pkg, PID: 2000",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 500, emptySet())
        assertFalse(out.contains("initMs=4123"))
        assertTrue(out.contains("Process: $pkg"))
    }

    @Test
    fun `pidsOf resolves the main process and its sub-processes only`() {
        val table = listOf(
            "  PID NAME",
            " 2000 $pkg",
            " 2001 $pkg:llm",
            " 3000 com.otra.app",
            " 3001 com.otra.app:remote",
            "línea basura sin pid",
            "",
        ).joinToString("\n")
        assertEquals(setOf(2000, 2001), LogcatFilter.pidsOf(table, pkg))
        assertEquals(emptySet<Int>(), LogcatFilter.pidsOf("", pkg))
    }
}
