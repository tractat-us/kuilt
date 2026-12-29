package us.tractat.kuilt.conformance

/**
 * What is wrong with what the [heard] ends got, where each was sent [sent], or `null`. For two links that opened at one moment.
 *
 * The sender may have had the losing link first, and written there before it had the winner. If the winner's frames are here before that link
 * opens, nothing can tell the receiver to wait. So **one of the two ends may get the loser's frames late: one run, in its own order and whole,**
 * from the loser's first frame on. Only the end that dialled the loser writes there, so the other end gets all in order.
 *
 * @param firstLinks whether the two had no link before. Then the run starts at the first frame of all.
 */
internal fun wrongAfterACrossing(heard: List<List<String>>, sent: List<String>, firstLinks: Boolean): String? {
    val late = heard.filter { it != sent }
    return when {
        late.any { !it.isSentWithOneRunLate(sent, firstLinks) } -> "not the frames that were sent, in order but for one run that came late"
        late.size > 1 -> "both ends heard a run late, and only one of them dialled the link that lost"
        else -> null
    }
}

/** Each of [sent] is there once, and in place but for one run that stands further back. */
private fun List<String>.isSentWithOneRunLate(sent: List<String>, startsAtTheFirst: Boolean): Boolean {
    val run = sent.indices.firstOrNull { getOrNull(it) != sent[it] } ?: return this == sent
    if (startsAtTheFirst && run > 0) return false
    val afterTheRun = sent.indexOf(getOrNull(run))
    val whereItCame = indexOf(sent[run])
    if (afterTheRun <= run || whereItCame < 0) return false
    val overtook = sent.drop(afterTheRun).take(whereItCame - run)
    return this == sent.take(run) + overtook + sent.subList(run, afterTheRun) + sent.drop(afterTheRun + overtook.size)
}
