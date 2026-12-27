package com.applemusic.covermatcher.provider

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.domain.OpenCcConverter
import com.applemusic.covermatcher.domain.TextNormalizer
import com.applemusic.covermatcher.storage.SearchCache
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext

/**
 * 可注入的 HTTP 传输契约，便于生产环境使用 HttpURLConnection，测试环境注入超时/429/异常仿真器。
 */
interface AppleHttpTransport {
    data class Response(
        val statusCode: Int,
        val body: ByteArray,
        val headers: Map<String, List<String>> = emptyMap(),
    )

    @Throws(IOException::class, InterruptedException::class)
    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Long = 10_000L): Response
}

class JdkAppleHttpTransport(
    connectTimeoutMs: Long = 8_000L,
) : AppleHttpTransport {

    private val connectTimeoutMillis: Int =
        connectTimeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS).toInt()

    /**
     * 使用 java.base 中的 HttpURLConnection 发起 GET 请求。
     *
     * SPW 1.19.3 使用 jlink 裁剪运行时，不包含 java.net.http 模块；因此不能使用 HttpClient。
     * 这里保持与旧实现相同的语义：连接/读取超时、跟随重定向、gzip 解压、响应体大小上限。
     */
    override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
        val connection = try {
            URI.create(url).toURL().openConnection() as? HttpURLConnection
        } catch (error: IllegalArgumentException) {
            throw IOException("HTTP URL 格式非法: $url", error)
        } ?: throw IOException("仅支持 HTTP/HTTPS 请求: $url")

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS).toInt()
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept-Encoding", "gzip")
            for ((name, value) in headers) {
                connection.setRequestProperty(name, value)
            }

            val status = connection.responseCode
            val rawBody = readResponseBody(connection, status)
            val contentEncoding = connection.getHeaderField("Content-Encoding").orEmpty()
            val body = if (contentEncoding.contains("gzip", ignoreCase = true) && rawBody.isNotEmpty()) {
                GZIPInputStream(ByteArrayInputStream(rawBody)).use { it.readBytes() }
            } else {
                rawBody
            }
            if (body.size > MAX_RESPONSE_BYTES) {
                throw IOException("HTTP 响应解压后超过大小上限 (${body.size} bytes)")
            }
            val responseHeaders = connection.headerFields.entries
                .mapNotNull { (name, values) -> name?.let { it to (values ?: emptyList()) } }
                .toMap()
            return AppleHttpTransport.Response(
                statusCode = status,
                body = body,
                headers = responseHeaders,
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun readResponseBody(connection: HttpURLConnection, status: Int): ByteArray {
        val input = if (status in 200..299) {
            runCatching { connection.inputStream }.getOrNull()
        } else {
            runCatching { connection.errorStream }.getOrNull()
        } ?: return ByteArray(0)

        input.use { stream ->
            val output = ByteArrayOutputStream(16 * 1024)
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("HTTP 响应读取被中断")
                }
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("HTTP 响应超过大小上限 (${total} bytes)")
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    companion object {
        const val USER_AGENT = "AppleMusicCoverMatcher-SPW/1.0"
        private const val MIN_TIMEOUT_MS = 1_000L
        private const val MAX_TIMEOUT_MS = 60_000L
        private val MAX_RESPONSE_BYTES = ImageProcessor.MAX_IMAGE_BYTES + 1024 * 1024
    }
}

/**
 * Apple Music 专辑与歌曲封面搜索服务。
 *
 * 1. 默认走合法稳定的 Apple 官方公开搜索接口 (itunes.apple.com/search)，无需任何硬编码密钥；
 * 2. 若用户在设置中自行提供 Apple Music Developer Token，支持切换至官方 Catalog API (api.music.apple.com)；
 * 3. 内置按优先级多策略查询、跨曲库地区回退、搜索缓存、最小间隔限流与指数退避重试。
 */
class AppleMusicSearchProvider(
    private val transport: AppleHttpTransport = JdkAppleHttpTransport(),
    private val searchCache: SearchCache? = null,
    private val logger: PluginLogger? = null,
    private val minRequestIntervalMs: Long = 1_200L,
    private val maxRetries: Int = 2,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val rateLock = Any()
    private var lastRequestAtMs: Long = 0L

    @Volatile
    private var blockedUntilMs: Long = 0L

    private class AppleSearchBlockedException(message: String) : IOException(message)

    @Volatile
    var preferredStorefront: AppleStorefront = AppleStorefront.CN

    @Volatile
    var optionalDeveloperToken: String = ""

    /**
     * 针对单首本地歌曲按多级优先级自动检索 Apple Music 封面候选列表（以「歌曲名称 + 艺术家名称」为核心）：
     * 1. 歌曲名称 + 艺术家 (entity=song)
     * 2. 中文繁/简关键词变体补充检索 (entity=song，仅在首轮命中较少时触发)
     * 3. 专辑名称 + 艺术家 (entity=album，作为无标题或结果不足时的兜底)
     * 4. 备选国家地区 Storefront 跨区回退（优先 song，次选 album）
     */
    suspend fun searchForTrack(track: LocalTrack, limit: Int = 15): List<MatchCandidate> {
        coroutineContext.ensureActive()
        val storefronts = selectStorefrontsFor(track)
        val primaryCountry = storefronts.first().code
        val results = ArrayList<MatchCandidate>(limit * 2)

        val cleanTitle = track.title.trim()
        val primaryArtist = track.primaryArtist.trim()
        val cleanAlbum = TextNormalizer.stripEditionNoiseForAlbumKey(track.album).ifBlank { track.album.trim() }

        // 优先级 1：歌曲名称 + 艺术家 (entity=song)
        if (cleanTitle.isNotBlank() && primaryArtist.isNotBlank()) {
            val primaryKeywords = "$cleanTitle $primaryArtist"
            results += queryEndpoint(
                keywords = primaryKeywords,
                entity = "song",
                country = primaryCountry,
                limit = limit,
                strategyTag = "track+artist",
            )

            // 优先级 2：若为中文曲目且首轮命中较少，尝试繁/简变体关键词再检索一次
            if (results.size < 3 && TextNormalizer.containsCjk(primaryKeywords)) {
                val variantKeywords = pickPreferredScriptVariant(primaryKeywords, primaryCountry)
                if (variantKeywords != null) {
                    coroutineContext.ensureActive()
                    results += queryEndpoint(
                        keywords = variantKeywords,
                        entity = "song",
                        country = primaryCountry,
                        limit = limit,
                        strategyTag = "track+artist-script-variant",
                    )
                }
            }
        }

        // 优先级 3：兜底——无歌曲标题或前两步命中不足时，补充「专辑名称 + 艺术家」或「歌曲名称 + 专辑名称」
        if (cleanAlbum.isNotBlank() && primaryArtist.isNotBlank() && (cleanTitle.isBlank() || results.size < 3)) {
            coroutineContext.ensureActive()
            results += queryEndpoint(
                keywords = "$cleanAlbum $primaryArtist",
                entity = "album",
                country = primaryCountry,
                limit = limit,
                strategyTag = "album+artist-fallback",
            )
        }

        if (cleanTitle.isNotBlank() && cleanAlbum.isNotBlank() && results.isEmpty()) {
            coroutineContext.ensureActive()
            results += queryEndpoint(
                keywords = "$cleanTitle $cleanAlbum",
                entity = "song",
                country = primaryCountry,
                limit = limit,
                strategyTag = "track+album-fallback",
            )
        }

        // 优先级 4：备选地区 Storefront 回退（优先按歌曲名 + 艺术家跨区检索）
        if (results.isEmpty()) {
            val useSong = cleanTitle.isNotBlank()
            val fallbackKeyword = when {
                useSong -> listOf(cleanTitle, primaryArtist)
                else -> listOf(cleanAlbum, primaryArtist)
            }.filter(String::isNotBlank)
                .joinToString(" ")
            val fallbackEntity = if (useSong) "song" else "album"
            if (fallbackKeyword.isNotBlank()) {
                for (fallbackStorefront in storefronts.drop(1)) {
                    coroutineContext.ensureActive()
                    val fallbackHits = queryEndpoint(
                        keywords = fallbackKeyword,
                        entity = fallbackEntity,
                        country = fallbackStorefront.code,
                        limit = limit,
                        strategyTag = "fallback-${fallbackStorefront.code}",
                    )
                    if (fallbackHits.isNotEmpty()) {
                        results += fallbackHits
                    } else if (TextNormalizer.containsCjk(fallbackKeyword)) {
                        val variant = pickPreferredScriptVariant(fallbackKeyword, fallbackStorefront.code)
                        if (variant != null) {
                            coroutineContext.ensureActive()
                            val variantHits = queryEndpoint(
                                keywords = variant,
                                entity = fallbackEntity,
                                country = fallbackStorefront.code,
                                limit = limit,
                                strategyTag = "fallback-${fallbackStorefront.code}-variant",
                            )
                            if (variantHits.isNotEmpty()) {
                                results += variantHits
                            }
                        }
                    }
                }
            }
        }

        return results.distinctBy { "${it.storefront}|${it.appleAlbumId}|${it.appleTrackId.orEmpty()}" }.take(limit * 2)
    }

    /**
     * 当主地区（例如 US）未命中高可信结果时，按曲目语种补充检索其他 Apple Music 地区（CN / TW / HK / JP），
     * 优先使用「歌曲名称 + 艺术家名称」(entity=song)，并在港台区按需尝试繁体变体关键词。
     */
    suspend fun searchAdditionalStorefrontsForTrack(
        track: LocalTrack,
        alreadyQueried: Set<String> = emptySet(),
        limit: Int = 12,
    ): List<MatchCandidate> {
        coroutineContext.ensureActive()
        val queriedUpper = alreadyQueried.mapTo(HashSet()) { it.trim().uppercase() }
        val extraStorefronts = selectStorefrontsFor(track)
            .filterNot { it.code.uppercase() in queriedUpper }
        if (extraStorefronts.isEmpty()) return emptyList()

        val cleanTitle = track.title.trim()
        val primaryArtist = track.primaryArtist.trim()
        val cleanAlbum = TextNormalizer.stripEditionNoiseForAlbumKey(track.album).ifBlank { track.album.trim() }
        val useSong = cleanTitle.isNotBlank()
        val fallbackKeyword = when {
            useSong -> listOf(cleanTitle, primaryArtist)
            else -> listOf(cleanAlbum, primaryArtist)
        }.filter(String::isNotBlank)
            .joinToString(" ")
        if (fallbackKeyword.isBlank()) return emptyList()

        val entity = if (useSong) "song" else "album"
        val extraResults = ArrayList<MatchCandidate>(limit * extraStorefronts.size)
        for (storefront in extraStorefronts) {
            coroutineContext.ensureActive()
            val hits = runCatching {
                queryEndpoint(
                    keywords = fallbackKeyword,
                    entity = entity,
                    country = storefront.code,
                    limit = limit,
                    strategyTag = "cross-region-${storefront.code}",
                )
            }.onFailure { err ->
                logger?.debug("AppleMusicSearch", "跨地区补充检索 ${storefront.code} 失败: ${err.message}")
            }.getOrDefault(emptyList())
            if (hits.isNotEmpty()) {
                extraResults += hits
            } else if (TextNormalizer.containsCjk(fallbackKeyword)) {
                val variant = pickPreferredScriptVariant(fallbackKeyword, storefront.code)
                if (variant != null) {
                    coroutineContext.ensureActive()
                    val variantHits = runCatching {
                        queryEndpoint(
                            keywords = variant,
                            entity = entity,
                            country = storefront.code,
                            limit = limit,
                            strategyTag = "cross-region-${storefront.code}-variant",
                        )
                    }.getOrDefault(emptyList())
                    if (variantHits.isNotEmpty()) {
                        extraResults += variantHits
                    }
                }
            }
        }
        return extraResults
            .distinctBy { "${it.storefront}|${it.appleAlbumId}|${it.appleTrackId.orEmpty()}" }
            .take(limit * 3)
    }

    /**
     * 手动自定义关键词搜索（优先检索单曲再补充专辑封面，供用户在单曲匹配页自由挑选）。
     */
    suspend fun searchManual(
        keywords: String,
        storefront: AppleStorefront = preferredStorefront,
        limit: Int = 25,
    ): List<MatchCandidate> {
        val trimmed = keywords.trim()
        if (trimmed.isEmpty()) return emptyList()
        coroutineContext.ensureActive()

        val songs = queryEndpoint(
            keywords = trimmed,
            entity = "song",
            country = storefront.code,
            limit = limit,
            strategyTag = "manual-song",
        )
        coroutineContext.ensureActive()
        val albums = queryEndpoint(
            keywords = trimmed,
            entity = "album",
            country = storefront.code,
            limit = limit,
            strategyTag = "manual-album",
        )
        return (songs + albums)
            .distinctBy { it.appleAlbumId.ifBlank { "${it.albumName}|${it.artistName}" } }
            .take(limit)
    }

    private fun pickPreferredScriptVariant(keywords: String, countryCode: String): String? {
        val variants = OpenCcConverter.buildSearchKeywordVariants(keywords)
        if (variants.size <= 1) return null
        val upper = countryCode.uppercase()
        val trad = OpenCcConverter.toTraditional(keywords)
        val simp = OpenCcConverter.toSimplified(keywords)
        return when {
            upper in setOf("TW", "HK") && trad != keywords -> trad
            upper == "CN" && simp != keywords -> simp
            else -> variants.firstOrNull { it != keywords }
        }
    }

    private fun selectStorefrontsFor(track: LocalTrack): List<AppleStorefront> {
        val combined = "${track.title} ${track.artist} ${track.album} ${track.albumArtist}"
        val ordered = LinkedHashSet<AppleStorefront>()
        ordered += preferredStorefront
        when {
            TextNormalizer.containsJapaneseKana(combined) -> {
                ordered += AppleStorefront.JP
                ordered += AppleStorefront.US
            }
            TextNormalizer.containsCjk(combined) -> {
                ordered += AppleStorefront.CN
                ordered += AppleStorefront.TW
                ordered += AppleStorefront.HK
                ordered += AppleStorefront.JP
                ordered += AppleStorefront.US
            }
            else -> {
                ordered += AppleStorefront.US
                ordered += AppleStorefront.CN
            }
        }
        return ordered.take(4)
    }

    private suspend fun queryEndpoint(
        keywords: String,
        entity: String,
        country: String,
        limit: Int,
        strategyTag: String,
    ): List<MatchCandidate> {
        val token = optionalDeveloperToken.trim()
        val mode = if (token.isNotEmpty()) "catalog" else "itunes"
        val cacheKey = "v2|$mode|$country|$entity|${limit.coerceIn(1, 50)}|${keywords.trim().lowercase()}"

        searchCache?.get(cacheKey)?.let { cached ->
            return cached.map { it.copy(queryStrategy = strategyTag) }
        }

        val parsed = if (token.isNotEmpty()) {
            runCatching {
                executeCatalogSearch(keywords, entity, country, limit, token, strategyTag)
            }.getOrElse { error ->
                logger?.warn("AppleMusicSearch", "Catalog API 请求失败，回退至公开 iTunes Search 接口: ${error.message}")
                executeItunesPublicSearch(keywords, entity, country, limit, strategyTag)
            }
        } else {
            executeItunesPublicSearch(keywords, entity, country, limit, strategyTag)
        }

        searchCache?.put(cacheKey, parsed)
        return parsed
    }

    private suspend fun executeItunesPublicSearch(
        keywords: String,
        entity: String,
        country: String,
        limit: Int,
        strategyTag: String,
    ): List<MatchCandidate> {
        val encoded = URLEncoder.encode(keywords.trim(), StandardCharsets.UTF_8)
        val safeEntity = if (entity == "album") "album" else "song"
        val url = "https://itunes.apple.com/search?term=$encoded&media=music&entity=$safeEntity" +
            "&country=${country.lowercase()}&limit=${limit.coerceIn(1, 50)}"

        val bodyText = executeWithRetryAndRateLimit(
            url = url,
            headers = mapOf("Accept" to "application/json"),
        )
        return parseItunesJson(bodyText, country.uppercase(), strategyTag)
    }

    private suspend fun executeCatalogSearch(
        keywords: String,
        entity: String,
        country: String,
        limit: Int,
        developerToken: String,
        strategyTag: String,
    ): List<MatchCandidate> {
        val encoded = URLEncoder.encode(keywords.trim(), StandardCharsets.UTF_8)
        val types = if (entity == "album") "albums" else "songs"
        val url = "https://api.music.apple.com/v1/catalog/${country.lowercase()}/search" +
            "?term=$encoded&types=$types&limit=${limit.coerceIn(1, 25)}"

        val bodyText = executeWithRetryAndRateLimit(
            url = url,
            headers = mapOf(
                "Accept" to "application/json",
                "Authorization" to "Bearer $developerToken",
            ),
        )
        return parseCatalogJson(bodyText, country.uppercase(), strategyTag)
    }

    private suspend fun executeWithRetryAndRateLimit(
        url: String,
        headers: Map<String, String>,
    ): String {
        var lastError: Throwable? = null
        for (attempt in 0..maxRetries) {
            coroutineContext.ensureActive()
            val now = System.currentTimeMillis()
            if (now < blockedUntilMs) {
                val seconds = ((blockedUntilMs - now) / 1000L).coerceAtLeast(1L)
                throw AppleSearchBlockedException("Apple Music 搜索风控冷却中，请在 ${seconds} 秒后重试")
            }
            throttleIfNeeded()
            try {
                val resp = transport.get(url, headers, timeoutMs = 10_000L)
                when (resp.statusCode) {
                    in 200..299 -> {
                        val text = resp.body.toString(StandardCharsets.UTF_8).trim()
                        if (text.isEmpty()) throw IOException("Apple Music 搜索接口返回空响应")
                        return text
                    }
                    403 -> {
                        // 403 通常是 IP/风控级限制，继续重试只会加重封锁；直接熔断冷却。
                        blockedUntilMs = System.currentTimeMillis() + 10 * 60_000L
                        logger?.warn(
                            "AppleMusicSearch",
                            "HTTP 403（IP 风控/限流），已暂停 Apple Music 搜索 10 分钟，期间不再发起请求",
                        )
                        throw AppleSearchBlockedException(
                            "Apple Music 返回 HTTP 403（IP 风控/限流），已暂停搜索 10 分钟",
                        )
                    }
                    429 -> {
                        val retryAfterSeconds = resp.headers.entries
                            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                            ?.value?.firstOrNull()?.toLongOrNull()
                        val backoffMs = (5_000L * (1L shl attempt)).coerceAtMost(60_000L)
                        val waitMs = maxOf(backoffMs, (retryAfterSeconds ?: 0L) * 1_000L)
                            .coerceAtMost(60_000L)
                        lastError = IOException("Apple Music 接口触发限流 (HTTP 429)")
                        if (attempt < maxRetries) {
                            logger?.warn(
                                "AppleMusicSearch",
                                "HTTP 429，${waitMs}ms 后重试 (${attempt + 1}/$maxRetries)",
                            )
                            delay(waitMs)
                            continue
                        }
                        blockedUntilMs = maxOf(
                            blockedUntilMs,
                            System.currentTimeMillis() + 60_000L,
                        )
                    }
                    502, 503, 504 -> {
                        val waitMs = (900L * (1L shl attempt)).coerceAtMost(5_000L)
                        lastError = IOException("Apple Music 接口繁忙 (HTTP ${resp.statusCode})")
                        if (attempt < maxRetries) {
                            logger?.warn(
                                "AppleMusicSearch",
                                "HTTP ${resp.statusCode}，将在 ${waitMs}ms 后重试 (${attempt + 1}/$maxRetries)",
                            )
                            delay(waitMs)
                            continue
                        }
                    }
                    else -> {
                        throw IOException("Apple Music 搜索请求失败 (HTTP ${resp.statusCode})")
                    }
                }
            } catch (blocked: AppleSearchBlockedException) {
                throw blocked
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Throwable) {
                coroutineContext.ensureActive()
                lastError = error
                if (attempt < maxRetries) {
                    val waitMs = (500L * (1L shl attempt)).coerceAtMost(3_000L)
                    logger?.warn("AppleMusicSearch", "网络请求异常 (${error.message})，${waitMs}ms 后重试 (${attempt + 1}/$maxRetries)")
                    delay(waitMs)
                }
            }
        }
        throw IOException("Apple Music 搜索失败: ${lastError?.message ?: "未知网络错误"}", lastError)
    }

    private suspend fun throttleIfNeeded() {
        if (minRequestIntervalMs <= 0L) return
        val waitMs = synchronized(rateLock) {
            val now = System.currentTimeMillis()
            val nextAllowed = lastRequestAtMs + minRequestIntervalMs
            val delayNeeded = (nextAllowed - now).coerceAtLeast(0L)
            lastRequestAtMs = now + delayNeeded
            delayNeeded
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    internal fun parseItunesJson(
        rawJson: String,
        storefront: String,
        strategyTag: String,
    ): List<MatchCandidate> {
        val root = runCatching {
            json.parseToJsonElement(rawJson).jsonObject
        }.getOrElse { cause ->
            throw IOException("Apple Music 响应 JSON 格式无效: ${cause.message}", cause)
        }

        val results: JsonArray = root["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val wrapperType = obj.str("wrapperType")
            val artworkUrl = obj.str("artworkUrl100").ifBlank { obj.str("artworkUrl60") }
            if (artworkUrl.isBlank()) return@mapNotNull null

            val collectionId = obj.idString("collectionId")
            val trackId = obj.idString("trackId")
            val artistId = obj.idString("artistId")
            val albumName = obj.str("collectionName").ifBlank { obj.str("collectionCensoredName") }
            val trackName = if (wrapperType == "track") {
                obj.str("trackName").ifBlank { obj.str("trackCensoredName") }.takeIf(String::isNotBlank)
            } else {
                null
            }
            val artistName = obj.str("artistName")
            if (albumName.isBlank() || artistName.isBlank()) return@mapNotNull null

            val releaseDate = obj.str("releaseDate").substringBefore('T').takeIf(String::isNotBlank)
            val releaseYear = releaseDate?.take(4)?.toIntOrNull()

            MatchCandidate(
                appleAlbumId = collectionId.ifBlank { trackId },
                appleTrackId = trackId.takeIf(String::isNotBlank),
                appleArtistId = artistId.takeIf(String::isNotBlank),
                albumName = albumName,
                trackName = trackName,
                artistName = artistName,
                artists = TextNormalizer.splitArtists(artistName),
                releaseYear = releaseYear,
                releaseDate = releaseDate,
                durationMs = obj.longVal("trackTimeMillis"),
                trackCount = obj.intVal("trackCount"),
                genre = obj.str("primaryGenreName").takeIf(String::isNotBlank),
                explicitness = obj.str("collectionExplicitness").ifBlank { obj.str("trackExplicitness") }.takeIf(String::isNotBlank),
                storefront = storefront,
                rawArtworkUrl = artworkUrl,
                estimatedMaxDimension = 3000,
                queryStrategy = strategyTag,
                sourceApi = "Apple Music",
            )
        }
    }

    internal fun parseCatalogJson(
        rawJson: String,
        storefront: String,
        strategyTag: String,
    ): List<MatchCandidate> {
        val root = runCatching {
            json.parseToJsonElement(rawJson).jsonObject
        }.getOrElse { cause ->
            throw IOException("Apple Music Catalog JSON 解析失败: ${cause.message}", cause)
        }
        val resultsObj = root["results"] as? JsonObject ?: return emptyList()
        val out = mutableListOf<MatchCandidate>()

        val albumsData = (resultsObj["albums"] as? JsonObject)?.get("data") as? JsonArray
        albumsData?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            val id = obj.str("id")
            val attrs = obj["attributes"] as? JsonObject ?: return@forEach
            val artwork = attrs["artwork"] as? JsonObject ?: return@forEach
            val urlTemplate = artwork.str("url")
            val albumName = attrs.str("name")
            val artistName = attrs.str("artistName")
            if (urlTemplate.isBlank() || albumName.isBlank()) return@forEach
            val maxDim = maxOf(artwork.intVal("width") ?: 3000, artwork.intVal("height") ?: 3000)
            val releaseDate = attrs.str("releaseDate").takeIf(String::isNotBlank)
            out += MatchCandidate(
                appleAlbumId = id,
                appleTrackId = null,
                albumName = albumName,
                trackName = null,
                artistName = artistName,
                artists = TextNormalizer.splitArtists(artistName),
                releaseYear = releaseDate?.take(4)?.toIntOrNull(),
                releaseDate = releaseDate,
                durationMs = null,
                trackCount = attrs.intVal("trackCount"),
                genre = (attrs["genreNames"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.content },
                explicitness = attrs.str("contentRating").takeIf(String::isNotBlank),
                storefront = storefront,
                rawArtworkUrl = urlTemplate,
                estimatedMaxDimension = maxDim,
                queryStrategy = strategyTag,
                sourceApi = "Apple Music Catalog API",
            )
        }

        val songsData = (resultsObj["songs"] as? JsonObject)?.get("data") as? JsonArray
        songsData?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            val trackId = obj.str("id")
            val attrs = obj["attributes"] as? JsonObject ?: return@forEach
            val artwork = attrs["artwork"] as? JsonObject ?: return@forEach
            val urlTemplate = artwork.str("url")
            val albumName = attrs.str("albumName")
            val trackName = attrs.str("name")
            val artistName = attrs.str("artistName")
            if (urlTemplate.isBlank() || albumName.isBlank()) return@forEach
            val maxDim = maxOf(artwork.intVal("width") ?: 3000, artwork.intVal("height") ?: 3000)
            val releaseDate = attrs.str("releaseDate").takeIf(String::isNotBlank)
            out += MatchCandidate(
                appleAlbumId = attrs.str("playParams").ifBlank { trackId },
                appleTrackId = trackId,
                albumName = albumName,
                trackName = trackName,
                artistName = artistName,
                artists = TextNormalizer.splitArtists(artistName),
                releaseYear = releaseDate?.take(4)?.toIntOrNull(),
                releaseDate = releaseDate,
                durationMs = attrs.longVal("durationInMillis"),
                trackCount = null,
                genre = (attrs["genreNames"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.content },
                explicitness = attrs.str("contentRating").takeIf(String::isNotBlank),
                storefront = storefront,
                rawArtworkUrl = urlTemplate,
                estimatedMaxDimension = maxDim,
                queryStrategy = strategyTag,
                sourceApi = "Apple Music Catalog API",
            )
        }
        return out
    }

    private fun JsonObject.str(key: String): String {
        val el: JsonElement = this[key] ?: return ""
        return (el as? JsonPrimitive)?.content?.trim().orEmpty()
    }

    private fun JsonObject.idString(key: String): String {
        val el = this[key] as? JsonPrimitive ?: return ""
        return el.longOrNull?.toString() ?: el.content.trim()
    }

    private fun JsonObject.longVal(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.intVal(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
