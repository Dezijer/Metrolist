package com.metrolist.shared.playback

import com.metrolist.shared.db.entities.SongTempo
import com.metrolist.shared.ui.components.camelotKey
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

private const val LOOKAHEAD = 24
private val HALF_TIME = ln(2.0)

private data class MixOrderProfile(
    val bpm: Double,
    val logBpm: Double,
    val key: Int?,
    val mode: Char?,
)

private fun SongTempo?.orderProfile(): MixOrderProfile? {
    val bpm = this?.bpm?.takeIf { it.isFinite() && it > 0 } ?: return null
    val code = camelotKey(keyName)
    return MixOrderProfile(bpm, ln(bpm), code?.dropLast(1)?.toIntOrNull(), code?.lastOrNull())
}

/** Order an already analyzed run without moving the first song, dropping occurrences, or guessing a missing tempo. */
fun <T> orderSmartMix(
    songs: List<T>,
    profile: (T) -> SongTempo?,
): List<T> {
    val tempos = songs.map { profile(it).orderProfile() }
    val result = songs.toMutableList()
    var start = 0
    while (start < songs.size) {
        if (tempos[start] == null) {
            start++
            continue
        }
        var end = start + 1
        while (end < songs.size && tempos[end] != null) end++
        if (end - start > 2) {
            var pending = start + 1
            val candidates = ArrayList<Int>(LOOKAHEAD)
            while (pending < end && candidates.size < LOOKAHEAD) candidates += pending++
            val order = mutableListOf(start)
            while (candidates.isNotEmpty()) {
                val last = checkNotNull(tempos[order.last()])
                val next =
                    candidates.minBy { candidate ->
                        val current = checkNotNull(tempos[candidate])
                        var future = Double.POSITIVE_INFINITY
                        for (index in candidates) {
                            if (index != candidate) future = min(future, transitionCost(current, checkNotNull(tempos[index])))
                        }
                        transitionCost(last, current) + 0.45 * if (future.isFinite()) future else 0.0
                    }
                candidates.remove(next)
                if (pending < end) candidates += pending++
                order += next
            }

            // A locally good choice must not make the whole sequence worse than the original order.
            fun cost(indices: List<Int>) =
                (1 until indices.size).sumOf { i -> transitionCost(checkNotNull(tempos[indices[i - 1]]), checkNotNull(tempos[indices[i]])) }
            if (cost(order) < cost((start until end).toList())) {
                order.forEachIndexed { index, original -> result[start + index] = songs[original] }
            }
        }
        start = end
    }
    return result
}

private fun transitionCost(
    from: MixOrderProfile,
    to: MixOrderProfile,
): Double {
    val ratio = from.bpm / to.bpm
    val straight = abs(ratio - 1)
    val half = abs(ratio / 2 - 1)
    val double = abs(ratio * 2 - 1)
    val stretch = min(straight, min(half, double))
    val tempo =
        if (stretch <= MAX_BEATMATCH_STRETCH) {
            stretch / MAX_BEATMATCH_STRETCH + if (stretch < straight) 0.15 else 0.0
        } else {
            val logRatio = from.logBpm - to.logBpm
            3 + min(abs(logRatio), min(abs(logRatio + HALF_TIME), abs(logRatio - HALF_TIME))) * 2
        }
    val a = from.key
    val b = to.key
    val key =
        when {
            a == null || b == null -> 0.35
            a == b && from.mode == to.mode -> 0.0
            a == b -> 0.2
            from.mode == to.mode && (abs(a - b) == 1 || abs(a - b) == 11) -> 0.2
            else -> 1.1
        }
    return tempo + key
}
