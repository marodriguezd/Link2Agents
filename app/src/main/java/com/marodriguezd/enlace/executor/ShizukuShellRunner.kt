package com.marodriguezd.enlace.executor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.marodriguezd.enlace.BuildConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * [ShellRunner] over Shizuku's user-service route (the 13.1.x API has
 * no public `newProcess`): binds [ShellService], which runs with shell
 * identity, and forwards each argv to it. The binding is lazy and
 * persistent; if the Shizuku binder dies, the next call rebinds.
 * Commands run on the caller's thread (the service's order thread).
 */
class ShizukuShellRunner(private val context: Context) : ShellRunner {

    @Volatile private var service: IShellService? = null
    @Volatile private var connectedLatch = CountDownLatch(1)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IShellService.Stub.asInterface(binder)
            connectedLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            connectedLatch = CountDownLatch(1)
        }
    }

    init {
        runCatching {
            Shizuku.addBinderDeadListener {
                service = null
                connectedLatch = CountDownLatch(1)
            }
        }
    }

    override fun run(argv: List<String>, timeoutMs: Long): ShellResult {
        val svc = ensureBound()
            ?: return ShellResult(-1, "", "no se pudo enlazar el servicio shell de Shizuku")
        return runCatching {
            val json = JSONObject(svc.exec(argv.toTypedArray(), timeoutMs.toInt()))
            ShellResult(
                exitCode = json.getInt("exit"),
                stdout = json.optString("out"),
                stderr = json.optString("err"),
                timedOut = json.optBoolean("timeout"),
            )
        }.getOrElse {
            ShellResult(-1, "", "servicio shell caído: ${it.message}")
        }
    }

    /**
     * Stages a file from the app's private storage into
     * /data/local/tmp/enlace/ through the user service (see the
     * AIDL note): the only route by which `pm install` can read a
     * channel-uploaded APK, and the shell-side source push_batch
     * delivers from. Returns the staged path or null.
     */
    fun stageFile(file: java.io.File): String? {
        val svc = ensureBound() ?: return null
        return runCatching {
            android.os.ParcelFileDescriptor.open(
                file,
                android.os.ParcelFileDescriptor.MODE_READ_ONLY,
            ).use { pfd ->
                svc.stageFile(pfd, file.name).ifBlank { null }
            }
        }.getOrNull()
    }

    /**
     * Reads one chunk of a file with shell identity (fetch_batch):
     * the bytes of shared storage the app process itself cannot
     * read. Null only when the service cannot be bound; an empty
     * array means EOF or a read error (the caller knows the exact
     * size and treats a short read as a failure).
     */
    fun readChunk(path: String, offset: Long, length: Int): ByteArray? {
        val svc = ensureBound() ?: return null
        return runCatching { svc.readChunk(path, offset, length) }.getOrNull()
    }

    private fun ensureBound(): IShellService? {
        service?.let { return it }
        synchronized(this) {
            service?.let { return it }
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, ShellService::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("shell")
                .debuggable(BuildConfig.DEBUG)
                .version(SERVICE_VERSION)
            runCatching { Shizuku.bindUserService(args, connection) }
                .onFailure { return null }
        }
        connectedLatch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return service
    }

    private companion object {
        const val SERVICE_VERSION = 3
        const val BIND_TIMEOUT_MS = 10_000L
    }
}
