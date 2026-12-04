package com.applemusic.covermatcher.application

import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.domain.MatchingEngine
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverFileStore
import java.nio.file.Path

/**
 * 单曲手动搜索与无损候选大图预览服务。
 *
 * 严格遵守要求：预览阶段仅将候选图片下载至 temporary 临时区，绝不修改任何生效封面映射！
 */
class ManualSearchService(
    private val searchProvider: AppleMusicSearchProvider,
    private val downloader: ArtworkDownloader,
    private val fileStore: CoverFileStore,
    private val matchingEngineProvider: () -> MatchingEngine,
) {
    data class PreviewResult(
        val candidate: MatchCandidate,
        val temporaryImagePath: Path,
        val imageBytes: ByteArray,
        val width: Int,
        val height: Int,
        val byteSize: Long,
        val resolvedUrl: String,
    )

    fun defaultQueryFor(track: LocalTrack): String =
        listOf(track.title.takeIf(String::isNotBlank) ?: track.album, track.primaryArtist)
            .filter(String::isNotBlank)
            .joinToString(" ")
            .ifBlank { track.album.ifBlank { track.title } }

    suspend fun searchCandidates(
        targetTrack: LocalTrack?,
        keywords: String,
        storefront: AppleStorefront,
        limit: Int = 24,
    ): List<ScoredCandidate> {
        val raw = searchProvider.searchManual(keywords = keywords, storefront = storefront, limit = limit)
        if (raw.isEmpty()) return emptyList()
        val engine = matchingEngineProvider()
        return if (targetTrack != null) {
            engine.rankAndDecide(targetTrack, raw).candidates
        } else {
            val dummyTrack = LocalTrack(
                spwTrackId = "",
                title = keywords,
                artist = "",
                album = keywords,
                path = "",
            )
            raw.map { ScoredCandidate(it, engine.evaluate(dummyTrack, it)) }
        }
    }

    /**
     * 加载候选封面高清大图以供大图对比预览（绝不写入正式 covers/ 或数据库映射）。
     */
    suspend fun loadCandidatePreview(
        candidate: MatchCandidate,
        quality: ArtworkQuality = ArtworkQuality.HD_1200,
    ): PreviewResult {
        val downloaded = downloader.downloadCandidateArtwork(candidate, quality)
        val validated = downloaded.validated
        val tempFile = fileStore.writeTemporaryPreview(validated)
        return PreviewResult(
            candidate = candidate,
            temporaryImagePath = tempFile,
            imageBytes = validated.bytes,
            width = validated.width,
            height = validated.height,
            byteSize = validated.bytes.size.toLong(),
            resolvedUrl = downloaded.resolvedUrl,
        )
    }
}
