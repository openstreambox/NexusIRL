package io.github.mesmerize08.nexusirl.media.mux.mp4

/**
 * One complete `moof` + `mdat` pair as the seek index sees it, in ticks of the reference track
 * (video if the recording has any, else audio).
 */
internal data class IndexedFragment(
    val byteCount: Long,
    val startPtsTicks: Long,
    val endPtsTicks: Long,
    /** False for a sound-only fragment in a recording that has a video track. */
    val hasReferenceTrack: Boolean,
    /** True when the first reference-track sample can be decoded on its own. */
    val startsWithSyncSample: Boolean,
)

/**
 * Turns the fragments of a recording into `sidx` entries. The writer uses it at a normal stop and
 * [FragmentedMp4TailRepair] after a crash, so both write the same index.
 *
 * Fragments are cut about once a second, with or without a keyframe, but a player that seeks to an
 * index entry starts decoding right there. So an entry covers everything from one keyframe up to
 * the next one, and each entry really does start with a keyframe.
 */
internal object FragmentIndex {
    data class Index(val earliestPtsTicks: Long, val entries: List<SegmentIndexEntry>)

    /** Returns null when no truthful index exists: nothing recorded, or video that starts mid-GOP. */
    fun build(fragments: List<IndexedFragment>): Index? {
        val groups = ArrayList<Group>()
        var leadingSoundOnly: Group? = null
        for (fragment in fragments) {
            val current = groups.lastOrNull()
            when {
                fragment.hasReferenceTrack && fragment.startsWithSyncSample -> {
                    val lead = leadingSoundOnly
                    leadingSoundOnly = null
                    // Sound from before the first keyframe has no picture to start on; it belongs to that keyframe.
                    groups.add(if (lead == null) Group(fragment) else lead.apply { add(fragment) })
                }
                current != null -> current.add(fragment)
                fragment.hasReferenceTrack -> return null
                else -> leadingSoundOnly = leadingSoundOnly?.apply { add(fragment) } ?: Group(fragment)
            }
        }
        if (groups.isEmpty()) return null
        val entries = groups.mapIndexed { i, group ->
            // Reordered frames make neighbouring fragments overlap in presentation time, so an entry
            // ends where the next one starts. Using its own last frame would count the overlap twice.
            val end = groups.getOrNull(i + 1)?.startPtsTicks ?: group.endPtsTicks
            SegmentIndexEntry(group.byteCount, (end - group.startPtsTicks).coerceAtLeast(1L))
        }
        return Index(groups[0].startPtsTicks, entries)
    }

    private class Group(first: IndexedFragment) {
        var byteCount = first.byteCount
            private set
        var startPtsTicks = first.startPtsTicks
            private set
        var endPtsTicks = first.endPtsTicks
            private set

        fun add(fragment: IndexedFragment) {
            byteCount += fragment.byteCount
            startPtsTicks = minOf(startPtsTicks, fragment.startPtsTicks)
            endPtsTicks = maxOf(endPtsTicks, fragment.endPtsTicks)
        }
    }

    /**
     * True for the reserved slot before its index is switched on: `free`, or a mix of `free` and
     * `sidx` when a crash hit the four-byte switch between two bytes.
     */
    fun isUnfinishedSlotType(type: String): Boolean =
        type != "sidx" && type.length == 4 && type.indices.all { type[it] == "free"[it] || type[it] == "sidx"[it] }
}
