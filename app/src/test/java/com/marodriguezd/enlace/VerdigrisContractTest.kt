package com.marodriguezd.enlace

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.marodriguezd.enlace.ui.EnlaceDarkColorScheme
import com.marodriguezd.enlace.ui.EnlaceSquircleShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * La identidad Verdigrís, fijada como contrato: los valores del
 * esquema oscuro son los muestreados del render real de Mountain
 * (tabla en `~/workspace/zen-120/verdigris-sample.md`). Si alguien
 * toca un token, este test lo dice antes de que la pantalla lo
 * enseñe.
 */
class VerdigrisContractTest {

    @Test
    fun `el fondo y las superficies son los de Mountain`() {
        assertEquals(Color(0xFF11131A), EnlaceDarkColorScheme.background)
        assertEquals(Color(0xFF11131A), EnlaceDarkColorScheme.surface)
        assertEquals(Color(0xFF1A1B23), EnlaceDarkColorScheme.surfaceContainerLow)
        assertEquals(Color(0xFF24282B), EnlaceDarkColorScheme.surfaceContainerHigh)
        assertEquals(Color(0xFF33343C), EnlaceDarkColorScheme.surfaceContainerHighest)
    }

    @Test
    fun `los acentos son el verde, la menta y el naranja muestreados`() {
        assertEquals(Color(0xFFA5D48B), EnlaceDarkColorScheme.primary)
        assertEquals(Color(0xFF123802), EnlaceDarkColorScheme.onPrimary)
        assertEquals(Color(0xFF85D7AE), EnlaceDarkColorScheme.secondary)
        assertEquals(Color(0xFFFFB86A), EnlaceDarkColorScheme.tertiary)
        assertEquals(Color(0xFFC4C5D6), EnlaceDarkColorScheme.onSurfaceVariant)
        assertEquals(Color(0xFF545560), EnlaceDarkColorScheme.outline)
    }

    @Test
    fun `el squircle se identifica por su radio`() {
        assertEquals(EnlaceSquircleShape(16.dp), EnlaceSquircleShape(16.dp))
        assertNotEquals(EnlaceSquircleShape(16.dp), EnlaceSquircleShape(26.dp))
    }
}
