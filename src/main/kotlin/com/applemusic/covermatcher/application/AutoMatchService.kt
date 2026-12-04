package com.applemusic.covermatcher.application

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchConfidence
import com.applemusic.covermatcher.domain.MatchingEngine
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.domain.TextNormalizer
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.storage.CoverMappingRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.coroutines.coroutineContext

/**
 * Apple Music 全曲库/指定范围自动匹配任务管理服务。
 *
 * 完整支持：开始、暂停、继续、取消、失败重试、进度实时统计、异常日志及数据库待确认状态恢复。
 * 采用“同专辑分组聚合查询”优化，使同一专辑下的多首歌曲共享一次搜索与同一张独立封面。
 */
class AutoMatchService(
    private val searchProvider: AppleMusicSearchProvider,
    private val applyService: CoverApplyService,
    private val repository: CoverMappingRepository,
    private val settingsProvider: () -> PluginSettings,
    private val logger: PluginLogger? = null,
) : AutoCloseable {

    enum class TaskPhase(val label: String) {
        IDLE("空闲"),
        RUNNING("正在匹配"),
        PAUSED("已暂停"),
        COMPLETED("匹配完成"),
        CANCELLED("已取消"),
    }

    enum class ItemApplyState(val label: String) {
        AUTO_APPLIED("已自动应用"),
        PENDING_CONFIRM("待人工确认"),
        HIGH_READY("高可信度待应用"),
        UNMATCHED("未匹配"),
        FAILED("请求失败"),
        ALREADY_MAPPED("已有独立封面"),
    }

    data class MatchRowItem(
        val track: LocalTrack,
        val confidence: MatchConfidence,
        val bestCandidate: ScoredCandidate?,
        val allCandidates: List<ScoredCandidate> = emptyList(),
        val state: ItemApplyState,
        val selectedForBatch: Boolean = false,
        val errorMessage: String? = null,
    )

    data class TaskSnapshot(
        val phase: TaskPhase = TaskPhase.IDLE,
        val totalTracks: Int = 0,
        val processedTracks: Int = 0,
        val matchedCount: Int = 0,
        val pendingConfirmCount: Int = 0,
        val unmatchedCount: Int = 0,
        val failedCount: Int = 0,
        val currentTrackDisplay: String = "",
        val items: List<MatchRowItem> = emptyList(),
        val errorLogs: List<String> = emptyList(),
    ) {
        val progressFraction: Float
            get() = if (totalTracks <= 0) 0f else (processedTracks.toFloat() / totalTracks.toFloat()).coerceIn(0f, 1f)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(TaskSnapshot())
    val state: StateFlow<TaskSnapshot> = mutableState.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var lastTaskTracks: List<LocalTrack> = emptyList()

    private fun rowKey(track: LocalTrack): String =
        track.identity.fingerprintKey + "|" + track.spwTrackId

    /**
     * 启动扫描与自动匹配任务（支持全库或指定歌曲范围）。
     */
    @Synchronized
    fun start(tracks: List<LocalTrack>, skipExistingCovers: Boolean = true) {
        activeJob?.cancel()
        paused = false
        lastTaskTracks = tracks
        repository.syncLibraryTracks(tracks)

        if (tracks.isEmpty()) {
            mutableState.value = TaskSnapshot(phase = TaskPhase.COMPLETED)
            return
        }

        activeJob = scope.launch {
            runMatchingPipeline(tracks, skipExistingCovers)
        }
    }

    @Synchronized
    fun pause() {
        if (mutableState.value.phase == TaskPhase.RUNNING) {
            paused = true
            mutableState.value = mutableState.value.copy(phase = TaskPhase.PAUSED)
            logger?.info("AutoMatchService", "自动匹配任务已暂停")
        }
    }

    @Synchronized
    fun resume() {
        if (mutableState.value.phase == TaskPhase.PAUSED) {
            paused = false
            mutableState.value = mutableState.value.copy(phase = TaskPhase.RUNNING)
            logger?.info("AutoMatchService", "自动匹配任务已继续执行")
        }
    }

    @Synchronized
    fun cancel() {
        paused = false
        activeJob?.cancel()
        activeJob = null
        val current = mutableState.value
        if (current.phase == TaskPhase.RUNNING || current.phase == TaskPhase.PAUSED) {
            // 取消时保留已扫描结果，并把尚未处理的歌曲补成“未匹配”行，
            // 避免用户看到空列表，也方便取消后继续手动搜索。
            val existingKeys = current.items.mapTo(HashSet()) { rowKey(it.track) }
            val missingTracks = lastTaskTracks.filterNot { rowKey(it) in existingKeys }
            val missingRows = missingTracks.map { track ->
                MatchRowItem(
                    track = track,
                    confidence = MatchConfidence.UNMATCHED,
                    bestCandidate = null,
                    state = ItemApplyState.UNMATCHED,
                )
            }
            mutableState.value = current.copy(
                phase = TaskPhase.CANCELLED,
                currentTrackDisplay = "任务已取消",
                totalTracks = maxOf(current.totalTracks, lastTaskTracks.size),
                processedTracks = current.items.size,
                unmatchedCount = current.unmatchedCount + missingRows.size,
                items = current.items + missingRows,
            )
            logger?.info(
                "AutoMatchService",
                "自动匹配任务已取消，保留 ${current.items.size} 条结果并补全 ${missingRows.size} 条未匹配记录",
            )
        }
    }

    /**
     * 刷新/补全自动匹配列表：保留已有匹配结果，只补入当前曲库中缺失的歌曲行。
     * 用于取消任务后列表为空、或从曲库刷新后的手动恢复。
     */
    @Synchronized
    fun refreshItems(tracks: List<LocalTrack>) {
        if (activeJob?.isActive == true) return
        lastTaskTracks = tracks
        val current = mutableState.value
        val existing = current.items.associateBy { rowKey(it.track) }
        val merged = tracks.map { track ->
            existing[rowKey(track)] ?: MatchRowItem(
                track = track,
                confidence = MatchConfidence.UNMATCHED,
                bestCandidate = null,
                state = ItemApplyState.UNMATCHED,
            )
        }
        val unmatched = merged.count { it.state == ItemApplyState.UNMATCHED }
        val failed = merged.count { it.state == ItemApplyState.FAILED }
        val pending = merged.count {
            it.state == ItemApplyState.PENDING_CONFIRM || it.state == ItemApplyState.HIGH_READY
        }
        val matched = merged.count {
            it.state == ItemApplyState.AUTO_APPLIED || it.state == ItemApplyState.ALREADY_MAPPED
        }
        mutableState.value = current.copy(
            totalTracks = tracks.size,
            items = merged,
            unmatchedCount = unmatched,
            failedCount = failed,
            pendingConfirmCount = pending,
            matchedCount = matched,
            // 保留取消/刷新前的真实扫描进度；未匹配行仍是“已处理但未匹配”，不能简单归零。
            processedTracks = current.processedTracks.coerceAtMost(tracks.size),
        )
        logger?.info("AutoMatchService", "已刷新自动匹配列表：${merged.size} 条记录")
    }

    /**
     * 针对上一轮失败的歌曲单独发起重试。
     */
    @Synchronized
    fun retryFailed() {
        val failedTracks = mutableState.value.items
            .filter { it.state == ItemApplyState.FAILED }
            .map { it.track }
        if (failedTracks.isEmpty()) return
        start(failedTracks, skipExistingCovers = false)
    }

    /**
     * 从数据库持久化状态恢复之前尚未确认的待确认记录（支持插件/播放器重启后任务恢复）。
     */
    fun recoverPersistedItems(libraryTracks: List<LocalTrack>) {
        if (activeJob?.isActive == true) return
        val statusMap = repository.snapshot.value.trackStatuses
        if (statusMap.isEmpty()) return

        val byFingerprint = libraryTracks.associateBy { it.identity.fingerprintKey }
        val recoveredRows = mutableListOf<MatchRowItem>()
        for ((fp, row) in statusMap) {
            if (row.status != MatchConfidence.MEDIUM && row.status != MatchConfidence.UNMATCHED) continue
            val track = byFingerprint[fp] ?: LocalTrack(
                spwTrackId = row.spwTrackId,
                title = row.title,
                artist = row.artist,
                album = row.album,
                albumArtist = row.albumArtist,
                path = row.normalizedPath,
                durationMs = row.durationMs,
            )
            if (repository.hasAnyEffectiveCover(track)) continue
            val pending = row.pendingCandidate
            val itemState = if (pending != null) ItemApplyState.PENDING_CONFIRM else ItemApplyState.UNMATCHED
            recoveredRows += MatchRowItem(
                track = track,
                confidence = row.status,
                bestCandidate = pending,
                allCandidates = listOfNotNull(pending),
                state = itemState,
                selectedForBatch = pending != null,
            )
        }
        if (recoveredRows.isNotEmpty() && mutableState.value.items.isEmpty()) {
            mutableState.value = TaskSnapshot(
                phase = TaskPhase.IDLE,
                totalTracks = recoveredRows.size,
                processedTracks = recoveredRows.size,
                matchedCount = 0,
                pendingConfirmCount = recoveredRows.count { it.state == ItemApplyState.PENDING_CONFIRM },
                unmatchedCount = recoveredRows.count { it.state == ItemApplyState.UNMATCHED },
                items = recoveredRows,
            )
        }
    }

    fun toggleSelection(fingerprintKey: String, selected: Boolean) {
        val curr = mutableState.value
        mutableState.value = curr.copy(
            items = curr.items.map { item ->
                if (item.track.identity.fingerprintKey == fingerprintKey) {
                    item.copy(selectedForBatch = selected)
                } else {
                    item
                }
            },
        )
    }

    fun selectAllConfirmable(selected: Boolean) {
        val curr = mutableState.value
        mutableState.value = curr.copy(
            items = curr.items.map { item ->
                if (item.bestCandidate != null &&
                    item.state in setOf(ItemApplyState.PENDING_CONFIRM, ItemApplyState.HIGH_READY)
                ) {
                    item.copy(selectedForBatch = selected)
                } else {
                    item
                }
            },
        )
    }

    fun markItemsApplied(appliedFingerprints: Set<String>) {
        if (appliedFingerprints.isEmpty()) return
        val curr = mutableState.value
        val updatedItems = curr.items.map { item ->
            if (item.track.identity.fingerprintKey in appliedFingerprints) {
                item.copy(state = ItemApplyState.AUTO_APPLIED, selectedForBatch = false)
            } else {
                item
            }
        }
        recomputeCounters(curr.phase, curr.totalTracks, curr.processedTracks, curr.currentTrackDisplay, updatedItems, curr.errorLogs)
    }

    /**
     * 播放时对单首未匹配歌曲执行静默后台匹配（当用户在设置开启 autoMatchOnTrackPlay 时调用）。
     */
    suspend fun matchSingleTrackSilentlyIfMissing(track: LocalTrack): Boolean {
        if (repository.hasAnyEffectiveCover(track)) return false
        val settings = settingsProvider()
        val engine = MatchingEngine(
            highConfidenceThreshold = settings.highConfidenceThreshold,
            mediumConfidenceThreshold = settings.mediumConfidenceThreshold,
            debugLogger = { msg -> logger?.debug("MatchingEngine", msg) },
        )
        searchProvider.preferredStorefront = settings.preferredStorefront
        searchProvider.optionalDeveloperToken = settings.optionalDeveloperToken

        val rawCandidates = searchProvider.searchForTrack(track, limit = 12)
        var decision = engine.rankAndDecide(track, rawCandidates, albumTracks = listOf(track))
        if (decision.confidence != MatchConfidence.HIGH && shouldTryCrossRegionFallback(track)) {
            val queried = rawCandidates.mapTo(HashSet()) { it.storefront.uppercase() }
                .ifEmpty { setOf(settings.preferredStorefront.code.uppercase()) }
            val extra = searchProvider.searchAdditionalStorefrontsForTrack(track, queried, limit = 12)
            if (extra.isNotEmpty()) {
                decision = engine.rankAndDecide(track, rawCandidates + extra, albumTracks = listOf(track))
            }
        }
        val winner = decision.bestCandidate
        if (decision.confidence == MatchConfidence.HIGH && winner != null) {
            val targetScope = if (track.identity.albumKey != null) CoverScope.ALBUM_DEFAULT else CoverScope.TRACK_OVERRIDE
            applyService.applyCandidate(
                targetTracks = listOf(track),
                candidate = winner.candidate,
                scope = targetScope,
                matchScore = winner.score.totalScore,
                isManual = false,
                quality = settings.preferredQuality,
            )
            return true
        } else {
            repository.recordTrackMatchOutcome(
                track = track,
                confidence = decision.confidence,
                bestScore = winner?.score?.totalScore ?: 0.0,
                pendingCandidate = winner?.takeIf { decision.confidence == MatchConfidence.MEDIUM },
            )
            return false
        }
    }

    private suspend fun runMatchingPipeline(tracks: List<LocalTrack>, skipExistingCovers: Boolean) {
        val settings = settingsProvider()
        searchProvider.preferredStorefront = settings.preferredStorefront
        searchProvider.optionalDeveloperToken = settings.optionalDeveloperToken

        val accumulatedItems = ArrayList<MatchRowItem>(tracks.size)
        val errorLogs = ArrayList<String>()
        var processed = 0

        mutableState.value = TaskSnapshot(
            phase = TaskPhase.RUNNING,
            totalTracks = tracks.size,
            processedTracks = 0,
            currentTrackDisplay = "准备聚合专辑分组...",
        )

        val toProcess = ArrayList<LocalTrack>()
        for (track in tracks) {
            coroutineContext.ensureActive()
            if (skipExistingCovers && repository.hasAnyEffectiveCover(track)) {
                accumulatedItems += MatchRowItem(
                    track = track,
                    confidence = MatchConfidence.HIGH,
                    bestCandidate = null,
                    state = ItemApplyState.ALREADY_MAPPED,
                )
                processed++
            } else {
                toProcess += track
            }
        }
        recomputeCounters(TaskPhase.RUNNING, tracks.size, processed, "开始查询 Apple Music...", accumulatedItems, errorLogs)

        // 按专辑键分组：有专辑键的多首歌曲合为一组仅查一次；无专辑键的单曲各自独立一组
        val groups: List<List<LocalTrack>> = buildList {
            val byAlbum = LinkedHashMap<String, MutableList<LocalTrack>>()
            for (track in toProcess) {
                val ak = track.identity.albumKey
                if (ak != null) {
                    byAlbum.computeIfAbsent(ak) { mutableListOf() }.add(track)
                } else {
                    add(listOf(track))
                }
            }
            addAll(byAlbum.values)
        }

        val semaphore = Semaphore(settings.maxConcurrency.coerceIn(1, 5))
        val resultsLock = Any()

        try {
            // 按小批次调度以便随时响应暂停与取消
            for (batch in groups.chunked(settings.maxConcurrency.coerceAtLeast(1) * 2)) {
                awaitWhilePaused()
                coroutineContext.ensureActive()

                val deferredBatch = batch.map { groupTracks ->
                    scope.async {
                        semaphore.withPermit {
                            awaitWhilePaused()
                            coroutineContext.ensureActive()
                            processAlbumOrTrackGroup(groupTracks)
                        }
                    }
                }

                val groupOutcomes = deferredBatch.awaitAll()
                synchronized(resultsLock) {
                    for ((rows, logEntry) in groupOutcomes) {
                        accumulatedItems += rows
                        processed += rows.size
                        if (logEntry != null) {
                            errorLogs += logEntry
                        }
                        val lastTrack = rows.lastOrNull()?.track
                        val label = if (lastTrack != null) "${lastTrack.title} - ${lastTrack.artist}" else ""
                        val currentPhase = if (paused) TaskPhase.PAUSED else TaskPhase.RUNNING
                        recomputeCounters(currentPhase, tracks.size, processed, label, accumulatedItems.toList(), errorLogs.toList())
                    }
                }
            }

            val doneSnap = mutableState.value
            mutableState.value = doneSnap.copy(
                phase = TaskPhase.COMPLETED,
                currentTrackDisplay = "全部扫描匹配完成",
            )
            logger?.info(
                "AutoMatchService",
                "自动匹配完成: 总计=${tracks.size}, 成功=${mutableState.value.matchedCount}, " +
                    "待确认=${mutableState.value.pendingConfirmCount}, 未匹配=${mutableState.value.unmatchedCount}",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unexpected: Throwable) {
            logger?.error("AutoMatchService", "自动匹配流水线异常中断", unexpected)
            val snap = mutableState.value
            mutableState.value = snap.copy(
                phase = TaskPhase.COMPLETED,
                errorLogs = snap.errorLogs + "流水线异常: ${unexpected.message}",
            )
        }
    }

    private suspend fun processAlbumOrTrackGroup(
        groupTracks: List<LocalTrack>,
    ): Pair<List<MatchRowItem>, String?> {
        val representative = groupTracks.first()
        val settings = settingsProvider()
        val engine = MatchingEngine(
            highConfidenceThreshold = settings.highConfidenceThreshold,
            mediumConfidenceThreshold = settings.mediumConfidenceThreshold,
            debugLogger = { msg -> logger?.debug("MatchingEngine", msg) },
        )

        return try {
            val rawCandidates = searchProvider.searchForTrack(representative, limit = 15)
            coroutineContext.ensureActive()
            var groupDecision = engine.rankAndDecide(representative, rawCandidates, albumTracks = groupTracks)
            if (groupDecision.confidence != MatchConfidence.HIGH && shouldTryCrossRegionFallback(representative)) {
                val queried = rawCandidates.mapTo(HashSet()) { it.storefront.uppercase() }
                    .ifEmpty { setOf(settings.preferredStorefront.code.uppercase()) }
                val extra = searchProvider.searchAdditionalStorefrontsForTrack(representative, queried, limit = 12)
                if (extra.isNotEmpty()) {
                    coroutineContext.ensureActive()
                    groupDecision = engine.rankAndDecide(
                        track = representative,
                        rawCandidates = rawCandidates + extra,
                        albumTracks = groupTracks,
                    )
                }
            }
            val winner = groupDecision.bestCandidate

            // 若同专辑分组包含多首歌曲，且代表曲目以「歌曲名+艺术家」检索后未命中专辑一致的高/中可信封面，
            // 则自动降级为逐首按「歌曲名+艺术家」独立匹配并写入单曲覆盖，避免错误连坐同组其他歌曲。
            val shouldFallbackPerTrack = groupTracks.size > 1 && (
                winner == null ||
                    groupDecision.confidence == MatchConfidence.LOW ||
                    groupDecision.confidence == MatchConfidence.UNMATCHED ||
                    winner.score.hasAlbumConflict
                )
            if (shouldFallbackPerTrack) {
                val perTrackRows = ArrayList<MatchRowItem>(groupTracks.size)
                val perTrackErrors = ArrayList<String>()
                for (singleTrack in groupTracks) {
                    awaitWhilePaused()
                    coroutineContext.ensureActive()
                    val (singleRows, singleErr) = processAlbumOrTrackGroup(listOf(singleTrack))
                    perTrackRows += singleRows
                    if (singleErr != null) perTrackErrors += singleErr
                }
                return perTrackRows to perTrackErrors.firstOrNull()
            }

            when {
                groupDecision.confidence == MatchConfidence.HIGH && winner != null -> {
                    if (settings.autoApplyHighConfidence) {
                        val targetScope = if (groupTracks.size > 1 && representative.identity.albumKey != null && !winner.score.hasAlbumConflict) {
                            CoverScope.ALBUM_DEFAULT
                        } else if (representative.identity.albumKey != null && !winner.score.hasAlbumConflict) {
                            CoverScope.ALBUM_DEFAULT
                        } else {
                            CoverScope.TRACK_OVERRIDE
                        }
                        applyService.applyCandidate(
                            targetTracks = groupTracks,
                            candidate = winner.candidate,
                            scope = targetScope,
                            matchScore = winner.score.totalScore,
                            isManual = false,
                            quality = settings.preferredQuality,
                        )
                        val rows = groupTracks.map { t ->
                            MatchRowItem(
                                track = t,
                                confidence = MatchConfidence.HIGH,
                                bestCandidate = winner,
                                allCandidates = groupDecision.candidates,
                                state = ItemApplyState.AUTO_APPLIED,
                                selectedForBatch = false,
                            )
                        }
                        rows to null
                    } else {
                        groupTracks.forEach { t ->
                            repository.recordTrackMatchOutcome(t, MatchConfidence.MEDIUM, winner.score.totalScore, winner)
                        }
                        val rows = groupTracks.map { t ->
                            MatchRowItem(
                                track = t,
                                confidence = MatchConfidence.HIGH,
                                bestCandidate = winner,
                                allCandidates = groupDecision.candidates,
                                state = ItemApplyState.HIGH_READY,
                                selectedForBatch = true,
                            )
                        }
                        rows to null
                    }
                }

                groupDecision.confidence == MatchConfidence.MEDIUM && winner != null -> {
                    if (settings.autoApplyHighConfidence) {
                        val targetScope = if (representative.identity.albumKey != null) {
                            CoverScope.ALBUM_DEFAULT
                        } else {
                            CoverScope.TRACK_OVERRIDE
                        }
                        applyService.applyCandidate(
                            targetTracks = groupTracks,
                            candidate = winner.candidate,
                            scope = targetScope,
                            matchScore = winner.score.totalScore,
                            isManual = false,
                            quality = settings.preferredQuality,
                        )
                        val rows = groupTracks.map { t ->
                            MatchRowItem(
                                track = t,
                                confidence = MatchConfidence.MEDIUM,
                                bestCandidate = winner,
                                allCandidates = groupDecision.candidates,
                                state = ItemApplyState.AUTO_APPLIED,
                                selectedForBatch = false,
                            )
                        }
                        rows to null
                    } else {
                        groupTracks.forEach { t ->
                            repository.recordTrackMatchOutcome(t, MatchConfidence.MEDIUM, winner.score.totalScore, winner)
                        }
                        val rows = groupTracks.map { t ->
                            MatchRowItem(
                                track = t,
                                confidence = MatchConfidence.MEDIUM,
                                bestCandidate = winner,
                                allCandidates = groupDecision.candidates,
                                state = ItemApplyState.PENDING_CONFIRM,
                                selectedForBatch = true,
                            )
                        }
                        rows to null
                    }
                }

                else -> {
                    groupTracks.forEach { t ->
                        repository.recordTrackMatchOutcome(
                            track = t,
                            confidence = MatchConfidence.UNMATCHED,
                            bestScore = winner?.score?.totalScore ?: 0.0,
                            pendingCandidate = null,
                        )
                    }
                    val rows = groupTracks.map { t ->
                        MatchRowItem(
                            track = t,
                            confidence = groupDecision.confidence,
                            bestCandidate = winner,
                            allCandidates = groupDecision.candidates,
                            state = ItemApplyState.UNMATCHED,
                            selectedForBatch = false,
                        )
                    }
                    rows to null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val errText = "${representative.title} (${representative.album.ifBlank { "无专辑" }}): ${error.message ?: "请求异常"}"
            logger?.warn("AutoMatchService", "匹配异常: $errText", error)
            val rows = groupTracks.map { t ->
                MatchRowItem(
                    track = t,
                    confidence = MatchConfidence.UNMATCHED,
                    bestCandidate = null,
                    state = ItemApplyState.FAILED,
                    errorMessage = error.message ?: "网络请求异常",
                )
            }
            rows to errText
        }
    }

    private fun shouldTryCrossRegionFallback(track: LocalTrack): Boolean {
        val combined = "${track.album} ${track.artist} ${track.albumArtist} ${track.title}"
        return TextNormalizer.containsCjk(combined) || TextNormalizer.containsJapaneseKana(combined)
    }

    private suspend fun awaitWhilePaused() {
        while (paused) {
            coroutineContext.ensureActive()
            delay(150L)
        }
    }

    private fun recomputeCounters(
        phase: TaskPhase,
        total: Int,
        processed: Int,
        currentLabel: String,
        items: List<MatchRowItem>,
        logs: List<String>,
    ) {
        val matched = items.count { it.state == ItemApplyState.AUTO_APPLIED || it.state == ItemApplyState.ALREADY_MAPPED }
        val pending = items.count { it.state == ItemApplyState.PENDING_CONFIRM || it.state == ItemApplyState.HIGH_READY }
        val unmatched = items.count { it.state == ItemApplyState.UNMATCHED }
        val failed = items.count { it.state == ItemApplyState.FAILED }

        mutableState.value = TaskSnapshot(
            phase = phase,
            totalTracks = total,
            processedTracks = processed,
            matchedCount = matched,
            pendingConfirmCount = pending,
            unmatchedCount = unmatched,
            failedCount = failed,
            currentTrackDisplay = currentLabel,
            items = items,
            errorLogs = logs,
        )
    }

    override fun close() {
        paused = false
        activeJob?.cancel()
        scope.cancel()
    }
}
