package com.applemusic.covermatcher.ui

import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.BatchMatchService
import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.application.ManualSearchService
import com.applemusic.covermatcher.application.PluginSettings
import com.applemusic.covermatcher.application.PluginSettingsStore
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ActiveCoverMapping
import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.integration.SpwCoverDisplayAdapter
import com.applemusic.covermatcher.integration.SpwLibraryAdapter
import com.applemusic.covermatcher.integration.SpwPlaybackAdapter
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.applemusic.covermatcher.storage.DataDirectoryResolver
import com.applemusic.covermatcher.storage.SearchCache
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

enum class WorkspacePage(val title: String) {
    HOME("首页"),
    AUTO_MATCH("自动匹配"),
    MANUAL_MATCH("单曲匹配"),
    COVER_LIBRARY("封面管理"),
    SETTINGS("设置"),
}

data class ManualPageUiState(
    val selectedTrack: LocalTrack? = null,
    val originalEmbeddedCoverBytes: ByteArray? = null,
    val searchKeywords: String = "",
    val storefront: AppleStorefront = AppleStorefront.CN,
    val searching: Boolean = false,
    val applying: Boolean = false,
    val candidates: List<ScoredCandidate> = emptyList(),
    val statusText: String = "",
    /** 每次切换目标歌曲、切换搜索来源/地区或发起新搜索时递增，驱动结果列表回到顶部。 */
    val resultsResetToken: Long = 0L,
)

data class PreviewSessionState(
    val targetTracks: List<LocalTrack>,
    val originalCoverBytes: ByteArray?,
    val currentEffectiveMapping: ActiveCoverMapping?,
    val candidates: List<ScoredCandidate>,
    val currentIndex: Int = 0,
    val loadingHighRes: Boolean = false,
    val loadedPreview: ManualSearchService.PreviewResult? = null,
    val errorText: String? = null,
    val comparisonMode: Boolean = true,
) {
    val activeScoredCandidate: ScoredCandidate?
        get() = candidates.getOrNull(currentIndex)
}

enum class AutoMatchResultFilter(val label: String) {
    ALL("全部"),
    PENDING("待确认"),
    MATCHED("已匹配"),
    UNMATCHED("未匹配"),
    FAILED("异常"),
}

data class CacheOverviewStats(
    val storageStats: CoverFileStore.StorageStats = CoverFileStore.StorageStats(0, 0, 0, 0, 0, 0),
    val searchCacheBytes: Long = 0L,
    val searchCacheEntries: Int = 0,
) {
    val totalCacheBytes: Long
        get() = storageStats.totalManagedBytes + searchCacheBytes
}

/**
 * 统一工作台响应式状态控制器，连接全部六大功能视图与底层核心服务。
 */
class CoverMatcherViewModel(
    val pluginContext: PluginContext,
    val libraryAdapter: SpwLibraryAdapter,
    val playbackAdapter: SpwPlaybackAdapter,
    val displayAdapter: SpwCoverDisplayAdapter,
    val autoMatchService: AutoMatchService,
    val manualSearchService: ManualSearchService,
    val batchMatchService: BatchMatchService,
    val coverApplyService: CoverApplyService,
    val repository: CoverMappingRepository,
    val fileStore: CoverFileStore,
    val searchCache: SearchCache,
    val settingsStore: PluginSettingsStore,
    private val downloader: ArtworkDownloader,
    val logger: PluginLogger,
) : AutoCloseable {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mutablePage = MutableStateFlow(WorkspacePage.HOME)
    val currentPage: StateFlow<WorkspacePage> = mutablePage.asStateFlow()

    private val mutableAutoMatchFilter = MutableStateFlow(AutoMatchResultFilter.ALL)
    val autoMatchFilter: StateFlow<AutoMatchResultFilter> = mutableAutoMatchFilter.asStateFlow()

    fun setAutoMatchFilter(filter: AutoMatchResultFilter) {
        mutableAutoMatchFilter.value = filter
    }

    private val mutableThemePref = MutableStateFlow(
        ThemePreference.fromConfigValue(settingsStore.state.value.appearanceThemeMode),
    )
    val themePreference: StateFlow<ThemePreference> = mutableThemePref.asStateFlow()

    private val mutableManual = MutableStateFlow(ManualPageUiState())
    val manualState: StateFlow<ManualPageUiState> = mutableManual.asStateFlow()

    private val mutablePreview = MutableStateFlow<PreviewSessionState?>(null)
    val previewState: StateFlow<PreviewSessionState?> = mutablePreview.asStateFlow()

    private val mutableCacheStats = MutableStateFlow(CacheOverviewStats())
    val cacheStats: StateFlow<CacheOverviewStats> = mutableCacheStats.asStateFlow()

    private val mutableBannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = mutableBannerMessage.asStateFlow()

    private val mutableScanningLibrary = MutableStateFlow(false)
    val scanningLibrary: StateFlow<Boolean> = mutableScanningLibrary.asStateFlow()

    private var manualSearchJob: Job? = null
    private var previewLoadJob: Job? = null
    private val manualSearchGeneration = AtomicLong(0L)

    init {
        refreshCacheStats()
        uiScope.launch {
            settingsStore.state.collect { updated ->
                val synced = ThemePreference.fromConfigValue(updated.appearanceThemeMode)
                if (mutableThemePref.value != synced) {
                    mutableThemePref.value = synced
                }
            }
        }
    }

    fun selectPage(page: WorkspacePage) {
        mutablePage.value = page
        if (page == WorkspacePage.MANUAL_MATCH && mutableManual.value.selectedTrack == null) {
            useCurrentPlayingForManualSearch(autoTriggerSearch = false)
        }
        if (page == WorkspacePage.SETTINGS || page == WorkspacePage.HOME) {
            refreshCacheStats()
        }
    }

    fun setThemePreference(pref: ThemePreference) {
        mutableThemePref.value = pref
        updateSettings { it.copy(appearanceThemeMode = pref.configValue) }
    }

    fun dismissBanner() {
        mutableBannerMessage.value = null
    }

    fun notifyBanner(message: String, toastHost: Boolean = false) {
        mutableBannerMessage.value = message
        if (toastHost) {
            runCatching { WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Success) }
        }
    }

    /**
     * 扫描/刷新本地音乐库，并恢复待确认记录与迁移变更路径。
     */
    fun refreshLibrary(onDone: ((List<LocalTrack>) -> Unit)? = null) {
        if (mutableScanningLibrary.value) return
        mutableScanningLibrary.value = true
        uiScope.launch {
            try {
                val result = libraryAdapter.loadAllLibraryTracks()
                result.onSuccess { tracks ->
                    repository.syncLibraryTracks(tracks)
                    autoMatchService.recoverPersistedItems(tracks)
                    refreshCacheStats()
                    onDone?.invoke(tracks)
                }.onFailure { err ->
                    notifyBanner("读取曲库失败: ${err.message ?: "请检查曲库读取权限"}")
                }
            } finally {
                mutableScanningLibrary.value = false
            }
        }
    }

    /**
     * 一键扫描曲库并启动全库自动匹配。
     */
    fun startFullLibraryAutoMatch(skipExisting: Boolean = true) {
        mutablePage.value = WorkspacePage.AUTO_MATCH
        val cached = libraryAdapter.libraryTracks.value
        if (cached.isNotEmpty()) {
            // 用户主动点击「开始匹配未覆盖歌曲」/「全库自动匹配封面」/「全库强制重新扫描」，
            // 允许重新检查此前被用户删除/排除的歌曲。
            autoMatchService.start(cached, skipExistingCovers = skipExisting, includeUserExcluded = true)
        } else {
            refreshLibrary { freshTracks ->
                autoMatchService.start(freshTracks, skipExistingCovers = skipExisting, includeUserExcluded = true)
            }
        }
    }

    /**
     * 只对自动匹配页中已勾选的歌曲重新执行自动匹配；
     * 匹配结果按当前“自动应用匹配结果”设置直接写入。
     */
    fun startAutoMatchSelected() {
        val selectedTracks = autoMatchService.state.value.items
            .filter { it.selectedForBatch }
            .map { it.track }
            .distinctBy { it.identity.fingerprintKey + "|" + it.spwTrackId }
        if (selectedTracks.isEmpty()) {
            notifyBanner("请先勾选需要自动匹配的歌曲")
            return
        }
        mutablePage.value = WorkspacePage.AUTO_MATCH
        autoMatchService.start(selectedTracks, skipExistingCovers = false, includeUserExcluded = true)
    }

    /**
     * 针对特定曲目打开单曲匹配页。
     */
    fun openManualMatchForTrack(track: LocalTrack, autoTriggerSearch: Boolean = true) {
        manualSearchJob?.cancel()
        val nextToken = manualSearchGeneration.incrementAndGet()
        mutablePage.value = WorkspacePage.MANUAL_MATCH
        val defaultKeywords = manualSearchService.defaultQueryFor(track)
        val sf = settingsStore.state.value.preferredStorefront
        mutableManual.value = ManualPageUiState(
            selectedTrack = track,
            searchKeywords = defaultKeywords,
            storefront = sf,
            statusText = "已选定歌曲：${track.title}",
            resultsResetToken = nextToken,
        )
        loadOriginalEmbeddedBytesAsync(track) { bytes ->
            if (mutableManual.value.selectedTrack?.identity?.fingerprintKey == track.identity.fingerprintKey) {
                mutableManual.value = mutableManual.value.copy(originalEmbeddedCoverBytes = bytes)
            }
        }
        if (autoTriggerSearch && defaultKeywords.isNotBlank()) {
            triggerManualSearch()
        }
    }

    fun useCurrentPlayingForManualSearch(autoTriggerSearch: Boolean = true) {
        val current = playbackAdapter.refreshCurrentTrackFromHost()
            ?: playbackAdapter.state.value.currentTrack
            ?: libraryAdapter.libraryTracks.value.firstOrNull()
        if (current != null) {
            openManualMatchForTrack(current, autoTriggerSearch = autoTriggerSearch)
        } else {
            mutableManual.value = mutableManual.value.copy(
                statusText = "当前没有正在播放的歌曲，请先播放一首歌曲或扫描曲库。",
            )
        }
    }

    fun updateManualKeywords(keywords: String) {
        mutableManual.value = mutableManual.value.copy(searchKeywords = keywords)
    }

    fun updateManualStorefront(storefront: AppleStorefront) {
        val current = mutableManual.value
        if (current.storefront == storefront) return
        manualSearchJob?.cancel()
        val nextToken = manualSearchGeneration.incrementAndGet()
        mutableManual.value = current.copy(
            storefront = storefront,
            searching = false,
            resultsResetToken = nextToken,
        )
    }

    fun triggerManualSearch() {
        val snapshot = mutableManual.value
        val keywords = snapshot.searchKeywords.trim()
        if (keywords.isEmpty()) {
            mutableManual.value = snapshot.copy(statusText = "请输入搜索关键词")
            return
        }
        manualSearchJob?.cancel()
        val requestGen = manualSearchGeneration.incrementAndGet()
        mutableManual.value = snapshot.copy(
            searching = true,
            statusText = "正在查询 Apple Music (${snapshot.storefront.code})...",
            resultsResetToken = requestGen,
        )
        manualSearchJob = uiScope.launch {
            try {
                val list = manualSearchService.searchCandidates(
                    targetTrack = snapshot.selectedTrack,
                    keywords = keywords,
                    storefront = snapshot.storefront,
                    limit = 24,
                )
                // 仅当本次搜索仍为最新有效请求时才更新候选结果，杜绝快速切换歌曲/来源时旧结果回写
                if (manualSearchGeneration.get() != requestGen) return@launch
                val target = snapshot.selectedTrack
                val topScore = list.firstOrNull()?.score?.totalScore ?: 0.0
                logger.debug(
                    "ManualMatch",
                    "[ManualMatch] trackIdentity=${com.applemusic.covermatcher.integration.SpwPlaybackAdapter.stableTrackIdentity(target)} " +
                        "title=${target?.title ?: keywords} artist=${target?.artist.orEmpty()} album=${target?.album.orEmpty()} " +
                        "storefront=${snapshot.storefront.code} keywords=$keywords searchStarted=true " +
                        "searchResultCount=${list.size} matchResult=${if (list.isEmpty()) "EMPTY" else "TOP(${"%.1f".format(topScore)})"} " +
                        "coverDownloaded=false coverCached=false coverPushed=false failureReason=${if (list.isEmpty()) "NO_SEARCH_RESULTS" else "NONE"}",
                )
                mutableManual.value = mutableManual.value.copy(
                    searching = false,
                    candidates = list,
                    resultsResetToken = requestGen,
                    statusText = if (list.isEmpty()) {
                        "未找到相关封面，请尝试精简关键词或切换曲库地区（如 US / JP / HK）"
                    } else {
                        "共找到 ${list.size} 个候选专辑封面"
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                if (manualSearchGeneration.get() != requestGen) return@launch
                val target = snapshot.selectedTrack
                logger.debug(
                    "ManualMatch",
                    "[ManualMatch] trackIdentity=${com.applemusic.covermatcher.integration.SpwPlaybackAdapter.stableTrackIdentity(target)} " +
                        "title=${target?.title ?: keywords} artist=${target?.artist.orEmpty()} album=${target?.album.orEmpty()} " +
                        "storefront=${snapshot.storefront.code} keywords=$keywords searchStarted=true " +
                        "searchResultCount=0 matchResult=SEARCH_ERROR coverDownloaded=false coverCached=false " +
                        "coverPushed=false failureReason=${err.message ?: err.javaClass.simpleName}",
                )
                mutableManual.value = mutableManual.value.copy(
                    searching = false,
                    statusText = "搜索异常：${err.message ?: "请检查网络连接"}",
                )
            }
        }
    }

    /**
     * 打开候选封面高清对比预览弹窗（支持多候选左右切换，预览期间绝不写入正式映射）。
     */
    fun openCoverPreview(
        targetTracks: List<LocalTrack>,
        candidates: List<ScoredCandidate>,
        initialIndex: Int = 0,
    ) {
        if (targetTracks.isEmpty() || candidates.isEmpty()) return
        val primary = targetTracks.first()
        val safeIndex = initialIndex.coerceIn(0, candidates.lastIndex)
        val currentMapping = repository.resolveActiveMappingForTrack(primary)

        mutablePreview.value = PreviewSessionState(
            targetTracks = targetTracks,
            originalCoverBytes = null,
            currentEffectiveMapping = currentMapping,
            candidates = candidates,
            currentIndex = safeIndex,
            loadingHighRes = true,
        )

        loadOriginalEmbeddedBytesAsync(primary) { origBytes ->
            mutablePreview.value = mutablePreview.value?.copy(originalCoverBytes = origBytes)
        }
        loadPreviewImageForIndex(safeIndex)
    }

    fun switchPreviewCandidate(newIndex: Int) {
        val session = mutablePreview.value ?: return
        if (newIndex !in session.candidates.indices) return
        mutablePreview.value = session.copy(
            currentIndex = newIndex,
            loadingHighRes = true,
            loadedPreview = null,
            errorText = null,
        )
        loadPreviewImageForIndex(newIndex)
    }

    fun togglePreviewComparisonMode() {
        val session = mutablePreview.value ?: return
        mutablePreview.value = session.copy(comparisonMode = !session.comparisonMode)
    }

    fun closePreview() {
        previewLoadJob?.cancel()
        mutablePreview.value = null
    }

    private fun loadPreviewImageForIndex(index: Int) {
        previewLoadJob?.cancel()
        val session = mutablePreview.value ?: return
        val scored = session.candidates.getOrNull(index) ?: return
        val quality = settingsStore.state.value.preferredQuality

        previewLoadJob = uiScope.launch {
            runCatching {
                manualSearchService.loadCandidatePreview(scored.candidate, quality)
            }.onSuccess { result ->
                val active = mutablePreview.value
                if (active != null && active.currentIndex == index) {
                    mutablePreview.value = active.copy(
                        loadingHighRes = false,
                        loadedPreview = result,
                        errorText = null,
                    )
                }
            }.onFailure { err ->
                val active = mutablePreview.value
                if (active != null && active.currentIndex == index) {
                    mutablePreview.value = active.copy(
                        loadingHighRes = false,
                        errorText = "加载高清预览图失败: ${err.message}",
                    )
                }
            }
        }
    }

    /**
     * 确认将候选封面正式应用（支持专辑级共享或单曲独立覆盖）。
     */
    fun confirmApplyCandidate(
        targetTracks: List<LocalTrack>,
        scored: ScoredCandidate,
        scope: CoverScope,
        closePreviewAfter: Boolean = true,
    ) {
        if (targetTracks.isEmpty()) return
        mutableManual.value = mutableManual.value.copy(applying = true)
        uiScope.launch {
            try {
                val quality = settingsStore.state.value.preferredQuality
                val asset = coverApplyService.applyCandidate(
                    targetTracks = targetTracks,
                    candidate = scored.candidate,
                    scope = scope,
                    matchScore = scored.score.totalScore,
                    isManual = true,
                    quality = quality,
                )
                autoMatchService.markItemsApplied(targetTracks.map { it.identity.fingerprintKey }.toSet())
                refreshCacheStats()
                if (closePreviewAfter) {
                    mutablePreview.value = null
                }
                notifyBanner(
                    "已应用${scope.label}：${scored.candidate.albumName} (${asset.width}×${asset.height})，原始音频文件未改动",
                    toastHost = true,
                )
            } catch (err: Throwable) {
                notifyBanner("应用封面失败：${err.message}")
            } finally {
                mutableManual.value = mutableManual.value.copy(applying = false)
            }
        }
    }

    /**
     * 弹出系统文件选择框，选择本地 JPEG/PNG 替换当前歌曲独立封面。
     */
    fun chooseAndImportLocalCover(track: LocalTrack, scope: CoverScope) {
        uiScope.launch {
            val selectedFile: Path? = runCatching {
                val dialog = FileDialog(null as Frame?, "选择独立封面图片 (JPEG / PNG)", FileDialog.LOAD)
                dialog.setFilenameFilter { _, name ->
                    val lower = name.lowercase()
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                }
                dialog.isVisible = true
                val dir = dialog.directory
                val file = dialog.file
                if (!dir.isNullOrBlank() && !file.isNullOrBlank()) Path.of(dir, file) else null
            }.getOrNull()

            if (selectedFile != null) {
                runCatching {
                    val asset = coverApplyService.applyLocalImageFile(track, selectedFile, scope)
                    refreshCacheStats()
                    notifyBanner("已导入本地独立封面 (${asset.width}×${asset.height})，原始音频文件保持不变", toastHost = true)
                }.onFailure { err ->
                    notifyBanner("导入本地封面失败：${err.message}")
                }
            }
        }
    }

    /**
     * 执行批量确认应用已勾选候选。
     */
    fun executeBatchApplySelected() {
        val rows = autoMatchService.state.value.items
        uiScope.launch {
            val report = batchMatchService.executeBatchApply(rows)
            refreshCacheStats()
            val summary = buildString {
                append("批量应用完成：成功更新 ${report.succeededTracks} 首歌曲")
                if (report.succeededAlbums > 0) append("（共 ${report.succeededAlbums} 张专辑）")
                if (report.failedCount > 0) append("，失败 ${report.failedCount} 项")
            }
            notifyBanner(summary, toastHost = true)
        }
    }

    fun removeSingleMapping(mapping: ActiveCoverMapping) {
        uiScope.launch {
            val allTracks = libraryAdapter.libraryTracks.value
            val ok = when (mapping.scope) {
                CoverScope.TRACK_OVERRIDE -> {
                    val matchedTrack = allTracks.firstOrNull { it.identity.fingerprintKey == mapping.targetKey }
                    coverApplyService.deleteTrackCoverMapping(mapping.targetKey, fallbackTrack = matchedTrack)
                }
                CoverScope.ALBUM_DEFAULT -> {
                    coverApplyService.removeAlbumDefaultCover(mapping.targetKey, relatedTracks = allTracks)
                }
            }
            if (ok) {
                refreshCacheStats()
                val hint = if (mapping.scope == CoverScope.TRACK_OVERRIDE) {
                    "已删除单曲封面关联并恢复原始封面（重启后不会自动恢复）"
                } else {
                    "已删除专辑独立封面并恢复 SPW 原始封面（重启后不会自动恢复）"
                }
                notifyBanner(hint)
            }
        }
    }

    fun executeBatchDeleteMappings(selected: List<ActiveCoverMapping>) {
        uiScope.launch {
            val count = batchMatchService.batchDeleteMappings(
                selectedMappings = selected,
                libraryTracks = libraryAdapter.libraryTracks.value,
            )
            refreshCacheStats()
            notifyBanner("已批量移除 $count 项独立封面映射并记住删除状态，原始音频文件保持不变")
        }
    }

    fun executeBatchRestoreTracksToAlbum(selectedTrackMappings: List<ActiveCoverMapping>) {
        val keys = selectedTrackMappings
            .filter { it.scope == CoverScope.TRACK_OVERRIDE }
            .map { it.targetKey }
        if (keys.isEmpty()) return
        uiScope.launch {
            val count = batchMatchService.batchRestoreTracksToAlbumDefault(keys)
            refreshCacheStats()
            notifyBanner("已将 $count 首歌曲恢复为所属专辑默认封面")
        }
    }

    fun executeBatchRematchMappings(selected: List<ActiveCoverMapping>) {
        val allTracks = libraryAdapter.libraryTracks.value
        val albumKeys = selected.filter { it.scope == CoverScope.ALBUM_DEFAULT }.map { it.targetKey }.toSet()
        val trackKeys = selected.filter { it.scope == CoverScope.TRACK_OVERRIDE }.map { it.targetKey }.toSet()
        val matchedLocalTracks = allTracks.filter {
            it.identity.fingerprintKey in trackKeys || (it.identity.albumKey != null && it.identity.albumKey in albumKeys)
        }
        if (matchedLocalTracks.isEmpty()) {
            notifyBanner("请先在首页刷新本地曲库后再执行批量重新匹配")
            return
        }
        mutablePage.value = WorkspacePage.AUTO_MATCH
        batchMatchService.batchRematchTracks(matchedLocalTracks)
    }

    fun updateSettings(transform: (PluginSettings) -> PluginSettings) {
        settingsStore.update(transform)
    }

    fun clearSearchAndTempCache() {
        uiScope.launch {
            val freedSearch = searchCache.clearAll()
            val freedTemp = fileStore.clearTemporaryOnly()
            refreshCacheStats()
            notifyBanner("已清理搜索与临时缓存（释放 ${(freedSearch + freedTemp) / 1024} KB）")
        }
    }

    fun cleanOrphanCoverFiles() {
        uiScope.launch {
            val freed = repository.cleanUnreferencedFilesOnDisk()
            refreshCacheStats()
            notifyBanner("已完成孤立封面资源扫描清理（释放 ${freed / 1024} KB）")
        }
    }

    fun clearMatchHistory() {
        uiScope.launch {
            repository.clearHistory()
            notifyBanner("已清空最近匹配历史记录")
        }
    }

    fun openDataFolderInExplorer() {
        uiScope.launch {
            val resolved = DataDirectoryResolver.resolvePhysicalPathForExplorer(
                logicalPath = fileStore.dataRoot,
                context = pluginContext,
            )
            val targetDir = resolved.physicalPath
            logger.info(
                "CoverMatcherViewModel",
                "打开独立封面数据目录: logical=${fileStore.dataRoot} physical=$targetDir msixRedirect=${resolved.isMsixRedirected}",
            )
            val openedViaDesktop = runCatching {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    Desktop.getDesktop().open(targetDir.toFile())
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            if (!openedViaDesktop) {
                runCatching {
                    ProcessBuilder("explorer.exe", targetDir.toAbsolutePath().toString()).start()
                }.onFailure { err ->
                    logger.warn("CoverMatcherViewModel", "打开独立封面数据目录失败: $targetDir", err)
                    notifyBanner("无法自动打开目录，请手动前往：$targetDir（原因：${err.message ?: "未知错误"}）")
                }
            }
        }
    }

    fun openExternalUrl(url: String) {
        uiScope.launch {
            runCatching {
                val uri = java.net.URI.create(url)
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(uri)
                } else {
                    ProcessBuilder("cmd", "/c", "start", "", url).start()
                }
            }.onFailure {
                notifyBanner("打开链接失败，请手动访问: $url")
            }
        }
    }

    fun refreshCacheStats() {
        uiScope.launch {
            val storage = fileStore.computeStats()
            val searchBytes = searchCache.totalSizeBytes()
            val searchCount = searchCache.entryCount()
            mutableCacheStats.value = CacheOverviewStats(
                storageStats = storage,
                searchCacheBytes = searchBytes,
                searchCacheEntries = searchCount,
            )
        }
    }

    suspend fun loadRemoteThumbnailBytes(url: String): ByteArray? =
        runCatching { downloader.downloadPreviewBytes(url).bytes }.getOrNull()

    fun permissionStatusSummary(): Map<String, Boolean> = mapOf(
        "曲库读取 (LIBRARY_READ)" to runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)
        }.getOrDefault(false),
        "主界面 Hook (CLASS_TRANSFORM)" to runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
        }.getOrDefault(false),
        "快捷键绑定 (KEY_BINDINGS)" to runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.KEY_BINDINGS)
        }.getOrDefault(false),
    )

    private fun loadOriginalEmbeddedBytesAsync(track: LocalTrack, callback: (ByteArray?) -> Unit) {
        if (track.spwTrackId.isBlank()) {
            callback(null)
            return
        }
        uiScope.launch {
            val bytes = runCatching {
                displayAdapter.readOriginalEmbeddedCover(track.spwTrackId)
                    .toCompletableFuture()
                    .get()
            }.getOrNull()
            callback(bytes)
        }
    }

    override fun close() {
        manualSearchJob?.cancel()
        previewLoadJob?.cancel()
        uiScope.cancel()
    }
}
