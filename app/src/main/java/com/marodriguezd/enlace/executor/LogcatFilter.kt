package com.marodriguezd.enlace.executor

/**
 * Package filtering for the `logcat` operation's dump: pure logic,
 * unit-tested. The crash buffer is filtered by whole crash records
 * — a native backtrace's frames do not repeat the process name, so
 * line-by-line filtering would shred the very evidence being
 * collected; a record is kept when any of its lines names the
 * package. The main buffer is filtered line by line: its relevant
 * lines (FATAL EXCEPTION headers, `Process:` lines, the app's own
 * class names in stack traces) do name the package. Either way the
 * result keeps the LAST [maxLines] lines: the newest evidence.
 */
object LogcatFilter {

    private const val RECORD_START = "--------- beginning of"

    fun filter(raw: String, packageName: String, buffer: String, maxLines: Int): String {
        val lines = raw.lines()
        val kept = if (buffer == "crash") {
            filterRecords(lines, packageName)
        } else {
            lines.filter { it.contains(packageName) }
        }
        return kept.takeLast(maxLines).joinToString("\n")
    }

    private fun filterRecords(lines: List<String>, packageName: String): List<String> {
        val kept = mutableListOf<String>()
        var record = mutableListOf<String>()
        fun flush() {
            if (record.any { it.contains(packageName) }) {
                kept += record
            }
            record = mutableListOf()
        }
        for (line in lines) {
            if (line.startsWith(RECORD_START) && record.isNotEmpty()) {
                flush()
            }
            record += line
        }
        flush()
        return kept
    }
}
