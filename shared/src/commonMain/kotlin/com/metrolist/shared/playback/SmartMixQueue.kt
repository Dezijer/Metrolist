package com.metrolist.shared.playback

import com.metrolist.shared.db.daos.DatabaseDao
import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Use only stored analyses. Preparing this queue does not fetch music or run an analysis. */
suspend fun DatabaseDao.smartMixQueue(songs: List<SongItem>): List<SongItem> {
    val tempos =
        try {
            songs
                .map { it.id }
                .distinct()
                .chunked(900)
                .flatMap { songTempos(it).first() }
                .associateBy { it.songId }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return songs
        }
    return withContext(Dispatchers.Default) {
        orderSmartMix(songs) { song -> tempos[song.id].takeUnless { song.isUnavailable } }
    }
}
