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
    fun `main filter with an empty pid set degrades to substring plus continuation`() {
        // Degradation is substring + continuation inheritance, not
        // the old filter byte for byte (critic finding F2): the
        // tagged line is dropped, the package-named header passes
        // and its nameless continuation follows it.
        val raw = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=4123",
            "12-27 01:00:01.000  2000  2000 E AndroidRuntime: Process: $pkg, PID: 2000",
            "detalle envuelto sin nombre de paquete",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 500, emptySet())
        assertFalse(out.contains("initMs=4123"))
        assertTrue(out.contains("Process: $pkg"))
        assertTrue(out.contains("detalle envuelto"))
    }

    @Test
    fun `the cap keeps the newest of the union and can displace a named line`() {
        // Pinned cap semantics (critic finding F1): before the cap
        // the kept sequence is a superset of the substring-only
        // filter; the cap keeps the newest maxLines of the union,
        // so newer pid-matched lines displace an older named one.
        val raw = listOf(
            "12-27 01:00:00.000  2000  2000 E AndroidRuntime: Process: $pkg, PID: 2000",
            "12-27 01:00:01.000  2000  2050 I LiteRtLlmBridge: initMs=1",
            "12-27 01:00:02.000  2000  2050 I LiteRtLlmBridge: initMs=2",
        ).joinToString("\n")
        val out = LogcatFilter.filter(raw, pkg, "main", 2, setOf(2000))
        assertEquals(listOf(raw.lines()[1], raw.lines()[2]), out.lines())
    }

    @Test
    fun `year-prefixed threadtime headers still match by pid`() {
        // Critic finding F3: some Android builds emit
        // YYYY-MM-DD in threadtime; the header pattern accepts it.
        val raw = "2026-12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=9"
        val out = LogcatFilter.filter(raw, pkg, "main", 500, setOf(2000))
        assertTrue(out.contains("initMs=9"))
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

    @Test
    fun `real A059 threadtime fixture filters by pid`() {
        // Harvested 27 Dec 2026 from the real device during the
        // PR #27 verification: 16 lines the new filter returned
        // for Aura on the A059 (year-less threadtime, the format
        // this device emits). Four of them, under Aura's pid
        // 29680 with framework tags, name no package at all —
        // they survive only through the pid rule; with an empty
        // pid set exactly those four drop (critic finding F3:
        // the format is pinned against the device, not assumed).
        // trimEnd: the file's final newline would otherwise add
        // an empty tail element to lines() and blur the counts.
        val raw = javaClass.getResourceAsStream("/logcat-threadtime-a059.txt")!!
            .bufferedReader().readText().trimEnd()
        val aura = "com.marodriguezd.auratranscribe"
        val withPids = LogcatFilter.filter(raw, aura, "main", 500, setOf(29680))
        assertEquals(16, withPids.lines().size)
        val degraded = LogcatFilter.filter(raw, aura, "main", 500, emptySet())
        assertEquals(12, degraded.lines().size)
        assertFalse(degraded.contains("WindowOnBackDispatcher"))
    }

    @Test
    fun `pidsOf does not leak into prefix-sharing packages`() {
        // The colon guard is load-bearing in the fleet: aura must
        // not inherit auratranscribe's pids (critic finding F4).
        val table = listOf(
            " 4000 com.marodriguezd.auratranscribe",
            " 4001 com.marodriguezd.aura2",
            " 4002 com.marodriguezd.aura:webview",
            " 4003 com.marodriguezd.aura",
        ).joinToString("\n")
        assertEquals(setOf(4002, 4003), LogcatFilter.pidsOf(table, pkg))
    }
}
