package com.marodriguezd.enlace.executor

/** Result of one shell execution with shell identity. */
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Runs one argv with shell identity. The production implementation
 * goes through Shizuku; tests use a fake. Commands are always argv
 * lists built by [Commands] from validated parameters — never free
 * text from the channel.
 */
interface ShellRunner {
    fun run(argv: List<String>, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}

/**
 * Command templates of the closed operation list. Every function here
 * receives already-validated parameters (see [Executor]) and returns
 * the exact argv to run; the catalog entries of the `shell` operation
 * are constants of this object, never client input.
 */
object Commands {

    fun launchApp(component: String): List<String> =
        listOf("am", "start", "-n", component)

    fun grantPermission(packageName: String, permission: String): List<String> =
        listOf("pm", "grant", packageName, permission)

    fun revokePermission(packageName: String, permission: String): List<String> =
        listOf("pm", "revoke", packageName, permission)

    fun uninstall(packageName: String): List<String> =
        listOf("pm", "uninstall", packageName)

    fun installFromPath(path: String): List<String> =
        listOf("pm", "install", "-r", path)

    /** Process ids of a package (bridge resolver: whose listeners to look for). */
    fun processIds(packageName: String): List<String> =
        listOf("pidof", packageName)

    /** Listening sockets with their processes (bridge resolver). */
    fun listeningSockets(): List<String> =
        listOf("ss", "-ltnp")

    /**
     * The process's own log (bridge resolver fallback): the Dart VM
     * announces its service URI there at startup, and `--pid` ties
     * the announcement to exactly this process.
     */
    fun vmServiceLog(pid: Int): List<String> =
        listOf("logcat", "-d", "--pid", pid.toString())

    /** The named shell catalog: name → argv. No free-form shell in v1. */
    val SHELL_CATALOG: Map<String, List<String>> = mapOf(
        "device_info" to listOf(
            "sh", "-c",
            "getprop ro.product.manufacturer; getprop ro.product.model; " +
                "getprop ro.build.version.release; getprop ro.build.id",
        ),
        "fleet_packages" to listOf("pm", "list", "packages", "com.marodriguezd"),
        "battery" to listOf("dumpsys", "battery"),
        "storage" to listOf("df", "/data"),
    )
}
