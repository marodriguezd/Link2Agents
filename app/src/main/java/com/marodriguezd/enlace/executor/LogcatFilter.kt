package com.marodriguezd.enlace.executor

/**
 * Package filtering for the `logcat` operation's dump: pure logic,
 * unit-tested. The crash buffer is filtered by whole crash records
 * — a native backtrace's frames do not repeat the process name, so
 * line-by-line filtering would shred the very evidence being
 * collected; a record is kept when any of its lines names the
 * package. The main buffer is filtered by package AND by process
 * id: an app's own log lines carry its tags (`LiteRtLlmBridge`,
 * `PostProcessor`, …), not its package name, so a substring-only
 * filter silently drops exactly the lines a measurement pass is
 * reading the buffer for (Aura's M5 probes, 26–27 Dec 2026). The
 * executor resolves the package's live pids from the process
 * table ([pidsOf]) and the filter keeps a threadtime header whose
 * pid is in that set; continuation lines of a kept entry follow
 * it, and any line naming the package is kept as before. The
 * kept sequence before the line cap is a superset of the
 * substring-only filter's; the cap then keeps the newest
 * [maxLines] of that union («newest evidence wins» is the
 * filter's long-standing contract), so a package-named line can
 * be displaced by newer pid-matched lines (critic finding F1).
 * Caveat, by construction: the pid set is resolved live, so lines
 * from a dead incarnation of the app (an older pid) are only
 * caught when they name the package — post-mortem evidence lives
 * in the crash buffer and the tombstones. Either way the result
 * keeps the LAST [maxLines] lines: the newest evidence.
 */
object LogcatFilter {

    private const val RECORD_START = "--------- beginning of"

    /**
     * threadtime header: `MM-DD HH:MM:SS.mmm  PID  TID LEVEL …`.
     * The year prefix some Android builds emit (`YYYY-MM-DD …`)
     * is optional in the pattern: missing it would silently void
     * the pid matching on such a device (critic finding F3).
     */
    private val HEADER = Regex("""^(?:\d{4}-)?\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+(\d+)\s+\d+\s""")

    fun filter(
        raw: String,
        packageName: String,
        buffer: String,
        maxLines: Int,
        pids: Set<Int> = emptySet(),
    ): String {
        val lines = raw.lines()
        val kept = if (buffer == "crash") {
            filterRecords(lines, packageName)
        } else {
            filterMain(lines, packageName, pids)
        }
        return kept.takeLast(maxLines).joinToString("\n")
    }

    /**
     * The package's live process ids out of a `ps -A -o PID,NAME`
     * table: the main process (name == package) and its
     * sub-processes (name == `package:anything`). Unparseable lines
     * (the header, blanks) are skipped; a failed or empty table
     * yields an empty set and the caller falls back to the
     * substring-only filter — never worse than before.
     */
    fun pidsOf(processTable: String, packageName: String): Set<Int> =
        processTable.lines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size < 2) return@mapNotNull null
            val pid = parts[0].toIntOrNull() ?: return@mapNotNull null
            val name = parts[1]
            if (name == packageName || name.startsWith("$packageName:")) pid else null
        }.toSet()

    private fun filterMain(
        lines: List<String>,
        packageName: String,
        pids: Set<Int>,
    ): List<String> {
        val kept = mutableListOf<String>()
        var previousKept = false
        for (line in lines) {
            val header = HEADER.find(line)
            val keep = if (header != null) {
                line.contains(packageName) ||
                    header.groupValues[1].toIntOrNull() in pids
            } else {
                // A continuation line belongs to the entry above it;
                // the substring rule still applies on its own.
                previousKept || line.contains(packageName)
            }
            if (keep) kept += line
            if (header != null) previousKept = keep
        }
        return kept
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
