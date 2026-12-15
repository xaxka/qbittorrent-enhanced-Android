package io.github.xixka.qbittorrent.qbt

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Diagnostic state of the CPython runtime bundled for qBittorrent's search
 * engine. The interpreter (`libpython3.13.so`) and the device-side standard
 * library archive (`libpython313.zip.so`, packaged by CI from its canonical
 * `python313.zip`) ship in jniLibs; this object never tries to install or
 * repair them, it only reports what is on disk and runs a bounded self-test.
 *
 * qBittorrent requires Python >= 3.13, and CPython must be able to resolve its
 * own prefix (`exec_prefix`). The self-test therefore fails on a too-old
 * interpreter and on the "Could not find platform dependent libraries"
 * getpath warning even when the import probe itself exits 0 — a runtime that
 * only looks healthy must never be reported as [Status.AVAILABLE].
 *
 * The self-test runs at most once per app process. It is deliberately
 * independent from the torrent engine: a failure is logged and surfaced in
 * the UI, but [LocalEngineManager] always continues starting the engine.
 */
object PythonRuntime {

    enum class Status {
        /** Interpreter exists but the self-test has not run yet. */
        UNKNOWN,

        /** A self-test is currently running. */
        TESTING,

        /**
         * Interpreter is Python >= 3.13 with a resolved prefix, and the
         * stdlib plus all module imports worked.
         */
        AVAILABLE,

        /** The interpreter exists, but the self-test failed or timed out. */
        FAILED,

        /** The APK does not contain the bundled interpreter. */
        MISSING,
    }

    /** Immutable, thread-safe view of the runtime state for UI and logs. */
    data class Snapshot(
        val status: Status = Status.UNKNOWN,
        val interpreterPath: String? = null,
        val interpreterExists: Boolean = false,
        val stdlibZipPath: String? = null,
        val stdlibZipSize: Long? = null,
        val version: String? = null,
        val selfTestPassed: Boolean? = null,
        val selfTestOutput: String? = null,
    )

    /** Marker the self-test script prints on success. */
    private const val SELF_TEST_MARKER = "QBT_PYTHON_SELFTEST_OK"

    /** One-liner importing every module the search plugins rely on. */
    private val SELF_TEST_SCRIPT =
        "import sys,ssl,urllib.request,zlib,json,gzip,bz2,lzma," +
            "html.parser,xml.etree.ElementTree,concurrent.futures;" +
            "print('$SELF_TEST_MARKER', sys.version.split()[0])"

    private val VERSION_REGEX = Regex("$SELF_TEST_MARKER\\s+(\\S+)")

    /**
     * qBittorrent's search engine requires Python >= 3.13. An interpreter
     * that imports every probe module but reports an older version is not
     * usable, so the self-test fails instead of publishing AVAILABLE.
     */
    private const val MIN_PYTHON_MAJOR = 3
    private const val MIN_PYTHON_MINOR = 13

    /**
     * getpath.py emits this when it cannot resolve the interpreter's prefix.
     * The process still exits 0 and frozen-stdlib imports may succeed, but
     * `sys.exec_prefix`/extension lookup is wrong, which breaks the search
     * engine's plugins. Output containing either marker must fail the
     * self-test.
     */
    private val BROKEN_PREFIX_MARKERS = listOf(
        "Could not find platform dependent libraries",
        "<exec_prefix>",
    )

    /** Upper bound for captured stdout/stderr. */
    private const val OUTPUT_LIMIT = 4 * 1024

    /** Hard kill deadline for a hung interpreter. */
    private const val TIMEOUT_MS = 10_000L

    private data class TestResult(
        val interpreterPath: String,
        val passed: Boolean,
        val version: String?,
        val output: String,
    )

    private val testMutex = Mutex()
    private val missingLogged = AtomicBoolean(false)

    @Volatile
    private var testResult: TestResult? = null

    @Volatile
    private var testing = false

    /**
     * Current snapshot without starting a test. Safe from the main thread:
     * only a couple of file stats are performed.
     */
    fun snapshot(context: Context): Snapshot {
        val app = context.applicationContext
        val interpreter = NoxConfig.pythonInterpreterFile(app)
        val zip = NoxConfig.pythonStdlibZipFile(app)
        val interpreterExists = interpreter?.isFile == true
        val zipFile = zip?.takeIf { it.isFile }
        val result = testResult?.takeIf {
            interpreter != null && it.interpreterPath == interpreter.absolutePath
        }
        val status = when {
            !interpreterExists -> Status.MISSING
            testing -> Status.TESTING
            result == null -> Status.UNKNOWN
            result.passed -> Status.AVAILABLE
            else -> Status.FAILED
        }
        return Snapshot(
            status = status,
            interpreterPath = interpreter?.absolutePath,
            interpreterExists = interpreterExists,
            stdlibZipPath = zip?.absolutePath,
            stdlibZipSize = zipFile?.length(),
            version = result?.version,
            selfTestPassed = result?.passed,
            selfTestOutput = result?.output,
        )
    }

    /**
     * Runs the bounded import self-test once per process and returns the
     * resulting snapshot. Concurrent callers share one run. Never throws:
     * every failure becomes a [Status.FAILED] snapshot.
     */
    suspend fun ensureSelfTest(context: Context): Snapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val interpreter = NoxConfig.pythonInterpreterFile(app)
        if (interpreter == null || !interpreter.isFile) {
            if (missingLogged.compareAndSet(false, true)) {
                val detail = "python: bundled runtime missing (${NoxConfig.PYTHON_INTERPRETER_LIB_NAME})"
                Log.w(TAG, detail)
                LocalEngineManager.appendRuntimeLog(detail)
            }
            return@withContext snapshot(app)
        }
        if (testResult?.interpreterPath == interpreter.absolutePath) {
            return@withContext snapshot(app)
        }
        testMutex.withLock {
            if (testResult?.interpreterPath == interpreter.absolutePath) {
                return@withLock snapshot(app)
            }
            testing = true
            val result = try {
                runSelfTest(app, interpreter)
            } catch (t: Throwable) {
                Log.w(TAG, "python self-test crashed", t)
                TestResult(
                    interpreterPath = interpreter.absolutePath,
                    passed = false,
                    version = null,
                    output = "self-test crashed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}".take(OUTPUT_LIMIT),
                )
            } finally {
                testing = false
            }
            testResult = result
            val summary = if (result.passed) {
                "python self-test: ok (Python ${result.version ?: "unknown"})"
            } else {
                "python self-test: FAILED (${result.output.take(300).replace('\n', ' ')})"
            }
            if (result.passed) Log.i(TAG, summary) else Log.w(TAG, summary)
            LocalEngineManager.appendRuntimeLog(summary)
            snapshot(app)
        }
    }

    private fun runSelfTest(context: Context, interpreter: File): TestResult {
        val process = ProcessBuilder(
            interpreter.absolutePath,
            "-I",
            "-Xutf8=1",
            "-c",
            SELF_TEST_SCRIPT,
        ).apply {
            redirectErrorStream(true)
            environment().putAll(LocalEngineManager.childEnvironment(context))
        }.start()

        val output = StringBuilder()
        val reader = Thread {
            runCatching { readBounded(process.inputStream, output) }
        }.apply {
            isDaemon = true
            name = "python-selftest"
            start()
        }

        var timedOut = false
        val exited = try {
            process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!exited) {
            timedOut = true
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
        }
        runCatching { reader.join(1_000) }

        val text = synchronized(output) { output.toString().take(OUTPUT_LIMIT) }.trim()
        val exitCode = if (exited) runCatching { process.exitValue() }.getOrDefault(-1) else -1
        val marker = text.contains(SELF_TEST_MARKER)
        val version = VERSION_REGEX.find(text)?.groupValues?.getOrNull(1)
        val versionSupported = isVersionAtLeast(version, MIN_PYTHON_MAJOR, MIN_PYTHON_MINOR)
        val brokenPrefix = BROKEN_PREFIX_MARKERS.any { text.contains(it) }
        // An exit code of 0 plus the marker only proves that the imports were
        // resolvable. qBittorrent needs >= 3.13, and a broken exec_prefix means
        // extension/stdlib lookups are wrong even though frozen imports pass.
        val passed = !timedOut && exitCode == 0 && marker && versionSupported && !brokenPrefix
        val detail = buildString {
            if (timedOut) append("timed out after ${TIMEOUT_MS / 1000}s")
            else append("exit code $exitCode")
            if (!timedOut && !marker) append("; success marker missing")
            if (version == null) {
                append("; version not reported")
            } else if (!versionSupported) {
                append("; Python ").append(version)
                append(" < required ").append(MIN_PYTHON_MAJOR).append('.').append(MIN_PYTHON_MINOR)
            }
            if (brokenPrefix) append("; interpreter could not locate its prefix (exec_prefix)")
            if (text.isNotEmpty()) append(": ").append(text)
        }.take(OUTPUT_LIMIT)
        return TestResult(
            interpreterPath = interpreter.absolutePath,
            passed = passed,
            version = version,
            output = detail,
        )
    }

    /**
     * Parses the `major.minor[.patch]` string printed by the self-test and
     * compares it with the given major/minor requirement. A
     * missing/unparsable version never counts as supported: the self-test
     * proves the requirement, not just that some interpreter answered.
     */
    private fun isVersionAtLeast(
        version: String?,
        major: Int,
        minor: Int,
    ): Boolean {
        if (version == null) return false
        val parts = version.split('.')
        val actualMajor = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val actualMinor = parts.getOrNull(1)
            ?.takeWhile { it.isDigit() }
            ?.toIntOrNull()
            ?: return false
        return actualMajor > major || (actualMajor == major && actualMinor >= minor)
    }

    /** Reads a process stream up to a bound, then drains it without storing. */
    private fun readBounded(stream: InputStream, out: StringBuilder) {
        val buffer = ByteArray(1024)
        var stored = 0
        var truncated = false
        try {
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (stored >= OUTPUT_LIMIT) {
                    truncated = true
                    continue
                }
                val take = minOf(read, OUTPUT_LIMIT - stored)
                synchronized(out) {
                    out.append(String(buffer, 0, take, Charsets.UTF_8))
                }
                stored += take
                if (take < read) truncated = true
            }
        } finally {
            runCatching { stream.close() }
        }
        if (truncated) {
            synchronized(out) { out.append("\n… (truncated)") }
        }
    }

    private const val TAG = "PythonRuntime"
}
