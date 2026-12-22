package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.DownloadStore
import com.marodriguezd.enlace.executor.Executor
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.Order
import com.marodriguezd.enlace.executor.ScreenGateway
import com.marodriguezd.enlace.executor.ScreenNode
import com.marodriguezd.enlace.executor.ScreenTreeFormat
import com.marodriguezd.enlace.executor.ShellResult
import com.marodriguezd.enlace.executor.ShellRunner
import com.marodriguezd.enlace.executor.TypeOutcome
import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeScreen(
        var ready: Boolean = true,
        var typeOutcome: TypeOutcome = TypeOutcome.Done,
    ) : ScreenGateway {
        val taps = mutableListOf<Pair<Int, Int>>()
        var lastTyped: String? = null
        override fun isReady(): Boolean = ready
        override fun tree(): ScreenNode = ScreenNode(
            className = "android.widget.FrameLayout",
            text = null, contentDesc = null, viewId = null,
            bounds = "[0,0][1080,2400]",
            clickable = false, editable = false, password = false,
            children = listOf(
                ScreenNode(
                    className = "android.widget.EditText",
                    text = "secreto123", contentDesc = null, viewId = "com.x:id/pass",
                    bounds = "[0,100][1080,200]",
                    clickable = true, editable = true, password = true,
                ),
                ScreenNode(
                    className = "android.widget.Button",
                    text = "Entrar", contentDesc = null, viewId = "com.x:id/go",
                    bounds = "[0,300][1080,400]",
                    clickable = true, editable = false, password = false,
                ),
            ),
        )
        override fun tap(x: Int, y: Int): Boolean {
            taps += x to y
            return true
        }
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = true
        override fun typeText(text: String): TypeOutcome {
            lastTyped = text
            return typeOutcome
        }
        override fun pressKey(key: String): Boolean = true
        override fun screenshotJpeg(): ByteArray = byteArrayOf(9, 8, 7, 6, 5)
    }

    private fun executor(screen: FakeScreen): Executor = Executor(
        runner = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long) = ShellResult(0, "", "")
        },
        history = OperationHistory(File(tmp.root, "history.jsonl")),
        shizukuReady = { true },
        launchComponentResolver = { null },
        installAllowedDirs = { emptyList() },
        screenGateway = screen,
    )

    private fun order(op: String, vararg args: Pair<String, String>) =
        Order(id = "o1", op = op, args = mapOf(*args))

    @Test
    fun `screen ops are refused when accessibility is off`() {
        val result = executor(FakeScreen(ready = false))
            .execute(order(Executor.OP_SCREEN_TREE), "AgentVM")
        assertFalse(result.ok)
        assertTrue(result.detail.contains("accesibilidad"))
    }

    @Test
    fun `the tree never leaks a password field's content`() {
        val result = executor(FakeScreen()).execute(order(Executor.OP_SCREEN_TREE), "AgentVM")
        assertTrue(result.ok)
        assertTrue(result.output.contains("•••"))
        assertFalse(result.output.contains("secreto123"))
        assertTrue(result.output.contains("Entrar"))
        assertTrue(result.output.contains("[password]") || result.output.contains("password"))
    }

    @Test
    fun `tap validates coordinates`() {
        val screen = FakeScreen()
        val exec = executor(screen)
        assertTrue(exec.execute(order(Executor.OP_TAP, "x" to "100", "y" to "200"), "AgentVM").ok)
        assertEquals(listOf(100 to 200), screen.taps)
        assertFalse(exec.execute(order(Executor.OP_TAP, "x" to "-5", "y" to "200"), "AgentVM").ok)
        assertFalse(exec.execute(order(Executor.OP_TAP, "x" to "abc", "y" to "200"), "AgentVM").ok)
    }

    @Test
    fun `type_text into a password field hits the rail`() {
        val screen = FakeScreen(typeOutcome = TypeOutcome.PasswordField)
        val result = executor(screen)
            .execute(order(Executor.OP_TYPE_TEXT, "text" to "1234"), "AgentVM")
        assertFalse(result.ok)
        assertTrue(result.detail.contains("contraseña"))
    }

    @Test
    fun `type_text works on a normal field and press_key is a closed set`() {
        val screen = FakeScreen()
        val exec = executor(screen)
        assertTrue(exec.execute(order(Executor.OP_TYPE_TEXT, "text" to "hola"), "AgentVM").ok)
        assertEquals("hola", screen.lastTyped)
        assertTrue(exec.execute(order(Executor.OP_PRESS_KEY, "key" to "back"), "AgentVM").ok)
        assertFalse(exec.execute(order(Executor.OP_PRESS_KEY, "key" to "power"), "AgentVM").ok)
    }

    @Test
    fun `screenshot registers a download that reassembles byte for byte`() {
        val exec = executor(FakeScreen())
        val result = exec.execute(order(Executor.OP_SCREENSHOT), "AgentVM")
        assertTrue(result.ok)
        val meta = JSONObject(result.output)
        val store = exec.downloads
        val id = meta.getString("downloadId")
        assertEquals(5, meta.getInt("sizeBytes"))
        val chunks = (0 until meta.getInt("chunkCount")).map { seq ->
            Base64.getDecoder().decode(store.chunkBase64(id, seq))
        }
        val joined = chunks.fold(ByteArray(0)) { acc, c -> acc + c }
        assertTrue(joined.contentEquals(byteArrayOf(9, 8, 7, 6, 5)))
        assertEquals(meta.getString("sha256"), store.meta(id)?.sha256)
    }

    @Test
    fun `tree format caps the node count`() {
        fun bigTree(depth: Int): ScreenNode = ScreenNode(
            className = "android.view.View",
            text = "n$depth", contentDesc = null, viewId = null,
            bounds = "[0,0][1,1]",
            clickable = false, editable = false, password = false,
            children = if (depth > 0) listOf(bigTree(depth - 1), bigTree(depth - 1)) else emptyList(),
        )
        val formatted = ScreenTreeFormat.format(bigTree(12))
        assertTrue(formatted.contains("recortado"))
    }
}
