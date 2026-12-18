package dev.pulse.player.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object LyricsState {
    const val NOT_FETCHED = 0
    const val FOUND = 1
    const val NOT_FOUND = 2
}

object Origin {
    /** Downloaded by Pulse; the file in Music/Pulse belongs to the app and is deleted with the track. */
    const val DOWNLOADED = 0
    /** Imported or found by a rescan; the user's own file, never deleted by Pulse. */
    const val IMPORTED = 1
    /** Received from Pulse on your computer; lives in Music/Pulse like a download. */
    const val SYNCED = 2
}

@Entity(tableName = "tracks", indices = [Index("uri")])
data class Track(
    @PrimaryKey val id: String,          // "Youtube_<id>", "Soundcloud_<id>", "Local_<hash>"
    val title: String,
    val artist: String,
    val durationMs: Long,
    val filePath: String = "",           // legacy (v1) private-storage path; empty for new tracks
    val artworkPath: String?,            // private cover-art cache
    val sourceUrl: String = "",
    val addedAt: Long = System.currentTimeMillis(),
    val lyricsSynced: String? = null,    // raw LRC text, stored offline
    val lyricsPlain: String? = null,
    val lyricsState: Int = LyricsState.NOT_FETCHED,
    val uri: String = "",                // what the player opens: content:// (MediaStore/SAF) or file://
    val origin: Int = Origin.DOWNLOADED,
    // v3: liked songs, play counts and the change stamps Wi-Fi sync uses to keep the newest edit
    val liked: Boolean = false,
    val likedAt: Long = 0,
    val plays: Int = 0,
    val lyricsAt: Long = 0,
    val lyricsOffsetMs: Long = 0,
    val syncKey: String? = null,        // identity shared with the desktop app (see SyncRules)
    // v4: when the cover was last changed by you (found online or picked); sync keeps the newest cover
    @ColumnInfo(defaultValue = "0") val artAt: Long = 0,
    // v5: fingerprint of the file's content (cached; recomputed when the size changes) so the same file
    // matches on every device whatever its key
    val contentHash: String? = null,
    @ColumnInfo(defaultValue = "0") val hashSize: Long = 0,
)

/** A playlist. trackIds is newline-separated; a deleted playlist stays as a tombstone (deletedAt) so sync can pass the deletion on. */
@Entity(tableName = "playlists")
data class Playlist(
    @PrimaryKey val id: String,
    val name: String,
    val trackIds: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null,
) {
    val ids: List<String> get() = trackIds.split('\n').filter { it.isNotBlank() }
    fun withIds(list: List<String>, now: Long = System.currentTimeMillis()) = copy(trackIds = list.distinct().joinToString("\n"), updatedAt = now)

    companion object {
        fun new(name: String, ids: List<String> = emptyList()) = Playlist(
            id = "pl_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + (1000..9999).random(),
            name = name, trackIds = ids.distinct().joinToString("\n"),
        )
    }
}
