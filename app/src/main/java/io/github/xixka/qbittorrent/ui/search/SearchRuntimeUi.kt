package io.github.xixka.qbittorrent.ui.search

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.github.xixka.qbittorrent.R
import io.github.xixka.qbittorrent.api.QBApiException
import io.github.xixka.qbittorrent.api.QBPluginNotSupportedException
import io.github.xixka.qbittorrent.api.QBPythonRuntimeException
import io.github.xixka.qbittorrent.qbt.PythonRuntime
import kotlinx.coroutines.launch

/**
 * Shows the bundled-Python status banner only when the runtime is actually
 * broken. UNKNOWN / TESTING / AVAILABLE stay hidden — the normal case has no
 * permanent explainer.
 */
internal fun bindPythonRuntimeBanner(
    bannerRoot: View,
    bannerText: TextView,
    owner: LifecycleOwner,
    context: Context,
) {
    val appContext = context.applicationContext
    fun render(snapshot: PythonRuntime.Snapshot) {
        val message = when (snapshot.status) {
            PythonRuntime.Status.MISSING -> R.string.python_runtime_banner_missing
            PythonRuntime.Status.FAILED -> R.string.python_runtime_banner_failed
            else -> null
        }
        if (message == null) {
            bannerRoot.isVisible = false
        } else {
            bannerText.setText(message)
            bannerRoot.isVisible = true
        }
    }
    render(PythonRuntime.snapshot(appContext))
    owner.lifecycleScope.launch {
        // ensureSelfTest already converts interpreter failures into state;
        // the wrapper also keeps a cancelled/torn-down view from surfacing an
        // uncaught coroutine exception.
        val snapshot = runCatching { PythonRuntime.ensureSelfTest(appContext) }
            .getOrNull()
            ?: return@launch
        if (bannerRoot.isAttachedToWindow) render(snapshot)
    }
}

/** Localized message for a failed search start / result fetch. */
internal fun Throwable.searchFailureMessage(context: Context, fallbackRes: Int): String = when (this) {
    is QBPythonRuntimeException -> context.getString(R.string.search_error_python_runtime)
    is QBPluginNotSupportedException -> context.getString(R.string.search_error_plugin_not_supported)
    else -> message?.takeIf { it.isNotBlank() } ?: context.getString(fallbackRes)
}

/**
 * Localized message for plugin install / update / save failures. Engine-side
 * rejections become actionable runtime / plugin / server messages instead of
 * the generic "action failed" string.
 */
internal fun Throwable.pluginActionFailureMessage(context: Context, fallbackRes: Int): String =
    when (this) {
        is QBPythonRuntimeException -> context.getString(R.string.search_error_python_runtime)
        is QBPluginNotSupportedException -> context.getString(R.string.search_error_plugin_not_supported)
        is QBApiException -> context.getString(R.string.search_error_server)
        else -> message?.takeIf { it.isNotBlank() } ?: context.getString(fallbackRes)
    }
