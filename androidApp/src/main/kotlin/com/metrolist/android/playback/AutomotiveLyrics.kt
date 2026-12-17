package com.metrolist.android.playback

import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.metrolist.android.R
import com.metrolist.shared.api.isLiveLyricsVideo
import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.db.entities.LyricsEntity
import com.metrolist.shared.model.LyricsEntry
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.repository.LyricsRepository
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.displayName
import com.metrolist.shared.settings.displayTitle
import com.metrolist.shared.ui.components.lyrics.distinctRomanizedText
import com.metrolist.shared.ui.components.lyrics.originalMainText
import com.metrolist.shared.ui.components.lyrics.timedOriginalWords
import com.metrolist.shared.ui.components.lyrics.timedRomanizedWords
import com.metrolist.shared.ui.components.lyrics.words.isSameLyricsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AutomotiveLyricsSnapshot(
    val songId: String,
    val lineIndex: Int,
    val childCount: Int,
)

internal data class AutomotiveLyricsPoll(
    val snapshot: AutomotiveLyricsSnapshot?,
    val nextLineChangeMs: Long?,
)

internal class AutomotiveLyrics(
    private val context: Context,
    private val repository: LyricsRepository,
    private val currentSong: () -> SongItem?,
    private val currentPositionMs: () -> Long,
) {
    private data class Lyrics(
        val songId: String,
        val lines: List<LyricsEntry>,
        // The song's own offset only; the global setting is applied per read so changing it applies at once.
        val songOffsetMs: Int,
        val synced: Boolean,
    )

    private data class CachedLyrics(
        val lyrics: Lyrics,
        val loadedAtMs: Long,
    ) {
        fun isUsable(nowMs: Long): Boolean = lyrics.lines.isNotEmpty() || nowMs - loadedAtMs < EMPTY_LYRICS_RETRY_MS
    }

    private val lock = Mutex()
    private var cached: CachedLyrics? = null

    // Only the visible range is built: unsynchronized lyrics can hold hundreds of lines and the host asks page by page.
    suspend fun page(
        page: Int,
        pageSize: Int,
    ): List<MediaItem> {
        val song =
            currentSong()
                ?: return listOf(message(AutomotiveMediaIds.LYRICS_NO_SONG, context.getString(R.string.not_playing)))
        val lyrics = lyricsFor(song)
        if (lyrics.lines.isEmpty()) {
            return listOf(
                header(song),
                message(AutomotiveMediaIds.LYRICS_NOT_FOUND, context.getString(R.string.lyrics_not_found)),
            )
        }
        val current = currentLineIndex(lyrics)
        val visible = visibleRange(lyrics, current)
        if (page < 0 || pageSize <= 0) return emptyList()
        // Long math: restoring a child asks for the whole parent with an Int.MAX_VALUE page size.
        val totalRows = visible.count().toLong() + 1
        val pageStart = page.toLong() * pageSize.toLong()
        if (pageStart >= totalRows) return emptyList()
        val start = pageStart.toInt()
        val end = minOf(totalRows, pageStart + pageSize.toLong()).toInt() - 1
        val header = if (start == 0) listOf(header(song)) else emptyList()
        val firstLine = (start - 1).coerceAtLeast(0)
        val lastLine = end - 1
        if (lastLine < firstLine) return header
        val rows = visible.first + firstLine..visible.first + lastLine
        return header + rows.map { line(lyrics.lines[it], it, it == current) }
    }

    suspend fun poll(): AutomotiveLyricsPoll {
        val song = currentSong() ?: return AutomotiveLyricsPoll(snapshot = null, nextLineChangeMs = null)
        val lyrics = lyricsFor(song)
        if (lyrics.lines.isEmpty() || !lyrics.synced) {
            val childCount = if (lyrics.lines.isEmpty()) 2 else lyrics.lines.size + 1
            return AutomotiveLyricsPoll(AutomotiveLyricsSnapshot(song.id, -1, childCount), nextLineChangeMs = null)
        }
        val position = lyricsPosition(lyrics)
        val current = currentLineIndex(lyrics, position)
        val childCount = visibleRange(lyrics, current).count() + 1
        val nextChange = LyricsUtils.nextLineChangePosition(lyrics.lines, position)?.minus(position)
        return AutomotiveLyricsPoll(AutomotiveLyricsSnapshot(song.id, current ?: -1, childCount), nextChange)
    }

    private fun currentLineIndex(
        lyrics: Lyrics,
        position: Long = lyricsPosition(lyrics),
    ): Int? =
        if (lyrics.synced) {
            // -1 before the first line: no line is current during the intro.
            LyricsUtils.findCurrentLineIndex(lyrics.lines, position)
        } else {
            null
        }

    private fun visibleRange(
        lyrics: Lyrics,
        current: Int?,
    ): IntRange {
        if (current == null) return lyrics.lines.indices
        val count = Settings.shared.androidAutoLyricsVisibleLines.coerceIn(1, 5)
        val position = Settings.shared.androidAutoLyricsCurrentLinePosition.coerceIn(1, count)
        val before = position - 1
        val after = count - position
        val start = (current - before).coerceIn(0, lyrics.lines.lastIndex)
        val end = (current + after).coerceIn(start, lyrics.lines.lastIndex)
        return start..end
    }

    private fun lyricsPosition(lyrics: Lyrics): Long {
        val offset = LyricsUtils.combinedLyricsOffsetMs(lyrics.songOffsetMs, Settings.shared.globalLyricsOffsetMs)
        val leadMs = Settings.shared.androidAutoLyricsLeadMs.toLong()
        return LyricsUtils.lyricsPositionForOffset(currentPositionMs(), offset) + leadMs
    }

    private suspend fun lyricsFor(song: SongItem): Lyrics =
        lock.withLock {
            val now = System.currentTimeMillis()
            cached?.takeIf { it.lyrics.songId == song.id && it.isUsable(now) }?.lyrics
                ?: load(song).also { cached = CachedLyrics(it, now) }
        }

    private suspend fun load(song: SongItem): Lyrics {
        if (song.id.isBlank()) return Lyrics(song.id, emptyList(), 0, synced = false)
        val isVideo = song.isVideoSong
        // orNull turns a failed fetch into empty lines: the page shows "lyrics not found" and retries later.
        val raw =
            orNull {
                repository.getCachedLyrics(song.id, isVideoContext = isVideo)
                    ?: repository.getLyrics(
                        videoId = song.id,
                        title = song.displayTitle,
                        artist = song.artists.joinToString { it.name },
                        // SongItem.duration is in seconds; the lyrics repository expects milliseconds.
                        duration = song.duration?.takeIf { it > 0L }?.times(1000L),
                        album = song.album?.name,
                        isVideoContext = isVideo,
                        preferVideoProviders = isLiveLyricsVideo(song.musicVideoType, song.title),
                    )
            }?.lyrics?.takeUnless { it == LyricsEntity.LYRICS_NOT_FOUND }
        val entries = withContext(Dispatchers.Default) { raw?.let(LyricsUtils::parseLyrics).orEmpty() }
        // Background entries stay separate rows instead of being merged into their line as the player does.
        val lines =
            if (entries.isEmpty()) {
                entries
            } else {
                orNull { repository.enrichLyricsEntries(song.id, entries, allowRemoteTranslation = false) } ?: entries
            }
        val songOffset = orNull { repository.getLyricsOffset(song.id) } ?: 0
        return Lyrics(
            songId = song.id,
            lines = lines,
            songOffsetMs = songOffset,
            synced = LyricsUtils.hasPlaybackTiming(lines),
        )
    }

    private suspend fun <T> orNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private fun header(song: SongItem): MediaItem {
        val title = song.displayTitle
        val artist = song.artists.joinToString { it.displayName }
        return MediaItem
            .Builder()
            .setMediaId(AutomotiveMediaIds.LYRICS_HEADER)
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setSubtitle(artist)
                    .setArtist(artist)
                    .setArtworkUri(mediaArtworkUri(context, song.thumbnail))
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setExtras(Bundle().apply { putBoolean(AutomotiveMediaIds.READ_ONLY_EXTRA, true) })
                    .build(),
            ).build()
    }

    private fun line(
        entry: LyricsEntry,
        index: Int,
        current: Boolean,
    ): MediaItem {
        val romanized = distinctRomanized(entry)
        val text = mainText(entry, romanized)
        val title = if (current) context.getString(R.string.android_auto_lyrics_current_line, text) else text
        val subtitle = secondaryText(entry, romanized)
        return MediaItem
            .Builder()
            .setMediaId(AutomotiveMediaIds.lyricsLine(index))
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setSubtitle(subtitle)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setExtras(Bundle().apply { putBoolean(AutomotiveMediaIds.READ_ONLY_EXTRA, true) })
                    .build(),
            ).build()
    }

    private fun distinctRomanized(entry: LyricsEntry): String? =
        if (Settings.shared.isLyricsRomanizationActive) {
            entry.distinctRomanizedText(entry.timedRomanizedWords(), entry.originalMainText(entry.timedOriginalWords()))
        } else {
            null
        }

    private fun mainText(
        entry: LyricsEntry,
        romanized: String?,
    ): String {
        val text = if (romanized != null && Settings.shared.lyricsRomanizeAsMain) romanized else entry.text.normalized()
        return text ?: context.getString(R.string.android_auto_lyrics_blank_line)
    }

    // One subtitle slot: romanization (or the original when romanized as main) takes precedence over translation,
    // unlike the player, which shows romanization and translation on separate lines.
    private fun secondaryText(
        entry: LyricsEntry,
        romanized: String?,
    ): String? {
        val settings = Settings.shared
        val text = entry.text.normalized()
        if (romanized != null && settings.lyricsRomanizeAsMain) {
            return if (settings.lyricsShowOriginalLyrics) text?.takeUnless { isSameLyricsText(it, romanized) } else null
        }
        romanized?.let { return it }
        if (!settings.lyricsShowTranslations) return null
        val originalMain = entry.originalMainText(entry.timedOriginalWords())
        return entry.translatedText.normalized()?.takeUnless {
            isSameLyricsText(it, entry.text) || isSameLyricsText(it, originalMain)
        }
    }

    private fun String?.normalized(): String? = this?.replace('\u00A0', ' ')?.trim()?.takeIf { it.isNotBlank() }

    private fun message(
        mediaId: String,
        text: String,
    ): MediaItem =
        MediaItem
            .Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(text)
                    .setDisplayTitle(text)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setExtras(Bundle().apply { putBoolean(AutomotiveMediaIds.READ_ONLY_EXTRA, true) })
                    .build(),
            ).build()

    private companion object {
        const val EMPTY_LYRICS_RETRY_MS = 30_000L
    }
}
