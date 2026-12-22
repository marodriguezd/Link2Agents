package com.marodriguezd.enlace.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.marodriguezd.enlace.HistorialCard
import com.marodriguezd.enlace.RegistroCard
import com.marodriguezd.enlace.executor.OperationHistory

/**
 * El catálogo @Preview de Enlace: renders reales de sus piezas con
 * el tema de la casa aplicado (estándar visual de la flota — las
 * decisiones de interfaz se toman sobre el render, no sobre
 * maquetas). La pantalla es una sola y mínima; el catálogo cubre
 * su cabecera con las tarjetas de estado, el historial con sus
 * tres etiquetas y el registro, en oscuro (el esquema muestreado)
 * y en claro (el derivado).
 */

@Composable
private fun SampleScreen(dark: Boolean) {
    EnlaceTheme(darkTheme = dark) {
        Column(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.background)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Link2Agents", style = MaterialTheme.typography.headlineMedium)
            Text(
                "El endpoint del canal vive en este teléfono: Link2Agents escucha " +
                    "solo en su dirección Tailscale y El agente se conecta desde su VM.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Estado", style = MaterialTheme.typography.titleMedium)
                    Text("Servicio: activo")
                    Text("Oyente: escuchando — 100.64.0.10:8787")
                    Text("Contrapartes conectadas: agent-vm")
                    Text("Shizuku: concedido (el ejecutor puede operar)")
                    Text("Accesibilidad: activa (segunda vía de pantalla disponible)")
                }
            }
            OutlinedTextField(
                value = "VM del agente",
                onValueChange = {},
                label = { Text("Nombre de la nueva contraparte") },
                singleLine = true,
                shape = EnlaceSquircleSmall,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {},
                shape = EnlaceSquircleSmall,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Crear contraparte") }
            OutlinedButton(
                onClick = {},
                shape = EnlaceSquircleSmall,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Detener (parada total)") }
        }
    }
}

@Preview(name = "Pantalla · oscuro", showBackground = true, backgroundColor = 0xFF11131A)
@Composable
private fun ScreenDarkPreview() = SampleScreen(dark = true)

@Preview(name = "Pantalla · claro", showBackground = true, backgroundColor = 0xFFF4F6F0)
@Composable
private fun ScreenLightPreview() = SampleScreen(dark = false)

private fun sampleEntry(
    op: String,
    summary: String,
    ok: Boolean,
    detail: String,
    status: String,
    minute: Int,
) = OperationHistory.Entry(
    timestampMs = 1_767_000_000_000L + minute * 60_000L,
    counterpart = "agent-vm",
    op = op,
    summary = summary,
    ok = ok,
    detail = detail,
    status = status,
)

@Preview(name = "Historial · oscuro", showBackground = true, backgroundColor = 0xFF11131A)
@Composable
private fun HistoryDarkPreview() {
    EnlaceTheme(darkTheme = true) {
        HistorialCard(
            history = listOf(
                sampleEntry(
                    "ping", "", ok = true, "pong (shizuku: listo)",
                    OperationHistory.STATUS_FINAL, 1,
                ),
                sampleEntry(
                    "install_from_path", "package=crossedarts.apk", ok = true,
                    "instalado", OperationHistory.STATUS_FINAL, 2,
                ),
                sampleEntry(
                    "launch_app", "package=com.marodriguezd.zen", ok = false,
                    "aceptado en cola", OperationHistory.STATUS_ACCEPTED, 3,
                ),
                sampleEntry(
                    "grant_permission", "package=com.marodriguezd.zen", ok = false,
                    "permiso no concedible", OperationHistory.STATUS_FINAL, 4,
                ),
            ),
        )
    }
}

@Preview(name = "Registro · oscuro", showBackground = true, backgroundColor = 0xFF11131A)
@Composable
private fun LogDarkPreview() {
    EnlaceTheme(darkTheme = true) {
        RegistroCard(
            log = listOf(
                "14:02:11 Contraparte conectada: agent-vm (100.64.0.20)",
                "14:02:41 Presencia enviada (1 sesión)",
                "14:03:05 Orden install_from_path de agent-vm: OK — instalado",
            ),
        )
    }
}
