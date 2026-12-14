package io.github.xixka.qbittorrent.qbt

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle manager for the bundled qbittorrent-enhanced-nox engine
 * (bionic dynamic-linked build produced by the OpenListAndroid project).
 *
 * The binary ships as `libqbittorrent-nox.so` inside the APK's jniLibs so that
 * the Android package installer extracts it into the executable
 * `nativeLibraryDir`. It is started as a child process via ProcessBuilder with
 * `LD_LIBRARY_PATH` pointing at the same directory, a private profile dir that
 * holds `qBittorrent.conf`, and the system CA bundle exported to a PEM file.
 */
object LocalEngineManager {

    enum class State { STOPPED, STARTING, RUNNING, FAILED }

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val processRef = AtomicReference<Process?>(null)
    private val running = AtomicBoolean(false)

    /** Exported system CA bundle, reused across engine restarts and the Python self-test. */
    @Volatile
    private var cachedCaBundle: File? = null

    /** Serializes start()/stop(): two racing starts must never orphan a process. */
    private val lifecycleMutex = Mutex()

    /** Engine log ring buffer; read via [logSnapshot], written on the pump thread. */
    private val logLines = ArrayDeque<String>()

    /** Thread-safe snapshot of the engine log (oldest first). */
    @Synchronized
    fun logSnapshot(): List<String> = logLines.toList()

    fun isSupported(context: Context): Boolean = binaryFile(context)?.isFile == true

    /**
     * Environment shared by every child process the app spawns: the engine
     * and the Python runtime self-test. Keeping it in one place guarantees
     * the self-test exercises the same loader path, temp dirs and CA bundle
     * as qBittorrent's Python invocations.
     */
    internal fun childEnvironment(context: Context): MutableMap<String, String> {
        val ctx = context.applicationContext
        val tmpDir = File(ctx.cacheDir, "nox-tmp").apply { mkdirs() }
        val env = mutableMapOf<String, String>()
        NoxConfig.nativeLibraryDir(ctx)?.absolutePath?.let { env["LD_LIBRARY_PATH"] = it }
        env["TMPDIR"] = tmpDir.absolutePath
        env["TEMP"] = tmpDir.absolutePath
        env["TMP"] = tmpDir.absolutePath
        env["TZ"] = "UTC"
        exportCaBundle(ctx)?.let { env["SSL_CERT_FILE"] = it.absolutePath }
        return env
    }

    fun binaryFile(context: Context): File? =
        NoxConfig.nativeLibraryDir(context)?.let { File(it, NoxConfig.BINARY_LIB_NAME) }

    fun isRunning(): Boolean = processRef.get()?.isAlive == true

    /**
     * PID of the running engine child, resolved on demand from /proc (java's
     * [Process.pid] needs API 35). The cmdline of a process we own is
     * readable, and the engine is our only child carrying the nox binary
     * path, so matching the first argv token is unambiguous. Cached until
     * the /proc entry disappears (engine died/restarted) — the resolve
     * scan is only re-run then. Call from a background thread.
     */
    private val cachedPid = AtomicInteger(-1)

    private fun findEnginePid(context: Context): Int {
        val wanted = binaryFile(context)?.absolutePath ?: return -1
        val procDir = File("/proc")
        val candidates = procDir.listFiles { f -> f.name.toIntOrNull() != null } ?: return -1
        for (dir in candidates) {
            val cmdline = runCatching {
                // first NUL-terminated token = executable path
                File(dir, "cmdline").inputStream().use { s ->
                    val buf = ByteArray(256)
                    val n = s.read(buf)
                    if (n <= 0) return@use ""
                    val end = buf.indexOf(0.toByte()).takeIf { it >= 0 } ?: n
                    String(buf, 0, end, Charsets.UTF_8)
                }
            }.getOrNull() ?: continue
            if (cmdline == wanted) return dir.name.toInt()
        }
        return -1
    }

    /**
     * Resident memory (VmRSS) of the engine process in bytes, or null while
     * no engine process is alive. Intended to be called from a background
     * thread (reads a handful of small /proc files); safe to call often.
     */
    fun engineRssBytes(context: Context): Long? {
        // fast path: engine definitively down and no resolved pid — skip the scan
        if (processRef.get()?.isAlive != true && cachedPid.get() <= 0) return null
        val ctx = context.applicationContext
        var pid = cachedPid.get()
        if (pid <= 0 || !File("/proc/$pid").isDirectory) {
            pid = findEnginePid(ctx)
            cachedPid.set(pid)
            if (pid <= 0) return null
        }
        val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull()
            ?: return null
        val m = VmRSS_REGEX.find(status) ?: return null
        return m.groupValues[1].toLongOrNull()?.let { it * 1024L }
    }

    /** `VmRSS:       141234 kB` line of /proc/\<pid\>/status. */
    private val VmRSS_REGEX = Regex("VmRSS:\\s+(\\d+) kB")

    /**
     * Starts the engine and waits until the WebUI answers, then returns the
     * endpoint (127.0.0.1:<port>).
     */
    suspend fun start(context: Context, port: Int, lanAccess: Boolean, savePath: String): String =
        withContext(Dispatchers.IO) {
            lifecycleMutex.withLock {
            val ctx = context.applicationContext
            if (!isSupported(ctx)) {
                throw IllegalStateException("Local engine is not available in this build")
            }
            // Another caller (service boot path + watchdog) may have won the
            // race while we waited on the mutex: reuse the running engine
            // instead of tearing it down and respawning.
            if (isRunning() && state == State.RUNNING) {
                appendLog("start requested while engine already running — reusing it")
                return@withLock "127.0.0.1:$port"
            }
            stopInternal()

            state = State.STARTING
            lastError = null
            appendLog("starting qbittorrent-enhanced-nox on port $port")

            // One bounded CPython import self-test per app process. It runs
            // with the same child environment as the engine, and a failure is
            // diagnostic only — the engine still starts and torrents work.
            runCatching { PythonRuntime.ensureSelfTest(ctx) }

            val effectiveSave = savePath.ifBlank {
                io.github.xixka.qbittorrent.data.Prefs.defaultEngineSavePath()
            }
            // The engine writes through the app's storage view: make sure the
            // target folder exists (and is writable) before the child starts.
            // A failure here means the all-files permission has not been
            // granted yet — log it and keep going; the UI prompts for access
            // and the engine retries on its next (re)start.
            runCatching { File(effectiveSave).mkdirs() }
                .onFailure { appendLog("warning: could not create save path $effectiveSave (storage permission?)") }
            // The engine's WebUI credentials are app-managed: seed the exact
            // username/password the app itself logs in with so the config
            // file can never drift away from the app + LAN browser login.
            val enginePrefs = io.github.xixka.qbittorrent.data.ServiceLocator.prefs(ctx)
            NoxConfig.seed(
                ctx, port, lanAccess, effectiveSave,
                username = enginePrefs.engineUsername,
                password = enginePrefs.enginePassword,
            )

            val profileDir = NoxConfig.profileDir(ctx)

            val pb = ProcessBuilder(
                binaryFile(ctx)!!.absolutePath,
                "--confirm-legal-notice",
                "--profile=${profileDir.absolutePath}",
                "--webui-port=$port",
            ).apply {
                redirectErrorStream(true)
                environment().putAll(childEnvironment(ctx))
                environment()["HOME"] = profileDir.absolutePath
            }
            val proc = pb.start()
            // defensive: never orphan a previous child if one slipped through
            processRef.getAndSet(proc)?.let { stale ->
                runCatching { stale.destroy() }
            }
            running.set(true)

            // pump stdout so the child never blocks on a full pipe
            Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                        lines.forEach { line -> appendLog(line.take(500)) }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; name = "nox-log-pump" }.start()

            // wait for the WebUI to become ready — probe at 150 ms so the
            // moment the listener binds is caught almost immediately
            // (qbittorrent-nox answers /app/version only after the session
            // is up; the app-side wait is dominated by the engine itself)
            val deadline = System.currentTimeMillis() + 25_000
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) break
                if (probeVersion(port) != null) {
                    ready = true
                    break
                }
                Thread.sleep(150)
            }
            if (ready) {
                state = State.RUNNING
                appendLog("engine ready: http://127.0.0.1:$port")
                "127.0.0.1:$port"
            } else {
                state = State.FAILED
                lastError = if (!proc.isAlive) {
                    "engine exited with code ${proc.exitValue()}"
                } else {
                    "engine did not become ready within timeout"
                }
                appendLog("engine start failed: $lastError")
                stopInternal()
                throw IllegalStateException(lastError)
            }
            }
        }

    fun stop() {
        state = State.STOPPED
        stopInternal()
        appendLog("engine stopped")
    }

    private fun stopInternal() {
        running.set(false)
        processRef.getAndSet(null)?.let { proc ->
            runCatching { proc.destroy() }
            runCatching {
                // give it a moment before the forceful kill
                val waitThread = Thread { runCatching { proc.waitFor() } }
                waitThread.isDaemon = true
                waitThread.start()
                waitThread.join(1500)
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
    }

    private fun probeVersion(port: Int): String? = runCatching {
        val conn = URL("http://127.0.0.1:$port/api/v2/app/version").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().readText().trim()
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** Exports the Android system trust store to a PEM bundle for the bare process. */
    @Synchronized
    private fun exportCaBundle(context: Context): File? {
        cachedCaBundle?.takeIf { it.isFile }?.let { return it }
        return runCatching {
            val out = File(context.cacheDir, "nox-ca-bundle.pem")
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null)
            val sb = StringBuilder()
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val cert: Certificate = ks.getCertificate(aliases.nextElement()) ?: continue
                sb.append("-----BEGIN CERTIFICATE-----\n")
                sb.append(java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded))
                sb.append("\n-----END CERTIFICATE-----\n")
            }
            out.writeText(sb.toString())
            cachedCaBundle = out
            out
        }.getOrNull()
    }

    /** Appends a runtime diagnostic line to the engine log ring (bounded). */
    internal fun appendRuntimeLog(line: String) {
        appendLog(line.replace('\n', ' ').take(500))
    }

    @Synchronized
    private fun appendLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > 200) logLines.removeFirstOrNull()
    }
}
