@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.BatchMatchService
import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.application.ManualSearchService
import com.applemusic.covermatcher.application.PluginSettingsStore
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.MatchingEngine
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.shared.CoverResolver
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.applemusic.covermatcher.storage.SearchCache
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.CoverWorkspaceWindowManager
import com.applemusic.covermatcher.ui.WorkspacePage
import com.applemusic.covermatcher.ui.components.UiImageMemoryCache
import com.xuncorp.spw.workshop.api.ActionShortcut
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path

/**
 * 插件完整生产级运行时生命周期与依赖注入容器。
 *
 * 管理每次启用周期的独立会话实例 (RuntimeSession)，停用或卸载时严格按逆序释放全部数据库、
 * 网络协程、窗口、快捷键及宿主 Hook，确保宿主行为 100% 干净还原。
 */
object PluginRuntime {

    class RuntimeSession(
        val context: PluginContext,
        val dataRoot: Path,
    ) : AutoCloseable {

        val logger = PluginLogger(dataRoot.resolve("logs"))
        val fileStore = CoverFileStore(dataRoot, logger)
        val database = CoverDatabase(dataRoot.resolve("database/cover-index.db"), logger)
        val repository = CoverMappingRepository(database, fileStore, logger)
        val searchCache = SearchCache(dataRoot.resolve("cache/search"), logger)

        val displayAdapter = SpwCoverDisplayAdapter(
            spwVersion = context.spwVersion,
            cacheDir = dataRoot.resolve("cache"),
            logger = logger,
            resolver = repository,
        )

        val coverResolver = CoverResolver(
            repository = repository,
            isOverrideEnabled = { displayAdapter.isOverrideEnabled() },
            logger = logger,
        )

        val sharedCoverBridge = SharedCoverLibraryBridge(
            coverResolver = coverResolver,
            isOverrideEnabled = { displayAdapter.isOverrideEnabled() },
            logger = logger,
        )

        val saltArtistCompatBridge = SaltArtistCompatBridge(
            dataRoot = dataRoot,
            logger = logger,
        ).also { bridge ->
            coverResolver.addDetailedChangeListener(bridge)
        }

        val searchProvider = AppleMusicSearchProvider(
            searchCache = searchCache,
            logger = logger,
        )

        val downloader = ArtworkDownloader(
            temporaryDir = fileStore.temporaryDir,
            logger = logger,
        )

        val settingsStore = PluginSettingsStore(
            configManager = runCatching { WorkshopApi.manager.createConfigManager() }.getOrNull(),
            onSettingsApplied = { updated ->
                val overrideChanged = displayAdapter.isOverrideEnabled() != updated.overrideMainPlayerCover
                displayAdapter.setOverrideEnabled(updated.overrideMainPlayerCover)
                if (overrideChanged) {
                    coverResolver.invalidateCache(
                        reason = "override-toggled",
                        isFullInvalidation = true,
                    )
                }
                displayAdapter.setAmllCompatModeEnabled(updated.amllCompatModeEnabled)
                searchProvider.preferredStorefront = updated.preferredStorefront
                searchProvider.optionalDeveloperToken = updated.optionalDeveloperToken
            },
        )

        val coverApplyService = CoverApplyService(
            downloader = downloader,
            fileStore = fileStore,
            repository = repository,
            logger = logger,
            onMappingMutatedWithTracks = { reason, affectedTrackIds ->
                UiImageMemoryCache.clear()
                coverResolver.invalidateCache(
                    reason = reason,
                    affectedTrackIds = affectedTrackIds,
                    isFullInvalidation = affectedTrackIds.isEmpty(),
                )
                displayAdapter.invalidateCoverCache()
            },
        )

        val manualSearchService = ManualSearchService(
            searchProvider = searchProvider,
            downloader = downloader,
            fileStore = fileStore,
            matchingEngineProvider = {
                val s = settingsStore.state.value
                MatchingEngine(
                    highConfidenceThreshold = s.highConfidenceThreshold,
                    mediumConfidenceThreshold = s.mediumConfidenceThreshold,
                    debugLogger = { msg -> logger.debug("MatchingEngine", msg) },
                )
            },
        )

        val autoMatchService = AutoMatchService(
            searchProvider = searchProvider,
            applyService = coverApplyService,
            repository = repository,
            settingsProvider = { settingsStore.state.value },
            logger = logger,
        )

        val batchMatchService = BatchMatchService(
            applyService = coverApplyService,
            autoMatchService = autoMatchService,
            repository = repository,
            settingsProvider = { settingsStore.state.value },
            logger = logger,
            onMappingsMutatedWithTracks = { reason, affectedTrackIds ->
                UiImageMemoryCache.clear()
                coverResolver.invalidateCache(
                    reason = reason,
                    affectedTrackIds = affectedTrackIds,
                    isFullInvalidation = affectedTrackIds.isEmpty(),
                )
                displayAdapter.invalidateCoverCache()
            },
        )

        val libraryAdapter = SpwLibraryAdapter(logger)

        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val playbackAdapter = SpwPlaybackAdapter(
            displayAdapter = displayAdapter,
            logger = logger,
            onNewTrackSettled = { track, epoch ->
                // 宿主自身的首次封面解码可能早于播放器稳定/映射就绪；稳定后主动请求重新解码。
                if (displayAdapter.isInstalled()) {
                    displayAdapter.requestHostCoverRefresh(pushReason = "NEW_TRACK_SETTLED")
                }
                if (settingsStore.state.value.autoMatchOnTrackPlay) {
                    backgroundScope.launch {
                        runCatching {
                            if (displayAdapter.isStillCurrentTrack(epoch, track.spwTrackId, track.path)) {
                                val applied = autoMatchService.matchSingleTrackSilentlyIfMissing(
                                    track = track,
                                    triggerReason = "NEW_TRACK_SETTLED",
                                )
                                if (applied && displayAdapter.isStillCurrentTrack(epoch, track.spwTrackId, track.path)) {
                                    val affectedIds = repository.resolveAffectedTrackIds(
                                        albumKeys = listOfNotNull(track.identity.albumKey),
                                        trackFingerprints = listOf(track.identity.fingerprintKey),
                                        explicitTrackIds = listOf(track.spwTrackId),
                                    )
                                    coverResolver.invalidateCache(
                                        reason = "auto-match-track",
                                        affectedTrackIds = affectedIds,
                                        isFullInvalidation = affectedIds.isEmpty(),
                                    )
                                    displayAdapter.invalidateCoverCache()
                                }
                            }
                        }.onFailure { err ->
                            logger.debug("PluginRuntime", "后台自动封面匹配未完成: ${err.message}")
                        }
                    }
                }
            },
            onTrackMetadataCompleted = { track, epoch ->
                // 元数据补全绝不重推已有封面，但若该曲目尚未有有效封面且开启播放时自动匹配，允许补做一次匹配评估
                if (settingsStore.state.value.autoMatchOnTrackPlay &&
                    !repository.hasAnyEffectiveCover(track) &&
                    !repository.isTrackExcluded(track)
                ) {
                    backgroundScope.launch {
                        runCatching {
                            if (displayAdapter.isStillCurrentTrack(epoch, track.spwTrackId, track.path)) {
                                val applied = autoMatchService.matchSingleTrackSilentlyIfMissing(
                                    track = track,
                                    triggerReason = "METADATA_COMPLETED",
                                )
                                if (applied && displayAdapter.isStillCurrentTrack(epoch, track.spwTrackId, track.path)) {
                                    val affectedIds = repository.resolveAffectedTrackIds(
                                        albumKeys = listOfNotNull(track.identity.albumKey),
                                        trackFingerprints = listOf(track.identity.fingerprintKey),
                                        explicitTrackIds = listOf(track.spwTrackId),
                                    )
                                    coverResolver.invalidateCache(
                                        reason = "auto-match-metadata-completed",
                                        affectedTrackIds = affectedIds,
                                        isFullInvalidation = affectedIds.isEmpty(),
                                    )
                                    displayAdapter.invalidateCoverCache()
                                }
                            }
                        }.onFailure { err ->
                            logger.debug("PluginRuntime", "元数据补全后自动封面匹配未完成: ${err.message}")
                        }
                    }
                }
            },
        )

        val viewModel = CoverMatcherViewModel(
            pluginContext = context,
            libraryAdapter = libraryAdapter,
            playbackAdapter = playbackAdapter,
            displayAdapter = displayAdapter,
            autoMatchService = autoMatchService,
            manualSearchService = manualSearchService,
            batchMatchService = batchMatchService,
            coverApplyService = coverApplyService,
            repository = repository,
            fileStore = fileStore,
            searchCache = searchCache,
            settingsStore = settingsStore,
            downloader = downloader,
            logger = logger,
        )

        val windowManager = CoverWorkspaceWindowManager(viewModel = viewModel)

        private val captionEntry = SpwCaptionBarEntry(
            logger = logger,
            onOpenWorkspace = { page -> windowManager.open(page) },
        )

        private var shortcutHandle: AutoCloseable? = null

        fun start() {
            logger.info("PluginRuntime", "启动 Apple Music Cover Matcher v${context.pluginVersion} (SPW ${context.spwVersion})")
            displayAdapter.install()
            sharedCoverBridge.install()
            playbackAdapter.start()
            captionEntry.startAsync()
            registerShortcutIfPermitted()

            // 后台预热曲库映射恢复与过期搜索缓存清理
            backgroundScope.launch {
                runCatching { searchCache.purgeExpired() }
                if (libraryAdapter.hasReadPermission()) {
                    libraryAdapter.loadAllLibraryTracks().onSuccess { tracks ->
                        repository.syncLibraryTracks(tracks)
                        coverResolver.invalidateCache("library-synced")
                        displayAdapter.notifyLibraryMappingsSynced()
                        autoMatchService.recoverPersistedItems(tracks)
                        // 曲库与映射索引就绪后，安全执行 Salt Artist 历史缓存一次性迁移与增量时间戳核对
                        runCatching {
                            saltArtistCompatBridge.reconcileHistoricalCacheOnStartup(
                                mappedTrackUpdatedAt = repository.resolveEffectiveTrackCoverUpdatedAt(),
                                excludedTrackIds = repository.resolveExcludedTrackIds(),
                            )
                        }.onFailure { err ->
                            logger.debug("PluginRuntime", "Salt Artist 启动历史缓存核对已跳过: ${err.message}")
                        }
                    }
                }
                // 曲库映射与当前播放稳定后，再请求宿主重新解码一次（已推送同曲同封面时自动去重跳过）。
                delay(800)
                if (displayAdapter.isInstalled()) {
                    displayAdapter.requestHostCoverRefresh(pushReason = "STARTUP_SETTLE_CHECK")
                }
            }
        }

        private fun registerShortcutIfPermitted() {
            runCatching {
                if (WorkshopApi.manager.isPermissionGranted(PluginPermission.KEY_BINDINGS)) {
                    shortcutHandle = WorkshopApi.manager.keyBindingManager.register(
                        actionId = SHORTCUT_OPEN_WORKSPACE,
                        title = "打开 Apple Music 封面管理工作台",
                        defaultShortcut = ActionShortcut(
                            KeyEvent.VK_C,
                            ActionShortcut.CONTROL or ActionShortcut.ALT,
                        ),
                        hasGlobal = false,
                        handler = Runnable { windowManager.open(WorkspacePage.HOME) },
                    )
                }
            }.onFailure { err ->
                logger.debug("PluginRuntime", "快捷键注册已跳过: ${err.message}")
            }
        }

        override fun close() {
            logger.info("PluginRuntime", "正在停用 Apple Music Cover Matcher 并释放全部资源...")
            val closeables = listOfNotNull(
                shortcutHandle,
                AutoCloseable { runCatching { WorkshopApi.manager.keyBindingManager.unregister(SHORTCUT_OPEN_WORKSPACE) } },
                captionEntry,
                windowManager,
                viewModel,
                AutoCloseable { backgroundScope.cancel() },
                playbackAdapter,
                autoMatchService,
                settingsStore,
                AutoCloseable { coverResolver.removeDetailedChangeListener(saltArtistCompatBridge) },
                saltArtistCompatBridge,
                sharedCoverBridge,
                displayAdapter,
                database,
            )
            closeables.forEach { resource ->
                runCatching { resource.close() }
                    .onFailure { logger.warn("PluginRuntime", "关闭模块异常: ${resource.javaClass.simpleName}", it) }
            }
            UiImageMemoryCache.clear()
        }
    }

    private const val SHORTCUT_OPEN_WORKSPACE = "open-cover-matcher-workspace"

    @Volatile
    var activeSession: RuntimeSession? = null
        private set

    @Synchronized
    fun start(context: PluginContext, overrideDataRoot: Path? = null): RuntimeSession {
        activeSession?.let { return it }
        val dataRoot = overrideDataRoot ?: resolveDataDirectory(context)
        val session = RuntimeSession(context, dataRoot)
        try {
            session.start()
            activeSession = session
            return session
        } catch (error: Throwable) {
            runCatching { session.close() }
            throw error
        }
    }

    @Synchronized
    fun stop() {
        val current = activeSession ?: return
        activeSession = null
        current.close()
    }

    fun onUpdate(context: PluginContext) {
        activeSession?.logger?.info("PluginRuntime", "插件已平滑更新至 v${context.pluginVersion}")
    }

    fun onDelete() {
        stop()
    }

    fun onPlaybackStateChanged(state: PlaybackExtensionPoint.State) {
        activeSession?.playbackAdapter?.onExtensionStateChanged(state)
    }

    fun onIsPlayingChanged(isPlaying: Boolean) {
        activeSession?.playbackAdapter?.onExtensionIsPlayingChanged(isPlaying)
    }

    fun onTrackLoading(mediaItem: PlaybackExtensionPoint.MediaItem) {
        activeSession?.playbackAdapter?.onExtensionTrackLoading(mediaItem)
    }

    fun openWorkspace(page: WorkspacePage = WorkspacePage.HOME) {
        val s = activeSession
        if (s != null) {
            s.windowManager.open(page)
        } else {
            runCatching {
                WorkshopApi.ui.toast("Apple Music Cover Matcher 尚未启用，请先在模组管理中开启。", WorkshopApi.Ui.ToastType.Warning)
            }
        }
    }

    fun openManualMatchForCurrentSong() {
        val s = activeSession ?: return
        s.windowManager.open(WorkspacePage.MANUAL_MATCH)
        s.viewModel.useCurrentPlayingForManualSearch(autoTriggerSearch = true)
    }

    fun openDataDirectory() {
        activeSession?.viewModel?.openDataFolderInExplorer()
    }

    fun clearSearchAndTempCaches() {
        activeSession?.viewModel?.clearSearchAndTempCache()
    }

    fun resolveDataDirectory(context: PluginContext): Path {
        val fromConfig = runCatching {
            WorkshopApi.manager.createConfigManager().getConfig().getConfigPath().toAbsolutePath().parent
                ?.resolve("apple-music-cover-data")
        }.getOrNull()

        val root = fromConfig ?: run {
            val base = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: Path.of(context.pluginPath).let { if (Files.isDirectory(it)) it else it.parent }
            base.resolve("AppleMusicCoverMatcher")
        }
        runCatching {
            Files.createDirectories(root.resolve("covers/album"))
            Files.createDirectories(root.resolve("covers/track"))
            Files.createDirectories(root.resolve("covers/thumbnails"))
            Files.createDirectories(root.resolve("database"))
            Files.createDirectories(root.resolve("cache/search"))
            Files.createDirectories(root.resolve("cache/temporary"))
            Files.createDirectories(root.resolve("logs"))
        }
        return root
    }
}
