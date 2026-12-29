package com.marodriguezd.enlace.executor

import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * The Shizuku user service: an instance of this class runs in a
 * separate process **with shell identity**, started by the Shizuku
 * server, and executes the argv it receives. It is deliberately dumb —
 * all validation lives in [Executor] on the app side; this service
 * only runs what it is given and reports the raw result as JSON.
 *
 * It must keep its public no-argument constructor (Shizuku
 * instantiates it reflectively) and must not touch app state: in its
 * process there is no app.
 */
class ShellService : IShellService.Stub() {

    override fun exec(argv: Array<String>, timeoutMs: Int): String {
        val result = JSONObject()
        try {
            val process = ProcessBuilder(*argv).start()
            val out = StringBuilder()
            val err = StringBuilder()
            val outThread = drainAsync(process.inputStream, out)
            val errThread = drainAsync(process.errorStream, err)
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroy()
                result.put("exit", -1)
                result.put("timeout", true)
            } else {
                result.put("exit", process.exitValue())
                result.put("timeout", false)
            }
            outThread.join(JOIN_MS)
            errThread.join(JOIN_MS)
            result.put("out", out.toString())
            result.put("err", err.toString())
        } catch (e: Exception) {
            result.put("exit", -1)
            result.put("timeout", false)
            result.put("out", "")
            result.put("err", "shell service: ${e.message}")
        }
        return result.toString()
    }

    override fun stageFile(
        fd: android.os.ParcelFileDescriptor?,
        name: String?,
    ): String {
        if (fd == null) return ""
        return runCatching {
            val dir = java.io.File("/data/local/tmp/enlace")
            dir.mkdirs()
            val safeName = (name ?: "upload.bin")
                .substringAfterLast('/')
                .ifBlank { "upload.bin" }
            val target = java.io.File(dir, safeName)
            java.io.FileInputStream(fd.fileDescriptor).use { input ->
                java.io.FileOutputStream(target).use { output ->
                    input.copyTo(output)
                }
            }
            target.absolutePath
        }.getOrDefault("")
    }

    override fun readChunk(path: String, offset: Long, length: Int): ByteArray {
        return runCatching {
            java.io.RandomAccessFile(path, "r").use { file ->
                file.seek(offset)
                val buffer = ByteArray(length)
                val read = file.read(buffer)
                when {
                    read < 0 -> ByteArray(0)
                    read < length -> buffer.copyOf(read)
                    else -> buffer
                }
            }
        }.getOrDefault(ByteArray(0))
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun drainAsync(stream: InputStream, target: StringBuilder): Thread =
        thread(isDaemon = true) {
            runCatching {
                stream.bufferedReader().forEachLine { line ->
                    synchronized(target) { target.append(line).append('\n') }
                }
            }
        }

    private companion object {
        const val JOIN_MS = 2_000L
    }
}
