package io.github.xixka.qbittorrent.api

import java.io.IOException

/** Credentials rejected by the server (or the account is temporarily banned). */
class QBAuthException(message: String) : IOException(message)

/** Transport-level problem: wrong address, timeout, TLS failure, … */
class QBConnectException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The server answered with an unexpected HTTP status. */
open class QBApiException(message: String, val code: Int = 0) : IOException(message)

/**
 * The search engine rejected a call because the Python interpreter it needs
 * is missing or unusable (qBittorrent answers HTTP 409 with a body like
 * "Python must be installed to use the Search Engine."). Callers can show a
 * runtime-specific message instead of a generic network error.
 */
class QBPythonRuntimeException(message: String, code: Int = 0) : QBApiException(message, code)

/**
 * A search plugin was rejected as incompatible with the current engine
 * ("Plugin … is not supported."). This is a plugin/engine mismatch, not a
 * missing Python runtime.
 */
class QBPluginNotSupportedException(message: String, code: Int = 0) : QBApiException(message, code)

/**
 * Classifies qBittorrent Web API error bodies into the two search failures
 * users can act on. Everything else stays a plain [QBApiException], so
 * non-search callers keep their previous behaviour.
 */
object QBErrorClassifier {

    /** True when [body] looks like the engine's missing-Python error. */
    fun isPythonRuntimeError(code: Int, body: String?): Boolean {
        val text = body?.lowercase().orEmpty()
        if (!text.contains("python")) return false
        return text.contains("must be installed") ||
            text.contains("python is not installed") ||
            text.contains("failed to find python") ||
            text.contains("python executable") ||
            text.contains("python runtime") ||
            (code == 409 && !text.contains("plugin"))
    }

    /** True for plugin incompatibility / "not supported" errors. */
    fun isPluginNotSupported(body: String?): Boolean {
        val text = body?.lowercase().orEmpty()
        if (!text.contains("plugin")) return false
        return text.contains("not supported") ||
            text.contains("unsupported") ||
            text.contains("not compatible")
    }
}
