package com.applemusic.covermatcher.domain

import com.applemusic.covermatcher.domain.TextNormalizer.VersionTag
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Apple Music 封面候选五维动态评分、跨地区同版本合并与防误判引擎。
 *
 * 完整五维基准权重（缺失维度自动按可用权重等比归一化）：
 * - 专辑名称: 35%（OpenCC 繁简/港台异体归一化 + 原始格式参考分）
 * - 艺人名称: 30%（OpenCC 繁简归一化 + 跨地区双语艺名等价 + 多艺人覆盖）
 * - 歌曲/曲目列表: 20%（支持同专辑多曲目列表重合度与 trackCount 校验，单曲回退至曲名+时长）
 * - 发行年份: 10%（同年份满分，明显跨年冲突扣分）
 * - 专辑版本:  5%（标准版/豪华版/重制版区分 + Live/Remix/精选集/原声带冲突门禁）
 *
 * 阈值保持严格（默认 HIGH >= 85.0, MEDIUM >= 65.0），绝不通过降低阈值换取命中率。
 */
class MatchingEngine(
    val highConfidenceThreshold: Double = DEFAULT_HIGH_THRESHOLD,
    val mediumConfidenceThreshold: Double = DEFAULT_MEDIUM_THRESHOLD,
    private val debugLogger: ((String) -> Unit)? = null,
) {

    fun evaluate(
        track: LocalTrack,
        candidate: MatchCandidate,
        albumTracks: List<LocalTrack> = emptyList(),
    ): MatchingScore {
        val artistSim = computeArtistSimilarity(track, candidate)
        val artistScore100 = round2(artistSim * 100.0)

        val hasLocalAlbum = TextNormalizer.compact(track.album).isNotBlank()
        val hasCandidateAlbum = TextNormalizer.compact(candidate.albumName).isNotBlank()
        val allCandidateAlbumNames = buildList {
            if (candidate.albumName.isNotBlank()) add(candidate.albumName)
            addAll(candidate.alternateAlbumNames.filter(String::isNotBlank))
        }
        val rawAlbumSim = if (hasLocalAlbum && allCandidateAlbumNames.isNotEmpty()) {
            allCandidateAlbumNames.maxOf { TextNormalizer.rawSimilarity(track.album, it) }
        } else {
            null
        }
        val albumSim = if (hasLocalAlbum && allCandidateAlbumNames.isNotEmpty()) {
            val cleanLocalAlbum = TextNormalizer.stripEditionNoiseForAlbumKey(track.album).ifBlank { track.album }
            allCandidateAlbumNames.maxOf { remoteName ->
                val cleanRemoteAlbum = TextNormalizer.stripEditionNoiseForAlbumKey(remoteName).ifBlank { remoteName }
                maxOf(
                    TextNormalizer.similarity(track.album, remoteName),
                    TextNormalizer.similarity(cleanLocalAlbum, cleanRemoteAlbum),
                )
            }
        } else {
            null
        }
        val rawAlbumScore100 = rawAlbumSim?.let { round2(it * 100.0) }
        val albumScore100 = albumSim?.let { round2(it * 100.0) }

        val trackEval = evaluateTrackAndTrackList(track, candidate, albumTracks, hasLocalAlbum, hasCandidateAlbum)
        val trackScore100 = trackEval.singleTrackSim?.let { round2(it * 100.0) }
        val trackListScore100 = trackEval.trackListSim?.let { round2(it * 100.0) }
        val effectiveTrackDim = trackEval.blendedScore

        val versionEval = evaluateVersionAndMetadata(track, candidate)
        val versionScore100 = round2(versionEval.score * 100.0)

        val exactSongAndAlbumMatch = albumSim != null &&
            albumSim >= 0.95 &&
            trackEval.singleTrackSim != null &&
            trackEval.singleTrackSim >= 0.95

        val yearEval = evaluateReleaseYear(
            track = track,
            candidate = candidate,
            isRemasterOrAnniversary = versionEval.isRemasterOrAnniversary,
            exactSongAndAlbumMatch = exactSongAndAlbumMatch,
        )
        val yearScore100 = yearEval.score?.let { round2(it * 100.0) }

        // 动态加权：
        // - 单曲检索候选（含 trackName 且非整专多曲目列表模式）：以「歌曲名称 35% + 艺人 30% + 专辑参考 20% + 年份 10% + 版本 5%」为核心；
        // - 专辑检索候选（无 trackName 或整专多曲目列表模式）：沿用「专辑 35% + 艺人 30% + 曲目列表 20% + 年份 10% + 版本 5%」。
        val isSongMatchMode = !candidate.trackName.isNullOrBlank() &&
            track.title.isNotBlank() &&
            albumTracks.size <= 1
        val weightedParts = mutableListOf<Pair<Double, Double>>()
        if (isSongMatchMode && effectiveTrackDim != null) {
            if (albumSim != null) {
                weightedParts += effectiveTrackDim to WEIGHT_SONG_TRACK
                weightedParts += artistSim to WEIGHT_ARTIST
                weightedParts += albumSim to WEIGHT_SONG_ALBUM_REF
                if (yearEval.score != null) weightedParts += yearEval.score to WEIGHT_YEAR
                weightedParts += versionEval.score to WEIGHT_VERSION
            } else {
                weightedParts += effectiveTrackDim to 0.46
                weightedParts += artistSim to 0.39
                if (yearEval.score != null) weightedParts += yearEval.score to 0.08
                weightedParts += versionEval.score to 0.07
            }
        } else {
            if (albumSim != null) weightedParts += albumSim to WEIGHT_ALBUM
            weightedParts += artistSim to WEIGHT_ARTIST
            if (effectiveTrackDim != null) weightedParts += effectiveTrackDim to WEIGHT_TRACK_LIST
            if (yearEval.score != null) weightedParts += yearEval.score to WEIGHT_YEAR
            weightedParts += versionEval.score to WEIGHT_VERSION

            // 当缺失本地专辑名称时，适当抬升曲目维度权重以便单曲+歌手精准锁定专辑
            if (albumSim == null && effectiveTrackDim != null) {
                weightedParts.clear()
                weightedParts += effectiveTrackDim to 0.46
                weightedParts += artistSim to 0.39
                if (yearEval.score != null) weightedParts += yearEval.score to 0.08
                weightedParts += versionEval.score to 0.07
            }
        }

        val weightSum = weightedParts.sumOf { it.second }.coerceAtLeast(0.0001)
        var total = (weightedParts.sumOf { (v, w) -> v * w } / weightSum) * 100.0

        val penalties = mutableListOf<String>()

        // 安全门禁 1：翻唱 / 伴奏 / 致敬盘拦截
        val localIsTribute = TextNormalizer.isTributeOrKaraokeNoise(track.title) ||
            TextNormalizer.isTributeOrKaraokeNoise(track.album) ||
            TextNormalizer.isTributeOrKaraokeNoise(track.artist)
        val remoteIsTribute = TextNormalizer.isTributeOrKaraokeNoise(candidate.albumName) ||
            TextNormalizer.isTributeOrKaraokeNoise(candidate.trackName.orEmpty()) ||
            TextNormalizer.isTributeOrKaraokeNoise(candidate.artistName)
        val tributeConflict = !localIsTribute && remoteIsTribute

        // 安全门禁 2：同名不同歌手一票否决（除非本地无歌手信息或原声带专辑噪声）
        val hasLocalArtist = track.artist.isNotBlank() || track.albumArtist.isNotBlank()
        val artistIsAlbumNoise = isArtistAlbumNoise(track)
        val localArtistUnreliable = artistIsAlbumNoise ||
            isVariousArtists(track.albumArtist) ||
            isSoundtrackAlbum(track.album)
        val isVariousArtistsAlbum = isVariousArtists(track.albumArtist) || isVariousArtists(candidate.artistName)
        val strongAlbumMatch = !tributeConflict && albumSim != null && albumSim >= 0.92
        val albumCoverMatch = strongAlbumMatch && localArtistUnreliable && !versionEval.severeConflict
        // 跨语种未收录艺人缓和：当歌曲名与专辑名均几乎完全一致（>= 0.95）、无翻唱/版本冲突、
        // 且双方艺人名分属纯汉字与纯拉丁语系（且非已知不同艺人，如 周杰伦 vs JJ Lin）时，
        // 避免仅因中英文命名差异触发硬性“歌手不匹配保护”，改为降档至 MEDIUM 待确认而非压低至 16%。
        val localPrimaryArtistForScript = track.albumArtist.ifBlank { track.artist }
        val crossScriptArtistUncertain = !tributeConflict &&
            !versionEval.severeConflict &&
            exactSongAndAlbumMatch &&
            hasLocalArtist &&
            !isVariousArtistsAlbum &&
            !albumCoverMatch &&
            artistSim < MIN_SAFE_ARTIST_SIMILARITY &&
            TextNormalizer.isCrossScriptNonLatinAndLatin(localPrimaryArtistForScript, candidate.artistName) &&
            !TextNormalizer.areKnownDifferentBilingualArtists(localPrimaryArtistForScript, candidate.artistName)
        val artistConflict = tributeConflict || (
            hasLocalArtist &&
                !isVariousArtistsAlbum &&
                !albumCoverMatch &&
                !crossScriptArtistUncertain &&
                artistSim < MIN_SAFE_ARTIST_SIMILARITY
            )

        // 安全门禁 3：同名不同专辑 / 同歌手不同专辑防串判
        val albumConflict = hasLocalAlbum && albumSim != null &&
            albumSim < MIN_SAFE_ALBUM_SIMILARITY && !albumCoverMatch

        // 安全门禁 4：同歌手不同歌曲防串判（歌曲名+艺术家检索模式下，曲名不符不得高置信自动应用）
        val trackConflict = isSongMatchMode &&
            !albumCoverMatch &&
            trackEval.singleTrackSim != null &&
            trackEval.singleTrackSim < MIN_SAFE_TRACK_SIMILARITY

        if (tributeConflict) {
            total = (total - 45.0).coerceAtMost(38.0)
            penalties += "翻唱/伴奏盘拦截(-45)"
        } else if (artistConflict) {
            total = (total - 35.0).coerceAtMost(45.0)
            penalties += "艺人冲突(-35)"
        } else if (crossScriptArtistUncertain) {
            // 歌曲与专辑均高度一致、仅因中英文/罗马化艺名未收录于别名表导致艺人相似度低：
            // 保持中可信区间（不触发歌手不匹配硬否决，也不直接自动应用 HIGH）。
            total = maxOf(total, 72.0).coerceAtMost(highConfidenceThreshold - 7.0)
            penalties += "跨语种艺名待核对"
        }

        if (trackConflict) {
            total = (total - 22.0).coerceAtMost(highConfidenceThreshold - 4.0)
            penalties += "歌曲名称不符(-22)"
        }

        if (albumConflict) {
            total = (total - 18.0).coerceAtMost(highConfidenceThreshold - 4.0)
            penalties += "专辑不符(-18)"
        }

        if (versionEval.severeConflict) {
            total = (total - 15.0).coerceAtMost(highConfidenceThreshold - 3.0)
            penalties += "Live/Remix/伴奏版本冲突(-15)"
        }

        if (versionEval.releaseTypeConflict && !albumCoverMatch) {
            total = (total - 12.0).coerceAtMost(highConfidenceThreshold - 3.0)
            penalties += "发行类型差异(原声带/精选集 vs 录音室)(-12)"
        }

        if (yearEval.penaltyPoints > 0.0) {
            total -= yearEval.penaltyPoints
            if (yearEval.blocksHighConfidence) {
                total = total.coerceAtMost(highConfidenceThreshold - 3.0)
            }
            penalties += "发行年份差异(${yearEval.yearDiff}年)(-${yearEval.penaltyPoints.toInt()})"
        }

        if (trackEval.trackListConflict) {
            total = (total - 15.0).coerceAtMost(highConfidenceThreshold - 3.0)
            penalties += "专辑曲目列表明显不符(-15)"
        }

        if (albumCoverMatch && albumSim != null) {
            val artistPenalty = when {
                artistIsAlbumNoise || isVariousArtists(track.albumArtist) -> 0.0
                artistSim >= MIN_SAFE_ARTIST_SIMILARITY -> 0.0
                else -> 4.0
            }
            val compilationPenalty = if (
                isVariousArtists(candidate.artistName) && !isVariousArtists(track.albumArtist)
            ) {
                6.0
            } else {
                0.0
            }
            val trackPenalty = if (trackEval.singleTrackSim != null && trackEval.singleTrackSim < 0.55) 6.0 else 0.0
            val albumCoverScore = (albumSim * 100.0 - artistPenalty - compilationPenalty - trackPenalty)
                .coerceIn(0.0, 100.0)
            total = maxOf(total, albumCoverScore)
        }

        val finalTotal = round2(total.coerceIn(0.0, 100.0))

        val confidence = when {
            artistConflict -> MatchConfidence.LOW
            crossScriptArtistUncertain -> if (finalTotal >= mediumConfidenceThreshold) MatchConfidence.MEDIUM else MatchConfidence.LOW
            finalTotal >= highConfidenceThreshold &&
                !albumConflict &&
                !trackConflict &&
                !versionEval.severeConflict &&
                !(versionEval.releaseTypeConflict && !albumCoverMatch) &&
                !trackEval.trackListConflict &&
                !yearEval.blocksHighConfidence &&
                (albumCoverMatch || passesHighConfidenceCorroboration(albumSim, artistSim, effectiveTrackDim, hasLocalArtist)) ->
                MatchConfidence.HIGH
            finalTotal >= mediumConfidenceThreshold -> MatchConfidence.MEDIUM
            else -> MatchConfidence.LOW
        }

        val mergedStorefronts = candidate.mergedStorefronts.ifEmpty { listOf(candidate.storefront) }
        val reason = buildExplanation(
            confidence = confidence,
            total = finalTotal,
            albumScore = albumScore100,
            artistScore = artistScore100,
            trackScore = trackListScore100 ?: trackScore100,
            yearScore = yearScore100,
            artistConflict = artistConflict,
            albumConflict = albumConflict,
            versionConflict = versionEval.severeConflict || (versionEval.releaseTypeConflict && !albumCoverMatch),
            albumCoverMatch = albumCoverMatch,
            penalties = penalties,
        )

        debugLogger?.invoke(
            "MatchDebug | storefront=${mergedStorefronts.joinToString("+")} " +
                "| localAlbum='${track.album}'->'${TextNormalizer.normalize(track.album, stripBrackets = false)}' " +
                "| remoteAlbum='${candidate.albumName}'->'${TextNormalizer.normalize(candidate.albumName, stripBrackets = false)}' " +
                "| localArtist='${track.albumArtist.ifBlank { track.artist }}'->'${TextNormalizer.normalize(track.albumArtist.ifBlank { track.artist }, stripBrackets = false)}' " +
                "| remoteArtist='${candidate.artistName}'->'${TextNormalizer.normalize(candidate.artistName, stripBrackets = false)}' " +
                "| rawAlbum=${rawAlbumScore100 ?: "-"} album=${albumScore100 ?: "-"} artist=$artistScore100 " +
                "track=${trackScore100 ?: "-"} trackList=${trackListScore100 ?: "-"} year=${yearScore100 ?: "-"} version=$versionScore100 " +
                "| penalties=$penalties | total=$finalTotal ($confidence)",
        )

        return MatchingScore(
            totalScore = finalTotal,
            albumScore = albumScore100,
            artistScore = artistScore100,
            trackScore = trackScore100,
            versionScore = versionScore100,
            confidence = confidence,
            hasArtistConflict = artistConflict,
            hasAlbumConflict = albumConflict,
            hasVersionConflict = versionEval.severeConflict || (versionEval.releaseTypeConflict && !albumCoverMatch),
            explanation = reason,
            rawAlbumScore = rawAlbumScore100,
            trackListScore = trackListScore100,
            yearScore = yearScore100,
            penalties = penalties,
            mergedStorefronts = mergedStorefronts,
        )
    }

    fun rankAndDecide(
        track: LocalTrack,
        rawCandidates: List<MatchCandidate>,
        albumTracks: List<LocalTrack> = emptyList(),
    ): TrackMatchDecision {
        if (rawCandidates.isEmpty()) {
            return TrackMatchDecision(
                track = track,
                confidence = MatchConfidence.UNMATCHED,
                bestCandidate = null,
                candidates = emptyList(),
            )
        }

        // 1. 先按语义同专辑同版本合并跨地区候选（US/TW/HK/CN），严格隔离标准版/豪华版/重制版/Live/OST/精选集
        val mergedCandidates = mergeCrossRegionCandidates(rawCandidates)

        // 2. 评分排序：总分降序 -> 无版本冲突优先 -> 封面分辨率更高优先 -> 多地区交叉验证数更多优先
        val scoredAll = mergedCandidates
            .map { ScoredCandidate(it, evaluate(track, it, albumTracks)) }
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.score.totalScore }
                    .thenBy { it.score.hasVersionConflict }
                    .thenByDescending { it.candidate.estimatedMaxDimension }
                    .thenByDescending { it.candidate.mergedStorefronts.size },
            )

        // 3. 兜底按 appleAlbumId 去重
        val deduped = LinkedHashMap<String, ScoredCandidate>()
        for (item in scoredAll) {
            val key = item.candidate.appleAlbumId.ifBlank {
                "${item.candidate.albumName}|${item.candidate.artistName}"
            }
            if (!deduped.containsKey(key)) {
                deduped[key] = item
            }
        }
        val ranked = deduped.values.toList()
        val winner = ranked.firstOrNull()
        val overallConfidence = winner?.score?.confidence ?: MatchConfidence.UNMATCHED

        return TrackMatchDecision(
            track = track,
            confidence = overallConfidence,
            bestCandidate = winner,
            candidates = ranked,
        )
    }

    /**
     * 跨地区候选同版本语义合并：
     * - 归一键 = 归一化核心专辑名 + 归一化主艺人等价键 + 发行版本桶（标准版 / Deluxe / Remastered / Live / OST / 精选集 严格隔离）。
     * - 合并后：互补不同地区的专辑名与艺人别名、收集曲目名列表、保留分辨率最高与元数据最完整的代表条目，并记录 `mergedStorefronts`。
     */
    internal fun mergeCrossRegionCandidates(rawCandidates: List<MatchCandidate>): List<MatchCandidate> {
        if (rawCandidates.size <= 1) {
            return rawCandidates.map { c ->
                if (c.mergedStorefronts.isEmpty()) c.copy(mergedStorefronts = listOf(c.storefront)) else c
            }
        }

        val groups = LinkedHashMap<String, MutableList<MatchCandidate>>()
        for (candidate in rawCandidates) {
            val mergeKey = buildCrossRegionMergeKey(candidate)
            groups.computeIfAbsent(mergeKey) { mutableListOf() }.add(candidate)
        }

        return groups.values.map { members ->
            if (members.size == 1) {
                val single = members.first()
                val tracks = (single.trackTitles + listOfNotNull(single.trackName)).distinct()
                single.copy(
                    mergedStorefronts = single.mergedStorefronts.ifEmpty { listOf(single.storefront) },
                    trackTitles = tracks,
                )
            } else {
                val best = members.maxWith(
                    compareBy<MatchCandidate> { it.estimatedMaxDimension }
                        .thenBy { metadataRichness(it) }
                        .thenBy { if (TextNormalizer.containsCjk(it.albumName)) 1 else 0 },
                )
                val storefronts = LinkedHashSet<String>()
                val altAlbums = LinkedHashSet<String>()
                val altArtists = LinkedHashSet<String>()
                val trackTitles = LinkedHashSet<String>()
                var bestYear = best.releaseYear
                var bestTrackCount = best.trackCount
                var bestDuration = best.durationMs
                var bestTrackName = best.trackName
                var bestArtistId = best.appleArtistId

                for (m in members) {
                    if (m.mergedStorefronts.isNotEmpty()) storefronts.addAll(m.mergedStorefronts)
                    else if (m.storefront.isNotBlank()) storefronts += m.storefront

                    if (m.albumName.isNotBlank() && m.albumName != best.albumName) altAlbums += m.albumName
                    altAlbums.addAll(m.alternateAlbumNames.filter { it.isNotBlank() && it != best.albumName })

                    if (m.artistName.isNotBlank() && m.artistName != best.artistName) altArtists += m.artistName
                    altArtists.addAll(m.alternateArtistNames.filter { it.isNotBlank() && it != best.artistName })

                    m.trackName?.takeIf(String::isNotBlank)?.let { trackTitles += it }
                    trackTitles.addAll(m.trackTitles.filter(String::isNotBlank))

                    if (bestYear == null && m.releaseYear != null) bestYear = m.releaseYear
                    if (bestTrackCount == null && m.trackCount != null) bestTrackCount = m.trackCount
                    if (bestDuration == null && m.durationMs != null) bestDuration = m.durationMs
                    if (bestTrackName.isNullOrBlank() && !m.trackName.isNullOrBlank()) bestTrackName = m.trackName
                    if (bestArtistId.isNullOrBlank() && !m.appleArtistId.isNullOrBlank()) bestArtistId = m.appleArtistId
                }

                best.copy(
                    appleArtistId = bestArtistId,
                    releaseYear = bestYear,
                    trackCount = bestTrackCount,
                    durationMs = bestDuration,
                    trackName = bestTrackName,
                    mergedStorefronts = storefronts.toList(),
                    alternateAlbumNames = altAlbums.toList(),
                    alternateArtistNames = altArtists.toList(),
                    trackTitles = trackTitles.toList(),
                )
            }
        }
    }

    private fun buildCrossRegionMergeKey(candidate: MatchCandidate): String {
        val coreAlbum = TextNormalizer.compact(
            TextNormalizer.stripEditionNoiseForAlbumKey(candidate.albumName).ifBlank { candidate.albumName },
            stripBrackets = true,
        )
        // 优先使用 Apple Music 稳定的唯一艺人 ID（appleArtistId），使未收录于别名表的跨区艺人也能自动聚合互补中英文艺名
        val artistKey = candidate.appleArtistId?.takeIf(String::isNotBlank)?.let { "id:$it" } ?: run {
            val primaryArtist = candidate.artists.firstOrNull() ?: candidate.artistName
            val artistAliases = TextNormalizer.expandArtistAliases(primaryArtist)
            artistAliases.minOrNull()?.replace(" ", "")
                ?: TextNormalizer.compact(primaryArtist, stripBrackets = false)
        }
        val editionBucket = extractEditionBucket(candidate.albumName)
        return "$coreAlbum|$artistKey|$editionBucket"
    }

    private fun extractEditionBucket(albumName: String): String {
        val tags = TextNormalizer.extractVersionTags(albumName)
        val significant = tags.intersect(EDITION_BUCKET_TAGS).sortedBy { it.name }
        return if (significant.isEmpty()) "STANDARD" else significant.joinToString("+") { it.name }
    }

    private fun metadataRichness(c: MatchCandidate): Int {
        var score = 0
        if (c.releaseYear != null) score += 2
        if (c.trackCount != null) score += 2
        if (!c.trackName.isNullOrBlank()) score += 2
        if (c.durationMs != null && c.durationMs > 0) score += 1
        if (!c.genre.isNullOrBlank()) score += 1
        return score
    }

    private data class TrackListEvaluation(
        val singleTrackSim: Double?,
        val trackListSim: Double?,
        val blendedScore: Double?,
        val trackListConflict: Boolean,
    )

    private fun evaluateTrackAndTrackList(
        track: LocalTrack,
        candidate: MatchCandidate,
        albumTracks: List<LocalTrack>,
        hasLocalAlbum: Boolean,
        hasCandidateAlbum: Boolean,
    ): TrackListEvaluation {
        val hasLocalTitle = track.title.isNotBlank()
        val remoteTracks = LinkedHashSet<String>().apply {
            candidate.trackName?.takeIf(String::isNotBlank)?.let { add(it) }
            addAll(candidate.trackTitles.filter(String::isNotBlank))
        }.toList()

        val singleTrackSim = when {
            hasLocalTitle && remoteTracks.isNotEmpty() ->
                remoteTracks.maxOf { TextNormalizer.similarity(track.title, it) }
            hasLocalTitle && !hasLocalAlbum && hasCandidateAlbum ->
                TextNormalizer.similarity(track.title, candidate.albumName)
            else -> null
        }

        // 当具备整张专辑的本地曲目列表（>=2 首）或候选具备曲目列表/trackCount 时，执行曲目列表维校验
        val localTitles = (albumTracks.map { it.title } + track.title)
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinctBy { TextNormalizer.compact(it, stripBrackets = true) }

        var trackListSim: Double? = null
        var trackListConflict = false

        if (localTitles.size >= 2 && remoteTracks.size >= 2) {
            val matchedLocal = localTitles.count { localT ->
                remoteTracks.any { remoteT -> TextNormalizer.similarity(localT, remoteT) >= 0.80 }
            }
            val matchedRemote = remoteTracks.count { remoteT ->
                localTitles.any { localT -> TextNormalizer.similarity(localT, remoteT) >= 0.80 }
            }
            val localRatio = matchedLocal.toDouble() / localTitles.size
            val remoteRatio = matchedRemote.toDouble() / remoteTracks.size
            trackListSim = (maxOf(localRatio, remoteRatio) * 0.65 + minOf(localRatio, remoteRatio) * 0.35)
                .coerceIn(0.0, 1.0)
            // 若远端提供了 >=3 首曲目列表且本地也有 >=3 首，但重合度极低 (<0.25)，判定为曲目列表明显冲突
            if (localTitles.size >= 3 && remoteTracks.size >= 3 && trackListSim < 0.25) {
                trackListConflict = true
            }
        } else if (localTitles.size >= 4 && candidate.trackCount != null && candidate.trackCount > 0) {
            // 本地有 >=4 首同专辑曲目，但候选标注是 1~2 首的 Single，给低曲目数一致分（防把单曲封面误配给完整专辑）
            val countRatio = minOf(localTitles.size, candidate.trackCount).toDouble() /
                maxOf(localTitles.size, candidate.trackCount).toDouble()
            if (candidate.trackCount <= 2 && localTitles.size >= 5) {
                trackListSim = 0.25
            } else if (singleTrackSim == null && countRatio >= 0.5) {
                trackListSim = (0.65 + 0.35 * countRatio).coerceIn(0.0, 1.0)
            }
        }

        val blended = when {
            trackListSim != null && singleTrackSim != null -> trackListSim * 0.60 + singleTrackSim * 0.40
            trackListSim != null -> trackListSim
            singleTrackSim != null -> singleTrackSim
            else -> null
        }

        return TrackListEvaluation(
            singleTrackSim = singleTrackSim,
            trackListSim = trackListSim,
            blendedScore = blended,
            trackListConflict = trackListConflict,
        )
    }

    private data class YearEvaluation(
        val score: Double?,
        val yearDiff: Int,
        val penaltyPoints: Double,
        val blocksHighConfidence: Boolean,
    )

    private fun evaluateReleaseYear(
        track: LocalTrack,
        candidate: MatchCandidate,
        isRemasterOrAnniversary: Boolean,
        exactSongAndAlbumMatch: Boolean,
    ): YearEvaluation {
        val localYear = track.year
        val remoteYear = candidate.releaseYear
        if (localYear !in 1900..2100 || remoteYear == null || remoteYear !in 1900..2100) {
            return YearEvaluation(score = null, yearDiff = 0, penaltyPoints = 0.0, blocksHighConfidence = false)
        }
        val diff = abs(localYear - remoteYear)
        val score = when {
            diff == 0 -> 1.0
            diff == 1 -> 0.92
            diff == 2 -> 0.82
            diff in 3..4 -> 0.65
            isRemasterOrAnniversary -> 0.70 // 重制版/周年版发行年晚于原版属正常现象
            exactSongAndAlbumMatch && diff in 5..7 -> 0.45 // 歌曲与专辑完全一致时的跨地区/再版软惩罚
            exactSongAndAlbumMatch -> 0.35 // 歌曲与专辑完全一致时的长期再版/重贴标软惩罚
            else -> 0.15
        }
        val penaltyPoints = when {
            isRemasterOrAnniversary || diff < 5 -> 0.0
            exactSongAndAlbumMatch && diff in 5..7 -> 4.0
            exactSongAndAlbumMatch -> 6.0
            else -> 10.0
        }
        val blocksHigh = !isRemasterOrAnniversary && diff >= 8 && !exactSongAndAlbumMatch
        return YearEvaluation(
            score = score,
            yearDiff = diff,
            penaltyPoints = penaltyPoints,
            blocksHighConfidence = blocksHigh,
        )
    }

    private fun passesHighConfidenceCorroboration(
        albumSim: Double?,
        artistSim: Double,
        trackSim: Double?,
        hasLocalArtist: Boolean,
    ): Boolean {
        if (hasLocalArtist && artistSim < 0.72) return false
        return when {
            albumSim != null && trackSim != null -> albumSim >= 0.78 && trackSim >= 0.72
            albumSim != null -> albumSim >= 0.82
            trackSim != null -> trackSim >= 0.85 && artistSim >= 0.80
            else -> false
        }
    }

    private fun computeArtistSimilarity(track: LocalTrack, candidate: MatchCandidate): Double {
        val localArtists = (track.artists + track.albumArtists)
            .ifEmpty { listOfNotNull(track.artist.takeIf(String::isNotBlank), track.albumArtist.takeIf(String::isNotBlank)) }
            .distinctBy { TextNormalizer.compact(it, stripBrackets = false) }

        val candidateArtistPool = buildList {
            if (candidate.artistName.isNotBlank()) add(candidate.artistName)
            addAll(candidate.alternateArtistNames.filter(String::isNotBlank))
        }
        val remoteArtists = (candidate.artists + candidateArtistPool.flatMap { TextNormalizer.splitArtists(it) })
            .distinctBy { TextNormalizer.compact(it, stripBrackets = false) }

        if (localArtists.isEmpty() && remoteArtists.isEmpty()) return 1.0
        if (localArtists.isEmpty()) return 0.65
        if (remoteArtists.isEmpty()) return 0.0

        val localPrimaryStr = track.albumArtist.ifBlank { track.artist }
        val directWhole = candidateArtistPool.maxOfOrNull {
            TextNormalizer.artistNameSimilarity(localPrimaryStr, it)
        } ?: 0.0

        val localCoverage = localArtists.map { l ->
            remoteArtists.maxOf { r -> TextNormalizer.artistNameSimilarity(l, r) }
        }.average()

        val remoteCoverage = remoteArtists.map { r ->
            localArtists.maxOf { l -> TextNormalizer.artistNameSimilarity(l, r) }
        }.average()

        val primaryMatch = remoteArtists.maxOf { TextNormalizer.artistNameSimilarity(track.primaryArtist, it) }
        val blendedSet = minOf(localCoverage, remoteCoverage) * 0.40 + maxOf(localCoverage, remoteCoverage) * 0.60

        return maxOf(directWhole, blendedSet, primaryMatch * 0.92).coerceIn(0.0, 1.0)
    }

    private data class VersionEvaluation(
        val score: Double,
        val severeConflict: Boolean,
        val releaseTypeConflict: Boolean,
        val isRemasterOrAnniversary: Boolean,
    )

    private fun evaluateVersionAndMetadata(track: LocalTrack, candidate: MatchCandidate): VersionEvaluation {
        val localTags = TextNormalizer.extractVersionTags(track.title) + TextNormalizer.extractVersionTags(track.album)
        val remoteTags = TextNormalizer.extractVersionTags(candidate.trackName.orEmpty()) +
            TextNormalizer.extractVersionTags(candidate.albumName) +
            if (candidate.explicitness.equals("explicit", ignoreCase = true)) setOf(VersionTag.EXPLICIT) else emptySet()

        val criticalTags = setOf(VersionTag.LIVE, VersionTag.INSTRUMENTAL, VersionTag.REMIX, VersionTag.ACOUSTIC)
        val localCritical = localTags.intersect(criticalTags)
        val remoteCritical = remoteTags.intersect(criticalTags)
        val severeConflict = localCritical != remoteCritical

        // 原声带 / 精选集 与 录音室专辑 类型冲突检测
        val typeTags = setOf(VersionTag.SOUNDTRACK, VersionTag.COMPILATION)
        val localTypes = localTags.intersect(typeTags)
        val remoteTypes = remoteTags.intersect(typeTags)
        val releaseTypeConflict = localTypes != remoteTypes

        val isRemasterOrAnniversary = VersionTag.REMASTERED in remoteTags ||
            VersionTag.ANNIVERSARY in remoteTags ||
            VersionTag.REMASTERED in localTags ||
            VersionTag.ANNIVERSARY in localTags

        var score = when {
            severeConflict -> 0.15
            releaseTypeConflict -> 0.35
            localTags == remoteTags -> 1.0
            (remoteTags - localTags).all {
                it in setOf(VersionTag.DELUXE, VersionTag.REMASTERED, VersionTag.EXPLICIT, VersionTag.SINGLE_OR_EP)
            } -> 0.88
            else -> 0.72
        }

        if (track.durationMs > 0 && candidate.durationMs != null && candidate.durationMs > 0) {
            val diffMs = abs(track.durationMs - candidate.durationMs)
            val durationFactor = when {
                diffMs <= 3_000L -> 1.0
                diffMs <= 8_000L -> 0.85
                diffMs <= 20_000L -> 0.60
                else -> 0.25
            }
            score = score * 0.55 + durationFactor * 0.45
        }

        return VersionEvaluation(
            score = score.coerceIn(0.0, 1.0),
            severeConflict = severeConflict,
            releaseTypeConflict = releaseTypeConflict,
            isRemasterOrAnniversary = isRemasterOrAnniversary,
        )
    }

    private fun isVariousArtists(artist: String): Boolean {
        if (artist.isBlank()) return false
        val norm = TextNormalizer.normalize(artist)
        return norm in setOf("various artists", "various", "群星", "合辑", "原声带", "soundtrack", "v a")
    }

    private fun isArtistAlbumNoise(track: LocalTrack): Boolean {
        val artist = track.albumArtist.ifBlank { track.artist }
        if (artist.isBlank() || track.album.isBlank()) return false
        val compactArtist = TextNormalizer.compact(artist, stripBrackets = false)
        val compactAlbum = TextNormalizer.compact(track.album, stripBrackets = false)
        if (compactArtist.length < 2 || compactAlbum.length < 2) return false
        if (compactArtist == compactAlbum) return false
        return compactAlbum.contains(compactArtist) &&
            compactAlbum.length >= compactArtist.length + 2
    }

    private fun isSoundtrackAlbum(album: String): Boolean {
        if (album.isBlank()) return false
        val norm = TextNormalizer.normalize(album, stripBrackets = false)
        return norm.contains("soundtrack") ||
            norm.contains("ost") ||
            norm.contains("电影原声") ||
            norm.contains("原声带")
    }

    private fun buildExplanation(
        confidence: MatchConfidence,
        total: Double,
        albumScore: Double?,
        artistScore: Double,
        trackScore: Double?,
        yearScore: Double?,
        artistConflict: Boolean,
        albumConflict: Boolean,
        versionConflict: Boolean,
        albumCoverMatch: Boolean,
        penalties: List<String>,
    ): String = buildString {
        append(confidence.label).append(" (").append(total).append("分)")
        val parts = mutableListOf<String>()
        albumScore?.let { parts += "专辑 ${it}%" }
        parts += "歌手 ${artistScore}%"
        trackScore?.let { parts += "曲目 ${it}%" }
        yearScore?.let { parts += "年份 ${it}%" }
        if (parts.isNotEmpty()) {
            append(" · ").append(parts.joinToString(" / "))
        }
        if (albumCoverMatch) append(" [原声/专辑封面匹配]")
        if (artistConflict) append(" [歌手不匹配保护]")
        if (albumConflict) append(" [专辑差异需确认]")
        if (versionConflict) append(" [版本/类型差异]")
        if (penalties.isNotEmpty() && !artistConflict && !albumConflict && !versionConflict) {
            append(" [").append(penalties.joinToString("; ")).append("]")
        }
    }

    private fun round2(value: Double): Double =
        (value * 100.0).roundToInt() / 100.0

    companion object {
        const val DEFAULT_HIGH_THRESHOLD = 85.0
        const val DEFAULT_MEDIUM_THRESHOLD = 65.0
        private const val WEIGHT_ALBUM = 0.35
        private const val WEIGHT_SONG_TRACK = 0.35
        private const val WEIGHT_SONG_ALBUM_REF = 0.20
        private const val WEIGHT_ARTIST = 0.30
        private const val WEIGHT_TRACK_LIST = 0.20
        private const val WEIGHT_YEAR = 0.10
        private const val WEIGHT_VERSION = 0.05
        private const val MIN_SAFE_ARTIST_SIMILARITY = 0.62
        private const val MIN_SAFE_ALBUM_SIMILARITY = 0.65
        private const val MIN_SAFE_TRACK_SIMILARITY = 0.45

        private val EDITION_BUCKET_TAGS = setOf(
            VersionTag.DELUXE,
            VersionTag.REMASTERED,
            VersionTag.ANNIVERSARY,
            VersionTag.LIVE,
            VersionTag.REMIX,
            VersionTag.ACOUSTIC,
            VersionTag.INSTRUMENTAL,
            VersionTag.SOUNDTRACK,
            VersionTag.COMPILATION,
            VersionTag.SINGLE_OR_EP,
        )
    }
}
