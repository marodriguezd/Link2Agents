package com.marodriguezd.enlace

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.marodriguezd.enlace.accessibility.AccessibilityStatus
import com.marodriguezd.enlace.config.BatteryExemption
import com.marodriguezd.enlace.config.CounterpartStore
import com.marodriguezd.enlace.config.EnlaceConfig
import com.marodriguezd.enlace.presence.PresenceProbe
import com.marodriguezd.enlace.presence.PresenceSnapshot
import com.marodriguezd.enlace.service.EnlaceService
import com.marodriguezd.enlace.service.EnlaceState
import com.marodriguezd.enlace.ui.EnlaceSquircleSmall
import com.marodriguezd.enlace.ui.EnlaceTheme
import com.marodriguezd.enlace.ui.GlassCard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Refreshed on every resume: the exemption is granted in system settings. */
    private var batteryExempt by mutableStateOf(false)

    /** Refreshed on resume and when Shizuku answers a permission request. */
    private var shizukuReady by mutableStateOf(false)

    /** Refreshed on resume: accessibility is enabled in system settings. */
    private var accessibilityState by mutableStateOf(AccessibilityStatus.State.NOT_ENABLED)

    /**
     * Refreshed on create, on resume and from the screen's own
     * «Actualizar presencia» button. It used to live in the
     * composable's `remember`, taken once at first composition:
     * granting usage access in Settings and coming back repainted
     * nothing (the presence data was already right; the label was
     * stale) — caught by the owner on device, 23 Dec 2026.
     */
    private var presenceSnapshot by mutableStateOf<PresenceSnapshot?>(null)

    private val shizukuPermissionListener =
        rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, _ ->
            shizukuReady = com.marodriguezd.enlace.config.ShizukuGate.isReady()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        runCatching {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        }
        presenceSnapshot = PresenceProbe(this).snapshot()
        setContent {
            EnlaceTheme {
                // La pantalla pinta su fondo y su color de contenido
                // con una Surface raíz: sin ella, la cabecera caía al
                // fondo de ventana del tema XML (#303030) con el
                // color de contenido por defecto (negro) — cazado en
                // la captura del A059 al instalar la piel, 22 dic.
                androidx.compose.material3.Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    MainScreen(
                        batteryExempt = batteryExempt,
                        shizukuReady = shizukuReady,
                        accessibilityState = accessibilityState,
                        presenceSnapshot = presenceSnapshot,
                        onRefreshPresence = {
                            presenceSnapshot = PresenceProbe(this@MainActivity).snapshot()
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        batteryExempt = BatteryExemption.isExempt(this)
        shizukuReady = com.marodriguezd.enlace.config.ShizukuGate.isReady()
        accessibilityState = AccessibilityStatus.current(this)
        presenceSnapshot = PresenceProbe(this).snapshot()
    }

    override fun onDestroy() {
        runCatching {
            rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        }
        super.onDestroy()
    }
}

private fun formatTime(epochMs: Long): String =
    if (epochMs > 0) {
        SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(epochMs))
    } else {
        "—"
    }

@Composable
private fun MainScreen(
    batteryExempt: Boolean,
    shizukuReady: Boolean,
    accessibilityState: AccessibilityStatus.State,
    presenceSnapshot: PresenceSnapshot?,
    onRefreshPresence: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val config = remember { EnlaceConfig(context) }
    val counterpartStore = remember { CounterpartStore(context) }
    val serviceState by EnlaceState.state.collectAsState()
    val log by EnlaceState.log.collectAsState()
    val history by EnlaceState.history.collectAsState()
    remember {
        // Show the persisted history even before the service starts.
        if (EnlaceState.history.value.isEmpty()) {
            EnlaceState.history.value = com.marodriguezd.enlace.executor.OperationHistory(
                java.io.File(context.filesDir, com.marodriguezd.enlace.executor.OperationHistory.FILE_NAME),
            ).load()
        }
        true
    }

    var keepAwake by remember { mutableStateOf(config.keepAwake) }
    val snapshot = presenceSnapshot ?: PresenceProbe(context).snapshot()
    var counterparts by remember { mutableStateOf(counterpartStore.names()) }
    var newName by remember { mutableStateOf("") }
    var justCreated by remember { mutableStateOf<Pair<String, String>?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Link2Agents", style = MaterialTheme.typography.headlineMedium)
        Text(
            "El endpoint del canal vive en este teléfono: Link2Agents escucha " +
                "solo en su dirección Tailscale y El agente se conecta desde su " +
                "VM. El ejecutor (Shizuku y accesibilidad) opera por el " +
                "canal — instalar, lanzar, permisos, shell y pantalla — y " +
                "todo queda en el historial visible.",
            style = MaterialTheme.typography.bodyMedium,
        )

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Estado", style = MaterialTheme.typography.titleMedium)
                Text("Servicio: ${if (serviceState.running) "activo" else "detenido"}")
                Text(
                    "Oyente: ${serviceState.listenerState} — ${serviceState.listenerDetail}",
                    // Piece B: «sin Tailscale» is an owner warning, not
                    // one more status line — error color, like the
                    // accessibility warnings below.
                    color = if (
                        serviceState.listenerState ==
                        com.marodriguezd.enlace.channel.ListenerState.NO_TAILNET
                    ) {
                        MaterialTheme.colorScheme.error
                    } else {
                        androidx.compose.ui.graphics.Color.Unspecified
                    },
                )
                Text(
                    "Contrapartes conectadas: " +
                        serviceState.connectedCounterparts.ifEmpty { listOf("ninguna") }
                            .joinToString(", "),
                )
                Text("Última presencia: ${formatTime(serviceState.lastPresenceEpochMs)}")
                Text(
                    "Último frame de una contraparte: " +
                        if (serviceState.lastInboundEpochMs > 0) {
                            formatTime(serviceState.lastInboundEpochMs)
                        } else {
                            "ninguno en esta sesión"
                        },
                )
                if (serviceState.clientSilent) {
                    Text(
                        "⚠ La contraparte conectada lleva más de 5 min en " +
                            "silencio: se presume parada.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "Batería ${snapshot.batteryPct}%${if (snapshot.charging) " (cargando)" else ""} · " +
                        "Red ${snapshot.network} · " +
                        "Shizuku ${if (snapshot.shizukuPresent) "presente (${snapshot.shizukuPackage})" else "no detectado"}",
                )
                if (shizukuReady) {
                    Text("Shizuku: concedido (el ejecutor puede operar)")
                } else {
                    Text(
                        "Shizuku: sin conceder — el ejecutor rechazará las órdenes.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        shape = EnlaceSquircleSmall,
                        onClick = {
                            com.marodriguezd.enlace.config.ShizukuGate.requestPermission()
                        },
                    ) {
                        Text("Conceder Shizuku a Enlace")
                    }
                }
                when (accessibilityState) {
                    AccessibilityStatus.State.CONNECTED ->
                        Text("Accesibilidad: activa (segunda vía de pantalla disponible)")
                    AccessibilityStatus.State.ENABLED_NOT_CONNECTED -> {
                        Text(
                            "Accesibilidad: activada en Ajustes, pero el servicio no está " +
                                "conectado — tras un cierre inesperado el sistema no lo " +
                                "revincula solo. Desactívala y vuelve a activarla en Ajustes.",
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            shape = EnlaceSquircleSmall,
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                        ) {
                            Text("Abrir Ajustes de accesibilidad")
                        }
                    }
                    AccessibilityStatus.State.NOT_ENABLED -> {
                        Text(
                            "Accesibilidad: sin activar — la pantalla no se puede ver ni tocar por el canal.",
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            shape = EnlaceSquircleSmall,
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                        ) {
                            Text("Activar el servicio de accesibilidad de Enlace")
                        }
                    }
                }
                Text("App en primer plano: ${snapshot.foregroundApp ?: "sin permiso de acceso de uso"}")
                OutlinedButton(onClick = onRefreshPresence) {
                    Text("Actualizar presencia")
                }
                if (snapshot.foregroundApp == null) {
                    OutlinedButton(
                        shape = EnlaceSquircleSmall,
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        },
                    ) {
                        Text("Dar acceso de uso (para ver la app en primer plano)")
                    }
                }
            }
        }

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Contrapartes", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Cada contraparte tiene su propio token, revocable por " +
                        "separado. El token se guarda cifrado con Android " +
                        "Keystore; cópialo una vez al extremo de la contraparte.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (counterparts.isEmpty()) {
                    Text("Todavía no hay contrapartes: crea la de tu agente para abrir el canal.")
                }
                counterparts.forEach { name ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(name, modifier = Modifier.weight(1f))
                        OutlinedButton(
                            shape = EnlaceSquircleSmall,
                            onClick = {
                                counterpartStore.tokenOf(name)?.let {
                                    clipboard.setText(AnnotatedString(it))
                                }
                            },
                        ) { Text("Copiar token") }
                        OutlinedButton(
                            shape = EnlaceSquircleSmall,
                            onClick = {
                                counterpartStore.revoke(name)
                                counterparts = counterpartStore.names()
                                if (justCreated?.first == name) justCreated = null
                                EnlaceState.appendLog("Contraparte revocada: $name")
                            },
                        ) { Text("Revocar") }
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Nombre de la nueva contraparte (p. ej. VM del agente)") },
                    singleLine = true,
                    shape = EnlaceSquircleSmall,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    shape = EnlaceSquircleSmall,
                    onClick = {
                        val name = newName.trim()
                        val token = counterpartStore.create(name)
                        counterparts = counterpartStore.names()
                        justCreated = name to token
                        newName = ""
                        EnlaceState.appendLog("Contraparte creada: $name")
                    },
                    enabled = newName.isNotBlank() && newName.trim() !in counterparts,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Crear contraparte")
                }
                justCreated?.let { (name, token) ->
                    Text("Token de «$name» (cópialo al extremo de tu agente):")
                    Text(token, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            shape = EnlaceSquircleSmall,
                            onClick = { clipboard.setText(AnnotatedString(token)) },
                        ) { Text("Copiar") }
                        OutlinedButton(onClick = { justCreated = null }) {
                            Text("Ocultar")
                        }
                    }
                }
            }
        }

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Ajustes", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = keepAwake,
                        onCheckedChange = {
                            keepAwake = it
                            config.keepAwake = it
                        },
                    )
                    Text("Mantener despierto durante la pasada (wake lock)")
                }
                if (batteryExempt) {
                    Text("Batería: exenta de optimización (el sistema no matará el servicio)")
                } else {
                    Text(
                        "Batería: con optimización — el sistema puede matar el " +
                            "servicio entre pasadas.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        shape = EnlaceSquircleSmall,
                        onClick = {
                            context.startActivity(BatteryExemption.requestIntent(context))
                        },
                    ) {
                        Text("Eximir de la optimización de batería")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                shape = EnlaceSquircleSmall,
                onClick = { EnlaceService.start(context) },
                enabled = !serviceState.running,
                modifier = Modifier.weight(1f),
            ) { Text("Iniciar servicio") }
            OutlinedButton(
                shape = EnlaceSquircleSmall,
                onClick = { EnlaceService.stop(context) },
                enabled = serviceState.running,
                modifier = Modifier.weight(1f),
            ) { Text("Detener (parada total)") }
        }

        HistorialCard(history = history)

        RegistroCard(log = log)
    }
}

@Composable
internal fun HistorialCard(
    history: List<com.marodriguezd.enlace.executor.OperationHistory.Entry>,
    modifier: Modifier = Modifier,
) {
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Historial de operaciones", style = MaterialTheme.typography.titleMedium)
            if (history.isEmpty()) {
                Text("Sin operaciones todavía: aquí quedará todo lo que el agente haga en el móvil.")
            } else {
                history.asReversed().take(30).forEach { entry ->
                    Text(
                        "${formatTime(entry.timestampMs)} · ${entry.counterpart} · " +
                            "${entry.op} ${entry.summary} → " +
                            com.marodriguezd.enlace.executor.historyEntryLabel(entry) +
                            " · ${entry.detail}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
internal fun RegistroCard(log: List<String>, modifier: Modifier = Modifier) {
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Registro", style = MaterialTheme.typography.titleMedium)
            if (log.isEmpty()) {
                Text("Sin actividad todavía.")
            } else {
                log.asReversed().forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
