package com.nuvio.tv.ui.screens.library

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")

data class LibraryTypeTab(
    val key: String,
    val label: String
) {
    companion object {
        const val ALL_KEY = "__all__"
        val All = LibraryTypeTab(key = ALL_KEY, label = "")
    }
}

enum class LibrarySortOption(
    val key: String,
    val labelResId: Int
) {
    ADDED_DESC("added_desc", R.string.library_sort_added_desc),
    ADDED_ASC("added_asc", R.string.library_sort_added_asc),
    TITLE_ASC("title_asc", R.string.library_sort_title_asc),
    TITLE_DESC("title_desc", R.string.library_sort_title_desc);

    companion object {
        val LocalOptions = listOf(ADDED_DESC, ADDED_ASC, TITLE_ASC, TITLE_DESC)
    }
}

enum class LibraryWatchedFilter(val key: String, val labelResId: Int) {
    ALL("all", R.string.library_watched_filter_all),
    WATCHED("watched", R.string.library_watched_filter_watched),
    UNWATCHED("unwatched", R.string.library_watched_filter_unwatched);
}

data class FilterOption(
    val key: String,
    val label: String,
    val count: Int
)

data class LibraryUiState(
    val allItems: List<LibraryEntry> = emptyList(),
    val visibleItems: List<LibraryEntry> = emptyList(),
    val availableTypeTabs: List<LibraryTypeTab> = emptyList(),
    val availableSortOptions: List<LibrarySortOption> = LibrarySortOption.LocalOptions,
    val selectedTypeTab: LibraryTypeTab? = null,
    val selectedSortOption: LibrarySortOption = LibrarySortOption.ADDED_DESC,
    val sortSelectionVersion: Long = 0L,
    val availableGenres: List<FilterOption> = emptyList(),
    val availableYears: List<FilterOption> = emptyList(),
    val selectedGenre: String? = null,
    val selectedYear: String? = null,
    val selectedWatchedFilter: LibraryWatchedFilter = LibraryWatchedFilter.ALL,
    val watchedMovieIds: Set<String> = emptySet(),
    val watchedSeriesIds: Set<String> = emptySet(),
    val isNuvioAccount: Boolean = false,
    val posterCardWidthDp: Int = 126,
    val posterCardCornerRadiusDp: Int = 12,
    val isLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val errorMessage: String? = null,
    val transientMessage: String? = null,
    val customPosterUrlPattern: String = "",
    val customPosterEnabledScreens: Set<com.nuvio.tv.core.poster.CustomPosterScreen> =
        com.nuvio.tv.core.poster.CustomPosterScreen.ALL
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val metaRepository: com.nuvio.tv.domain.repository.MetaRepository,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val libraryPreferences: LibraryPreferences,
    private val authManager: AuthManager,
    private val watchProgressRepository: com.nuvio.tv.domain.repository.WatchProgressRepository,
    private val watchedSeriesStateHolder: com.nuvio.tv.data.local.WatchedSeriesStateHolder,
    private val profileManager: com.nuvio.tv.core.profile.ProfileManager,
    val posterOptions: com.nuvio.tv.ui.components.posteroptions.PosterOptionsController,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val _watchedMovieIds = MutableStateFlow<Set<String>>(emptySet())
    val watchedMovieIds: StateFlow<Set<String>> = _watchedMovieIds.asStateFlow()
    val watchedSeriesIds: StateFlow<Set<String>> = watchedSeriesStateHolder.fullyWatchedSeriesIds

    private var messageClearJob: Job? = null
    private var selectedSortOverride: Pair<Int, LibrarySortOption>? = null

    init {
        posterOptions.bind(viewModelScope)
        observeLayoutPreferences()
        observeLibraryData()
        viewModelScope.launch {
            profileManager.activeProfileId.collect { profileId ->
                if (selectedSortOverride?.first != profileId) selectedSortOverride = null
            }
        }
        viewModelScope.launch {
            watchProgressRepository.observeWatchedMovieIds()
                .collect { ids ->
                    _watchedMovieIds.value = ids
                    _uiState.update { current ->
                        current.copy(watchedMovieIds = ids).withVisibleItems()
                    }
                }
        }
        viewModelScope.launch {
            watchedSeriesStateHolder.fullyWatchedSeriesIds
                .collect { ids ->
                    _uiState.update { current ->
                        current.copy(watchedSeriesIds = ids).withVisibleItems()
                    }
                }
        }
    }

    private val metaPrefetchedIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var metaPrefetchJob: Job? = null

    /**
     * Prefetch meta from addons in background when an item receives focus.
     * Warms the MetaRepository cache so the detail screen loads instantly.
     * Debounced to avoid flooding the network during rapid scrolling.
     */
    fun prefetchMetaOnFocus(id: String, type: String) {
        if (id.isBlank() || id in metaPrefetchedIds) return
        metaPrefetchJob?.cancel()
        metaPrefetchJob = viewModelScope.launch {
            delay(150)
            if (id in metaPrefetchedIds) return@launch
            metaPrefetchedIds.add(id)
            val meta = metaRepository.getMetaFromAllAddons(type = type, id = id)
                .first { it !is com.nuvio.tv.core.network.NetworkResult.Loading }
            watchProgressRepository.getAllEpisodeProgress(id.substringBefore(":")).first()
            (meta as? com.nuvio.tv.core.network.NetworkResult.Success)?.data?.let {
                com.nuvio.tv.core.image.warmDetailArtworkOnDisk(context, it.background, it.logo)
            }
        }
    }

    fun setScreenVisible(visible: Boolean) = Unit

    fun getCachedBackdrop(id: String, type: String): String? {
        return metaRepository.getCachedMeta(type, id)?.backdropUrl
    }

    fun onSelectTypeTab(tab: LibraryTypeTab) {
        _uiState.update { current ->
            val updated = current.copy(selectedTypeTab = tab)
            updated.withVisibleItems()
        }
        viewModelScope.launch {
            libraryPreferences.setLastSelectedType(tab.key)
        }
    }

    fun onSelectGenre(key: String?) {
        _uiState.update { current ->
            val updated = current.copy(selectedGenre = key)
            updated.withVisibleItems()
        }
    }

    fun onSelectYear(key: String?) {
        _uiState.update { current ->
            val updated = current.copy(selectedYear = key)
            updated.withVisibleItems()
        }
    }

    fun onSelectWatchedFilter(filter: LibraryWatchedFilter) {
        _uiState.update { current ->
            val updated = current.copy(selectedWatchedFilter = filter)
            updated.withVisibleItems()
        }
    }

    fun onSelectSortOption(option: LibrarySortOption) {
        val profileId = profileManager.activeProfileId.value
        selectedSortOverride = profileId to option
        _uiState.update { current ->
            val nextVersion = if (current.selectedSortOption != option) {
                current.sortSelectionVersion + 1L
            } else {
                current.sortSelectionVersion
            }
            val updated = current.copy(
                selectedSortOption = option,
                sortSelectionVersion = nextVersion
            )
            updated.withVisibleItems()
        }
        viewModelScope.launch {
            if (profileManager.activeProfileId.value == profileId) libraryPreferences.setSortOption(option.key)
        }
    }

    fun onRefresh() {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            setTransientMessage(context.getString(R.string.library_syncing_library))
            runCatching {
                libraryRepository.refreshNow()
                setTransientMessage(context.getString(R.string.library_synced))
            }.onFailure { error ->
                setError(error.message ?: context.getString(R.string.library_error_refresh_failed))
            }
        }
    }

    fun onClearTransientMessage() {
        _uiState.update { it.copy(transientMessage = null) }
    }

    private fun observeLibraryData() {
        viewModelScope.launch {
            combine(
                libraryRepository.isSyncing,
                libraryRepository.libraryItems,
                libraryPreferences.sortOption,
                authManager.authState,
                libraryPreferences.lastSelectedType
            ) { isSyncing, items, persistedSortKey, authState, persistedTypeKey ->
                DataBundle(
                    isSyncing = isSyncing,
                    items = items,
                    persistedSortKey = persistedSortKey,
                    authState = authState,
                    persistedTypeKey = persistedTypeKey
                )
            }.collectLatest { bundle ->
                val (isSyncing, items, persistedSortKey, authState, persistedTypeKey) = bundle
                _uiState.update { current ->
                    val nextSelectedType = current.selectedTypeTab
                        ?: persistedTypeKey?.let { key -> LibraryTypeTab(key = key, label = "") }
                        ?: LibraryTypeTab.All.copy(label = context.getString(R.string.library_type_all))
                    val sortOptions = LibrarySortOption.LocalOptions
                    val persistedSort = persistedSortKey?.let { key ->
                        LibrarySortOption.entries.find { it.key == key }
                    }
                    val sessionSort = selectedSortOverride?.takeIf { it.first == profileManager.activeProfileId.value }?.second
                    val nextSelectedSort = (sessionSort ?: persistedSort ?: current.selectedSortOption)
                        .takeIf { it in sortOptions }
                        ?: LibrarySortOption.ADDED_DESC

                    val updated = current.copy(
                        allItems = items,
                        availableSortOptions = sortOptions,
                        selectedTypeTab = nextSelectedType,
                        selectedSortOption = nextSelectedSort,
                        isNuvioAccount = authState is AuthState.FullAccount,
                        isSyncing = isSyncing,
                        isLoading = isSyncing && items.isEmpty()
                    )
                    updated.withVisibleItems()
                }
            }
        }
    }

    private fun observeLayoutPreferences() {
        viewModelScope.launch {
            combine(
                layoutPreferenceDataStore.posterCardWidthDp,
                layoutPreferenceDataStore.posterCardCornerRadiusDp
            ) { widthDp, cornerRadiusDp ->
                widthDp to cornerRadiusDp
            }.collectLatest { (widthDp, cornerRadiusDp) ->
                _uiState.update { current ->
                    if (current.posterCardWidthDp == widthDp &&
                        current.posterCardCornerRadiusDp == cornerRadiusDp
                    ) {
                        current
                    } else {
                        current.copy(
                            posterCardWidthDp = widthDp,
                            posterCardCornerRadiusDp = cornerRadiusDp
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            layoutPreferenceDataStore.customPosterUrlPattern
                .distinctUntilChanged()
                .collectLatest { pattern ->
                    _uiState.update { current ->
                        if (current.customPosterUrlPattern == pattern) current
                        else current.copy(customPosterUrlPattern = pattern).withVisibleItems()
                    }
                }
        }
        viewModelScope.launch {
            layoutPreferenceDataStore.customPosterEnabledScreens
                .distinctUntilChanged()
                .collectLatest { screens ->
                    _uiState.update { current ->
                        if (current.customPosterEnabledScreens == screens) current
                        else current.copy(customPosterEnabledScreens = screens).withVisibleItems()
                    }
                }
        }
    }

    private data class DataBundle(
        val isSyncing: Boolean,
        val items: List<LibraryEntry>,
        val persistedSortKey: String?,
        val authState: AuthState,
        val persistedTypeKey: String? = null
    )

    private fun setError(message: String) {
        _uiState.update { it.copy(errorMessage = message, transientMessage = message) }
        messageClearJob?.cancel()
        messageClearJob = viewModelScope.launch {
            delay(2800)
            _uiState.update { it.copy(transientMessage = null) }
        }
    }

    private fun setTransientMessage(message: String) {
        _uiState.update { it.copy(transientMessage = message, errorMessage = null) }
        messageClearJob?.cancel()
        messageClearJob = viewModelScope.launch {
            delay(2200)
            _uiState.update { it.copy(transientMessage = null) }
        }
    }

    private fun prettifyTypeLabel(key: String): String {
        return key
            .replace('_', ' ')
            .replace('-', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { token ->
                token.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }
            .ifBlank { context.getString(R.string.type_unknown) }
    }

    private fun LibraryEntry.extractYear(): String? =
        releaseInfo?.let { YEAR_REGEX.find(it)?.value }

    private fun LibraryUiState.withVisibleItems(): LibraryUiState {
        val result = withVisibleItemsOnce()
        // A genre or year that no longer exists is cleared, so filter again without it.
        return if (result.selectedGenre != selectedGenre || result.selectedYear != selectedYear) {
            result.withVisibleItemsOnce()
        } else {
            result
        }
    }

    private fun LibraryUiState.withVisibleItemsOnce(): LibraryUiState {
        val listFiltered = allItems

        // Type filter
        val selectedTypeKey = selectedTypeTab?.key
        val typeFiltered = listFiltered.filter { entry ->
            selectedTypeKey == null ||
                selectedTypeKey == LibraryTypeTab.ALL_KEY ||
                (entry.mediaCategory ?: entry.type).trim().lowercase(Locale.ROOT) == selectedTypeKey
        }

        // Genre filter
        val genreFiltered = if (selectedGenre != null) {
            typeFiltered.filter { entry ->
                entry.genres.any { it.equals(selectedGenre, ignoreCase = true) }
            }
        } else {
            typeFiltered
        }

        // Year filter
        val yearFiltered = if (selectedYear != null) {
            genreFiltered.filter { entry -> entry.extractYear() == selectedYear }
        } else {
            genreFiltered
        }

        // Watched status filter
        val watchedFiltered = when (selectedWatchedFilter) {
            LibraryWatchedFilter.ALL -> yearFiltered
            LibraryWatchedFilter.WATCHED -> yearFiltered.filter { entry ->
                val isMovie = entry.type.equals("movie", ignoreCase = true)
                if (isMovie) watchedMovieIds.contains(entry.id)
                else watchedSeriesIds.contains(entry.id)
            }
            LibraryWatchedFilter.UNWATCHED -> yearFiltered.filter { entry ->
                val isMovie = entry.type.equals("movie", ignoreCase = true)
                if (isMovie) !watchedMovieIds.contains(entry.id)
                else !watchedSeriesIds.contains(entry.id)
            }
        }

        // Genre counts
        val itemsForGenreCounts = if (selectedYear != null) {
            typeFiltered.filter { it.extractYear() == selectedYear }
        } else {
            typeFiltered
        }
        val genreCounts = mutableMapOf<String, Int>()
        itemsForGenreCounts.forEach { entry ->
            entry.genres.forEach { genre ->
                val normalized = genre.trim()
                if (normalized.isNotBlank()) {
                    genreCounts[normalized] = (genreCounts[normalized] ?: 0) + 1
                }
            }
        }
        val genreOptions = genreCounts.entries
            .sortedBy { it.key.lowercase(Locale.ROOT) }
            .map { (genre, count) -> FilterOption(key = genre, label = genre, count = count) }

        // Year counts
        val itemsForYearCounts = if (selectedGenre != null) {
            typeFiltered.filter { entry ->
                entry.genres.any { it.equals(selectedGenre, ignoreCase = true) }
            }
        } else {
            typeFiltered
        }
        val yearCounts = mutableMapOf<String, Int>()
        itemsForYearCounts.forEach { entry ->
            val year = entry.extractYear() ?: return@forEach
            yearCounts[year] = (yearCounts[year] ?: 0) + 1
        }
        val yearOptions = yearCounts.entries
            .sortedByDescending { it.key }
            .map { (year, count) -> FilterOption(key = year, label = year, count = count) }

        // Type tab counts
        val itemsForTypeCounts = listFiltered.filter { entry ->
            val genreMatch = selectedGenre == null || entry.genres.any { it.equals(selectedGenre, ignoreCase = true) }
            val yearMatch = selectedYear == null || entry.extractYear() == selectedYear
            genreMatch && yearMatch
        }

        // Sort
        val sorted = when (selectedSortOption) {
            LibrarySortOption.ADDED_DESC -> watchedFiltered.sortedWith(
                compareByDescending<LibraryEntry> { it.listedAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id } }
                    .thenBy { it.id }
            )
            LibrarySortOption.ADDED_ASC -> watchedFiltered.sortedWith(
                compareBy<LibraryEntry> { it.listedAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id } }
                    .thenBy { it.id }
            )
            LibrarySortOption.TITLE_ASC -> watchedFiltered.sortedWith(
                compareBy<LibraryEntry> { titleSortKey(it.name.ifBlank { it.id }) }
                    .thenBy { it.id }
            )
            LibrarySortOption.TITLE_DESC -> watchedFiltered.sortedWith(
                compareByDescending<LibraryEntry> { titleSortKey(it.name.ifBlank { it.id }) }
                    .thenBy { it.id }
            )
        }

        val typeTabsWithCounts = buildTypeTabsWithCounts(listFiltered, itemsForTypeCounts)
        val validGenre = selectedGenre?.takeIf { g -> genreOptions.any { it.key.equals(g, ignoreCase = true) } }
        val validYear = selectedYear?.takeIf { y -> yearOptions.any { it.key == y } }

        return copy(
            visibleItems = sorted.withCustomPosterUrls(
                com.nuvio.tv.core.poster.patternForScreen(customPosterUrlPattern, com.nuvio.tv.core.poster.CustomPosterScreen.LIBRARY, customPosterEnabledScreens)
            ),
            availableTypeTabs = typeTabsWithCounts,
            availableGenres = genreOptions,
            availableYears = yearOptions,
            selectedGenre = validGenre,
            selectedYear = validYear
        )
    }

    private fun buildTypeTabsWithCounts(
        allTypeItems: List<LibraryEntry>,
        filteredItems: List<LibraryEntry>
    ): List<LibraryTypeTab> {
        val byKey = linkedMapOf<String, String>()
        allTypeItems.forEach { entry ->
            val key = (entry.mediaCategory ?: entry.type).trim().ifBlank { "unknown" }.lowercase(Locale.ROOT)
            if (!byKey.containsKey(key)) {
                byKey[key] = prettifyTypeLabel(key)
            }
        }
        val countByType = mutableMapOf<String, Int>()
        filteredItems.forEach { entry ->
            val key = (entry.mediaCategory ?: entry.type).trim().ifBlank { "unknown" }.lowercase(Locale.ROOT)
            countByType[key] = (countByType[key] ?: 0) + 1
        }
        val allCount = filteredItems.size
        val allTab = LibraryTypeTab(key = LibraryTypeTab.ALL_KEY, label = "${context.getString(R.string.library_type_all)} ($allCount)")
        val typeOrder = listOf("movie", "series", "tv", "show", "anime")
        val sortedKeys = byKey.keys.sortedWith(compareBy { key ->
            val idx = typeOrder.indexOf(key)
            if (idx >= 0) idx else typeOrder.size
        })
        return listOf(allTab) + sortedKeys.map { key ->
            LibraryTypeTab(key = key, label = "${byKey[key]} (${countByType[key] ?: 0})")
        }
    }
}

private val LEADING_ARTICLE_REGEX = Regex("^(the|an|a)\\s+", RegexOption.IGNORE_CASE)

private fun titleSortKey(title: String): String =
    title.trim().replace(LEADING_ARTICLE_REGEX, "").lowercase(Locale.ROOT)
