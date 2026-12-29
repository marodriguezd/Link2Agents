package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.FetchFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchFilesTest {

    @Test
    fun `parse accepts a json array of paths`() {
        val parsed = FetchFiles.parsePaths("""["/storage/emulated/0/a.srt","/sdcard/b.srt"]""")
        assertTrue(parsed is FetchFiles.Parsed.Ok)
        assertEquals(2, (parsed as FetchFiles.Parsed.Ok).paths.size)
    }

    @Test
    fun `parse rejects non-arrays empties non-strings and floods`() {
        assertTrue(FetchFiles.parsePaths("{}") is FetchFiles.Parsed.Error)
        assertTrue(FetchFiles.parsePaths("[]") is FetchFiles.Parsed.Error)
        assertTrue(FetchFiles.parsePaths("""["/a", 3]""") is FetchFiles.Parsed.Error)
        val flood = (1..FetchFiles.MAX_FILES + 1).joinToString(",", "[", "]") { "\"/storage/emulated/0/f$it\"" }
        assertTrue(FetchFiles.parsePaths(flood) is FetchFiles.Parsed.Error)
    }

    @Test
    fun `validate normalizes sdcard and keeps shared and staging paths`() {
        assertEquals(
            "/storage/emulated/0/Download/a.srt",
            FetchFiles.validatePath("/sdcard/Download/a.srt"),
        )
        assertEquals(
            "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files/x.srt",
            FetchFiles.validatePath(
                "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files/x.srt",
            ),
        )
        assertEquals(
            "/data/local/tmp/enlace/f.bin",
            FetchFiles.validatePath("/data/local/tmp/enlace/f.bin"),
        )
    }

    @Test
    fun `validate refuses traversal relative and out-of-rails paths`() {
        assertNull(FetchFiles.validatePath("/storage/emulated/0/../data/com.x/secret"))
        assertNull(FetchFiles.validatePath("Download/a.srt"))
        assertNull(FetchFiles.validatePath("/data/data/com.marodriguezd.enlace/files/x"))
        assertNull(FetchFiles.validatePath("/storage/emulated/0"))
        assertNull(FetchFiles.validatePath("/system/bin/sh"))
        assertNull(FetchFiles.validatePath(""))
    }

    @Test
    fun `stat parses the resolved path size and regularity`() {
        assertEquals(
            FetchFiles.StatResult("/storage/emulated/0/a.srt", 1234L, true),
            FetchFiles.parseStat("/storage/emulated/0/a.srt\n1234 regular file\n"),
        )
        assertEquals(
            FetchFiles.StatResult("/storage/emulated/0/dir", 4096L, false),
            FetchFiles.parseStat("/storage/emulated/0/dir\n4096 directory"),
        )
        // El stat de GNU llama al fichero de 0 bytes «regular empty file».
        assertEquals(
            FetchFiles.StatResult("/storage/emulated/0/vacio", 0L, true),
            FetchFiles.parseStat("/storage/emulated/0/vacio\n0 regular empty file"),
        )
        assertNull(FetchFiles.parseStat("SIN_RUTA"))
        assertNull(FetchFiles.parseStat("stat: no existe"))
        assertNull(FetchFiles.parseStat(""))
    }
}
