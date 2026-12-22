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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.marodriguezd.enlace.config.BatteryExemption
import com.marodriguezd.enlace.config.EnlaceConfig
import com.marodriguezd.enlace.config.TokenStore
import com.marodriguezd.enlace.presence.PresenceProbe
import com.marodriguezd.enlace.service.EnlaceService
import com.marodriguezd.enlace.service.EnlaceState
import com.marodriguezd.enlace.ui.EnlaceTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Masks every character of the token field without keeping the clear text on screen. */
private object MaskAllTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText =
        TransformedText(AnnotatedString("•".repeat(text.length)), OffsetMapping.Identity)
}

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Refreshed on every resume: the exemption is granted in system settings. */
    private var batteryExempt by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            EnlaceTheme {
                MainScreen(batteryExempt = batteryExempt)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        batteryExempt = BatteryExemption.isExempt(this)
    }
}

@Composable
private fun MainScreen(batteryExempt: Boolean) {
    val context = LocalContext.current
    val config = remember { EnlaceConfig(context) }
    val tokenStore = remember { TokenStore(context) }
    val serviceState by EnlaceState.state.collectAsState()
    val log by EnlaceState.log.collectAsState()

    var endpoint by remember { mutableStateOf(config.endpoint) }
    var token by remember { mutableStateOf("") }
    var hasToken by remember { mutableStateOf(tokenStore.hasToken()) }
    var keepAwake by remember { mutableStateOf(config.keepAwake) }
    var snapshot by remember { mutableStateOf(PresenceProbe(context).snapshot()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Enlace", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Canal saliente hacia la VM de Astel por Tailscale. " +
                "F1: presencia y latido. El ejecutor Shizuku llega en F2.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Estado", style = MaterialTheme.typography.titleMedium)
                Text("Servicio: ${if (serviceState.running) "activo" else "detenido"}")
                Text("Canal: ${serviceState.channelState} — ${serviceState.channelDetail}")
                val last = serviceState.lastHeartbeatEpochMs
                Text(
                    "Último latido: " +
                        if (last > 0) {
                            SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(last))
                        } else {
                            "—"
                        },
                )
                val lastIn = serviceState.lastInboundEpochMs
                Text(
                    "Última respuesta del servidor: " +
                        if (lastIn > 0) {
                            SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(lastIn))
                        } else {
                            "ninguna en esta conexión"
                        },
                )
                if (serviceState.serverSilent) {
                    Text(
                        "⚠ Servidor en silencio desde hace más de 5 min: " +
                            "se presume parado y se está reconectando.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "Batería ${snapshot.batteryPct}%${if (snapshot.charging) " (cargando)" else ""} · " +
                        "Red ${snapshot.network} · " +
                        "Shizuku ${if (snapshot.shizukuPresent) "presente (${snapshot.shizukuPackage})" else "no detectado"}",
                )
                Text("App en primer plano: ${snapshot.foregroundApp ?: "sin permiso de acceso de uso"}")
                OutlinedButton(onClick = { snapshot = PresenceProbe(context).snapshot() }) {
                    Text("Actualizar presencia")
                }
                if (snapshot.foregroundApp == null) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        },
                    ) {
                        Text("Dar acceso de uso (para ver la app en primer plano)")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Emparejamiento", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it },
                    label = { Text("Endpoint WebSocket de la VM (ws://… por Tailscale)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = {
                        Text(
                            if (hasToken) {
                                "Token de emparejamiento (guardado; escribe solo para cambiarlo)"
                            } else {
                                "Token de emparejamiento (se introduce una vez)"
                            },
                        )
                    },
                    singleLine = true,
                    visualTransformation = MaskAllTransformation,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = keepAwake, onCheckedChange = { keepAwake = it })
                    Text("Mantener despierto durante la pasada (wake lock)")
                }
                Button(
                    onClick = {
                        config.endpoint = endpoint
                        config.keepAwake = keepAwake
                        if (token.isNotBlank()) {
                            tokenStore.save(token)
                            token = ""
                            hasToken = true
                        }
                        EnlaceState.appendLog("Configuración guardada")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Guardar")
                }
                Text(
                    "El token se guarda cifrado con Android Keystore en el " +
                        "almacenamiento privado de la app. Nunca sale del móvil " +
                        "salvo como primer mensaje del canal, hacia la VM.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (batteryExempt) {
                    Text("Batería: exenta de optimización (el sistema no matará el servicio)")
                } else {
                    Text(
                        "Batería: con optimización — el sistema puede matar el " +
                            "servicio entre pasadas.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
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
                onClick = { EnlaceService.start(context) },
                enabled = !serviceState.running,
                modifier = Modifier.weight(1f),
            ) { Text("Iniciar servicio") }
            OutlinedButton(
                onClick = { EnlaceService.stop(context) },
                enabled = serviceState.running,
                modifier = Modifier.weight(1f),
            ) { Text("Detener (parada total)") }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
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
}
