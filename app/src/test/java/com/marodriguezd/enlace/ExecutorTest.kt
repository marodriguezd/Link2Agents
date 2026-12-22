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

    private fun executor(
        runner: FakeRunner,
        shizuku: Boolean = true,
        historyFile: File = File(tmp.root, "history.jsonl"),
        apkStager: (String) -> String? = { null },
    ): Executor = Executor(
        runner = runner,
        history = OperationHistory(historyFile),
        shizukuReady = { shizuku },
        launchComponentResolver = { pkg -> "$pkg/.MainActivity" },
        installAllowedDirs = { listOf("/cache/enlace", "/data/local/tmp/enlace") },
        apkStager = apkStager,
    )

    @Test
    fun `install from the private inbox is staged to data local tmp first`() {
        val runner = FakeRunner()
        val exec = executor(runner, apkStager = { "/data/local/tmp/enlace/aura.apk" })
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
        val exec = executor(runner, apkStager = { error("no debe llamarse") })
        val result = exec.execute(
            order(Executor.OP_INSTALL_FROM_PATH, "path" to "/data/local/tmp/enlace/aura.apk"),
            "AgentVM",
        )
        assertTrue(result.ok)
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
    fun `order frames parse and malformed ones do not`() {
        val parsed = Order.parse(
            JSONObject("""{"type":"order","id":"x1","op":"ping","args":{}}"""),
        )
        assertEquals("ping", parsed?.op)
        assertEquals(null, Order.parse(JSONObject("""{"type":"order","op":"ping"}""")))
        assertEquals(null, Order.parse(JSONObject("""{"type":"presence"}""")))
    }
}
