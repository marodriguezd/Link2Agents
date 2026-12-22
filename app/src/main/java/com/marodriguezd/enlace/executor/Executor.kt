package com.marodriguezd.enlace.executor

/**
 * The F2 executor: validates every order against the closed operation
 * list and its rails (docs/PROTOCOL.md), runs it through the
 * [ShellRunner] with shell identity, and records **every** attempt —
 * executed or rejected — in the visible [OperationHistory].
 *
 * Pure logic apart from the injected runner/resolver: fully
 * unit-testable with fakes.
 */
class Executor(
    private val runner: ShellRunner,
    private val history: OperationHistory,
    private val shizukuReady: () -> Boolean,
    private val launchComponentResolver: (String) -> String?,
    private val installAllowedDirs: () -> List<String>,
) {

    fun execute(order: Order, counterpart: String): OrderResult {
        val result = runCatching { dispatch(order) }
            .getOrElse { OrderResult(order.id, false, "error interno: ${it.message}") }
        history.record(
            OperationHistory.Entry(
                timestampMs = System.currentTimeMillis(),
                counterpart = counterpart,
                op = order.op,
                summary = summarize(order),
                ok = result.ok,
                detail = result.detail,
            ),
        )
        return result
    }

    private fun dispatch(order: Order): OrderResult {
        // ping is the executor's proof of life and needs no privilege.
        if (order.op == OP_PING) {
            return OrderResult(order.id, true, "pong (shizuku: ${if (shizukuReady()) "listo" else "no concedido"})")
        }
        if (order.op !in KNOWN_OPS) {
            return OrderResult(order.id, false, "operación fuera de la lista cerrada: ${order.op}")
        }
        if (!shizukuReady()) {
            return OrderResult(order.id, false, "Shizuku no está vivo o no concedido")
        }
        return when (order.op) {
            OP_LAUNCH_APP -> launchApp(order)
            OP_GRANT_PERMISSION -> permission(order, grant = true)
            OP_REVOKE_PERMISSION -> permission(order, grant = false)
            OP_UNINSTALL -> uninstall(order)
            OP_INSTALL_FROM_PATH -> installFromPath(order)
            OP_SHELL -> shell(order)
            else -> OrderResult(order.id, false, "operación no implementada: ${order.op}")
        }
    }

    private fun launchApp(order: Order): OrderResult {
        val pkg = order.args["package"]?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return OrderResult(order.id, false, "nombre de paquete no válido: $pkg")
        }
        val component = launchComponentResolver(pkg)
            ?: return OrderResult(order.id, false, "sin actividad lanzable para $pkg")
        return runCommand(order, Commands.launchApp(component), "lanzada $pkg")
    }

    private fun permission(order: Order, grant: Boolean): OrderResult {
        val pkg = order.args["package"]?.trim().orEmpty()
        val permission = order.args["permission"]?.trim().orEmpty()
        if (!isFleetPackage(pkg)) {
            return OrderResult(order.id, false, "permisos: solo paquetes de la flota ($pkg)")
        }
        if (!PERMISSION_REGEX.matches(permission)) {
            return OrderResult(order.id, false, "permiso no válido: $permission")
        }
        val argv = if (grant) {
            Commands.grantPermission(pkg, permission)
        } else {
            Commands.revokePermission(pkg, permission)
        }
        return runCommand(
            order,
            argv,
            if (grant) "permiso concedido a $pkg" else "permiso revocado a $pkg",
        )
    }

    private fun uninstall(order: Order): OrderResult {
        val pkg = order.args["package"]?.trim().orEmpty()
        if (pkg == OWN_PACKAGE) {
            return OrderResult(order.id, false, "Enlace no se desinstala a sí mismo por el canal")
        }
        if (!isFleetPackage(pkg)) {
            return OrderResult(order.id, false, "desinstalar: solo paquetes de la flota ($pkg)")
        }
        return runCommand(order, Commands.uninstall(pkg), "desinstalada $pkg")
    }

    private fun installFromPath(order: Order): OrderResult {
        val path = order.args["path"]?.trim().orEmpty()
        val allowed = installAllowedDirs()
        val underAllowedDir = allowed.any { dir ->
            path.startsWith(dir.trimEnd('/') + "/")
        }
        if (!underAllowedDir || !path.endsWith(".apk") || path.split('/').contains("..")) {
            return OrderResult(
                order.id,
                false,
                "ruta no permitida para instalar: $path (permitido: ${allowed.joinToString()})",
            )
        }
        return runCommand(order, Commands.installFromPath(path), "instalado $path")
    }

    private fun shell(order: Order): OrderResult {
        val name = order.args["command"]?.trim().orEmpty()
        val argv = Commands.SHELL_CATALOG[name]
            ?: return OrderResult(
                order.id,
                false,
                "comando shell fuera del catálogo: $name (hay: ${Commands.SHELL_CATALOG.keys.joinToString()})",
            )
        return runCommand(order, argv, "shell $name")
    }

    private fun runCommand(order: Order, argv: List<String>, okDetail: String): OrderResult {
        val result = runner.run(argv)
        val output = (result.stdout + result.stderr).trim().take(MAX_OUTPUT_CHARS)
        return when {
            result.timedOut -> OrderResult(order.id, false, "tiempo agotado ejecutando ${argv.firstOrNull()}", output)
            result.ok -> OrderResult(order.id, true, okDetail, output)
            else -> OrderResult(order.id, false, "falló (código ${result.exitCode}): ${argv.joinToString(" ")}", output)
        }
    }

    private fun summarize(order: Order): String =
        order.args.entries.joinToString(" ") { (k, v) -> "$k=$v" }.take(160)

    companion object {
        const val OWN_PACKAGE = "com.marodriguezd.enlace"
        const val FLEET_PREFIX = "com.marodriguezd."
        const val MAX_OUTPUT_CHARS = 2_000

        const val OP_PING = "ping"
        const val OP_LAUNCH_APP = "launch_app"
        const val OP_GRANT_PERMISSION = "grant_permission"
        const val OP_REVOKE_PERMISSION = "revoke_permission"
        const val OP_UNINSTALL = "uninstall"
        const val OP_INSTALL_FROM_PATH = "install_from_path"
        const val OP_SHELL = "shell"

        val KNOWN_OPS = setOf(
            OP_LAUNCH_APP, OP_GRANT_PERMISSION, OP_REVOKE_PERMISSION,
            OP_UNINSTALL, OP_INSTALL_FROM_PATH, OP_SHELL,
        )

        private val PACKAGE_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")
        private val PERMISSION_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun isValidPackageName(name: String): Boolean =
            name.length <= 128 && PACKAGE_REGEX.matches(name)

        fun isFleetPackage(name: String): Boolean =
            isValidPackageName(name) && name.startsWith(FLEET_PREFIX)
    }
}
