package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.PushFiles
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushFilesTest {

    private fun manifest(vararg entries: String): String =
        entries.joinToString(",", "[", "]")

    private fun entry(body: String): String = "{$body}"

    @Test
    fun `a minimal manifest parses with defaults`() {
        val parsed = PushFiles.parseManifest(
            manifest(entry("\"path\":\"/cache/uploads/modelo.gguf\",\"dest\":\"downloads\"")),
        )
        val items = (parsed as PushFiles.Parsed.Ok).items
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("modelo.gguf", item.name)
        assertEquals(PushFiles.DEST_DOWNLOADS, item.dest)
        assertEquals(null, item.pkg)
        assertEquals("", item.subdir)
        assertFalse(item.overwrite)
    }

    @Test
    fun `a full manifest parses every field`() {
        val parsed = PushFiles.parseManifest(
            manifest(
                entry(
                    "\"path\":\"/cache/uploads/pack.bin\",\"dest\":\"files_dir\"," +
                        "\"package\":\"com.marodriguezd.auratranscribe\"," +
                        "\"subdir\":\"packs/v2\",\"overwrite\":\"true\"",
                ),
            ),
        )
        val item = (parsed as PushFiles.Parsed.Ok).items.single()
        assertEquals("com.marodriguezd.auratranscribe", item.pkg)
        assertEquals("packs/v2", item.subdir)
        assertTrue(item.overwrite)
    }

    @Test
    fun `shape errors fail the whole manifest`() {
        assertTrue(PushFiles.parseManifest("no json") is PushFiles.Parsed.Error)
        assertTrue(PushFiles.parseManifest("[]") is PushFiles.Parsed.Error)
        assertTrue(
            PushFiles.parseManifest(manifest(entry("\"dest\":\"downloads\"")))
                is PushFiles.Parsed.Error,
        )
        assertTrue(
            PushFiles.parseManifest(
                manifest(entry("\"path\":\"/cache/uploads/a.bin\",\"dest\":\"raiz\"")),
            ) is PushFiles.Parsed.Error,
        )
        assertTrue(
            PushFiles.parseManifest(
                manifest(
                    entry(
                        "\"path\":\"/cache/uploads/a.bin\",\"dest\":\"downloads\"," +
                            "\"overwrite\":\"quizas\"",
                    ),
                ),
            ) is PushFiles.Parsed.Error,
        )
    }

    @Test
    fun `unsafe names and subdirs are refused at parse`() {
        assertTrue(
            PushFiles.parseManifest(
                manifest(entry("\"path\":\"/cache/uploads/con espacio.bin\",\"dest\":\"downloads\"")),
            ) is PushFiles.Parsed.Error,
        )
        assertTrue(
            PushFiles.parseManifest(
                manifest(
                    entry(
                        "\"path\":\"/cache/uploads/a.bin\",\"dest\":\"downloads\"," +
                            "\"subdir\":\"../fuera\"",
                    ),
                ),
            ) is PushFiles.Parsed.Error,
        )
        assertTrue(
            PushFiles.parseManifest(
                manifest(
                    entry(
                        "\"path\":\"/cache/uploads/a.bin\",\"dest\":\"downloads\"," +
                            "\"subdir\":\"/absoluto\"",
                    ),
                ),
            ) is PushFiles.Parsed.Error,
        )
    }

    @Test
    fun `the batch cap is the shared 200`() {
        val many = (1..201).map {
            entry("\"path\":\"/cache/uploads/f$it.bin\",\"dest\":\"downloads\"")
        }
        assertTrue(
            PushFiles.parseManifest(manifest(*many.toTypedArray())) is PushFiles.Parsed.Error,
        )
    }

    @Test
    fun `subdir rails`() {
        assertTrue(PushFiles.isValidSubdir(""))
        assertTrue(PushFiles.isValidSubdir("packs"))
        assertTrue(PushFiles.isValidSubdir("packs/v2-final"))
        assertFalse(PushFiles.isValidSubdir(".."))
        assertFalse(PushFiles.isValidSubdir("a/../b"))
        assertFalse(PushFiles.isValidSubdir("a//b"))
        assertFalse(PushFiles.isValidSubdir("a/"))
        assertFalse(PushFiles.isValidSubdir("con espacio"))
        assertFalse(PushFiles.isValidSubdir((1..9).joinToString("/") { "s$it" }))
    }

    @Test
    fun `destination paths are built per kind`() {
        val base = PushFiles.Item(
            path = "/cache/uploads/m.bin", name = "m.bin",
            dest = PushFiles.DEST_DOWNLOADS, pkg = null, subdir = "", overwrite = false,
        )
        assertEquals("/storage/emulated/0/Download", PushFiles.sharedDestDir(base))
        assertEquals(
            "/storage/emulated/0/Download/sub",
            PushFiles.sharedDestDir(base.copy(subdir = "sub")),
        )
        val external = base.copy(
            dest = PushFiles.DEST_EXTERNAL, pkg = "com.marodriguezd.auratranscribe",
        )
        assertEquals(
            "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files",
            PushFiles.sharedDestDir(external),
        )
        val filesDir = base.copy(
            dest = PushFiles.DEST_FILES_DIR,
            pkg = "com.marodriguezd.auratranscribe",
            subdir = "packs",
        )
        assertEquals("files/packs", PushFiles.filesDirRelDir(filesDir))
        assertEquals(
            "/data/data/com.marodriguezd.auratranscribe/files/packs/m.bin",
            PushFiles.destDisplay(filesDir),
        )
    }

    @Test
    fun `delivery output parses verified, refusals and garbage`() {
        val sha = "a".repeat(64)
        val verified = PushFiles.parseDeliverOutput("$sha  /destino/m.bin\n1234")
        assertEquals(
            PushFiles.DeliverOutcome.Verified(sha, 1234),
            verified,
        )
        assertEquals(
            PushFiles.DeliverOutcome.DestExists,
            PushFiles.parseDeliverOutput("DEST_EXISTE"),
        )
        assertEquals(
            PushFiles.DeliverOutcome.NotDebuggable,
            PushFiles.parseDeliverOutput("NO_DEBUGGABLE"),
        )
        assertEquals(
            PushFiles.DeliverOutcome.DestSymlink,
            PushFiles.parseDeliverOutput("DEST_ENLACE"),
        )
        assertTrue(
            PushFiles.parseDeliverOutput("FALLO_COPIA") is PushFiles.DeliverOutcome.Failed,
        )
        assertTrue(
            PushFiles.parseDeliverOutput("") is PushFiles.DeliverOutcome.Failed,
        )
        assertTrue(
            PushFiles.parseDeliverOutput("basura sin forma") is PushFiles.DeliverOutcome.Failed,
        )
    }

    @Test
    fun `the digest helper hashes what it reads`() {
        // SHA-256 of "abc" (FIPS 180-4 example).
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PushFiles.sha256Hex(ByteArrayInputStream("abc".toByteArray())),
        )
    }
}
