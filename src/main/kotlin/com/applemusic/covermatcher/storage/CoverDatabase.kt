package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverAsset
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchConfidence
import com.applemusic.covermatcher.domain.ScoredCandidate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * 独立封面索引与映射 SQLite 数据库。
 *
 * 支持：
 * 1. WAL 模式与事务原子提交；
 * 2. 数据库文件异常损坏检测与自动备份重建恢复；
 * 3. 图片 SHA-256 资产去重表 (cover_assets)；
 * 4. 两级封面映射表 (album_cover_mappings + track_cover_mappings)；
 * 5. 本地曲目状态与待确认候选持久化表 (track_status)；
 * 6. 最近匹配记录流水表 (match_history)。
 */
class CoverDatabase(
    val dbPath: Path,
    private val logger: PluginLogger? = null,
) : AutoCloseable {

    data class AlbumMappingRow(
        val albumKey: String,
        val albumName: String,
        val albumArtist: String,
        val asset: CoverAsset,
        val matchScore: Double,
        val isManual: Boolean,
        val updatedAtEpochMs: Long,
    )

    data class TrackMappingRow(
        val fingerprintKey: String,
        val spwTrackId: String,
        val normalizedPath: String,
        val title: String,
        val artist: String,
        val album: String,
        val albumKey: String?,
        val asset: CoverAsset,
        val matchScore: Double,
        val isManual: Boolean,
        val updatedAtEpochMs: Long,
    )

    data class TrackStatusRow(
        val fingerprintKey: String,
        val spwTrackId: String,
        val normalizedPath: String,
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String,
        val albumKey: String?,
        val durationMs: Long,
        val status: MatchConfidence,
        val bestScore: Double,
        val pendingCandidate: ScoredCandidate?,
        val updatedAtEpochMs: Long,
    )

    data class MatchHistoryRecord(
        val id: Long,
        val trackTitle: String,
        val artistName: String,
        val albumName: String,
        val scope: CoverScope,
        val appleAlbumId: String,
        val coverRelativePath: String,
        val thumbnailRelativePath: String?,
        val score: Double,
        val isManual: Boolean,
        val createdAtEpochMs: Long,
    )

    data class ExcludedTrackRow(
        val fingerprintKey: String,
        val spwTrackId: String,
        val normalizedPath: String,
        val albumKey: String?,
        val title: String,
        val artist: String,
        val album: String,
        val excludedAtEpochMs: Long,
    )

    private val dbLock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var connection: Connection? = null

    init {
        Class.forName("org.sqlite.JDBC")
        openOrRecoverDatabase()
    }

    private fun openOrRecoverDatabase() {
        synchronized(dbLock) {
            Files.createDirectories(dbPath.parent)
            try {
                val conn = connectAndConfigure()
                try {
                    checkIntegrity(conn)
                    initSchema(conn)
                    connection = conn
                } catch (inner: Throwable) {
                    runCatching { conn.close() }
                    throw inner
                }
            } catch (corruptError: Throwable) {
                logger?.error("CoverDatabase", "检测到封面索引数据库异常，正在自动备份并重建安全库: $dbPath", corruptError)
                runCatching { connection?.close() }
                connection = null
                if (Files.exists(dbPath)) {
                    val backup = dbPath.resolveSibling("cover-index.db.corrupt.${System.currentTimeMillis()}")
                    Files.move(dbPath, backup, StandardCopyOption.REPLACE_EXISTING)
                    runCatching { Files.deleteIfExists(dbPath.resolveSibling("${dbPath.fileName}-wal")) }
                    runCatching { Files.deleteIfExists(dbPath.resolveSibling("${dbPath.fileName}-shm")) }
                }
                val freshConn = connectAndConfigure()
                initSchema(freshConn)
                connection = freshConn
            }
        }
    }

    private fun connectAndConfigure(): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}")
        try {
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = WAL;")
                stmt.execute("PRAGMA synchronous = NORMAL;")
                stmt.execute("PRAGMA foreign_keys = ON;")
                stmt.execute("PRAGMA busy_timeout = 5000;")
            }
            return conn
        } catch (error: Throwable) {
            runCatching { conn.close() }
            throw error
        }
    }

    private fun checkIntegrity(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA quick_check;").use { rs ->
                val status = if (rs.next()) rs.getString(1) else "error"
                check(status.equals("ok", ignoreCase = true)) { "SQLite quick_check failed: $status" }
            }
        }
    }

    private fun initSchema(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS cover_assets (
                    asset_id TEXT PRIMARY KEY,
                    sha256 TEXT NOT NULL UNIQUE,
                    relative_path TEXT NOT NULL,
                    thumbnail_path TEXT,
                    mime_type TEXT NOT NULL,
                    width INTEGER NOT NULL,
                    height INTEGER NOT NULL,
                    byte_size INTEGER NOT NULL,
                    source_url TEXT NOT NULL,
                    apple_album_id TEXT,
                    apple_track_id TEXT,
                    album_name TEXT NOT NULL,
                    artist_name TEXT NOT NULL,
                    release_year INTEGER,
                    created_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS album_cover_mappings (
                    album_key TEXT PRIMARY KEY,
                    album_name TEXT NOT NULL,
                    album_artist TEXT NOT NULL,
                    asset_id TEXT NOT NULL,
                    match_score REAL NOT NULL,
                    is_manual INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    FOREIGN KEY(asset_id) REFERENCES cover_assets(asset_id)
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS track_cover_mappings (
                    fingerprint_key TEXT PRIMARY KEY,
                    spw_track_id TEXT NOT NULL,
                    normalized_path TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL,
                    album_key TEXT,
                    asset_id TEXT NOT NULL,
                    match_score REAL NOT NULL,
                    is_manual INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    FOREIGN KEY(asset_id) REFERENCES cover_assets(asset_id)
                );
                """.trimIndent(),
            )
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_track_map_spw_id ON track_cover_mappings(spw_track_id);")
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_track_map_path ON track_cover_mappings(normalized_path);")

            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS track_status (
                    fingerprint_key TEXT PRIMARY KEY,
                    spw_track_id TEXT NOT NULL,
                    normalized_path TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL,
                    album_artist TEXT NOT NULL,
                    album_key TEXT,
                    duration_ms INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    best_score REAL NOT NULL,
                    pending_candidate_json TEXT,
                    updated_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_track_status_path ON track_status(normalized_path);")
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_track_status_album ON track_status(album_key);")

            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS match_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    track_title TEXT NOT NULL,
                    artist_name TEXT NOT NULL,
                    album_name TEXT NOT NULL,
                    scope TEXT NOT NULL,
                    apple_album_id TEXT NOT NULL,
                    cover_rel_path TEXT NOT NULL,
                    thumb_rel_path TEXT,
                    score REAL NOT NULL,
                    is_manual INTEGER NOT NULL,
                    created_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS user_excluded_tracks (
                    fingerprint_key TEXT PRIMARY KEY,
                    spw_track_id TEXT NOT NULL,
                    normalized_path TEXT NOT NULL,
                    album_key TEXT,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL,
                    excluded_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_excluded_spw_id ON user_excluded_tracks(spw_track_id);")
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_excluded_path ON user_excluded_tracks(normalized_path);")
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_excluded_album ON user_excluded_tracks(album_key);")
        }
    }

    fun <T> inTransaction(block: (Connection) -> T): T = synchronized(dbLock) {
        val conn = activeConnection()
        val previousAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            val result = block(conn)
            conn.commit()
            result
        } catch (error: Throwable) {
            runCatching { conn.rollback() }
            throw error
        } finally {
            runCatching { conn.autoCommit = previousAutoCommit }
        }
    }

    fun findAssetBySha256(sha256: String): CoverAsset? = synchronized(dbLock) {
        activeConnection().prepareStatement("SELECT * FROM cover_assets WHERE sha256 = ? LIMIT 1").use { ps ->
            ps.setString(1, sha256)
            ps.executeQuery().use { rs ->
                if (rs.next()) readCoverAsset(rs) else null
            }
        }
    }

    fun upsertAsset(conn: Connection, asset: CoverAsset): CoverAsset {
        conn.prepareStatement(
            """
            INSERT INTO cover_assets (
                asset_id, sha256, relative_path, thumbnail_path, mime_type, width, height, byte_size,
                source_url, apple_album_id, apple_track_id, album_name, artist_name, release_year, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(sha256) DO UPDATE SET
                relative_path = excluded.relative_path,
                thumbnail_path = excluded.thumbnail_path,
                source_url = excluded.source_url,
                apple_album_id = COALESCE(excluded.apple_album_id, cover_assets.apple_album_id),
                album_name = excluded.album_name,
                artist_name = excluded.artist_name
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, asset.assetId)
            ps.setString(2, asset.sha256)
            ps.setString(3, asset.relativePath)
            ps.setString(4, asset.thumbnailRelativePath)
            ps.setString(5, asset.mimeType)
            ps.setInt(6, asset.width)
            ps.setInt(7, asset.height)
            ps.setLong(8, asset.byteSize)
            ps.setString(9, asset.sourceUrl)
            ps.setString(10, asset.appleAlbumId)
            ps.setString(11, asset.appleTrackId)
            ps.setString(12, asset.albumName)
            ps.setString(13, asset.artistName)
            if (asset.releaseYear != null) ps.setInt(14, asset.releaseYear) else ps.setNull(14, java.sql.Types.INTEGER)
            ps.setLong(15, asset.createdAtEpochMs)
            ps.executeUpdate()
        }
        return conn.prepareStatement("SELECT * FROM cover_assets WHERE sha256 = ? LIMIT 1").use { ps ->
            ps.setString(1, asset.sha256)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "读取已保存的封面资产失败" }
                readCoverAsset(rs)
            }
        }
    }

    fun upsertAlbumMapping(
        conn: Connection,
        albumKey: String,
        albumName: String,
        albumArtist: String,
        assetId: String,
        matchScore: Double,
        isManual: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        conn.prepareStatement(
            """
            INSERT INTO album_cover_mappings (album_key, album_name, album_artist, asset_id, match_score, is_manual, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(album_key) DO UPDATE SET
                album_name = excluded.album_name,
                album_artist = excluded.album_artist,
                asset_id = excluded.asset_id,
                match_score = excluded.match_score,
                is_manual = excluded.is_manual,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, albumKey)
            ps.setString(2, albumName)
            ps.setString(3, albumArtist)
            ps.setString(4, assetId)
            ps.setDouble(5, matchScore)
            ps.setInt(6, if (isManual) 1 else 0)
            ps.setLong(7, nowMs)
            ps.executeUpdate()
        }
    }

    fun upsertTrackMapping(
        conn: Connection,
        track: LocalTrack,
        assetId: String,
        matchScore: Double,
        isManual: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val identity = track.identity
        conn.prepareStatement(
            """
            INSERT INTO track_cover_mappings (
                fingerprint_key, spw_track_id, normalized_path, title, artist, album, album_key,
                asset_id, match_score, is_manual, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(fingerprint_key) DO UPDATE SET
                spw_track_id = excluded.spw_track_id,
                normalized_path = excluded.normalized_path,
                title = excluded.title,
                artist = excluded.artist,
                album = excluded.album,
                album_key = excluded.album_key,
                asset_id = excluded.asset_id,
                match_score = excluded.match_score,
                is_manual = excluded.is_manual,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, identity.fingerprintKey)
            ps.setString(2, identity.spwTrackId)
            ps.setString(3, identity.normalizedPath)
            ps.setString(4, track.title)
            ps.setString(5, track.artist)
            ps.setString(6, track.album)
            ps.setString(7, identity.albumKey)
            ps.setString(8, assetId)
            ps.setDouble(9, matchScore)
            ps.setInt(10, if (isManual) 1 else 0)
            ps.setLong(11, nowMs)
            ps.executeUpdate()
        }
    }

    fun upsertTrackStatus(
        conn: Connection,
        track: LocalTrack,
        status: MatchConfidence,
        bestScore: Double,
        pendingCandidate: ScoredCandidate?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val id = track.identity
        val candidateJson = pendingCandidate?.let { json.encodeToString(it) }
        conn.prepareStatement(
            """
            INSERT INTO track_status (
                fingerprint_key, spw_track_id, normalized_path, title, artist, album, album_artist,
                album_key, duration_ms, status, best_score, pending_candidate_json, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(fingerprint_key) DO UPDATE SET
                spw_track_id = excluded.spw_track_id,
                normalized_path = excluded.normalized_path,
                title = excluded.title,
                artist = excluded.artist,
                album = excluded.album,
                album_artist = excluded.album_artist,
                album_key = excluded.album_key,
                duration_ms = excluded.duration_ms,
                status = excluded.status,
                best_score = excluded.best_score,
                pending_candidate_json = excluded.pending_candidate_json,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id.fingerprintKey)
            ps.setString(2, id.spwTrackId)
            ps.setString(3, id.normalizedPath)
            ps.setString(4, track.title)
            ps.setString(5, track.artist)
            ps.setString(6, track.album)
            ps.setString(7, track.albumArtist)
            ps.setString(8, id.albumKey)
            ps.setLong(9, track.durationMs)
            ps.setString(10, status.name)
            ps.setDouble(11, bestScore)
            ps.setString(12, candidateJson)
            ps.setLong(13, nowMs)
            ps.executeUpdate()
        }
    }

    fun updateTrackLocationIfMoved(conn: Connection, track: LocalTrack, nowMs: Long = System.currentTimeMillis()) {
        val id = track.identity
        conn.prepareStatement(
            """
            UPDATE track_cover_mappings
            SET spw_track_id = ?, normalized_path = ?, updated_at = ?
            WHERE fingerprint_key = ? AND (spw_track_id != ? OR normalized_path != ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id.spwTrackId)
            ps.setString(2, id.normalizedPath)
            ps.setLong(3, nowMs)
            ps.setString(4, id.fingerprintKey)
            ps.setString(5, id.spwTrackId)
            ps.setString(6, id.normalizedPath)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            """
            INSERT INTO track_status (
                fingerprint_key, spw_track_id, normalized_path, title, artist, album, album_artist,
                album_key, duration_ms, status, best_score, pending_candidate_json, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'UNMATCHED', 0.0, NULL, ?)
            ON CONFLICT(fingerprint_key) DO UPDATE SET
                spw_track_id = excluded.spw_track_id,
                normalized_path = excluded.normalized_path
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id.fingerprintKey)
            ps.setString(2, id.spwTrackId)
            ps.setString(3, id.normalizedPath)
            ps.setString(4, track.title)
            ps.setString(5, track.artist)
            ps.setString(6, track.album)
            ps.setString(7, track.albumArtist)
            ps.setString(8, id.albumKey)
            ps.setLong(9, track.durationMs)
            ps.setLong(10, nowMs)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            """
            UPDATE user_excluded_tracks
            SET spw_track_id = ?, normalized_path = ?, album_key = COALESCE(?, album_key)
            WHERE fingerprint_key = ? AND (spw_track_id != ? OR normalized_path != ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id.spwTrackId)
            ps.setString(2, id.normalizedPath)
            ps.setString(3, id.albumKey)
            ps.setString(4, id.fingerprintKey)
            ps.setString(5, id.spwTrackId)
            ps.setString(6, id.normalizedPath)
            ps.executeUpdate()
        }
    }

    fun appendHistory(
        conn: Connection,
        trackTitle: String,
        artistName: String,
        albumName: String,
        scope: CoverScope,
        appleAlbumId: String,
        coverRelPath: String,
        thumbRelPath: String?,
        score: Double,
        isManual: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        conn.prepareStatement(
            """
            INSERT INTO match_history (
                track_title, artist_name, album_name, scope, apple_album_id,
                cover_rel_path, thumb_rel_path, score, is_manual, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, trackTitle)
            ps.setString(2, artistName)
            ps.setString(3, albumName)
            ps.setString(4, scope.name)
            ps.setString(5, appleAlbumId)
            ps.setString(6, coverRelPath)
            ps.setString(7, thumbRelPath)
            ps.setDouble(8, score)
            ps.setInt(9, if (isManual) 1 else 0)
            ps.setLong(10, nowMs)
            ps.executeUpdate()
        }
    }

    fun deleteTrackMapping(conn: Connection, fingerprintKey: String): Boolean =
        conn.prepareStatement("DELETE FROM track_cover_mappings WHERE fingerprint_key = ?").use { ps ->
            ps.setString(1, fingerprintKey)
            ps.executeUpdate() > 0
        }

    fun deleteAlbumMapping(conn: Connection, albumKey: String): Boolean =
        conn.prepareStatement("DELETE FROM album_cover_mappings WHERE album_key = ?").use { ps ->
            ps.setString(1, albumKey)
            ps.executeUpdate() > 0
        }

    fun upsertExcludedTrack(conn: Connection, row: ExcludedTrackRow) {
        conn.prepareStatement(
            """
            INSERT INTO user_excluded_tracks (
                fingerprint_key, spw_track_id, normalized_path, album_key, title, artist, album, excluded_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(fingerprint_key) DO UPDATE SET
                spw_track_id = CASE WHEN excluded.spw_track_id != '' THEN excluded.spw_track_id ELSE user_excluded_tracks.spw_track_id END,
                normalized_path = CASE WHEN excluded.normalized_path != '' THEN excluded.normalized_path ELSE user_excluded_tracks.normalized_path END,
                album_key = COALESCE(excluded.album_key, user_excluded_tracks.album_key),
                title = CASE WHEN excluded.title != '' THEN excluded.title ELSE user_excluded_tracks.title END,
                artist = CASE WHEN excluded.artist != '' THEN excluded.artist ELSE user_excluded_tracks.artist END,
                album = CASE WHEN excluded.album != '' THEN excluded.album ELSE user_excluded_tracks.album END,
                excluded_at = excluded.excluded_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, row.fingerprintKey)
            ps.setString(2, row.spwTrackId)
            ps.setString(3, row.normalizedPath)
            ps.setString(4, row.albumKey)
            ps.setString(5, row.title)
            ps.setString(6, row.artist)
            ps.setString(7, row.album)
            ps.setLong(8, row.excludedAtEpochMs)
            ps.executeUpdate()
        }
    }

    fun deleteExcludedTrack(conn: Connection, fingerprintKey: String): Boolean =
        conn.prepareStatement("DELETE FROM user_excluded_tracks WHERE fingerprint_key = ?").use { ps ->
            ps.setString(1, fingerprintKey)
            ps.executeUpdate() > 0
        }

    fun clearPendingCandidateByFingerprint(conn: Connection, fingerprintKey: String, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement(
            """
            UPDATE track_status
            SET status = 'UNMATCHED', best_score = 0.0, pending_candidate_json = NULL, updated_at = ?
            WHERE fingerprint_key = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, nowMs)
            ps.setString(2, fingerprintKey)
            ps.executeUpdate()
        }
    }

    fun clearPendingCandidatesByAlbumKey(conn: Connection, albumKey: String, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement(
            """
            UPDATE track_status
            SET status = 'UNMATCHED', best_score = 0.0, pending_candidate_json = NULL, updated_at = ?
            WHERE album_key = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, nowMs)
            ps.setString(2, albumKey)
            ps.executeUpdate()
        }
    }

    fun findExcludedCandidatesByFingerprint(conn: Connection, fingerprintKey: String, nowMs: Long): ExcludedTrackRow? {
        conn.prepareStatement(
            """
            SELECT fingerprint_key, spw_track_id, normalized_path, album_key, title, artist, album
            FROM track_cover_mappings WHERE fingerprint_key = ? LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, fingerprintKey)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    return ExcludedTrackRow(
                        fingerprintKey = rs.getString("fingerprint_key"),
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        albumKey = rs.getString("album_key"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        excludedAtEpochMs = nowMs,
                    )
                }
            }
        }
        conn.prepareStatement(
            """
            SELECT fingerprint_key, spw_track_id, normalized_path, album_key, title, artist, album
            FROM track_status WHERE fingerprint_key = ? LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, fingerprintKey)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    return ExcludedTrackRow(
                        fingerprintKey = rs.getString("fingerprint_key"),
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        albumKey = rs.getString("album_key"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        excludedAtEpochMs = nowMs,
                    )
                }
            }
        }
        return null
    }

    fun findExcludedCandidatesByAlbumKey(conn: Connection, albumKey: String, nowMs: Long): List<ExcludedTrackRow> {
        val byFp = LinkedHashMap<String, ExcludedTrackRow>()
        conn.prepareStatement(
            """
            SELECT fingerprint_key, spw_track_id, normalized_path, album_key, title, artist, album
            FROM track_status WHERE album_key = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, albumKey)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val fp = rs.getString("fingerprint_key")
                    byFp[fp] = ExcludedTrackRow(
                        fingerprintKey = fp,
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        albumKey = rs.getString("album_key"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        excludedAtEpochMs = nowMs,
                    )
                }
            }
        }
        return byFp.values.toList()
    }

    fun loadAllExcludedTracks(): List<ExcludedTrackRow> = synchronized(dbLock) {
        val rows = mutableListOf<ExcludedTrackRow>()
        activeConnection().prepareStatement("SELECT * FROM user_excluded_tracks ORDER BY excluded_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += ExcludedTrackRow(
                        fingerprintKey = rs.getString("fingerprint_key"),
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        albumKey = rs.getString("album_key"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        excludedAtEpochMs = rs.getLong("excluded_at"),
                    )
                }
            }
        }
        rows
    }

    /**
     * 找出并删除没有任何专辑或单曲映射引用的孤立 cover_assets 行，返回可物理清理的资产列表。
     */
    fun pruneUnreferencedAssets(conn: Connection): List<CoverAsset> {
        val orphans = mutableListOf<CoverAsset>()
        conn.prepareStatement(
            """
            SELECT * FROM cover_assets a
            WHERE NOT EXISTS (SELECT 1 FROM album_cover_mappings m WHERE m.asset_id = a.asset_id)
              AND NOT EXISTS (SELECT 1 FROM track_cover_mappings t WHERE t.asset_id = a.asset_id)
            """.trimIndent(),
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) orphans += readCoverAsset(rs)
            }
        }
        if (orphans.isNotEmpty()) {
            conn.prepareStatement("DELETE FROM cover_assets WHERE asset_id = ?").use { del ->
                for (asset in orphans) {
                    del.setString(1, asset.assetId)
                    del.addBatch()
                }
                del.executeBatch()
            }
        }
        return orphans
    }

    fun loadAllAlbumMappings(): List<AlbumMappingRow> = synchronized(dbLock) {
        val rows = mutableListOf<AlbumMappingRow>()
        activeConnection().prepareStatement(
            """
            SELECT m.album_key, m.album_name, m.album_artist, m.match_score, m.is_manual, m.updated_at, a.*
            FROM album_cover_mappings m
            JOIN cover_assets a ON m.asset_id = a.asset_id
            ORDER BY m.updated_at DESC
            """.trimIndent(),
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += AlbumMappingRow(
                        albumKey = rs.getString("album_key"),
                        albumName = rs.getString("album_name"),
                        albumArtist = rs.getString("album_artist"),
                        asset = readCoverAsset(rs),
                        matchScore = rs.getDouble("match_score"),
                        isManual = rs.getInt("is_manual") != 0,
                        updatedAtEpochMs = rs.getLong("updated_at"),
                    )
                }
            }
        }
        rows
    }

    fun loadAllTrackMappings(): List<TrackMappingRow> = synchronized(dbLock) {
        val rows = mutableListOf<TrackMappingRow>()
        activeConnection().prepareStatement(
            """
            SELECT t.fingerprint_key, t.spw_track_id, t.normalized_path, t.title, t.artist, t.album, t.album_key,
                   t.match_score, t.is_manual, t.updated_at, a.*
            FROM track_cover_mappings t
            JOIN cover_assets a ON t.asset_id = a.asset_id
            ORDER BY t.updated_at DESC
            """.trimIndent(),
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += TrackMappingRow(
                        fingerprintKey = rs.getString("fingerprint_key"),
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        albumKey = rs.getString("album_key"),
                        asset = readCoverAsset(rs),
                        matchScore = rs.getDouble("match_score"),
                        isManual = rs.getInt("is_manual") != 0,
                        updatedAtEpochMs = rs.getLong("updated_at"),
                    )
                }
            }
        }
        rows
    }

    fun loadAllTrackStatuses(): List<TrackStatusRow> = synchronized(dbLock) {
        val rows = mutableListOf<TrackStatusRow>()
        activeConnection().prepareStatement("SELECT * FROM track_status ORDER BY updated_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val pendingJson = rs.getString("pending_candidate_json")
                    val pending = pendingJson?.takeIf(String::isNotBlank)?.let {
                        runCatching { json.decodeFromString<ScoredCandidate>(it) }.getOrNull()
                    }
                    val statusEnum = runCatching {
                        MatchConfidence.valueOf(rs.getString("status"))
                    }.getOrDefault(MatchConfidence.UNMATCHED)
                    rows += TrackStatusRow(
                        fingerprintKey = rs.getString("fingerprint_key"),
                        spwTrackId = rs.getString("spw_track_id"),
                        normalizedPath = rs.getString("normalized_path"),
                        title = rs.getString("title"),
                        artist = rs.getString("artist"),
                        album = rs.getString("album"),
                        albumArtist = rs.getString("album_artist"),
                        albumKey = rs.getString("album_key"),
                        durationMs = rs.getLong("duration_ms"),
                        status = statusEnum,
                        bestScore = rs.getDouble("best_score"),
                        pendingCandidate = pending,
                        updatedAtEpochMs = rs.getLong("updated_at"),
                    )
                }
            }
        }
        rows
    }

    fun loadAllAssets(): List<CoverAsset> = synchronized(dbLock) {
        val list = mutableListOf<CoverAsset>()
        activeConnection().prepareStatement("SELECT * FROM cover_assets ORDER BY created_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) list += readCoverAsset(rs)
            }
        }
        list
    }

    fun loadRecentHistory(limit: Int = 50): List<MatchHistoryRecord> = synchronized(dbLock) {
        val list = mutableListOf<MatchHistoryRecord>()
        activeConnection().prepareStatement(
            "SELECT * FROM match_history ORDER BY created_at DESC LIMIT ?",
        ).use { ps ->
            ps.setInt(1, limit.coerceIn(1, 500))
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    list += MatchHistoryRecord(
                        id = rs.getLong("id"),
                        trackTitle = rs.getString("track_title"),
                        artistName = rs.getString("artist_name"),
                        albumName = rs.getString("album_name"),
                        scope = runCatching { CoverScope.valueOf(rs.getString("scope")) }
                            .getOrDefault(CoverScope.ALBUM_DEFAULT),
                        appleAlbumId = rs.getString("apple_album_id"),
                        coverRelativePath = rs.getString("cover_rel_path"),
                        thumbnailRelativePath = rs.getString("thumb_rel_path"),
                        score = rs.getDouble("score"),
                        isManual = rs.getInt("is_manual") != 0,
                        createdAtEpochMs = rs.getLong("created_at"),
                    )
                }
            }
        }
        list
    }

    fun clearHistory() = synchronized(dbLock) {
        activeConnection().createStatement().use { it.executeUpdate("DELETE FROM match_history") }
    }

    private fun readCoverAsset(rs: ResultSet): CoverAsset {
        val yearRaw = rs.getInt("release_year")
        val releaseYear = if (rs.wasNull()) null else yearRaw
        return CoverAsset(
            assetId = rs.getString("asset_id"),
            sha256 = rs.getString("sha256"),
            relativePath = rs.getString("relative_path"),
            thumbnailRelativePath = rs.getString("thumbnail_path"),
            mimeType = rs.getString("mime_type"),
            width = rs.getInt("width"),
            height = rs.getInt("height"),
            byteSize = rs.getLong("byte_size"),
            sourceUrl = rs.getString("source_url"),
            appleAlbumId = rs.getString("apple_album_id"),
            appleTrackId = rs.getString("apple_track_id"),
            albumName = rs.getString("album_name"),
            artistName = rs.getString("artist_name"),
            releaseYear = releaseYear,
            createdAtEpochMs = rs.getLong("created_at"),
        )
    }

    private fun activeConnection(): Connection {
        val current = connection
        if (current != null && !current.isClosed) return current
        openOrRecoverDatabase()
        return checkNotNull(connection) { "SQLite 数据库连接不可用" }
    }

    override fun close() = synchronized(dbLock) {
        runCatching { connection?.close() }
        connection = null
    }
}
