package io.github.xixka.qbittorrent.ui.main

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import com.google.android.material.bottomsheet.BottomSheetDialog
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import android.text.Editable
import android.text.TextWatcher
import androidx.appcompat.app.AlertDialog
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.divider.MaterialDividerItemDecoration
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import io.github.xixka.qbittorrent.R
import io.github.xixka.qbittorrent.data.ServiceLocator
import io.github.xixka.qbittorrent.databinding.ActivityMainBinding
import io.github.xixka.qbittorrent.databinding.DialogAddLinkBinding
import io.github.xixka.qbittorrent.databinding.SheetFabMenuBinding
import io.github.xixka.qbittorrent.databinding.HomeDrawerContentBinding
import io.github.xixka.qbittorrent.ui.createtorrent.CreateTorrentActivity
import io.github.xixka.qbittorrent.model.QBCategory
import io.github.xixka.qbittorrent.model.TorrentInfo
import io.github.xixka.qbittorrent.model.ServerState
import io.github.xixka.qbittorrent.qbt.LocalEngineManager
import io.github.xixka.qbittorrent.qbt.LocalEngineService
import io.github.xixka.qbittorrent.ui.addtorrent.AddTorrentActivity
import io.github.xixka.qbittorrent.ui.detail.DetailActivity
import io.github.xixka.qbittorrent.ui.rss.RssFragment
import io.github.xixka.qbittorrent.ui.search.SearchFragment
import io.github.xixka.qbittorrent.ui.settings.SettingsFragment
import io.github.xixka.qbittorrent.util.Format
import io.github.xixka.qbittorrent.util.StorageAccess
import io.github.xixka.qbittorrent.util.ThemeUtils
import io.github.xixka.qbittorrent.util.UpdateChecker
import io.github.xixka.qbittorrent.util.WindowInsetsSide
import io.github.xixka.qbittorrent.util.applyWindowInsets
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/**
 * LibreTorrent-style home screen: navigation drawer with transfer stats and
 * filter chips (status / sorting / added date / categories / tags), search
 * bar, contextual toolbar, FAB popup menu and a bottom navigation that hosts
 * ALL of its destinations IN PLACE (torrents / RSS / settings) — no bottom
 * nav entry ever opens a separate window; sub-pages are pushed onto the
 * same in-place container.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var drawerBinding: HomeDrawerContentBinding
    private val viewModel: TorrentListViewModel by viewModels { TorrentListViewModel.factory(application) }

    private lateinit var adapter: TorrentListAdapter
    private lateinit var searchAdapter: TorrentListAdapter
    private var activeSelectionAdapter: TorrentListAdapter? = null

    private var engineFailurePrompted = false

    /** Update accepted for download, waiting for the install permission. */
    private var pendingUpdate: io.github.xixka.qbittorrent.util.UpdateChecker.Update? = null

    /**
     * "Install unknown apps" system screen. The screen always finishes with
     * RESULT_CANCELED, so the callback re-checks the real permission state:
     * granted → the pending update download starts; otherwise the pending
     * update is dropped (the user can tap Download again).
     */
    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val update = pendingUpdate
        pendingUpdate = null
        // minSdk 26: canRequestPackageInstalls() is always available.
        if (update != null && packageManager.canRequestPackageInstalls()) {
            io.github.xixka.qbittorrent.util.UpdateInstaller.downloadAndInstall(this, update)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // restore an update accepted before the process was reclaimed
        savedInstanceState?.getString(STATE_UPDATE_VERSION)?.let { version ->
            pendingUpdate = io.github.xixka.qbittorrent.util.UpdateChecker.Update(
                version = version,
                versionCode = savedInstanceState.getLong(STATE_UPDATE_CODE),
                htmlUrl = savedInstanceState.getString(STATE_UPDATE_HTML).orEmpty(),
                notes = savedInstanceState.getString(STATE_UPDATE_NOTES).orEmpty(),
                apkUrl = savedInstanceState.getString(STATE_UPDATE_APK),
                apkSize = savedInstanceState.getLong(STATE_UPDATE_SIZE),
            )
        }
        // Edge-to-edge, exactly like LibreTorrent's Utils.enableEdgeToEdge():
        // the AppBarLayout consumes the status bar inset, the bottom
        // navigation is inset-aware (immersive navigation bar).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Material You dynamic colors (default on, Android 12+)
        ThemeUtils.applyDynamicColors(this, ServiceLocator.prefs(this).dynamicColors)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Navigation drawer content (stats + filters), LibreTorrent style
        drawerBinding = HomeDrawerContentBinding.inflate(layoutInflater, binding.navigationView, true)
        // Drawer content starts below the status bar (LibreTorrent parity)
        applyWindowInsets(binding.navigationView, drawerBinding.root)

        adapter = TorrentListAdapter(
            onClick = { openDetail(it) },
            onTogglePause = { t, paused ->
                lifecycleScope.launch {
                    runCatching {
                        val repo = ServiceLocator.repository(this@MainActivity)
                        if (paused) repo.resume(listOf(t.hash)) else repo.pause(listOf(t.hash))
                    }
                }
            },
            onLongClick = { onSelectionChanged(adapter) },
        )
        binding.homeContent.torrentList.layoutManager = LinearLayoutManager(this)
        binding.homeContent.torrentList.adapter = adapter
        binding.homeContent.torrentList.setEmptyView(binding.homeContent.emptyViewTorrentList)
        binding.homeContent.torrentList.setLoadingView(binding.homeContent.loadingViewTorrentList)
        // Inset-aware list decoration, LibreTorrent style (Utils.buildListDivider)
        binding.homeContent.torrentList.addItemDecoration(
            MaterialDividerItemDecoration(this, LinearLayoutManager.VERTICAL).apply {
                dividerInsetStart = 32
                dividerInsetEnd = 32
                isLastItemDecorated = false
            }
        )
        applyWindowInsets(
            child = binding.homeContent.torrentList,
            sideMask = WindowInsetsSide.LEFT or WindowInsetsSide.RIGHT,
        )

        searchAdapter = TorrentListAdapter(
            onClick = { openDetail(it) },
            onTogglePause = { t, paused ->
                lifecycleScope.launch {
                    runCatching {
                        val repo = ServiceLocator.repository(this@MainActivity)
                        if (paused) repo.resume(listOf(t.hash)) else repo.pause(listOf(t.hash))
                    }
                }
            },
            onLongClick = { onSelectionChanged(searchAdapter) },
        )
        binding.homeContent.searchTorrentList.layoutManager = LinearLayoutManager(this)
        binding.homeContent.searchTorrentList.adapter = searchAdapter
        binding.homeContent.searchTorrentList.setEmptyView(binding.homeContent.emptyViewSearchTorrentList)

        // Local search filters the list; a tap on the empty view continues
        // the search with the engine's own search plugins (qBitController)
        binding.homeContent.searchView.setupWithSearchBar(binding.homeContent.searchBar)
        binding.homeContent.emptyViewSearchTorrentList.setOnClickListener {
            binding.homeContent.searchView.hide()
            pushPage(SearchFragment.newInstance(viewModel.searchQuery.ifBlank { null }))
        }
        binding.homeContent.searchBar.setNavigationOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        // No overflow menu: pause/resume-all live as toolbar icons
        // (LibreTorrent home menu parity), everything else in Settings.
        val homeMenuHandler: (android.view.MenuItem) -> Boolean = { item ->
            when (item.itemId) {
                R.id.pause_all_menu -> {
                    lifecycleScope.launch { runCatching { repo().pauseAll() } }
                    true
                }
                R.id.resume_all_menu -> {
                    lifecycleScope.launch { runCatching { repo().resumeAll() } }
                    true
                }
                else -> false
            }
        }
        binding.homeContent.searchBar.setOnMenuItemClickListener(homeMenuHandler)

        binding.homeContent.searchView.editText.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                viewModel.setSearchQuery(v.text.toString().trim())
                true
            } else false
        }

        binding.homeContent.addTorrentFab.setOnClickListener { showFabMenu(it) }

        binding.homeContent.contextualAppBar.setNavigationOnClickListener {
            activeSelectionAdapter?.let {
                it.clearSelection()
                onSelectionChanged(it)
            }
        }
        binding.homeContent.contextualAppBar.setOnMenuItemClickListener { onContextualMenuItem(it.itemId) }

        // Immersive navigation bar: the bottom nav pads itself with the
        // gesture/navigation bar inset instead of leaving a black strip.
        applyWindowInsets(
            child = binding.bottomNavigation,
            sideMask = WindowInsetsSide.BOTTOM,
        )

        binding.bottomNavigation.setOnItemSelectedListener { item ->
            // Swallow programmatic/restore-driven selection changes: only
            // real user taps may switch tabs (showTab would otherwise run
            // during state restoration and wipe the in-place page stack).
            if (navSelectionSuppressed) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.home_nav -> {
                    showTab(TAB_HOME)
                    true
                }
                R.id.search_nav -> {
                    // qBC parity: the engine search is an in-place
                    // destination like the RSS hub
                    showTab(TAB_SEARCH)
                    true
                }
                R.id.rss_nav -> {
                    // the RSS hub is an in-place destination, never a window
                    showTab(TAB_RSS)
                    true
                }
                R.id.settings_nav -> {
                    showTab(TAB_SETTINGS)
                    true
                }
                else -> false
            }
        }

        // Single-activity back navigation: close the search overlay or the
        // drawer, pop in-place sub-pages, return to the torrent list before
        // finally leaving the app.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        binding.homeContent.searchView.isShowing ->
                            binding.homeContent.searchView.hide()

                        binding.drawerLayout.isDrawerOpen(GravityCompat.START) ->
                            binding.drawerLayout.closeDrawer(GravityCompat.START)

                        pageStack.isNotEmpty() -> popPage()

                        currentTab != TAB_HOME -> goHome()

                        else -> finish()
                    }
                }
            },
        )

        restoreFragments(savedInstanceState)

        // RSS section visibility follows the Settings toggle (default on);
        // live changes update the bottom navigation without a restart.
        applyRssVisibility(ServiceLocator.prefs(this).showRss)
        registerRssPrefListener()
        applySearchVisibility(ServiceLocator.prefs(this).showSearch)
        registerSearchPrefListener()

        setupDrawer()
        observeState()

        // Load the bundled engine together with the app — no manual step.
        maybeAutoStartEngine()

        // Non-intrusive daily update check against GitHub Releases (the
        // manual check lives in Settings → About).
        maybeAutoCheckUpdate()
    }

    // ---------------- in-place destinations (single-activity) ----------------

    /** Currently selected bottom-nav tab. */
    private var currentTab = TAB_HOME

    /** True while the nav bar selection is driven by state restoration. */
    private var navSelectionSuppressed = false

    /** Root fragment of each bottom-nav destination. */
    private val tabRoots = mutableMapOf<String, Fragment>()

    /**
     * In-place sub-pages pushed above each destination root, PER TAB —
     * leaving a tab only HIDES its root and sub-pages, nothing is removed,
     * so switching back restores the tab exactly where the user left it
     * (qBC-style multiple back stacks).
     */
    private val pageStacks = mutableMapOf<String, MutableList<Fragment>>()

    /** Sub-page stack of the CURRENT tab. */
    private val pageStack: MutableList<Fragment>
        get() = pageStacks.getOrPut(currentTab) { mutableListOf() }

    private fun repo() = ServiceLocator.repository(this)

    private fun topFragment(): Fragment? =
        pageStack.lastOrNull() ?: tabRoots[currentTab]

    private fun updateContainerVisibility() {
        val showContainer = currentTab != TAB_HOME || pageStack.isNotEmpty()
        binding.homeContent.root.visibility = if (showContainer) View.GONE else View.VISIBLE
        binding.destinationContainer.visibility = if (showContainer) View.VISIBLE else View.GONE
    }

    /**
     * Switches the bottom-navigation destination IN PLACE — the torrent list,
     * the RSS hub and the settings hub are all hosted in the same container,
     * no new window is ever opened. Re-tapping the current tab drops its
     * sub-pages and returns to the tab root.
     */
    private fun showTab(tab: String) {
        if (tab == currentTab) {
            while (pageStack.isNotEmpty()) popPage()
            updateContainerVisibility()
            return
        }
        // qBC-style multiple back stacks: leaving a tab only HIDES its root
        // and sub-pages — nothing is removed, so switching back restores
        // the tab exactly where the user left it.
        val outgoing = currentTab
        val tx = supportFragmentManager.beginTransaction()
        tabRoots[outgoing]?.let { tx.hide(it) }
        pageStacks[outgoing]?.forEach { tx.hide(it) }
        currentTab = tab
        if (tab == TAB_HOME) {
            // the torrent-list tab hosts sub-pages too (torrent details) —
            // show ONLY the top of the stack: the pages below it stay
            // hidden exactly as pushPage left them, or their text ghosts
            // through the top page's transparent list background
            pageStacks[TAB_HOME]?.lastOrNull()?.let { tx.show(it) }
            tx.commitAllowingStateLoss()
            updateContainerVisibility()
        } else {
            val tag = ROOT_TAG_PREFIX + tab
            val existing = supportFragmentManager.findFragmentByTag(tag)
            if (existing == null) {
                val root = createTabRoot(tab)
                tabRoots[tab] = root
                tx.add(R.id.destination_container, root, tag)
            } else {
                tabRoots[tab] = existing
            }
            // Stack invariant (the one pushPage maintains): exactly ONE
            // visible fragment per tab — the TOP of the stack, or the
            // root when no pages were pushed. Returning to a tab must
            // not reveal the fragments under the top: the results
            // screen's list background is transparent, so a visible
            // start screen underneath ghosts its text through the page
            // (and vice versa), which looked like a broken overlay.
            val top = pageStacks[tab]?.lastOrNull() ?: tabRoots[tab]
            top?.let { tx.show(it) }
            tx.commitAllowingStateLoss()
            updateContainerVisibility()
        }
    }

    private fun createTabRoot(tab: String): Fragment = when (tab) {
        TAB_SEARCH -> io.github.xixka.qbittorrent.ui.search.SearchFragment.newTabRoot()
        TAB_RSS -> RssFragment()
        TAB_SETTINGS -> SettingsFragment()
        else -> throw IllegalArgumentException("unknown tab $tab")
    }

    // ---------------- RSS section visibility ----------------

    /** Hides or shows the RSS tab of the bottom navigation. */
    private fun applyRssVisibility(show: Boolean) {
        binding.bottomNavigation.menu.findItem(R.id.rss_nav)?.isVisible = show
        // keep the RSS fragments' lifecycle in sync: a merely GONE
        // container leaves them STARTED, still running their inner work
        val tx = supportFragmentManager.beginTransaction()
        if (show) {
            // re-enabling the section may only reveal its fragments when
            // its tab is the CURRENT destination — and only the TOP of
            // its stack, never the pages under it (stack invariant)
            if (currentTab == TAB_RSS) {
                (pageStacks[TAB_RSS]?.lastOrNull() ?: tabRoots[TAB_RSS])?.let { tx.show(it) }
            }
        } else {
            tabRoots[TAB_RSS]?.let { root -> tx.hide(root) }
            pageStacks[TAB_RSS]?.forEach { page -> tx.hide(page) }
        }
        tx.commitAllowingStateLoss()
        if (!show && currentTab == TAB_RSS) {
            // the visible tab vanished from the nav: return to the list
            navSelectionSuppressed = true
            currentTab = TAB_HOME
            updateContainerVisibility()
            binding.bottomNavigation.selectedItemId = R.id.home_nav
            navSelectionSuppressed = false
        }
    }

    /** Reacts to Settings toggling the RSS section while the app runs. */
    private fun registerRssPrefListener() {
        val prefs = ServiceLocator.prefs(this)
        rssPrefListener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == io.github.xixka.qbittorrent.data.Prefs.KEY_SHOW_RSS) {
                    runOnUiThread { applyRssVisibility(prefs.showRss) }
                }
            }
        prefs.registerChangeListener(rssPrefListener!!)
    }

    private var rssPrefListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * Shows / hides the SEARCH TAB of the bottom navigation (qBC parity:
     * the engine search is a first-level destination, exactly like the
     * RSS tab). The home screen keeps its search bar — that one filters
     * the local torrent list and is independent of this toggle.
     */
    private fun applySearchVisibility(show: Boolean) {
        binding.bottomNavigation.menu.findItem(R.id.search_nav)?.isVisible = show
        // keep the tab fragments' lifecycle in sync: a merely GONE
        // container leaves them STARTED, still running their inner work
        val tx = supportFragmentManager.beginTransaction()
        if (show) {
            // re-enabling the section may only reveal its fragments when
            // its tab is the CURRENT destination — and only the TOP of
            // its stack, never the pages under it (stack invariant)
            if (currentTab == TAB_SEARCH) {
                (pageStacks[TAB_SEARCH]?.lastOrNull() ?: tabRoots[TAB_SEARCH])?.let { tx.show(it) }
            }
        } else {
            tabRoots[TAB_SEARCH]?.let { root -> tx.hide(root) }
            pageStacks[TAB_SEARCH]?.forEach { page -> tx.hide(page) }
        }
        tx.commitAllowingStateLoss()
        if (!show && currentTab == TAB_SEARCH) {
            // the visible tab vanished from the nav: return to the list
            navSelectionSuppressed = true
            currentTab = TAB_HOME
            updateContainerVisibility()
            binding.bottomNavigation.selectedItemId = R.id.home_nav
            navSelectionSuppressed = false
        }
    }

    private fun registerSearchPrefListener() {
        val prefs = ServiceLocator.prefs(this)
        searchPrefListener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == io.github.xixka.qbittorrent.data.Prefs.KEY_SHOW_SEARCH) {
                    runOnUiThread { applySearchVisibility(prefs.showSearch) }
                }
            }
        prefs.registerChangeListener(searchPrefListener!!)
    }

    private var searchPrefListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * Pushes an in-place sub-page (settings sub-screens, RSS articles, engine
     * search, plugins) on top of the current destination — still no window.
     */
    fun pushPage(fragment: Fragment) {
        val top = topFragment()
        val tx = supportFragmentManager.beginTransaction()
        top?.let { tx.hide(it) }
        // the page tag encodes the owning tab so a recreation can route
        // surviving sub-pages back into the right per-tab stack
        tx.add(R.id.destination_container, fragment, PAGE_TAG_PREFIX + currentTab)
        tx.commitAllowingStateLoss()
        pageStack += fragment
        updateContainerVisibility()
    }

    fun popPage(): Boolean {
        if (pageStack.isEmpty()) return false
        val top = pageStack.removeAt(pageStack.lastIndex)
        val tx = supportFragmentManager.beginTransaction()
        tx.remove(top)
        topFragment()?.let { tx.show(it) }
        tx.commitAllowingStateLoss()
        updateContainerVisibility()
        return true
    }

    /** Bottom-nav / toolbar-arrow "back to torrents" (other tabs' stacks survive). */
    fun goHome() {
        if (currentTab == TAB_HOME) {
            while (pageStack.isNotEmpty()) popPage()
            updateContainerVisibility()
        } else {
            showTab(TAB_HOME)
        }
        if (binding.bottomNavigation.selectedItemId != R.id.home_nav) {
            binding.bottomNavigation.selectedItemId = R.id.home_nav
        }
    }

    /**
     * Re-attaches tab roots / sub-pages surviving an activity recreation
     * (theme change, dynamic-color toggle, night-mode switch, rotation).
     *
     * The current tab is restored from the explicitly saved state: the
     * BottomNavigationView restores its selected item only in
     * onRestoreInstanceState — AFTER onCreate — so reading it here would
     * always yield the default (home) tab and dump the user back on the
     * torrent list, which is exactly what happened when toggling dynamic
     * colors from Settings.
     */
    private fun restoreFragments(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        listOf(TAB_SEARCH, TAB_RSS, TAB_SETTINGS).forEach { tab ->
            supportFragmentManager.findFragmentByTag(ROOT_TAG_PREFIX + tab)?.let {
                tabRoots[tab] = it
            }
        }
        val roots = tabRoots.values.toSet()
        // surviving sub-pages are routed back into their owning tab's
        // stack via the PAGE_TAG_PREFIX tag pushPage stamped them with
        supportFragmentManager.fragments
            .filter { it.id == R.id.destination_container && it !in roots }
            .forEach { frag ->
                val tag = frag.tag
                if (tag != null && tag.startsWith(PAGE_TAG_PREFIX)) {
                    pageStacks.getOrPut(tag.removePrefix(PAGE_TAG_PREFIX)) { mutableListOf() } += frag
                }
            }
        val savedTab = savedInstanceState.getString(STATE_CURRENT_TAB)
        currentTab = when (savedTab) {
            TAB_SEARCH -> TAB_SEARCH
            TAB_RSS -> TAB_RSS
            TAB_SETTINGS -> TAB_SETTINGS
            else -> when (binding.bottomNavigation.selectedItemId) {
                R.id.search_nav -> TAB_SEARCH
                R.id.rss_nav -> TAB_RSS
                R.id.settings_nav -> TAB_SETTINGS
                else -> TAB_HOME
            }
        }
        // Sync the nav bar selection without dispatching a listener-driven
        // showTab() — the fragment hidden/shown flags survived recreation
        // already, only the container visibility has to be re-derived.
        navSelectionSuppressed = true
        binding.bottomNavigation.selectedItemId = when (currentTab) {
            TAB_SEARCH -> R.id.search_nav
            TAB_RSS -> R.id.rss_nav
            TAB_SETTINGS -> R.id.settings_nav
            else -> R.id.home_nav
        }
        navSelectionSuppressed = false
        updateContainerVisibility()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CURRENT_TAB, currentTab)
        // the accepted-but-uninstalled update must survive the settings
        // round-trip (the activity can be reclaimed while the user grants
        // the install permission) or the download silently never starts
        pendingUpdate?.let { u ->
            outState.putString(STATE_UPDATE_VERSION, u.version)
            outState.putLong(STATE_UPDATE_CODE, u.versionCode)
            outState.putString(STATE_UPDATE_HTML, u.htmlUrl)
            outState.putString(STATE_UPDATE_NOTES, u.notes.take(20_000))
            outState.putString(STATE_UPDATE_APK, u.apkUrl)
            outState.putLong(STATE_UPDATE_SIZE, u.apkSize)
        }
    }

    override fun onDestroy() {
        rssPrefListener?.let {
            runCatching { ServiceLocator.prefs(this).unregisterChangeListener(it) }
        }
        rssPrefListener = null
        searchPrefListener?.let {
            runCatching { ServiceLocator.prefs(this).unregisterChangeListener(it) }
        }
        searchPrefListener = null
        super.onDestroy()
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        // The nav view re-selects its saved item here; keep that restore-time
        // dispatch away from showTab() so pushed sub-pages are not popped.
        navSelectionSuppressed = true
        super.onRestoreInstanceState(savedInstanceState)
        navSelectionSuppressed = false
    }

    // ---------------- quick speed limits ----------------

    /**
     * Quick speed-limit sheet reachable from the drawer, right under the
     * transfer statistics: alternative-speed toggle plus global
     * download/upload limits, applied immediately via
     * /api/v2/transfer/setDownloadLimit + setUploadLimit — no restart.
     */
    private fun showSpeedLimitDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_speed_limit, null)
        val altSwitch =
            view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.altSpeedSwitch)
        val dlInput = view.findViewById<TextInputEditText>(R.id.download_limit)
        val upInput = view.findViewById<TextInputEditText>(R.id.upload_limit)

        val transfer = viewModel.state.value.transfer
        altSwitch.isChecked = transfer?.useAltSpeedLimits == true
        dlInput.setText((transfer?.dlRateLimit ?: 0L).coerceAtLeast(0L).div(1024L).toString())
        upInput.setText((transfer?.upRateLimit ?: 0L).coerceAtLeast(0L).div(1024L).toString())

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speed_limits)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val repo = ServiceLocator.repository(this@MainActivity)
                    val result = runCatching {
                        dlInput.text?.toString()?.trim()?.toLongOrNull()?.let {
                            if (it >= 0) repo.setDownloadLimit(it * 1024)
                        }
                        upInput.text?.toString()?.trim()?.toLongOrNull()?.let {
                            if (it >= 0) repo.setUploadLimit(it * 1024)
                        }
                        if (altSwitch.isChecked != (transfer?.useAltSpeedLimits == true)) {
                            repo.toggleAltSpeedLimits()
                        }
                    }
                    Toast.makeText(
                        this@MainActivity,
                        if (result.isSuccess) R.string.speed_limits_applied
                        else R.string.speed_limits_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                    viewModel.refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- statistics popup (qBitController parity) ----------------

    /**
     * qBitController-style statistics dialog, popped up by tapping the
     * drawer's "listening port" / "DHT nodes" stat rows — user, cache and
     * performance statistics from /sync/maindata's server_state. This is a
     * plain popup window, not a pushed page, and it is the only statistics
     * entry point (no duplicate row in Settings).
     */
    private fun showStatisticsDialog() {
        lifecycleScope.launch {
            val state = runCatching { repo().serverState() }.getOrNull()
            if (state == null) {
                Toast.makeText(this@MainActivity, R.string.error_connection, Toast.LENGTH_SHORT).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.stats)
                .setMessage(buildStatisticsText(state))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun buildStatisticsText(s: ServerState): String = buildString {
        appendLine(getString(R.string.stats_category_user))
        statLine(R.string.stats_all_time_upload, Format.size(s.allTimeUpload))
        statLine(R.string.stats_all_time_download, Format.size(s.allTimeDownload))
        statLine(R.string.stats_all_time_share_ratio, s.globalRatio)
        statLine(R.string.stats_session_waste, Format.size(s.sessionWaste))
        statLine(R.string.stats_connected_peers, s.connectedPeers.toString())
        appendLine()
        appendLine(getString(R.string.stats_category_cache))
        statLine(R.string.stats_read_cache_hits, s.readCacheHits + "%")
        statLine(R.string.stats_total_buffer_size, Format.size(s.bufferSize))
        appendLine()
        appendLine(getString(R.string.stats_category_performance))
        statLine(R.string.stats_write_cache_overload, s.writeCacheOverload + "%")
        statLine(R.string.stats_read_cache_overload, s.readCacheOverload + "%")
        statLine(R.string.stats_queued_io_jobs, s.queuedIOJobs.toString())
        statLine(R.string.stats_average_time_in_queue, getString(R.string.stats_ms_format, s.averageTimeInQueue))
        statLine(R.string.stats_total_queued_size, Format.size(s.queuedSize))
    }

    private fun StringBuilder.statLine(labelRes: Int, value: String) {
        append(getString(labelRes)).append(": ").appendLine(value)
    }

    // ---------------- update check (GitHub Releases) ----------------

    private fun maybeAutoCheckUpdate() {
        val prefs = ServiceLocator.prefs(this)
        if (System.currentTimeMillis() - prefs.lastUpdateCheck < UPDATE_CHECK_INTERVAL_MS) return
        ServiceLocator.prefs(this).lastUpdateCheck = System.currentTimeMillis()
        lifecycleScope.launch {
            val includeBeta = prefs.updateCheckIncludeBeta
            val result = runCatching { UpdateChecker.check(includeBeta) }
            val alive = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            result
                .onSuccess { update ->
                    if (update != null && alive) showUpdateDialog(update)
                }
        }
    }

    private fun showUpdateDialog(update: UpdateChecker.Update) {
        val notes = if (update.notes.isBlank()) "" else "\n\n" + update.notes.take(600)
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title))
            .setMessage(getString(R.string.update_available_message, update.version) + notes)
            .setPositiveButton(R.string.update_download) { _, _ ->
                // In-app multi-threaded download + install — no browser,
                // no manual APK download. The "install unknown apps" grant
                // is requested BEFORE any bytes are downloaded: the user is
                // sent to the system screen first and the download starts
                // automatically on return.
                if (packageManager.canRequestPackageInstalls()) {
                    io.github.xixka.qbittorrent.util.UpdateInstaller.downloadAndInstall(this, update)
                } else {
                    pendingUpdate = update
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.update_install)
                        .setMessage(R.string.update_install_permission_download_hint)
                        .setPositiveButton(R.string.update_install_open_settings) { _, _ ->
                            installPermissionLauncher.launch(
                                Intent(
                                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName"),
                                )
                            )
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> pendingUpdate = null }
                        .show()
                }
            }
            .setNeutralButton(R.string.update_release_page) { _, _ -> openUrl(update.htmlUrl) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- contextual action mode ----------------

    private fun onContextualMenuItem(itemId: Int): Boolean {
        val selectionAdapter = activeSelectionAdapter ?: return true
        val hashes = selectionAdapter.selectedHashes()
        if (hashes.isEmpty()) return true
        val repo = ServiceLocator.repository(this)
        when (itemId) {
            R.id.pause_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.pause(hashes) }; viewModel.refresh() }
            R.id.resume_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.resume(hashes) }; viewModel.refresh() }
            R.id.delete_torrent_menu -> confirmDelete(hashes, selectionAdapter)
            R.id.set_category_torrent_menu -> showSetCategoryDialog(hashes)
            R.id.set_tags_torrent_menu -> showSetTagsDialog(hashes)
            R.id.force_recheck_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.recheck(hashes) }; viewModel.refresh() }
            R.id.force_announce_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.reannounce(hashes) }; viewModel.refresh() }
            R.id.queue_top_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.topPriority(hashes) }; viewModel.refresh() }
            R.id.queue_increase_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.increasePriority(hashes) }; viewModel.refresh() }
            R.id.queue_decrease_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.decreasePriority(hashes) }; viewModel.refresh() }
            R.id.queue_bottom_torrent_menu ->
                lifecycleScope.launch { runCatching { repo.bottomPriority(hashes) }; viewModel.refresh() }
            R.id.set_location_torrent_menu -> showSetLocationDialog(hashes)
            R.id.select_all_torrent_menu -> {
                selectionAdapter.selectAll(selectionAdapter.currentList)
                onSelectionChanged(selectionAdapter)
            }
            R.id.select_inverse_torrent_menu -> {
                selectionAdapter.invertSelection(selectionAdapter.currentList)
                onSelectionChanged(selectionAdapter)
            }
            else -> return false
        }
        return true
    }

    /**
     * qBittorrent WebUI context-menu parity: multi-select "set location"
     * moves every selected torrent to the typed path (the field is
     * pre-filled with the first selected torrent's current save path).
     */
    private fun showSetLocationDialog(hashes: List<String>) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_input, null)
        val input = view.findViewById<TextInputEditText>(R.id.input)
        val hashSet = hashes.toSet()
        viewModel.state.value.torrents.firstOrNull { it.hash in hashSet }?.let {
            input?.setText(it.savePath)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_location)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val path = input?.text?.toString()?.trim().orEmpty()
                if (path.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching {
                            ServiceLocator.repository(this@MainActivity).setLocation(hashes, path)
                        }
                        viewModel.refresh()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun onSelectionChanged(selectionAdapter: TorrentListAdapter) {
        activeSelectionAdapter?.takeIf { it !== selectionAdapter }?.clearSelection()
        activeSelectionAdapter = selectionAdapter.takeIf { it.selectedCount() > 0 }
        val count = activeSelectionAdapter?.selectedCount() ?: 0
        if (count > 0 && selectionAdapter === searchAdapter) {
            binding.homeContent.contextualAppBarContainer.bringToFront()
        }
        binding.homeContent.contextualAppBarContainer.visibility =
            if (count > 0) View.VISIBLE else View.GONE
        binding.homeContent.appBarLayout.visibility =
            if (count > 0) View.GONE else View.VISIBLE
        binding.homeContent.contextualAppBar.title = getString(R.string.selected_count, count)
    }

    private fun showFabMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        // A bottom sheet replaces the old PopupMenu: the popup opened
        // downward from the screen-bottom FAB and was clipped/covered by the
        // bottom navigation, while a bottom sheet always expands upward and
        // can never be blocked. It also scales with the extra entries
        // (create torrent).
        val sheet = BottomSheetDialog(this)
        val content = SheetFabMenuBinding.inflate(layoutInflater)
        content.actionAddLink.setOnClickListener {
            sheet.dismiss()
            showAddLinkDialog()
        }
        content.actionOpenFile.setOnClickListener {
            sheet.dismiss()
            pickTorrentFile()
        }
        content.actionCreateTorrent.setOnClickListener {
            sheet.dismiss()
            CreateTorrentActivity.start(this)
        }
        sheet.setContentView(content.root)
        sheet.show()
    }

    private fun showAddLinkDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_link, null)
        val linkInput = view.findViewById<TextInputEditText>(R.id.link)
        view.findViewById<View>(R.id.clipboard_button)?.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            (cm.primaryClip?.getItemAt(0)?.coerceToText(this))?.let { linkInput.setText(it) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_link)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val link = linkInput.text?.toString()?.trim().orEmpty()
                if (link.isNotEmpty()) AddTorrentActivity.start(this, link)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickTorrentFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-bittorrent", "application/octet-stream"))
        }
        try {
            startActivityForResult(intent, PICK_TORRENT_FILE)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_no_file_manager, Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_TORRENT_FILE && resultCode == RESULT_OK) {
            data?.data?.let { AddTorrentActivity.start(this, uri = it) }
        }
    }

    // ---------------- drawer ----------------

    private fun setupDrawer() {
        val d = drawerBinding

        d.sortDirectionToggleButton.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) viewModel.setSortDirection(checkedId == R.id.sort_desc_button)
        }
        // The XML pre-checks "descending" at inflate time — before this
        // listener exists, so no callback fired for it. Re-check from the
        // view-model so the highlighted direction matches the actual order.
        d.sortDirectionToggleButton.check(
            if (viewModel.sortDescending) R.id.sort_desc_button else R.id.sort_asc_button,
        )

        d.statusClearButton.setOnClickListener { d.drawerStatusChipGroup.clearCheck(); viewModel.setStatusFilter(null) }
        d.categoriesClearButton.setOnClickListener { d.drawerCategoriesChipGroup.clearCheck(); viewModel.setCategory(null) }
        d.tagsClearButton.setOnClickListener { d.drawerTagsChipGroup.clearCheck(); viewModel.setTag(null) }

        d.drawerStatusChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            viewModel.setStatusFilter(
                when (checkedIds.firstOrNull()) {
                    R.id.drawer_status_all -> StatusFilter.ALL
                    R.id.drawer_status_downloading -> StatusFilter.DOWNLOADING
                    R.id.drawer_status_seeding -> StatusFilter.SEEDING
                    R.id.drawer_status_completed -> StatusFilter.COMPLETED
                    R.id.drawer_status_resumed -> StatusFilter.RESUMED
                    R.id.drawer_status_paused -> StatusFilter.PAUSED
                    R.id.drawer_status_active -> StatusFilter.ACTIVE
                    R.id.drawer_status_inactive -> StatusFilter.INACTIVE
                    R.id.drawer_status_stalled -> StatusFilter.STALLED
                    R.id.drawer_status_checking -> StatusFilter.CHECKING
                    R.id.drawer_status_moving -> StatusFilter.MOVING
                    R.id.drawer_status_error -> StatusFilter.ERROR
                    else -> null
                }
            )
        }

        d.drawerSortingChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            viewModel.setSortField(
                when (checkedIds.firstOrNull()) {
                    R.id.drawer_sorting_name -> SortField.NAME
                    R.id.drawer_sorting_size -> SortField.SIZE
                    R.id.drawer_sorting_progress -> SortField.PROGRESS
                    R.id.drawer_sorting_ETA -> SortField.ETA
                    R.id.drawer_sorting_ratio -> SortField.RATIO
                    R.id.drawer_sorting_peers -> SortField.PEERS
                    R.id.drawer_sorting_dl_speed -> SortField.DL_SPEED
                    R.id.drawer_sorting_up_speed -> SortField.UP_SPEED
                    R.id.drawer_sorting_uploaded -> SortField.UPLOADED
                    R.id.drawer_sorting_completion_date -> SortField.COMPLETION_DATE
                    else -> SortField.DATE_ADDED
                }
            )
        }

        d.drawerCategoriesChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val id = checkedIds.firstOrNull()
            viewModel.setCategory(
                when (id) {
                    R.id.no_category_chip -> ""
                    null -> null
                    else -> group.findViewById<Chip?>(id)?.tag as? String
                }
            )
        }

        d.drawerTagsChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val id = checkedIds.firstOrNull()
            viewModel.setTag(
                when (id) {
                    R.id.no_tags_chip -> ""
                    null -> null
                    else -> group.findViewById<Chip?>(id)?.tag as? String
                }
            )
        }

        d.addCategoryButton.setOnClickListener { showCategoriesManager() }
        d.addTagButton.setOnClickListener { showAddTagDialog() }

        // Quick speed limits: the speed-display rows under the transfer
        // stats open the limits dialog (requirement: speed limits live at
        // the speed display, no extra rows, no menu entry).
        d.statRowDownload.setOnClickListener { showSpeedLimitDialog() }
        d.statRowUpload.setOnClickListener { showSpeedLimitDialog() }
        // LibreTorrent drawer stats rows: tapping the download/upload rows
        // opens the quick speed-limit sheet; tapping the listening-port and
        // DHT rows pops up the qBitController-style statistics dialog (the
        // ONLY statistics entry — there is no duplicate one in Settings).
        // Listeners sit on the full-width row containers so the whole row
        // stays the touch target, not just the right-aligned value.
        d.statRowPort.setOnClickListener { showStatisticsDialog() }
        d.statRowDht.setOnClickListener { showStatisticsDialog() }
    }

    // ---------------- categories (qBC parity: name + save path +
    // incomplete-torrent path tri-state) ----------------

    /** The user's category form input (create/edit dialog output). */
    private data class CategoryInput(
        val name: String,
        val savePath: String,
        /** null = follow the global setting, true/false = explicit on/off. */
        val downloadPathEnabled: Boolean?,
        val downloadPath: String,
    ) {
        /** downloadPath is only sent to the engine while the mode is "on". */
        val downloadPathField: String?
            get() = downloadPath.takeIf { downloadPathEnabled == true }
    }

    /**
     * Assign or clear a category on the selected torrents, qBittorrent
     * context-menu style: pick an existing category, create a new one, or
     * remove the assignment entirely.
     */
    private fun showSetCategoryDialog(hashes: List<String>) {
        val existing = viewModel.state.value.categories
        val options = mutableListOf<String>()
        options += getString(R.string.category_new)
        if (existing.isNotEmpty()) {
            options += existing
            options += getString(R.string.category_remove)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_category)
            .setItems(options.toTypedArray()) { _, which ->
                val picked = options[which]
                when {
                    picked == getString(R.string.category_new) ->
                        promptCategory { input -> createAndApplyCategory(hashes, input) }

                    picked == getString(R.string.category_remove) ->
                        applyCategory(hashes, "")

                    else -> applyCategory(hashes, picked)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * "New category" from the torrent context menu: the WebUI first REGISTERS
     * the category through the dynamic categories API (name + save path +
     * incomplete-path settings) and only then assigns it. Previously this
     * path threw the typed save path away and relied on setCategory's
     * implicit auto-create, so a category made here never got its own path —
     * the dynamic-API creation the round-18 commit message promised was
     * effectively missing.
     */
    private fun createAndApplyCategory(hashes: List<String>, input: CategoryInput) {
        lifecycleScope.launch {
            runCatching {
                ServiceLocator.repository(this@MainActivity).createCategory(
                    input.name,
                    input.savePath,
                    input.downloadPathEnabled,
                    input.downloadPathField,
                )
            }
            applyCategory(hashes, input.name)
        }
    }

    private fun applyCategory(hashes: List<String>, category: String) {
        lifecycleScope.launch {
            val result = runCatching {
                ServiceLocator.repository(this@MainActivity).setCategory(hashes, category)
            }
            Toast.makeText(
                this@MainActivity,
                if (result.isSuccess) R.string.category_applied else R.string.category_apply_failed,
                Toast.LENGTH_SHORT,
            ).show()
            viewModel.refresh()
        }
    }

    /**
     * Create/edit category dialog, qBC CreateEditCategoryDialog parity:
     * name + save path + the incomplete-torrent path tri-state (dropdown
     * "follow the global setting / on / off") + the incomplete path field,
     * which is only editable while the mode is "on". OK validates first —
     * an empty name shows the inline error and KEEPS the dialog open
     * (qBC behavior) instead of silently dismissing.
     */
    private fun promptCategory(
        titleRes: Int = R.string.add_category,
        initial: QBCategory? = null,
        onConfirm: (CategoryInput) -> Unit,
    ) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_category, null)
        val nameLayout = view.findViewById<TextInputLayout>(R.id.category_name_layout)
        val nameInput = view.findViewById<TextInputEditText>(R.id.category_name)
        val pathInput = view.findViewById<TextInputEditText>(R.id.category_save_path)
        val modeInput =
            view.findViewById<MaterialAutoCompleteTextView>(R.id.category_download_path_mode)
        val dlPathLayout =
            view.findViewById<TextInputLayout>(R.id.category_download_path_layout)
        val dlPathInput = view.findViewById<TextInputEditText>(R.id.category_download_path)

        if (initial == null) {
            // New category: hint the server's default save location so the
            // user knows what "leave blank" resolves to. It goes on the
            // LAYOUT as placeholderText — a second android:hint on the
            // EditText would overlap the floating label.
            lifecycleScope.launch {
                runCatching {
                    val def = ServiceLocator.repository(this@MainActivity).defaultSavePath()
                    dlPathLayout?.placeholderText = def
                }
            }
        } else {
            nameInput?.setText(initial.name)
            pathInput?.setText(initial.savePath)
            dlPathInput?.setText(initial.downloadPath)
        }

        // Tri-state dropdown: 0 = follow global setting, 1 = on, 2 = off
        val modes = listOf(
            getString(R.string.category_download_path_default),
            getString(R.string.category_download_path_enabled),
            getString(R.string.category_download_path_disabled),
        )
        var mode = when (initial?.downloadPathEnabled) {
            true -> 1
            false -> 2
            else -> 0
        }
        fun syncModeUi() {
            modeInput?.setText(modes[mode], false)
            // The incomplete-path field only makes sense (and only edits)
            // while the mode is explicitly "on".
            dlPathLayout?.isEnabled = mode == 1
        }
        modeInput?.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, modes)
        )
        modeInput?.setOnItemClickListener { _, _, position, _ ->
            mode = position
            syncModeUi()
        }
        syncModeUi()

        // Typing after an error clears it immediately.
        nameInput?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                nameLayout?.error = null
            }
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(view)
            // The click handler is replaced after show() so a blank name
            // can keep the dialog open (default buttons auto-dismiss).
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val input = CategoryInput(
                name = nameInput?.text?.toString()?.trim().orEmpty(),
                savePath = pathInput?.text?.toString()?.trim().orEmpty(),
                downloadPathEnabled = when (mode) {
                    1 -> true
                    2 -> false
                    else -> null
                },
                downloadPath = if (mode == 1) {
                    dlPathInput?.text?.toString()?.trim().orEmpty()
                } else {
                    ""
                },
            )
            if (input.name.isEmpty()) {
                nameLayout?.error = getString(R.string.category_name_empty_error)
            } else {
                nameLayout?.error = null
                dialog.dismiss()
                onConfirm(input)
            }
        }
    }

    /** Long-press a category chip to rename or delete it. */
    private fun showManageCategoryDialog(name: String) {
        val options = arrayOf(
            getString(R.string.category_rename),
            getString(R.string.category_delete),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(options) { _, which ->
                if (which == 0) showRenameCategoryDialog(name) else confirmDeleteCategory(name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRenameCategoryDialog(name: String) {
        lifecycleScope.launch {
            // Prefill every field from the live categories API — the
            // incomplete-path tri-state included.
            val existing = runCatching { repo().categories() }
                .getOrNull()?.get(name) ?: QBCategory(name = name)
            promptCategory(
                titleRes = R.string.category_rename,
                initial = existing,
            ) { input ->
                lifecycleScope.launch {
                    runCatching {
                        val repo = ServiceLocator.repository(this@MainActivity)
                        if (input.name == name) {
                            // Pure path edit — the API has a dedicated
                            // editCategory endpoint (qBC EditCategory).
                            repo.editCategory(
                                name,
                                input.savePath,
                                input.downloadPathEnabled,
                                input.downloadPathField,
                            )
                        } else {
                            // Renaming = create the new category, move the
                            // torrents, then drop the old one (the WebUI does
                            // the same dance because the API has no direct
                            // rename).
                            val hashes = viewModel.state.value.torrents
                                .filter { it.category == name }
                                .map { it.hash }
                            repo.createCategory(
                                input.name,
                                input.savePath,
                                input.downloadPathEnabled,
                                input.downloadPathField,
                            )
                            if (hashes.isNotEmpty()) repo.setCategory(hashes, input.name)
                            repo.removeCategory(name)
                        }
                    }
                    viewModel.refresh()
                }
            }
        }
    }

    private fun confirmDeleteCategory(name: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.category_delete)
            .setMessage(getString(R.string.category_delete_confirm, name))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        ServiceLocator.repository(this@MainActivity).removeCategory(name)
                    }
                    if (viewModel.category == name) {
                        drawerBinding.drawerCategoriesChipGroup.clearCheck()
                        viewModel.setCategory(null)
                    }
                    viewModel.refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddCategoryDialog() {
        promptCategory { input ->
            lifecycleScope.launch {
                runCatching {
                    ServiceLocator.repository(this@MainActivity).createCategory(
                        input.name,
                        input.savePath,
                        input.downloadPathEnabled,
                        input.downloadPathField,
                    )
                }
                viewModel.refresh()
            }
        }
    }

    /**
     * Categories manager (分流): every row — name, save path and torrent
     * count — is generated live from the official categories API, so the
     * screen always mirrors the bundled engine.
     */
    private fun showCategoriesManager() {
        lifecycleScope.launch {
            val cats = runCatching { repo().categories() }.getOrDefault(emptyMap())
            val counts = viewModel.state.value.torrents
                .filter { it.category.isNotBlank() }
                .groupingBy { it.category }.eachCount()
            val list = LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.dialog_categories_manager, null)
                .findViewById<LinearLayout>(R.id.categories_list)
            if (cats.isEmpty()) {
                val empty = MaterialTextView(this@MainActivity).apply {
                    setTextAppearance(
                        com.google.android.material.R.style.TextAppearance_Material3_BodyMedium
                    )
                    setTextColor(
                        com.google.android.material.color.MaterialColors.getColor(
                            this, android.R.attr.textColorSecondary
                        )
                    )
                    text = getString(R.string.categories_empty)
                    setPadding(48, 32, 48, 32)
                }
                list.addView(empty)
            } else {
                for ((name, meta) in cats.toSortedMap()) {
                    val row = LayoutInflater.from(this@MainActivity)
                        .inflate(R.layout.item_category_row, list, false)
                    row.findViewById<MaterialTextView>(R.id.category_row_name).text = name
                    val pathText = meta.savePath.ifBlank { "—" }
                    val count = counts[name] ?: 0
                    row.findViewById<MaterialTextView>(R.id.category_row_path).text =
                        getString(R.string.category_torrents_fmt, count) + " · " + pathText
                    row.setOnClickListener { showManageCategoryDialog(name) }
                    list.addView(row)
                }
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.categories)
                .setView(list.parent as View)
                .setPositiveButton(R.string.add_category) { d, _ ->
                    d.dismiss()
                    showAddCategoryDialog()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    // ---------------- tags (qBC parity) ----------------

    /** Assign tags to the selected torrents, qBC context-menu style. */
    private fun showSetTagsDialog(hashes: List<String>) {
        val existing = viewModel.state.value.tags
        val checked = hashes.map { hash ->
            viewModel.state.value.torrents.firstOrNull { it.hash == hash }?.tags.orEmpty()
        }.flatMap { it.split(',').map { t -> t.trim() } }.filter { it.isNotEmpty() }.toSet()

        val names = existing.toTypedArray()
        val state = checked.toMutableSet()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_tags)
            .setMultiChoiceItems(names, names.map { it in state }.toBooleanArray()) { _, which, isChecked ->
                if (isChecked) state.add(names[which]) else state.remove(names[which])
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val repo = ServiceLocator.repository(this@MainActivity)
                    runCatching {
                        if (state.isNotEmpty()) repo.addTags(hashes, state.toList())
                    }
                    Toast.makeText(this@MainActivity, R.string.tag_applied, Toast.LENGTH_SHORT).show()
                    viewModel.refresh()
                }
            }
            .setNeutralButton(R.string.tag_clear) { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        ServiceLocator.repository(this@MainActivity)
                            .removeTags(hashes, existing)
                    }
                    viewModel.refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddTagDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_input, null)
        val input = view.findViewById<TextInputEditText>(R.id.input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_tag)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching {
                            ServiceLocator.repository(this@MainActivity).createTags(listOf(name))
                        }
                        viewModel.refresh()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Long-press a tag chip: rename is done via delete+create. */
    private fun showManageTagDialog(name: String) {
        val options = arrayOf(getString(R.string.tag_delete))
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(options) { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        ServiceLocator.repository(this@MainActivity).deleteTags(listOf(name))
                    }
                    if (viewModel.tag == name) {
                        drawerBinding.drawerTagsChipGroup.clearCheck()
                        viewModel.setTag(null)
                    }
                    viewModel.refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- state rendering ----------------

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    // gate the poll loop: no list traffic while backgrounded
                    viewModel.setPollingActive(true)
                    awaitCancellation()
                } finally {
                    viewModel.setPollingActive(false)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    private fun render(state: ListUiState) {
        binding.homeContent.torrentList.setLoading(state.loading)
        adapter.submitList(state.torrents)
        searchAdapter.submitList(
            if (viewModel.searchQuery.isBlank()) emptyList() else state.torrents
        )

        val prefs = ServiceLocator.prefs(this)
        maybePromptForStorageAccess()
        val emptyText = when {
            state.authError -> R.string.empty_auth_error
            state.engineFailed -> R.string.engine_start_failed
            !state.connected -> R.string.engine_starting
            else -> R.string.torrent_list_empty
        }
        binding.homeContent.emptyViewTorrentList.setText(emptyText)

        // Only prompt once per failure episode when the engine actually dies.
        if (state.engineFailed && !engineFailurePrompted) {
            engineFailurePrompted = true
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.engine_start_failed)
                .setMessage(LocalEngineManager.lastError ?: getString(R.string.engine_start_failed))
                .setPositiveButton(R.string.settings_engine_start) { _, _ ->
                    runCatching { LocalEngineService.start(this) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else if (!state.engineFailed) {
            engineFailurePrompted = false
        }

        val d = drawerBinding
        // LibreTorrent parity: the stat rows are ALWAYS rebound — a null
        // transfer (connection dropped, engine restarting) zeroes them
        // instead of leaving the last poll's values frozen on screen.
        //
        // Line format matches LibreTorrent's drawer strings: the
        // download/upload rows read "size • speed" (the icon carries the
        // direction), the port/DHT rows read "label: value" — labels come
        // from the already-translated row strings so no locale loses them.
        val t = state.transfer
        d.sessionDownloadStat.text =
            "${Format.size(t?.dlInfoData ?: 0L)} • ${Format.speed(t?.dlInfoSpeed ?: 0L)}"
        d.sessionUploadStat.text =
            "${Format.size(t?.upInfoData ?: 0L)} • ${Format.speed(t?.upInfoSpeed ?: 0L)}"
        d.sessionDhtNodesStat.text = buildString {
            append(getString(R.string.drawer_stat_dht)).append(": ").append(t?.dhtNodes ?: 0L)
            state.freeSpace?.let { free ->
                append("  •  ").append(getString(R.string.drawer_stat_space))
                    .append(": ").append(Format.size(free))
            }
        }
        // Listening port: the bundled engine's WebUI port — LibreTorrent
        // drawer row. The engine's resident memory rides along as a bare value.
        val listenPort = prefs.enginePort
        d.sessionListenPortStat.text = buildString {
            append(getString(R.string.listen_port_stat)).append(": ").append(listenPort)
            state.engineRss?.let { rss ->
                append("  •  ").append(Format.size(rss))
            }
        }

        updateDrawerChips(state.categories, state.tags)
    }

    /**
     * One prompt per process: the bundled engine downloads into the
     * configured engine save path (the PUBLIC Download/qbittorrent folder by
     * default), and raw-path writes there need "All files access"
     * (Android 11+) / the classic WRITE grant (Android 9-10). Without it
     * every download fails with a write error.
     */
    private fun maybePromptForStorageAccess() {
        if (storagePromptShown) return
        if (StorageAccess.isGranted(this)) {
            storagePromptShown = true
            return
        }
        storagePromptShown = true
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_access_title)
            .setMessage(getString(R.string.storage_access_message, ServiceLocator.prefs(this).engineSavePath))
            .setPositiveButton(R.string.storage_access_grant) { _, _ ->
                val legacy = StorageAccess.legacyRuntimePermission
                if (legacy != null) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity, arrayOf(legacy), REQUEST_STORAGE
                    )
                } else {
                    StorageAccess.allFilesSettingsIntent(this@MainActivity)?.let {
                        runCatching { startActivity(it) }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_STORAGE) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) R.string.storage_access_granted
                else R.string.storage_access_denied,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun updateDrawerChips(categories: List<String>, tags: List<String>) {
        updateChips(
            group = drawerBinding.drawerCategoriesChipGroup,
            keepId = R.id.no_category_chip,
            names = categories,
            onManage = { showManageCategoryDialog(it) },
        )
        updateChips(
            group = drawerBinding.drawerTagsChipGroup,
            keepId = R.id.no_tags_chip,
            names = tags,
            onManage = { showManageTagDialog(it) },
        )
    }

    private fun updateChips(
        group: com.google.android.material.chip.ChipGroup,
        keepId: Int,
        names: List<String>,
        onManage: (String) -> Unit,
    ) {
        // Chips are keyed by name and REUSED across the 1 s poll refreshes
        // so a checked chip keeps both its checked state and its view id
        // (recreating them every poll would silently drop the selection).
        //
        // Each dynamic chip gets a generated view id: the checked-state
        // listener resolves the tapped chip via findViewById(id) — without
        // an id every chip registers as NO_ID and the listener would always
        // resolve whichever no-id chip is first in the group, i.e. tapping
        // ANY category/tag chip filtered by the FIRST one.
        val existing = HashMap<String, Chip>()
        group.children.forEach { child ->
            if (child.id != keepId && child is Chip) {
                (child.tag as? String)?.let { name -> existing[name] = child }
            }
        }
        val wanted = names.toSet()
        // drop chips whose category/tag no longer exists on the server
        group.children.filter { it.id != keepId }.toList().forEach { child ->
            val name = (child as? Chip)?.tag as? String
            if (name == null || name !in wanted) group.removeView(child)
        }
        if (names.isEmpty()) return
        names.forEach { name ->
            if (name !in existing) {
                val chip = LayoutInflater.from(this)
                    .inflate(R.layout.item_tag_chip, group, false) as Chip
                chip.id = View.generateViewId()
                chip.text = name
                chip.tag = name
                chip.setOnLongClickListener {
                    onManage(name)
                    true
                }
                group.addView(chip)
            }
        }
    }

    // ---------------- delete ----------------

    private fun confirmDelete(hashes: List<String>, selectionAdapter: TorrentListAdapter) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_delete_torrent, null)
        val deleteFiles = view.findViewById<MaterialCheckBox>(R.id.delete_with_downloaded_files)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_dialog_title)
            .setView(view)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        ServiceLocator.repository(this@MainActivity).delete(hashes, deleteFiles.isChecked)
                    }
                    selectionAdapter.clearSelection()
                    onSelectionChanged(selectionAdapter)
                    viewModel.refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openDetail(t: TorrentInfo) {
        DetailActivity.start(this, t.hash, t.name)
    }

    /** Starts the bundled engine once per process. */
    private fun maybeAutoStartEngine() {
        if (engineAutoStarted) return
        engineAutoStarted = true
        if (LocalEngineManager.isSupported(this) && !LocalEngineManager.isRunning()) {
            runCatching { LocalEngineService.start(this) }
        }
    }

    companion object {
        private const val PICK_TORRENT_FILE = 42

        /** Runtime request id of the legacy (pre-R) storage permission. */
        private const val REQUEST_STORAGE = 43

        /** One-shot per process so the storage prompt is never nagging. */
        @Volatile
        private var storagePromptShown = false

        /** Auto update check frequency. */
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

        /** Per-process guard so stopping the engine is respected until relaunch. */
        @Volatile
        private var engineAutoStarted = false

        private const val TAB_HOME = "home"
        private const val TAB_SEARCH = "search"
        private const val TAB_RSS = "rss"
        private const val TAB_SETTINGS = "settings"
        private const val ROOT_TAG_PREFIX = "root_"

        /** Tag prefix pushPage stamps sub-pages with (encodes the owning tab). */
        private const val PAGE_TAG_PREFIX = "page_"

        /** Saved bottom-nav tab, restored after activity recreation. */
        private const val STATE_CURRENT_TAB = "state_current_tab"
        private const val STATE_UPDATE_VERSION = "state_update_version"
        private const val STATE_UPDATE_CODE = "state_update_code"
        private const val STATE_UPDATE_HTML = "state_update_html"
        private const val STATE_UPDATE_NOTES = "state_update_notes"
        private const val STATE_UPDATE_APK = "state_update_apk"
        private const val STATE_UPDATE_SIZE = "state_update_size"
    }
}
