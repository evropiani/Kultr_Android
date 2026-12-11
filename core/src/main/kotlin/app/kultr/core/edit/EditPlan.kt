package app.kultr.core.edit

import java.util.UUID

/** Milliseconds from [first] (included) to [last] (left out). */
data class Span(val first: Long, val last: Long) {
    val isEmpty: Boolean get() = last <= first
    val length: Long get() = last - first
    operator fun contains(ms: Long): Boolean = ms >= first && ms < last
}

/**
 * What to keep of a song: everything from [start] to [end], less the
 * sections that are cut out. Times are milliseconds of the original file.
 */
data class EditPlan(
    val durationMs: Long,
    val start: Long = 0,
    val end: Long = maxOf(0, durationMs),
    val cuts: List<Cut> = emptyList(),
) {
    data class Cut(val from: Long, val to: Long, val id: String = UUID.randomUUID().toString()) {
        val length: Long get() = to - from
    }

    /** Whether the sound changes at all (otherwise only the tags are written). */
    val changesAudio: Boolean get() = kept != listOf(Span(0, durationMs))

    /** The pieces that stay, in order, without overlaps. */
    val kept: List<Span>
        get() {
            val lower = maxOf(0, minOf(start, durationMs))
            val upper = maxOf(lower, minOf(end, durationMs))
            val pieces = ArrayList<Span>()
            var cursor = lower
            for (cut in mergedCuts) {
                if (cut.last <= cursor || cut.first >= upper) continue
                if (cut.first > cursor) pieces += Span(cursor, cut.first)
                cursor = maxOf(cursor, cut.last)
            }
            if (cursor < upper) pieces += Span(cursor, upper)
            return pieces.filter { !it.isEmpty }
        }

    /** The cut sections, sorted and joined where they touch. */
    val mergedCuts: List<Span>
        get() {
            val sorted = cuts.map { Span(minOf(it.from, it.to), maxOf(it.from, it.to)) }.filter { !it.isEmpty }.sortedBy { it.first }
            val merged = ArrayList<Span>()
            for (range in sorted) {
                val last = merged.lastOrNull()
                if (last != null && range.first <= last.last) {
                    merged[merged.size - 1] = Span(last.first, maxOf(last.last, range.last))
                } else {
                    merged += range
                }
            }
            return merged
        }

    /** How long the edited song is. */
    val resultMs: Long get() = kept.sumOf { it.length }

    val isValid: Boolean get() = resultMs >= MINIMUM_RESULT_MS

    /** Whether the moment [ms] of the original is left out. */
    fun isRemoved(ms: Long): Boolean = kept.none { ms in it }

    /** Where playback of the edit goes from [ms]: [ms] itself if it is kept, else the start of the next kept piece (null at the end). */
    fun playable(from: Long): Long? {
        for (piece in kept) {
            if (from in piece) return from
            if (piece.first > from) return piece.first
        }
        return null
    }

    /** Where [ms] of the original lands in the edited song. */
    fun resultPosition(ms: Long): Long {
        var position = 0L
        for (piece in kept) {
            if (ms >= piece.last) {
                position += piece.length
            } else {
                if (ms > piece.first) position += ms - piece.first
                break
            }
        }
        return position
    }

    // ------------------------------------------------------------ changes --

    fun withStart(ms: Long): EditPlan = copy(start = maxOf(0, minOf(maxOf(0, ms), end - MINIMUM_RESULT_MS)))

    fun withEnd(ms: Long): EditPlan = copy(end = minOf(durationMs, maxOf(minOf(durationMs, ms), start + MINIMUM_RESULT_MS)))

    /** A new cut around [center], about [length] long, kept inside the song. */
    fun addingCut(center: Long, length: Long): Pair<EditPlan, String> {
        val half = maxOf(MINIMUM_CUT_MS, length) / 2
        var from = maxOf(start, center - half)
        var to = minOf(end, from + 2 * half)
        from = maxOf(start, to - 2 * half)
        if (to - from < MINIMUM_CUT_MS) to = minOf(durationMs, from + MINIMUM_CUT_MS)
        val cut = Cut(from, to)
        return copy(cuts = cuts + cut) to cut.id
    }

    fun movingCut(id: String, from: Long? = null, to: Long? = null): EditPlan = copy(
        cuts = cuts.map { cut ->
            if (cut.id != id) return@map cut
            var changed = cut
            if (from != null) changed = changed.copy(from = minOf(maxOf(0, from), changed.to - MINIMUM_CUT_MS))
            if (to != null) changed = changed.copy(to = maxOf(minOf(durationMs, to), changed.from + MINIMUM_CUT_MS))
            changed
        },
    )

    fun removingCut(id: String): EditPlan = copy(cuts = cuts.filter { it.id != id })

    fun reset(): EditPlan = EditPlan(durationMs)

    companion object {
        /** The shortest song an edit may leave, and the shortest section worth cutting. */
        const val MINIMUM_RESULT_MS = 1_000L
        const val MINIMUM_CUT_MS = 100L
    }
}
