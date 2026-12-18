package dev.pulse.player.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks ORDER BY addedAt DESC")
    fun observeAll(): Flow<List<Track>>

    @Query("SELECT * FROM tracks WHERE id = :id")
    fun observe(id: String): Flow<Track?>

    @Query("SELECT * FROM tracks WHERE id = :id")
    suspend fun get(id: String): Track?

    @Query("SELECT * FROM tracks")
    suspend fun all(): List<Track>

    @Query("SELECT uri FROM tracks")
    suspend fun allUris(): List<String>

    @Query("SELECT * FROM tracks WHERE uri = ''")
    suspend fun legacy(): List<Track>

    @Query("SELECT * FROM tracks WHERE lyricsState != ${LyricsState.FOUND}")
    suspend fun withoutLyrics(): List<Track>

    @Query("SELECT * FROM tracks WHERE lyricsState = ${LyricsState.NOT_FETCHED}")
    suspend fun lyricsNotFetched(): List<Track>

    @Upsert
    suspend fun upsert(track: Track)

    @Upsert
    suspend fun upsertAll(tracks: List<Track>)

    @Query("UPDATE tracks SET lyricsSynced = :synced, lyricsPlain = :plain, lyricsState = :state, lyricsAt = :at WHERE id = :id")
    suspend fun setLyrics(id: String, synced: String?, plain: String?, state: Int, at: Long = System.currentTimeMillis())

    @Query("UPDATE tracks SET liked = :liked, likedAt = :at WHERE id = :id")
    suspend fun setLiked(id: String, liked: Boolean, at: Long = System.currentTimeMillis())

    @Query("UPDATE tracks SET plays = plays + 1 WHERE id = :id")
    suspend fun countPlay(id: String)

    @Query("UPDATE tracks SET artworkPath = :path, artAt = :at WHERE id = :id")
    suspend fun setArt(id: String, path: String?, at: Long)

    @Query("SELECT * FROM tracks WHERE artworkPath IS NULL")
    suspend fun withoutArt(): List<Track>

    @Query("UPDATE tracks SET syncKey = :key WHERE id = :id")
    suspend fun setSyncKey(id: String, key: String)

    /** "Keep" for a song removed elsewhere: it counts as added again now, so the next sync sends it back. */
    @Query("UPDATE tracks SET addedAt = :at WHERE id IN (:ids)")
    suspend fun touchAdded(ids: List<String>, at: Long)

    @Query("UPDATE tracks SET contentHash = :hash, hashSize = :size WHERE id = :id")
    suspend fun setHash(id: String, hash: String, size: Long)

    /** A song downloaded from this page (e.g. https://open.spotify.com/track/<id>), if it's still here. */
    @Query("SELECT * FROM tracks WHERE sourceUrl = :url AND uri != '' LIMIT 1")
    suspend fun bySource(url: String): Track?

    @Query("SELECT * FROM tracks WHERE id = :id OR syncKey = :key LIMIT 1")
    suspend fun byKey(id: String, key: String): Track?

    /** A rescan may have picked up a file while sync was still saving it: keep only the sync's row. */
    @Query("DELETE FROM tracks WHERE uri = :uri AND id != :keep")
    suspend fun deleteOthersWithUri(uri: String, keep: String)

    @Query("UPDATE tracks SET liked = :liked, likedAt = :likedAt, plays = :plays, lyricsSynced = :synced, lyricsPlain = :plain, lyricsOffsetMs = :offset, lyricsAt = :lyricsAt, lyricsState = CASE WHEN :synced IS NOT NULL OR :plain IS NOT NULL THEN 1 ELSE lyricsState END WHERE id = :id")
    suspend fun applySynced(id: String, liked: Boolean, likedAt: Long, plays: Int, synced: String?, plain: String?, offset: Long, lyricsAt: Long)

    // ── playlists ──
    @Query("SELECT * FROM playlists WHERE deletedAt IS NULL ORDER BY createdAt")
    fun observePlaylists(): Flow<List<Playlist>>

    @Query("SELECT * FROM playlists WHERE id = :id")
    fun observePlaylist(id: String): Flow<Playlist?>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun playlist(id: String): Playlist?

    @Query("SELECT * FROM playlists")
    suspend fun allPlaylistsIncludingDeleted(): List<Playlist>

    @Upsert
    suspend fun upsertPlaylist(p: Playlist)

    @Delete
    suspend fun delete(track: Track)

    @Query("DELETE FROM tracks WHERE id IN (:ids)")
    suspend fun deleteIds(ids: List<String>)
}

@Database(entities = [Track::class, Playlist::class], version = 5, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun tracks(): TrackDao

    companion object {
        /** v1 -> v2: adds `uri` + `origin`. Rebuilds the table so the schema matches Room's exactly. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_1_2_SQL.forEach(db::execSQL)
            }
        }

        /** v2 -> v3: likes, play counts, sync stamps; playlists table. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_2_3_SQL.forEach(db::execSQL)
            }
        }

        /** v3 -> v4: cover-art change stamp. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_3_4_SQL.forEach(db::execSQL)
            }
        }

        /** v4 -> v5: cached content fingerprint. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_4_5_SQL.forEach(db::execSQL)
            }
        }

        fun build(ctx: Context) =
            Room.databaseBuilder(ctx, AppDatabase::class.java, "pulse.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()
    }
}

/** Plain SQL so it can be verified against a real SQLite in tests. */
val MIGRATION_1_2_SQL = listOf(
    "CREATE TABLE IF NOT EXISTS `tracks_new` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, " +
        "`durationMs` INTEGER NOT NULL, `filePath` TEXT NOT NULL, `artworkPath` TEXT, `sourceUrl` TEXT NOT NULL, " +
        "`addedAt` INTEGER NOT NULL, `lyricsSynced` TEXT, `lyricsPlain` TEXT, `lyricsState` INTEGER NOT NULL, " +
        "`uri` TEXT NOT NULL, `origin` INTEGER NOT NULL, PRIMARY KEY(`id`))",
    "INSERT INTO `tracks_new` (id, title, artist, durationMs, filePath, artworkPath, sourceUrl, addedAt, " +
        "lyricsSynced, lyricsPlain, lyricsState, uri, origin) SELECT id, title, artist, durationMs, filePath, " +
        "artworkPath, sourceUrl, addedAt, lyricsSynced, lyricsPlain, lyricsState, '', 0 FROM `tracks`",
    "DROP TABLE `tracks`",
    "ALTER TABLE `tracks_new` RENAME TO `tracks`",
    "CREATE INDEX IF NOT EXISTS `index_tracks_uri` ON `tracks` (`uri`)",
)

val MIGRATION_2_3_SQL = listOf(
    "CREATE TABLE IF NOT EXISTS `tracks_new` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, " +
        "`durationMs` INTEGER NOT NULL, `filePath` TEXT NOT NULL, `artworkPath` TEXT, `sourceUrl` TEXT NOT NULL, " +
        "`addedAt` INTEGER NOT NULL, `lyricsSynced` TEXT, `lyricsPlain` TEXT, `lyricsState` INTEGER NOT NULL, " +
        "`uri` TEXT NOT NULL, `origin` INTEGER NOT NULL, `liked` INTEGER NOT NULL, `likedAt` INTEGER NOT NULL, " +
        "`plays` INTEGER NOT NULL, `lyricsAt` INTEGER NOT NULL, `lyricsOffsetMs` INTEGER NOT NULL, `syncKey` TEXT, PRIMARY KEY(`id`))",
    "INSERT INTO `tracks_new` (id, title, artist, durationMs, filePath, artworkPath, sourceUrl, addedAt, lyricsSynced, " +
        "lyricsPlain, lyricsState, uri, origin, liked, likedAt, plays, lyricsAt, lyricsOffsetMs, syncKey) SELECT id, title, " +
        "artist, durationMs, filePath, artworkPath, sourceUrl, addedAt, lyricsSynced, lyricsPlain, lyricsState, uri, origin, " +
        "0, 0, 0, CASE WHEN lyricsState = 1 THEN 1 ELSE 0 END, 0, NULL FROM `tracks`",
    "DROP TABLE `tracks`",
    "ALTER TABLE `tracks_new` RENAME TO `tracks`",
    "CREATE INDEX IF NOT EXISTS `index_tracks_uri` ON `tracks` (`uri`)",
    "CREATE TABLE IF NOT EXISTS `playlists` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `trackIds` TEXT NOT NULL, " +
        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`id`))",
)

val MIGRATION_3_4_SQL = listOf(
    "ALTER TABLE `tracks` ADD COLUMN `artAt` INTEGER NOT NULL DEFAULT 0",
)

val MIGRATION_4_5_SQL = listOf(
    "ALTER TABLE `tracks` ADD COLUMN `contentHash` TEXT",
    "ALTER TABLE `tracks` ADD COLUMN `hashSize` INTEGER NOT NULL DEFAULT 0",
)
