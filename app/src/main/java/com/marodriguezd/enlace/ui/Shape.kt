package com.marodriguezd.enlace.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign

/**
 * El squircle de la casa: un rectángulo redondeado cuyas esquinas
 * siguen una superelipse de exponente 4 en vez de un círculo — las
 * esquinas son más llenas y los lados más largos. Es la forma que
 * Mountain renderiza y que Aura ya implementa en Compose; aquí va
 * la misma construcción (muestreo del arco sobre la API `Path`),
 * adaptada al paquete de Enlace.
 *
 * Regla de la casa: todo lo clicable lleva squircle exacto; las
 * cápsulas quedan solo para elementos visuales únicos (la pista
 * del interruptor, p. ej.).
 */
class EnlaceSquircleShape(private val cornerRadius: Dp) : Shape {

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val radius = min(
            with(density) { cornerRadius.toPx() },
            min(size.width, size.height) / 2f,
        )
        return Outline.Generic(squirclePath(size, radius))
    }

    override fun equals(other: Any?): Boolean =
        other is EnlaceSquircleShape && other.cornerRadius == cornerRadius

    override fun hashCode(): Int = cornerRadius.hashCode()

    override fun toString(): String = "EnlaceSquircleShape(cornerRadius=$cornerRadius)"

    private fun squirclePath(size: Size, radius: Float): Path {
        val width = size.width
        val height = size.height
        val path = Path()
        if (radius <= 0f) {
            path.addRect(size.toRect())
            return path
        }
        path.moveTo(radius, 0f)
        path.lineTo(width - radius, 0f)
        cornerArc(path, centerX = width - radius, centerY = radius, fromDeg = -90f, radius = radius)
        path.lineTo(width, height - radius)
        cornerArc(path, centerX = width - radius, centerY = height - radius, fromDeg = 0f, radius = radius)
        path.lineTo(radius, height)
        cornerArc(path, centerX = radius, centerY = height - radius, fromDeg = 90f, radius = radius)
        path.lineTo(0f, radius)
        cornerArc(path, centerX = radius, centerY = radius, fromDeg = 180f, radius = radius)
        path.close()
        return path
    }

    private fun cornerArc(
        path: Path,
        centerX: Float,
        centerY: Float,
        fromDeg: Float,
        radius: Float,
    ) {
        for (step in 1..ARC_SEGMENTS) {
            val theta = Math.toRadians((fromDeg + 90f * step / ARC_SEGMENTS).toDouble())
            val cos = Math.cos(theta).toFloat()
            val sin = Math.sin(theta).toFloat()
            path.lineTo(
                centerX + radius * sign(cos) * abs(cos).pow(SUPERELLIPSE_EXPONENT),
                centerY + radius * sign(sin) * abs(sin).pow(SUPERELLIPSE_EXPONENT),
            )
        }
    }

    private companion object {
        /** 2/n para la superelipse de exponente 4. */
        const val SUPERELLIPSE_EXPONENT: Float = 0.5f
        const val ARC_SEGMENTS: Int = 12
    }
}

/** Botones, campos y piezas pequeñas clicables. */
val EnlaceSquircleSmall: EnlaceSquircleShape = EnlaceSquircleShape(16.dp)

/** Tarjetas y paneles en flujo. */
val EnlaceSquircleMedium: EnlaceSquircleShape = EnlaceSquircleShape(18.dp)

/** El mobiliario de cristal (rango de la receta de la casa: 24–28 dp). */
val EnlaceSquircleLarge: EnlaceSquircleShape = EnlaceSquircleShape(26.dp)

// Nota: la escala `Shapes` de Material 3 solo admite formas basadas
// en esquinas (RoundedCornerShape), no el squircle de la casa —
// por eso, como en Aura, cada componente recibe su forma
// explícitamente (tarjetas: Medium, clicables: Small). La casa no
// tiene botones cápsula, que es la forma por defecto de M3.
