package com.marodriguezd.enlace.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * La tarjeta de Enlace con la receta de cristal de la casa en su
 * acabado en flujo: el tinte como escalón tonal opaco
 * (`surfaceContainerLow` — #1A1B23 sobre el fondo #11131A en
 * oscuro), la forma squircle mediana y el filete de 1 dp al 16 %
 * del contenido. Es el lenguaje en flujo que Mountain renderiza:
 * las tarjetas se separan por tono, sin sombras.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier,
        shape = EnlaceSquircleMedium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.onSurface.copy(alpha = GLASS_EDGE_ALPHA),
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            content = content,
        )
    }
}

private const val GLASS_EDGE_ALPHA: Float = 0.16f
