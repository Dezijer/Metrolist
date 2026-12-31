package com.metrolist.shared.playback

import com.metrolist.shared.db.entities.SongAnalysisEntity
import com.metrolist.shared.ui.components.camelotKey
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Levels below this share of the song's loudest moment count as silence. */
private const val SILENCE_LEVEL = 0.05f

/** A bar at this share of the song's typical loudness plays at full energy. */
private const val FULL_ENERGY_SHARE = 0.75f

/** Auto's entry skips bars under this share of the song's typical loudness. */
private const val QUIET_SHARE = 0.3f

/** The most an Auto blend may cut from the outgoing song's end, and skip of the incoming song's start. */
private const val MAX_CUT_SECONDS = 45.0
private const val MAX_SKIP_SECONDS = 30.0

/** The length of the crossfade between songs that can't be beat-matched. */
private const val TIMED_CROSSFADE_SECONDS = 5.0

/** How far a timed crossfade moves to start on a downbeat. */
private const val TIMED_SNAP_SECONDS = 2.0

/** How far a bar's tempo can be from its song's before Auto avoids it. */
private const val STEADY_TEMPO_SHARE = 0.04

/** Do not lengthen a blend unless its measured energy makes room for the other song. */
private const val LONG_BLEND_STRETCH = 0.04
private const val LONG_BLEND_DENSITY = 0.8
private const val CONFIDENT_KEY = 0.6

/** What Auto knows about one side of a pair. */
class MixSong(
    val durationSeconds: Double,
    /** A [loudnessEnvelope] starting at [envelopeStartSeconds]; null when unknown. */
    val envelope: ByteArray? = null,
    val envelopeStartSeconds: Double = 0.0,
    val tempo: MixTempo? = null,
    val keyName: String? = null,
    val keyConfidence: Double = 1.0,
) {
    val bpm get() = tempo?.bpm
    val beats = tempo?.beats ?: doubleArrayOf()
    val downbeats = tempo?.downbeats ?: doubleArrayOf()

    fun edge(outgoing: Boolean): MixSong {
        val local = tempo?.edge(outgoing)
        return if (local === tempo) this else MixSong(durationSeconds, envelope, envelopeStartSeconds, local, keyName, keyConfidence)
    }
}

/** The stored analysis as Auto sees it; [fallbackDurationSeconds] when it has no waveform to measure. */
fun SongAnalysisEntity?.toMixSong(fallbackDurationSeconds: Double): MixSong {
    val waveform = this?.waveform?.takeIf { it.isNotEmpty() }
    return MixSong(
        durationSeconds = waveform?.let { it.size / MIXING_WAVEFORM_PER_SECOND.toDouble() } ?: fallbackDurationSeconds,
        envelope = waveform,
        tempo = this?.tempo,
        keyName = this?.keyName,
        keyConfidence = this?.keyConfidence ?: 0.0,
    )
}

/**
 * The Auto blend of a pair on the whole songs' clocks. Choose measured downbeats that fit local tempo, energy and the
 * two sides of the arrangement. Without a reliable match, use a short timed crossfade that skips silence. Playback and
 * the editor both use it.
 */
fun autoMixSpec(
    from: MixSong,
    to: MixSong,
): MixingTransitionSpec {
    val outgoing = from.edge(outgoing = true)
    val incoming = to.edge(outgoing = false)
    val outgoingBars = outgoing.bars()
    val incomingBars = incoming.bars()
    val pulse = if (outgoingBars != null && incomingBars != null) pulseRatio(outgoing.bpm, incoming.bpm) else null

    fun spec(
        bars: Int,
        matched: Boolean,
    ): MixingTransitionSpec? {
        // A song shorter than the usual crossfade keeps half of itself for after the blend.
        val shorter = min(outgoing.durationSeconds, incoming.durationSeconds)
        val timed = if (shorter > 0) min(TIMED_CROSSFADE_SECONDS, shorter / 2) else TIMED_CROSSFADE_SECONDS
        val overlap = if (matched) crossfadeSeconds(bars, outgoing.bpm) else timed
        val limits =
            if (matched) {
                transitionStartLimits(outgoing.durationSeconds, incoming.durationSeconds, overlap)
            } else {
                transitionStartLimits(outgoing.durationSeconds, incoming.durationSeconds, overlap, releaseSeconds = 0.0)
            }
        val earliest = max(limits.outgoing.start, outgoing.durationSeconds - MAX_CUT_SECONDS - overlap)
        val latest = min(MAX_SKIP_SECONDS, limits.incoming.endInclusive)
        var starts = earliest..limits.outgoing.endInclusive
        var entries = 0.0..latest
        if (matched && pulse != null) {
            val beats = bars * BEATS_PER_BAR
            starts = outgoing.knownStarts(starts, beats) ?: return null
            entries = incoming.knownStarts(entries, beats * pulse.second / pulse.first) ?: return null
        }
        val outgoingTarget = outgoingStartSeconds(outgoing, outgoingBars, overlap, starts, matched)
        val incomingTarget = incomingStartSeconds(incoming, incomingBars, entries.endInclusive).coerceIn(entries)
        val pair =
            if (matched && pulse != null && outgoingBars != null && incomingBars != null) {
                bestBeatPair(outgoing, incoming, outgoingBars, incomingBars, starts, entries, outgoingTarget, incomingTarget, bars, pulse)
                    ?: return null
            } else {
                outgoingTarget to incomingTarget
            }
        // Incompatible melodies get a brief beat-aligned exchange instead of two full-level melodies playing together.
        val quickExchange =
            matched && keysClash(outgoing.keyName, incoming.keyName) &&
                min(outgoing.keyConfidence, incoming.keyConfidence) >= CONFIDENT_KEY
        return MixingTransitionSpec(
            outgoingStartMs = (pair.first * 1000).roundToLong(),
            incomingStartMs = (pair.second * 1000).roundToLong(),
            bars = bars,
            beatMatch = matched,
            volumeStyle = MixingPresets.SLAM.volume.takeIf { quickExchange },
            eqStyle = MixingPresets.FADE.eq.takeIf { quickExchange },
            timedSeconds = timed.takeUnless { matched },
        )
    }

    if (pulse != null) {
        val knownKeys =
            camelotKey(outgoing.keyName) != null && camelotKey(incoming.keyName) != null &&
                min(outgoing.keyConfidence, incoming.keyConfidence) >= CONFIDENT_KEY
        val wanted =
            when {
                keysClash(outgoing.keyName, incoming.keyName) -> 2
                knownKeys && pulse == (1 to 1) -> 8
                else -> 4
            }
        val fits = availableBars(outgoing.bpm, min(outgoing.durationSeconds, incoming.durationSeconds))
        for (bars in fits.asReversed()) {
            if (bars <= wanted) spec(bars, matched = true)?.let { return it }
        }
    }
    return checkNotNull(spec(MIXING_BAR_COUNTS.first(), matched = false))
}

private data class BeatMixStart(
    val seconds: Double,
    val intervals: DoubleArray,
    val energy: DoubleArray,
    val boundary: Double,
)

/** Consider exact tracked downbeats from the allowed edges, with a complete matching grid and measured bar energy. */
private fun MixSong.beatMixStarts(
    bars: SongBars,
    limits: ClosedFloatingPointRange<Double>,
    beatCount: Int,
    beatsPerCycle: Int,
    blendBars: Int,
    outgoing: Boolean,
): List<BeatMixStart> =
    downbeats.filter { it in limits }.mapNotNull { downbeat ->
        val first = nearestIndex(beats, downbeat)
        if (first < 0 || first + beatCount >= beats.size || abs(beats[first] - downbeat) > 0.05) return@mapNotNull null
        val start = beats[first]
        val end = beats[first + beatCount]
        if (start !in limits || end > durationSeconds || start < 0.0 || end - start > MAX_MIX_SECONDS) return@mapNotNull null
        val intervals =
            DoubleArray(beatCount / beatsPerCycle) { cycle ->
                val index = first + cycle * beatsPerCycle
                beats[index + beatsPerCycle] - beats[index]
            }
        if (intervals.any { !it.isFinite() || it <= 0 }) return@mapNotNull null
        val energy =
            DoubleArray(blendBars) { bar ->
                val index = first + bar * beatCount / blendBars
                bars.relativeEnergyAt(beats[index])
            }
        if (energy.any { !it.isFinite() } || energy.first() < SILENCE_LEVEL || energy.last() < SILENCE_LEVEL) return@mapNotNull null
        if (!outgoing && energy.first() < QUIET_SHARE) return@mapNotNull null
        val boundary = if (outgoing) bars.changeAt(end) else bars.changeAt(start)
        BeatMixStart(start, intervals, energy, boundary)
    }

/** Match the two actual grids. An apparent global BPM match alone is not a reliable local match. */
private fun bestBeatPair(
    outgoing: MixSong,
    incoming: MixSong,
    outgoingBars: SongBars,
    incomingBars: SongBars,
    starts: ClosedFloatingPointRange<Double>,
    entries: ClosedFloatingPointRange<Double>,
    outgoingTarget: Double,
    incomingTarget: Double,
    bars: Int,
    pulse: Pair<Int, Int>,
): Pair<Double, Double>? {
    val outCount = bars * BEATS_PER_BAR
    val inCount = outCount * pulse.second / pulse.first
    val outStarts = outgoing.beatMixStarts(outgoingBars, starts, outCount, pulse.first, bars, outgoing = true)
    val inStarts = incoming.beatMixStarts(incomingBars, entries, inCount, pulse.second, bars, outgoing = false)
    var best: Pair<Double, Double>? = null
    var bestPenalty = Double.POSITIVE_INFINITY
    for (a in outStarts) {
        for (b in inStarts) {
            val stretch = a.intervals.indices.maxOf { abs(b.intervals[it] / a.intervals[it] - 1) }
            if (stretch > MAX_BEATMATCH_STRETCH) continue
            // Relative energy, not absolute LUFS: the stored envelope is normalized per song.
            val density = a.energy.indices.sumOf { min(a.energy[it], b.energy[it]) } / bars
            val incomingBuild = b.energy.last() - b.energy.first()
            val outgoingRelease = a.energy.first() - a.energy.last()
            if (bars > 4 &&
                (
                    stretch > LONG_BLEND_STRETCH || density > LONG_BLEND_DENSITY ||
                        max(incomingBuild, outgoingRelease) < 0.2
                )
            ) {
                continue
            }
            // Prefer a change in the arrangement while limiting unnecessary cuts and tempo distortion.
            val distance = abs(a.seconds - outgoingTarget) + abs(b.seconds - incomingTarget)
            val penalty =
                distance / 12 + 5 * stretch + density - 0.5 * (a.boundary + b.boundary) -
                    0.35 * (incomingBuild.coerceIn(-1.0, 1.0) + outgoingRelease.coerceIn(-1.0, 1.0))
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                best = a.seconds to b.seconds
            }
        }
    }
    return best
}

/** A short edge can fit fewer bars than the song. Keep the skip and cut limits even after a retry. */
private fun MixSong.knownStarts(
    limits: ClosedFloatingPointRange<Double>,
    count: Int,
): ClosedFloatingPointRange<Double>? {
    if (tempo?.partial != true) return limits
    val last = beats.getOrNull(beats.lastIndex - count) ?: return null
    return (max(limits.start, beats.first())..min(limits.endInclusive, last)).takeUnless { it.isEmpty() }
}

/** Whether two keys are more than a neighbour apart on the Camelot wheel; unknown keys don't clash. */
fun keysClash(
    first: String?,
    second: String?,
): Boolean {
    val a = camelotKey(first) ?: return false
    val b = camelotKey(second) ?: return false
    val steps = (a.dropLast(1).toInt() - b.dropLast(1).toInt()).mod(12)
    return !(steps == 0 || (a.last() == b.last() && (steps == 1 || steps == 11)))
}

private fun outgoingStartSeconds(
    song: MixSong,
    bars: SongBars?,
    overlap: Double,
    limits: ClosedFloatingPointRange<Double>,
    beatMatched: Boolean,
): Double {
    val audibleEnd = song.audibleSeconds().endInclusive
    val blendEnd = min(audibleEnd, bars?.fullEnergyEndSeconds() ?: audibleEnd)
    val target = (blendEnd - overlap).coerceIn(limits)
    if (bars == null) return target
    val starts = song.downbeats.filter { it in limits }
    // Leave before a song slows down at its end, while the beats still carry both songs.
    val steady = if (beatMatched) starts.filter { song.isSteady(it, overlap) } else starts
    return steady
        .ifEmpty { starts }
        .minByOrNull { abs(it - target) }
        ?.takeIf { beatMatched || abs(it - target) <= TIMED_SNAP_SECONDS }
        ?: target
}

/** Whether every bar of a blend from [start] keeps about the song's own tempo. */
private fun MixSong.isSteady(
    start: Double,
    overlap: Double,
): Boolean {
    val bpm = bpm ?: return true
    val first = nearestIndex(beats, start)
    val last = minOf(first + (overlap * bpm / 60).roundToInt(), beats.lastIndex)
    return (first..last - BEATS_PER_BAR step BEATS_PER_BAR).all { beat ->
        abs(60 * BEATS_PER_BAR / (beats[beat + BEATS_PER_BAR] - beats[beat]) / bpm - 1) <= STEADY_TEMPO_SHARE
    }
}

private fun incomingStartSeconds(
    song: MixSong,
    bars: SongBars?,
    latest: Double,
): Double {
    val audibleStart = song.audibleSeconds().start
    val earliest = audibleStart.coerceAtMost(latest)
    if (bars == null) return earliest
    val first = bars.starts.indexOfFirst { it >= audibleStart - 0.5 }.takeIf { it >= 0 } ?: return earliest
    val start = bars.starts[bars.firstNotQuiet(first)]
    if (start <= latest) return start
    return bars.starts.lastOrNull { it <= latest } ?: earliest
}

/** From the first to the last moment that isn't silence, or the whole song without an envelope. */
private fun MixSong.audibleSeconds(): ClosedFloatingPointRange<Double> {
    val levels = envelope ?: return 0.0..durationSeconds
    val first = levels.indices.firstOrNull { levels.loudnessAt(it) >= SILENCE_LEVEL } ?: return 0.0..durationSeconds
    val last = levels.indices.last { levels.loudnessAt(it) >= SILENCE_LEVEL }
    val perSecond = MIXING_WAVEFORM_PER_SECOND.toDouble()
    return envelopeStartSeconds + first / perSecond..envelopeStartSeconds + (last + 1) / perSecond
}

/** A song's bars, and which of them play at full energy. */
private class SongBars(
    val starts: DoubleArray,
    private val barSeconds: Double,
    private val full: BooleanArray,
    private val quiet: BooleanArray,
    private val energy: DoubleArray,
) {
    fun relativeEnergyAt(seconds: Double): Double {
        val i = nearestIndex(starts, seconds)
        if (i < 0 || abs(starts[i] - seconds) > barSeconds * 0.6) return Double.NaN
        return energy[i]
    }

    fun changeAt(seconds: Double): Double {
        val i = nearestIndex(starts, seconds)
        if (i < 1 || i >= energy.size) return 0.0
        val before = (max(0, i - 2) until i).map { energy[it] }.average()
        val after = (i until min(energy.size, i + 2)).map { energy[it] }.average()
        return abs(after - before).coerceAtMost(1.0)
    }

    /** Where the last two full bars in a row end; a lone loud hit in a quiet outro doesn't count. */
    fun fullEnergyEndSeconds(): Double? {
        val last = full.indices.lastOrNull { full[it] && (it == 0 || full[it - 1]) } ?: return null
        return starts.getOrNull(last + 1) ?: (starts[last] + barSeconds)
    }

    /** The first bar from [from] that isn't very quiet; [from] when all are. */
    fun firstNotQuiet(from: Int): Int = (from until quiet.size).firstOrNull { !quiet[it] } ?: from
}

/** Null when the beats, downbeats or envelope are too thin to measure bars with. */
private fun MixSong.bars(): SongBars? {
    val levels = envelope ?: return null
    if (bpm == null || beats.size < 8) return null
    val tracked = downbeats.filter { it in 0.0..<durationSeconds }
    if (tracked.size < 4) return null
    val barSeconds = tracked.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
    if (barSeconds <= 0.0) return null
    // Beat trackers lose the pulse in fades and silence; the bars go on to the end so those are measured too.
    val starts = tracked.toMutableList()
    while (tempo?.partial != true && starts.last() + barSeconds * 1.5 < durationSeconds) starts += starts.last() + barSeconds
    val loudness =
        FloatArray(starts.size) { bar ->
            val from = ((starts[bar] - envelopeStartSeconds) * MIXING_WAVEFORM_PER_SECOND).toInt()
            val end = starts.getOrNull(bar + 1) ?: (starts[bar] + barSeconds)
            val to = ((end - envelopeStartSeconds) * MIXING_WAVEFORM_PER_SECOND).toInt().coerceAtLeast(from + 1)
            var sum = 0f
            for (index in from until to) sum += levels.loudnessAt(index)
            sum / (to - from)
        }
    val middle = loudness.filterIndexed { bar, _ -> starts[bar] in durationSeconds * 0.25..durationSeconds * 0.75 }
    val typical = middle.ifEmpty { loudness.toList() }.sorted().let { it[it.size / 2] }
    if (typical < SILENCE_LEVEL) return null
    return SongBars(
        starts.toDoubleArray(),
        barSeconds,
        full = BooleanArray(starts.size) { loudness[it] >= typical * FULL_ENERGY_SHARE },
        quiet = BooleanArray(starts.size) { loudness[it] < typical * QUIET_SHARE },
        energy = DoubleArray(starts.size) { (loudness[it] / typical).toDouble().coerceIn(0.0, 2.0) },
    )
}
