package com.marodriguezd.enlace.executor

import org.json.JSONObject

/** One order frame from an authenticated counterpart (docs/PROTOCOL.md). */
data class Order(
    val id: String,
    val op: String,
    val args: Map<String, String>,
) {
    companion object {
        /** Parses an order frame; null when it is not a well-formed order. */
        fun parse(frame: JSONObject): Order? {
            if (frame.optString("type") != "order") return null
            val id = frame.optString("id")
            val op = frame.optString("op")
            if (id.isBlank() || op.isBlank()) return null
            val argsJson = frame.optJSONObject("args") ?: JSONObject()
            val args = mutableMapOf<String, String>()
            val keys = argsJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                args[key] = argsJson.optString(key)
            }
            return Order(id, op, args)
        }
    }
}

/** The result frame the app always answers with. */
data class OrderResult(
    val id: String,
    val ok: Boolean,
    val detail: String,
    val output: String = "",
    /** The command id (queue design, P2), echoed so clients correlate by it. */
    val cmd: String = "",
    /** True when this result was replayed from the ledger, not executed. */
    val deduped: Boolean = false,
) {
    fun toJson(): String {
        val json = JSONObject()
        json.put("type", "result")
        json.put("id", id)
        json.put("ok", ok)
        json.put("detail", detail)
        if (output.isNotEmpty()) json.put("output", output)
        if (cmd.isNotEmpty()) json.put("cmd", cmd)
        if (deduped) json.put("deduped", true)
        return json.toString()
    }
}
