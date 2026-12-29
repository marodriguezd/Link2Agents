package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.Executor
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.Order
import com.marodriguezd.enlace.executor.ShellResult
import com.marodriguezd.enlace.executor.ShellRunner
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeRunner(
        var result: ShellResult = ShellResult(0, "salida", ""),
    ) : ShellRunner {
        val commands = mutableListOf<List<String>>()
        override fun run(argv: List<String>, timeoutMs: Long): ShellResult {
            commands += argv
            return result
        }
    }

    private class QueueRunner(vararg results: ShellResult) : ShellRunner {
        val commands = mutableListOf<List<String>>()
        private val queue = ArrayDeque(results.toList())

        override fun run(argv: List<String>, timeoutMs: Long): ShellResult {
            commands += argv
            return if (queue.isEmpty()) ShellResult(0, "", "") else queue.removeFirst()
        }
    }

    private class FailAfterRunner(private val failOnCall: Int) : ShellRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(argv: List<String>, timeoutMs: Long): ShellResult {
            commands += argv
            return if (commands.size >= failOnCall) {
                ShellResult(1, "", "boom")
            } else {
                ShellResult(0, "", "")
            }
        }
    }

    private fun executor(
        runner: ShellRunner,
        shizuku: Boolean = true,
        historyFile: File = File(tmp.root, "history.jsonl"),
        fileStager: (String) -> String? = { null },
        screenSize: Pair<Int, Int>? = null,
        allowedDirs: List<String> = listOf("/cache/enlace", "/data/local/tmp/enlace"),
    ): Executor = Executor(
        runner = runner,
        history = OperationHistory(historyFile),
        shizukuReady = { shizuku },
        launchComponentResolver = { pkg -> "$pkg/.MainActivity" },
        installAllowedDirs = { allowedDirs },
        fileStager = fileStager,
        screenSize = { screenSize },
    )

    @Test
    fun `install from the private inbox is staged to data local tmp first`() {
        val runner = FakeRunner()
        val exec = executor(runner, fileStager = { "/data/local/tmp/enlace/aura.apk" })
        val result = exec.execute(
            order(Executor.OP_INSTALL_FROM_PATH, "path" to "/cache/enlace/aura.apk"),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(
            listOf("pm", "install", "-r", "/data/local/tmp/enlace/aura.apk"),
            runner.commands.single(),
        )
    }

    @Test
    fun `install fails cleanly when staging is unavailable`() {
        val runner = FakeRunner()
        val result = executor(runner).execute(
            order(Executor.OP_INSTALL_FROM_PATH, "path" to "/cache/enlace/aura.apk"),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("staging"))
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `install from data local tmp needs no staging`() {
        val runner = FakeRunner()
        val exec = executor(runner, fileStager = { error("no debe llamarse") })
        val result = exec.execute(
            order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/aura.apk"),
            "AgentVM",
        )
        assertTrue(result.ok)
    }

    // -- push_batch ------------------------------------------------------

    private fun trayFile(name: String, content: ByteArray): File {
        val file = File(tmp.root, name)
        file.writeBytes(content)
        return file
    }

    private fun verifiedAnswer(file: File): ShellResult {
        val sha = java.io.FileInputStream(file).use {
            com.marodriguezd.enlace.executor.PushFiles.sha256Hex(it)
        }
        return ShellResult(0, "$sha  destino\n${file.length()}", "")
    }

    private fun pushExec(runner: ShellRunner): Executor = executor(
        runner,
        fileStager = { it },
        allowedDirs = listOf(tmp.root.absolutePath),
    )

    @Test
    fun `push batch delivers several files and deletes the tray sources`() {
        val a = trayFile("a.bin", "contenido a".toByteArray())
        val b = trayFile("b.bin", "contenido b, otro".toByteArray())
        val runner = QueueRunner(verifiedAnswer(a), verifiedAnswer(b))
        val manifest = "[" +
            "{\"path\":\"${a.absolutePath}\",\"dest\":\"downloads\"}," +
            "{\"path\":\"${b.absolutePath}\",\"dest\":\"external\"," +
            "\"package\":\"com.marodriguezd.auratranscribe\",\"subdir\":\"packs\"}" +
            "]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.detail, result.ok)
        assertTrue(result.detail.contains("2/2"))
        val files = org.json.JSONObject(result.output).getJSONArray("files")
        assertEquals(2, files.length())
        assertTrue(files.getJSONObject(0).getBoolean("ok"))
        assertTrue(files.getJSONObject(1).getBoolean("ok"))
        assertEquals(
            "/storage/emulated/0/Android/data/com.marodriguezd.auratranscribe/files/packs/b.bin",
            files.getJSONObject(1).getString("dest"),
        )
        // Move semantics: a verified delivery deletes the tray source.
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    @Test
    fun `push batch reports a failure inside the batch and keeps its source`() {
        val good = trayFile("good.bin", "bien".toByteArray())
        val blocked = trayFile("blocked.bin", "ya estaba".toByteArray())
        val runner = QueueRunner(verifiedAnswer(good), ShellResult(0, "DEST_EXISTE", ""))
        val manifest = "[" +
            "{\"path\":\"${good.absolutePath}\",\"dest\":\"downloads\"}," +
            "{\"path\":\"${blocked.absolutePath}\",\"dest\":\"downloads\"}" +
            "]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.ok)
        assertTrue(result.detail.contains("1/2"))
        val files = org.json.JSONObject(result.output).getJSONArray("files")
        assertTrue(files.getJSONObject(0).getBoolean("ok"))
        val failed = files.getJSONObject(1)
        assertFalse(failed.getBoolean("ok"))
        assertTrue(failed.getString("detail").contains("ya existe"))
        assertFalse(good.exists())
        assertTrue(blocked.exists())
    }

    @Test
    fun `push batch marks a missing tray file and still delivers the rest`() {
        val present = trayFile("present.bin", "aquí".toByteArray())
        val runner = QueueRunner(verifiedAnswer(present))
        val manifest = "[" +
            "{\"path\":\"${tmp.root.absolutePath}/fantasma.bin\",\"dest\":\"downloads\"}," +
            "{\"path\":\"${present.absolutePath}\",\"dest\":\"downloads\"}" +
            "]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.ok)
        val files = org.json.JSONObject(result.output).getJSONArray("files")
        assertFalse(files.getJSONObject(0).getBoolean("ok"))
        assertTrue(
            files.getJSONObject(0).getString("detail").contains("no está en la bandeja"),
        )
        assertTrue(files.getJSONObject(1).getBoolean("ok"))
    }

    @Test
    fun `push batch rejects a destination hash that does not match`() {
        val file = trayFile("m.bin", "íntegro".toByteArray())
        val wrong = ShellResult(0, "${"0".repeat(64)}  destino\n${file.length()}", "")
        // Delivery answer + the removal of the unverified copy.
        val runner = QueueRunner(wrong, ShellResult(0, "", ""))
        val manifest = "[{\"path\":\"${file.absolutePath}\",\"dest\":\"downloads\"}]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.ok)
        val verdict = org.json.JSONObject(result.output).getJSONArray("files").getJSONObject(0)
        assertFalse(verdict.getBoolean("ok"))
        assertTrue(verdict.getString("detail").contains("no coincide"))
        assertTrue(file.exists())
        // The bad destination copy was ordered removed.
        assertEquals(listOf("rm", "-f", "/storage/emulated/0/Download/m.bin"), runner.commands[1])
    }

    @Test
    fun `push batch delivers into a private files dir through run-as`() {
        val file = trayFile("pack.bin", "pack de modelos".toByteArray())
        val runner = QueueRunner(verifiedAnswer(file))
        val manifest = "[{\"path\":\"${file.absolutePath}\",\"dest\":\"files_dir\"," +
            "\"package\":\"com.marodriguezd.auratranscribe\",\"subdir\":\"packs\"}]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.detail, result.ok)
        val verdict = org.json.JSONObject(result.output).getJSONArray("files").getJSONObject(0)
        assertTrue(verdict.getBoolean("ok"))
        assertEquals(
            "/data/data/com.marodriguezd.auratranscribe/files/packs/pack.bin",
            verdict.getString("dest"),
        )
        // The delivery went through the run-as script, package as $1.
        val argv = runner.commands.single()
        assertTrue(argv[2].contains("run-as"))
        assertEquals("com.marodriguezd.auratranscribe", argv[4])
        assertFalse(file.exists())
    }

    @Test
    fun `push batch reports a files dir the shell cannot enter`() {
        val file = trayFile("pack.bin", "pack".toByteArray())
        val runner = QueueRunner(ShellResult(0, "NO_DEBUGGABLE", ""))
        val manifest = "[{\"path\":\"${file.absolutePath}\",\"dest\":\"files_dir\"," +
            "\"package\":\"com.marodriguezd.auratranscribe\"}]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.ok)
        val verdict = org.json.JSONObject(result.output).getJSONArray("files").getJSONObject(0)
        assertFalse(verdict.getBoolean("ok"))
        assertTrue(verdict.getString("detail").contains("run-as"))
        assertTrue(file.exists())
    }

    @Test
    fun `push batch removes a failed copy so nothing partial stays behind`() {
        val file = trayFile("big.bin", "a medias".toByteArray())
        // The copy script reports failure; the removal follows.
        val runner = QueueRunner(
            ShellResult(0, "FALLO_COPIA", ""),
            ShellResult(0, "", ""),
        )
        val manifest = "[{\"path\":\"${file.absolutePath}\",\"dest\":\"downloads\"}]"
        val result = pushExec(runner).execute(
            order(Executor.OP_PUSH_BATCH, "files" to manifest), "AgentVM",
        )
        assertTrue(result.ok)
        val verdict = org.json.JSONObject(result.output).getJSONArray("files").getJSONObject(0)
        assertFalse(verdict.getBoolean("ok"))
        assertTrue(file.exists())
        assertEquals(
            listOf("rm", "-f", "/storage/emulated/0/Download/big.bin"),
            runner.commands[1],
        )
    }

    @Test
    fun `push batch rails reject bad manifests whole`() {
        val runner = FakeRunner()
        val exec = pushExec(runner)
        // files_dir without a package.
        var result = exec.execute(
            order(
                Executor.OP_PUSH_BATCH,
                "files" to "[{\"path\":\"${tmp.root.absolutePath}/x.bin\",\"dest\":\"files_dir\"}]",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("exige package"))
        // Enlace never delivers into itself.
        result = exec.execute(
            order(
                Executor.OP_PUSH_BATCH,
                "files" to "[{\"path\":\"${tmp.root.absolutePath}/x.bin\",\"dest\":\"external\"," +
                    "\"package\":\"com.marodriguezd.enlace\"}]",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("a sí mismo"))
        // A path outside the tray.
        result = exec.execute(
            order(
                Executor.OP_PUSH_BATCH,
                "files" to "[{\"path\":\"/etc/passwd\",\"dest\":\"downloads\"}]",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("fuera de la bandeja"))
        // downloads takes no package.
        result = exec.execute(
            order(
                Executor.OP_PUSH_BATCH,
                "files" to "[{\"path\":\"${tmp.root.absolutePath}/x.bin\",\"dest\":\"downloads\"," +
                    "\"package\":\"com.marodriguezd.auratranscribe\"}]",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("no lleva package"))
        assertTrue(runner.commands.isEmpty())
    }

    private fun order(op: String, vararg args: Pair<String, String>) =
        Order(id = "1", op = op, args = mapOf(*args))

    @Test
    fun `validate accepts well-formed orders without executing`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        assertEquals(null, exec.validate(order(Executor.OP_PING)))
        assertEquals(
            null,
            exec.validate(
                order(
                    Executor.OP_GRANT_PERMISSION,
                    "package" to "com.marodriguezd.aura",
                    "permission" to "android.permission.POST_NOTIFICATIONS",
                ),
            ),
        )
        assertEquals(
            null,
            exec.validate(order(Executor.OP_TAP, "x" to "10", "y" to "20")),
        )
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `validate rejects what execute would reject`() {
        val exec = executor(FakeRunner())
        assertTrue(exec.validate(order("no_existe"))!!.contains("lista cerrada"))
        assertTrue(
            exec.validate(
                order(
                    Executor.OP_GRANT_PERMISSION,
                    "package" to "com.otra.app",
                    "permission" to "android.permission.CAMERA",
                ),
            )!!.contains("flota"),
        )
        assertTrue(
            exec.validate(
                order(Executor.OP_INSTALL_FROM_PATH, "path" to "/sdcard/x.apk"),
            )!!.contains("ruta no permitida"),
        )
        assertTrue(
            exec.validate(order(Executor.OP_TAP, "x" to "99999", "y" to "0")) != null,
        )
        assertTrue(
            exec.validate(order(Executor.OP_PRESS_KEY, "key" to "power")) != null,
        )
        assertTrue(
            exec.validate(order(Executor.OP_UNINSTALL, "package" to "com.marodriguezd.enlace")) !=
                null,
        )
    }

    @Test
    fun `validate does not consult device state gates`() {
        // Shizuku down: execute() would refuse, validate() must not —
        // batch acceptance is static; the gate resolves at execution.
        val exec = executor(FakeRunner(), shizuku = false)
        assertEquals(
            null,
            exec.validate(order(Executor.OP_LAUNCH_APP, "package" to "com.marodriguezd.aura")),
        )
    }

    @Test
    fun `ping answers without shizuku`() {
        val runner = FakeRunner()
        val result = executor(runner, shizuku = false)
            .execute(order(Executor.OP_PING), "AgentVM")
        assertTrue(result.ok)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `unknown op is rejected and recorded`() {
        val runner = FakeRunner()
        val file = File(tmp.root, "history.jsonl")
        val result = executor(runner, historyFile = file)
            .execute(order("factory_reset"), "AgentVM")
        assertFalse(result.ok)
        assertTrue(runner.commands.isEmpty())
        val entries = OperationHistory(file).load()
        assertEquals(1, entries.size)
        assertEquals("factory_reset", entries[0].op)
        assertFalse(entries[0].ok)
        assertEquals("AgentVM", entries[0].counterpart)
    }

    @Test
    fun `privileged ops refuse when shizuku is not ready`() {
        val runner = FakeRunner()
        val result = executor(runner, shizuku = false)
            .execute(order(Executor.OP_LAUNCH_APP, "package" to "com.example.app"), "AgentVM")
        assertFalse(result.ok)
        assertTrue(result.detail.contains("Shizuku"))
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `launch app resolves the component and starts it`() {
        val runner = FakeRunner()
        val result = executor(runner)
            .execute(order(Executor.OP_LAUNCH_APP, "package" to "com.marodriguezd.enlace"), "AgentVM")
        assertTrue(result.ok)
        assertEquals(
            listOf("am", "start", "-n", "com.marodriguezd.enlace/.MainActivity"),
            runner.commands.single(),
        )
    }

    @Test
    fun `grant permission works for fleet packages only`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        val ok = exec.execute(
            order(
                Executor.OP_GRANT_PERMISSION,
                "package" to "com.marodriguezd.aura",
                "permission" to "android.permission.RECORD_AUDIO",
            ),
            "AgentVM",
        )
        assertTrue(ok.ok)
        assertEquals(
            listOf("pm", "grant", "com.marodriguezd.aura", "android.permission.RECORD_AUDIO"),
            runner.commands.single(),
        )
        val rejected = exec.execute(
            order(
                Executor.OP_GRANT_PERMISSION,
                "package" to "com.whatsapp",
                "permission" to "android.permission.RECORD_AUDIO",
            ),
            "AgentVM",
        )
        assertFalse(rejected.ok)
        assertEquals(1, runner.commands.size)
    }

    @Test
    fun `a malformed permission is rejected`() {
        val runner = FakeRunner()
        val result = executor(runner).execute(
            order(
                Executor.OP_GRANT_PERMISSION,
                "package" to "com.marodriguezd.aura",
                "permission" to "RECORD_AUDIO; rm -rf /",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `uninstall refuses own package and non-fleet, allows fleet`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        assertFalse(
            exec.execute(order(Executor.OP_UNINSTALL, "package" to "com.marodriguezd.enlace"), "AgentVM").ok,
        )
        assertFalse(
            exec.execute(order(Executor.OP_UNINSTALL, "package" to "com.whatsapp"), "AgentVM").ok,
        )
        assertTrue(
            exec.execute(order(Executor.OP_UNINSTALL, "package" to "com.marodriguezd.aura"), "AgentVM").ok,
        )
        assertEquals(listOf("pm", "uninstall", "com.marodriguezd.aura"), runner.commands.single())
    }

    @Test
    fun `force stop refuses own package and non-fleet, allows fleet`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        assertFalse(
            exec.execute(order(Executor.OP_FORCE_STOP, "package" to "com.marodriguezd.enlace"), "AgentVM").ok,
        )
        assertFalse(
            exec.execute(order(Executor.OP_FORCE_STOP, "package" to "com.whatsapp"), "AgentVM").ok,
        )
        assertTrue(
            exec.execute(order(Executor.OP_FORCE_STOP, "package" to "com.marodriguezd.aura"), "AgentVM").ok,
        )
        assertEquals(listOf("am", "force-stop", "com.marodriguezd.aura"), runner.commands.single())
    }

    @Test
    fun `install only from allowed dirs and apk files`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        assertTrue(
            exec.execute(
                order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/aura.apk"),
                "AgentVM",
            ).ok,
        )
        assertFalse(
            exec.execute(
                order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/../secreto.apk"),
                "AgentVM",
            ).ok,
        )
        assertFalse(
            exec.execute(
                order(Executor.OP_INSTALL_FROM_PATH, "path" to "/sdcard/Download/aura.apk"),
                "AgentVM",
            ).ok,
        )
        assertFalse(
            exec.execute(
                order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/notas.txt"),
                "AgentVM",
            ).ok,
        )
        assertEquals(1, runner.commands.size)
    }

    @Test
    fun `shell runs catalog commands and rejects free text`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        assertTrue(exec.execute(order(Executor.OP_SHELL, "command" to "battery"), "AgentVM").ok)
        assertEquals(listOf("dumpsys", "battery"), runner.commands.single())
        val rejected = exec.execute(order(Executor.OP_SHELL, "command" to "rm -rf /"), "AgentVM")
        assertFalse(rejected.ok)
        assertEquals(1, runner.commands.size)
    }

    @Test
    fun `a failing command reports not ok with its output`() {
        val runner = FakeRunner(ShellResult(1, "", "Failure [INSTALL_FAILED]"))
        val result = executor(runner).execute(
            order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/aura.apk"),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.output.contains("INSTALL_FAILED"))
    }

    @Test
    fun `logcat rejects packages outside the fleet`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        val result = exec.execute(
            order(Executor.OP_LOGCAT, "package" to "com.example.otra"),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("flota"))
        assertTrue(runner.commands.isEmpty())
        assertTrue(
            exec.validate(order(Executor.OP_LOGCAT, "package" to "com.example.otra")) != null,
        )
    }

    @Test
    fun `logcat rejects a buffer outside the enum and out-of-range bounds`() {
        val exec = executor(FakeRunner())
        assertTrue(
            exec.validate(
                order(
                    Executor.OP_LOGCAT,
                    "package" to "com.marodriguezd.aura",
                    "buffer" to "radio",
                ),
            ) != null,
        )
        assertTrue(
            exec.validate(
                order(
                    Executor.OP_LOGCAT,
                    "package" to "com.marodriguezd.aura",
                    "lines" to "501",
                ),
            ) != null,
        )
        assertTrue(
            exec.validate(
                order(
                    Executor.OP_LOGCAT,
                    "package" to "com.marodriguezd.aura",
                    "minutes" to "181",
                ),
            ) != null,
        )
        assertEquals(
            null,
            exec.validate(
                order(
                    Executor.OP_LOGCAT,
                    "package" to "com.marodriguezd.aura",
                    "buffer" to "main",
                    "lines" to "500",
                    "minutes" to "180",
                ),
            ),
        )
    }

    @Test
    fun `logcat crash keeps the whole record of the fleet package only`() {
        val dump = """
            --------- beginning of crash
            12-24 03:00:00.000  1000  1000 F libc: Fatal signal 11 (SIGSEGV), code 1, fault addr 0x0 in tid 1000 (com.otra.app), pid 1000 (com.otra.app)
            #00 pc 0000000000000000  /data/app/com.otra.app/lib.so
            --------- beginning of crash
            12-24 04:00:00.000  2000  2000 F libc: Fatal signal 6 (SIGABRT), code -1 in tid 2000 (com.marodriguezd.aura), pid 2000 (com.marodriguezd.aura)
            #00 pc 0000000000001111  /data/app/com.marodriguezd.aura/libaura_llm.so
            #01 pc 0000000000002222  /data/app/com.marodriguezd.aura/libaura_llm.so (sin nombre de paquete en este frame)
        """.trimIndent()
        val runner = FakeRunner(ShellResult(0, dump, ""))
        val result = executor(runner).execute(
            order(Executor.OP_LOGCAT, "package" to "com.marodriguezd.aura"),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(
            listOf("logcat", "-d", "-b", "crash", "-v", "threadtime"),
            runner.commands.single(),
        )
        assertTrue(result.output.contains("SIGABRT"))
        assertTrue(result.output.contains("sin nombre de paquete en este frame"))
        assertFalse(result.output.contains("com.otra.app"))
    }

    @Test
    fun `logcat with minutes passes a since timestamp to logcat`() {
        val runner = FakeRunner(ShellResult(0, "", ""))
        val result = executor(runner).execute(
            order(
                Executor.OP_LOGCAT,
                "package" to "com.marodriguezd.aura",
                "minutes" to "30",
            ),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertTrue(result.detail.contains("sin líneas"))
        val argv = runner.commands.single()
        assertEquals("logcat", argv[0])
        assertEquals("-t", argv[argv.size - 2])
    }

    @Test
    fun `logcat main resolves the package pids before dumping`() {
        val table = "  PID NAME\n 2000 com.marodriguezd.aura\n 3000 com.otra.app\n"
        val dump = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=4123",
            "12-27 01:00:01.000  3000  3050 I OtraApp: ruido ajeno",
        ).joinToString("\n")
        val runner = QueueRunner(ShellResult(0, table, ""), ShellResult(0, dump, ""))
        val result = executor(runner).execute(
            order(
                Executor.OP_LOGCAT,
                "package" to "com.marodriguezd.aura",
                "buffer" to "main",
            ),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(listOf("ps", "-A", "-o", "PID,NAME"), runner.commands[0])
        assertEquals(
            listOf("logcat", "-d", "-b", "main", "-v", "threadtime"),
            runner.commands[1],
        )
        assertTrue(result.output.contains("initMs=4123"))
        assertFalse(result.output.contains("ruido ajeno"))
    }

    @Test
    fun `logcat main with a failed ps read degrades and still dumps`() {
        // Invariant at the wiring level (critic finding F4): the
        // process-table read failing must not fail the operation;
        // the dump still runs, filtered by the degraded rule.
        val dump = listOf(
            "12-27 01:00:00.000  2000  2050 I LiteRtLlmBridge: initMs=4123",
            "12-27 01:00:01.000  2000  2000 E AndroidRuntime: Process: com.marodriguezd.aura, PID: 2000",
        ).joinToString("\n")
        val runner = QueueRunner(ShellResult(1, "", "boom"), ShellResult(0, dump, ""))
        val result = executor(runner).execute(
            order(
                Executor.OP_LOGCAT,
                "package" to "com.marodriguezd.aura",
                "buffer" to "main",
            ),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(2, runner.commands.size)
        assertTrue(result.output.contains("Process: com.marodriguezd.aura"))
        assertFalse(result.output.contains("initMs=4123"))
    }

    @Test
    fun `tombstone returns the found tombstone and passes the package as an argument`() {
        val stone = "== /data/tombstones/tombstone_03 ==\n" +
            "Cmdline: com.marodriguezd.aura\npid: 2000, tid: 2000, name: com.marodriguezd.aura\n"
        val runner = FakeRunner(ShellResult(0, stone, ""))
        val result = executor(runner).execute(
            order(Executor.OP_TOMBSTONE, "package" to "com.marodriguezd.aura"),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertTrue(result.output.contains("Cmdline: com.marodriguezd.aura"))
        val argv = runner.commands.single()
        assertEquals("sh", argv[0])
        assertEquals("-c", argv[1])
        assertEquals("com.marodriguezd.aura", argv.last())
    }

    @Test
    fun `meminfo runs dumpsys with the package as an argument`() {
        val info = "Applications Memory Usage (in Kilobytes):\n" +
            "  TOTAL PSS:    12345\n"
        val runner = FakeRunner(ShellResult(0, info, ""))
        val result = executor(runner).execute(
            order(Executor.OP_MEMINFO, "package" to "com.marodriguezd.auratranscribe"),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertTrue(result.output.contains("TOTAL PSS"))
        assertEquals(
            listOf("dumpsys", "meminfo", "com.marodriguezd.auratranscribe"),
            runner.commands.single(),
        )
    }

    @Test
    fun `meminfo refuses packages outside the fleet`() {
        val result = executor(FakeRunner(ShellResult(0, "", ""))).execute(
            order(Executor.OP_MEMINFO, "package" to "com.whatsapp"),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("solo paquetes de la flota"))
    }

    @Test
    fun `fetch_batch refuses paths outside the rails without running anything`() {
        val runner = FakeRunner(ShellResult(0, "", ""))
        val result = executor(runner).execute(
            order(
                Executor.OP_FETCH_BATCH,
                "paths" to """["/data/data/com.marodriguezd.enlace/files/x"]""",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `fetch_batch preflights each file and registers the batch`() {
        val runner = QueueRunner(
            ShellResult(0, "/storage/emulated/0/a.srt\n120 regular file", ""),
            ShellResult(1, "", "stat: no existe"),
            ShellResult(0, "/storage/emulated/0/dir\n4096 directory", ""),
        )
        val exec = executor(runner)
        val result = exec.execute(
            order(
                Executor.OP_FETCH_BATCH,
                "paths" to """["/storage/emulated/0/a.srt","/sdcard/b.srt","/storage/emulated/0/dir"]""",
            ),
            "AgentVM",
        )
        assertTrue(result.ok)
        val out = org.json.JSONObject(result.output)
        val files = out.getJSONArray("files")
        assertEquals(3, files.length())
        assertTrue(files.getJSONObject(0).getBoolean("ok"))
        assertEquals(120L, files.getJSONObject(0).getLong("size"))
        assertFalse(files.getJSONObject(1).getBoolean("ok"))
        assertFalse(files.getJSONObject(2).getBoolean("ok"))
        // La ruta viaja como $1 del script de preflight, nunca interpolada.
        assertEquals("/storage/emulated/0/b.srt", runner.commands[1].last())
        assertTrue(runner.commands[1][2].contains("realpath"))
        val batch = exec.fetches.get(out.getString("batchId"))
        assertTrue(batch != null)
        assertEquals(3, batch!!.files.size)
    }

    @Test
    fun `fetch_batch refuses when the total breaks the cap`() {
        val big = ShellResult(0, "/storage/emulated/0/a.bin\n1900000000 regular file", "")
        val runner = QueueRunner(big, big)
        val result = executor(runner).execute(
            order(
                Executor.OP_FETCH_BATCH,
                "paths" to """["/storage/emulated/0/a.bin","/storage/emulated/0/b.bin"]""",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("supera el tope"))
    }

    @Test
    fun `tombstone distinguishes no tombstone from no access`() {
        val none = executor(FakeRunner(ShellResult(0, "SIN_TOMBSTONE", ""))).execute(
            order(Executor.OP_TOMBSTONE, "package" to "com.marodriguezd.aura"),
            "AgentVM",
        )
        assertTrue(none.ok)
        assertTrue(none.detail.contains("sin tombstone"))
        val denied = executor(FakeRunner(ShellResult(0, "SIN_ACCESO", ""))).execute(
            order(Executor.OP_TOMBSTONE, "package" to "com.marodriguezd.aura"),
            "AgentVM",
        )
        assertFalse(denied.ok)
        assertTrue(denied.detail.contains("sin acceso"))
    }

    @Test
    fun `tap input injects through the shell route`() {
        val runner = FakeRunner()
        val result = executor(runner, screenSize = 1080 to 2400).execute(
            order(Executor.OP_TAP_INPUT, "x" to "540", "y" to "1200"),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(listOf("input", "tap", "540", "1200"), runner.commands.single())
    }

    @Test
    fun `tap input rejects coordinates outside the real screen`() {
        val runner = FakeRunner()
        val exec = executor(runner, screenSize = 1080 to 2400)
        val edge = exec.execute(
            order(Executor.OP_TAP_INPUT, "x" to "1080", "y" to "100"),
            "AgentVM",
        )
        assertFalse(edge.ok)
        assertTrue(edge.detail.contains("fuera de pantalla"))
        val tall = exec.execute(
            order(Executor.OP_TAP_INPUT, "x" to "100", "y" to "2400"),
            "AgentVM",
        )
        assertFalse(tall.ok)
        assertTrue(runner.commands.isEmpty())
        assertTrue(
            exec.validate(order(Executor.OP_TAP_INPUT, "x" to "1080", "y" to "0")) != null,
        )
    }

    @Test
    fun `tap input without a known screen size keeps the catalog cap`() {
        val runner = FakeRunner()
        val exec = executor(runner)
        val ok = exec.execute(
            order(Executor.OP_TAP_INPUT, "x" to "20000", "y" to "20000"),
            "AgentVM",
        )
        assertTrue(ok.ok)
        val over = exec.execute(
            order(Executor.OP_TAP_INPUT, "x" to "20001", "y" to "0"),
            "AgentVM",
        )
        assertFalse(over.ok)
    }

    @Test
    fun `swipe input injects with its duration and validates the range`() {
        val runner = FakeRunner()
        val exec = executor(runner, screenSize = 1080 to 2400)
        val result = exec.execute(
            order(
                Executor.OP_SWIPE_INPUT,
                "x1" to "100", "y1" to "2000", "x2" to "100", "y2" to "500",
                "durationMs" to "450",
            ),
            "AgentVM",
        )
        assertTrue(result.ok)
        assertEquals(
            listOf("input", "swipe", "100", "2000", "100", "500", "450"),
            runner.commands.single(),
        )
        val badDuration = exec.execute(
            order(
                Executor.OP_SWIPE_INPUT,
                "x1" to "0", "y1" to "0", "x2" to "10", "y2" to "10",
                "durationMs" to "10",
            ),
            "AgentVM",
        )
        assertFalse(badDuration.ok)
        assertTrue(badDuration.detail.contains("durationMs"))
    }

    @Test
    fun `input sequence runs its steps in order and skips the capture when told`() {
        val runner = FakeRunner()
        val exec = executor(runner, screenSize = 1080 to 2400)
        val result = exec.execute(
            order(
                Executor.OP_INPUT_SEQUENCE,
                "steps" to """[
                    {"do":"tap_input","x":540,"y":1200},
                    {"do":"wait","ms":0},
                    {"do":"swipe_input","x1":540,"y1":1800,"x2":540,"y2":600,"durationMs":250}
                ]""",
                "capture" to "false",
            ),
            "AgentVM",
        )
        assertTrue(result.detail, result.ok)
        assertTrue(result.detail.contains("3 pasos"))
        assertEquals(
            listOf(
                listOf("input", "tap", "540", "1200"),
                listOf("input", "swipe", "540", "1800", "540", "600", "250"),
            ),
            runner.commands,
        )
    }

    @Test
    fun `input sequence stops at the first failing step`() {
        val runner = FailAfterRunner(failOnCall = 2)
        val exec = executor(runner, screenSize = 1080 to 2400)
        val result = exec.execute(
            order(
                Executor.OP_INPUT_SEQUENCE,
                "steps" to """[
                    {"do":"tap_input","x":100,"y":100},
                    {"do":"tap_input","x":200,"y":200},
                    {"do":"tap_input","x":300,"y":300}
                ]""",
            ),
            "AgentVM",
        )
        assertFalse(result.ok)
        assertTrue(result.detail.contains("paso 2 de 3"))
        assertTrue(result.detail.contains("Completados: 1"))
        // El tercer toque nunca se intentó.
        assertEquals(2, runner.commands.size)
    }

    @Test
    fun `input sequence validates steps against the real screen before running`() {
        val runner = FakeRunner()
        val exec = executor(runner, screenSize = 1080 to 2400)
        val offScreen = order(
            Executor.OP_INPUT_SEQUENCE,
            "steps" to """[{"do":"tap_input","x":1080,"y":100}]""",
        )
        assertTrue(exec.validate(offScreen) != null)
        val result = exec.execute(offScreen, "AgentVM")
        assertFalse(result.ok)
        assertTrue(runner.commands.isEmpty())
        val badCapture = order(
            Executor.OP_INPUT_SEQUENCE,
            "steps" to """[{"do":"wait","ms":0}]""",
            "capture" to "quiza",
        )
        assertTrue(exec.validate(badCapture) != null)
    }

    @Test
    fun `input sequence without an available capture still succeeds`() {
        val runner = FakeRunner()
        val result = executor(runner).execute(
            order(
                Executor.OP_INPUT_SEQUENCE,
                "steps" to """[{"do":"tap_input","x":100,"y":100}]""",
            ),
            "AgentVM",
        )
        assertTrue(result.detail, result.ok)
        assertTrue(result.detail.contains("sin captura final"))
    }

    @Test
    fun `order frames parse and malformed ones do not`() {
        val parsed = Order.parse(
            JSONObject("""{"type":"order","id":"x1","op":"ping","args":{}}"""),
        )
        assertEquals("ping", parsed?.op)
        assertEquals(null, Order.parse(JSONObject("""{"type":"order","op":"ping"}""")))
        assertEquals(null, Order.parse(JSONObject("""{"type":"presence"}""")))
    }
}
