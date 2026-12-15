package io.github.xixka.qbittorrent.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.github.xixka.qbittorrent.BuildConfig
import io.github.xixka.qbittorrent.R
import io.github.xixka.qbittorrent.data.ServerConfig
import io.github.xixka.qbittorrent.data.ServiceLocator
import io.github.xixka.qbittorrent.databinding.FragmentSettingsListBinding
import io.github.xixka.qbittorrent.qbt.PythonRuntime
import io.github.xixka.qbittorrent.ui.main.MainActivity
import io.github.xixka.qbittorrent.ui.qbsettings.QBSettingsFragment
import io.github.xixka.qbittorrent.ui.log.LogFragment
import io.github.xixka.qbittorrent.util.Format
import io.github.xixka.qbittorrent.util.LocaleUtils
import io.github.xixka.qbittorrent.util.ThemeUtils
import io.github.xixka.qbittorrent.util.UpdateChecker
import io.github.xixka.qbittorrent.util.UpdateInstaller
import kotlinx.coroutines.launch

/**
 * Settings hub, LibreTorrent-style preference list. Shown IN PLACE by the
 * bottom navigation of MainActivity (no separate activity); subpages
 * (qBittorrent options editor, log viewer) are pushed onto the same in-place
 * container — never a new window. RSS has its own bottom-navigation tab;
 * statistics live behind the drawer's listening-port / DHT rows (popup
 * dialog); engine boot-autostart + watchdog are always-on internals — no
 * entries duplicated here.
 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsListBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: SettingsRowAdapter

    private val rows = mutableListOf<Any>()

    /** Prevents stacking duplicate diagnostic dialogs while the self-test runs. */
    private var pythonDetailLoading = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSettingsListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.settingsToolbar.setTitle(R.string.settings)
        adapter = SettingsRowAdapter(::onRowClick)
        binding.settingsList.layoutManager = LinearLayoutManager(requireContext())
        binding.settingsList.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        rebuildRows()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private val prefs get() = ServiceLocator.prefs(requireContext())

    // ---------------- rows ----------------

    private fun rebuildRows() {
        rows.clear()
        rows += Header(R.string.settings_qbt_section)
        rows += Item(
            id = ID_QB_SETTINGS,
            icon = R.drawable.ic_tune_24px,
            title = getString(R.string.settings_qbt_open),
            summary = getString(R.string.settings_qbt_open_sub),
        )
        rows += Item(
            id = ID_LOG,
            icon = R.drawable.ic_article_24px,
            title = getString(R.string.log_title),
            summary = getString(R.string.log_title_sub),
        )
        // The bundled engine's WebUI also answers LAN browsers (on by
        // default); the row shows the address and the login to use.
        rows += Item(
            id = ID_WEBUI_ACCESS,
            icon = R.drawable.ic_dns_24px,
            title = getString(R.string.settings_webui_access),
            summary = getString(R.string.settings_webui_access_sub),
        )

        rows += Header(R.string.settings_appearance)
        rows += Item(
            id = ID_DYNAMIC_COLORS,
            icon = R.drawable.ic_palette_24px,
            title = getString(R.string.pref_dynamic_colors),
            summary = if (ThemeUtils.supportsDynamicColors) {
                getString(R.string.pref_dynamic_colors_sub)
            } else {
                getString(R.string.pref_dynamic_colors_unsupported)
            },
            switch = true,
            checked = prefs.dynamicColors,
            enabled = ThemeUtils.supportsDynamicColors,
        )
        rows += Item(
            id = ID_THEME,
            icon = R.drawable.ic_qbittorrent_logo,
            title = getString(R.string.pref_theme),
            summary = themeLabel(prefs.themeMode),
        )
        // Interface language: the live AppCompat locale list (not the stored
        // preference) so a change made in the Android 13+ system per-app
        // language picker shows up here too.
        rows += Item(
            id = ID_LANGUAGE,
            icon = R.drawable.ic_language_24px,
            title = getString(R.string.pref_language),
            summary = LocaleUtils.nameOf(LocaleUtils.currentTag(), getString(R.string.language_system)),
        )
        rows += Item(
            id = ID_SHOW_RSS,
            icon = R.drawable.ic_rss_feed_24px,
            title = getString(R.string.pref_show_rss),
            summary = getString(R.string.pref_show_rss_sub),
            switch = true,
            checked = prefs.showRss,
        )
        rows += Item(
            id = ID_SHOW_SEARCH,
            icon = R.drawable.ic_search_24px,
            title = getString(R.string.pref_show_search),
            summary = getString(R.string.pref_show_search_sub),
            switch = true,
            checked = prefs.showSearch,
        )

        // The torrent list refresh is hard-fixed to 1 second (qBC-style
        // live list) — no user-configurable interval row.

        // Engine lifecycle (boot autostart + watchdog) is always-on internal
        // behavior — no toggle rows, the engine is simply managed for the
        // user and only surfaces a retry prompt if it fails to start.

        rows += Header(R.string.settings_about)
        rows += Item(
            id = ID_PYTHON_RUNTIME,
            icon = R.drawable.ic_computer_24px,
            title = getString(R.string.python_runtime_title),
            summary = pythonRuntimeStatusText(PythonRuntime.snapshot(requireContext())),
        )
        // One merged row: the version shows as the summary, tapping opens
        // the About dialog (the two rows were redundant duplicates).
        rows += Item(
            id = ID_ABOUT,
            icon = R.drawable.ic_info_24px,
            title = getString(R.string.about),
            summary = BuildConfig.VERSION_NAME,
        )
        rows += Item(
            id = ID_CHECK_UPDATE,
            icon = R.drawable.ic_refresh_24px,
            title = getString(R.string.check_for_updates),
            summary = null,
        )
        // Stable-channel default: only official (non-prerelease) releases
        // are considered; opting in adds the rolling dev builds
        rows += Item(
            id = ID_CHECK_TEST_UPDATES,
            icon = R.drawable.ic_refresh_24px,
            title = getString(R.string.pref_check_test_updates),
            summary = getString(R.string.pref_check_test_updates_sub),
            switch = true,
            checked = prefs.updateCheckIncludeBeta,
        )
        adapter.submit(rows)
    }

    private fun themeLabel(mode: String): String = when (mode) {
        ThemeUtils.MODE_LIGHT -> getString(R.string.theme_light)
        ThemeUtils.MODE_DARK -> getString(R.string.theme_dark)
        else -> getString(R.string.theme_system)
    }

    // ---------------- interactions ----------------

    private fun onRowClick(item: Item, checked: Boolean) {
        when (item.id) {
            ID_QB_SETTINGS -> push(QBSettingsFragment())
            ID_LOG -> push(LogFragment())

            ID_DYNAMIC_COLORS -> {
                prefs.dynamicColors = checked
                activity?.recreate()
            }

            ID_SHOW_RSS -> prefs.showRss = checked

            ID_SHOW_SEARCH -> prefs.showSearch = checked

            ID_CHECK_TEST_UPDATES -> prefs.updateCheckIncludeBeta = checked

            ID_THEME -> showThemeDialog()

            ID_LANGUAGE -> showLanguageDialog()

            ID_WEBUI_ACCESS -> showWebuiAccessDialog()

            ID_CHECK_UPDATE -> checkUpdate()

            ID_PYTHON_RUNTIME -> showPythonRuntimeDialog()

            ID_ABOUT -> showAboutDialog()
        }
    }

    /** Opens a settings subpage in the same window (in-place push). */
    private fun push(fragment: androidx.fragment.app.Fragment) {
        (activity as? MainActivity)?.pushPage(fragment)
    }

    /**
     * How to reach the bundled engine's WebUI from another device in the
     * same network: LAN address, port and the engine's credentials. The
     * dialog's button copies the address.
     */
    private fun showWebuiAccessDialog() {
        val url = "http://${lanIpAddress() ?: ServerConfig.LOCAL_ENGINE_HOST}:${prefs.enginePort}"
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_webui_access)
            .setMessage(
                getString(
                    R.string.engine_webui_access_fmt,
                    url,
                    prefs.engineUsername,
                    prefs.enginePassword,
                )
            )
            .setPositiveButton(R.string.settings_copy_address) { _, _ ->
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("WebUI", url))
                android.widget.Toast.makeText(
                    requireContext(), R.string.copied_to_clipboard, android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** First site-local IPv4 of the device (for the LAN WebUI URL). */
    private fun lanIpAddress(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun showThemeDialog() {
        val modes = listOf(ThemeUtils.MODE_SYSTEM, ThemeUtils.MODE_LIGHT, ThemeUtils.MODE_DARK)
        val labels = modes.map { themeLabel(it) }.toTypedArray()
        val current = modes.indexOf(prefs.themeMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pref_theme)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.themeMode = modes[which]
                ThemeUtils.applyThemeMode(modes[which])
                dialog.dismiss()
                rebuildRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Single-choice language picker: the system language plus every language
     * the app ships translations for, each under its native name. AppCompat
     * recreates the started activities, so every string switches at once.
     */
    private fun showLanguageDialog() {
        val tags = listOf(LocaleUtils.TAG_SYSTEM) + LocaleUtils.supported.map { it.tag }
        val labels = tags.map { LocaleUtils.nameOf(it, getString(R.string.language_system)) }.toTypedArray()
        val current = tags.indexOf(LocaleUtils.currentTag()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pref_language)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                val tag = tags[which]
                prefs.appLanguage = tag
                LocaleUtils.apply(tag)
                dialog.dismiss()
                rebuildRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- update check ----------------

    private fun checkUpdate() {
        prefs.lastUpdateCheck = System.currentTimeMillis()
        val includeBeta = prefs.updateCheckIncludeBeta
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching { UpdateChecker.check(includeBeta) }
            result
                .onSuccess { update ->
                    if (update != null) showUpdateDialog(update) else showUpdateToast()
                }
                .onFailure { showUpdateToast() }
        }
    }

    private fun showUpdateToast() {
        android.widget.Toast.makeText(
            requireContext(),
            getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    private fun showUpdateDialog(update: UpdateChecker.Update) {
        val notes = if (update.notes.isBlank()) "" else "\n\n" + update.notes.take(600)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.update_available_title))
            .setMessage(getString(R.string.update_available_message, update.version) + notes)
            .setPositiveButton(R.string.update_download) { _, _ ->
                // In-app multi-threaded download + install — no browser,
                // no manual APK download anymore.
                (activity as? androidx.fragment.app.FragmentActivity)
                    ?.let { UpdateInstaller.downloadAndInstall(it, update) }
            }
            .setNeutralButton(R.string.update_release_page) { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(update.htmlUrl)))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAboutDialog() {
        // No version line here: the "Version" settings row right above this
        // dialog already displays it — repeating it was redundant.
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.about)
            .setMessage(R.string.about_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ---------------- Python runtime diagnostics ----------------

    private fun pythonRuntimeStatusText(snapshot: PythonRuntime.Snapshot): String =
        when (snapshot.status) {
            PythonRuntime.Status.AVAILABLE ->
                snapshot.version?.let {
                    getString(R.string.python_runtime_status_ready, it)
                } ?: getString(R.string.python_runtime_status_ready_generic)
            PythonRuntime.Status.MISSING -> getString(R.string.python_runtime_status_missing)
            PythonRuntime.Status.FAILED -> getString(R.string.python_runtime_status_failed)
            PythonRuntime.Status.TESTING -> getString(R.string.python_runtime_status_testing)
            PythonRuntime.Status.UNKNOWN -> getString(R.string.python_runtime_status_unknown)
        }

    /**
     * Runs (or reuses) the once-per-process self-test, then opens the detail
     * dialog. The row summary is refreshed with the result.
     */
    private fun showPythonRuntimeDialog() {
        if (pythonDetailLoading) return
        pythonDetailLoading = true
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = try {
                runCatching { PythonRuntime.ensureSelfTest(appContext) }
                    .getOrElse { PythonRuntime.snapshot(appContext) }
            } finally {
                pythonDetailLoading = false
            }
            if (!isAdded || _binding == null) return@launch
            rebuildRows()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.python_runtime_title)
                .setMessage(pythonRuntimeDetail(snapshot))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun pythonRuntimeDetail(snapshot: PythonRuntime.Snapshot): String {
        val unknown = getString(R.string.python_runtime_value_unknown)
        val zipPath = snapshot.stdlibZipPath ?: unknown
        val zipSize = snapshot.stdlibZipSize
        val selfTest = when (snapshot.selfTestPassed) {
            true -> getString(R.string.python_runtime_selftest_passed)
            false -> getString(R.string.python_runtime_selftest_failed)
            null -> getString(R.string.python_runtime_selftest_not_run)
        }
        return buildList {
            add(getString(R.string.python_runtime_detail_status, pythonRuntimeStatusText(snapshot)))
            add(getString(R.string.python_runtime_detail_interpreter, snapshot.interpreterPath ?: unknown))
            add(getString(R.string.python_runtime_detail_version, snapshot.version ?: unknown))
            add(
                if (zipSize != null) {
                    getString(R.string.python_runtime_detail_stdlib, zipPath, Format.size(zipSize))
                } else {
                    getString(R.string.python_runtime_detail_stdlib_missing, zipPath)
                },
            )
            add(getString(R.string.python_runtime_detail_selftest, selfTest))
            snapshot.selfTestOutput
                ?.takeIf { it.isNotBlank() }
                ?.let { add(getString(R.string.python_runtime_detail_output, it.take(DETAIL_OUTPUT_LIMIT))) }
        }.joinToString("\n")
    }

    // ---------------- adapter ----------------

    /** Section header row. */
    private class Header(val titleRes: Int)

    /** Clickable settings row, optionally carrying a switch. */
    private data class Item(
        val id: Int,
        val icon: Int,
        val title: String,
        val summary: String?,
        val switch: Boolean = false,
        val checked: Boolean = false,
        val enabled: Boolean = true,
    )

    private inner class SettingsRowAdapter(
        private val onClick: (Item, Boolean) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val items = mutableListOf<Any>()
        private val viewTypeHeader = 0
        private val viewTypeRow = 1

        fun submit(newItems: List<Any>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            if (items[position] is Header) viewTypeHeader else viewTypeRow

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == viewTypeHeader) {
                HeaderHolder(inflater.inflate(R.layout.item_settings_header, parent, false))
            } else {
                RowHolder(inflater.inflate(R.layout.item_settings_row, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is Header -> (holder as HeaderHolder).text.setText(item.titleRes)
                is Item -> (holder as RowHolder).bind(item)
            }
        }

        private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
            val text: TextView = view as TextView
        }

        private inner class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val icon: ImageView = view.findViewById(R.id.rowIcon)
            private val title: TextView = view.findViewById(R.id.rowTitle)
            private val summary: TextView = view.findViewById(R.id.rowSummary)
            private val switch: MaterialSwitch = view.findViewById(R.id.rowSwitch)
            private val chevron: ImageView = view.findViewById(R.id.rowChevron)

            fun bind(item: Item) {
                icon.setImageResource(item.icon)
                title.text = item.title
                if (item.summary.isNullOrBlank()) {
                    summary.visibility = View.GONE
                } else {
                    summary.visibility = View.VISIBLE
                    summary.text = item.summary
                }
                itemView.isEnabled = item.enabled
                itemView.alpha = if (item.enabled) 1f else 0.45f
                if (item.switch) {
                    switch.visibility = View.VISIBLE
                    chevron.visibility = View.GONE
                    switch.isChecked = item.checked
                    switch.isEnabled = item.enabled
                } else {
                    switch.visibility = View.GONE
                    chevron.visibility = if (item.enabled) View.VISIBLE else View.GONE
                }
                itemView.setOnClickListener {
                    if (item.switch) {
                        switch.isChecked = !switch.isChecked
                    }
                    onClick(item, if (item.switch) switch.isChecked else false)
                }
            }
        }
    }

    companion object {
        private const val ID_QB_SETTINGS = 1
        private const val ID_DYNAMIC_COLORS = 2
        private const val ID_THEME = 3
        private const val ID_LANGUAGE = 15
        private const val ID_SHOW_RSS = 5
        private const val ID_SHOW_SEARCH = 13
        private const val ID_WEBUI_ACCESS = 7
        private const val ID_CHECK_UPDATE = 9
        private const val ID_ABOUT = 10
        private const val ID_LOG = 12
        private const val ID_CHECK_TEST_UPDATES = 14
        private const val ID_PYTHON_RUNTIME = 15

        /** Upper bound for the self-test excerpt in the diagnostics dialog. */
        private const val DETAIL_OUTPUT_LIMIT = 1200
    }
}
