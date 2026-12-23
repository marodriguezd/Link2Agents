package com.marodriguezd.enlace.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import com.marodriguezd.enlace.executor.OperationHistory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Self-report of the process's previous exits (piece born from the
 * crash of 23 Dec 2026, ~01:58, which left no trace in the history:
 * no order crossed it, so nothing recorded it).
 *
 * On service start, the app's own historical exit reasons
 * ([ActivityManager.getHistoricalProcessExitReasons], API 30+, no
 * permission needed for the own package) are read; every exit newer
 * than the persisted marker is appended to the visible history as an
 * `exit_report` entry with its reason, time and description. The
 * next crash explains itself in the Registro instead of vanishing.
 */
object ExitReporter {

    /** One historical exit, reduced to what the report needs. */
    data class ExitRecord(
        val timestampMs: Long,
        val reason: Int,
        val description: String?,
    )

    private const val PREFS = "enlace_exit_report"
    private const val KEY_LAST_MS = "last_recorded_ms"

    /** The exits not yet recorded, oldest first. Pure; unit-tested. */
    fun selectNew(records: List<ExitRecord>, lastRecordedMs: Long): List<ExitRecord> =
        records.filter { it.timestampMs > lastRecordedMs }.sortedBy { it.timestampMs }

    /** Spanish label for an [ApplicationExitInfo] reason code. Pure; unit-tested. */
    fun reasonLabel(reason: Int): String = when (reason) {
        1 -> "salida propia (exit)"
        2 -> "muerto por señal"
        3 -> "memoria baja (el sistema lo mató)"
        4 -> "CRASH (excepción no capturada)"
        5 -> "CRASH nativo"
        6 -> "ANR (la app no respondía)"
        7 -> "fallo de inicialización"
        8 -> "cambio de permisos"
        9 -> "uso excesivo de recursos"
        10 -> "a petición del usuario"
        11 -> "detenido por el usuario (forzar detención)"
        12 -> "murió una dependencia"
        14 -> "congelado por el sistema (freezer)"
        15 -> "cambio de estado del paquete"
        16 -> "paquete actualizado"
        else -> "otro motivo (código $reason)"
    }

    /**
     * Records every not-yet-recorded exit into [history] and advances
     * the marker. Best effort: any failure is swallowed — a diagnostic
     * must never take the service down.
     */
    fun report(context: Context, history: OperationHistory) {
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val am = context.getSystemService(ActivityManager::class.java) ?: return
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (exits.isEmpty()) return
            val records = exits.map {
                ExitRecord(it.timestamp, it.reason, it.description)
            }
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val fresh = selectNew(records, prefs.getLong(KEY_LAST_MS, 0L))
            if (fresh.isEmpty()) return
            val format = SimpleDateFormat("dd MMM HH:mm:ss", Locale("es"))
            fresh.forEach { exit ->
                history.record(
                    OperationHistory.Entry(
                        timestampMs = System.currentTimeMillis(),
                        counterpart = "sistema",
                        op = "exit_report",
                        summary = "salida anterior del proceso",
                        ok = false,
                        detail = buildString {
                            append(reasonLabel(exit.reason))
                            append(" · ")
                            append(format.format(Date(exit.timestampMs)))
                            exit.description?.takeIf { it.isNotBlank() }?.let {
                                append(" · ")
                                append(it)
                            }
                        },
                    ),
                )
            }
            prefs.edit { putLong(KEY_LAST_MS, fresh.maxOf { it.timestampMs }) }
        }
    }
}
