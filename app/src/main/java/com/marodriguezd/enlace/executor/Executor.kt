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
    private val screenGateway: ScreenGateway = UnavailableScreenGateway,
    /**
     * Stages a file from an allowed private path into the shell's
     * staging area (/data/local/tmp/enlace) and returns the staged
     * path; null when staging is unavailable or fails. Injected: the
     * real one rides the Shizuku user service (device finding,
     * 22 dic 2026: `pm install` cannot read app-private storage).
     * Installs stage APKs through it; push_batch stages any file.
     */
    private val fileStager: (String) -> String? = { null },
    val downloads: DownloadStore = DownloadStore(),
    val fetches: FetchStore = FetchStore(),
    /**
     * The accessibility service's three-state status, for a rejection
     * detail that says precisely what is wrong (23 Dec 2026: after a
     * crash the system keeps the Settings switch on but does not
     * rebind the service — «sin activar» sent the owner to a switch
     * that already showed on). Defaults to deriving it from the
     * gateway alone; the service injects the full evaluation.
     */
    private val screenState: () -> com.marodriguezd.enlace.accessibility.AccessibilityStatus.State =
        {
            if (screenGateway.isReady()) {
                com.marodriguezd.enlace.accessibility.AccessibilityStatus.State.CONNECTED
            } else {
                com.marodriguezd.enlace.accessibility.AccessibilityStatus.State.NOT_ENABLED
            }
        },
    /**
     * The device's real screen size (width to height), for the
     * input-injection operations' range rail: their coordinates
     * are validated against the real screen, not just the
     * catalog's outer cap. Null when unknown (unit tests, or a
     * device that cannot report it): the outer cap still applies.
     */
    private val screenSize: () -> Pair<Int, Int>? = { null },
) {

    fun execute(
        order: Order,
        counterpart: String,
        cmd: String = "",
        batch: String = "",
    ): OrderResult {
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
                cmd = cmd,
                batch = batch,
            ),
        )
        return result
    }

    /**
     * Static validation of an order (piel TS design, P2): the
     * closed-list and argument rails only — the same checks
     * [execute] applies before running, shared with it so they
     * cannot drift. Device-state gates (Shizuku granted,
     * accessibility on, a password field's focus) are NOT checked
     * here: they resolve at execution time and are recorded per
     * command. Returns the rejection detail, or null when the order
     * is acceptable. Batches are validated whole through this: one
     * bad operation rejects the entire set before anything runs.
     */
    fun validate(order: Order): String? {
        if (order.op == OP_PING) return null
        if (order.op in SCREEN_OPS) {
            return when (order.op) {
                OP_TAP -> if (coordinate(order, "x") == null || coordinate(order, "y") == null) {
                    "coordenada no válida"
                } else {
                    null
                }
                OP_SWIPE -> {
                    val coordsOk = listOf("x1", "y1", "x2", "y2")
                        .all { coordinate(order, it) != null }
                    val duration = order.args["durationMs"]?.toLongOrNull() ?: 300L
                    when {
                        !coordsOk -> "coordenada no válida"
                        duration !in 50..5_000 -> "durationMs fuera de rango (50–5000): $duration"
                        else -> null
                    }
                }
                OP_TYPE_TEXT -> {
                    val text = order.args["text"].orEmpty()
                    if (text.isBlank() || text.length > MAX_TYPE_CHARS) {
                        "texto vacío o demasiado largo (máx $MAX_TYPE_CHARS)"
                    } else {
                        null
                    }
                }
                OP_PRESS_KEY -> {
                    val key = order.args["key"]?.trim().orEmpty()
                    if (key !in ScreenGateway.KEYS) {
                        "tecla fuera de la lista: $key"
                    } else {
                        null
                    }
                }
                else -> null
            }
        }
        if (order.op !in KNOWN_OPS) {
            return "operación fuera de la lista cerrada: ${order.op}"
        }
        return when (order.op) {
            OP_LAUNCH_APP -> checkLaunch(order)
            OP_GRANT_PERMISSION, OP_REVOKE_PERMISSION -> checkPermission(order)
            OP_UNINSTALL -> checkUninstall(order)
            OP_FORCE_STOP -> checkForceStop(order)
            OP_INSTALL_FROM_PATH -> checkInstall(order)
            OP_SHELL -> checkShell(order)
            OP_LOGCAT -> checkLogcat(order)
            OP_TOMBSTONE -> checkTombstone(order)
            OP_MEMINFO -> checkMeminfo(order)
            OP_FETCH_BATCH -> checkFetchBatch(order)
            OP_PUSH_BATCH -> checkPushBatch(order)
            OP_TAP_INPUT -> checkInputTap(order)
            OP_SWIPE_INPUT -> checkInputSwipe(order)
            OP_INPUT_SEQUENCE -> checkInputSequence(order)
            else -> "operación no implementada: ${order.op}"
        }
    }

    private fun checkLaunch(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        return if (!isValidPackageName(pkg)) "nombre de paquete no válido: $pkg" else null
    }

    private fun checkPermission(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        val permission = order.args["permission"]?.trim().orEmpty()
        if (!isFleetPackage(pkg)) return "permisos: solo paquetes de la flota ($pkg)"
        if (!PERMISSION_REGEX.matches(permission)) return "permiso no válido: $permission"
        return null
    }

    private fun checkUninstall(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        if (pkg == OWN_PACKAGE) return "Link2Agents no se desinstala a sí mismo por el canal"
        if (!isFleetPackage(pkg)) return "desinstalar: solo paquetes de la flota ($pkg)"
        return null
    }

    private fun checkForceStop(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        if (pkg == OWN_PACKAGE) return "Link2Agents no se detiene a sí mismo por el canal"
        if (!isFleetPackage(pkg)) return "force_stop: solo paquetes de la flota ($pkg)"
        return null
    }

    private fun checkInstall(order: Order): String? {
        val path = order.args["path"]?.trim().orEmpty()
        val allowed = installAllowedDirs()
        val underAllowedDir = allowed.any { dir ->
            path.startsWith(dir.trimEnd('/') + "/")
        }
        return if (!underAllowedDir || !path.endsWith(".apk") || path.split('/').contains("..")) {
            "ruta no permitida para instalar: $path (permitido: ${allowed.joinToString()})"
        } else {
            null
        }
    }

    private fun checkShell(order: Order): String? {
        val name = order.args["command"]?.trim().orEmpty()
        return if (name !in Commands.SHELL_CATALOG) {
            "comando shell fuera del catálogo: $name (hay: ${Commands.SHELL_CATALOG.keys.joinToString()})"
        } else {
            null
        }
    }

    private fun checkLogcat(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        if (!isFleetPackage(pkg)) return "logcat: solo paquetes de la flota ($pkg)"
        val buffer = logcatBuffer(order)
        if (buffer !in LOGCAT_BUFFERS) {
            return "búfer de logcat fuera de la lista: $buffer (hay: ${LOGCAT_BUFFERS.joinToString()})"
        }
        val lines = order.args["lines"]?.trim().orEmpty()
        if (lines.isNotEmpty() && (lines.toIntOrNull() ?: -1) !in 1..MAX_LOG_LINES) {
            return "lines fuera de rango (1–$MAX_LOG_LINES): $lines"
        }
        val minutes = order.args["minutes"]?.trim().orEmpty()
        if (minutes.isNotEmpty() && (minutes.toIntOrNull() ?: -1) !in 1..MAX_LOG_MINUTES) {
            return "minutes fuera de rango (1–$MAX_LOG_MINUTES): $minutes"
        }
        return null
    }

    private fun checkTombstone(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        return if (!isFleetPackage(pkg)) {
            "tombstone: solo paquetes de la flota ($pkg)"
        } else {
            null
        }
    }

    private fun checkMeminfo(order: Order): String? {
        val pkg = order.args["package"]?.trim().orEmpty()
        return if (!isFleetPackage(pkg)) {
            "meminfo: solo paquetes de la flota ($pkg)"
        } else {
            null
        }
    }

    private fun checkFetchBatch(order: Order): String? {
        return when (val parsed = FetchFiles.parsePaths(order.args["paths"].orEmpty())) {
            is FetchFiles.Parsed.Error -> "fetch_batch: ${parsed.detail}"
            is FetchFiles.Parsed.Ok -> {
                val bad = parsed.paths.firstOrNull { FetchFiles.validatePath(it) == null }
                if (bad != null) {
                    "fetch_batch: ruta fuera de los raíles (almacenamiento compartido " +
                        "o la zona de paso del canal): $bad"
                } else {
                    null
                }
            }
        }
    }

    /**
     * fetch_batch: preflight + registry. Each path is stat'ed with
     * shell identity; the per-file verdicts travel in the result
     * and the batch waits in the FetchStore for the client's
     * fetch_start. A file that fails preflight does not fail the
     * batch — it is marked and skipped in the stream. The op
     * itself fails only on rail violations (check) or when the
     * totals break the caps.
     */
    private fun fetchBatch(order: Order): OrderResult {
        checkFetchBatch(order)?.let { return OrderResult(order.id, false, it) }
        val parsed = FetchFiles.parsePaths(order.args["paths"].orEmpty())
        val paths = (parsed as FetchFiles.Parsed.Ok).paths.map { FetchFiles.validatePath(it)!! }
        val entries = paths.map { path ->
            val result = runner.run(Commands.fetchStat(path))
            val stat = if (result.ok) FetchFiles.parseStat(result.stdout) else null
            when {
                stat == null -> FetchStore.FileEntry(
                    path, FetchFiles.nameOf(path), 0, false,
                    "no se pudo leer (stat falló)",
                )
                FetchFiles.validatePath(stat.resolvedPath) == null -> FetchStore.FileEntry(
                    path, FetchFiles.nameOf(path), stat.size, false,
                    "la ruta resuelta sale de los raíles: ${stat.resolvedPath}",
                )
                !stat.isRegular -> FetchStore.FileEntry(
                    stat.resolvedPath, FetchFiles.nameOf(stat.resolvedPath), stat.size, false,
                    "no es un fichero regular",
                )
                stat.size > FetchFiles.MAX_FILE_BYTES -> FetchStore.FileEntry(
                    stat.resolvedPath, FetchFiles.nameOf(stat.resolvedPath), stat.size, false,
                    "supera el tope por fichero de ${FetchFiles.MAX_FILE_BYTES} bytes",
                )
                else -> FetchStore.FileEntry(
                    stat.resolvedPath, FetchFiles.nameOf(stat.resolvedPath), stat.size, true,
                )
            }
        }
        val total = entries.filter { it.ok }.sumOf { it.size }
        if (total > FetchFiles.MAX_TOTAL_BYTES) {
            return OrderResult(
                order.id, false,
                "fetch_batch: el total ($total bytes) supera el tope de " +
                    "${FetchFiles.MAX_TOTAL_BYTES}; divide la cosecha",
            )
        }
        val batchId = "fetch-" + order.id.take(24)
        fetches.put(FetchStore.Batch(batchId, entries, System.currentTimeMillis()))
        val okCount = entries.count { it.ok }
        val filesJson = org.json.JSONArray().apply {
            entries.forEach { entry ->
                put(
                    org.json.JSONObject()
                        .put("path", entry.path)
                        .put("name", entry.name)
                        .put("size", entry.size)
                        .put("ok", entry.ok)
                        .put("detail", entry.detail),
                )
            }
        }
        val output = org.json.JSONObject()
            .put("batchId", batchId)
            .put("files", filesJson)
            .toString()
        return OrderResult(
            order.id, true,
            "fetch_batch: $okCount/${entries.size} ficheros listos ($total bytes)",
            output,
        )
    }

    private fun checkPushBatch(order: Order): String? {
        val parsed = PushFiles.parseManifest(order.args["files"].orEmpty())
        if (parsed is PushFiles.Parsed.Error) return "push_batch: ${parsed.detail}"
        val items = (parsed as PushFiles.Parsed.Ok).items
        val allowed = installAllowedDirs()
        for (item in items) {
            val underAllowedDir = allowed.any { dir ->
                item.path.startsWith(dir.trimEnd('/') + "/")
            }
            if (!underAllowedDir || item.path.split('/').contains("..")) {
                return "push_batch: ruta fuera de la bandeja de subidas: ${item.path} " +
                    "(permitido: ${allowed.joinToString()})"
            }
            if (item.dest != PushFiles.DEST_DOWNLOADS) {
                val pkg = item.pkg
                    ?: return "push_batch: el destino ${item.dest} exige package (${item.name})"
                if (pkg == OWN_PACKAGE) {
                    return "push_batch: Link2Agents no se entrega ficheros a sí mismo por el canal"
                }
                if (!isFleetPackage(pkg)) {
                    return "push_batch: solo paquetes de la flota ($pkg)"
                }
            } else if (item.pkg != null) {
                return "push_batch: el destino downloads no lleva package (${item.name})"
            }
        }
        return null
    }

    /**
     * push_batch: the delivery, as a batch. Each file was uploaded
     * first through the upload channel (its SHA-256 already
     * verified in streaming when it landed in the tray); here it
     * is staged into shell territory, copied to its destination
     * and verified THERE (size + SHA-256) before it counts as
     * delivered. A verified delivery deletes the tray source
     * (move semantics); a failed one keeps it for a retry and
     * removes a destination copy that failed verification. One
     * file's failure never fails the batch — the verdicts travel
     * per file in the result; the op itself fails only on rail
     * violations (check) or when the totals break the caps.
     */
    private fun pushBatch(order: Order): OrderResult {
        checkPushBatch(order)?.let { return OrderResult(order.id, false, it) }
        val items = (PushFiles.parseManifest(order.args["files"].orEmpty()) as PushFiles.Parsed.Ok).items

        // Index-aligned verdicts and source sizes (null = not yet set).
        val verdicts = arrayOfNulls<org.json.JSONObject>(items.size)
        val sizes = LongArray(items.size)
        fun verdict(index: Int, ok: Boolean, detail: String, sha: String = "") {
            val item = items[index]
            verdicts[index] = org.json.JSONObject()
                .put("path", item.path)
                .put("name", item.name)
                .put("dest", PushFiles.destDisplay(item))
                .put("size", sizes[index])
                .put("sha256", sha)
                .put("ok", ok)
                .put("detail", detail)
        }

        // Preflight: existence and sizes before anything moves, so
        // the total cap judges the whole batch before it starts.
        val ready = ArrayList<Int>()
        items.forEachIndexed { index, item ->
            val file = java.io.File(item.path)
            when {
                !file.isFile -> verdict(index, false, "no está en la bandeja de subidas")
                file.length() > PushFiles.MAX_FILE_BYTES -> {
                    sizes[index] = file.length()
                    verdict(index, false, "supera el tope por fichero de ${PushFiles.MAX_FILE_BYTES} bytes")
                }
                else -> {
                    sizes[index] = file.length()
                    ready.add(index)
                }
            }
        }
        val total = ready.sumOf { sizes[it] }
        if (total > PushFiles.MAX_TOTAL_BYTES) {
            return OrderResult(
                order.id, false,
                "push_batch: el total ($total bytes) supera el tope de " +
                    "${PushFiles.MAX_TOTAL_BYTES}; divide el lote",
            )
        }

        var delivered = 0
        for (index in ready) {
            val item = items[index]
            val file = java.io.File(item.path)
            // A duplicated manifest entry delivers its file on the
            // first pass and deletes the source: the second entry
            // finds the tray empty and says so, not a staging error.
            if (!file.isFile) {
                verdict(index, false, "el origen ya no está en la bandeja (¿entrada duplicada en el lote?)")
                continue
            }
            val size = sizes[index]
            val sha = runCatching {
                file.inputStream().use { PushFiles.sha256Hex(it) }
            }.getOrNull()
            if (sha == null) {
                verdict(index, false, "no se pudo leer el origen en la bandeja")
                continue
            }
            val staged = if (item.path.startsWith(PushFiles.STAGING_ROOT + "/")) {
                item.path
            } else {
                fileStager(item.path)
            }
            if (staged == null) {
                verdict(index, false, "no se pudo preparar el fichero (staging falló)")
                continue
            }
            fun unstaged() {
                if (staged != item.path) runner.run(Commands.removeFile(staged))
            }
            // Removes the destination copy: a copy that did not
            // verify — or never got the chance to — never stays
            // behind looking delivered (fresh critic, PR #39, M-1).
            fun removeDest() {
                if (item.dest == PushFiles.DEST_FILES_DIR) {
                    runner.run(
                        Commands.removeFilesDirFile(
                            item.pkg!!,
                            PushFiles.filesDirRelDir(item) + "/" + item.name,
                        ),
                    )
                } else {
                    runner.run(Commands.removeFile(PushFiles.destDisplay(item)))
                }
            }
            val argv = when (item.dest) {
                PushFiles.DEST_FILES_DIR -> Commands.deliverFilesDir(
                    item.pkg!!, PushFiles.filesDirRelDir(item), item.name, staged, item.overwrite,
                )
                else -> Commands.deliverShared(
                    staged, PushFiles.sharedDestDir(item), item.name, item.overwrite,
                )
            }
            val result = runner.run(argv, DELIVER_TIMEOUT_MS)
            val outcome = if (result.ok) {
                PushFiles.parseDeliverOutput(result.stdout)
            } else {
                PushFiles.DeliverOutcome.Failed(
                    "el comando de entrega falló (código ${result.exitCode})",
                )
            }
            when (outcome) {
                is PushFiles.DeliverOutcome.Verified -> {
                    if (outcome.sha256 == sha && outcome.size == size) {
                        unstaged()
                        file.delete()
                        delivered++
                        verdict(index, true, "entregado y verificado en destino", sha)
                    } else {
                        // A copy that does not verify is removed;
                        // the tray source stays for a retry.
                        removeDest()
                        unstaged()
                        verdict(index, false, "la verificación en destino no coincide (tamaño o SHA-256)")
                    }
                }
                PushFiles.DeliverOutcome.DestExists -> {
                    unstaged()
                    verdict(index, false, "ya existe en destino y overwrite es false")
                }
                PushFiles.DeliverOutcome.DestSymlink -> {
                    // Pre-existing state at the destination, like
                    // DestExists: the link is not ours to remove.
                    unstaged()
                    verdict(index, false, "el destino es un enlace simbólico; no se escribe a través de enlaces")
                }
                PushFiles.DeliverOutcome.NotDebuggable -> {
                    unstaged()
                    verdict(
                        index, false,
                        "run-as no puede entrar en el paquete (¿no es debuggable o no está instalado?)",
                    )
                }
                is PushFiles.DeliverOutcome.Failed -> {
                    // The copy may be partial (failed cp/tee, a
                    // timeout): it is removed like an unverified
                    // one; the tray source stays for a retry.
                    removeDest()
                    unstaged()
                    verdict(index, false, outcome.detail)
                }
            }
        }

        val filesJson = org.json.JSONArray().apply {
            verdicts.forEach { put(it) }
        }
        val output = org.json.JSONObject().put("files", filesJson).toString()
        return OrderResult(
            order.id, true,
            "push_batch: $delivered/${items.size} ficheros entregados y verificados ($total bytes)",
            output,
        )
    }

    /**
     * One input-injection coordinate: the catalog's outer cap
     * ([coordinate]) and, when the device reports its real screen
     * size, inside the screen — the design's rail for `tap_input`
     * and `swipe_input` (a coordinate the screen cannot show is a
     * typo, not a target).
     */
    private fun inputCoordinate(order: Order, name: String, horizontal: Boolean): Int? =
        inputCoordinate(order.args, name, horizontal)

    /** The same check over a bare field map — the steps of an
     *  `input_sequence` carry their coordinates outside an [Order]. */
    private fun inputCoordinate(
        fields: Map<String, String>,
        name: String,
        horizontal: Boolean,
    ): Int? {
        val value = coordinate(fields, name) ?: return null
        val size = screenSize()
        if (size != null) {
            val limit = if (horizontal) size.first else size.second
            if (value >= limit) return null
        }
        return value
    }

    private fun checkInputTap(order: Order): String? = checkInputTapFields(order.args)

    private fun checkInputTapFields(fields: Map<String, String>): String? {
        return if (
            inputCoordinate(fields, "x", horizontal = true) == null ||
            inputCoordinate(fields, "y", horizontal = false) == null
        ) {
            "coordenada no válida o fuera de pantalla"
        } else {
            null
        }
    }

    private fun checkInputSwipe(order: Order): String? = checkInputSwipeFields(order.args)

    private fun checkInputSwipeFields(fields: Map<String, String>): String? {
        val coordsOk = listOf(
            "x1" to true, "y1" to false, "x2" to true, "y2" to false,
        ).all { (name, horizontal) -> inputCoordinate(fields, name, horizontal) != null }
        if (!coordsOk) return "coordenada no válida o fuera de pantalla"
        val duration = fields["durationMs"]?.toLongOrNull() ?: 300L
        if (duration !in 50..5_000) {
            return "durationMs fuera de rango (50–5000): $duration"
        }
        return null
    }

    private fun checkInputSequence(order: Order): String? {
        val capture = order.args["capture"]?.trim()?.lowercase()
        if (capture != null && capture.isNotEmpty() && capture !in setOf("true", "false")) {
            return "capture debe ser true o false: $capture"
        }
        return InputSequence.parse(order.args["steps"].orEmpty()) { fields, name, horizontal ->
            inputCoordinate(fields, name, horizontal)
        }.error
    }

    private fun dispatch(order: Order): OrderResult {
        // ping is the executor's proof of life and needs no privilege.
        if (order.op == OP_PING) {
            return OrderResult(order.id, true, "pong (shizuku: ${if (shizukuReady()) "listo" else "no concedido"})")
        }
        if (order.op !in KNOWN_OPS) {
            return OrderResult(order.id, false, "operación fuera de la lista cerrada: ${order.op}")
        }
        if (order.op in SCREEN_OPS) {
            if (!screenGateway.isReady()) {
                return OrderResult(
                    order.id,
                    false,
                    com.marodriguezd.enlace.accessibility.AccessibilityStatus
                        .screenOpDetail(screenState()),
                )
            }
            return dispatchScreen(order)
        }
        if (!shizukuReady()) {
            return OrderResult(order.id, false, "Shizuku no está vivo o no concedido")
        }
        return when (order.op) {
            OP_LAUNCH_APP -> launchApp(order)
            OP_GRANT_PERMISSION -> permission(order, grant = true)
            OP_REVOKE_PERMISSION -> permission(order, grant = false)
            OP_UNINSTALL -> uninstall(order)
            OP_FORCE_STOP -> forceStop(order)
            OP_INSTALL_FROM_PATH -> installFromPath(order)
            OP_SHELL -> shell(order)
            OP_LOGCAT -> logcat(order)
            OP_TOMBSTONE -> tombstone(order)
            OP_MEMINFO -> meminfo(order)
            OP_FETCH_BATCH -> fetchBatch(order)
            OP_PUSH_BATCH -> pushBatch(order)
            OP_TAP_INPUT -> tapInput(order)
            OP_SWIPE_INPUT -> swipeInput(order)
            OP_INPUT_SEQUENCE -> inputSequence(order)
            else -> OrderResult(order.id, false, "operación no implementada: ${order.op}")
        }
    }

    private fun dispatchScreen(order: Order): OrderResult = when (order.op) {
        OP_SCREEN_TREE -> {
            val tree = screenGateway.tree()
                ?: return OrderResult(order.id, false, "sin ventana activa que leer")
            OrderResult(
                order.id,
                true,
                "árbol de pantalla",
                ScreenTreeFormat.format(tree).take(MAX_TREE_CHARS),
            )
        }
        OP_TAP -> {
            val x = coordinate(order, "x") ?: return invalid(order, "x")
            val y = coordinate(order, "y") ?: return invalid(order, "y")
            if (screenGateway.tap(x, y)) {
                OrderResult(order.id, true, "toque en ($x,$y)")
            } else {
                OrderResult(order.id, false, "el gesto de toque no se completó")
            }
        }
        OP_SWIPE -> {
            val x1 = coordinate(order, "x1") ?: return invalid(order, "x1")
            val y1 = coordinate(order, "y1") ?: return invalid(order, "y1")
            val x2 = coordinate(order, "x2") ?: return invalid(order, "x2")
            val y2 = coordinate(order, "y2") ?: return invalid(order, "y2")
            val duration = order.args["durationMs"]?.toLongOrNull() ?: 300L
            if (duration !in 50..5_000) {
                return OrderResult(order.id, false, "durationMs fuera de rango (50–5000): $duration")
            }
            if (screenGateway.swipe(x1, y1, x2, y2, duration)) {
                OrderResult(order.id, true, "deslizamiento ($x1,$y1)→($x2,$y2)")
            } else {
                OrderResult(order.id, false, "el deslizamiento no se completó")
            }
        }
        OP_TYPE_TEXT -> {
            val text = order.args["text"].orEmpty()
            if (text.isBlank() || text.length > MAX_TYPE_CHARS) {
                return OrderResult(order.id, false, "texto vacío o demasiado largo (máx $MAX_TYPE_CHARS)")
            }
            when (screenGateway.typeText(text)) {
                TypeOutcome.Done -> OrderResult(order.id, true, "texto introducido")
                TypeOutcome.NoFocus -> OrderResult(order.id, false, "no hay campo de texto con el foco")
                TypeOutcome.PasswordField -> OrderResult(
                    order.id,
                    false,
                    "raíl de texto: campo de contraseña — nunca se teclean contraseñas, códigos ni datos de pago",
                )
            }
        }
        OP_PRESS_KEY -> {
            val key = order.args["key"]?.trim().orEmpty()
            if (key !in ScreenGateway.KEYS) {
                return OrderResult(order.id, false, "tecla fuera de la lista: $key (hay: ${ScreenGateway.KEYS.joinToString()})")
            }
            if (screenGateway.pressKey(key)) {
                OrderResult(order.id, true, "tecla $key")
            } else {
                OrderResult(order.id, false, "la tecla $key no se pudo ejecutar")
            }
        }
        OP_SCREENSHOT -> {
            val bytes = screenGateway.screenshotJpeg()
                ?: return OrderResult(order.id, false, "captura no disponible en este dispositivo")
            val meta = downloads.put(order.id, bytes)
            OrderResult(
                order.id,
                true,
                "captura lista: pide download_start con el downloadId",
                org.json.JSONObject()
                    .put("downloadId", order.id)
                    .put("sizeBytes", meta.sizeBytes)
                    .put("sha256", meta.sha256)
                    .put("chunkCount", meta.chunkCount)
                    .toString(),
            )
        }
        else -> OrderResult(order.id, false, "operación de pantalla no implementada: ${order.op}")
    }

    private fun coordinate(order: Order, name: String): Int? =
        coordinate(order.args, name)

    private fun coordinate(fields: Map<String, String>, name: String): Int? {
        val value = fields[name]?.toIntOrNull() ?: return null
        return if (value in 0..MAX_COORDINATE) value else null
    }

    private fun invalid(order: Order, name: String): OrderResult =
        OrderResult(order.id, false, "coordenada no válida: $name=${order.args[name]}")

    private fun launchApp(order: Order): OrderResult {
        checkLaunch(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        val component = launchComponentResolver(pkg)
            ?: return OrderResult(order.id, false, "sin actividad lanzable para $pkg")
        return runCommand(order, Commands.launchApp(component), "lanzada $pkg")
    }

    private fun permission(order: Order, grant: Boolean): OrderResult {
        checkPermission(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        val permission = order.args["permission"]?.trim().orEmpty()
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
        checkUninstall(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        return runCommand(order, Commands.uninstall(pkg), "desinstalada $pkg")
    }

    private fun forceStop(order: Order): OrderResult {
        checkForceStop(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        return runCommand(order, Commands.forceStop(pkg), "detenida $pkg")
    }

    private fun installFromPath(order: Order): OrderResult {
        checkInstall(order)?.let { return OrderResult(order.id, false, it) }
        val path = order.args["path"]?.trim().orEmpty()
        // pm (shell identity) only reads /data/local/tmp: an APK in
        // the app's private inbox must be staged there first, via
        // the user service carrying its bytes over a descriptor.
        val effective = if (path.startsWith("/data/local/tmp/")) {
            path
        } else {
            fileStager(path) ?: return OrderResult(
                order.id,
                false,
                "no se pudo preparar el APK para instalar (staging a /data/local/tmp falló): $path",
            )
        }
        return runCommand(order, Commands.installFromPath(effective), "instalado $path")
    }

    private fun shell(order: Order): OrderResult {
        checkShell(order)?.let { return OrderResult(order.id, false, it) }
        val name = order.args["command"]?.trim().orEmpty()
        return runCommand(order, Commands.SHELL_CATALOG.getValue(name), "shell $name")
    }

    private fun logcatBuffer(order: Order): String =
        order.args["buffer"]?.trim().orEmpty().ifEmpty { "crash" }

    /**
     * Bounded crash-evidence read (24 Dec 2026, to unblock Aura's
     * Vulkan-crash diagnosis): one named buffer, an optional time
     * window, package filtering on the app side ([LogcatFilter])
     * and a hard character cap on what crosses the channel. The
     * read itself is logcat's dump mode under shell identity —
     * read-only, and the package must be the fleet's. Since 27 Dec
     * 2026 the main buffer is filtered by package AND by the
     * package's live process ids, so an app's own tagged lines
     * (which never name the package) survive the filter.
     */
    private fun logcat(order: Order): OrderResult {
        checkLogcat(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        val buffer = logcatBuffer(order)
        val lines = order.args["lines"]?.toIntOrNull() ?: DEFAULT_LOG_LINES
        val minutes = order.args["minutes"]?.toIntOrNull()
        val since = minutes?.let {
            java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date(System.currentTimeMillis() - it * 60_000L))
        }
        // The main buffer is also filtered by process id: an app's
        // own log lines carry its tags, not its package name, so a
        // substring-only filter drops them (Aura's M5 probes). The
        // pid set is resolved live from the process table; if that
        // read fails, the set is empty and the filter degrades to
        // the substring rule plus continuation inheritance —
        // before the line cap it never keeps less than the old
        // filter did.
        val pids = if (buffer == "main") {
            val table = runner.run(Commands.processTable())
            if (table.ok) LogcatFilter.pidsOf(table.stdout, pkg) else emptySet()
        } else {
            emptySet()
        }
        val result = runner.run(Commands.logcat(buffer, since))
        if (result.timedOut) {
            return OrderResult(order.id, false, "tiempo agotado leyendo logcat")
        }
        if (!result.ok) {
            val output = (result.stdout + result.stderr).trim().take(MAX_OUTPUT_CHARS)
            return OrderResult(order.id, false, "logcat falló (código ${result.exitCode})", output)
        }
        val filtered = LogcatFilter.filter(result.stdout, pkg, buffer, lines, pids)
        return if (filtered.isBlank()) {
            val window = if (minutes != null) " en los últimos $minutes min" else ""
            OrderResult(order.id, true, "sin líneas de $pkg en el búfer $buffer$window")
        } else {
            OrderResult(order.id, true, "logcat $buffer de $pkg", capLog(filtered))
        }
    }

    private fun tombstone(order: Order): OrderResult {
        checkTombstone(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        val result = runner.run(Commands.latestTombstone(pkg))
        val output = (result.stdout + result.stderr).trim()
        if (result.timedOut) {
            return OrderResult(order.id, false, "tiempo agotado leyendo tombstones")
        }
        if (!result.ok) {
            return OrderResult(
                order.id,
                false,
                "tombstone falló (código ${result.exitCode})",
                output.take(MAX_OUTPUT_CHARS),
            )
        }
        return when {
            output.startsWith("SIN_ACCESO") -> OrderResult(
                order.id,
                false,
                "sin acceso a /data/tombstones con la identidad shell",
            )
            output.startsWith("SIN_TOMBSTONE") -> OrderResult(
                order.id,
                true,
                "sin tombstone reciente para $pkg",
            )
            else -> OrderResult(
                order.id,
                true,
                "tombstone más reciente de $pkg",
                capLog(output),
            )
        }
    }

    private fun meminfo(order: Order): OrderResult {
        checkMeminfo(order)?.let { return OrderResult(order.id, false, it) }
        val pkg = order.args["package"]?.trim().orEmpty()
        val result = runner.run(Commands.meminfo(pkg))
        val output = (result.stdout + result.stderr).trim()
        if (result.timedOut) {
            return OrderResult(order.id, false, "tiempo agotado leyendo meminfo")
        }
        if (!result.ok) {
            return OrderResult(
                order.id,
                false,
                "meminfo falló (código ${result.exitCode})",
                output.take(MAX_OUTPUT_CHARS),
            )
        }
        return OrderResult(order.id, true, "meminfo de $pkg", capLog(output))
    }

    private fun tapInput(order: Order): OrderResult {
        checkInputTap(order)?.let { return OrderResult(order.id, false, it) }
        val x = inputCoordinate(order, "x", horizontal = true)!!
        val y = inputCoordinate(order, "y", horizontal = false)!!
        return runCommand(order, Commands.inputTap(x, y), "toque input en ($x,$y)")
    }

    private fun swipeInput(order: Order): OrderResult {
        checkInputSwipe(order)?.let { return OrderResult(order.id, false, it) }
        val x1 = inputCoordinate(order, "x1", horizontal = true)!!
        val y1 = inputCoordinate(order, "y1", horizontal = false)!!
        val x2 = inputCoordinate(order, "x2", horizontal = true)!!
        val y2 = inputCoordinate(order, "y2", horizontal = false)!!
        val duration = order.args["durationMs"]?.toLongOrNull() ?: 300L
        return runCommand(
            order,
            Commands.inputSwipe(x1, y1, x2, y2, duration),
            "deslizamiento input ($x1,$y1)→($x2,$y2)",
        )
    }

    /**
     * Blind driving (26 Dec 2026): the whole timed sequence runs on
     * the device with NO intermediate capture — a flow being measured
     * or diagnosed is never starved by the channel's own image pipe.
     * Fail-fast: a failed step stops the sequence (driving on blind
     * over a state that is no longer the expected one is exactly what
     * must not happen) and no capture is taken. On full success, one
     * single final capture rides the `screenshot` download route when
     * `capture` is not "false"; an unavailable capture never fails
     * the steps — the detail says so and the agent can ask for a
     * `screenshot` of its own.
     */
    private fun inputSequence(order: Order): OrderResult {
        val parsed = InputSequence.parse(order.args["steps"].orEmpty()) { fields, name, horizontal ->
            inputCoordinate(fields, name, horizontal)
        }
        parsed.error?.let { return OrderResult(order.id, false, it) }
        val steps = parsed.steps.orEmpty()
        for ((index, step) in steps.withIndex()) {
            val failure = runSequenceStep(step)
            if (failure != null) {
                return OrderResult(
                    order.id,
                    false,
                    "secuencia detenida en el paso ${index + 1} de ${steps.size} " +
                        "(${InputSequence.label(step)}): $failure. " +
                        "Completados: $index. Sin captura.",
                )
            }
        }
        val wantCapture = when (order.args["capture"]?.trim()?.lowercase()) {
            "false" -> false
            else -> true
        }
        if (!wantCapture) {
            return OrderResult(
                order.id,
                true,
                "secuencia completada: ${steps.size} pasos (sin captura final)",
            )
        }
        val bytes = if (screenGateway.isReady()) screenGateway.screenshotJpeg() else null
        return if (bytes != null) {
            val meta = downloads.put(order.id, bytes)
            OrderResult(
                order.id,
                true,
                "secuencia completada: ${steps.size} pasos; " +
                    "captura final lista: pide download_start con el downloadId",
                org.json.JSONObject()
                    .put("downloadId", order.id)
                    .put("sizeBytes", meta.sizeBytes)
                    .put("sha256", meta.sha256)
                    .put("chunkCount", meta.chunkCount)
                    .toString(),
            )
        } else {
            OrderResult(
                order.id,
                true,
                "secuencia completada: ${steps.size} pasos; sin captura final: " +
                    "la captura no está disponible en este dispositivo",
            )
        }
    }

    /** One sequence step; null when it ran, the failure text when not. */
    private fun runSequenceStep(step: InputSequence.Step): String? = when (step) {
        is InputSequence.Step.Tap ->
            runInputStep(Commands.inputTap(step.x, step.y))
        is InputSequence.Step.Swipe ->
            runInputStep(
                Commands.inputSwipe(step.x1, step.y1, step.x2, step.y2, step.durationMs),
            )
        is InputSequence.Step.Wait -> try {
            Thread.sleep(step.ms)
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            "espera interrumpida"
        }
    }

    private fun runInputStep(argv: List<String>): String? {
        val result = runner.run(argv)
        return when {
            result.timedOut -> "tiempo agotado ejecutando ${argv.firstOrNull()}"
            result.ok -> null
            else -> "falló (código ${result.exitCode}): ${argv.joinToString(" ")}"
        }
    }

    /** The evidence reads' hard cap: big, but always one frame. */
    private fun capLog(text: String): String =
        if (text.length <= MAX_LOG_CHARS) {
            text
        } else {
            text.take(MAX_LOG_CHARS) + "\n…[recortado a $MAX_LOG_CHARS caracteres]"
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
        const val OP_FORCE_STOP = "force_stop"
        const val OP_INSTALL_FROM_PATH = "install_from_path"
        const val OP_SHELL = "shell"
        const val OP_LOGCAT = "logcat"
        const val OP_TOMBSTONE = "tombstone"
        const val OP_MEMINFO = "meminfo"
        const val OP_FETCH_BATCH = "fetch_batch"
        const val OP_PUSH_BATCH = "push_batch"
        const val OP_TAP_INPUT = "tap_input"
        const val OP_SWIPE_INPUT = "swipe_input"
        const val OP_INPUT_SEQUENCE = "input_sequence"
        const val OP_SCREEN_TREE = "screen_tree"
        const val OP_TAP = "tap"
        const val OP_SWIPE = "swipe"
        const val OP_TYPE_TEXT = "type_text"
        const val OP_PRESS_KEY = "press_key"
        const val OP_SCREENSHOT = "screenshot"

        /** Screen operations: gated on the accessibility service, not Shizuku. */
        val SCREEN_OPS = setOf(
            OP_SCREEN_TREE, OP_TAP, OP_SWIPE, OP_TYPE_TEXT, OP_PRESS_KEY, OP_SCREENSHOT,
        )

        val KNOWN_OPS = setOf(
            OP_LAUNCH_APP, OP_GRANT_PERMISSION, OP_REVOKE_PERMISSION,
            OP_UNINSTALL, OP_FORCE_STOP, OP_INSTALL_FROM_PATH, OP_SHELL,
            OP_LOGCAT, OP_TOMBSTONE, OP_MEMINFO, OP_FETCH_BATCH, OP_PUSH_BATCH, OP_TAP_INPUT, OP_SWIPE_INPUT,
            OP_INPUT_SEQUENCE,
        ) + SCREEN_OPS

        /** A delivery copies with shell identity on-device: fast,
         *  but a 2 GiB copy is not a 60 s affair on every storage. */
        const val DELIVER_TIMEOUT_MS = 600_000L

        const val MAX_COORDINATE = 20_000
        const val MAX_TYPE_CHARS = 500
        const val MAX_TREE_CHARS = 55_000

        /** Bounds of the evidence reads (`logcat` / `tombstone` / `meminfo`). */
        const val MAX_LOG_CHARS = 50_000
        const val MAX_LOG_LINES = 500
        const val DEFAULT_LOG_LINES = 200
        const val MAX_LOG_MINUTES = 180
        val LOGCAT_BUFFERS = setOf("crash", "main")

        private val PACKAGE_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")
        private val PERMISSION_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun isValidPackageName(name: String): Boolean =
            name.length <= 128 && PACKAGE_REGEX.matches(name)

        fun isFleetPackage(name: String): Boolean =
            isValidPackageName(name) && name.startsWith(FLEET_PREFIX)
    }
}
