package com.marodriguezd.enlace.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marodriguezd.enlace.BuildConfig
import com.marodriguezd.enlace.MainActivity
import com.marodriguezd.enlace.R
import com.marodriguezd.enlace.channel.EnlaceListener
import com.marodriguezd.enlace.channel.ListenerState
import com.marodriguezd.enlace.channel.LivenessWatchdog
import com.marodriguezd.enlace.channel.TailnetAddress
import com.marodriguezd.enlace.config.CounterpartStore
import com.marodriguezd.enlace.config.EnlaceConfig
import com.marodriguezd.enlace.config.ShizukuGate
import com.marodriguezd.enlace.executor.Executor
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.Order
import com.marodriguezd.enlace.executor.ShizukuShellRunner
import com.marodriguezd.enlace.executor.UploadManager
import com.marodriguezd.enlace.presence.Presence
import com.marodriguezd.enlace.presence.PresenceProbe
import com.marodriguezd.enlace.presence.PresenceSnapshot
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * F1 foreground service: hosts the channel listener on the phone's own
 * Tailscale address (the inverted channel, docs/PROTOCOL.md) and pushes
 * a presence frame every [PRESENCE_SECONDS] s to authenticated
 * counterparts. Stopping this service (or revoking Shizuku, in F2) is
 * The owner's kill switch: it cuts everything.
 */
class EnlaceService : Service() {

    private var listener: EnlaceListener? = null
    private var tickExecutor: ScheduledExecutorService? = null

    /** fetch_batch: per-batch client ack state (flow control). */
    private val fetchAcks = java.util.concurrent.ConcurrentHashMap<String, FetchAckTracker>()
    private var orderExecutor: ScheduledExecutorService? = null
    private var uploadChunkExecutor: java.util.concurrent.ExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceRunState.setShouldRun(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (listener != null) return START_STICKY

        startForegroundCompat(buildNotification("Link2Agents activo"))
        EnlaceState.state.value = EnlaceState.state.value.copy(running = true)
        EnlaceState.appendLog("Servicio iniciado")

        val config = EnlaceConfig(this)
        val counterpartStore = CounterpartStore(this)
        val probe = PresenceProbe(this)

        if (config.keepAwake) acquireWakeLock()

        // F2 executor: closed operation list over Shizuku, with the
        // persistent visible history. Orders run on their own thread so
        // a slow command never blocks the channel.
        val history = OperationHistory(
            java.io.File(filesDir, OperationHistory.FILE_NAME),
        )
        EnlaceState.history.value = history.load()
        val shellRunner = ShizukuShellRunner(this)
        val executor = Executor(
            runner = shellRunner,
            history = history,
            shizukuReady = { ShizukuGate.isReady() },
            launchComponentResolver = { pkg ->
                packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToString()
            },
            installAllowedDirs = {
                listOfNotNull(cacheDir?.absolutePath, "/data/local/tmp/enlace")
            },
            screenGateway = com.marodriguezd.enlace.accessibility.AccessibilityGateway(),
            screenState = {
                com.marodriguezd.enlace.accessibility.AccessibilityStatus.current(this)
            },
            screenSize = {
                runCatching {
                    val metrics = resources.displayMetrics
                    metrics.widthPixels to metrics.heightPixels
                }.getOrNull()
            },
            apkStager = { path -> shellRunner.stageApk(java.io.File(path)) },
        )
        val orders = Executors.newSingleThreadScheduledExecutor()
        orderExecutor = orders
        // F3: binary upload chunks get their own thread — they must
        // never queue behind orders (a 256 KiB write is fast, but
        // the window only works if acks flow while orders run).
        val uploadChunks = Executors.newSingleThreadExecutor()
        uploadChunkExecutor = uploadChunks
        // Piel TS (P2): the command ledger over the same history —
        // queue, dedupe, batches and sync all fold over this file.
        val ledger = com.marodriguezd.enlace.executor.CommandLedger(history)
        // The previous process's exits explain themselves in the
        // visible history (a crash that no order crossed used to
        // leave no trace at all — 23 Dec 2026).
        ExitReporter.report(this, history)
        EnlaceState.history.value = history.load()
        queueDepthSupplier = { ledger.queueDepth() }
        val uploadManager = UploadManager(
            partialDir = java.io.File(cacheDir, "uploads-partial"),
            inboxDir = java.io.File(cacheDir, "uploads"),
        )
        // F5: partials from a previous life never survive a start.
        val swept = uploadManager.sweepPartials()
        if (swept > 0) {
            EnlaceState.appendLog("Arranque: $swept subida(s) parcial(es) huérfana(s) barrida(s)")
        }
        val uploadsBySession =
            java.util.concurrent.ConcurrentHashMap<EnlaceListener.Session, MutableSet<String>>()
        // Stream bridges (general mechanism): the resolver works
        // over the same Shizuku runner; the probe and the connector
        // are plain loopback sockets.
        val bridgeManager = com.marodriguezd.enlace.executor.BridgeManager(
            history = history,
            shizukuReady = { ShizukuGate.isReady() },
            resolver = com.marodriguezd.enlace.executor.ShellVmServiceResolver(
                runner = shellRunner,
                probeObservation = {
                    com.marodriguezd.enlace.executor.SocketVmServiceProbe.lastObservation
                },
                identityProbe =
                    com.marodriguezd.enlace.executor.SocketVmServiceProbe::verifyIdentity,
                probe = com.marodriguezd.enlace.executor.SocketVmServiceProbe::verify,
            ),
            connector = com.marodriguezd.enlace.executor.SocketBridgeConnector(),
        )

        val activeListener = EnlaceListener(
            counterpartTokens = { counterpartStore.tokenMap() },
            onEvent = { line -> EnlaceState.appendLog(line) },
            onPresenceRequest = { session ->
                session.send(presenceJson(probe.snapshot()))
                EnlaceState.appendLog("Presencia enviada a petición de ${session.counterpart}")
            },
            onOrder = { session, frame ->
                handleOrderFrame(session, frame, executor, ledger, orders, history)
            },
            onBatch = { session, frame ->
                handleBatchFrame(session, frame, executor, ledger, orders, history)
            },
            onBatchStatus = { session, frame ->
                val batchId = frame.optString("batch")
                val states = ledger.batchStates(batchId)
                val opsJson = org.json.JSONArray()
                states.forEach { state ->
                    opsJson.put(
                        org.json.JSONObject()
                            .put("cmd", state.cmd)
                            .put("op", state.op)
                            .put("status", state.status)
                            .put("ok", state.ok)
                            .put("detail", state.detail),
                    )
                }
                session.send(
                    org.json.JSONObject()
                        .put("type", "batch_status")
                        .put("batch", batchId)
                        .put(
                            "done",
                            states.isNotEmpty() && states.all { it.status == "done" },
                        )
                        .put("ops", opsJson)
                        .toString(),
                )
            },
            onSyncHistory = { session, frame ->
                // Paged (23 Dec 2026): the whole ledger in one frame
                // outgrew the channel's frame limits and the sync
                // failed silently; the client follows nextSince
                // while `more` is true.
                val sinceSeq = frame.optLong("sinceSeq")
                val page = com.marodriguezd.enlace.executor.HistoryPager.page(
                    ledger.since(sinceSeq),
                    sinceSeq,
                )
                val array = org.json.JSONArray()
                page.entries.forEach { array.put(org.json.JSONObject(it.toJson())) }
                session.send(
                    org.json.JSONObject()
                        .put("type", "history_sync")
                        .put("entries", array)
                        .put("lastSeq", ledger.lastSeq())
                        .put("more", page.more)
                        .put("nextSince", page.nextSince)
                        .toString(),
                )
            },
            onUpload = { session, frame ->
                orders.execute {
                    handleUpload(session, frame, uploadManager, history, uploadsBySession)
                }
            },
            onUploadBinary = { session, payload ->
                uploadChunks.execute {
                    handleUploadBinary(session, payload, uploadManager, uploadsBySession)
                }
            },
            onBridge = { session, frame ->
                handleBridgeFrame(session, frame, bridgeManager, history)
            },
            onFetch = { session, frame ->
                when (frame.optString("type")) {
                    "fetch_start" -> orders.execute {
                        runCatching {
                            streamFetch(session, frame.optString("batchId"), executor.fetches, shellRunner)
                        }.onFailure { EnlaceState.appendLog("fetch_batch falló: ${it.message}") }
                    }
                    "fetch_ack" -> {
                        fetchAcks[frame.optString("batchId")]?.onAck(
                            frame.optInt("index", -1),
                            frame.optInt("upto", 0),
                        )
                    }
                }
            },
            onSessionClosed = { session ->
                // Bridges die with their session, like half uploads.
                bridgeManager.closeSession(session)
                // F5: a dropped session takes its half uploads with it.
                val orphaned = uploadsBySession.remove(session).orEmpty()
                orphaned.forEach { uploadManager.abort(it) }
                if (orphaned.isNotEmpty()) {
                    EnlaceState.appendLog(
                        "Sesión de ${session.counterpart} cerrada: " +
                            "${orphaned.size} subida(s) a medias abortada(s)",
                    )
                }
            },
            onDownload = { session, frame ->
                orders.execute {
                    val downloadId = frame.optString("downloadId")
                    val store = executor.downloads
                    val count = store.chunkCount(downloadId)
                    if (count == null) {
                        session.send(
                            org.json.JSONObject()
                                .put("type", "download_finish")
                                .put("downloadId", downloadId)
                                .put("ok", false)
                                .put("detail", "descarga desconocida o ya enviada")
                                .toString(),
                        )
                    } else {
                        for (seq in 0 until count) {
                            val data = store.chunkBase64(downloadId, seq) ?: break
                            session.send(
                                org.json.JSONObject()
                                    .put("type", "download_chunk")
                                    .put("downloadId", downloadId)
                                    .put("seq", seq)
                                    .put("data", data)
                                    .toString(),
                            )
                        }
                        store.remove(downloadId)
                        session.send(
                            org.json.JSONObject()
                                .put("type", "download_finish")
                                .put("downloadId", downloadId)
                                .put("ok", true)
                                .toString(),
                        )
                        EnlaceState.appendLog("Descarga enviada a ${session.counterpart}: $downloadId")
                    }
                }
            },
        )
        listener = activeListener

        // Accessibility self-healing (28 Dec 2026): if the system
        // keeps our accessibility service enabled-but-unbound after
        // a process death, the rebinder performs the owner's manual
        // off/on toggle itself, on the presence tick.
        val accessibilityRebinder =
            com.marodriguezd.enlace.accessibility.AccessibilityRebinder(
                state = {
                    com.marodriguezd.enlace.accessibility.AccessibilityStatus.current(this)
                },
                currentList = {
                    android.provider.Settings.Secure.getString(
                        contentResolver,
                        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    )
                },
                runner = shellRunner,
                history = history,
                canRun = { ShizukuGate.isReady() },
            )

        val ticker = Executors.newSingleThreadScheduledExecutor()
        tickExecutor = ticker
        ticker.scheduleWithFixedDelay(
            {
                // F5: uncollected downloads expire with the tick.
                runCatching { executor.downloads.sweep() }
                runCatching { executor.fetches.sweep() }
                runCatching { accessibilityRebinder.tick() }
                // Idle bridges (no traffic either way) are swept too.
                runCatching { bridgeManager.sweepIdle(System.currentTimeMillis()) }
                runCatching { tick(activeListener, probe) }
                    .onFailure { EnlaceState.appendLog("Tick falló: ${it.message}") }
            },
            0,
            PRESENCE_SECONDS,
            TimeUnit.SECONDS,
        )
        return START_STICKY
    }

    /** One pass of the presence loop: (re)bind if needed, push, watch. */
    private fun tick(activeListener: EnlaceListener, probe: PresenceProbe) {
        val now = System.currentTimeMillis()
        val snapshot = probe.snapshot()
        val address = TailnetAddress.discover()

        when {
            address == null -> {
                if (activeListener.isRunning) {
                    activeListener.stop()
                    EnlaceState.appendLog("Dirección Tailscale perdida: oyente detenido")
                }
                setListenerState(
                    ListenerState.NO_TAILNET,
                    "Tailscale no está activo: el canal no puede escuchar. " +
                        "Activa Tailscale en este teléfono y el oyente se restaura solo.",
                )
            }
            activeListener.boundAddress != address -> {
                if (activeListener.isRunning) activeListener.stop()
                activeListener.start(address)
                setListenerState(
                    ListenerState.LISTENING,
                    "Escuchando en ws://$address:${EnlaceListener.PORT}${EnlaceListener.WS_PATH}",
                )
                notifyText("Escuchando en la dirección Tailscale del teléfono")
            }
            else -> setListenerState(
                ListenerState.LISTENING,
                "Escuchando en ws://$address:${EnlaceListener.PORT}${EnlaceListener.WS_PATH}",
            )
        }

        val sent = if (activeListener.isRunning) {
            activeListener.broadcastPresence(presenceJson(snapshot))
        } else {
            0
        }
        activeListener.closeStaleUnauthenticated(now, AUTH_TIMEOUT_MS)

        val (lastInbound, connectedSince) = activeListener.aggregateInbound()
        val hasSession = connectedSince > 0L
        val wasSilent = EnlaceState.state.value.clientSilent
        val silent = hasSession && LivenessWatchdog.isPeerSilent(
            lastInboundEpochMs = lastInbound,
            connectedSinceEpochMs = connectedSince,
            nowEpochMs = now,
        )
        EnlaceState.state.value = EnlaceState.state.value.copy(
            lastPresenceEpochMs = now,
            lastSnapshot = snapshot,
            lastInboundEpochMs = lastInbound,
            clientSilent = silent,
            connectedCounterparts = activeListener.connectedCounterparts(),
        )
        EnlaceState.appendLog(
            if (sent > 0) {
                "Presencia enviada ($sent ${if (sent == 1) "sesión" else "sesiones"})"
            } else {
                "Presencia registrada en local (sin sesión conectada)"
            },
        )
        // Mirrored stay-alive: a connected counterpart silent beyond the
        // threshold is presumed stopped — flagged on the device. (A
        // counterpart that never connects is absence, not silence.)
        if (silent && !wasSilent) {
            EnlaceState.appendLog(
                "La contraparte conectada lleva más de 5 min en silencio: se presume parada",
            )
            notifyText("Contraparte en silencio (>5 min)")
        } else if (!silent && wasSilent) {
            EnlaceState.appendLog("La contraparte vuelve a dar señales")
        }
    }

    /** One upload frame (piece 2 of F2): start/chunk/finish with acks. */
    /**
     * One order frame through the command queue (piel TS design,
     * P2): the command id (`cmd`, generated when the client did not
     * send one) is the command's name forever. A command already
     * done is answered from the ledger — never executed twice; one
     * already queued gets its ack again; a new one is recorded as
     * accepted, acked, and executed from the single-thread queue.
     * The result is sent if the session is still there; the record
     * persists either way and is collected via sync_history.
     */
    private fun handleOrderFrame(
        session: EnlaceListener.Session,
        frame: org.json.JSONObject,
        executor: com.marodriguezd.enlace.executor.Executor,
        ledger: com.marodriguezd.enlace.executor.CommandLedger,
        orders: java.util.concurrent.ExecutorService,
        history: OperationHistory,
    ) {
        val order = Order.parse(frame)
        if (order == null) {
            EnlaceState.appendLog("Orden mal formada de ${session.counterpart}: ignorada")
            return
        }
        val counterpart = session.counterpart ?: "?"
        val cmd = frame.optString("cmd").ifBlank {
            java.util.UUID.randomUUID().toString()
        }
        val state = ledger.stateOf(cmd)
        when (state?.status) {
            "done" -> {
                session.send(
                    com.marodriguezd.enlace.executor.OrderResult(
                        order.id, state.ok, state.detail, cmd = cmd, deduped = true,
                    ).toJson(),
                )
                EnlaceState.appendLog(
                    "Orden ${order.op} de $counterpart: duplicada (cmd $cmd), " +
                        "resultado del registro, sin re-ejecutar",
                )
            }
            "queued" -> session.send(ackJson(order.id, cmd))
            else -> {
                if (!ledger.acceptIfNew(cmd, "", order, counterpart)) {
                    session.send(ackJson(order.id, cmd))
                    return
                }
                session.send(ackJson(order.id, cmd))
                orders.execute {
                    val result = executor.execute(order, counterpart, cmd = cmd)
                    runCatching { session.send(result.copy(cmd = cmd).toJson()) }
                    EnlaceState.history.value = history.load()
                    EnlaceState.appendLog(
                        "Orden ${order.op} de $counterpart: " +
                            if (result.ok) {
                                "OK — ${result.detail}"
                            } else {
                                "RECHAZADA — ${result.detail}"
                            },
                    )
                }
            }
        }
    }

    /**
     * One batch frame (piel TS design, P2): the set is validated
     * whole through the executor's static rails — one bad operation
     * rejects the entire set and nothing runs. Accepted sets are
     * recorded command by command and executed from the same queue,
     * independent of the delivering session.
     */
    private fun handleBatchFrame(
        session: EnlaceListener.Session,
        frame: org.json.JSONObject,
        executor: com.marodriguezd.enlace.executor.Executor,
        ledger: com.marodriguezd.enlace.executor.CommandLedger,
        orders: java.util.concurrent.ExecutorService,
        history: OperationHistory,
    ) {
        val counterpart = session.counterpart ?: "?"
        val batchId = frame.optString("batch").ifBlank {
            java.util.UUID.randomUUID().toString()
        }
        val opsJson = frame.optJSONArray("ops")
        val parsed = mutableListOf<Pair<String, Order>>()
        var error: String? = null
        if (opsJson == null || opsJson.length() == 0) {
            error = "conjunto vacío"
        } else {
            for (i in 0 until opsJson.length()) {
                val element = opsJson.optJSONObject(i)
                val wrapped = org.json.JSONObject()
                    .put("type", "order")
                    .put("id", "$batchId/$i")
                    .put("op", element?.optString("op") ?: "")
                    .put("args", element?.optJSONObject("args") ?: org.json.JSONObject())
                val order = Order.parse(wrapped)
                if (order == null) {
                    error = "operación $i mal formada"
                    break
                }
                val validationError = executor.validate(order)
                if (validationError != null) {
                    error = "operación ${order.op}: $validationError"
                    break
                }
                val cmd = element?.optString("cmd")?.ifBlank { null }
                    ?: java.util.UUID.randomUUID().toString()
                parsed += cmd to order
            }
        }
        if (error != null) {
            history.record(
                OperationHistory.Entry(
                    timestampMs = System.currentTimeMillis(),
                    counterpart = counterpart,
                    op = "batch",
                    summary = "conjunto $batchId (${parsed.size} operaciones leídas)",
                    ok = false,
                    detail = "conjunto rechazado entero: $error",
                    batch = batchId,
                ),
            )
            EnlaceState.history.value = history.load()
            session.send(batchAckJson(batchId, accepted = false, detail = error))
            EnlaceState.appendLog("Conjunto $batchId de $counterpart RECHAZADO: $error")
            return
        }
        parsed.forEach { (cmd, order) ->
            ledger.acceptIfNew(cmd, batchId, order, counterpart)
        }
        session.send(
            batchAckJson(batchId, accepted = true, count = parsed.size),
        )
        EnlaceState.appendLog(
            "Conjunto $batchId de $counterpart aceptado: ${parsed.size} operaciones en cola",
        )
        parsed.forEach { (cmd, order) ->
            if (ledger.stateOf(cmd)?.status == "done") return@forEach
            orders.execute {
                val result = executor.execute(order, counterpart, cmd = cmd, batch = batchId)
                runCatching { session.send(result.copy(cmd = cmd).toJson()) }
                EnlaceState.history.value = history.load()
            }
        }
    }

    /**
     * One bridge frame: `bridge_open` resolves on the orders thread
     * (shell calls are slow); `bridge_data`/`bridge_ack`/
     * `bridge_close` are latency-sensitive and run inline — they are
     * a socket write, a counter and a close inside the manager.
     */
    private fun handleBridgeFrame(
        session: EnlaceListener.Session,
        frame: org.json.JSONObject,
        bridges: com.marodriguezd.enlace.executor.BridgeManager,
        history: OperationHistory,
    ) {
        val bridgeId = frame.optString("bridge")
        when (frame.optString("type")) {
            "bridge_open" -> {
                val argsJson = frame.optJSONObject("args")
                val args = mutableMapOf<String, String>()
                argsJson?.keys()?.forEach { key -> args[key] = argsJson.optString(key) }
                val counterpart = session.counterpart ?: "?"
                val orders = orderExecutor
                val open = {
                    bridges.open(
                        session = session,
                        bridgeId = bridgeId,
                        use = frame.optString("use"),
                        args = args,
                        counterpart = counterpart,
                        send = { text -> runCatching { session.send(text) } },
                    )
                    EnlaceState.history.value = history.load()
                }
                if (orders != null) orders.execute { open() } else open()
            }
            "bridge_data" -> bridges.data(
                session, bridgeId, frame.optInt("seq", -1), frame.optString("data"),
            )
            "bridge_ack" -> bridges.ack(session, bridgeId, frame.optInt("upto", -1))
            "bridge_close" -> {
                bridges.closeFromPeer(session, bridgeId)
                EnlaceState.history.value = history.load()
            }
        }
    }

    private fun ackJson(id: String, cmd: String): String =
        org.json.JSONObject()
            .put("type", "ack")
            .put("id", id)
            .put("cmd", cmd)
            .toString()

    private fun batchAckJson(
        batchId: String,
        accepted: Boolean,
        count: Int = 0,
        detail: String? = null,
    ): String {
        val json = org.json.JSONObject()
            .put("type", "batch_ack")
            .put("batch", batchId)
            .put("accepted", accepted)
        if (accepted) json.put("count", count)
        if (detail != null) json.put("detail", detail)
        return json.toString()
    }

    private fun handleUpload(
        session: EnlaceListener.Session,
        frame: org.json.JSONObject,
        uploads: UploadManager,
        history: OperationHistory,
        uploadsBySession: java.util.concurrent.ConcurrentHashMap<EnlaceListener.Session, MutableSet<String>>,
    ) {
        val uploadId = frame.optString("uploadId")
        fun ack(ok: Boolean, detail: String, extra: Map<String, Any> = emptyMap()) {
            val json = org.json.JSONObject()
            json.put("type", "upload_ack")
            json.put("uploadId", uploadId)
            json.put("ok", ok)
            json.put("detail", detail)
            extra.forEach { (k, v) -> json.put(k, v) }
            session.send(json.toString())
        }
        when (frame.optString("type")) {
            "upload_start" -> {
                val result = uploads.begin(
                    uploadId = uploadId,
                    fileName = frame.optString("fileName"),
                    sizeBytes = frame.optLong("sizeBytes", -1),
                    sha256 = frame.optString("sha256"),
                )
                when (result) {
                    is UploadManager.BeginResult.Ok -> {
                        uploadsBySession.computeIfAbsent(session) {
                            java.util.Collections.synchronizedSet(mutableSetOf())
                        }.add(uploadId)
                        // F3: the fast path is available for this
                        // upload (binary frames + windowed acks); a
                        // client that ignores the field keeps the
                        // original base64 path.
                        ack(true, "subida aceptada", mapOf("binary" to true))
                    }
                    is UploadManager.BeginResult.Rejected ->
                        ack(false, result.reason)
                }
            }
            "upload_chunk" -> {
                val result = uploads.writeChunk(
                    uploadId = uploadId,
                    seq = frame.optInt("seq", -1),
                    base64Data = frame.optString("data"),
                )
                when (result) {
                    is UploadManager.ChunkResult.Ok ->
                        ack(true, "chunk recibido", mapOf("nextSeq" to frame.optInt("seq") + 1))
                    is UploadManager.ChunkResult.Rejected -> {
                        uploads.abort(uploadId)
                        ack(false, result.reason + " (subida abortada)")
                    }
                }
            }
            "upload_status" -> {
                // F3: the sender asks where the watermark stands
                // (after a stall) and rewinds to it.
                val next = uploads.nextSeq(uploadId)
                if (next == null) {
                    ack(false, "subida desconocida: $uploadId")
                } else {
                    ack(true, "marca actual", mapOf("nextSeq" to next))
                }
            }
            "upload_finish" -> {
                uploadsBySession[session]?.remove(uploadId)
                when (val result = uploads.finish(uploadId)) {
                    is UploadManager.FinishResult.Done -> {
                        history.record(
                            OperationHistory.Entry(
                                timestampMs = System.currentTimeMillis(),
                                counterpart = session.counterpart ?: "?",
                                op = "upload_apk",
                                summary = result.path.substringAfterLast('/'),
                                ok = true,
                                detail = "APK recibido y verificado: ${result.path}",
                            ),
                        )
                        EnlaceState.history.value = history.load()
                        EnlaceState.appendLog("APK recibido de ${session.counterpart}: ${result.path}")
                        ack(true, "subida completa y verificada", mapOf("path" to result.path))
                    }
                    is UploadManager.FinishResult.Rejected -> {
                        history.record(
                            OperationHistory.Entry(
                                timestampMs = System.currentTimeMillis(),
                                counterpart = session.counterpart ?: "?",
                                op = "upload_apk",
                                summary = uploadId,
                                ok = false,
                                detail = result.reason,
                            ),
                        )
                        EnlaceState.history.value = history.load()
                        ack(false, result.reason)
                    }
                }
            }
        }
    }

    /**
     * One binary upload chunk (F3): the frame is
     * `[16 B uploadId][4 B seq, big-endian][data]`. Every outcome is
     * answered with a cumulative `upload_ack` carrying the
     * watermark (`nextSeq`), so the sender can keep a window of
     * chunks in flight instead of stop-and-wait; a duplicate or a
     * gap is answered with the watermark, only a fatal outcome
     * aborts the upload.
     */
    /**
     * fetch_batch streaming (29 Dec 2026): for each prepared file,
     * a fetch_file frame, its binary chunks read with shell
     * identity (windowed by the client's fetch_ack, the upload
     * discipline in reverse), and a fetch_file_end with the
     * SHA-256 of exactly what was sent. A failed file is marked
     * and the batch goes on; the batch ends with fetch_finish.
     */
    private fun streamFetch(
        session: EnlaceListener.Session,
        batchId: String,
        fetches: com.marodriguezd.enlace.executor.FetchStore,
        shellRunner: ShizukuShellRunner,
    ) {
        val batch = fetches.get(batchId)
        if (batch == null) {
            session.send(
                org.json.JSONObject()
                    .put("type", "fetch_finish")
                    .put("batchId", batchId)
                    .put("ok", false)
                    .put("detail", "batch desconocido o ya recogido")
                    .toString(),
            )
            return
        }
        val tracker = FetchAckTracker()
        fetchAcks[batchId] = tracker
        var okCount = 0
        var failCount = 0
        try {
            batch.files.forEachIndexed { index, entry ->
                session.send(
                    org.json.JSONObject()
                        .put("type", "fetch_file")
                        .put("batchId", batchId)
                        .put("index", index)
                        .put("name", entry.name)
                        .put("size", entry.size)
                        .put("ok", entry.ok)
                        .put("detail", entry.detail)
                        .toString(),
                )
                if (!entry.ok) {
                    failCount++
                    return@forEachIndexed
                }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                var offset = 0L
                var sentChunks = 0
                var failure: String? = null
                while (offset < entry.size) {
                    if (sentChunks >= FETCH_WINDOW_CHUNKS &&
                        !tracker.awaitUpto(
                            index,
                            sentChunks - FETCH_WINDOW_CHUNKS + 1,
                            FETCH_ACK_TIMEOUT_MS,
                        )
                    ) {
                        failure = "sin acuse del cliente (timeout)"
                        break
                    }
                    val want = minOf(FETCH_CHUNK_BYTES.toLong(), entry.size - offset).toInt()
                    val data = shellRunner.readChunk(entry.path, offset, want)
                    when {
                        data == null -> {
                            failure = "la ruta shell no responde"
                            break
                        }
                        data.isEmpty() -> {
                            failure = "lectura vacía antes del tamaño declarado"
                            break
                        }
                        else -> {
                            session.sendBinary(data)
                            digest.update(data)
                            offset += data.size
                            sentChunks++
                        }
                    }
                }
                if (failure == null && entry.size == 0L) {
                    // A zero-byte file has no chunks; its hash is the empty hash.
                }
                val ok = failure == null && offset == entry.size
                if (ok) okCount++ else failCount++
                session.send(
                    org.json.JSONObject()
                        .put("type", "fetch_file_end")
                        .put("batchId", batchId)
                        .put("index", index)
                        .put("ok", ok)
                        .put(
                            "sha256",
                            if (ok) digest.digest().joinToString("") { "%02x".format(it) } else "",
                        )
                        .put("detail", failure ?: "")
                        .toString(),
                )
            }
        } finally {
            fetchAcks.remove(batchId)
            fetches.remove(batchId)
            runCatching {
                session.send(
                    org.json.JSONObject()
                        .put("type", "fetch_finish")
                        .put("batchId", batchId)
                        .put("ok", failCount == 0)
                        .put("okCount", okCount)
                        .put("failCount", failCount)
                        .toString(),
                )
            }
            EnlaceState.appendLog(
                "fetch_batch $batchId enviado a ${session.counterpart}: $okCount bien, $failCount mal",
            )
        }
    }

    /** Cumulative per-file ack state for one running fetch batch. */
    private class FetchAckTracker {
        private val lock = Object()
        private var index = -1
        private var upto = 0

        fun onAck(index: Int, upto: Int) {
            synchronized(lock) {
                if (index > this.index) {
                    this.index = index
                    this.upto = upto
                } else if (index == this.index && upto > this.upto) {
                    this.upto = upto
                }
                lock.notifyAll()
            }
        }

        /** True when the client has acked at least [minUpto] chunks of [index]. */
        fun awaitUpto(index: Int, minUpto: Int, timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (true) {
                    if (this.index > index) return true
                    if (this.index == index && this.upto >= minUpto) return true
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) return false
                    lock.wait(remaining)
                }
            }
        }
    }

    private fun handleUploadBinary(
        session: EnlaceListener.Session,
        payload: ByteArray,
        uploads: UploadManager,
        uploadsBySession: java.util.concurrent.ConcurrentHashMap<EnlaceListener.Session, MutableSet<String>>,
    ) {
        if (payload.size < 20) return // cannot even name the upload
        val uploadId = buildString(32) {
            for (i in 0 until 16) append((payload[i].toInt() and 0xFF).toString(16).padStart(2, '0'))
        }
        val seq = ((payload[16].toInt() and 0xFF) shl 24) or
            ((payload[17].toInt() and 0xFF) shl 16) or
            ((payload[18].toInt() and 0xFF) shl 8) or
            (payload[19].toInt() and 0xFF)

        fun ack(ok: Boolean, detail: String, nextSeq: Int?) {
            val json = org.json.JSONObject()
            json.put("type", "upload_ack")
            json.put("uploadId", uploadId)
            json.put("ok", ok)
            json.put("detail", detail)
            if (nextSeq != null) json.put("nextSeq", nextSeq)
            session.send(json.toString())
        }

        when (val result = uploads.writeBinaryChunk(uploadId, seq, payload, 20, payload.size - 20)) {
            is UploadManager.BinaryResult.Written ->
                ack(true, "chunk recibido", result.nextSeq)
            is UploadManager.BinaryResult.Duplicate ->
                ack(true, "chunk ya recibido", result.nextSeq)
            is UploadManager.BinaryResult.Gap ->
                ack(true, "fuera de orden: reenvía desde la marca", result.nextSeq)
            is UploadManager.BinaryResult.Rejected -> {
                uploads.abort(uploadId)
                uploadsBySession[session]?.remove(uploadId)
                ack(false, result.reason + " (subida abortada)", null)
            }
        }
    }

    private fun setListenerState(state: ListenerState, detail: String) {
        val current = EnlaceState.state.value
        if (current.listenerState != state || current.listenerDetail != detail) {
            EnlaceState.state.value = current.copy(
                listenerState = state,
                listenerDetail = detail,
            )
        }
    }

    /** Set in onCreate to the ledger's live queue depth (P2). */
    @Volatile
    private var queueDepthSupplier: () -> Int = { 0 }

    private fun presenceJson(snapshot: PresenceSnapshot): String = Presence.buildJson(
        snapshot = snapshot,
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        appVersion = BuildConfig.VERSION_NAME,
        timestampEpochMs = System.currentTimeMillis(),
        queueDepth = queueDepthSupplier(),
    )

    override fun onDestroy() {
        tickExecutor?.shutdownNow()
        tickExecutor = null
        orderExecutor?.shutdownNow()
        orderExecutor = null
        uploadChunkExecutor?.shutdownNow()
        uploadChunkExecutor = null
        listener?.stop()
        listener = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        EnlaceState.state.value = ServiceState()
        EnlaceState.appendLog("Servicio detenido: todo cortado")
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        EnlaceState.appendLog("Wake lock de pasada activo")
    }

    private fun startForegroundCompat(notification: Notification) {
        // specialUse (28 Dec 2026): the dataSync type's daily quota
        // killed this process on the owner's phone — see the
        // manifest note. A permanent listener is specialUse.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Enlace", NotificationManager.IMPORTANCE_LOW),
        )
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, EnlaceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_enlace)
            .setContentTitle("Link2Agents")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(0, "Detener", stop)
            .build()
    }

    private fun notifyText(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: SecurityException) {
            EnlaceState.appendLog("Sin permiso de notificaciones: ${e.message}")
        }
    }

    companion object {
        const val ACTION_START = "com.marodriguezd.enlace.action.START"
        const val ACTION_STOP = "com.marodriguezd.enlace.action.STOP"
        private const val CHANNEL_ID = "enlace_canal"
        private const val NOTIFICATION_ID = 1001
        private const val PRESENCE_SECONDS = 30L

        /** fetch_batch streaming: chunk, window and ack timeout. */
        private const val FETCH_CHUNK_BYTES = 256 * 1024
        private const val FETCH_WINDOW_CHUNKS = 8
        private const val FETCH_ACK_TIMEOUT_MS = 30_000L
        private const val AUTH_TIMEOUT_MS = 30_000L
        private const val WAKE_LOCK_TAG = "Enlace::PasadaWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        fun start(context: Context) {
            ServiceRunState.setShouldRun(context, true)
            ContextCompat.startForegroundService(
                context,
                Intent(context, EnlaceService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            ServiceRunState.setShouldRun(context, false)
            context.stopService(Intent(context, EnlaceService::class.java))
        }
    }
}
