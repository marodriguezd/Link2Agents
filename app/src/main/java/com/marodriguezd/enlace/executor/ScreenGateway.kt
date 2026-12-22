package com.marodriguezd.enlace.executor

/**
 * A platform-neutral snapshot of one accessibility node, built by the
 * Android-side mapper from AccessibilityNodeInfo. The formatter and
 * the rails work on this model so they are unit-testable on the JVM.
 */
data class ScreenNode(
    val className: String,
    val text: String?,
    val contentDesc: String?,
    val viewId: String?,
    val bounds: String,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val children: List<ScreenNode> = emptyList(),
)

/** Renders a [ScreenNode] tree as compact indented text for the channel. */
object ScreenTreeFormat {

    const val MAX_NODES = 400
    const val MAX_TEXT_CHARS = 80

    fun format(root: ScreenNode): String {
        val lines = mutableListOf<String>()
        var budget = MAX_NODES
        fun walk(node: ScreenNode, depth: Int) {
            if (budget <= 0) return
            budget--
            lines += renderLine(node, depth)
            node.children.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        if (budget <= 0) lines += "… (árbol recortado a $MAX_NODES nodos)"
        return lines.joinToString("\n")
    }

    private fun renderLine(node: ScreenNode, depth: Int): String {
        val sb = StringBuilder()
        sb.append("  ".repeat(depth)).append("- ")
        sb.append(node.className.substringAfterLast('.'))
        node.viewId?.let { sb.append(" id=").append(it.substringAfterLast('/')) }
        // Text rail (Buddy's, mechanized): a password field's content
        // NEVER leaves the phone, not even in the screen tree.
        val shownText = if (node.password) "•••" else node.text?.take(MAX_TEXT_CHARS)
        shownText?.let { sb.append(" \"").append(it.replace("\n", " ")).append('"') }
        node.contentDesc?.take(MAX_TEXT_CHARS)?.let {
            sb.append(" desc=\"").append(it.replace("\n", " ")).append('"')
        }
        sb.append(' ').append(node.bounds)
        val flags = mutableListOf<String>()
        if (node.clickable) flags += "clickable"
        if (node.editable) flags += "editable"
        if (node.password) flags += "password"
        if (flags.isNotEmpty()) sb.append(" [").append(flags.joinToString(",")).append(']')
        return sb.toString()
    }
}

/** Outcome of a type_text attempt; the password refusal is its own case. */
sealed interface TypeOutcome {
    data object Done : TypeOutcome
    data object NoFocus : TypeOutcome
    data object PasswordField : TypeOutcome
}

/**
 * The screen as the executor sees it. The production implementation
 * drives the accessibility service; tests use a fake. All methods are
 * blocking (they run on the service's order thread) and time-boxed.
 */
interface ScreenGateway {
    fun isReady(): Boolean
    fun tree(): ScreenNode?
    fun tap(x: Int, y: Int): Boolean
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean
    fun typeText(text: String): TypeOutcome
    fun pressKey(key: String): Boolean

    /** A JPEG screenshot of the default display, or null if unavailable. */
    fun screenshotJpeg(): ByteArray?

    companion object {
        val KEYS = setOf("back", "home", "recents")
    }
}

/** Placeholder gateway for when no accessibility service exists (tests, degraded mode). */
object UnavailableScreenGateway : ScreenGateway {
    override fun isReady(): Boolean = false
    override fun tree(): ScreenNode? = null
    override fun tap(x: Int, y: Int): Boolean = false
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
    override fun typeText(text: String): TypeOutcome = TypeOutcome.NoFocus
    override fun pressKey(key: String): Boolean = false
    override fun screenshotJpeg(): ByteArray? = null
}
