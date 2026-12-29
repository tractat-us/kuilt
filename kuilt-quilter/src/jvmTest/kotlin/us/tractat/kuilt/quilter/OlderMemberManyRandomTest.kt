package us.tractat.kuilt.quilter

/** [OlderMemberRandomTest] over more sessions, on the one target where they are quick. */
class OlderMemberManyRandomTest : OlderMemberRandomTest() {
    override val seeds: List<Int> = (101..250).toList()
}
