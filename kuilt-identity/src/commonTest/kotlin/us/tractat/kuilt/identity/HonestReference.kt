package us.tractat.kuilt.identity

/** The rank a key holds in [HonestReference]'s answer. */
internal enum class ReferenceRank { ORDINARY, TRUSTED, RECOVERY }

/** One thing an honest owner does to a persona. Keys are plain `Int`s. */
internal sealed interface HonestAction {
    data class Incept(val key: Int, val recovery: Set<Int> = emptySet()) : HonestAction
    data class Endorse(val by: Int, val key: Int, val trusted: Boolean) : HonestAction
    data class Revoke(val by: Int, val key: Int, val keep: Set<Int> = emptySet()) : HonestAction
    data class Retire(val by: Int) : HonestAction
    data class RecoverEndorse(val rm: Int, val key: Int) : HonestAction
    data class RecoverRevoke(val rm: Int, val key: Int) : HonestAction
}

/** An honest run: actions applied in order, each by an owner who knows everything before it. */
internal data class HonestRun(val actions: List<HonestAction>) {
    constructor(vararg actions: HonestAction) : this(actions.toList())
}

internal object HonestReference {
    fun valid(run: HonestRun): Map<Int, ReferenceRank> = emptyMap()
}
