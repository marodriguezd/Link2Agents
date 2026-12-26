package com.marodriguezd.enlace.executor

import org.json.JSONArray
import org.json.JSONObject

/**
 * The timed input sequence behind `input_sequence` — blind driving
 * (26 Dec 2026, Miguel's principle after the EverTranslator battery:
 * intermediate captures compete for the same image pipe as the app
 * under test and can starve it, so a measured or diagnosed flow is
 * driven with injected input and ZERO captures until one final
 * read). This object is only the parser: it turns the `steps` JSON
 * into validated steps or one error text. Execution lives in
 * [Executor], reusing the same shell commands as `tap_input` and
 * `swipe_input`.
 *
 * Steps are only the Shizuku input family plus waits:
 * `{"do":"tap_input","x":…,"y":…}`,
 * `{"do":"swipe_input","x1":…,"y1":…,"x2":…,"y2":…,"durationMs":…}`,
 * `{"do":"wait","ms":…}`. Keys and accessibility gestures stay out —
 * they are the other gate, and mixing gates inside one batch would
 * muddy the op; if real use asks for them inside a sequence, that
 * enters as its own increment.
 */
object InputSequence {

    /** Steps per sequence: a batch, not a program. */
    const val MAX_STEPS = 50

    /** One wait's cap; longer pauses are the agent's own business
     *  between orders. */
    const val MAX_WAIT_MS = 30_000L

    /** Total waits cap: with the client's 180 s order timeout this
     *  leaves room for the steps' commands and the final capture. */
    const val MAX_TOTAL_WAIT_MS = 120_000L

    const val DEFAULT_SWIPE_MS = 300L
    const val MIN_SWIPE_MS = 50L
    const val MAX_SWIPE_MS = 5_000L

    sealed interface Step {
        data class Tap(val x: Int, val y: Int) : Step

        data class Swipe(
            val x1: Int,
            val y1: Int,
            val x2: Int,
            val y2: Int,
            val durationMs: Long,
        ) : Step

        data class Wait(val ms: Long) : Step
    }

    /** One parse outcome: [steps] or [error], never both. */
    class Parsed(val steps: List<Step>?, val error: String?)

    fun label(step: Step): String = when (step) {
        is Step.Tap -> "tap_input"
        is Step.Swipe -> "swipe_input"
        is Step.Wait -> "wait"
    }

    /**
     * Parses and validates [raw] (the `steps` arg: a JSON array in a
     * string, since order args are flat). [coordinate] is the
     * executor's own coordinate check (catalog cap + real screen
     * size), so a step's coordinates face exactly the rails of the
     * standalone ops.
     */
    fun parse(
        raw: String,
        coordinate: (Map<String, String>, String, Boolean) -> Int?,
    ): Parsed {
        val array = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return Parsed(null, "steps no es un array JSON válido")
        }
        if (array.length() == 0) {
            return Parsed(null, "secuencia vacía: steps no trae pasos")
        }
        if (array.length() > MAX_STEPS) {
            return Parsed(
                null,
                "secuencia demasiado larga: ${array.length()} pasos (máx $MAX_STEPS)",
            )
        }
        val steps = mutableListOf<Step>()
        var totalWaitMs = 0L
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
                ?: return Parsed(null, "paso ${i + 1}: no es un objeto JSON")
            val fields = fieldsOf(obj)
            when (val kind = fields["do"]) {
                "tap_input" -> {
                    val x = coordinate(fields, "x", true)
                        ?: return invalidCoordinate(i, kind)
                    val y = coordinate(fields, "y", false)
                        ?: return invalidCoordinate(i, kind)
                    steps += Step.Tap(x, y)
                }
                "swipe_input" -> {
                    val x1 = coordinate(fields, "x1", true)
                        ?: return invalidCoordinate(i, kind)
                    val y1 = coordinate(fields, "y1", false)
                        ?: return invalidCoordinate(i, kind)
                    val x2 = coordinate(fields, "x2", true)
                        ?: return invalidCoordinate(i, kind)
                    val y2 = coordinate(fields, "y2", false)
                        ?: return invalidCoordinate(i, kind)
                    val duration = fields["durationMs"]?.toLongOrNull() ?: DEFAULT_SWIPE_MS
                    if (duration !in MIN_SWIPE_MS..MAX_SWIPE_MS) {
                        return Parsed(
                            null,
                            "paso ${i + 1} (swipe_input): durationMs fuera de rango " +
                                "($MIN_SWIPE_MS–$MAX_SWIPE_MS): $duration",
                        )
                    }
                    steps += Step.Swipe(x1, y1, x2, y2, duration)
                }
                "wait" -> {
                    val ms = fields["ms"]?.toLongOrNull()
                        ?: return Parsed(null, "paso ${i + 1} (wait): ms no válido")
                    if (ms !in 0..MAX_WAIT_MS) {
                        return Parsed(
                            null,
                            "paso ${i + 1} (wait): ms fuera de rango (0–$MAX_WAIT_MS): $ms",
                        )
                    }
                    totalWaitMs += ms
                    if (totalWaitMs > MAX_TOTAL_WAIT_MS) {
                        return Parsed(
                            null,
                            "suma de esperas por encima del tope: " +
                                "$totalWaitMs ms (máx $MAX_TOTAL_WAIT_MS)",
                        )
                    }
                    steps += Step.Wait(ms)
                }
                else -> return Parsed(
                    null,
                    "paso ${i + 1}: do fuera de la lista (tap_input, swipe_input, wait): $kind",
                )
            }
        }
        return Parsed(steps, null)
    }

    private fun invalidCoordinate(index: Int, kind: String): Parsed =
        Parsed(null, "paso ${index + 1} ($kind): coordenada no válida o fuera de pantalla")

    private fun fieldsOf(obj: JSONObject): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            fields[key] = obj.optString(key)
        }
        return fields
    }
}
