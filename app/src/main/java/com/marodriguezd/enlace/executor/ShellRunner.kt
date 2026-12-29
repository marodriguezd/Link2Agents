package com.marodriguezd.enlace.executor

/** Result of one shell execution with shell identity. */
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Runs one argv with shell identity. The production implementation
 * goes through Shizuku; tests use a fake. Commands are always argv
 * lists built by [Commands] from validated parameters — never free
 * text from the channel.
 */
interface ShellRunner {
    fun run(argv: List<String>, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}

/**
 * Command templates of the closed operation list. Every function here
 * receives already-validated parameters (see [Executor]) and returns
 * the exact argv to run; the catalog entries of the `shell` operation
 * are constants of this object, never client input.
 */
object Commands {

    fun launchApp(component: String): List<String> =
        listOf("am", "start", "-n", component)

    fun grantPermission(packageName: String, permission: String): List<String> =
        listOf("pm", "grant", packageName, permission)

    fun revokePermission(packageName: String, permission: String): List<String> =
        listOf("pm", "revoke", packageName, permission)

    fun forceStop(packageName: String): List<String> =
        listOf("am", "force-stop", packageName)

    /**
     * The accessibility self-rebind (AccessibilityRebinder): the
     * owner's manual off/on toggle, performed as two writes of
     * `enabled_accessibility_services` — first the list without
     * our component, then with it. Both values are computed by
     * the caller from the live list (only our own component is
     * ever removed or added) and travel as $1/$2, never
     * interpolated into the script. The tail self-verifies: if
     * our component ($3) is not in the stored list afterwards
     * (an asymmetric partial write), it re-puts the with-own
     * list once, in the same invocation — otherwise a failed
     * second write could leave our service out of the list for
     * good (fresh critic, PR #36, M-1).
     */
    fun accessibilityRebind(
        withoutOwn: String,
        withOwn: String,
        ownComponent: String,
    ): List<String> = listOf(
        "sh",
        "-c",
        "settings put secure enabled_accessibility_services \"\$1\"; " +
            "settings put secure enabled_accessibility_services \"\$2\"; " +
            "settings get secure enabled_accessibility_services | grep -qF \"\$3\" || " +
            "settings put secure enabled_accessibility_services \"\$2\"",
        "sh",
        withoutOwn,
        withOwn,
        ownComponent,
    )

    fun uninstall(packageName: String): List<String> =
        listOf("pm", "uninstall", packageName)

    /**
     * Input injection at InputManager level, for the `tap_input`
     * operation: reaches windows the accessibility gesture cannot
     * land on (the system picker, SDK WebViews). Coordinates are
     * validated against the device's real screen size by the
     * executor before this argv is built.
     */
    fun inputTap(x: Int, y: Int): List<String> =
        listOf("input", "tap", x.toString(), y.toString())

    /** The swipe of the same injection route (`swipe_input`). */
    fun inputSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): List<String> =
        listOf(
            "input", "swipe",
            x1.toString(), y1.toString(), x2.toString(), y2.toString(),
            durationMs.toString(),
        )

    fun installFromPath(path: String): List<String> =
        listOf("pm", "install", "-r", path)

    /** Process ids of a package (bridge resolver: whose listeners to look for). */
    fun processIds(packageName: String): List<String> =
        listOf("pidof", packageName)

    /**
     * The full process table (pid + name) for the `logcat`
     * operation's pid-aware main-buffer filter: parsed on the app
     * side by [LogcatFilter.pidsOf], so the argv is a constant and
     * the package never enters a command line.
     */
    fun processTable(): List<String> =
        listOf("ps", "-A", "-o", "PID,NAME")

    /** Listening sockets with their processes (bridge resolver). */
    fun listeningSockets(): List<String> =
        listOf("ss", "-ltnp")

    /**
     * The process's own log (bridge resolver fallback): the Dart VM
     * announces its service URI there at startup, and `--pid` ties
     * the announcement to exactly this process.
     */
    fun vmServiceLog(pid: Int): List<String> =
        listOf("logcat", "-d", "--pid", pid.toString())

    /**
     * Bounded logcat read for the `logcat` operation: dump mode
     * (never follows), one named buffer, threadtime format. The
     * optional since timestamp (logcat's own `MM-DD HH:mm:ss.SSS`
     * form) bounds the window; the caller filters by package. The
     * buffer name is validated against the closed enum before this
     * is built, so it is safe as a bare argv element.
     */
    fun logcat(buffer: String, since: String?): List<String> = buildList {
        add("logcat")
        add("-d")
        add("-b")
        add(buffer)
        add("-v")
        add("threadtime")
        if (since != null) {
            add("-t")
            add(since)
        }
    }

    /**
     * The newest native-crash tombstone of one package, for the
     * `tombstone` operation: scans /data/tombstones newest first
     * and prints the first whose head names the package
     * (fixed-string match), bounded in bytes. Prints SIN_TOMBSTONE
     * when none matches and SIN_ACCESO when the directory cannot
     * even be listed with shell identity — a silent empty would
     * fake «no crash» where the truth is «cannot look». The
     * package arrives as $1 (already validated against the strict
     * package pattern), never interpolated into the script.
     */
    /**
     * Memory snapshot of one package, for the `meminfo` operation:
     * `dumpsys meminfo <pkg>` (TOTAL PSS and the breakdown — the
     * residency measurement the M5-4 debt needs). The package is a
     * bare argv element, already validated fleet + strict pattern,
     * never interpolated into a script.
     */
    fun meminfo(packageName: String): List<String> =
        listOf("dumpsys", "meminfo", packageName)

    /**
     * fetch_batch preflight: resolves the path (a symlink in an
     * intermediate component must not smuggle the read out of the
     * rails — fresh critic, PR #37, L-1) and stats the RESOLVED
     * path. Output: line 1 the resolved path (or SIN_RUTA), line
     * 2 "size kind" ("1234 regular file"). The path travels as
     * $1; FetchFiles validated it before it gets here and the
     * Executor re-validates the resolved path.
     */
    fun fetchStat(path: String): List<String> = listOf(
        "sh",
        "-c",
        "rp=\$(realpath \"\$1\" 2>/dev/null) || { echo SIN_RUTA; exit 0; }; " +
            "echo \"\$rp\"; stat -c \"%s %F\" \"\$rp\"",
        "sh",
        path,
    )

    /**
     * push_batch delivery to a shared-storage destination
     * (Download or a fleet app's external files dir): mkdir,
     * existence rail, copy, then the destination's own SHA-256
     * and size on stdout for the Executor to compare against the
     * source's — the delivery counts only when they match
     * (PushFiles.parseDeliverOutput). Every value travels as a
     * bare $n argv element, already validated by PushFiles and
     * the Executor's checks; nothing is interpolated.
     * $1 = staged source, $2 = destination dir, $3 = file name,
     * $4 = overwrite ("true"/"false").
     */
    fun deliverShared(
        src: String,
        destDir: String,
        name: String,
        overwrite: Boolean,
    ): List<String> = listOf(
        "sh",
        "-c",
        "mkdir -p \"\$2\" || { echo FALLO_MKDIR; exit 0; }; " +
            "if [ -L \"\$2/\$3\" ]; then echo DEST_ENLACE; exit 0; fi; " +
            "if [ -e \"\$2/\$3\" ] && [ \"\$4\" != \"true\" ]; then echo DEST_EXISTE; exit 0; fi; " +
            "cp \"\$1\" \"\$2/\$3\" || { echo FALLO_COPIA; exit 0; }; " +
            "sha256sum \"\$2/\$3\"; stat -c %s \"\$2/\$3\"",
        "sh",
        src,
        destDir,
        name,
        overwrite.toString(),
    )

    /**
     * push_batch delivery into a fleet app's private files dir.
     * The shell identity cannot write /data/data/<pkg> (app-uid
     * owned); the only rail is `run-as`, which Android grants
     * solely for debuggable builds — a non-debuggable package is
     * refused honestly (NO_DEBUGGABLE), never worked around.
     * The bytes enter through tee with the staged file as the
     * outer shell's stdin (shell reads the staging area fine).
     * $1 = package, $2 = dir relative to the data dir ("files…"),
     * $3 = file name, $4 = staged source, $5 = overwrite.
     */
    fun deliverFilesDir(
        pkg: String,
        relDir: String,
        name: String,
        src: String,
        overwrite: Boolean,
    ): List<String> = listOf(
        "sh",
        "-c",
        "run-as \"\$1\" id >/dev/null 2>&1 || { echo NO_DEBUGGABLE; exit 0; }; " +
            "run-as \"\$1\" mkdir -p \"\$2\" || { echo FALLO_MKDIR; exit 0; }; " +
            "if run-as \"\$1\" test -L \"\$2/\$3\"; then echo DEST_ENLACE; exit 0; fi; " +
            "if run-as \"\$1\" test -e \"\$2/\$3\" && [ \"\$5\" != \"true\" ]; " +
            "then echo DEST_EXISTE; exit 0; fi; " +
            "run-as \"\$1\" tee \"\$2/\$3\" < \"\$4\" >/dev/null || { echo FALLO_COPIA; exit 0; }; " +
            "run-as \"\$1\" sha256sum \"\$2/\$3\"; run-as \"\$1\" stat -c %s \"\$2/\$3\"",
        "sh",
        pkg,
        relDir,
        name,
        src,
        overwrite.toString(),
    )

    /** Removes one file with shell identity (cleanup of a staged
     *  copy or of a destination copy that failed verification). */
    fun removeFile(path: String): List<String> = listOf("rm", "-f", path)

    /** The files_dir counterpart of [removeFile], via run-as. */
    fun removeFilesDirFile(pkg: String, relPath: String): List<String> = listOf(
        "sh",
        "-c",
        "run-as \"\$1\" rm -f \"\$2\"",
        "sh",
        pkg,
        relPath,
    )

    fun latestTombstone(packageName: String): List<String> = listOf(
        "sh",
        "-c",
        "ls /data/tombstones/ >/dev/null 2>&1 || { echo SIN_ACCESO; exit 0; }; " +
            "for f in \$(ls -t /data/tombstones/tombstone_* 2>/dev/null); do " +
            "case \"\$f\" in *.pb) continue;; esac; " +
            "if head -c 8192 \"\$f\" 2>/dev/null | grep -qF \"\$1\"; then " +
            "echo \"== \$f ==\"; head -c 60000 \"\$f\"; exit 0; fi; done; " +
            "echo SIN_TOMBSTONE",
        "sh",
        packageName,
    )

    /** The named shell catalog: name → argv. No free-form shell in v1. */
    val SHELL_CATALOG: Map<String, List<String>> = mapOf(
        "device_info" to listOf(
            "sh", "-c",
            "getprop ro.product.manufacturer; getprop ro.product.model; " +
                "getprop ro.build.version.release; getprop ro.build.id",
        ),
        "fleet_packages" to listOf("pm", "list", "packages", "com.marodriguezd"),
        "battery" to listOf("dumpsys", "battery"),
        "storage" to listOf("df", "/data"),
    )
}
