package io.github.xixka.qbittorrent.ui.search

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.xixka.qbittorrent.R
import io.github.xixka.qbittorrent.data.ServiceLocator
import io.github.xixka.qbittorrent.databinding.ActivitySearchBinding
import io.github.xixka.qbittorrent.databinding.ItemSearchPluginSelectBinding
import io.github.xixka.qbittorrent.model.SearchPlugin
import io.github.xixka.qbittorrent.ui.main.MainActivity
import kotlinx.coroutines.launch

/**
 * Search start screen, element-level qBitController SearchStartScreen parity:
 * full-width outlined query field and category exposed-dropdown (leading
 * icons tinted primary, the category icon follows the selection), plugin
 * scope radio group (enabled / all / manually select) inside an outlined box
 * with per-plugin checkbox cards below, plugins reload on pull-to-refresh,
 * and the toolbar carries the qBC action set (plugins, start). Starting a
 * search pushes [SearchResultFragment], which runs the engine job — exactly
 * like qBC's two-screen split.
 */
class SearchFragment : Fragment() {

    private var _binding: ActivitySearchBinding? = null
    private val binding get() = _binding!!

    private var plugins: List<SearchPlugin> = emptyList()
    private val selectedPlugins = mutableSetOf<String>()

    /** (code, label) category pairs, qBC's search categories. */
    private val categories = listOf(
        "all" to R.string.search_cat_all,
        "anime" to R.string.search_cat_anime,
        "books" to R.string.search_cat_books,
        "games" to R.string.search_cat_games,
        "movies" to R.string.search_cat_movies,
        "music" to R.string.search_cat_music,
        "pictures" to R.string.search_cat_pictures,
        "software" to R.string.search_cat_software,
        "tv" to R.string.search_cat_tv,
    )

    /** qBC: a leading icon per category, shown in the dropdown field. */
    private val categoryIcons = listOf(
        R.drawable.ic_category_24px,
        R.drawable.ic_animation_24px,
        R.drawable.ic_book_24px,
        R.drawable.ic_sports_esports_24px,
        R.drawable.ic_movie_24px,
        R.drawable.ic_music_note_24px,
        R.drawable.ic_image_24px,
        R.drawable.ic_computer_24px,
        R.drawable.ic_tv_24px,
    )

    private var categoryLabels: List<Pair<String, String>> = emptyList()

    private var pluginAdapter: PluginSelectAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivitySearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (isTabRoot) {
            // bottom-navigation destination (qBC parity): nothing to pop,
            // the app bar carries no back arrow
            binding.appBar.navigationIcon = null
        } else {
            binding.appBar.setNavigationOnClickListener { (activity as? MainActivity)?.popPage() }
        }
        binding.appBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.search_plugins_menu -> {
                    (activity as? MainActivity)?.pushPage(SearchPluginsFragment())
                    true
                }
                R.id.search_start_menu -> {
                    startSearch()
                    true
                }
                else -> false
            }
        }

        // localized category labels + qBC-style dropdown wiring
        categoryLabels = categories.map { pair ->
            pair.first to getString(pair.second)
        }
        binding.searchCategoryDropdown?.apply {
            setAdapter(
                ArrayAdapter(
                    requireContext(),
                    com.google.android.material.R.layout.m3_auto_complete_simple_item,
                    categoryLabels.map { it.second },
                ),
            )
            setOnItemClickListener { _, _, position, _ ->
                categoryIcons.getOrNull(position)?.let { icon ->
                    binding.searchCategoryLayout?.setStartIconDrawable(
                        ContextCompat.getDrawable(requireContext(), icon),
                    )
                }
            }
            setText(categoryLabels.firstOrNull()?.second ?: "", false)
        }

        arguments?.getString(ARG_PATTERN)?.let { binding.searchPattern?.setText(it) }

        val pluginList = binding.pluginSelectList
        pluginList.layoutManager = LinearLayoutManager(requireContext())
        pluginAdapter = PluginSelectAdapter()
        pluginList.adapter = pluginAdapter
        // qBC LazyColumn verticalArrangement = 8dp between plugin cards
        val spacing = (8 * resources.displayMetrics.density).toInt()
        pluginList.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: android.graphics.Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                outRect.bottom = spacing
            }
        })

        binding.pluginScopeGroup.setOnCheckedChangeListener { _, _ -> syncPluginSelectionUi() }

        binding.swipeRefresh.setOnRefreshListener { loadPlugins() }

        // Abnormal-only runtime banner: hidden while the bundled Python
        // runtime is unknown/being checked/working.
        bindPythonRuntimeBanner(
            binding.pythonRuntimeBanner.root,
            binding.pythonRuntimeBanner.runtimeBannerText,
            viewLifecycleOwner,
            requireContext(),
        )

        loadPlugins()

        // entry from the home screen with a preset query: jump straight to
        // the results screen (qBC starts the search on the results screen)
        val preset = arguments?.getString(ARG_PATTERN)?.trim().orEmpty()
        if (preset.isNotEmpty()) {
            binding.searchPattern?.setText(preset)
            (activity as? MainActivity)?.pushPage(
                SearchResultFragment.newInstance(preset, selectedCategory(), selectedPluginScope()),
            )
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun loadPlugins() {
        lifecycleScope.launch {
            val appContext = requireContext().applicationContext
            val loaded = runCatching {
                ServiceLocator.repository(appContext).searchPlugins()
            }.getOrDefault(emptyList())
            // the fragment outlives its view during rotation
            if (_binding == null) return@launch
            plugins = loaded
            selectedPlugins.removeAll { name -> plugins.none { it.name == name } }
            pluginAdapter?.notifyDataSetChanged()
            binding.swipeRefresh.isRefreshing = false
            syncPluginSelectionUi()
        }
    }

    /** qBC: the plugin picker only shows for the "manually select" scope. */
    private fun syncPluginSelectionUi() {
        val manual = binding.pluginScopeSelect?.isChecked == true
        binding.pluginSelectList?.visibility = if (manual) View.VISIBLE else View.GONE
        if (manual) pluginAdapter?.notifyDataSetChanged()
    }

    private fun selectedCategory(): String {
        val text = binding.searchCategoryDropdown?.text?.toString() ?: return "all"
        return categoryLabels.firstOrNull { it.second == text }?.first ?: "all"
    }

    /** qBC pluginsParam: "enabled" / "all" / the picked names joined by "|". */
    private fun selectedPluginScope(): String {
        val scope = when {
            binding.pluginScopeEnabled?.isChecked == true -> "enabled"
            binding.pluginScopeAll?.isChecked == true -> "all"
            else -> "selected"
        }
        return if (scope == "selected") selectedPlugins.joinToString("|") else scope
    }

    private fun startSearch() {
        val pattern = binding.searchPattern?.text?.toString()?.trim().orEmpty()
        if (pattern.isEmpty()) {
            binding.searchPatternLayout?.error = getString(R.string.rss_required)
            return
        }
        (activity as? MainActivity)?.pushPage(
            SearchResultFragment.newInstance(pattern, selectedCategory(), selectedPluginScope()),
        )
    }

    /** qBC PluginItem: checkbox card, highlighted when picked. */
    private inner class PluginSelectAdapter :
        RecyclerView.Adapter<PluginSelectAdapter.Holder>() {

        inner class Holder(private val b: ItemSearchPluginSelectBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(plugin: SearchPlugin) {
                b.pluginName.text = plugin.fullName.ifBlank { plugin.name }
                b.pluginCheck.isChecked = plugin.name in selectedPlugins
                b.card.setCardBackgroundColor(
                    if (plugin.name in selectedPlugins) {
                        com.google.android.material.color.MaterialColors.getColor(
                            b.card, com.google.android.material.R.attr.colorSecondaryContainer,
                        )
                    } else {
                        com.google.android.material.color.MaterialColors.getColor(
                            b.card, com.google.android.material.R.attr.colorSurfaceContainer,
                        )
                    },
                )
                b.card.setOnClickListener {
                    if (plugin.name in selectedPlugins) {
                        selectedPlugins.remove(plugin.name)
                    } else {
                        selectedPlugins.add(plugin.name)
                    }
                    b.pluginCheck.isChecked = plugin.name in selectedPlugins
                    b.card.setCardBackgroundColor(
                        if (plugin.name in selectedPlugins) {
                            com.google.android.material.color.MaterialColors.getColor(
                                b.card, com.google.android.material.R.attr.colorSecondaryContainer,
                            )
                        } else {
                            com.google.android.material.color.MaterialColors.getColor(
                                b.card, com.google.android.material.R.attr.colorSurfaceContainer,
                            )
                        },
                    )
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemSearchPluginSelectBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) =
            holder.bind(plugins[position])

        override fun getItemCount() = plugins.size
    }

    /** True when hosted as the bottom-navigation search tab (not pushed). */
    private val isTabRoot: Boolean
        get() = arguments?.getBoolean(ARG_AS_TAB) == true

    companion object {
        private const val ARG_PATTERN = "pattern"
        private const val ARG_AS_TAB = "as_tab"

        fun newInstance(pattern: String?): SearchFragment =
            SearchFragment().apply {
                arguments = Bundle().apply { putString(ARG_PATTERN, pattern) }
            }

        /** Bottom-navigation tab root (MainActivity TAB_SEARCH). */
        fun newTabRoot(): SearchFragment =
            SearchFragment().apply {
                arguments = Bundle().apply { putBoolean(ARG_AS_TAB, true) }
            }
    }
}
