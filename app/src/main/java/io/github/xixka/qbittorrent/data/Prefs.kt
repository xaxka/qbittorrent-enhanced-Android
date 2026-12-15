package io.github.xixka.qbittorrent.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import io.github.xixka.qbittorrent.api.QBApiClient
import io.github.xixka.qbittorrent.qbt.NoxConfig
import io.github.xixka.qbittorrent.util.LocaleUtils
import io.github.xixka.qbittorrent.util.ThemeUtils
import java.io.File

/**
 * Application preferences: bundled engine settings + UI options.
 *
 * Never stores anything else than what the user explicitly typed;
 * no tokens or secrets beyond the WebUI password the user chose to store.
 *
 * The client endpoint is derived from the bundled engine (see
 * [serverConfig]) — the app is usable out of the box and never asks for
 * server configuration.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    init {
        purgeRemovedServerProfiles()
    }

    // ---- local engine ----

    var engineEnabled: Boolean
        get() = sp.getBoolean(KEY_ENGINE_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_ENGINE_ENABLED, value).apply()

    var enginePort: Int
        get() = sp.getInt(KEY_ENGINE_PORT, ServerConfig.DEFAULT_PORT)
        set(value) = sp.edit().putInt(KEY_ENGINE_PORT, value).apply()

    var engineSavePath: String
        get() = sp.getString(KEY_ENGINE_SAVE_PATH, null)?.takeIf { it.isNotBlank() }
            ?: defaultEngineSavePath()
        set(value) = sp.edit().putString(KEY_ENGINE_SAVE_PATH, value).apply()

    // LAN access is on by default: the WebUI listens on every interface (with
    // authentication), so other devices in the network can reach it without
    // digging through settings. Setting it off binds to loopback only.
    var engineLanAccess: Boolean
        get() = sp.getBoolean(KEY_ENGINE_LAN, true)
        set(value) = sp.edit().putBoolean(KEY_ENGINE_LAN, value).apply()

    // Boot autostart and the engine watchdog are ALWAYS-ON internals (no
    // user-facing switches): the engine starts with the app, restarts after
    // boot and is kept alive by LocalEngineService.

    // Credentials of the bundled engine's WebUI.
    var engineUsername: String
        get() = sp.getString(KEY_ENGINE_USERNAME, NoxConfig.WEBUI_USERNAME) ?: NoxConfig.WEBUI_USERNAME
        set(value) = sp.edit().putString(KEY_ENGINE_USERNAME, value).apply()

    var enginePassword: String
        get() = sp.getString(KEY_ENGINE_PASSWORD, NoxConfig.WEBUI_DEFAULT_PASSWORD) ?: NoxConfig.WEBUI_DEFAULT_PASSWORD
        set(value) = sp.edit().putString(KEY_ENGINE_PASSWORD, value).apply()

    /** Epoch millis of the last automatic update check (GitHub Releases). */
    var lastUpdateCheck: Long
        get() = sp.getLong(KEY_UPDATE_CHECK_LAST, 0L)
        set(value) = sp.edit().putLong(KEY_UPDATE_CHECK_LAST, value).apply()

    /**
     * Include pre-release (rolling `dev`) builds in the update check.
     * Default OFF: users on the stable channel only see official releases
     * (tags marked non-prerelease); flipping this opts into the dev
     * channel built from every push to master.
     */
    var updateCheckIncludeBeta: Boolean
        get() = sp.getBoolean(KEY_UPDATE_CHECK_BETA, false)
        set(value) = sp.edit().putBoolean(KEY_UPDATE_CHECK_BETA, value).apply()

    /**
     * Material You dynamic colors, ON by default on devices that support
     * them (Android 12+). Turning it off falls back to the static palette.
     */
    var dynamicColors: Boolean
        get() = sp.getBoolean(KEY_DYNAMIC_COLORS, true)
        set(value) = sp.edit().putBoolean(KEY_DYNAMIC_COLORS, value).apply()

    /**
     * Whether the RSS section shows as a bottom-navigation tab. Users who
     * do not use RSS can hide it to keep the navigation minimal (the tab
     * and its root fragment simply stay away; nothing is deleted).
     */
    var showRss: Boolean
        get() = sp.getBoolean(KEY_SHOW_RSS, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_RSS, value).apply()

    /**
     * Whether the home screen shows the search section (the M3 search bar
     * with the local torrent filter and the hand-off to the engine search).
     * Hiding it swaps in a plain toolbar that keeps the drawer entry and
     * the pause / resume-all actions.
     */
    var showSearch: Boolean
        get() = sp.getBoolean(KEY_SHOW_SEARCH, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_SEARCH, value).apply()

    /** Day/night mode: system (default), light or dark. */
    var themeMode: String
        get() = sp.getString(KEY_THEME_MODE, ThemeUtils.MODE_SYSTEM) ?: ThemeUtils.MODE_SYSTEM
        set(value) = sp.edit().putString(KEY_THEME_MODE, value).apply()

    /**
     * Interface language of the app (BCP 47 tag), or [LocaleUtils.TAG_SYSTEM]
     * to follow the system language. Applied at startup and whenever the
     * appearance setting changes; it is the same locale list the Android 13+
     * system per-app language picker writes, so the two never diverge.
     */
    var appLanguage: String
        get() = sp.getString(KEY_APP_LANGUAGE, LocaleUtils.TAG_SYSTEM) ?: LocaleUtils.TAG_SYSTEM
        set(value) = sp.edit().putString(KEY_APP_LANGUAGE, value).apply()

    /**
     * Endpoint of the bundled engine's WebUI API. Derived on every call, so
     * the client follows engine port/credential changes automatically.
     */
    fun serverConfig(): ServerConfig = ServerConfig(
        port = enginePort,
        username = engineUsername,
        password = enginePassword,
    )

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /**
     * One-time cleanup for the first start after remote-server connections
     * were removed from the app: the saved profiles carried remote
     * passwords, so neither they nor the remote-mode switch may linger in
     * the preferences file.
     */
    private fun purgeRemovedServerProfiles() {
        if (sp.getBoolean(KEY_REMOTE_SERVER_PURGED, false)) return
        sp.edit()
            .apply { REMOVED_REMOTE_SERVER_KEYS.forEach { remove(it) } }
            .putBoolean(KEY_REMOTE_SERVER_PURGED, true)
            .apply()
    }

    companion object {
        private const val FILE_NAME = "app_prefs"

        /**
         * Default download location of the bundled engine: the PUBLIC
         * Download folder (`/storage/emulated/0/Download/qbittorrent` on the
         * usual device) instead of an app-private dir, so downloads survive
         * an app uninstall and are reachable from the file manager.
         */
        fun defaultEngineSavePath(): String = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "qbittorrent"
        ).absolutePath

        const val KEY_ENGINE_ENABLED = "engine_enabled"
        const val KEY_ENGINE_PORT = "engine_port"
        const val KEY_ENGINE_SAVE_PATH = "engine_save_path"
        const val KEY_ENGINE_LAN = "engine_lan"
        const val KEY_ENGINE_USERNAME = "engine_username"
        const val KEY_ENGINE_PASSWORD = "engine_password"
        const val KEY_UPDATE_CHECK_LAST = "update_check_last"
        const val KEY_UPDATE_CHECK_BETA = "update_check_beta"
        const val KEY_DYNAMIC_COLORS = "dynamic_colors"
        const val KEY_SHOW_RSS = "show_rss"
        const val KEY_SHOW_SEARCH = "show_search"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_APP_LANGUAGE = "app_language"

        /** Keys the removed remote-server feature used to store. */
        private val REMOVED_REMOTE_SERVER_KEYS = listOf(
            "server_host", "server_port", "server_https", "server_trust_all", "server_base_path",
            "server_username", "server_password", "use_remote_server",
            "servers_json", "active_server_id", "servers_migrated",
        )
        private const val KEY_REMOTE_SERVER_PURGED = "remote_server_keys_purged"
    }
}

/**
 * Tiny service locator: builds and caches the API client / repository for the
 * current preference snapshot.
 */
object ServiceLocator {

    @Volatile
    private var prefs: Prefs? = null

    @Volatile
    private var client: QBApiClient? = null

    @Volatile
    private var repository: TorrentRepository? = null

    @Synchronized
    fun prefs(context: Context): Prefs =
        prefs ?: Prefs(context.applicationContext).also { prefs = it }

    @Synchronized
    fun client(context: Context): QBApiClient {
        val p = prefs(context)
        return client ?: QBApiClient { p.serverConfig() }.also { client = it }
    }

    @Synchronized
    fun repository(context: Context): TorrentRepository {
        return repository ?: TorrentRepository(client(context)).also { repository = it }
    }

    /** Called when engine settings change or the engine restarts: drop caches, keep singletons. */
    @Synchronized
    fun resetClient() {
        client?.reset()
    }
}
